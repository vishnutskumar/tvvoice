package local.tvvoice

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Device-agnostic far-field audio frontend:
 * 1) 90 Hz 2nd-order Butterworth high-pass filter removes DC offset and cabinet/HVAC rumble.
 * 2) Adaptive speech-level conditioning estimates noise floor, active speech level, and peak
 *    level in PCM amplitude units to target ~-20 dBFS active speech across any TV or remote mic,
 *    with fast peak attack, slow release, and zero per-block heap allocation.
 * 3) Soft-knee tanh limiter above 24000 prevents digital clipping.
 */
internal class AudioFrontend(private val builtIn: Boolean) {
    private val maxGain: Double = if (builtIn) MAX_GAIN_BUILTIN else MAX_GAIN_EXTERNAL
    private val b0: Double
    private val b1: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double

    private var x1: Double = 0.0
    private var x2: Double = 0.0
    private var y1: Double = 0.0
    private var y2: Double = 0.0

    private var noiseRms: Double = 0.0
    private var speechRms: Double = 0.0
    private var gain: Double = 1.0
    private var trimScale: Double = 1.0
    private var hpScratch: DoubleArray = DoubleArray(3200)

    init {
        val w0 = 2.0 * PI * 90.0 / 16000.0
        val cosW0 = cos(w0)
        val alpha = sin(w0) / sqrt(2.0)
        val a0 = 1.0 + alpha
        b0 = ((1.0 + cosW0) / 2.0) / a0
        b1 = -(1.0 + cosW0) / a0
        b2 = b0
        a1 = (-2.0 * cosW0) / a0
        a2 = (1.0 - alpha) / a0
        reset()
    }

    fun reset() {
        x1 = 0.0
        x2 = 0.0
        y1 = 0.0
        y2 = 0.0
        // Conservative initial estimates that adapt rapidly without blowing up loud mics.
        noiseRms = if (builtIn) 0.6 else 120.0
        speechRms = if (builtIn) 6.5 else 1200.0
        gain = clampGain(TARGET_SPEECH_RMS / speechRms)
    }

    fun currentGain(): Double = gain

    fun currentNoiseRms(): Double = noiseRms

    fun currentSpeechRms(): Double = speechRms

    /** Sets user/calibrated digital sensitivity trim in dB (-6 dB to +12 dB; 0 dB = auto default). */
    fun setGainTrimDb(trimDb: Double) {
        val clamped = trimDb.coerceIn(MIN_TRIM_DB, MAX_TRIM_DB)
        trimScale = 10.0.pow(clamped / 20.0)
    }

    private fun clampGain(g: Double): Double = g.coerceIn(MIN_GAIN, maxGain)

    /**
     * Processes pre-decimated 16 kHz double samples (scaled in PCM16 amplitude units) into
     * conditioned PCM16 LE output bytes. Returns high-pass filtered pre-gain RMS.
     */
    fun processFloat(in16k: DoubleArray, n: Int, dst: ByteArray, dstOffset: Int): Double {
        if (n <= 0) return 0.0
        var scratch = hpScratch
        if (scratch.size < n) {
            scratch = DoubleArray(n)
            hpScratch = scratch
        }
        val lb0 = b0
        val lb1 = b1
        val lb2 = b2
        val la1 = a1
        val la2 = a2
        var lx1 = x1
        var lx2 = x2
        var ly1 = y1
        var ly2 = y2

        var energy = 0.0
        var peak = 0.0
        for (i in 0 until n) {
            val x0 = in16k[i]
            val y0 = lb0 * x0 + lb1 * lx1 + lb2 * lx2 - la1 * ly1 - la2 * ly2
            lx2 = lx1
            lx1 = x0
            ly2 = ly1
            ly1 = y0
            scratch[i] = y0
            energy += y0 * y0
            val mag = abs(y0)
            if (mag > peak) peak = mag
        }
        x1 = lx1
        x2 = lx2
        y1 = ly1
        y2 = ly2
        return finishGainAndEncode(n, energy, peak, dst, dstOffset)
    }

