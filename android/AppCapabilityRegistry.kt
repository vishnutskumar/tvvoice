package local.tvvoice

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.util.Log
import android.view.KeyEvent
import java.util.Locale
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Dynamically discovers installed Android TV apps and their intent capabilities
 * via Android's [PackageManager] (zero hardcoded app names) and executes validated TV actions.
 */
internal class AppCapabilityRegistry private constructor(private val byKey: Map<String, AppInfo>) {
    /** Transport-agnostic D-pad navigation dispatcher (DIP). */
    fun interface DpadDispatcher {
        @Throws(Exception::class)
        fun dispatch(keys: Array<String>)
    }

    data class AppInfo(
        val key: String,
        val label: String,
        val packageName: String,
        val launchIntent: Intent,
        val capabilities: Set<String>
    ) {
        fun supports(capability: String): Boolean = capabilities.contains(capability)

        fun toJson(): JSONObject = JSONObject().apply {
            try {
                put("key", key)
                put("label", label)
                put("package", packageName)
                put("capabilities", JSONArray(capabilities.sorted()))
            } catch (_: JSONException) {
            }
        }
    }

    fun toManifestJson(): JSONArray {
        val array = JSONArray()
        for (key in byKey.keys.sorted()) {
            byKey[key]?.let { array.put(it.toJson()) }
        }
        return array
    }

    fun getByKey(key: String?): AppInfo? = byKey[normalizeKey(key)]

    fun findFirstWithCapability(capability: String): AppInfo? =
        byKey.keys.sorted().asSequence().mapNotNull { byKey[it] }.firstOrNull { it.supports(capability) }

    /**
     * Executes an action string (and optional structured [actionData]) on Android TV.
     * Returns null on success or a short viewer-facing error message on failure.
     */
    fun execute(
        context: Context,
        action: String?,
        actionData: JSONObject?,
        screen: ScreenController,
        dpadDispatcher: DpadDispatcher?,
        dismissOverlay: (() -> Unit)?
    ): String? {
        if (action.isNullOrEmpty()) return null

        return when {
            action.startsWith("app:") -> {
                val app = getByKey(action.substring(4)) ?: return "App unavailable"
                safeStartActivity(context, app.launchIntent, "Couldn’t open ${app.label}")
            }

            action.startsWith("app_search:") -> {
                val rest = action.substring("app_search:".length)
                val sep = rest.indexOf(':')
                if (sep <= 0 || sep >= rest.length - 1) return "Invalid search request"
                val app = getByKey(rest.substring(0, sep))
                val query = rest.substring(sep + 1).trim()
                executeAppSearch(context, app, query)
            }

            action.startsWith("youtube_search:") -> {
                val query = action.substring("youtube_search:".length).trim()
                executeAppSearch(context, findFirstWithCapability(CAP_DEEPLINK_YOUTUBE), query)
            }

            YOUTUBE_VIDEO_REGEX.matches(action) -> {
                val videoId = action.substring("youtube_video:".length)
                val play = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$videoId"))
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                findFirstWithCapability(CAP_DEEPLINK_YOUTUBE)?.let { play.setPackage(it.packageName) }
                safeStartActivity(context, play, "Video player unavailable")
            }

            NUVIO_DEEPLINK_REGEX.matches(action) -> {
                val parts = action.split(':')
                val kind = parts[1]
                val imdbId = parts[2]
                val nuvioApp = findFirstWithCapability(CAP_DEEPLINK_NUVIO)
                if (nuvioApp != null) {
                    val open = Intent(Intent.ACTION_VIEW, Uri.parse("nuvio://$kind/$imdbId"))
                        .setPackage(nuvioApp.packageName)
                        // Nuvio parses deep-link intent.data in onCreate(), not onNewIntent().
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    return safeStartActivity(context, open, "Couldn’t open ${nuvioApp.label}")
                }
                val stremioApp = findFirstWithCapability(CAP_DEEPLINK_STREMIO)
                if (stremioApp != null) {
                    val open = Intent(Intent.ACTION_VIEW, Uri.parse("stremio://detail/$kind/$imdbId"))
                        .setPackage(stremioApp.packageName)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    return safeStartActivity(context, open, "Couldn’t open ${stremioApp.label}")
                }
                "Media app unavailable"
            }

            action.startsWith("dpad:") -> executeDpad(action, dpadDispatcher, dismissOverlay)

            action.startsWith("screen_select:") -> executeScreenSelect(action, actionData, screen, dismissOverlay)

            action == "close_app" -> {
                dismissOverlay?.invoke()
                val res = AppExitController.exitForeground(context, expectedPackage = null)
                if (res == AppExitController.ExitResult.HOME_REQUESTED) null else "Couldn’t close app"
            }

            action.startsWith("close_app:") -> {
                val app = getByKey(action.substring("close_app:".length)) ?: return "App unavailable"
                when (AppExitController.exitForeground(context, expectedPackage = app.packageName)) {
                    AppExitController.ExitResult.HOME_REQUESTED -> {
                        dismissOverlay?.invoke()
                        null
                    }

                    AppExitController.ExitResult.TARGET_NOT_FOREGROUND -> "${app.label} isn’t open"

                    AppExitController.ExitResult.FOREGROUND_UNKNOWN -> "Enable TV Voice accessibility"

                    AppExitController.ExitResult.UNAVAILABLE -> "Couldn’t close ${app.label}"
                }
            }

            action.startsWith("app_settings:") -> {
                val app = getByKey(action.substring("app_settings:".length)) ?: return "App unavailable"
                dismissOverlay?.invoke()
                AppExitController.openAppSettings(context, app.packageName)
            }

            else -> executeControl(context, action, screen, dismissOverlay)
        }
    }

