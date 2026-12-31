package local.tvvoice

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject

/**
 * Well-defined modular pipeline contracts (SOLID DIP / OCP) separating:
 * 1. [SpeechTranscriber]: swappable Voice -> Text engine (Vosk on-device, Speaches, Whisper, Gemini Audio, Realtime SDK)
 * 2. [TvAgentOrchestrator]: swappable Reasoning & Action orchestrator (On-TV BYOK Harness vs. LAN Host CLI agent)
 * 3. [VoiceTurnPipeline]: unified turn execution interface consumed by [Voice] with zero backend branching.
 */
internal data class VoiceTurnRequest(
    val pcm16: ByteArray,
    val sessionId: String,
    val registry: AppCapabilityRegistry,
    val screenSnapshot: ScreenController.Snapshot?,
    val privacy: PrivacyPolicy
)

internal interface VoiceTurnCallbacks {
    val activeConnectionRef: AtomicReference<HttpURLConnection?>

    fun onStatus(text: String)

    fun dismissOverlay()
}

internal sealed interface VoiceTurnOutcome {
    /** Action(s) already executed autonomously inside the pipeline (multi-step LAN Host or On-TV Harness). */
    data class Completed(val summary: String) : VoiceTurnOutcome

    /** Single deferred action returned by a remote host to be executed on the TV main thread. */
    data class DeferredAction(val transcript: String, val action: String, val actionData: JSONObject?) :
        VoiceTurnOutcome

    /** Follow-up clarifying question to speak via TTS and listen for an answer. */
    data class AskUser(val question: String) : VoiceTurnOutcome

    /** Recoverable error or empty speech message for the viewer. */
    data class Failed(val message: String) : VoiceTurnOutcome

    /** Session cancelled by Remote Back or hands-free barge-in. */
    data object Cancelled : VoiceTurnOutcome
}

internal interface TvAgentOrchestrator {
    fun runTurn(
        transcript: String,
        initialSnapshot: ScreenController.Snapshot?,
        scope: VoiceSessionCoordinator.SessionScope,
        onStatus: (String) -> Unit,
        onConnection: (HttpURLConnection?) -> Unit,
        dismissOverlay: () -> Unit
    ): TvAgentHarness.HarnessOutcome
}

internal interface VoiceTurnPipeline {
    val supportsLanPartialEndpointing: Boolean
    val supportsMultiStepLoop: Boolean

    @Throws(IOException::class)
    fun executeTurn(
        request: VoiceTurnRequest,
        scope: VoiceSessionCoordinator.SessionScope,
        callbacks: VoiceTurnCallbacks
    ): VoiceTurnOutcome
}

/**
 * Strategy A: Delegates transcription + CLI agent orchestration (Codex, Claude Code, Antigravity,
 * Gemini CLI, etc.) to the cross-platform LAN Docker/Python host, using the same bounded
 * Observe -> Act -> Verify autonomous step loop as [StandaloneVoicePipeline].
 */
