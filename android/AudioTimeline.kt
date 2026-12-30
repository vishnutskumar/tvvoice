package local.tvvoice

/**
 * Single Source of Truth circular audio buffer indexed by absolute 16 kHz sample position.
 * Eliminates cumulative-timestamp drift and allows exact post-wake audio extraction
 * without copying or losing frames during continuous speech handoff.
 */
internal class AudioTimeline(capacitySeconds: Int) {
    private val capacitySamples: Int = maxOf(1, capacitySeconds) * SAMPLE_RATE
    private val ring: ByteArray = ByteArray(capacitySamples * 2)
    private var headSample: Long = 0L // Next sample index to be written (exclusive)
    private var writtenSamples: Long = 0L

    @Synchronized
    fun reset(startSampleIndex: Long) {
        headSample = maxOf(0L, startSampleIndex)
        writtenSamples = 0L
    }

    @Synchronized
    fun append(firstSampleIndex: Long, pcm16: ByteArray, offset: Int, lengthBytes: Int) {
        val samples = lengthBytes / 2
        if (samples <= 0) return
        // Anchor cleanly at the new sample index when a timeline discontinuity occurs.
        if (writtenSamples > 0L && firstSampleIndex != headSample) {
            headSample = firstSampleIndex
            writtenSamples = 0L
        } else if (writtenSamples == 0L) {
            headSample = firstSampleIndex
        }
        var remainingBytes = samples * 2
        var srcOff = offset
        val ringLen = ring.size
        val cap = capacitySamples
        while (remainingBytes > 0) {
            val posSamples = (headSample % cap).toInt()
            val posBytes = posSamples * 2
            val chunk = minOf(remainingBytes, ringLen - posBytes)
            System.arraycopy(pcm16, srcOff, ring, posBytes, chunk)
            srcOff += chunk
            remainingBytes -= chunk
            val chunkSamples = chunk / 2
            headSample += chunkSamples
            writtenSamples = minOf(cap.toLong(), writtenSamples + chunkSamples)
        }
    }

    @Synchronized
    fun earliestSample(): Long = headSample - writtenSamples

    @Synchronized
    fun latestSample(): Long = headSample

    /**
     * Copies PCM16 bytes covering [fromSample, toSample), clamped to available buffer history
     * and bounded to [maxBytes] (retaining the most recent samples if the range exceeds [maxBytes]).
     */
    @Synchronized
    fun slice(fromSample: Long, toSample: Long, maxBytes: Int): ByteArray {
        if (writtenSamples == 0L || toSample <= fromSample) return EMPTY_BYTES
        var start = maxOf(fromSample, earliestSample())
        val end = minOf(toSample, headSample)
        if (end <= start) return EMPTY_BYTES
        val maxSamples = maxOf(0, maxBytes / 2).toLong()
        if (end - start > maxSamples) {
            start = end - maxSamples
        }
        val totalSamples = (end - start).toInt()
        val out = ByteArray(totalSamples * 2)
        var dstOff = 0
        var cursor = start
        var remBytes = out.size
        val ringLen = ring.size
        val cap = capacitySamples
        while (remBytes > 0) {
            val posSamples = (cursor % cap).toInt()
            val posBytes = posSamples * 2
            val chunk = minOf(remBytes, ringLen - posBytes)
            System.arraycopy(ring, posBytes, out, dstOff, chunk)
            dstOff += chunk
            remBytes -= chunk
            cursor += chunk / 2
        }
        return out
    }

    companion object {
        const val SAMPLE_RATE: Int = 16000
        private val EMPTY_BYTES: ByteArray = ByteArray(0)
    }
}
