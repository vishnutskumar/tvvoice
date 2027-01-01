package local.tvvoice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local offline wake-word service ("Hey TV") built strictly on standard Android Audio HAL APIs:
 * - Single permanent decoder owner thread (safe native lifecycle, zero cross-thread reset races)
 * - Continuous conditioned feed via 48 kHz stereo PCM_FLOAT (falling back to 16 kHz mono PCM16)
 * - Sample-indexed [AudioTimeline] + [ContinuousHandoffBuffer] (zero reopen gap on wake handoff)
 * - Instant transient exclusive [PlaybackFocusController] acquisition upon verified wake
 * - Full per-stage [PipelineMetrics] observability every 10 s + hardware AudioEffects probing
 */
class WakeService : Service() {
    private sealed interface DecodeMsg {
        class Frame(val attemptGen: Long, val firstSample: Long, val enqueuedAtMs: Long, val pcm: ByteArray) :
            DecodeMsg

        class Discontinuity(val attemptGen: Long, val firstSample: Long) : DecodeMsg

        data object Shutdown : DecodeMsg
    }

    private val main = Handler(Looper.getMainLooper())
    private val timeline = AudioTimeline(8)
    private val handoffBuffer = ContinuousHandoffBuffer(timeline)
    private val metrics = PipelineMetrics()
    private val decodeQueue = ArrayBlockingQueue<DecodeMsg>(QUEUE_CAPACITY)
    private val decoderAlive = AtomicBoolean(false)

