package local.tvvoice

import android.accessibilityservice.AccessibilityService
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityWindowInfo

/** Lightweight resolver identifying the foreground TV app package without capturing screenshots. */
internal object ForegroundAppResolver {
    fun resolveForegroundPackage(service: Shortcut?): String? {
        if (service == null) return null
        val selfPkg = service.packageName
        val windows = service.windows
        if (windows != null) {
            var bestPkg: String? = null
            var bestLayer = Int.MIN_VALUE
            for (win in windows) {
                if (win == null || win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = win.root ?: continue
                try {
                    val pkg = root.packageName?.toString()
                    if (!pkg.isNullOrEmpty() && pkg != selfPkg && win.layer >= bestLayer) {
                        bestPkg = pkg
                        bestLayer = win.layer
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    root.recycle()
                }
            }
            if (bestPkg != null) return bestPkg
        }
        val active = service.rootInActiveWindow ?: return null
        return try {
            val pkg = active.packageName?.toString()
            if (pkg.isNullOrEmpty() || pkg == selfPkg) null else pkg
        } finally {
            @Suppress("DEPRECATION")
            active.recycle()
        }
    }
}

/**
 * Standard non-root, zero-ADB foreground app-exit controller.
 * Uses Android's public [AccessibilityService.GLOBAL_ACTION_HOME] (consistent across API 30-35)
 * and [Settings.ACTION_APPLICATION_DETAILS_SETTINGS] when a user explicitly asks to force-stop.
 */
internal object AppExitController {
    enum class ExitResult {
        HOME_REQUESTED,
        TARGET_NOT_FOREGROUND,
        FOREGROUND_UNKNOWN,
        UNAVAILABLE
    }

    private val main = Handler(Looper.getMainLooper())
    private const val POST_DISMISS_DELAY_MS = 140L

    fun exitForeground(context: Context, expectedPackage: String?): ExitResult {
        val service = Shortcut.current()
        if (expectedPackage != null) {
            val fgPkg = ForegroundAppResolver.resolveForegroundPackage(service)
                ?: return ExitResult.FOREGROUND_UNKNOWN
            if (fgPkg != expectedPackage) {
                return ExitResult.TARGET_NOT_FOREGROUND
            }
        }
        if (service != null) {
            main.postDelayed(
                {
                    val active = Shortcut.current() ?: return@postDelayed
                    if (expectedPackage != null) {
                        val currentFg = ForegroundAppResolver.resolveForegroundPackage(active)
                        if (currentFg != null && currentFg != expectedPackage) {
                            Log.i("TVVoice", "Skipping close_app: foreground changed to $currentFg")
                            return@postDelayed
                        }
                    }
                    val ok = active.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                    Log.i("TVVoice", "GLOBAL_ACTION_HOME=$ok (expected=$expectedPackage)")
                },
                POST_DISMISS_DELAY_MS
            )
            return ExitResult.HOME_REQUESTED
        }
        return try {
            context.startActivity(
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            ExitResult.HOME_REQUESTED
        } catch (err: ActivityNotFoundException) {
            Log.w("TVVoice", "Home fallback failed", err)
            ExitResult.UNAVAILABLE
        } catch (err: SecurityException) {
            Log.w("TVVoice", "Home fallback failed", err)
            ExitResult.UNAVAILABLE
        }
    }

    fun openAppSettings(context: Context, packageName: String): String? = try {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        null
    } catch (err: ActivityNotFoundException) {
        Log.w("TVVoice", "Could not open app settings for $packageName", err)
        "App settings unavailable"
    } catch (err: SecurityException) {
        Log.w("TVVoice", "Could not open app settings for $packageName", err)
        "App settings unavailable"
    }
}
