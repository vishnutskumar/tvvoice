package local.tvvoice

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale

/**
 * 100% local streaming microWakeWord detector (~55 KB INT8 MixConv via LiteRT/XNNPACK).
 * Uses tensor-metadata output quantization, exact triggering feature-frame sample timestamps,
 * and soft model-state reset (keeping PCAN warm across matches).
 */
internal class MicroWakeWordDetector(
    context: Context,
    private val assetName: String,
    slidingWindowSize: Int,
    private val probabilityCutoff: Float
) : WakeDetector {
    private val handle: Long
    private val peakProbScratch = FloatArray(1)
    private val sampleOffsetScratch = IntArray(1)

    init {
        val t0 = SystemClock.elapsedRealtime()
        val modelFile = extractAsset(context.applicationContext, assetName)
        handle = MicroWakeNative.nativeCreate(modelFile.absolutePath, slidingWindowSize)
        if (handle == 0L) {
            throw IOException("Failed to initialize microWakeWord native model: $assetName")
        }
        Log.i(
            "TVWake",
            String.format(
                Locale.US,
                "microWakeWord loaded %s in %dms (window=%d cutoff=%.2f)",
                assetName,
                SystemClock.elapsedRealtime() - t0,
                slidingWindowSize,
                probabilityCutoff
            )
        )
    }

    override fun feed(
        firstSampleIndex: Long,
        pcm16: ByteArray,
        offset: Int,
        length: Int,
        metrics: PipelineMetrics?,
        playbackActive: Boolean,
        sensitivity: WakeSensitivity
    ): WakeDetector.Match? {
        if (length <= 1 || handle == 0L) return null
        val samples = length / 2
        val t0 = SystemClock.elapsedRealtime()
        val maxAvg = MicroWakeNative.nativeFeed(
            handle,
            pcm16,
            offset,
            length,
            peakProbScratch,
            sampleOffsetScratch
        )
        metrics?.let { m ->
            m.decoderConsumedSamples.addAndGet(samples.toLong())
            m.recordInferenceMs(SystemClock.elapsedRealtime() - t0)
            m.partialCalls.incrementAndGet()
            if (maxAvg >= 0.40f) {
                m.heyOnlyPartials.incrementAndGet()
            }
        }
        val sensitivityDelta = when (sensitivity) {
            WakeSensitivity.SENSITIVE -> -0.05f
            WakeSensitivity.BALANCED -> 0.0f
            WakeSensitivity.STRICT -> 0.03f
        }
        val playbackDelta = if (playbackActive) 0.04f else 0.0f
        val effectiveCutoff = (probabilityCutoff + sensitivityDelta + playbackDelta).coerceIn(0.60f, 0.99f)
        if (maxAvg >= effectiveCutoff) {
            metrics?.wakePartials?.incrementAndGet()
            val endSample = firstSampleIndex + sampleOffsetScratch[0]
            Log.i(
                "TVWake",
                String.format(
                    Locale.US,
                    "microWakeWord accepted (%s) avg=%.3f peak=%.3f cutoff=%.2f pb=%b sens=%s endSample=%d",
                    assetName,
                    maxAvg,
                    peakProbScratch[0],
                    effectiveCutoff,
                    playbackActive,
                    sensitivity.id,
                    endSample
                )
            )
            // Soft reset: clear streaming state & sliding window while keeping PCAN frontend warm.
            MicroWakeNative.nativeResetModelOnly(handle)
            return WakeDetector.Match(
                label = String.format(Locale.US, "mww(%.2f)", maxAvg),
                endSampleIndex = endSample
            )
        }
        return null
    }

    override fun discontinuity(nextSampleIndex: Long, metrics: PipelineMetrics?) {
        if (handle != 0L) {
            MicroWakeNative.nativeReset(handle)
            metrics?.resets?.incrementAndGet()
        }
    }

    override fun close() {
        if (handle != 0L) {
            MicroWakeNative.nativeClose(handle)
        }
    }

    companion object {
        @Throws(IOException::class)
        fun extractAsset(context: Context, assetName: String): File {
            val dir = File(context.filesDir, "mww_models")
            dir.mkdirs()
            val outFile = File(dir, assetName)
            context.assets.open(assetName).use { input ->
                FileOutputStream(outFile).use { output ->
                    val buf = ByteArray(16384)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                    }
                }
            }
            return outFile
        }
    }
}