    /**
     * Processes PCM16 LE from [src] into [dst] (may alias [src] for in-place processing)
     * and returns the high-pass filtered pre-gain RMS.
     */
    fun process(src: ByteArray, srcOffset: Int, dst: ByteArray, dstOffset: Int, count: Int): Double {
        val n = count / 2
        if (n <= 0) return 0.0
        var scratch = hpScratch
        if (scratch.size < n) {
            scratch = DoubleArray(n)
            hpScratch = scratch
        }
        val lb0 = b0
        val lb1 = b1
        val lb2 = b2
        val la1 = a1
        val la2 = a2
        var lx1 = x1
        var lx2 = x2
        var ly1 = y1
        var ly2 = y2

        var energy = 0.0
        var peak = 0.0
        for (i in 0 until n) {
            val idx = srcOffset + i * 2
            val x0 = ((src[idx].toInt() and 0xFF) or (src[idx + 1].toInt() shl 8)).toShort().toDouble()
            val y0 = lb0 * x0 + lb1 * lx1 + lb2 * lx2 - la1 * ly1 - la2 * ly2
            lx2 = lx1
            lx1 = x0
            ly2 = ly1
            ly1 = y0
            scratch[i] = y0
            energy += y0 * y0
            val mag = abs(y0)
            if (mag > peak) peak = mag
        }
        x1 = lx1
        x2 = lx2
        y1 = ly1
        y2 = ly2
        return finishGainAndEncode(n, energy, peak, dst, dstOffset)
    }

    private fun finishGainAndEncode(n: Int, energy: Double, peak: Double, dst: ByteArray, dstOffset: Int): Double {
        val rawRms = sqrt(energy / n)
        val dt = n / 16000.0

        // Track background noise floor conservatively (fast decay down, slow climb only on low-SNR frames).
        if (rawRms > 0.05) {
            if (rawRms < noiseRms) {
                noiseRms = noiseRms * 0.85 + rawRms * 0.15
            } else if (rawRms < noiseRms * 2.2) {
                noiseRms = noiseRms * 0.97 + rawRms * 0.03
            }
            if (rawRms >= maxOf(noiseRms * 2.5, if (builtIn) 1.5 else 150.0)) {
                val speechAlpha = 1.0 - exp(-dt / 1.2)
                speechRms += (rawRms - speechRms) * speechAlpha
            }
        }

        val effectiveTargetRms = TARGET_SPEECH_RMS * trimScale
        val effectiveNoiseCap = 1300.0 * trimScale
        val desiredGain = clampGain(effectiveTargetRms / maxOf(speechRms, maxOf(noiseRms * 3.0, 0.5)))
        val noiseCapGain = clampGain(effectiveNoiseCap / maxOf(noiseRms, 0.2))
        val targetGain = minOf(desiredGain, noiseCapGain)
        val peakSafeGain = if (peak > 0.0) clampGain(25000.0 / peak) else targetGain
        val safeTarget = minOf(targetGain, peakSafeGain)

        gain = if (safeTarget < gain) {
            // Fast peak attack prevents clipping on sudden loud words or TV sounds.
            safeTarget
        } else {
            // Slow time-constant release (600 ms) avoids consonant/vowel gain pumping.
            val releaseAlpha = 1.0 - exp(-dt / 0.60)
            minOf(peakSafeGain, gain + (safeTarget - gain) * releaseAlpha)
        }

        val applied = gain
        val scratch = hpScratch
        for (i in 0 until n) {
            var s = scratch[i] * applied
            if (s > SOFT_KNEE) {
                s = SOFT_KNEE + HEADROOM * tanh((s - SOFT_KNEE) / HEADROOM)
            } else if (s < -SOFT_KNEE) {
                s = -SOFT_KNEE - HEADROOM * tanh((-s - SOFT_KNEE) / HEADROOM)
            }
            val out = s.roundToInt().coerceIn(-32768, 32767)
            val idx = dstOffset + i * 2
            dst[idx] = out.toByte()
            dst[idx + 1] = (out shr 8).toByte()
        }
        return rawRms
    }

