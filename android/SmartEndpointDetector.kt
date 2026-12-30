package local.tvvoice

import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Pure Kotlin (zero Android framework dependency) intelligent endpoint detector for thoughtful speakers:
 *  - Initial thinking window before speaking: 6.0 s
 *  - Immediately resets turnState to NEUTRAL whenever speech resumes (prevents stale COMPLETE cutoffs)
 *  - Binds every /partial preview to [speechEpoch] so delayed previews from earlier pauses are discarded
 *  - Throttles preview requests cleanly (max 1 check per pause, min 850 ms interval)
 */
internal class SmartEndpointDetector(
    private val transport: PreviewTransport?,
    private val listener: Listener?,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val logger: ((String) -> Unit)? = null
) : AutoCloseable {
    data class PartialResult(val text: String, val state: String)

    fun interface PreviewTransport {
        fun fetchPartial(pcm: ByteArray, length: Int): PartialResult?
    }

    fun interface Listener {
        fun onLiveText(partialTranscript: String)
    }

    private enum class TurnState { NEUTRAL, COMPLETE, MID_THOUGHT }

    private val snapLock = ReentrantLock()
    private val snapReady = snapLock.newCondition()
    private var pendingSnapshot: ByteArray? = null
    private var pendingLen: Int = 0
    private var pendingEpoch: Int = 0
    private var lastSentLen: Int = 0
    private var lastTriggerAt: Long = 0L
    private var pauseCheckedForCurrentSilence: Boolean = false

    @Volatile
    private var running: Boolean = true

    @Volatile
    private var speechEpoch: Int = 0

    @Volatile
    private var turnState: TurnState = TurnState.NEUTRAL

    @Volatile
    private var lastEmittedText: String = ""

    private val worker: Thread? = if (transport == null) {
        null
    } else {
        Thread(::runPreviewLoop, "TVVoicePreview").apply {
            isDaemon = true
            start()
        }
    }

    /** Called on every active speech frame: immediately cancels any stale COMPLETE decision. */
    fun onSpeechActive() {
        speechEpoch++
        turnState = TurnState.NEUTRAL
        pauseCheckedForCurrentSilence = false
    }

    /** Non-blocking audio snapshot update from capture loop with strict pause/periodic throttling. */
    fun updateAudio(buffer: ByteArray, length: Int, speechStarted: Boolean, silenceMs: Long) {
        if (worker == null || !running || !speechStarted || length < 12800) return
        val now = clockMs()
        val enoughInterval = (now - lastTriggerAt) >= MIN_PREVIEW_INTERVAL_MS
        val pauseTrigger = silenceMs >= 350L && !pauseCheckedForCurrentSilence && length != lastSentLen
        val periodicTrigger = enoughInterval && (length - lastSentLen) >= 16000
        if (!pauseTrigger && !periodicTrigger) return
        if (pauseTrigger) pauseCheckedForCurrentSilence = true
        lastTriggerAt = now
        val epochSnapshot = speechEpoch
        snapLock.withLock {
            pendingSnapshot = buffer.copyOf(length)
            pendingLen = length
            pendingEpoch = epochSnapshot
            snapReady.signalAll()
        }
    }

    fun shouldStop(speechStarted: Boolean, totalMs: Long, silenceMs: Long): Boolean {
        if (!speechStarted) {
            return totalMs >= INITIAL_WAIT_MS
        }
        val state = turnState
        val thresholdMs = when (state) {
            TurnState.COMPLETE -> COMPLETE_SILENCE_MS
            TurnState.MID_THOUGHT -> MID_THOUGHT_SILENCE_MS
            TurnState.NEUTRAL -> NEUTRAL_SILENCE_MS
        }
        if (silenceMs >= thresholdMs) {
            logger?.invoke(
                String.format(
                    Locale.US,
                    "Endpoint stop: state=%s silenceMs=%d totalMs=%d",
                    state,
                    silenceMs,
                    totalMs
                )
            )
            return true
        }
        return false
    }

    fun currentTurnStateName(): String = turnState.name

    private fun runPreviewLoop() {
        val activeTransport = transport ?: return
        while (running) {
            var pcm: ByteArray? = null
            var len = 0
            var reqEpoch = 0
            snapLock.withLock {
                while (running && pendingSnapshot == null) {
                    try {
                        snapReady.await(250L, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        return
                    }
                }
                if (!running) return
                pcm = pendingSnapshot
                len = pendingLen
                reqEpoch = pendingEpoch
                pendingSnapshot = null
                lastSentLen = len
            }
            val payload = pcm ?: continue
            val resp = activeTransport.fetchPartial(payload, len) ?: continue
            if (!running) return
            if (resp.text.isNotEmpty() && resp.text != lastEmittedText) {
                lastEmittedText = resp.text
                listener?.onLiveText(resp.text)
            }
            // Discard stale turn-completion state if the speaker resumed talking while HTTP was in flight.
            if (reqEpoch != speechEpoch) continue
            turnState = when (resp.state) {
                "mid_thought" -> TurnState.MID_THOUGHT
                "complete" -> TurnState.COMPLETE
                else -> TurnState.NEUTRAL
            }
        }
    }

    override fun close() {
        running = false
        snapLock.withLock {
            pendingSnapshot = null
            snapReady.signalAll()
        }
        worker?.interrupt()
    }

    companion object {
        const val INITIAL_WAIT_MS: Int = 6000
        const val COMPLETE_SILENCE_MS: Int = 1150
        const val NEUTRAL_SILENCE_MS: Int = 2000
        const val MID_THOUGHT_SILENCE_MS: Int = 3000
        const val MIN_PREVIEW_INTERVAL_MS: Long = 850L
    }
}
