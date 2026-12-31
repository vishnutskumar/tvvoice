package local.tvvoice

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.LinearLayout
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Translucent Android TV Voice overlay coordinating audio capture, parallel screen snapshot,
 * backend communication, TTS clarification, and SOLID action execution.
 */
class Voice : Activity() {
    private class CaptureException(message: String) : IOException(message)

    private val snapshotPool: ExecutorService = Executors.newSingleThreadExecutor()
    private val screenController = ScreenController()
    private lateinit var voiceClient: VoiceClient

    private lateinit var button: Button
    private lateinit var meter: VoiceWaveView
    private lateinit var panel: CornerOverlayLayout

    private var session: String = UUID.randomUUID().toString()
    private var speech: TextToSpeech? = null
    private var speechReady: Boolean = false
    private var speechFailed: Boolean = false
    private var pendingQuestion: String? = null
    private var deferredSpeech: String? = null
    private var utteranceId: String? = null
    private var awaitingPermission: Boolean = false

    @Volatile
    private var recording: Any? = null

    @Volatile
    private var activeSessionScope: VoiceSessionCoordinator.SessionScope? = null

    @Volatile
    private var capturingAudio: Boolean = false

    @Volatile
    private var activeMicToken: Long = 0L

    private val inFlightConn = AtomicReference<HttpURLConnection?>()

    @Volatile
    private var released: Boolean = false

    @Volatile
    private var tap: Boolean = false

    @Volatile
    private var fromWake: Boolean = false

    private var pressedAt: Long = 0L
    private var held: Boolean = false

    private val listenAgain = Runnable {
        if (pendingQuestion == null || isFinishing || isDestroyed) return@Runnable
        speech?.stop()
        pendingQuestion = null
        deferredSpeech = null
        tap = true
        released = false
        held = true
        capture()
    }

    private val dismiss = Runnable {
        if (recording != null || awaitingPermission || pendingQuestion != null) return@Runnable
        if (ValueAnimator.areAnimatorsEnabled()) {
            panel.animate().alpha(0f).translationY(dp(6).toFloat()).setDuration(160L).withEndAction(::finish)
        } else {
            finish()
        }
    }

    private fun hideOverlayOnly() {
        panel.removeCallbacks(dismiss)
        panel.animate().cancel()
        panel.visibility = View.INVISIBLE
    }