    private fun executeDpad(action: String, dpadDispatcher: DpadDispatcher?, dismissOverlay: (() -> Unit)?): String? {
        val rawKeys = action.substring("dpad:".length).trim()
        if (rawKeys.isEmpty()) return "Invalid navigation target"
        val keys = rawKeys.split(',').toTypedArray()
        if (Build.VERSION.SDK_INT < 33 && dpadDispatcher == null) {
            return "On-device D-pad navigation requires Android 13+ or Local LAN Host Remote v2"
        }
        dismissOverlay?.invoke()
        Thread(
            {
                try {
                    Thread.sleep(220L)
                    // Prefer native on-device Android 13+ Accessibility global D-pad actions.
                    if (AccessibilityDpadExecutor.dispatchIfSupported(keys)) {
                        return@Thread
                    }
                    if (dpadDispatcher == null) {
                        Log.w("TVVoice", "No D-pad transport available for keys: $rawKeys")
                        return@Thread
                    }
                    dpadDispatcher.dispatch(keys)
                    Log.i("TVVoice", "D-pad navigation sent via Remote v2: $rawKeys")
                } catch (err: Exception) {
                    Log.w("TVVoice", "D-pad navigation failed", err)
                }
            },
            "TVVoiceDpad"
        ).start()
        return null
    }

    private fun executeScreenSelect(
        action: String,
        actionData: JSONObject?,
        screen: ScreenController,
        dismissOverlay: (() -> Unit)?
    ): String? {
        val parts = action.split(':')
        if (parts.size != 4) return "Invalid screen target"
        val nodeIndex = parts[1].toIntOrNull() ?: return "Invalid screen target"
        val x = parts[2].toIntOrNull() ?: return "Invalid screen target"
        val y = parts[3].toIntOrNull() ?: return "Invalid screen target"
        val label = actionData?.optString("value", "").orEmpty()
        if (!screen.isReady()) return "Enable TV Voice accessibility"
        dismissOverlay?.invoke()
        screen.selectAfterDismiss(nodeIndex, x, y, label)
        return null
    }

