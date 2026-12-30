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
import android.util.Log
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Queries and attaches standard Android Audio HAL hardware effects (AEC, NS, AGC) and runs
 * empirical capture-profile diagnostics across AudioSources, sample rates, stereo channels,
 * and PCM_FLOAT without any SoC-specific bindings.
 */
internal object CaptureProfileSelector {
    class AttachedEffects(val aec: AcousticEchoCanceler?, val ns: NoiseSuppressor?, val agc: AutomaticGainControl?) :
        AutoCloseable {
        val aecEnabled: Boolean = aec?.enabled == true
        val nsEnabled: Boolean = ns?.enabled == true
        val agcEnabled: Boolean = agc?.enabled == true

        override fun close() {
            aec?.let { runCatching { it.release() } }
            ns?.let { runCatching { it.release() } }
            agc?.let { runCatching { it.release() } }
        }
    }

    private data class ProbeSpec(
        val label: String,
        val source: Int,
        val rate: Int,
        val channelMask: Int,
        val encoding: Int
    )

    private val PROBE_SPECS = listOf(
        ProbeSpec(
            "VR_16k_M_16",
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ),
        ProbeSpec(
            "VC_16k_M_16",
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ),
        ProbeSpec(
            "VC_48k_M_16",
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            48000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ),
        ProbeSpec(
            "VC_48k_S_16",
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            48000,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ),
        ProbeSpec(
            "VR_48k_S_16",
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            48000,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ),
        ProbeSpec(
            "MIC_48k_S_16",
            MediaRecorder.AudioSource.MIC,
            48000,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ),
        ProbeSpec(
            "UNP_48k_S_16",
            MediaRecorder.AudioSource.UNPROCESSED,
            48000,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ),
        ProbeSpec(
            "VR_48k_S_FLT",
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            48000,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_FLOAT
        ),
        ProbeSpec(
            "VC_48k_S_FLT",
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            48000,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_FLOAT
        )
    )

    fun attachForRecord(recorder: AudioRecord, tag: String): AttachedEffects {
        val aecAvail = AcousticEchoCanceler.isAvailable()
        val nsAvail = NoiseSuppressor.isAvailable()
        val agcAvail = AutomaticGainControl.isAvailable()
        val sessionId = recorder.audioSessionId

        val aec = if (aecAvail) {
            runCatching {
                AcousticEchoCanceler.create(sessionId)?.also { it.enabled = true }
            }.onFailure { Log.w(tag, "AEC create/enable failed", it) }.getOrNull()
        } else {
            null
        }

        val ns = if (nsAvail) {
            runCatching {
                NoiseSuppressor.create(sessionId)?.also { it.enabled = true }
            }.onFailure { Log.w(tag, "NS create/enable failed", it) }.getOrNull()
        } else {
            null
        }

        return AttachedEffects(aec, ns, null).also { attached ->
            Log.i(
                tag,
                String.format(
                    Locale.US,
                    "CaptureFX session=%d avail=(aec=%b ns=%b agc=%b) enabled=(aec=%b ns=%b)",
                    sessionId,
                    aecAvail,
                    nsAvail,
                    agcAvail,
                    attached.aecEnabled,
                    attached.nsEnabled
                )
            )
        }
    }