    private var serviceInstanceId: Long = 0L
    private var nextSampleIndex: Long = 0L
    private var captureThread: Thread? = null
    private var decoderThread: Thread? = null
    private var cachedPlaybackGuard: Boolean = true
    private var cachedSensitivity: WakeSensitivity = WakeSensitivity.BALANCED
    private var cachedChannelMode: FloatDecimator.ChannelMode = FloatDecimator.ChannelMode.AVERAGE
    private var cachedGainTrimDb: Int = 0
    private var cachedSourceId: String = MicCaptureSource.VOICE_RECOGNITION.id
    private var lastSettingsRefreshMs: Long = 0L

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action
            if (action == ACTION_PROBE_CAPTURE) {
                Thread(
                    {
                        val tok = MicCoordinator.acquireVoiceSession()
                        try {
                            if (MicCoordinator.waitForWakeRelease(2500L)) {
                                CaptureProfileSelector.runEmpiricalProbe(this@WakeService)
                            } else {
                                Log.w("TVProbe", "Timed out waiting for WakeService release")
                            }
                        } finally {
                            MicCoordinator.releaseVoiceSession(tok, 400L)
                        }
                    },
                    "TVProbeThread"
                ).start()
                return
            }
            MicCoordinator.onScreenStateChanged(action == Intent.ACTION_SCREEN_ON)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Hey TV", NotificationManager.IMPORTANCE_LOW)
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("TV Voice")
            .setContentText("Listening locally for Hey TV while the screen is on")
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, buildNotification())
        val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(ACTION_PROBE_CAPTURE)
        }
        registerReceiver(screenReceiver, filter)
        val interactive = getSystemService(PowerManager::class.java)?.isInteractive ?: true
        serviceInstanceId = MicCoordinator.onWakeServiceCreated(interactive)
        sharedHandoff = handoffBuffer

        decoderThread = Thread(::runPermanentDecoder, "TVWakeDecode").apply { start() }
        captureThread = Thread(::runCaptureLoop, "TVWake").apply { start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification())
        return START_STICKY
    }

    override fun onDestroy() {
        if (sharedHandoff === handoffBuffer) sharedHandoff = null
        setPendingFocusLease(null)
        handoffBuffer.resetToWake()
        MicCoordinator.onWakeServiceDestroyed(serviceInstanceId)
        decodeQueue.clear()
        decodeQueue.offer(DecodeMsg.Shutdown)
        decoderThread?.interrupt()
        captureThread?.interrupt()
        unregisterReceiver(screenReceiver)
        super.onDestroy()
    }

    private fun refreshCachedAudioSettingsIfNeeded(force: Boolean = false) {
        val nowMs = SystemClock.elapsedRealtime()
        if (!force && nowMs - lastSettingsRefreshMs < 2000L) return
        val loaded = VoiceSettingsStore(this).load()
        cachedPlaybackGuard = loaded.privacy.playbackGuard
        cachedSensitivity = loaded.micCalibration.wakeSensitivity()
        cachedChannelMode = loaded.micCalibration.channelMode()
        cachedGainTrimDb = loaded.micCalibration.gainTrimDb
        cachedSourceId = loaded.micCalibration.effectiveSource().id
        lastSettingsRefreshMs = nowMs
    }

    private fun isMediaPlaybackActive(): Boolean {
        val am = getSystemService(AudioManager::class.java) ?: return false
        if (am.isMusicActive) return true
        return try {
            am.activePlaybackConfigurations.any { cfg ->
                val usage = cfg.audioAttributes.usage
                usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME
            }
        } catch (_: RuntimeException) {
            false
        }
    }

    /** Single permanent thread owning the native [WakeDetector] from creation through close(). */
    private fun runPermanentDecoder() {
        try {
            WakeDetectorFactory.create(this).use { detector ->
                decoderAlive.set(true)
                while (MicCoordinator.isWakeServiceActive(serviceInstanceId)) {
                    val msg = try {
                        decodeQueue.poll(150L, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        if (!MicCoordinator.isWakeServiceActive(serviceInstanceId)) break
                        continue
                    } ?: continue

                    when (msg) {
                        DecodeMsg.Shutdown -> break

                        is DecodeMsg.Discontinuity -> {
                            detector.discontinuity(msg.firstSample, metrics)
                        }

                        is DecodeMsg.Frame -> {
                            if (!MicCoordinator.isWakeAttemptCurrent(serviceInstanceId, msg.attemptGen)) {
                                continue
                            }
                            val ageMs = maxOf(0L, SystemClock.elapsedRealtime() - msg.enqueuedAtMs)
                            metrics.recordQueueAgeMs(ageMs)

                            refreshCachedAudioSettingsIfNeeded()
                            val playbackActive = cachedPlaybackGuard && isMediaPlaybackActive()
                            val match = detector.feed(
                                msg.firstSample,
                                msg.pcm,
                                0,
                                msg.pcm.size,
                                metrics,
                                playbackActive,
                                cachedSensitivity
                            ) ?: continue
                            handleWakeMatch(msg, match)
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            Log.e("TVWake", "Permanent wake decoder failed", error)
            stopSelf()
        } finally {
            decoderAlive.set(false)
        }
    }

    private fun handleWakeMatch(msg: DecodeMsg.Frame, match: WakeDetector.Match) {
        val wakeEnd = if (match.endSampleIndex >= 0L) {
            match.endSampleIndex
        } else {
            msg.firstSample + msg.pcm.size / 2
        }
        val commit = handoffBuffer.beginPendingHandoff(
            wakeEndSampleIndex = wakeEnd,
            nowMs = SystemClock.elapsedRealtime(),
            handoffTimeoutMs = WAKE_HANDOFF_HOLD_MS,
            cooldownMs = WAKE_COOLDOWN_MS
        )
        if (commit == -2) {
            Log.i("TVWake", "Wake suppressed by cooldown (${match.label})")
            return
        }
        if (commit != 1) return

        Log.i("TVWake", "Wake committed (zero-gap continuous handoff, ${match.label})")
        val committedHandoffGen = handoffBuffer.currentHandoffGeneration()
        val sessionScope = VoiceSessionCoordinator.startSession()
        sessionScope.onCancel { handoffBuffer.resetToWakeIfGeneration(committedHandoffGen) }
        // Request transient exclusive AudioFocus immediately so cooperative players pause/duck.
        val lease = PlaybackFocusController.acquireForCommand(this)
        setPendingFocusLease(lease)
        sessionScope.onCancel { lease.close() }
        main.postDelayed(
            {
                synchronized(focusLock) {
                    if (pendingFocusLease === lease) {
                        pendingFocusLease = null
                        lease.close()
                    }
                }
            },
            WAKE_HANDOFF_HOLD_MS + 1000L
        )
        val expectedGen = msg.attemptGen
        main.post {
            if (!sessionScope.isCancelled() && MicCoordinator.isWakeLaunchValid(serviceInstanceId, expectedGen)) {
                Assistant.wake(this)
            }
        }
    }

    private fun runCaptureLoop() {
        while (MicCoordinator.isWakeServiceActive(serviceInstanceId) && !decoderAlive.get()) {
            SystemClock.sleep(100L)
        }
        while (MicCoordinator.isWakeServiceActive(serviceInstanceId) && decoderAlive.get()) {
            if (!MicCoordinator.canWakeListen(serviceInstanceId)) {
                SystemClock.sleep(150L)
                continue
            }
            try {
                monitorOnce()
            } catch (error: RuntimeException) {
                Log.w("TVWake", "Microphone unavailable", error)
                SystemClock.sleep(2000L)
            }
        }
    }

    /** Single-owner continuous capture loop on built-in mic (zero reopen gap for hands-free commands). */
    private fun monitorOnce() {
        val attempt = MicCoordinator.beginWakeRecording(serviceInstanceId)
        if (attempt < 0L) return

        handoffBuffer.resetToWake()
        decodeQueue.clear()
        timeline.reset(nextSampleIndex)
        postDiscontinuity(attempt, nextSampleIndex)

        var input: AudioRecord? = null
        var effects: CaptureProfileSelector.AttachedEffects? = null
        var useFloat48kStereo = false
        try {
            refreshCachedAudioSettingsIfNeeded(force = true)
            val activeSource = MicCaptureSource.fromId(cachedSourceId)
            val pair = openBestRecorder(activeSource)
            input = pair.first
            useFloat48kStereo = pair.second
            effects = CaptureProfileSelector.attachForRecord(input, "TVWake")

            val builtIn = getSystemService(AudioManager::class.java)
                ?.getDevices(AudioManager.GET_DEVICES_INPUTS)
                ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
            if (builtIn != null && !input.setPreferredDevice(builtIn)) {
                Log.w("TVWake", "setPreferredDevice(TYPE_BUILTIN_MIC) returned false")
            }
            if (!MicCoordinator.isWakeAttemptCurrent(serviceInstanceId, attempt)) return
            input.startRecording()
            if (input.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("AudioRecord failed to start recording")
            }
            Log.i(
                "TVWake",
                "Listening (continuous single-owner engine, mode=${if (useFloat48kStereo) "48kHz-stereo-FLOAT" else "16kHz-mono-PCM16"}, src=${activeSource.id}, ch=${cachedChannelMode.id}, trim=${cachedGainTrimDb}dB, sens=${cachedSensitivity.id})"
            )

            val audio = ByteArray(BLOCK_BYTES)
            val floatBuf48k = if (useFloat48kStereo) FloatArray(9600) else null
            val decimated16k = if (useFloat48kStereo) DoubleArray(1600) else null
            val decimator = if (useFloat48kStereo) FloatDecimator() else null
            val frontend = AudioFrontend(builtIn = true).apply { setGainTrimDb(cachedGainTrimDb.toDouble()) }
            var badRoute = 0
            var blocks = 0
            var peakRaw = 0.0
            var wasRoutingToWake = true

            while (decoderAlive.get() && MicCoordinator.isWakeAttemptCurrent(serviceInstanceId, attempt)) {
                refreshCachedAudioSettingsIfNeeded()
                if (cachedSourceId != activeSource.id) {
                    Log.i(
                        "TVWake",
                        "Capture source changed (${activeSource.id} -> $cachedSourceId); reopening recorder"
                    )
                    break
                }
                frontend.setGainTrimDb(cachedGainTrimDb.toDouble())
                val samples: Int
                val count: Int
                if (useFloat48kStereo && floatBuf48k != null && decimated16k != null && decimator != null) {
                    val nFloats = input.read(floatBuf48k, 0, floatBuf48k.size, AudioRecord.READ_BLOCKING)
                    if (!MicCoordinator.isWakeAttemptCurrent(serviceInstanceId, attempt)) break
                    if (nFloats <= 0) throw IllegalStateException("Audio float read $nFloats")
                    samples = decimator.decimate48kTo16k(floatBuf48k, nFloats, 2, decimated16k, cachedChannelMode)
                    count = samples * 2
                } else {
                    count = input.read(audio, 0, audio.size)
                    if (!MicCoordinator.isWakeAttemptCurrent(serviceInstanceId, attempt)) break
                    if (count <= 0) throw IllegalStateException("Audio read $count")
                    samples = count / 2
                }

                val route = input.routedDevice
                if (route == null || route.type != AudioDeviceInfo.TYPE_BUILTIN_MIC) {
                    if (++badRoute == 1) {
                        Log.w(
                            "TVWake",
                            "Unexpected audio route: ${if (route == null) "null" else "${route.productName} type=${route.type}"}"
                        )
                    }
                    if (badRoute >= MAX_BAD_ROUTE_BLOCKS) {
                        throw IllegalStateException("Audio route stuck off built-in mic")
                    }
                    frontend.reset()
                    decimator?.reset()
                    handoffBuffer.resetToWake()
                    decodeQueue.clear()
                    nextSampleIndex += samples
                    timeline.reset(nextSampleIndex)
                    postDiscontinuity(attempt, nextSampleIndex)
                    continue
                }
                badRoute = 0
                if (samples <= 0) continue

                val blockStartSample = nextSampleIndex
                nextSampleIndex += samples
                metrics.captureSamples.addAndGet(samples.toLong())

                val rawRms = if (useFloat48kStereo && decimated16k != null) {
                    frontend.processFloat(decimated16k, samples, audio, 0)
                } else {
                    frontend.process(audio, 0, count)
                }
                peakRaw = maxOf(peakRaw, rawRms)
                val routeToWake = handoffBuffer.onCapturedFrame(
                    firstSample = blockStartSample,
                    pcm = audio,
                    offset = 0,
                    length = count,
                    rawRms = rawRms,
                    noiseRms = frontend.currentNoiseRms(),
                    speechRms = frontend.currentSpeechRms(),
                    gain = frontend.currentGain(),
                    nowMs = SystemClock.elapsedRealtime()
                )

                if (routeToWake) {
                    if (!wasRoutingToWake) {
                        decodeQueue.clear()
                        postDiscontinuity(attempt, blockStartSample)
                        wasRoutingToWake = true
                    }
                    enqueueFrameLosslessDiscontinuity(attempt, blockStartSample, audio.copyOf(count))
                } else {
                    wasRoutingToWake = false
                }

                if (++blocks == 100) {
                    metrics.logAndResetWindow(
                        peakRawRms = peakRaw,
                        noiseRms = frontend.currentNoiseRms(),
                        speechRms = frontend.currentSpeechRms(),
                        gain = frontend.currentGain(),
                        queueDepth = decodeQueue.size
                    )
                    blocks = 0
                    peakRaw = 0.0
                }
            }
        } finally {
            handoffBuffer.resetToWake()
            effects?.close()
            input?.let { runCatching { it.release() } }
            MicCoordinator.notifyWakeReleased()
        }
    }

    /**
     * Prefers native 48 kHz STEREO PCM_FLOAT via Android Audio HAL (full 24-bit/float ADC headroom
     * + dual-mic SNR gain), falling back to standard 16 kHz MONO PCM_16BIT on any device.
     */
    private fun openBestRecorder(preferredSource: MicCaptureSource): Pair<AudioRecord, Boolean> {
        val androidSrc = MicCalibrationManager.toAndroidAudioSource(preferredSource)
        val candidateSources = if (androidSrc == MediaRecorder.AudioSource.VOICE_RECOGNITION) {
            intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION)
        } else {
            intArrayOf(androidSrc, MediaRecorder.AudioSource.VOICE_RECOGNITION)
        }
        val minFloatBuf = AudioRecord.getMinBufferSize(
            48000,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_FLOAT
        )
        if (minFloatBuf > 0) {
            for (src in candidateSources) {
                runCatching {
                    val candidate = AudioRecord.Builder()
                        .setAudioSource(src)
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(48000)
                                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                                .build()
                        )
                        .setBufferSizeInBytes(maxOf(minFloatBuf * 2, 48000 * 2 * 4 / 2))
                        .build()
                    if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                        return candidate to true
                    }
                    candidate.release()
                }
            }
        }
        for (src in candidateSources) {
            val fallback = AudioRecord(
                src,
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                32768
            )
            if (fallback.state == AudioRecord.STATE_INITIALIZED) {
                return fallback to false
            }
            fallback.release()
        }
        throw IllegalStateException("AudioRecord failed to initialize")
    }

    private fun postDiscontinuity(attempt: Long, sampleIndex: Long) {
        val msg = DecodeMsg.Discontinuity(attempt, sampleIndex)
        if (!decodeQueue.offer(msg)) {
            decodeQueue.clear()
            decodeQueue.offer(msg)
        }
    }

    private fun enqueueFrameLosslessDiscontinuity(attempt: Long, firstSample: Long, pcm: ByteArray) {
        val now = SystemClock.elapsedRealtime()
        val frame = DecodeMsg.Frame(attempt, firstSample, now, pcm)
        if (decodeQueue.offer(frame)) return
        // On overflow, clear stale audio and insert an explicit discontinuity so decoders never stitch gaps.
        var droppedFrames = 0
        while (true) {
            val old = decodeQueue.poll() ?: break
            if (old is DecodeMsg.Frame) {
                metrics.droppedSamples.addAndGet((old.pcm.size / 2).toLong())
                droppedFrames++
            }
        }
        Log.w("TVWake", "Decoder queue overflow; dropped $droppedFrames frames")
        decodeQueue.offer(DecodeMsg.Discontinuity(attempt, firstSample))
        decodeQueue.offer(frame)
    }

    companion object {
        private const val CHANNEL_ID = "wake"
        private const val NOTIFICATION_ID = 1
        private const val WAKE_COOLDOWN_MS = 2000L
        private const val WAKE_HANDOFF_HOLD_MS = 3000L
        private const val BLOCK_BYTES = 3200 // 100 ms @ 16 kHz mono PCM16
        private const val MAX_BAD_ROUTE_BLOCKS = 30
        private const val QUEUE_CAPACITY = 24 // Max 2.4 s latency bound
        private const val ACTION_PROBE_CAPTURE = "local.tvvoice.PROBE_CAPTURE"

        @Volatile
        private var sharedHandoff: ContinuousHandoffBuffer? = null

        @Volatile
        private var pendingFocusLease: PlaybackFocusController.FocusLease? = null
        private val focusLock = Any()

        internal fun isRunning(): Boolean = sharedHandoff != null

        internal fun ensureStarted(context: Context) {
            if (isRunning()) return
            if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            if (!VoiceSettingsStore(context).load().privacy.handsFreeWake) return
            try {
                context.startForegroundService(Intent(context, WakeService::class.java))
            } catch (err: IllegalStateException) {
                Log.w("TVWake", "Deferred WakeService start: ${err.message}")
            }
        }

        internal fun attachHandsFreeSession(maxCommandDurationMs: Long): ContinuousHandoffBuffer.AttachedSession? =
            sharedHandoff?.attach(SystemClock.elapsedRealtime(), maxCommandDurationMs)

        internal fun claimPendingFocusLease(): PlaybackFocusController.FocusLease? = synchronized(focusLock) {
            val lease = pendingFocusLease
            pendingFocusLease = null
            lease
        }

        private fun setPendingFocusLease(lease: PlaybackFocusController.FocusLease?) {
            val old = synchronized(focusLock) {
                val prev = pendingFocusLease
                pendingFocusLease = lease
                prev
            }
            old?.close()
        }
    }
}
