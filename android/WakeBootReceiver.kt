package local.tvvoice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Restores local hands-free wake monitoring immediately after sideloaded APK upgrades
 * (`ACTION_MY_PACKAGE_REPLACED`) or device boot, even if Android temporarily unbinds
 * the system [Assistant] role during an update.
 */
class WakeBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_MY_PACKAGE_REPLACED || action == Intent.ACTION_BOOT_COMPLETED) {
            WakeService.ensureStarted(context.applicationContext)
        }
    }
}
