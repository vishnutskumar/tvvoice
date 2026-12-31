package local.tvvoice

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Standard Android [AccessibilityService] providing:
 * 1) Hardware remote Back-key cancellation of active hands-free voice sessions (even when
 *    [Voice] uses FLAG_NOT_FOCUSABLE), consuming the full DOWN + repeat + UP gesture.
 * 2) Hardware remote voice-button shortcut across Android TV remotes.
 * 3) Active service handle for [ScreenController], [AppExitController], and [AccessibilityDpadExecutor].
 */
class Shortcut : AccessibilityService() {
    private val consumedBackDownTimes = HashMap<Int, Long>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        connectionObservers.toList().forEach { it() }
        Log.i("TVVoice", "Accessibility service connected")
        WakeService.ensureStarted(this)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) {
            instance = null
            connectionObservers.toList().forEach { it() }
        }
        consumedBackDownTimes.clear()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
            connectionObservers.toList().forEach { it() }
        }
        consumedBackDownTimes.clear()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            return handleBackCancel(event)
        }
        val key = event.keyCode
        val isVoiceKey = key == KeyEvent.KEYCODE_ASSIST ||
            key == KeyEvent.KEYCODE_VOICE_ASSIST ||
            key == KeyEvent.KEYCODE_SEARCH ||
            event.scanCode == SCAN_CODE_SEARCH
        if (!isVoiceKey) return false

        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            Log.i("TVVoice", "Local voice shortcut")
            startActivity(
                Intent(this, Voice::class.java)
                    .setAction(Intent.ACTION_ASSIST)
                    .putExtra("native", true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        return true
    }

    private fun handleBackCancel(event: KeyEvent): Boolean {
        val device = event.deviceId
        return when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    consumedBackDownTimes.remove(device)
                    if (VoiceSessionCoordinator.cancelActive()) {
                        consumedBackDownTimes[device] = event.downTime
                    }
                }
                consumedBackDownTimes[device] == event.downTime
            }

            KeyEvent.ACTION_UP -> {
                if (consumedBackDownTimes[device] == event.downTime) {
                    consumedBackDownTimes.remove(device)
                    true
                } else {
                    false
                }
            }

            else -> false
        }
    }

    companion object {
        private const val SCAN_CODE_SEARCH: Int = 217

        @Volatile
        private var instance: Shortcut? = null

        private val connectionObservers = mutableSetOf<() -> Unit>()

        fun observeConnection(observer: () -> Unit) {
            connectionObservers.add(observer)
        }

        fun removeConnectionObserver(observer: () -> Unit) {
            connectionObservers.remove(observer)
        }

        fun current(): Shortcut? = instance
    }
}
