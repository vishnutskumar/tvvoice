package local.tvvoice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.util.Log
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Standard Android Audio HAL microphone & room calibration engine (zero root, zero SoC hacks).
 * Step 1: Probes available standard AudioSources (`VOICE_RECOGNITION`, `VOICE_COMMUNICATION`,
 *         `UNPROCESSED`, `MIC`), hardware AudioEffects, `MicrophoneInfo`, and stereo channel
 *         health (dead, noisy, or polarity-inverted channels) during ~3s of room silence.
 * Step 2: Captures couch-distance speech ("Hey TV" twice) through the winning capture profile
 *         to measure real speech RMS & SNR and recommend calibrated digital gain trim & sensitivity.
 */
internal object MicCalibrationManager {
    data class ProbeSummary(
        val winningSource: MicCaptureSource,
        val channelMode: FloatDecimator.ChannelMode,
        val roomNoiseRms: Double,
        val hwAecAvailable: Boolean,
        val hwNsAvailable: Boolean,
        val hwAgcAvailable: Boolean,
        val micSensitivityDb: Float?
    )

    data class Progress(
        val stepIndex: Int,
        val title: String,
        val detail: String,
        val statusBadge: String,
        val voiceDetected: Boolean = false,
        val progressFraction: Float = 0f,
        val micLevelFraction: Float? = null
    )

    data class CalibrationResult(
        val config: MicCalibrationConfig,
        val summaryLine: String,
        val detailLines: List<String>
    )

    fun toAndroidAudioSource(source: MicCaptureSource): Int = when (source) {
        MicCaptureSource.VOICE_COMMUNICATION -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
        MicCaptureSource.UNPROCESSED -> MediaRecorder.AudioSource.UNPROCESSED
        MicCaptureSource.MIC -> MediaRecorder.AudioSource.MIC
        else -> MediaRecorder.AudioSource.VOICE_RECOGNITION
    }

    /**
     * Runs the full 2-step room + couch-distance calibration safely under [MicCoordinator]
     * so [WakeService] releases the microphone cleanly before probing and resumes afterward.
     */
    fun runGuidedCalibration(context: Context, onProgress: (Progress) -> Unit): CalibrationResult {
        val appCtx = context.applicationContext
        val tok = MicCoordinator.acquireVoiceSession()
        try {
            if (!MicCoordinator.waitForWakeRelease(2500L)) {
                Log.w("TVCal", "Proceeding with calibration after WakeService release timeout")
            }

            onProgress(
                Progress(
                    stepIndex = 1,
                    title = "Step 1 of 2 · Measuring room & TV mic",
                    detail = "Keep the room quiet while TV Voice probes Android Audio HAL sources and stereo channels…",
                    statusBadge = "Probing HAL…",
                    progressFraction = 0.05f
                )
            )
            val probe = probeRoomAndHardware(appCtx, onProgress)

            onProgress(
                Progress(
                    stepIndex = 2,
                    title = "Step 2 of 2 · Say \"Hey TV, open YouTube\"",
                    detail = "Speak naturally from your couch when the live microphone meter appears…",
                    statusBadge = "Get ready…",
                    progressFraction = 0.0f,
                    micLevelFraction = 0.02f
                )
            )
            android.os.SystemClock.sleep(650L)

            val voiceStats =
                measureCouchVoice(appCtx, probe.winningSource, probe.channelMode, probe.roomNoiseRms, onProgress)

            val noiseRms = maxOf(0.2, minOf(probe.roomNoiseRms, voiceStats.floorRms))
            val speechRms = maxOf(voiceStats.activeSpeechRms, noiseRms)
            val snrDb = 20.0 * log10(maxOf(speechRms, 0.2) / maxOf(noiseRms, 0.2))

            val recommendedTrimDb = when {
                !voiceStats.voiceDetected -> 0
                speechRms < 3.0 -> 12
                speechRms < 12.0 -> 6
                speechRms > 300.0 -> -6
                else -> 0
            }
            val recommendedSensitivity = when {
                !voiceStats.voiceDetected -> WakeSensitivity.BALANCED
                speechRms < 10.0 || snrDb < 14.0 -> WakeSensitivity.SENSITIVE
                else -> WakeSensitivity.BALANCED
            }

            val existing = VoiceSettingsStore(appCtx).loadMicCalibration()
            val summary = if (voiceStats.voiceDetected) {
                String.format(
                    Locale.US,
                    "%s · %s · %+d dB · SNR %.0f dB",
                    probe.winningSource.displayName,
                    channelLabel(probe.channelMode),
                    recommendedTrimDb,
                    snrDb
                )
            } else {
                String.format(
                    Locale.US,
                    "%s · %s · No speech heard (kept defaults)",
                    probe.winningSource.displayName,
                    channelLabel(probe.channelMode)
                )
            }
            val updated = existing.copy(
                audioSourceId = MicCaptureSource.AUTO.id,
                calibratedSourceId = probe.winningSource.id,
                channelModeId = probe.channelMode.id,
                gainTrimDb = recommendedTrimDb,
                wakeSensitivityId = recommendedSensitivity.id,
                calibratedNoiseRms = noiseRms.toFloat(),
                calibratedSpeechRms = speechRms.toFloat(),
                calibratedSummary = summary
            )
            VoiceSettingsStore(appCtx).saveMicCalibration(updated)

            val fxLabel = buildList {
                if (probe.hwAecAvailable) add("AEC")
                if (probe.hwNsAvailable) add("NS")
                if (probe.hwAgcAvailable) add("AGC")
            }.ifEmpty { listOf("Software DSP") }.joinToString(" + ")

            val details = buildList {
                add("Capture Source: ${probe.winningSource.displayName} ($fxLabel)")
                add("Stereo Channel: ${channelLabel(probe.channelMode)}")
                if (voiceStats.voiceDetected) {
                    add(
                        String.format(
                            Locale.US,
                            "Room Floor RMS: %.2f  ·  Couch Voice RMS: %.1f (SNR %.1f dB)",
                            noiseRms,
                            speechRms,
                            snrDb
                        )
                    )
                } else {
                    add(
                        String.format(
                            Locale.US,
                            "Room Floor RMS: %.2f  ·  No couch speech detected (re-run & speak clearly)",
                            noiseRms
                        )
                    )
                }
                probe.micSensitivityDb?.let { sens ->
                    if (sens != android.media.MicrophoneInfo.SENSITIVITY_UNKNOWN) {
                        add(String.format(Locale.US, "Android MicrophoneInfo Sensitivity: %.1f dBFS", sens))
                    }
                }
                add(
                    String.format(
                        Locale.US,
                        "Applied Gain Trim: %+d dB  ·  Wake Sensitivity: %s",
                        recommendedTrimDb,
                        recommendedSensitivity.displayName
                    )
                )
            }
            Log.i("TVCal", "Calibration saved: $summary")
            return CalibrationResult(updated, summary, details)
        } finally {
            MicCoordinator.releaseVoiceSession(tok, 250L)
        }
    }

