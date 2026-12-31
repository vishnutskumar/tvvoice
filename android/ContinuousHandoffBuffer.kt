package local.tvvoice

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Pure Kotlin (zero Android dependency) single-owner continuous audio handoff coordinator.
 * Eliminates the AudioRecord teardown/reopen gap between wake detection and command capture:
 *
 *   WAKE --(beginPendingHandoff)--> PENDING_HANDOFF --(attach)--> COMMAND --(detach)--> WAKE
 *
 * During PENDING_HANDOFF, WakeService keeps AudioRecord running continuously and appending
 * conditioned PCM into [AudioTimeline]. When Voice attaches ~100-300 ms later, it receives an
 * exact contiguous prefix sliced from wakeEndSample plus every subsequent live frame with
 * zero dropped samples, zero duplicate samples, and warm AudioFrontend gain state.
 */
internal class ContinuousHandoffBuffer(private val timeline: AudioTimeline) {
    enum class Mode { WAKE, PENDING_HANDOFF, COMMAND }

    class LiveChunk(
        val firstSample: Long,
        val pcm: ByteArray,
        val rawRms: Double,
        val noiseRms: Double,
        val speechRms: Double,
        val gain: Double
    )

    class AttachedSession(
        val sessionId: Long,
        val prefixPcm: ByteArray,
        val nextExpectedSample: Long,
        private val owner: ContinuousHandoffBuffer,
        private val queue: ArrayBlockingQueue<LiveChunk>
    ) : AutoCloseable {
        @Volatile
        private var closed: Boolean = false

        @Volatile
        private var overflowed: Boolean = false

        @Throws(InterruptedException::class)
        fun poll(timeoutMs: Long): LiveChunk? {
            if (closed) return null
            return queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
        }

        fun hasOverflowed(): Boolean = overflowed

        internal fun markOverflowed() {
            overflowed = true
        }

        fun isClosed(): Boolean = closed

        override fun close() {
            closed = true
            owner.detach(sessionId)
        }
    }

    private val lock = Any()

    private var mode: Mode = Mode.WAKE
    private var nextSessionId: Long = 0L
    private var activeSessionId: Long = 0L
    private var handoffGen: Long = 0L
    private var wakeEndSample: Long = -1L
    private var pendingDeadlineMs: Long = 0L
    private var commandDeadlineMs: Long = 0L
    private var nextWakeAllowedMs: Long = 0L
    private var activeQueue: ArrayBlockingQueue<LiveChunk>? = null
    private var activeSession: AttachedSession? = null

    fun currentMode(nowMs: Long): Mode = synchronized(lock) {
        expireLocked(nowMs)
        mode
    }

    /**
     * Atomically checks cooldown and transitions WAKE -> PENDING_HANDOFF while AudioRecord stays open.
     * Returns 1 if committed, 0 if not in WAKE mode, or -2 if suppressed by cooldown.
     */
    fun beginPendingHandoff(wakeEndSampleIndex: Long, nowMs: Long, handoffTimeoutMs: Long, cooldownMs: Long): Int =
        synchronized(lock) {
            expireLocked(nowMs)
            if (mode != Mode.WAKE) return 0
            if (nowMs < nextWakeAllowedMs) return -2
            mode = Mode.PENDING_HANDOFF
            handoffGen++
            wakeEndSample = wakeEndSampleIndex
            pendingDeadlineMs = nowMs + handoffTimeoutMs
            nextWakeAllowedMs = nowMs + cooldownMs
            activeQueue = null
            1
        }

    /** Convenience overload without cooldown (for tests). */
    fun beginPendingHandoff(wakeEndSampleIndex: Long, nowMs: Long, handoffTimeoutMs: Long): Boolean =
        beginPendingHandoff(wakeEndSampleIndex, nowMs, handoffTimeoutMs, 0L) == 1

