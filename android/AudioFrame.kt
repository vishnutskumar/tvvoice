package local.tvvoice

/**
 * Immutable timestamped chunk of 16 kHz mono PCM16 audio on a monotonic absolute sample timeline.
 * Both live Android capture and the JVM replay harness emit [AudioFrame] into the same pipeline.
 */
internal class AudioFrame(
    val streamEpoch: Long,
    val firstSampleIndex: Long,
    val sampleCount: Int,
    val captureTimeMs: Long,
    val routeId: Int,
    val builtInMic: Boolean,
    val discontinuity: Boolean,
    val rawPcm16: ByteArray,
    val conditionedPcm16: ByteArray,
    val rawRms: Double,
    val conditionedRms: Double,
    val appliedGain: Double
) {
    val endSampleIndex: Long
        get() = firstSampleIndex + sampleCount
}