    private fun probeRoomAndHardware(context: Context, onProgress: (Progress) -> Unit): ProbeSummary {
        val am = context.getSystemService(AudioManager::class.java)
        val builtIn = am?.getDevices(AudioManager.GET_DEVICES_INPUTS)
            ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val unprocSupported =
            am?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)?.equals("true", true) == true
        val hwAec = AcousticEchoCanceler.isAvailable()
        val hwNs = NoiseSuppressor.isAvailable()
        val hwAgc = AutomaticGainControl.isAvailable()

        val candidates = buildList {
            add(MicCaptureSource.VOICE_RECOGNITION)
            add(MicCaptureSource.VOICE_COMMUNICATION)
            if (unprocSupported) add(MicCaptureSource.UNPROCESSED)
            add(MicCaptureSource.MIC)
        }

        var bestSource = MicCaptureSource.VOICE_RECOGNITION
        var bestChannel = FloatDecimator.ChannelMode.AVERAGE
        var bestNoiseRms = 1.0
        var bestScore = Double.NEGATIVE_INFINITY
        var micSensitivity: Float? = null

        for ((idx, src) in candidates.withIndex()) {
            onProgress(
                Progress(
                    stepIndex = 1,
                    title = "Step 1 of 2 · Measuring room & TV mic",
                    detail = "Keep the room quiet while testing ${src.displayName} (${idx + 1}/${candidates.size})…",
                    statusBadge = "Probing ${idx + 1}/${candidates.size}",
                    progressFraction = (idx.toFloat() + 0.35f) / candidates.size.toFloat()
                )
            )
            val result = sampleSourceQuiet(src, builtIn) ?: continue
            if (micSensitivity == null && result.micSensitivity != null) {
                micSensitivity = result.micSensitivity
            }
            // Prefer non-clipped, non-silent sources; prefer VOICE_RECOGNITION baseline or
            // VOICE_COMMUNICATION when hardware AEC is available.
            val sourceBonus = when {
                src == MicCaptureSource.VOICE_COMMUNICATION && hwAec -> 1.5
                src == MicCaptureSource.VOICE_RECOGNITION -> 1.0
                src == MicCaptureSource.UNPROCESSED -> 0.5
                else -> 0.0
            }
            val clipPenalty = if (result.clipped) -10.0 else 0.0
            val silencePenalty = if (result.monoRms < 0.02) -5.0 else 0.0
            val score = sourceBonus + clipPenalty + silencePenalty
            Log.i(
                "TVCal",
                String.format(
                    Locale.US,
                    "Probe %s: L=%.2f R=%.2f corr=%.2f mono=%.2f ch=%s clip=%b score=%.2f",
                    src.id,
                    result.leftRms,
                    result.rightRms,
                    result.corr,
                    result.monoRms,
                    result.channelMode.id,
                    result.clipped,
                    score
                )
            )
            if (score > bestScore) {
                bestScore = score
                bestSource = src
                bestChannel = result.channelMode
                bestNoiseRms = maxOf(0.2, result.monoRms)
            }
        }

