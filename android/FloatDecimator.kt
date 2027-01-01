package local.tvvoice

/**
 * Pure Kotlin (zero Android dependency) 48 kHz stereo/mono IEEE float -> 16 kHz mono decimator
 * with a 31-tap Kaiser-windowed linear-phase FIR anti-aliasing filter (flat speech passband:
 * -0.07 dB @ 5 kHz, -1.2 dB @ 6 kHz; >51 dB stopband @ 10+ kHz) and configurable stereo channel
 * selection so TVs with a dead, noisy, or polarity-inverted mic channel do not cancel speech.
 */
internal class FloatDecimator {
    enum class ChannelMode(val id: String) {
        AVERAGE("average"),
        LEFT("left"),
        RIGHT("right"),
        INVERT_RIGHT("invert_right");

        companion object {
            fun fromId(raw: String?): ChannelMode = when (raw?.trim()?.lowercase()) {
                "left" -> LEFT
                "right" -> RIGHT
                "invert_right" -> INVERT_RIGHT
                else -> AVERAGE
            }
        }
    }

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
    fun decimate48kTo16k(
        in48k: FloatArray,
        inCount: Int,
        channels: Int,
        out16k: DoubleArray,
        channelMode: ChannelMode = ChannelMode.AVERAGE
    ): Int {
        val frames = inCount / channels
        val weights = WEIGHTS
        val hist = history
        val nTaps = weights.size
        val outLimit = out16k.size
        val modeOrdinal = channelMode.ordinal
        var hPos = histPos
        var ph = phase
        var outIdx = 0

        for (f in 0 until frames) {
            val x = if (channels == 2) {
                val base = f * 2
                val left = in48k[base].toDouble()
                val right = in48k[base + 1].toDouble()
                val mixed = when (modeOrdinal) {
                    1 -> left
                    2 -> right
                    3 -> 0.5 * (left - right)
                    else -> 0.5 * (left + right)
                }
                mixed * PCM16_SCALE
            } else {
                in48k[f].toDouble() * PCM16_SCALE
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

        // 31-tap Kaiser-windowed (beta=4.5) sinc low-pass filter for 3:1 decimation (fc = 7200 Hz @ 48 kHz).
        // Passband: -0.07 dB @ 5 kHz, -1.22 dB @ 6 kHz; stopband: -52 dB @ 10 kHz, -62.5 dB @ 12 kHz.
        private val TAPS: DoubleArray = doubleArrayOf(
            0.00121487, 0.00135189, -0.00117695, -0.00554833, -0.00686483,
            0.00000000, 0.01314997, 0.02073351, 0.00893594, -0.02246919,
            -0.05084724, -0.04057170, 0.03029315, 0.14622281, 0.25545871,
            0.30023481, 0.25545871, 0.14622281, 0.03029315, -0.04057170,
            -0.05084724, -0.02246919, 0.00893594, 0.02073351, 0.01314997,
            0.00000000, -0.00686483, -0.00554833, -0.00117695, 0.00135189,
            0.00121487
        )

        private val WEIGHTS: DoubleArray = DoubleArray(TAPS.size).also { weights ->
            var sum = 0.0
            for (i in TAPS.indices) sum += TAPS[i]
            for (i in TAPS.indices) weights[i] = TAPS[i] / sum
        }
    }
}
