package local.tvvoice

import android.util.Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Per-stage wake pipeline observability counters.
 * Ensures every missed wake or stall can be attributed to capture, queue, or decoder immediately.
 */
internal class PipelineMetrics {
    val captureSamples = AtomicLong()
    val decoderConsumedSamples = AtomicLong()
    val droppedSamples = AtomicLong()
    val partialCalls = AtomicInteger()
    val emptyPartials = AtomicInteger()
    val heyOnlyPartials = AtomicInteger()
    val wakePartials = AtomicInteger()
    val naturalFinals = AtomicInteger()
    val forcedFinals = AtomicInteger()
    val resets = AtomicInteger()
    val maxInferenceMs = AtomicLong()
    val maxQueueAgeMs = AtomicLong()

    fun recordInferenceMs(ms: Long) {
        recordMax(maxInferenceMs, ms)
    }

    fun recordQueueAgeMs(ms: Long) {
        recordMax(maxQueueAgeMs, ms)
    }

    fun logAndResetWindow(peakRawRms: Double, noiseRms: Double, speechRms: Double, gain: Double, queueDepth: Int) {
        val cap = captureSamples.getAndSet(0L)
        val dec = decoderConsumedSamples.getAndSet(0L)
        val drop = droppedSamples.getAndSet(0L)
        val pCalls = partialCalls.getAndSet(0)
        val pEmpty = emptyPartials.getAndSet(0)
        val pHey = heyOnlyPartials.getAndSet(0)
        val pWake = wakePartials.getAndSet(0)
        val nFin = naturalFinals.getAndSet(0)
        val fFin = forcedFinals.getAndSet(0)
        val rst = resets.getAndSet(0)
        val infMax = maxInferenceMs.getAndSet(0L)
        val qAge = maxQueueAgeMs.getAndSet(0L)

        Log.i(
            "TVWake",
            String.format(
                Locale.US,
                "10s stats: peakRaw=%.1f floor=%.2f speech=%.1f gain=%.0f " +
                    "capSmp=%d decSmp=%d dropSmp=%d qDepth=%d qAgeMs=%d maxInfMs=%d " +
                    "partials=(all=%d empty=%d hey=%d wake=%d) finals=(nat=%d forced=%d) resets=%d",
                peakRawRms,
                noiseRms,
                speechRms,
                gain,
                cap,
                dec,
                drop,
                queueDepth,
                qAge,
                infMax,
                pCalls,
                pEmpty,
                pHey,
                pWake,
                nFin,
                fFin,
                rst
            )
        )
    }

    private fun recordMax(target: AtomicLong, value: Long) {
        while (true) {
            val prev = target.get()
            if (value <= prev) return
            if (target.compareAndSet(prev, value)) return
        }
    }
}