        return ProbeSummary(
            winningSource = bestSource,
            channelMode = bestChannel,
            roomNoiseRms = bestNoiseRms,
            hwAecAvailable = hwAec,
            hwNsAvailable = hwNs,
            hwAgcAvailable = hwAgc,
            micSensitivityDb = micSensitivity
        )
    }

    private data class QuietSample(
        val leftRms: Double,
        val rightRms: Double,
        val corr: Double,
        val monoRms: Double,
        val channelMode: FloatDecimator.ChannelMode,
        val clipped: Boolean,
        val micSensitivity: Float?
    )

    private fun sampleSourceQuiet(source: MicCaptureSource, builtIn: AudioDeviceInfo?): QuietSample? {
        val minBuf = AudioRecord.getMinBufferSize(48000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        if (minBuf <= 0) return null
        val rec = runCatching {
            AudioRecord.Builder()
                .setAudioSource(toAndroidAudioSource(source))
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(48000)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, 48000 * 2 * 4 / 4))
                .build()
        }.getOrNull() ?: return null
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return null
        }
        try {
            if (builtIn != null) rec.setPreferredDevice(builtIn)
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) return null

            val micSens = if (Build.VERSION.SDK_INT >= 28) {
                runCatching { rec.activeMicrophones.firstOrNull()?.sensitivity }.getOrNull()
            } else {
                null
            }

            val buf = FloatArray(9600) // 100 ms @ 48 kHz stereo
            var sumL2 = 0.0
            var sumR2 = 0.0
            var sumLR = 0.0
            var totalFrames = 0L
            var clipped = false
            // Discard first 100 ms settle block, measure next 600 ms
            for (block in 0 until 7) {
                val n = rec.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                if (n <= 0) break
                if (block == 0) continue
                val frames = n / 2
                for (f in 0 until frames) {
                    val l = buf[f * 2].toDouble()
                    val r = buf[f * 2 + 1].toDouble()
                    if (abs(l) > 0.98 || abs(r) > 0.98) clipped = true
                    sumL2 += l * l
                    sumR2 += r * r
                    sumLR += l * r
                }
                totalFrames += frames
            }
            if (totalFrames <= 0L) return null
            val scale = 32768.0
            val leftRms = sqrt(sumL2 / totalFrames) * scale
            val rightRms = sqrt(sumR2 / totalFrames) * scale
            val denom = sqrt(sumL2 * sumR2)
            val corr = if (denom > 1e-12) (sumLR / denom).coerceIn(-1.0, 1.0) else 0.0
            val mode = when {
                leftRms > 0.1 && rightRms < leftRms * 0.15 -> FloatDecimator.ChannelMode.LEFT
                rightRms > 0.1 && leftRms < rightRms * 0.15 -> FloatDecimator.ChannelMode.RIGHT
                corr < -0.55 && leftRms > 0.1 && rightRms > 0.1 -> FloatDecimator.ChannelMode.INVERT_RIGHT
                else -> FloatDecimator.ChannelMode.AVERAGE
            }
            val monoRms = when (mode) {
                FloatDecimator.ChannelMode.LEFT -> leftRms
                FloatDecimator.ChannelMode.RIGHT -> rightRms
                else -> 0.5 * (leftRms + rightRms)
            }
            return QuietSample(leftRms, rightRms, corr, monoRms, mode, clipped, micSens)
        } finally {
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
    }

    private data class VoiceMeasure(val floorRms: Double, val activeSpeechRms: Double, val voiceDetected: Boolean)

    private fun measureCouchVoice(
        context: Context,
        source: MicCaptureSource,
        channelMode: FloatDecimator.ChannelMode,
        roomNoiseRms: Double,
        onProgress: (Progress) -> Unit
    ): VoiceMeasure {
        val am = context.getSystemService(AudioManager::class.java)
        val builtIn = am?.getDevices(AudioManager.GET_DEVICES_INPUTS)
            ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val minBuf = AudioRecord.getMinBufferSize(48000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        val useFloat = minBuf > 0
        val rec = if (useFloat) {
            runCatching {
                AudioRecord.Builder()
                    .setAudioSource(toAndroidAudioSource(source))
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(48000)
                            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .build()
                    )
                    .setBufferSizeInBytes(maxOf(minBuf * 2, 48000 * 2 * 4 / 2))
                    .build()
            }.getOrNull()?.takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        } else {
            null
        } ?: AudioRecord(
            toAndroidAudioSource(source),
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            32768
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return VoiceMeasure(1.0, 6.0, false)
        }
        try {
            if (builtIn != null) rec.setPreferredDevice(builtIn)
            rec.startRecording()
            val floatBuf = FloatArray(9600)
            val dec16k = DoubleArray(1600)
            val pcm16 = ByteArray(3200)
            val decimator = FloatDecimator()
            val frontend = AudioFrontend(builtIn = true)
            val totalBlocks = 50 // 5.0 seconds (50 × 100 ms)
            val rmsSamples = ArrayList<Double>(totalBlocks)
            val activeSamples = ArrayList<Double>(totalBlocks)
            var runningFloor = maxOf(0.25, roomNoiseRms)
            var speechFrameStreak = 0
            var voiceDetected = false

            for (block in 0 until totalBlocks) {
                val rawRms = if (useFloat && rec.audioFormat == AudioFormat.ENCODING_PCM_FLOAT) {
                    val n = rec.read(floatBuf, 0, floatBuf.size, AudioRecord.READ_BLOCKING)
                    if (n <= 0) break
                    val samples = decimator.decimate48kTo16k(floatBuf, n, 2, dec16k, channelMode)
                    if (samples <= 0) continue
                    frontend.processFloat(dec16k, samples, pcm16, 0)
                } else {
                    val n = rec.read(pcm16, 0, pcm16.size)
                    if (n <= 0) break
                    frontend.process(pcm16, 0, n)
                }
                if (block >= 2 && rawRms > 0.01) {
                    rmsSamples.add(rawRms)
                    if (rawRms < runningFloor) {
                        runningFloor = 0.7 * runningFloor + 0.3 * rawRms
                    }
                    val speechThresh = maxOf(runningFloor * 2.2, 1.8)
                    if (rawRms >= speechThresh) {
                        activeSamples.add(rawRms)
                        speechFrameStreak++
                        if (speechFrameStreak >= 3) voiceDetected = true
                    } else {
                        speechFrameStreak = 0
                    }
                }
                val ratioDb = 20.0 * log10(maxOf(rawRms, 0.05) / maxOf(runningFloor, 0.25))
                val meter = (ratioDb / 28.0).toFloat().coerceIn(0.03f, 1.0f)
                val secsLeft = ((totalBlocks - block + 9) / 10).coerceAtLeast(1)
                val badge = if (voiceDetected) {
                    "Voice detected · ${secsLeft}s left"
                } else {
                    "Listening · ${secsLeft}s left"
                }
                val detail = if (voiceDetected) {
                    "Hearing you clearly! Finish saying \"Hey TV, open YouTube\"…"
                } else {
                    "Speak now from your couch: say \"Hey TV, open YouTube\" at your normal volume."
                }
                onProgress(
                    Progress(
                        stepIndex = 2,
                        title = "Step 2 of 2 · Say \"Hey TV, open YouTube\"",
                        detail = detail,
                        statusBadge = badge,
                        voiceDetected = voiceDetected,
                        progressFraction = (block + 1).toFloat() / totalBlocks.toFloat(),
                        micLevelFraction = meter
                    )
                )
            }
            if (rmsSamples.isEmpty()) return VoiceMeasure(1.0, 6.0, false)
            rmsSamples.sort()
            val floor = rmsSamples[(rmsSamples.size * 0.20).toInt().coerceIn(0, rmsSamples.lastIndex)]
            val speech = if (activeSamples.size >= 3) {
                activeSamples.sort()
                // Use 75th percentile of active speech blocks (robust against single pop/click)
                activeSamples[(activeSamples.size * 0.75).toInt().coerceIn(0, activeSamples.lastIndex)]
            } else {
                rmsSamples[(rmsSamples.size * 0.90).toInt().coerceIn(0, rmsSamples.lastIndex)]
            }
            return VoiceMeasure(floor, speech, voiceDetected)
        } finally {
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
    }

    fun channelLabel(mode: FloatDecimator.ChannelMode): String = when (mode) {
        FloatDecimator.ChannelMode.LEFT -> "Left Mic"
        FloatDecimator.ChannelMode.RIGHT -> "Right Mic"
        FloatDecimator.ChannelMode.INVERT_RIGHT -> "Phase-Aligned Stereo"
        FloatDecimator.ChannelMode.AVERAGE -> "Dual-Mic Stereo"
    }
}