    /**
     * Runs a fast empirical probe (~1.2 s per profile) across standard Android Audio HAL profiles
     * on the built-in TV microphone to measure RMS, peak, channel equality, and correlation.
     */
    fun runEmpiricalProbe(context: Context) {
        val am = context.getSystemService(AudioManager::class.java)
        val unprocProp = am?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)
        val builtIn = am?.getDevices(AudioManager.GET_DEVICES_INPUTS)
            ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        Log.i(
            "TVProbe",
            "=== START CAPTURE PROFILE PROBE unprocSupport=$unprocProp builtIn=${builtIn?.productName} ==="
        )
        for (spec in PROBE_SPECS) {
            probeProfile(am, builtIn, spec)
        }
        Log.i("TVProbe", "=== END CAPTURE PROFILE PROBE ===")
    }

    private fun probeProfile(am: AudioManager?, builtIn: AudioDeviceInfo?, spec: ProbeSpec) {
        val channels = if (spec.channelMask == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
        val isFloat = spec.encoding == AudioFormat.ENCODING_PCM_FLOAT
        val bytesPerSample = if (isFloat) 4 else 2
        val minBuf = AudioRecord.getMinBufferSize(spec.rate, spec.channelMask, spec.encoding)
        if (minBuf <= 0) {
            Log.i("TVProbe", "${spec.label}: unsupported minBuf=$minBuf")
            return
        }
        var rec: AudioRecord? = null
        try {
            rec = AudioRecord.Builder()
                .setAudioSource(spec.source)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(spec.rate)
                        .setChannelMask(spec.channelMask)
                        .setEncoding(spec.encoding)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, spec.rate * channels * bytesPerSample / 2))
                .build()
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                Log.i("TVProbe", "${spec.label}: init failed state=${rec.state}")
                return
            }
            if (builtIn != null) rec.setPreferredDevice(builtIn)
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                Log.i("TVProbe", "${spec.label}: startRecording failed")
                return
            }

            val framesPerBlock = spec.rate / 10
            val blockSamples = framesPerBlock * channels
            var sumL2 = 0.0
            var sumR2 = 0.0
            var sumLR = 0.0
            var peakL = 0.0
            var peakR = 0.0
            var totalFrames = 0L
            var exactEqual = 0L
            val tmpL = DoubleArray(framesPerBlock * 12)
            val tmpR = if (channels == 2) DoubleArray(framesPerBlock * 12) else null
            var stored = 0

            if (isFloat) {
                val fbuf = FloatArray(blockSamples)
                for (b in 0 until 12) {
                    val n = rec.read(fbuf, 0, fbuf.size, AudioRecord.READ_BLOCKING)
                    if (n <= 0) break
                    val frames = n / channels
                    for (i in 0 until frames) {
                        val l = fbuf[i * channels] * 32768.0
                        val r = if (channels == 2) fbuf[i * channels + 1] * 32768.0 else l
                        sumL2 += l * l
                        sumR2 += r * r
                        sumLR += l * r
                        peakL = maxOf(peakL, abs(l))
                        peakR = maxOf(peakR, abs(r))
                        if (channels == 2 && l == r) exactEqual++
                        if (stored < tmpL.size) {
                            tmpL[stored] = l
                            if (tmpR != null) tmpR[stored] = r
                            stored++
                        }
                        totalFrames++
                    }
                }
            } else {
                val bbuf = ByteArray(blockSamples * 2)
                val bb = ByteBuffer.wrap(bbuf).order(ByteOrder.LITTLE_ENDIAN)
                for (b in 0 until 12) {
                    val nBytes = rec.read(bbuf, 0, bbuf.size)
                    if (nBytes <= 0) break
                    val frames = nBytes / (2 * channels)
                    for (i in 0 until frames) {
                        val l = bb.getShort(i * 2 * channels).toDouble()
                        val r = if (channels == 2) bb.getShort(i * 2 * channels + 2).toDouble() else l
                        sumL2 += l * l
                        sumR2 += r * r
                        sumLR += l * r
                        peakL = maxOf(peakL, abs(l))
                        peakR = maxOf(peakR, abs(r))
                        if (channels == 2 && l == r) exactEqual++
                        if (stored < tmpL.size) {
                            tmpL[stored] = l
                            if (tmpR != null) tmpR[stored] = r
                            stored++
                        }
                        totalFrames++
                    }
                }
            }

            val route = rec.routedDevice
            val micInfo = try {
                "mics=${rec.activeMicrophones.size}"
            } catch (_: IOException) {
                ""
            }
            val cfgInfo = am?.activeRecordingConfigurations
                ?.firstOrNull { it.clientAudioSessionId == rec.audioSessionId }
                ?.let { cfg ->
                    val cf = cfg.clientFormat
                    val df = cfg.format
                    String.format(
                        Locale.US,
                        "silenced=%b cli=%dHz/%dch dev=%dHz/%dch",
                        cfg.isClientSilenced,
                        cf.sampleRate,
                        cf.channelCount,
                        df.sampleRate,
                        df.channelCount
                    )
                }.orEmpty()

            val rmsL = if (totalFrames > 0L) sqrt(sumL2 / totalFrames) else 0.0
            val rmsR = if (totalFrames > 0L) sqrt(sumR2 / totalFrames) else 0.0
            if (channels == 1) {
                Log.i(
                    "TVProbe",
                    String.format(
                        Locale.US,
                        "%s: route=%d %s %s rms=%.2f peak=%.1f frames=%d",
                        spec.label,
                        route?.type ?: -1,
                        micInfo,
                        cfgInfo,
                        rmsL,
                        peakL,
                        totalFrames
                    )
                )
            } else {
                val corr = if (sumL2 > 0.0 && sumR2 > 0.0) sumLR / sqrt(sumL2 * sumR2) else 0.0
                val alpha = if (sumR2 > 0.0) sumLR / sumR2 else 1.0
                var diffE = 0.0
                if (tmpR != null) {
                    for (i in 0 until stored) {
                        val d = tmpL[i] - alpha * tmpR[i]
                        diffE += d * d
                    }
                }
                val diffDb = if (sumL2 > 0.0) 10.0 * log10(maxOf(diffE, 1e-12) / sumL2) else -99.0
                val eqPct = if (totalFrames > 0L) 100.0 * exactEqual / totalFrames else 0.0
                Log.i(
                    "TVProbe",
                    String.format(
                        Locale.US,
                        "%s: route=%d %s %s rmsL=%.2f rmsR=%.2f peakL=%.1f peakR=%.1f eq=%.1f%% corr=%.4f diffDb=%.1f",
                        spec.label,
                        route?.type ?: -1,
                        micInfo,
                        cfgInfo,
                        rmsL,
                        rmsR,
                        peakL,
                        peakR,
                        eqPct,
                        corr,
                        diffDb
                    )
                )
            }
        } catch (err: Throwable) {
            Log.w("TVProbe", "${spec.label} failed: ${err.javaClass.simpleName}: ${err.message}")
        } finally {
            rec?.let { runCatching { it.release() } }
        }
    }
}
