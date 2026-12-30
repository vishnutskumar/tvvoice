package local.tvvoice

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.util.Log
import java.util.Locale

/**
 * Native on-device Android 13+ (API 33+) D-pad executor using public AccessibilityService
 * GLOBAL_ACTION_DPAD_* primitives. Works across ARMv7/ARMv8 TVs with zero ADB or pairing.
 * On API 30-32 devices, returns false so callers fall back to backend Android TV Remote v2.
 */
internal object AccessibilityDpadExecutor {
    private const val KEY_DELAY_MS: Long = 140L

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= 33 && Shortcut.current() != null

    fun dispatchIfSupported(keys: Array<String>?): Boolean {
        if (!isSupported() || keys.isNullOrEmpty()) return false
        val service = Shortcut.current() ?: return false

        val actions = IntArray(keys.size)
        for (i in keys.indices) {
            val action = toGlobalAction(keys[i])
            if (action < 0) return false
            actions[i] = action
        }

        for (i in actions.indices) {
            if (!service.performGlobalAction(actions[i])) {
                Log.w("TVVoice", "Native API 33+ global D-pad action rejected at index $i")
                return false
            }
            if (i + 1 < actions.size) {
                try {
                    Thread.sleep(KEY_DELAY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        Log.i("TVVoice", "Executed ${actions.size} keys via native Android 13+ Accessibility D-pad")
        return true
    }

    private fun toGlobalAction(rawKey: String?): Int = when (rawKey?.trim()?.lowercase(Locale.ROOT)) {
        "up" -> AccessibilityService.GLOBAL_ACTION_DPAD_UP
        "down" -> AccessibilityService.GLOBAL_ACTION_DPAD_DOWN
        "left" -> AccessibilityService.GLOBAL_ACTION_DPAD_LEFT
        "right" -> AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT
        "enter" -> AccessibilityService.GLOBAL_ACTION_DPAD_CENTER
        "back" -> AccessibilityService.GLOBAL_ACTION_BACK
        else -> -1
    }
}
