package local.tvvoice

import android.content.Context
import android.util.Log
import java.io.IOException

/**
 * Local 34 KB neural Voice Activity Detector (microWakeWord vad.tflite via Android LiteRT/XNNPACK).
 * Distinguishes human speech from TV room noise across arbitrary hardware microphone sensitivities.
 */
internal class MicroVad private constructor(private val handle: Long, private val threshold: Float) :
    SpeechActivityDetector {
    private val peakScratch = FloatArray(1)

    override fun isSpeech(pcm16: ByteArray, offset: Int, length: Int, rawRms: Double, noiseRms: Double): Boolean =
        isSpeech(pcm16, offset, length)

    fun isSpeech(pcm16: ByteArray, offset: Int, length: Int): Boolean {
        if (handle == 0L || length <= 1) return false
        val avg = MicroWakeNative.nativeFeed(handle, pcm16, offset, length, peakScratch, null)
        return avg >= threshold || peakScratch[0] >= (threshold + 0.15f)
    }

    override fun reset() {
        if (handle != 0L) MicroWakeNative.nativeReset(handle)
    }

    override fun close() {
        if (handle != 0L) MicroWakeNative.nativeClose(handle)
    }

    companion object {
        private const val DEFAULT_SPEECH_THRESHOLD: Float = 0.55f

        /** Opens neural VAD when vad.tflite is bundled, or falls back cleanly to [AdaptiveEnergyVad]. */
        fun openOrFallback(context: Context, builtInMic: Boolean): SpeechActivityDetector =
            tryOpen(context) ?: AdaptiveEnergyVad(builtInMic)

        fun tryOpen(context: Context): MicroVad? = try {
            val file = MicroWakeWordDetector.extractAsset(context.applicationContext, "vad.tflite")
            val handle = MicroWakeNative.nativeCreate(file.absolutePath, 3)
            if (handle == 0L) {
                null
            } else {
                Log.i("TVVoice", "MicroVad loaded (vad.tflite)")
                MicroVad(handle, DEFAULT_SPEECH_THRESHOLD)
            }
        } catch (err: IOException) {
            Log.w("TVVoice", "Neural VAD unavailable; falling back to adaptive frontend VAD", err)
            null
        } catch (err: UnsatisfiedLinkError) {
            Log.w("TVVoice", "Neural VAD unavailable; falling back to adaptive frontend VAD", err)
            null
        }
    }
}
