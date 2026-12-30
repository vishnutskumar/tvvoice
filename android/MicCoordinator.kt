package local.tvvoice

import android.os.SystemClock
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Single synchronized monitor enforcing exclusive AudioRecord ownership,
 * atomic wake commitment, token-scoped voice sessions, wake-release synchronization,
 * and bounded post-wake continuous-speech handoff.
 */
internal object MicCoordinator {
    private val lock = ReentrantLock()
    private val stateChanged = lock.newCondition()
    private const val HANDOFF_TTL_MS: Long = 4000L
    private const val MAX_HANDOFF_BYTES: Int = 96000 // 3.0 s @ 16 kHz mono PCM16

    private var stopped: Boolean = false
    private var screenOn: Boolean = true
    private var wakeRecordingActive: Boolean = false
    private var activeWakeInstanceId: Long = 0L
    private var nextWakeInstanceId: Long = 0L
    private var generation: Long = 0L
    private var nextToken: Long = 0L
    private var activeVoiceToken: Long = 0L
    private var wakeHoldUntil: Long = 0L
    private var nextWakeAt: Long = 0L
    private var handoffPcm: ByteArray? = null
    private var handoffAt: Long = 0L

    fun onWakeServiceCreated(interactive: Boolean): Long = lock.withLock {
        stopped = false
        screenOn = interactive
        val id = ++nextWakeInstanceId
        activeWakeInstanceId = id
        generation++
        stateChanged.signalAll()
        id
    }

    fun onWakeServiceDestroyed(instanceId: Long) {
        lock.withLock {
            if (instanceId == activeWakeInstanceId) {
                stopped = true
                generation++
                stateChanged.signalAll()
            }
        }
    }

    fun onScreenStateChanged(interactive: Boolean) {
        lock.withLock {
            screenOn = interactive
            generation++
            stateChanged.signalAll()
        }
    }

    fun isWakeServiceActive(instanceId: Long): Boolean = lock.withLock {
        !stopped && instanceId == activeWakeInstanceId
    }

    fun canWakeListen(instanceId: Long): Boolean = lock.withLock {
        canWakeListenLocked(instanceId, SystemClock.elapsedRealtime())
    }

    private fun canWakeListenLocked(instanceId: Long, now: Long): Boolean = !stopped &&
        instanceId == activeWakeInstanceId &&
        screenOn &&
        activeVoiceToken == 0L &&
        now >= wakeHoldUntil

    /**
     * Marks WakeService as owning AudioRecord and returns the attempt generation,
     * or -1 if wake listening is disallowed or another wake recorder is already active.
     */
    fun beginWakeRecording(instanceId: Long): Long = lock.withLock {
        if (wakeRecordingActive || !canWakeListenLocked(instanceId, SystemClock.elapsedRealtime())) {
            -1L
        } else {
            wakeRecordingActive = true
            generation
        }
    }

    fun isWakeAttemptCurrent(instanceId: Long, expectedGeneration: Long): Boolean = lock.withLock {
        expectedGeneration == generation && canWakeListenLocked(instanceId, SystemClock.elapsedRealtime())
    }

    fun notifyWakeReleased() {
        lock.withLock {
            wakeRecordingActive = false
            stateChanged.signalAll()
        }
    }

    /**
     * Atomically validates generation + cooldown before committing a wake handoff.
     */
    fun commitWakeTrigger(
        instanceId: Long,
        expectedGeneration: Long,
        trailingPcm: ByteArray?,
        cooldownMs: Long,
        handoffHoldMs: Long
    ): Long = lock.withLock {
        val now = SystemClock.elapsedRealtime()
        if (expectedGeneration != generation || !canWakeListenLocked(instanceId, now)) {
            return -1L
        }
        if (now < nextWakeAt) {
            return -2L
        }
        nextWakeAt = now + cooldownMs
        wakeHoldUntil = maxOf(wakeHoldUntil, now + handoffHoldMs)
        if (trailingPcm != null && trailingPcm.isNotEmpty()) {
            val len = minOf(trailingPcm.size, MAX_HANDOFF_BYTES)
            val start = trailingPcm.size - len
            handoffPcm = trailingPcm.copyOfRange(start, trailingPcm.size)
            handoffAt = now
        } else {
            handoffPcm = null
            handoffAt = 0L
        }
        stateChanged.signalAll()
        generation
    }

    fun isWakeLaunchValid(instanceId: Long, expectedGeneration: Long): Boolean = lock.withLock {
        !stopped &&
            instanceId == activeWakeInstanceId &&
            screenOn &&
            activeVoiceToken == 0L &&
            generation == expectedGeneration
    }

    fun acquireVoiceSession(): Long = lock.withLock {
        val token = ++nextToken
        activeVoiceToken = token
        generation++
        stateChanged.signalAll()
        token
    }

    fun waitForWakeRelease(timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        return lock.withLock {
            while (wakeRecordingActive) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0L) return false
                try {
                    stateChanged.await(remaining, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return !wakeRecordingActive
                }
            }
            true
        }
    }

    fun consumeHandoffPcm(token: Long): ByteArray = lock.withLock {
        val buffered = handoffPcm
        if (token == 0L || token != activeVoiceToken || buffered == null) {
            return ByteArray(0)
        }
        val age = SystemClock.elapsedRealtime() - handoffAt
        val data = if (age in 0L..HANDOFF_TTL_MS) buffered else ByteArray(0)
        handoffPcm = null
        handoffAt = 0L
        data
    }

    fun releaseVoiceSession(token: Long, resumeSettleMs: Long) {
        if (token == 0L) return
        lock.withLock {
            if (token != activeVoiceToken) return
            activeVoiceToken = 0L
            wakeHoldUntil = maxOf(wakeHoldUntil, SystemClock.elapsedRealtime() + resumeSettleMs)
            generation++
            stateChanged.signalAll()
        }
    }

    fun releaseMicForProcessing(token: Long) {
        releaseVoiceSession(token, 200L)
    }
}
