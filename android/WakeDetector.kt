package local.tvvoice

/**
 * Abstraction for 100% local on-device wake-word engines (DIP / OCP).
 * Operates on an absolute 16 kHz sample timeline so handoff and timing never drift across resets.
 */
internal interface WakeDetector : AutoCloseable {
    data class Match(
        val label: String,
        /** Absolute 16 kHz sample index where the wake phrase ended, or -1 if unavailable. */
        val endSampleIndex: Long
    )

    /** Feeds continuous conditioned PCM16 audio starting at [firstSampleIndex]. */
    fun feed(
        firstSampleIndex: Long,
        pcm16: ByteArray,
        offset: Int,
        length: Int,
        metrics: PipelineMetrics?,
        playbackActive: Boolean = false,
        sensitivity: WakeSensitivity = WakeSensitivity.BALANCED
    ): Match?

    /** Notifies the detector of an audio stream discontinuity (route change, pause, or drop). */
    fun discontinuity(nextSampleIndex: Long, metrics: PipelineMetrics?)

    override fun close()
}