internal class LanHostVoicePipeline(
    private val context: Context,
    private val voiceClient: VoiceClient,
    private val screen: ScreenController,
    private val maxSteps: Int
) : VoiceTurnPipeline {
    override val supportsLanPartialEndpointing: Boolean = true
    override val supportsMultiStepLoop: Boolean = maxSteps > 1

    private val mainHandler = Handler(Looper.getMainLooper())

    @Throws(IOException::class)
    override fun executeTurn(
        request: VoiceTurnRequest,
        scope: VoiceSessionCoordinator.SessionScope,
        callbacks: VoiceTurnCallbacks
    ): VoiceTurnOutcome {
        val clampedMax = maxSteps.coerceIn(1, 8)
        val appsManifest = request.registry.toManifestJson()
        var response = voiceClient.send(
            pcm = request.pcm16,
            appsManifest = appsManifest,
            session = request.sessionId,
            screenSnapshot = request.screenSnapshot,
            activeConnection = callbacks.activeConnectionRef,
            transcriptListener = { heard -> callbacks.onStatus(heard) },
            maxSteps = clampedMax
        )
        if (scope.isCancelled()) return VoiceTurnOutcome.Cancelled
        if (response.question.isNotEmpty()) return VoiceTurnOutcome.AskUser(response.question)
        if (response.text.isEmpty()) return VoiceTurnOutcome.Failed("No speech heard")
        val heard = response.text

        // Single-step or host-completed fast path: preserve exact 1-round-trip latency.
        if (clampedMax <= 1 || response.done) {
            if (response.action.isNotEmpty()) {
                return VoiceTurnOutcome.DeferredAction(heard, response.action, response.actionData)
            }
            if (response.error.isNotEmpty()) {
                return VoiceTurnOutcome.Failed("$heard\n${response.error}")
            }
            return VoiceTurnOutcome.Completed(response.summary.ifBlank { "" })
        }

        // Multi-step Observe -> Act -> Verify loop driven by the host CLI orchestrator.
        val history = JSONArray()
        var currentSnapshot = request.screenSnapshot
        var lastFingerprint = stateFingerprint(currentSnapshot, isMediaPlaying())
        var lastSummary = heard

        for (step in 1..clampedMax) {
            if (scope.isCancelled()) return VoiceTurnOutcome.Cancelled
            if (response.question.isNotEmpty()) return VoiceTurnOutcome.AskUser(response.question)
            if (response.error.isNotEmpty() && response.action.isEmpty() && response.waitMs <= 0) {
                return VoiceTurnOutcome.Failed("$heard\n${response.error}")
            }

            if (response.action.isNotEmpty()) {
                val execErr = executeOnMain(
                    registry = request.registry,
                    action = response.action,
                    actionData = response.actionData,
                    scope = scope,
                    dismissOverlay = callbacks::dismissOverlay
                )
                history.put(
                    JSONObject()
                        .put("step", step)
                        .put("action", response.action)
                        .put("ok", execErr.isNullOrEmpty())
                        .put("error", execErr.orEmpty())
                )
                lastSummary = response.summary.ifBlank { heard }
            } else if (response.waitMs > 0) {
                sleepCancellable(response.waitMs.toLong(), scope)
                history.put(
                    JSONObject()
                        .put("step", step)
                        .put("action", "wait_ms:${response.waitMs}")
                        .put("ok", true)
                        .put("error", "")
                )
            } else {
                return VoiceTurnOutcome.Completed(response.summary.ifBlank { lastSummary })
            }

            if (response.done || step >= clampedMax || scope.isCancelled()) {
                return if (scope.isCancelled()) {
                    VoiceTurnOutcome.Cancelled
                } else {
                    VoiceTurnOutcome.Completed(response.summary.ifBlank { lastSummary })
                }
            }

            sleepCancellable(STEP_SETTLE_MS, scope)
            if (scope.isCancelled()) return VoiceTurnOutcome.Cancelled

            currentSnapshot = runCatching {
                screen.captureSnapshot(
                    includeUiTree = request.privacy.shareUiTree,
                    includeScreenshot = request.privacy.shareScreenshots
                )
            }.getOrNull()
            val mediaPlaying = isMediaPlaying()
            val fingerprint = stateFingerprint(currentSnapshot, mediaPlaying)
            val stuckHint = fingerprint == lastFingerprint
            lastFingerprint = fingerprint

            val nextStep = step + 1
            callbacks.onStatus("$heard · Step $nextStep/$clampedMax")
            response = voiceClient.sendStep(
                transcript = heard,
                appsManifest = appsManifest,
                session = request.sessionId,
                screenSnapshot = currentSnapshot,
                step = nextStep,
                maxSteps = clampedMax,
                history = history,
                mediaPlaying = mediaPlaying,
                stuckHint = stuckHint,
                activeConnection = callbacks.activeConnectionRef
            )
        }

        return if (scope.isCancelled()) {
            VoiceTurnOutcome.Cancelled
        } else {
            VoiceTurnOutcome.Completed(lastSummary)
        }
    }

    private fun executeOnMain(
        registry: AppCapabilityRegistry,
        action: String,
        actionData: JSONObject?,
        scope: VoiceSessionCoordinator.SessionScope,
        dismissOverlay: () -> Unit
    ): String? {
        if (scope.isCancelled()) return "Cancelled"
        val errRef = AtomicReference<String?>(null)
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                if (!scope.isCancelled()) {
                    errRef.set(
                        registry.execute(
                            context = context,
                            action = action,
                            actionData = actionData,
                            screen = screen,
                            dpadDispatcher = voiceClient::sendDpad,
                            dismissOverlay = dismissOverlay
                        )
                    )
                }
            } finally {
                latch.countDown()
            }
        }
        latch.await(6000L, TimeUnit.MILLISECONDS)
        return errRef.get()
    }

    private fun isMediaPlaying(): Boolean {
        val am = context.getSystemService(AudioManager::class.java)
        return am != null && am.isMusicActive
    }

    private fun stateFingerprint(snapshot: ScreenController.Snapshot?, mediaPlaying: Boolean): String {
        val pkg = snapshot?.packageName.orEmpty()
        val nodes = snapshot?.nodes?.take(12)?.joinToString("|") { "${it.text}:${it.focused}" }.orEmpty()
        return "$pkg#$mediaPlaying#$nodes"
    }

    private fun sleepCancellable(ms: Long, scope: VoiceSessionCoordinator.SessionScope) {
        val deadline = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < deadline && !scope.isCancelled()) {
            try {
                Thread.sleep(minOf(50L, (deadline - System.currentTimeMillis()).coerceAtLeast(1L)))
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    companion object {
        private const val STEP_SETTLE_MS = 650L
    }
}

/** Strategy B: Composes any swappable [SpeechTranscriber] with any swappable [TvAgentOrchestrator] directly on TV. */
internal class StandaloneVoicePipeline(
    private val transcriber: SpeechTranscriber,
    private val orchestrator: TvAgentOrchestrator
) : VoiceTurnPipeline {
    override val supportsLanPartialEndpointing: Boolean = false
    override val supportsMultiStepLoop: Boolean = true

    @Throws(IOException::class)
    override fun executeTurn(
        request: VoiceTurnRequest,
        scope: VoiceSessionCoordinator.SessionScope,
        callbacks: VoiceTurnCallbacks
    ): VoiceTurnOutcome {
        val heard = transcriber.transcribe(request.pcm16, scope) { conn ->
            callbacks.activeConnectionRef.set(conn)
        }
        if (scope.isCancelled()) return VoiceTurnOutcome.Cancelled
        if (heard.isBlank()) return VoiceTurnOutcome.Failed("No speech heard")

        callbacks.onStatus(heard)
        val outcome = orchestrator.runTurn(
            transcript = heard,
            initialSnapshot = request.screenSnapshot,
            scope = scope,
            onStatus = callbacks::onStatus,
            onConnection = { conn -> callbacks.activeConnectionRef.set(conn) },
            dismissOverlay = callbacks::dismissOverlay
        )
        if (scope.isCancelled()) return VoiceTurnOutcome.Cancelled
        if (outcome.question.isNotEmpty()) return VoiceTurnOutcome.AskUser(outcome.question)
        if (outcome.error.isNotEmpty()) {
            return VoiceTurnOutcome.Failed("${outcome.statusText.ifBlank { heard }}\n${outcome.error}")
        }
        return VoiceTurnOutcome.Completed(outcome.statusText.ifBlank { heard })
    }
}

/** Single factory wiring the user's configured Transcription + Orchestration strategy. */
internal object VoicePipelineFactory {
    fun create(
        context: Context,
        settings: VoiceSettings,
        store: VoiceSettingsStore,
        voiceClient: VoiceClient,
        registry: AppCapabilityRegistry,
        screen: ScreenController
    ): VoiceTurnPipeline = when (val backend = settings.backend) {
        is VoiceBackendConfig.LanRelay -> LanHostVoicePipeline(
            context = context,
            voiceClient = voiceClient,
            screen = screen,
            maxSteps = settings.maxAgentSteps
        )

        is VoiceBackendConfig.Standalone -> {
            val llmKey = store.resolveLlmApiKey()
            val asrKey = store.resolveAsrApiKey()
            val transcriber = AsrProviderCatalog.create(context, backend, asrKey, llmKey)
            val llm = LlmProviderCatalog.create(backend, llmKey)
            val orchestrator: TvAgentOrchestrator = TvAgentHarness(
                context = context,
                registry = registry,
                screen = screen,
                privacy = settings.privacy,
                llm = llm,
                maxSteps = settings.maxAgentSteps
            )
            StandaloneVoicePipeline(transcriber, orchestrator)
        }
    }
}