    /** Convenience overload for in-place processing. */
    fun process(data: ByteArray, start: Int, count: Int): Double = process(data, start, data, start, count)

    /**
     * Linear capture conditioning (90 Hz HPF + fixed calibrated gain, zero AGC pumping / zero tanh).
     * Preserves linearity for upstream AEC and microWakeWord's built-in PCAN frontend.
     */
    fun processLinear(
        src: ByteArray,
        srcOffset: Int,
        dst: ByteArray,
        dstOffset: Int,
        count: Int,
        fixedGain: Double
    ): Double {
        val n = count / 2
        if (n <= 0) return 0.0
        val applied = clampGain(fixedGain)
        val lb0 = b0
        val lb1 = b1
        val lb2 = b2
        val la1 = a1
        val la2 = a2
        var lx1 = x1
        var lx2 = x2
        var ly1 = y1
        var ly2 = y2

        var energy = 0.0
        for (i in 0 until n) {
            val idx = srcOffset + i * 2
            val x0 = ((src[idx].toInt() and 0xFF) or (src[idx + 1].toInt() shl 8)).toShort().toDouble()
            val y0 = lb0 * x0 + lb1 * lx1 + lb2 * lx2 - la1 * ly1 - la2 * ly2
            lx2 = lx1
            lx1 = x0
            ly2 = ly1
            ly1 = y0
            energy += y0 * y0
            val out = (y0 * applied).roundToInt().coerceIn(-32768, 32767)
            val dIdx = dstOffset + i * 2
            dst[dIdx] = out.toByte()
            dst[dIdx + 1] = (out shr 8).toByte()
        }
        x1 = lx1
        x2 = lx2
        y1 = ly1
        y2 = ly2
        return sqrt(energy / n)
    }

    /**
     * Float-input linear capture conditioning (90 Hz HPF + fixed calibrated gain, zero AGC/tanh).
     * Preserves full floating-point precision through filtering and scaling before PCM16 output.
     */
    fun processFloatLinear(in16k: DoubleArray, n: Int, dst: ByteArray, dstOffset: Int, fixedGain: Double): Double {
        if (n <= 0) return 0.0
        val applied = clampGain(fixedGain * trimScale)
        val lb0 = b0
        val lb1 = b1
        val lb2 = b2
        val la1 = a1
        val la2 = a2
        var lx1 = x1
        var lx2 = x2
        var ly1 = y1
        var ly2 = y2

        var energy = 0.0
        for (i in 0 until n) {
            val x0 = in16k[i]
            val y0 = lb0 * x0 + lb1 * lx1 + lb2 * lx2 - la1 * ly1 - la2 * ly2
            lx2 = lx1
            lx1 = x0
            ly2 = ly1
            ly1 = y0
            energy += y0 * y0
            val out = (y0 * applied).roundToInt().coerceIn(-32768, 32767)
            val dIdx = dstOffset + i * 2
            dst[dIdx] = out.toByte()
            dst[dIdx + 1] = (out shr 8).toByte()
        }
        x1 = lx1
        x2 = lx2
        y1 = ly1
        y2 = ly2
        return sqrt(energy / n)
    }

    /** Device-agnostic speech activity check relative to adaptive noise floor. */
    fun isLikelySpeech(rawRms: Double): Boolean {
        val minFloor = if (builtIn) 1.2 else 120.0
        return rawRms >= maxOf(minFloor, noiseRms * 2.2)
    }

    companion object {
        private const val TARGET_SPEECH_RMS: Double = 3276.8 // -20 dBFS on PCM16
        private const val MIN_GAIN: Double = 0.25
        private const val MAX_GAIN_BUILTIN: Double = 900.0
        private const val MAX_GAIN_EXTERNAL: Double = 16.0
        private const val MIN_TRIM_DB: Double = -6.0
        private const val MAX_TRIM_DB: Double = 12.0
        private const val SOFT_KNEE: Double = 24000.0
        private const val HEADROOM: Double = 32767.0 - SOFT_KNEE
    }
}
