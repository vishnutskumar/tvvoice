package local.tvvoice

import android.util.Log
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Narrow cancellation contract consumed by [Shortcut] without coupling to Activity or HTTP internals. */
internal interface VoiceCancellation {
    /** Synchronously claims and cancels the active voice session, returning true iff one was active. */
    fun cancelActive(): Boolean
}

/**
 * Process-scoped, race-free owner of active voice-session lifecycles.
 * Guarantees that pressing Back on the remote (even while [Voice] has FLAG_NOT_FOCUSABLE or is
 * still starting up from [WakeService]) immediately cancels recording, in-flight final/partial
 * HTTP calls, TTS, AudioFocus, and dismisses the overlay.
 */
internal object VoiceSessionCoordinator : VoiceCancellation {
    class SessionScope internal constructor(val id: Long) {
        private val lock = ReentrantLock()
        private var cancelled: Boolean = false
        private val closers = ArrayList<() -> Unit>()

        fun isCancelled(): Boolean = lock.withLock { cancelled }

        /**
         * Registers a cleanup callback (focus lease, continuous capture, HTTP connection, UI dismiss).
         * If the session was already cancelled, executes [closer] immediately so late resources never leak.
         */
        fun onCancel(closer: () -> Unit) {
            val runNow = lock.withLock {
                if (cancelled) {
                    true
                } else {
                    closers.add(closer)
                    false
                }
            }
            if (runNow) {
                safeRun(closer)
            }
        }

        internal fun cancelAll(): List<() -> Unit> = lock.withLock {
            if (cancelled) return emptyList()
            cancelled = true
            val snapshot = ArrayList(closers)
            closers.clear()
            snapshot
        }
    }

    private val lock = ReentrantLock()
    private var nextId: Long = 0L
    private var active: SessionScope? = null

    /** Starts a fresh active session, cancelling any superseded session cleanly. */
    fun startSession(): SessionScope {
        val previousToRun: List<() -> Unit>
        val created: SessionScope
        lock.withLock {
            previousToRun = active?.cancelAll().orEmpty()
            created = SessionScope(++nextId)
            active = created
        }
        if (previousToRun.isNotEmpty()) {
            dispatchClosers(previousToRun)
        }
        return created
    }

    /** Returns the currently active session if one exists (e.g. started at wake commit in [WakeService]). */
    fun currentActive(): SessionScope? = lock.withLock {
        active?.takeUnless { it.isCancelled() }
    }

    /** Marks [session] finished normally without triggering cancellation callbacks. */
    fun finishSession(session: SessionScope?) {
        if (session == null) return
        lock.withLock {
            if (active === session) {
                active = null
            }
        }
    }

    override fun cancelActive(): Boolean {
        val toRun: List<() -> Unit>
        val cancelledId: Long
        lock.withLock {
            val cur = active ?: return false
            active = null
            cancelledId = cur.id
            toRun = cur.cancelAll()
        }
        Log.i("TVVoice", "Cancelled active voice session id=$cancelledId (${toRun.size} resources)")
        dispatchClosers(toRun)
        return true
    }

    private fun dispatchClosers(closers: List<() -> Unit>) {
        if (closers.isEmpty()) return
        Thread(
            {
                for (i in closers.indices.reversed()) {
                    safeRun(closers[i])
                }
            },
            "TVVoiceSessionCancel"
        ).start()
    }

    private fun safeRun(action: () -> Unit) {
        try {
            action()
        } catch (err: Throwable) {
            Log.w("TVVoice", "Session cancellation closer threw", err)
        }
    }
}
