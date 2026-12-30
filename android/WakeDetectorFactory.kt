package local.tvvoice

import android.content.Context
import android.util.Log
import java.io.IOException

/**
 * Open/Closed factory selecting the best available 100% local wake engine bundled in APK assets:
 *  1) Custom quantized streaming microWakeWord ("hey_tv.tflite", ~60 KB, RTF ~0.02x on MT5889)
 *  2) Local Vosk grammar detector fallback ("model.zip")
 */
internal object WakeDetectorFactory {
    const val MWW_MODEL_ASSET: String = "hey_tv.tflite"
    const val MWW_SLIDING_WINDOW: Int = 5
    const val MWW_PROBABILITY_CUTOFF: Float = 0.92f

    @Throws(IOException::class)
    fun create(context: Context): WakeDetector {
        if (hasAsset(context, MWW_MODEL_ASSET)) {
            try {
                return MicroWakeWordDetector(
                    context = context,
                    assetName = MWW_MODEL_ASSET,
                    slidingWindowSize = MWW_SLIDING_WINDOW,
                    probabilityCutoff = MWW_PROBABILITY_CUTOFF
                )
            } catch (err: IOException) {
                Log.w("TVWake", "microWakeWord init failed; falling back to Vosk", err)
            } catch (err: UnsatisfiedLinkError) {
                Log.w("TVWake", "microWakeWord init failed; falling back to Vosk", err)
            }
        }
        return VoskWakeDetector(context)
    }

    private fun hasAsset(context: Context, name: String): Boolean = try {
        context.assets.list("")?.contains(name) == true
    } catch (_: IOException) {
        false
    }
}