    private fun executeAppSearch(context: Context, app: AppInfo?, query: String): String? {
        if (app == null) return "Search app unavailable"
        if (query.isEmpty() || query.codePointCount(0, query.length) > MAX_QUERY_CODEPOINTS) {
            return "Invalid search query"
        }
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_SINGLE_TOP

        if (app.supports(CAP_DEEPLINK_YOUTUBE)) {
            val uri = Uri.Builder()
                .scheme("https")
                .authority("www.youtube.com")
                .path("results")
                .appendQueryParameter("search_query", query)
                .build()
            val search = Intent("android.media.action.MEDIA_PLAY_FROM_SEARCH", uri)
                .setPackage(app.packageName)
                .putExtra("query", query)
                .putExtra(SearchManager.QUERY, query)
                .addFlags(flags)
            if (safeStartActivity(context, search, null) == null) return null
            val fallbackView = Intent(Intent.ACTION_VIEW, uri)
                .setPackage(app.packageName)
                .addFlags(flags)
            return safeStartActivity(context, fallbackView, "${app.label} search unavailable")
        }

        if (app.supports(CAP_SEARCH_MEDIA)) {
            val search = Intent("android.media.action.MEDIA_PLAY_FROM_SEARCH")
                .setPackage(app.packageName)
                .putExtra("query", query)
                .putExtra(SearchManager.QUERY, query)
                .addFlags(flags)
            if (safeStartActivity(context, search, null) == null) return null
        }

        if (app.supports(CAP_SEARCH_ACTION)) {
            val search = Intent(Intent.ACTION_SEARCH)
                .setPackage(app.packageName)
                .putExtra("query", query)
                .putExtra(SearchManager.QUERY, query)
                .addFlags(flags)
            if (safeStartActivity(context, search, null) == null) return null
        }

        return "${app.label} search unavailable"
    }

    private fun executeControl(
        context: Context,
        action: String,
        screen: ScreenController,
        dismissOverlay: (() -> Unit)?
    ): String? {
        val audio = context.getSystemService(AudioManager::class.java)
        return when (action) {
            "home" -> safeStartActivity(
                context,
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                "Couldn’t go home"
            )

            "back" -> {
                dismissOverlay?.invoke()
                if (screen.isReady()) screen.performBackAfterDismiss()
                null
            }

            "mute" -> {
                audio?.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_MUTE,
                    AudioManager.FLAG_SHOW_UI
                )
                null
            }

            "unmute" -> {
                audio?.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_UNMUTE,
                    AudioManager.FLAG_SHOW_UI
                )
                null
            }

