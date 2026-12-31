package local.tvvoice

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import java.io.IOException
import java.net.HttpURLConnection
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject

/**
 * Standalone On-TV Autonomous Agent Harness (zero LAN host / zero external CLI required).
 *
 * Follows Anthropic's Effective Agent Harness design:
 * 1. Deterministic fast-path for instant media/navigation/open/close commands (0 ms, $0 tokens).
 * 2. Static-first prompt caching layout (immutable system prompt + tool definitions + installed app table first).
 * 3. Multi-step Observe -> Think -> Act -> Verify loop with bounded steps and instant Back/barge-in cancellation.
 * 4. Automatic visual-context compaction (drops prior steps' JPEG frames so only the newest screen uses tokens).
 */
internal class TvAgentHarness(
    private val context: Context,
    private val registry: AppCapabilityRegistry,
    private val screen: ScreenController,
    private val privacy: PrivacyPolicy,
    private val llm: LlmProvider,
    private val maxSteps: Int
) : TvAgentOrchestrator {
    data class HarnessOutcome(
        val statusText: String = "",
        val question: String = "",
        val error: String = "",
        val completed: Boolean = true
    )

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun runTurn(
        transcript: String,
        initialSnapshot: ScreenController.Snapshot?,
        scope: VoiceSessionCoordinator.SessionScope,
        onStatus: (String) -> Unit,
        onConnection: (HttpURLConnection?) -> Unit,
        dismissOverlay: () -> Unit
    ): HarnessOutcome {
        val cleaned = transcript.trim()
        if (cleaned.isEmpty()) return HarnessOutcome(error = "No speech heard", completed = false)
        if (scope.isCancelled()) return HarnessOutcome(completed = false)

        // 1. Deterministic zero-latency local fast path (works even offline with zero API key).
        val fastAction = tryDeterministicRoute(cleaned)
        if (fastAction != null) {
            onStatus(cleaned)
            val err = executeOnMain(fastAction.first, fastAction.second, scope, dismissOverlay)
            return if (err.isNullOrEmpty()) {
                HarnessOutcome(statusText = cleaned, completed = true)
            } else {
                HarnessOutcome(statusText = cleaned, error = err, completed = false)
            }
        }

        // 2. Build static-first prompt prefix once (cacheable across every step in the loop).
        val staticSystemPrompt = buildStaticSystemPrompt(registry)
        val toolSpecs = buildToolSpecs()
        val messages = ArrayList<LlmMessage>()

        var currentSnapshot = initialSnapshot
        var lastSummary = cleaned
        var lastStateFingerprint = ""

        for (step in 1..maxSteps.coerceIn(1, 8)) {
            if (scope.isCancelled()) return HarnessOutcome(completed = false)

            // Compact old screenshots so only the current live frame consumes vision tokens.
            compactPriorImages(messages)

            val mediaPlaying = isMediaPlaying()
            val fingerprint = computeStateFingerprint(currentSnapshot, mediaPlaying)
            val stuckHint = step > 1 && fingerprint == lastStateFingerprint
            lastStateFingerprint = fingerprint

            val obsText = buildObservationText(
                userGoal = cleaned,
                step = step,
                maxSteps = maxSteps,
                snapshot = currentSnapshot,
                mediaPlaying = mediaPlaying,
                stuckHint = stuckHint
            )
            val imageB64 = if (privacy.shareScreenshots && llm.spec.supportsVision) {
                currentSnapshot?.screenshotJpeg
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { Base64.encodeToString(it, Base64.NO_WRAP) }
            } else {
                null
            }
            messages.add(LlmMessage(role = "user", text = obsText, imageBase64Jpeg = imageB64))

            if (step > 1) {
                onStatus("$cleaned · Step $step/$maxSteps")
            }

            val turn = try {
                llm.complete(
                    staticSystemPrompt = staticSystemPrompt,
                    tools = toolSpecs,
                    messages = messages,
                    onConnection = onConnection
                )
            } catch (err: IOException) {
                if (scope.isCancelled()) return HarnessOutcome(completed = false)
                return HarnessOutcome(
                    statusText = cleaned,
                    error = err.message ?: "Model request failed",
                    completed = false
                )
            }

            if (scope.isCancelled()) return HarnessOutcome(completed = false)
            messages.add(LlmMessage(role = "assistant", text = turn.text, toolCalls = turn.toolCalls))

            if (turn.toolCalls.isEmpty()) {
                val reply = turn.text.ifBlank { lastSummary }
                return HarnessOutcome(statusText = reply, completed = true)
            }

            var needsReobserve = false
            for (call in turn.toolCalls) {
                if (scope.isCancelled()) return HarnessOutcome(completed = false)
                when (call.name) {
                    "done" -> {
                        val summary = call.arguments.optString("summary", "").ifBlank { cleaned }
                        return HarnessOutcome(statusText = summary, completed = true)
                    }

                    "ask_user" -> {
                        val q = call.arguments.optString("question", "").trim()
                        if (q.isNotEmpty()) {
                            return HarnessOutcome(statusText = cleaned, question = q, completed = false)
                        }
                    }

                    "wait_ms" -> {
                        val ms = call.arguments.optLong("ms", 800L).coerceIn(150L, 3000L)
                        sleepCancellable(ms, scope)
                        messages.add(
                            LlmMessage(
                                role = "tool",
                                toolCallId = call.id,
                                toolName = call.name,
                                text = JSONObject().put("ok", true).put("waited_ms", ms).toString()
                            )
                        )
                        needsReobserve = true
                    }

                    else -> {
                        val (action, data) = mapToolCallToAction(call)
                        if (action.isEmpty()) {
                            messages.add(
                                LlmMessage(
                                    role = "tool",
                                    toolCallId = call.id,
                                    toolName = call.name,
                                    text = JSONObject().put("ok", false).put(
                                        "error",
                                        "Unknown or invalid tool arguments"
                                    ).toString()
                                )
                            )
                            needsReobserve = true
                            continue
                        }
                        val statusLabel = describeToolProgress(call)
                        if (statusLabel.isNotEmpty()) onStatus(statusLabel)
                        val execErr = executeOnMain(action, data, scope, dismissOverlay)
                        val resultJson = JSONObject()
                            .put("ok", execErr.isNullOrEmpty())
                            .put("action", action)
                        if (!execErr.isNullOrEmpty()) {
                            resultJson.put("error", execErr)
                        }
                        messages.add(
                            LlmMessage(
                                role = "tool",
                                toolCallId = call.id,
                                toolName = call.name,
                                text = resultJson.toString()
                            )
                        )
                        lastSummary = statusLabel.ifEmpty { cleaned }
                        // For single-step mode or terminal media controls, exit cleanly without an extra LLM call.
                        if (maxSteps == 1 && execErr.isNullOrEmpty()) {
                            return HarnessOutcome(statusText = lastSummary, completed = true)
                        }
                        needsReobserve = true
                    }
                }
            }

            if (needsReobserve && step < maxSteps && !scope.isCancelled()) {
                sleepCancellable(650L, scope)
                if (scope.isCancelled()) return HarnessOutcome(completed = false)
                currentSnapshot = runCatching {
                    screen.captureSnapshot(
                        includeUiTree = privacy.shareUiTree,
                        includeScreenshot = privacy.shareScreenshots
                    )
                }.getOrNull()
            }
        }

        return HarnessOutcome(statusText = lastSummary, completed = true)
    }

    internal fun tryDeterministicRoute(raw: String): Pair<String, JSONObject?>? {
        val norm = raw.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (norm.isEmpty()) return null
        return when (norm) {
            "pause", "pause it", "pause video", "stop playing" -> "media:pause" to null

            "play", "resume", "unpause", "continue playing" -> "media:play" to null

            "mute", "mute tv", "mute audio" -> "media:mute" to null

            "unmute", "unmute tv", "unmute audio" -> "media:unmute" to null

            "volume up", "louder", "turn it up" -> "media:volume_up" to null

            "volume down", "quieter", "turn it down" -> "media:volume_down" to null

            "go home", "home", "home screen" -> "media:home" to null

            "go back", "back" -> "media:back" to null

            "close this app", "close app", "exit app", "quit app" -> "close_app" to JSONObject()

            else -> {
                val openPrefix = listOf("open ", "launch ", "start ").firstOrNull { norm.startsWith(it) }
                if (openPrefix != null) {
                    val target = norm.removePrefix(openPrefix).trim()
                    val app = registry.getByKey(target)
                    if (app != null) return "app:${app.key}" to null
                }
                val closePrefix = listOf("close ", "exit ", "quit ").firstOrNull { norm.startsWith(it) }
                if (closePrefix != null) {
                    val target = norm.removePrefix(closePrefix).trim()
                    val app = registry.getByKey(target)
                    if (app != null) {
                        return "close_app" to JSONObject()
                            .put("app_key", app.key)
                            .put("package", app.packageName)
                            .put("label", app.label)
                    }
                }
                null
            }
        }
    }

    private fun mapToolCallToAction(call: LlmToolCall): Pair<String, JSONObject?> {
        val args = call.arguments
        return when (call.name) {
            "launch_app" -> {
                val key = args.optString("app_key", "").trim()
                if (key.isEmpty()) "" to null else "app:$key" to null
            }

            "search_in_app" -> {
                val key = args.optString("app_key", "").trim()
                val q = args.optString("query", "").trim()
                if (key.isEmpty() || q.isEmpty()) "" to null else "app_search:$key:$q" to null
            }

            "play_youtube_search" -> {
                val q = args.optString("query", "").trim()
                if (q.isEmpty()) "" to null else "youtube_search:$q" to null
            }

            "media_control" -> {
                val cmd = args.optString("command", "").trim().lowercase(Locale.ROOT)
                if (cmd.isEmpty()) "" to null else "media:$cmd" to null
            }

            "close_app" -> {
                val key = args.optString("app_key", "").trim()
                val data = JSONObject()
                if (key.isNotEmpty()) {
                    val app = registry.getByKey(key)
                    data.put("app_key", app?.key ?: key)
                    if (app != null) {
                        data.put("package", app.packageName)
                        data.put("label", app.label)
                    }
                }
                "close_app" to data
            }

            "app_settings" -> {
                val key = args.optString("app_key", "").trim()
                val data = JSONObject()
                if (key.isNotEmpty()) {
                    val app = registry.getByKey(key)
                    data.put("app_key", app?.key ?: key)
                    if (app != null) {
                        data.put("package", app.packageName)
                        data.put("label", app.label)
                    }
                }
                "app_settings" to data
            }

            "screen_select" -> {
                val data = JSONObject()
                val nodeId = args.optString("node_id", "").trim()
                val targetText = args.optString("target_text", "").trim()
                if (nodeId.isNotEmpty()) data.put("node_id", nodeId)
                if (targetText.isNotEmpty()) data.put("target_text", targetText)
                if (args.has("x") && args.has("y")) {
                    data.put("x", args.optDouble("x"))
                    data.put("y", args.optDouble("y"))
                }
                "screen_select" to data
            }

            "dpad" -> {
                val arr = args.optJSONArray("keys") ?: return "" to null
                val keys = ArrayList<String>()
                for (i in 0 until arr.length()) {
                    val k = arr.optString(i, "").trim().lowercase(Locale.ROOT)
                    if (k.isNotEmpty()) keys.add(k)
                }
                if (keys.isEmpty()) "" to null else "dpad:${keys.joinToString(",")}" to null
            }

            else -> "" to null
        }
    }

    private fun describeToolProgress(call: LlmToolCall): String {
        val args = call.arguments
        return when (call.name) {
            "launch_app" -> "Opening ${args.optString("app_key", "app")}…"
            "search_in_app" -> "Searching ${args.optString("app_key", "")} for ${args.optString("query", "")}…"
            "play_youtube_search" -> "Searching YouTube for ${args.optString("query", "")}…"
            "screen_select" -> "Selecting ${args.optString("target_text", "item")}…"
            "close_app" -> "Closing ${args.optString("app_key", "app")}…"
            "media_control" -> "Running ${args.optString("command", "control")}…"
            else -> ""
        }
    }

    private fun executeOnMain(
        action: String,
        actionData: JSONObject?,
        scope: VoiceSessionCoordinator.SessionScope,
        dismissOverlay: () -> Unit
    ): String? {
        val result = AtomicReference<String?>(null)
        val timedOut = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                if (scope.isCancelled() || timedOut.get()) {
                    result.set("Cancelled")
                    return@post
                }
                val err = registry.execute(
                    context = context,
                    action = action,
                    actionData = actionData,
                    screen = screen,
                    dpadDispatcher = null, // Standalone mode uses native Android Accessibility / API 33+ D-pad
                    dismissOverlay = dismissOverlay
                )
                result.set(err)
            } catch (err: Exception) {
                Log.w("TVHarness", "Action $action failed", err)
                result.set(err.message ?: "Action failed")
            } finally {
                latch.countDown()
            }
        }
        val completed = latch.await(4L, TimeUnit.SECONDS)
        if (!completed) {
            timedOut.set(true)
            return "Action timed out"
        }
        return result.get()
    }

    private fun compactPriorImages(messages: MutableList<LlmMessage>) {
        for (i in messages.indices) {
            val m = messages[i]
            if (m.imageBase64Jpeg != null) {
                messages[i] = m.copy(imageBase64Jpeg = null)
            }
        }
    }

    private fun isMediaPlaying(): Boolean = try {
        context.getSystemService(AudioManager::class.java)?.isMusicActive == true
    } catch (_: Exception) {
        false
    }

    private fun computeStateFingerprint(snapshot: ScreenController.Snapshot?, mediaPlaying: Boolean): String {
        val pkg = snapshot?.packageName.orEmpty()
        val nodeSig = snapshot?.nodes?.take(12)?.joinToString("|") { "${it.index}:${it.text}:${it.focused}" }.orEmpty()
        return "$pkg#$mediaPlaying#$nodeSig"
    }

    private fun sleepCancellable(ms: Long, scope: VoiceSessionCoordinator.SessionScope) {
        val end = System.currentTimeMillis() + ms
        while (!scope.isCancelled() && System.currentTimeMillis() < end) {
            try {
                Thread.sleep(50L)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    companion object {
        internal fun buildStaticSystemPrompt(registry: AppCapabilityRegistry): String {
            val appsJson = registry.toManifestJson().toString()
            val dpadCap = if (Build.VERSION.SDK_INT >= 33) {
                "supported natively (Android ${Build.VERSION.SDK_INT})"
            } else {
                "unavailable in standalone mode on Android ${Build.VERSION.SDK_INT} — prefer screen_select/intents"
            }
            return """
You are TV Voice, an autonomous Android TV agent harness operating directly on the user's television.
Goal: accomplish the user's spoken request cleanly, safely, and in as few steps as possible using the provided tools.

Rules:
- Only use `app_key` values that appear in INSTALLED_TV_APPS below. Never invent package names or keys.
- Prefer direct intent tools (`launch_app`, `search_in_app`, `play_youtube_search`, `media_control`, `close_app`) over blind D-pad stepping whenever possible.
- Native D-pad status: $dpadCap.
- When selecting an item visible on the current TV screen, prefer `screen_select` with `node_id` or `target_text` from the Accessibility UI tree, or normalized `(x, y)` coordinates from the screenshot.
- You may batch related tool calls in one step when safe, then verify the post-action screen observation (including MEDIA_PLAYING) on the next step before calling `done(summary)`.
- If the request is genuinely ambiguous (e.g., multiple matching titles or missing info), call `ask_user(question)` with one short spoken question.
- Never fabricate playback success; if an app isn't installed or an action fails, report it concisely via `done`.

INSTALLED_TV_APPS:
$appsJson
            """.trimIndent()
        }

        internal fun buildObservationText(
            userGoal: String,
            step: Int,
            maxSteps: Int,
            snapshot: ScreenController.Snapshot?,
            mediaPlaying: Boolean = false,
            stuckHint: Boolean = false
        ): String {
            val sb = StringBuilder()
            sb.append("USER_GOAL: ").append(userGoal).append('\n')
            sb.append("STEP: ").append(step).append('/').append(maxSteps).append('\n')
            sb.append("MEDIA_PLAYING: ").append(mediaPlaying).append('\n')
            if (stuckHint) {
                sb.append(
                    "NOTE: Screen state did not change after the previous action; try a different target, wait_ms, or ask_user.\n"
                )
            }
            if (snapshot != null) {
                sb.append("FOREGROUND_PACKAGE: ").append(snapshot.packageName).append('\n')
                if (snapshot.nodes.isNotEmpty()) {
                    val nodesArr = JSONArray()
                    for (node in snapshot.nodes) nodesArr.put(node.toJson())
                    sb.append("ACCESSIBILITY_UI_TREE: ").append(nodesArr.toString().take(4500)).append('\n')
                } else {
                    sb.append("ACCESSIBILITY_UI_TREE: unavailable_or_disabled\n")
                }
            } else {
                sb.append("SCREEN_OBSERVATION: unavailable_or_disabled_by_privacy_policy\n")
            }
            return sb.toString()
        }

        internal fun buildToolSpecs(): List<LlmToolSpec> = listOf(
            LlmToolSpec(
                name = "launch_app",
                description = "Launch an installed Android TV app by its app_key from INSTALLED_TV_APPS.",
                parametersSchema = schema(
                    mapOf("app_key" to prop("string", "Key from INSTALLED_TV_APPS")),
                    listOf("app_key")
                )
            ),
            LlmToolSpec(
                name = "search_in_app",
                description = "Search for a title or topic inside an installed TV app.",
                parametersSchema = schema(
                    mapOf(
                        "app_key" to prop("string", "Key from INSTALLED_TV_APPS"),
                        "query" to prop("string", "Search query")
                    ),
                    listOf("app_key", "query")
                )
            ),
            LlmToolSpec(
                name = "play_youtube_search",
                description = "Search and open videos on YouTube or SmartTube.",
                parametersSchema = schema(
                    mapOf("query" to prop("string", "YouTube search query")),
                    listOf("query")
                )
            ),
            LlmToolSpec(
                name = "media_control",
                description = "Control playback, volume, Home, or Back on the TV.",
                parametersSchema = schema(
                    mapOf(
                        "command" to JSONObject()
                            .put("type", "string")
                            .put(
                                "enum",
                                JSONArray(
                                    listOf(
                                        "play",
                                        "pause",
                                        "mute",
                                        "unmute",
                                        "volume_up",
                                        "volume_down",
                                        "next",
                                        "previous",
                                        "home",
                                        "back"
                                    )
                                )
                            )
                    ),
                    listOf("command")
                )
            ),
            LlmToolSpec(
                name = "close_app",
                description = "Close the current foreground TV app or a specific app_key.",
                parametersSchema = schema(
                    mapOf(
                        "app_key" to prop("string", "Optional app_key; omit to close foreground app")
                    ),
                    emptyList()
                )
            ),
            LlmToolSpec(
                name = "app_settings",
                description = "Open Android TV App Info settings (e.g., Force Stop) for an app_key.",
                parametersSchema = schema(
                    mapOf("app_key" to prop("string", "Optional app_key; omit for foreground app")),
                    emptyList()
                )
            ),
            LlmToolSpec(
                name = "screen_select",
                description = "Select an on-screen item via node_id, target_text, or (x, y) in [0, 1].",
                parametersSchema = schema(
                    mapOf(
                        "node_id" to prop("string", "Exact node id from ACCESSIBILITY_UI_TREE"),
                        "target_text" to prop("string", "Visible label text of the item"),
                        "x" to prop("number", "Normalized horizontal coordinate 0.0..1.0"),
                        "y" to prop("number", "Normalized vertical coordinate 0.0..1.0")
                    ),
                    emptyList()
                )
            ),
            LlmToolSpec(
                name = "dpad",
                description = "Send D-pad navigation keys (up, down, left, right, enter, back, home).",
                parametersSchema = schema(
                    mapOf(
                        "keys" to JSONObject()
                            .put("type", "array")
                            .put("items", JSONObject().put("type", "string"))
                    ),
                    listOf("keys")
                )
            ),
            LlmToolSpec(
                name = "wait_ms",
                description = "Wait briefly (300-2500 ms) for app UI to load before re-observing.",
                parametersSchema = schema(
                    mapOf("ms" to prop("integer", "Milliseconds to wait")),
                    listOf("ms")
                )
            ),
            LlmToolSpec(
                name = "ask_user",
                description = "Speak one short clarifying question to the user and listen for their reply.",
                parametersSchema = schema(
                    mapOf("question" to prop("string", "Short spoken question")),
                    listOf("question")
                )
            ),
            LlmToolSpec(
                name = "done",
                description = "Finish the task and display a short confirmation summary on the TV.",
                parametersSchema = schema(
                    mapOf("summary" to prop("string", "Concise confirmation for the viewer")),
                    listOf("summary")
                )
            )
        )

        private fun prop(type: String, description: String): JSONObject =
            JSONObject().put("type", type).put("description", description)

        private fun schema(props: Map<String, JSONObject>, required: List<String>): JSONObject {
            val propsObj = JSONObject()
            for ((k, v) in props) propsObj.put(k, v)
            return JSONObject()
                .put("type", "object")
                .put("properties", propsObj)
                .put("required", JSONArray(required))
        }
    }
}