    /**
     * Called by Voice when ready to consume the hands-free command.
     * Atomically snapshots [AudioTimeline] from wakeEndSample..latestSample and wires live frames
     * starting at exact latestSample so zero samples are lost or duplicated.
     */
    fun attach(nowMs: Long, maxCommandDurationMs: Long): AttachedSession? = synchronized(lock) {
        expireLocked(nowMs)
        if (mode != Mode.PENDING_HANDOFF) return null
        val latest = timeline.latestSample()
        val prefix = if (wakeEndSample >= 0L && latest > wakeEndSample) {
            val from = maxOf(0L, wakeEndSample - PRE_ROLL_SAMPLES)
            timeline.slice(from, latest, MAX_PREFIX_BYTES)
        } else {
            ByteArray(0)
        }
        val sid = ++nextSessionId
        val queue = ArrayBlockingQueue<LiveChunk>(LIVE_QUEUE_CAPACITY)
        activeSessionId = sid
        activeQueue = queue
        mode = Mode.COMMAND
        commandDeadlineMs = nowMs + maxCommandDurationMs
        val session = AttachedSession(sid, prefix, latest, this, queue)
        activeSession = session
        session
    }

    /**
     * Called by WakeService capture loop on every conditioned PCM frame.
     * Appends to [AudioTimeline] and delivers live frames when in COMMAND mode.
     * Returns true iff the frame should be routed to the [WakeDetector] (WAKE mode).
     */
    fun onCapturedFrame(
        firstSample: Long,
        pcm: ByteArray,
        offset: Int,
        length: Int,
        rawRms: Double,
        noiseRms: Double,
        speechRms: Double,
        gain: Double,
        nowMs: Long
    ): Boolean = synchronized(lock) {
        timeline.append(firstSample, pcm, offset, length)
        expireLocked(nowMs)
        val queue = activeQueue
        if (mode == Mode.COMMAND && queue != null) {
            val copy = pcm.copyOfRange(offset, offset + length)
            val chunk = LiveChunk(firstSample, copy, rawRms, noiseRms, speechRms, gain)
            if (!queue.offer(chunk)) {
                // Explicit discontinuity on queue overflow instead of silently stitching a gap.
                activeSession?.markOverflowed()
                queue.clear()
                queue.offer(chunk)
            }
            return false
        }
        mode == Mode.WAKE
    }

    /** Detaches an active command session immediately returning to WAKE mode (0 ms barge-in). */
    fun detach(sessionId: Long) {
        synchronized(lock) {
            if (mode == Mode.COMMAND && activeSessionId == sessionId) {
                mode = Mode.WAKE
                activeSessionId = 0L
                activeQueue = null
                activeSession = null
                wakeEndSample = -1L
            }
        }
    }

    fun currentHandoffGeneration(): Long = synchronized(lock) { handoffGen }

    /** Resets to WAKE only if [expectedGen] is still the active handoff generation (prevents stale cancel races). */
    fun resetToWakeIfGeneration(expectedGen: Long) {
        synchronized(lock) {
            if (handoffGen == expectedGen) {
                mode = Mode.WAKE
                activeSessionId = 0L
                activeQueue = null
                activeSession = null
                wakeEndSample = -1L
                pendingDeadlineMs = 0L
                commandDeadlineMs = 0L
            }
        }
    }

    /** Aborts any pending or active handoff (e.g., screen off, BT remote preempt, AudioRecord error). */
    fun resetToWake() {
        synchronized(lock) {
            mode = Mode.WAKE
            activeSessionId = 0L
            activeQueue = null
            activeSession = null
            wakeEndSample = -1L
            pendingDeadlineMs = 0L
            commandDeadlineMs = 0L
        }
    }

    private fun expireLocked(nowMs: Long) {
        if (mode == Mode.PENDING_HANDOFF && nowMs >= pendingDeadlineMs) {
            mode = Mode.WAKE
            wakeEndSample = -1L
        } else if (mode == Mode.COMMAND && nowMs >= commandDeadlineMs) {
            mode = Mode.WAKE
            activeSessionId = 0L
            activeQueue = null
            activeSession = null
            wakeEndSample = -1L
        }
    }

    companion object {
        private const val LIVE_QUEUE_CAPACITY: Int = 80 // ~8 s buffer at 100 ms frames
        private const val MAX_PREFIX_BYTES: Int = 96000 // 3.0 s @ 16 kHz mono PCM16
        const val PRE_ROLL_SAMPLES: Long = 0L // Start cleanly at wakeEndSample to avoid wake-phrase bleed
    }
}
