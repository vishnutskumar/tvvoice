package local.tvvoice

/**
 * Pure Kotlin (zero Android dependency) 48 kHz stereo/mono IEEE float -> 16 kHz mono decimator
 * with a 15-tap linear-phase FIR anti-aliasing low-pass filter (~6.8 kHz cutoff, >45 dB stopband).
 * Preserves full 24-bit/float32 ADC dynamic range on ultra-quiet TV mics before downstream scaling,
 * eliminating the 16-bit integer truncation noise floor when raw RMS is 1-15 PCM16 counts.
 */
internal class FloatDecimator {
    private val history: DoubleArray = DoubleArray(WEIGHTS.size)
    private var histPos: Int = 0
    private var phase: Int = 0

    fun reset() {
        history.fill(0.0)
        histPos = 0
        phase = 0
    }

    /**
     * Decimates interleaved 48 kHz float samples ([channels] = 1 or 2, normalized [-1, 1]) into
     * 16 kHz mono samples scaled to PCM16 units ([-32768, 32767] in double precision).
     * Zero heap allocations per call; returns the number of 16 kHz samples written to [out16k].
     */
    fun decimate48kTo16k(in48k: FloatArray, inCount: Int, channels: Int, out16k: DoubleArray): Int {
        val frames = inCount / channels
        val weights = WEIGHTS
        val hist = history
        val nTaps = weights.size
        val outLimit = out16k.size
        var hPos = histPos
        var ph = phase
        var outIdx = 0

        for (f in 0 until frames) {
            val x = if (channels == 2) {
                0.5 * (in48k[f * 2] + in48k[f * 2 + 1]) * PCM16_SCALE
            } else {
                in48k[f] * PCM16_SCALE
            }
            hist[hPos] = x
            hPos++
            if (hPos == nTaps) hPos = 0
            ph++
            if (ph == 3) {
                ph = 0
                if (outIdx < outLimit) {
                    var acc = 0.0
                    var idx = hPos
                    for (k in 0 until nTaps) {
                        acc += hist[idx] * weights[k]
                        idx++
                        if (idx == nTaps) idx = 0
                    }
                    out16k[outIdx++] = acc
                }
            }
        }
        histPos = hPos
        phase = ph
        return outIdx
    }

    companion object {
        private const val PCM16_SCALE: Double = 32768.0

        // 15-tap Hamming-windowed sinc low-pass filter for 3:1 decimation (fc = 6800 Hz @ 48 kHz)
        private val TAPS: DoubleArray = doubleArrayOf(
            -0.002914, -0.006378, -0.005921, 0.008265, 0.043476,
            0.095612, 0.146970, 0.169780, 0.146970, 0.095612,
            0.043476, 0.008265, -0.005921, -0.006378, -0.002914
        )

        private val WEIGHTS: DoubleArray = DoubleArray(TAPS.size).also { weights ->
            var sum = 0.0
            for (i in TAPS.indices) sum += TAPS[i]
            for (i in TAPS.indices) weights[i] = TAPS[i] / sum
        }
    }
}