    private fun finishImmediate() {
        panel.removeCallbacks(dismiss)
        panel.removeCallbacks(listenAgain)
        panel.animate().cancel()
        VoiceSessionCoordinator.finishSession(activeSessionScope)
        activeSessionScope = null
        releaseMicOwnership()
        finish()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (recording != null || pendingQuestion != null || activeSessionScope != null) {
                if (!VoiceSessionCoordinator.cancelActive()) {
                    cancelOverlayLocally()
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun cancelOverlayLocally() {
        recording = null
        capturingAudio = false
        pendingQuestion = null
        deferredSpeech = null
        utteranceId = null
        speech?.stop()
        cancelInFlightRequest()
        releaseMicOwnership()
        finishImmediate()
    }

    private fun releaseMicOwnership() {
        val token = activeMicToken
        activeMicToken = 0L
        if (token != 0L) {
            MicCoordinator.releaseVoiceSession(token, RESUME_SETTLE_MS)
        }
    }

    private fun cancelInFlightRequest() {
        val conn = inFlightConn.getAndSet(null) ?: return
        Thread({ runCatching { conn.disconnect() } }, "TVVoiceCancel").start()
    }

    private fun ask(question: String) {
        window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        // Pause wake during TTS playback so the TV speaker does not self-trigger.
        activeMicToken = MicCoordinator.acquireVoiceSession()
        pendingQuestion = question
        val id = UUID.randomUUID().toString()
        utteranceId = id
        show(VoiceStage.WAITING, question)
        val watchdogMs = (3000L + question.length * 90L).coerceIn(4500L, 20000L)
        val tts = speech
        if (speechReady && tts != null) {
            deferredSpeech = null
            if (tts.speak(question, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.SUCCESS) {
                panel.postDelayed(listenAgain, watchdogMs)
                return
            }
        } else if (!speechFailed) {
            deferredSpeech = question
            panel.postDelayed(listenAgain, watchdogMs)
            return
        }
        panel.postDelayed(listenAgain, 2200L)
    }

    private fun afterSpeech(id: String?) {
        runOnUiThread {
            if (id == null || id != utteranceId || pendingQuestion == null) return@runOnUiThread
            panel.removeCallbacks(listenAgain)
            panel.postDelayed(listenAgain, 350L)
        }
    }

    private fun dp(size: Int): Int = (size * resources.displayMetrics.density).roundToInt()

    private fun show(stage: VoiceStage, text: String) {
        panel.removeCallbacks(dismiss)
        meter.stage = stage
        meter.invalidate()
        button.text = text
        if (button.isLaidOut && ValueAnimator.areAnimatorsEnabled()) {
            button.translationY = dp(4).toFloat()
            button.alpha = 0.55f
            button.animate().translationY(0f).alpha(1f).setDuration(150L)
        }
        if (held && (stage == VoiceStage.RESULT || stage == VoiceStage.RETRY)) {
            panel.postDelayed(dismiss, if (stage == VoiceStage.RETRY) 4500L else 2200L)
        }
    }

    override fun onStart() {
        super.onStart()
        val handsFreeEnabled = VoiceSettingsStore(this).load().privacy.handsFreeWake
        if (handsFreeEnabled &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            try {
                startForegroundService(Intent(this, WakeService::class.java))
            } catch (err: IllegalStateException) {
                Log.w("TVVoice", "Could not start WakeService in onStart", err)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        voiceClient = VoiceClient(this)
        speech = TextToSpeech(this) { status ->
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (status != TextToSpeech.SUCCESS) {
                    speechFailed = true
                    return@runOnUiThread
                }
                val tts = speech ?: return@runOnUiThread
                speechReady = tts.setLanguage(Locale.US) >= 0
                tts.setOnUtteranceProgressListener(
                    object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit

                        override fun onDone(utteranceId: String?) = afterSpeech(utteranceId)

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) = afterSpeech(utteranceId)
                    }
                )
                val queued = deferredSpeech
                val id = utteranceId
                if (speechReady && queued != null && pendingQuestion != null && id != null) {
                    deferredSpeech = null
                    tts.speak(queued, TextToSpeech.QUEUE_FLUSH, null, id)
                }
            }
        }

        window.setBackgroundDrawableResource(android.R.color.transparent)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setGravity(Gravity.BOTTOM or Gravity.RIGHT)
        val screenWidth = resources.displayMetrics.widthPixels
        window.setLayout(minOf(dp(620), screenWidth), dp(210))

        panel = CornerOverlayLayout(this).apply {
            gravity = Gravity.BOTTOM or Gravity.RIGHT
            setPadding(dp(130), 0, dp(58), dp(36))
        }
        meter = VoiceWaveView(this)
        button = Button(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(0, 0, dp(14), 0)
            setTextColor(0xfff3f8fb.toInt())
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            minHeight = dp(56)
            isAllCaps = false
            gravity = Gravity.RIGHT or Gravity.CENTER_VERTICAL
            text = "Press OK to speak"
            textSize = 20f
        }
        panel.addView(button, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(meter, LinearLayout.LayoutParams(dp(56), dp(56)))
        setContentView(panel)

        if (ValueAnimator.areAnimatorsEnabled()) {
            meter.scaleX = 0.2f
            meter.scaleY = 0.2f
            meter.animate().scaleX(1f).scaleY(1f).setDuration(180L).setInterpolator(DecelerateInterpolator(2f))
            panel.alpha = 0f
            panel.translationY = dp(10).toFloat()
            panel.animate().alpha(1f).translationY(0f).setDuration(190L).setInterpolator(DecelerateInterpolator(2f))
        }

        button.requestFocus()
        button.setOnClickListener {
            if (pendingQuestion != null) {
                startHold(Intent().putExtra("native", true).putExtra("from_wake", fromWake))
            } else if (recording == null && !awaitingPermission) {
                held = false
                fromWake = false
                capture()
            }
        }
        if (intent?.action == Intent.ACTION_ASSIST) {
            startHold(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_ASSIST) {
            startHold(intent)
        }
        if (intent.action == ACTION_RELEASE && held && recording != null) {
            if (SystemClock.elapsedRealtime() - pressedAt < 420L) {
                tap = true
            } else {
                released = true
            }
        }
    }

    private fun startHold(intent: Intent) {
        if (awaitingPermission) return
        val wakeTrigger = intent.getBooleanExtra("from_wake", false)
        if (recording != null) {
            if (capturingAudio) return
            // Barge-in interrupt while waiting on backend processing.
            Log.i("TVVoice", "Barge-in interrupt: cancelling in-flight request")
            recording = null
            cancelInFlightRequest()
            releaseMicOwnership()
            session = UUID.randomUUID().toString()
        } else if (pendingQuestion != null) {
            panel.removeCallbacks(listenAgain)
            pendingQuestion = null
            deferredSpeech = null
            speech?.stop()
            if (wakeTrigger) session = UUID.randomUUID().toString()
        } else {
            session = UUID.randomUUID().toString()
        }
        held = true
        pressedAt = SystemClock.elapsedRealtime()
        released = false
        tap = intent.getBooleanExtra("native", false)
        fromWake = wakeTrigger
        if (fromWake && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        }
        capture()
    }

    override fun onStop() {
        recording = null
        capturingAudio = false
        cancelInFlightRequest()
        awaitingPermission = false
        pendingQuestion = null
        deferredSpeech = null
        utteranceId = null
        speech?.stop()
        panel.removeCallbacks(listenAgain)
        panel.removeCallbacks(dismiss)
        panel.animate().cancel()
        releaseMicOwnership()
        if (held) {
            finish()
        } else {
            show(VoiceStage.READY, "Press OK to speak")
        }
        super.onStop()
    }

    override fun onDestroy() {
        snapshotPool.shutdownNow()
        speech?.shutdown()
        releaseMicOwnership()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 1 || !awaitingPermission || isFinishing || isDestroyed) return
        awaitingPermission = false
        if (grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { startForegroundService(Intent(this, WakeService::class.java)) }
            capture()
        } else {
            show(VoiceStage.RETRY, "Microphone permission required")
        }
    }

    private fun capture() {
        if (recording != null || awaitingPermission) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            awaitingPermission = true
            show(VoiceStage.WAITING, "Allow microphone access")
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }

        val attempt = Any()
        val handsFree = fromWake
        val sessionScope = if (handsFree) {
            VoiceSessionCoordinator.currentActive() ?: VoiceSessionCoordinator.startSession()
        } else {
            VoiceSessionCoordinator.startSession()
        }
        activeSessionScope = sessionScope
        val sessionConnRef = AtomicReference<HttpURLConnection?>(null)
        val liveSession = if (handsFree) WakeService.attachHandsFreeSession(14000L) else null
        val micToken = if (liveSession == null) MicCoordinator.acquireVoiceSession() else 0L
        recording = attempt
        capturingAudio = true
        activeMicToken = micToken
        val conversation = session
        sessionScope.onCancel {
            liveSession?.close()
            sessionConnRef.getAndSet(null)?.let { conn ->
                Thread({ runCatching { conn.disconnect() } }, "TVVoiceCancel").start()
            }
            runOnUiThread {
                if (recording === attempt || activeSessionScope === sessionScope) {
                    cancelOverlayLocally()
                }
            }
        }

        panel.visibility = View.VISIBLE
        if (panel.isLaidOut) {
            panel.animate().cancel()
            panel.alpha = 1f
            panel.translationY = 0f
        }
        meter.target = 0f
        meter.level = 0f
        show(VoiceStage.RECORDING, if (liveSession != null) "Listening · TV mic" else "Listening…")

        val settings = VoiceSettingsStore(this).load()
        val privacy = settings.privacy
        // Capture foreground UI tree and/or screenshot strictly per user PrivacyPolicy.
        val screenFuture = snapshotPool.submit<ScreenController.Snapshot?> {
            screenController.captureSnapshot(
                includeUiTree = privacy.shareUiTree,
                includeScreenshot = privacy.shareScreenshots
            )
        }

        Thread(
            {
                val focusLease = WakeService.claimPendingFocusLease()
                    ?: PlaybackFocusController.acquireForCommand(this)
                sessionScope.onCancel { focusLease.close() }
                try {
                    val data = focusLease.use {
                        if (liveSession != null) {
                            try {
                                recordFromContinuous(liveSession, attempt)
                            } finally {
                                liveSession.close() // Instant return to WAKE mode for barge-in.
                                if (recording === attempt) capturingAudio = false
                            }
                        } else {
                            if (!MicCoordinator.waitForWakeRelease(WAKE_RELEASE_TIMEOUT_MS)) {
                                throw CaptureException("Microphone busy — try again")
                            }
                            if (recording !== attempt || sessionScope.isCancelled()) return@Thread

                            val handoff = if (handsFree) MicCoordinator.consumeHandoffPcm(micToken) else ByteArray(0)
                            val recorded = try {
                                record(attempt, handsFree, hasHandoffSpeech = handoff.size >= 3200)
                            } finally {
                                if (recording === attempt) capturingAudio = false
                                if (activeMicToken == micToken) activeMicToken = 0L
                                MicCoordinator.releaseMicForProcessing(micToken)
                            }
                            concatPcm(handoff, recorded)
                        }
                    }
                    if (recording !== attempt || sessionScope.isCancelled()) return@Thread

                    if (data.size < 6400) {
                        throw CaptureException("Hold the button while speaking")
                    }

                    runOnUiThread {
                        if (recording === attempt &&
                            !sessionScope.isCancelled()
                        ) {
                            show(VoiceStage.WAITING, "Working on it…")
                        }
                    }

                    val registry = AppCapabilityRegistry.discover(this)
                    val screenSnapshot = runCatching { screenFuture.get(300L, TimeUnit.MILLISECONDS) }.getOrNull()
                    if (recording !== attempt || sessionScope.isCancelled()) return@Thread

                    val settingsStore = VoiceSettingsStore(this)
                    val pipeline = VoicePipelineFactory.create(
                        context = this,
                        settings = settings,
                        store = settingsStore,
                        voiceClient = voiceClient,
                        registry = registry,
                        screen = screenController
                    )
                    val turnOutcome = pipeline.executeTurn(
                        request = VoiceTurnRequest(
                            pcm16 = data,
                            sessionId = conversation,
                            registry = registry,
                            screenSnapshot = screenSnapshot,
                            privacy = privacy
                        ),
                        scope = sessionScope,
                        callbacks = object : VoiceTurnCallbacks {
                            override val activeConnectionRef: AtomicReference<HttpURLConnection?> = sessionConnRef

                            override fun onStatus(text: String) {
                                runOnUiThread {
                                    if (recording === attempt && !sessionScope.isCancelled()) {
                                        show(VoiceStage.WAITING, text)
                                    }
                                }
                            }

                            override fun dismissOverlay() {
                                if (pipeline is StandaloneVoicePipeline) {
                                    // Keep activeSessionScope alive so Remote Back cancels multi-step agent loops.
                                    runOnUiThread { hideOverlayOnly() }
                                } else {
                                    runOnUiThread { finishImmediate() }
                                }
                            }
                        }
                    )

                    runOnUiThread {
                        if (recording !== attempt || sessionScope.isCancelled()) return@runOnUiThread
                        recording = null
                        when (turnOutcome) {
                            VoiceTurnOutcome.Cancelled -> return@runOnUiThread

                            is VoiceTurnOutcome.AskUser -> {
                                ask(turnOutcome.question)
                                return@runOnUiThread
                            }

                            is VoiceTurnOutcome.Failed -> {
                                VoiceSessionCoordinator.finishSession(sessionScope)
                                if (activeSessionScope === sessionScope) activeSessionScope = null
                                show(VoiceStage.RETRY, turnOutcome.message)
                            }

                            is VoiceTurnOutcome.Completed -> {
                                VoiceSessionCoordinator.finishSession(sessionScope)
                                if (activeSessionScope === sessionScope) activeSessionScope = null
                                if (turnOutcome.summary.isEmpty()) {
                                    finish()
                                } else {
                                    show(VoiceStage.RESULT, turnOutcome.summary)
                                }
                            }

                            is VoiceTurnOutcome.DeferredAction -> {
                                VoiceSessionCoordinator.finishSession(sessionScope)
                                if (activeSessionScope === sessionScope) activeSessionScope = null
                                show(VoiceStage.RESULT, turnOutcome.transcript)
                                val execErr = registry.execute(
                                    context = this,
                                    action = turnOutcome.action,
                                    actionData = turnOutcome.actionData,
                                    screen = screenController,
                                    dpadDispatcher = voiceClient::sendDpad,
                                    dismissOverlay = ::finishImmediate
                                )
                                if (!execErr.isNullOrEmpty()) {
                                    show(VoiceStage.RETRY, execErr)
                                }
                            }
                        }
                    }
                } catch (error: Exception) {
                    runOnUiThread {
                        if (recording !== attempt || sessionScope.isCancelled()) return@runOnUiThread
                        Log.e("TVVoice", "Capture/request failed", error)
                        recording = null
                        capturingAudio = false
                        VoiceSessionCoordinator.finishSession(sessionScope)
                        if (activeSessionScope === sessionScope) activeSessionScope = null
                        if (activeMicToken == micToken) activeMicToken = 0L
                        MicCoordinator.releaseVoiceSession(micToken, RESUME_SETTLE_MS)
                        show(VoiceStage.RETRY, formatError(error))
                    }
                } finally {
                    MicCoordinator.releaseVoiceSession(micToken, RESUME_SETTLE_MS)
                }
            },
            "TVVoiceCapture"
        ).start()
    }

    private fun newEndpointDetector(attempt: Any): SmartEndpointDetector? {
        if (!tap) return null
        val scope = activeSessionScope
        val useLanPartial = VoiceSettingsStore(this).load().backend is VoiceBackendConfig.LanRelay
        return SmartEndpointDetector(
            transport = if (useLanPartial) {
                { pcm, len ->
                    voiceClient.sendPartial(pcm, len, scope)
                        ?.let { SmartEndpointDetector.PartialResult(it.text, it.state) }
                }
            } else {
                null
            },
            listener = { liveText ->
                runOnUiThread {
                    if (recording === attempt && meter.stage == VoiceStage.RECORDING) {
                        button.text = liveText
                    }
                }
            },
            clockMs = SystemClock::elapsedRealtime,
            logger = { msg -> Log.i("TVVoice", msg) }
        )
    }

    private fun updateMeter(data: ByteArray, start: Int, count: Int, frontend: AudioFrontend, attempt: Any): Double {
        val rawRms = frontend.process(data, start, count)
        val amplitude = normalizeAmplitude(rawRms, frontend.currentNoiseRms(), frontend.currentSpeechRms())
        runOnUiThread {
            if (recording === attempt) meter.sample(amplitude)
        }
        return rawRms
    }

    private fun isRemoteMic(input: AudioDeviceInfo?): Boolean {
        if (input == null || !input.isSource) return false
        val type = input.type
        if (type == AudioDeviceInfo.TYPE_BUILTIN_MIC || type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX) {
            return false
        }
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET) {
            return true
        }
        val name = input.productName?.toString()?.lowercase(Locale.ROOT).orEmpty()
        return name.contains("remote") || name.contains("rcu") || name.contains("bt_rc")
    }

    private fun preferredRemote(): AudioDeviceInfo? = getSystemService(AudioManager::class.java)
        ?.getDevices(AudioManager.GET_DEVICES_INPUTS)
        ?.firstOrNull(::isRemoteMic)

    private fun preferredBuiltIn(): AudioDeviceInfo? = getSystemService(AudioManager::class.java)
        ?.getDevices(AudioManager.GET_DEVICES_INPUTS)
        ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }

    private fun reportRoute(input: AudioDeviceInfo, attempt: Any) {
        val source = when {
            isRemoteMic(input) -> "Remote mic"
            input.type == AudioDeviceInfo.TYPE_BUILTIN_MIC -> "TV mic"
            else -> "Audio input"
        }
        Log.i("TVVoice", "$source / ${input.productName} type ${input.type}")
        runOnUiThread {
            if (recording === attempt && meter.stage == VoiceStage.RECORDING) {
                button.text = "Listening · $source"
            }
        }
    }

    @Throws(IOException::class)
    private fun recordFromContinuous(session: ContinuousHandoffBuffer.AttachedSession, attempt: Any): ByteArray {
        val vad = MicroVad.openOrFallback(this, builtInMic = true)
        val endpoint = newEndpointDetector(attempt)
        try {
            val data = ByteArray(384000) // 12.0 s @ 16 kHz mono PCM16
            var offset = 0
            var speechStarted = false
            var lastSpeech = 0
            if (session.prefixPcm.isNotEmpty()) {
                val pLen = minOf(session.prefixPcm.size, data.size) and 1.inv()
                System.arraycopy(session.prefixPcm, 0, data, 0, pLen)
                offset = pLen
                if (vad is MicroVad && pLen >= 3200 && vad.isSpeech(data, 0, pLen)) {
                    speechStarted = true
                    lastSpeech = offset
                    endpoint?.onSpeechActive()
                }
            }
            var peakBoosted = 0.0
            var emptyPolls = 0

            while (recording === attempt && offset < data.size && (!held || !released)) {
                val chunk = try {
                    session.poll(150L)
                } catch (_: InterruptedException) {
                    break
                }
                if (recording !== attempt) return ByteArray(0)
                if (chunk == null) {
                    if (++emptyPolls >= 15) {
                        throw CaptureException("TV microphone stream interrupted")
                    }
                    continue
                }
                emptyPolls = 0
                val copyLen = minOf(chunk.pcm.size, data.size - offset) and 1.inv()
                if (copyLen <= 0) break
                System.arraycopy(chunk.pcm, 0, data, offset, copyLen)
                val startOff = offset
                offset += copyLen
                peakBoosted = maxOf(peakBoosted, chunk.rawRms * chunk.gain)

                val amplitude = normalizeAmplitude(chunk.rawRms, chunk.noiseRms, chunk.speechRms)
                runOnUiThread {
                    if (recording === attempt) meter.sample(amplitude)
                }

                if (vad.isSpeech(data, startOff, copyLen, chunk.rawRms, chunk.noiseRms)) {
                    speechStarted = true
                    lastSpeech = offset
                    endpoint?.onSpeechActive()
                }

                if (tap && endpoint != null) {
                    val totalMs = (offset * 1000L) / 32000L
                    val silenceMs = if (speechStarted) ((offset - lastSpeech) * 1000L) / 32000L else 0L
                    endpoint.updateAudio(data, offset, speechStarted, silenceMs)
                    if (endpoint.shouldStop(speechStarted, totalMs, silenceMs)) break
                }
            }
            if (recording !== attempt) return ByteArray(0)
            if (session.hasOverflowed()) {
                Log.w("TVVoice", "Continuous capture experienced queue overflow discontinuity")
                throw CaptureException("Audio stream interrupted — please try again")
            }
            Log.i("TVVoice", "Continuous zero-gap capture bytes=$offset peakBoosted=${peakBoosted.roundToLong()}")
            return data.copyOf(offset)
        } finally {
            endpoint?.close()
            vad.close()
        }
    }

    @Throws(IOException::class)
    private fun record(attempt: Any, handsFree: Boolean, hasHandoffSpeech: Boolean): ByteArray {
        if (handsFree) {
            val builtIn = preferredBuiltIn() ?: throw CaptureException("TV microphone unavailable")
            return recordFrom(builtIn, attempt, requireBuiltIn = true, hasHandoffSpeech = hasHandoffSpeech)
        }
        val preferred = preferredRemote()
        if (preferred != null) {
            try {
                return recordFrom(preferred, attempt, requireBuiltIn = false, hasHandoffSpeech = false)
            } catch (silentOrRejected: CaptureException) {
                Log.w("TVVoice", "Remote mic failed/silent, falling back to TV mic", silentOrRejected)
                preferredBuiltIn()?.let {
                    return recordFrom(it, attempt, requireBuiltIn = false, hasHandoffSpeech = false)
                }
            }
        }
        return recordFrom(preferredBuiltIn(), attempt, requireBuiltIn = false, hasHandoffSpeech = false)
    }

    @Throws(IOException::class)
    private fun recordFrom(
        preferred: AudioDeviceInfo?,
        attempt: Any,
        requireBuiltIn: Boolean,
        hasHandoffSpeech: Boolean
    ): ByteArray {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val format = AudioFormat.ENCODING_PCM_16BIT
        val size = AudioRecord.getMinBufferSize(16000, channel, format)
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            16000,
            channel,
            format,
            maxOf(8192, size)
        )
        var effects: CaptureProfileSelector.AttachedEffects? = null
        val neuralVad = MicroVad.tryOpen(this)
        val endpoint = newEndpointDetector(attempt)
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                throw CaptureException("Microphone initialization failed")
            }
            effects = CaptureProfileSelector.attachForRecord(recorder, "TVVoice")
            if (preferred != null && !recorder.setPreferredDevice(preferred)) {
                if (requireBuiltIn || isRemoteMic(preferred)) {
                    throw CaptureException("Preferred microphone rejected")
                }
            }
            if (recording !== attempt) return ByteArray(0)
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw CaptureException("Microphone unavailable")
            }

            var lastRoute = -1
            var frontend: AudioFrontend? = null
            var lastBuiltIn = false
            val data = ByteArray(if (held) 384000 else 256000)
            var offset = 0
            var lastSpeech = 0
            var consecutiveSpeech = 0
            var speechStarted = hasHandoffSpeech
            var badBuiltInReads = 0
            var peakRaw = 0.0
            var peakBoosted = 0.0

            while (recording === attempt && offset < data.size && (!held || !released)) {
                val read = recorder.read(data, offset, minOf(640, data.size - offset))
                if (recording !== attempt) return ByteArray(0)
                if (read <= 0) throw CaptureException("Microphone read failed")

                val input = recorder.routedDevice
                val builtIn = input != null && input.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
                if (requireBuiltIn && !builtIn) {
                    if (++badBuiltInReads >= 10) {
                        throw CaptureException("TV microphone route unavailable")
                    }
                    continue
                }
                badBuiltInReads = 0

                val activeFrontend = if (frontend == null || builtIn != lastBuiltIn) {
                    lastBuiltIn = builtIn
                    AudioFrontend(builtIn).also { frontend = it }
                } else {
                    frontend
                }
                val rawRms = updateMeter(data, offset, read, activeFrontend, attempt)
                peakRaw = maxOf(peakRaw, rawRms)
                peakBoosted = maxOf(peakBoosted, rawRms * activeFrontend.currentGain())
                offset += read

                // If a BT remote emits digital silence for 1.5 s, fall back to built-in TV mic.
                if (!builtIn && !requireBuiltIn && preferred != null && isRemoteMic(preferred) &&
                    offset >= 48000 && peakRaw < 5.0
                ) {
                    throw CaptureException("Remote mic silent")
                }

                val frameHasSpeech = neuralVad?.isSpeech(data, offset - read, read)
                    ?: activeFrontend.isLikelySpeech(rawRms)
                if (frameHasSpeech) {
                    consecutiveSpeech++
                    if (consecutiveSpeech >= SUSTAINED_SPEECH_FRAMES) {
                        speechStarted = true
                        lastSpeech = offset
                        endpoint?.onSpeechActive()
                    }
                } else {
                    consecutiveSpeech = 0
                }

                if (tap && endpoint != null) {
                    val totalMs = (offset * 1000L) / 32000L
                    val silenceMs = if (speechStarted) ((offset - lastSpeech) * 1000L) / 32000L else 0L
                    endpoint.updateAudio(data, offset, speechStarted, silenceMs)
                    if (endpoint.shouldStop(speechStarted, totalMs, silenceMs)) break
                }
                if (input != null && input.id != lastRoute) {
                    lastRoute = input.id
                    reportRoute(input, attempt)
                }
            }
            if (recording !== attempt) return ByteArray(0)
            Log.i("TVVoice", "Maximum input level after gain: ${peakBoosted.roundToLong()}")
            return data.copyOf(offset)
        } finally {
            endpoint?.close()
            neuralVad?.close()
            effects?.close()
            recorder.release()
        }
    }

    companion object {
        private const val ACTION_RELEASE = "local.tvvoice.RELEASE"
        private const val RESUME_SETTLE_MS = 800L
        private const val WAKE_RELEASE_TIMEOUT_MS = 1500L
        private const val SUSTAINED_SPEECH_FRAMES = 3
        private val LOG_5 = ln(5.0)

        private fun normalizeAmplitude(rawRms: Double, noiseRms: Double, speechRms: Double): Float {
            val floor = maxOf(0.5, noiseRms)
            val span = maxOf(floor * 4.0, speechRms)
            val norm = maxOf(0.0, (rawRms - floor) / span)
            return minOf(1.0, ln(1.0 + norm * 4.0) / LOG_5).toFloat()
        }

        private fun formatError(error: Exception): String = when (error) {
            is CaptureException -> error.message ?: "Microphone capture failed"
            is VoiceClient.BackendException -> error.message ?: "TV service error"
            is SocketTimeoutException -> "TV service response timed out"
            is ConnectException -> "Check the TV service connection"
            else -> "Check TV Voice connection"
        }

        private fun concatPcm(prefix: ByteArray?, body: ByteArray): ByteArray {
            if (prefix == null || prefix.isEmpty()) return body
            val maxTotal = 384000
            val combined = prefix.size + body.size
            if (combined <= maxTotal) {
                val total = combined and 1.inv()
                val merged = ByteArray(total)
                val pLen = minOf(prefix.size, total)
                System.arraycopy(prefix, 0, merged, 0, pLen)
                val bLen = minOf(body.size, total - pLen)
                System.arraycopy(body, 0, merged, pLen, bLen)
                return merged
            }
            val bKeep = minOf(body.size, maxTotal) and 1.inv()
            val bStart = body.size - bKeep
            val pKeep = minOf(prefix.size, maxTotal - bKeep) and 1.inv()
            val pStart = prefix.size - pKeep
            val merged = ByteArray(pKeep + bKeep)
            if (pKeep > 0) System.arraycopy(prefix, pStart, merged, 0, pKeep)
            if (bKeep > 0) System.arraycopy(body, bStart, merged, pKeep, bKeep)
            return merged
        }
    }
}