            "volume_up" -> {
                audio?.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_RAISE,
                    AudioManager.FLAG_SHOW_UI
                )
                null
            }

            "volume_down" -> {
                audio?.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_LOWER,
                    AudioManager.FLAG_SHOW_UI
                )
                null
            }

            "play", "pause" -> {
                val key = if (action == "play") KeyEvent.KEYCODE_MEDIA_PLAY else KeyEvent.KEYCODE_MEDIA_PAUSE
                audio?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
                audio?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
                null
            }

            else -> "Unsupported action"
        }
    }

    companion object {
        const val CAP_LAUNCH: String = "launch"
        const val CAP_SEARCH_ACTION: String = "search:action"
        const val CAP_SEARCH_MEDIA: String = "search:media"
        const val CAP_DEEPLINK_NUVIO: String = "deeplink:nuvio"
        const val CAP_DEEPLINK_STREMIO: String = "deeplink:stremio"
        const val CAP_DEEPLINK_YOUTUBE: String = "deeplink:youtube"

        private const val MAX_QUERY_CODEPOINTS: Int = 100
        private val NON_ALNUM_REGEX = Regex("[^\\p{L}\\p{N}]")
        private val YOUTUBE_VIDEO_REGEX = Regex("youtube_video:[A-Za-z0-9_-]{11}")
        private val NUVIO_DEEPLINK_REGEX = Regex("nuvio:(series|movie):tt[0-9]{7,10}")

        fun normalizeKey(text: String?): String = text?.lowercase(Locale.ROOT)?.replace(NON_ALNUM_REGEX, "").orEmpty()

        fun discover(context: Context): AppCapabilityRegistry {
            val pm = context.packageManager
            val selfPkg = context.packageName

            val searchActionPkgs = packagesHandling(pm, Intent(Intent.ACTION_SEARCH))
            val searchMediaPkgs = packagesHandling(pm, Intent("android.media.action.MEDIA_PLAY_FROM_SEARCH"))
            val nuvioPkgs = packagesHandling(pm, Intent(Intent.ACTION_VIEW, Uri.parse("nuvio://movie/tt0000000")))
            val stremioPkgs =
                packagesHandling(pm, Intent(Intent.ACTION_VIEW, Uri.parse("stremio://detail/movie/tt0000000")))
            val youtubePkgs =
                packagesHandling(
                    pm,
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
                )
            val youtubeSearchPkgs = packagesHandling(
                pm,
                Intent(
                    "android.media.action.MEDIA_PLAY_FROM_SEARCH",
                    Uri.parse("https://www.youtube.com/results?search_query=test")
                )
            )

            val launchIntents = HashMap<String, Intent>()
            val labels = HashMap<String, String>()
            val keyToPkg = HashMap<String, String>()
            val ambiguousKeys = HashSet<String>()

            for (category in arrayOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)) {
                val query = Intent(Intent.ACTION_MAIN).addCategory(category)
                for (info in pm.queryIntentActivities(query, 0)) {
                    val activityInfo = info.activityInfo ?: continue
                    val pkg = activityInfo.packageName
                    if (pkg == selfPkg || !activityInfo.exported) continue
                    val label = info.loadLabel(pm).toString().trim()
                    val key = normalizeKey(label)
                    if (key.isEmpty()) continue
                    val existing = keyToPkg[key]
                    if (existing != null && existing != pkg) {
                        ambiguousKeys.add(key)
                        continue
                    }
                    if (existing == null) {
                        keyToPkg[key] = pkg
                        labels[key] = label
                        launchIntents[key] = Intent(query)
                            .setClassName(pkg, activityInfo.name)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
            }
            for (amb in ambiguousKeys) {
                keyToPkg.remove(amb)
                labels.remove(amb)
                launchIntents.remove(amb)
            }

            val byKey = HashMap<String, AppInfo>(keyToPkg.size)
            for ((key, pkg) in keyToPkg) {
                val caps = LinkedHashSet<String>().apply {
                    add(CAP_LAUNCH)
                    if (pkg in searchActionPkgs) add(CAP_SEARCH_ACTION)
                    if (pkg in searchMediaPkgs || pkg in youtubeSearchPkgs) add(CAP_SEARCH_MEDIA)
                    if (pkg in nuvioPkgs) add(CAP_DEEPLINK_NUVIO)
                    if (pkg in stremioPkgs) add(CAP_DEEPLINK_STREMIO)
                    if (pkg in youtubePkgs || pkg in youtubeSearchPkgs) add(CAP_DEEPLINK_YOUTUBE)
                }
                val label = labels[key] ?: continue
                val launch = launchIntents[key] ?: continue
                byKey[key] = AppInfo(key, label, pkg, launch, caps)
            }
            return AppCapabilityRegistry(byKey)
        }

        private fun packagesHandling(pm: PackageManager, intent: Intent): Set<String> {
            val pkgs = HashSet<String>()
            runCatching {
                for (info in pm.queryIntentActivities(intent, 0)) {
                    val act = info.activityInfo
                    if (act != null && act.exported) {
                        pkgs.add(act.packageName)
                    }
                }
            }
            return pkgs
        }

        private fun safeStartActivity(context: Context, intent: Intent, fallbackError: String?): String? = try {
            context.startActivity(intent)
            null
        } catch (err: ActivityNotFoundException) {
            Log.w("TVVoice", "startActivity failed for $intent", err)
            fallbackError
        } catch (err: SecurityException) {
            Log.w("TVVoice", "startActivity failed for $intent", err)
            fallbackError
        }
    }
}
