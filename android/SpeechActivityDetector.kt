package local.tvvoice

/**
 * Dependency-inverted contract for local on-device voice activity detection (DIP / ISP).
 * Implementations may use neural TFLite models ([MicroVad]) or adaptive signal-level gating.
 */
internal interface SpeechActivityDetector : AutoCloseable {
    fun isSpeech(pcm16: ByteArray, offset: Int, length: Int, rawRms: Double, noiseRms: Double): Boolean

    fun reset()

    override fun close()
}

/** Adaptive RMS fallback used only when the optional neural vad.tflite asset is absent. */
internal class AdaptiveEnergyVad(private val builtInMic: Boolean) : SpeechActivityDetector {
    override fun isSpeech(pcm16: ByteArray, offset: Int, length: Int, rawRms: Double, noiseRms: Double): Boolean {
        val minFloor = if (builtInMic) 1.2 else 120.0
        return rawRms >= maxOf(minFloor, noiseRms * 2.2)
    }

    override fun reset() = Unit

    override fun close() = Unit
}
