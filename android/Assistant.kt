package local.tvvoice

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.util.Log

/**
 * Standard Android [VoiceInteractionService] anchoring local wake-word monitoring
 * and launching hands-free sessions across Android TV devices.
 */
class Assistant : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        current = this
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            try {
                startForegroundService(Intent(this, WakeService::class.java))
            } catch (_: IllegalStateException) {
                Log.w("TVWake", "Open TV Voice to start the microphone")
            }
        }
    }

    override fun onShutdown() {
        if (current === this) current = null
        stopService(Intent(this, WakeService::class.java))
        super.onShutdown()
    }

    companion object {
        @Volatile
        private var current: Assistant? = null

        fun isActive(): Boolean = current != null

        fun wake(fallbackContext: Context?) {
            val active = current
            if (active != null) {
                try {
                    val args = Bundle().apply { putBoolean("from_wake", true) }
                    active.showSession(args, 0)
                    return
                } catch (err: RuntimeException) {
                    Log.w("TVWake", "VoiceInteractionService showSession failed, falling back", err)
                }
            }
            // Fallback when TV Voice is not currently bound as the system VoiceInteractionService.
            val ctx = fallbackContext ?: return
            val intent = Intent(ctx, Voice::class.java)
                .setAction(Intent.ACTION_ASSIST)
                .putExtra("native", true)
                .putExtra("from_wake", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                ctx.startActivity(intent)
            } catch (err: ActivityNotFoundException) {
                Log.w("TVWake", "Fallback Voice launch failed", err)
            } catch (err: SecurityException) {
                Log.w("TVWake", "Fallback Voice launch failed", err)
            }
        }
    }
}
