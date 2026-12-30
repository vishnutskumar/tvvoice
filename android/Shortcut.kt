package local.tvvoice

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Standard Android [AccessibilityService] providing:
 * 1) Hardware remote voice-button shortcut across Android TV remotes.
 * 2) Active service handle for [ScreenController] and [AccessibilityDpadExecutor].
 */
class Shortcut : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i("TVVoice", "Accessibility service connected")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onKeyEvent(event: KeyEvent): Boolean {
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

    companion object {
        private const val SCAN_CODE_SEARCH: Int = 217

        @Volatile
        private var instance: Shortcut? = null

        fun current(): Shortcut? = instance
    }
}
