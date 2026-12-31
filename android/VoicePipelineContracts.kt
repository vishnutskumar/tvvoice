package local.tvvoice

import android.content.Context
import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicReference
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
    /** Action(s) already executed autonomously inside the pipeline (e.g., multi-step On-TV Harness). */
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

    @Throws(IOException::class)
    fun executeTurn(
        request: VoiceTurnRequest,
        scope: VoiceSessionCoordinator.SessionScope,
        callbacks: VoiceTurnCallbacks
    ): VoiceTurnOutcome
}

/** Strategy A: Delegates transcription + CLI agent orchestration to the cross-platform LAN Docker/Python host. */
internal class LanHostVoicePipeline(private val voiceClient: VoiceClient) : VoiceTurnPipeline {
    override val supportsLanPartialEndpointing: Boolean = true

    @Throws(IOException::class)
    override fun executeTurn(
        request: VoiceTurnRequest,
        scope: VoiceSessionCoordinator.SessionScope,
        callbacks: VoiceTurnCallbacks
    ): VoiceTurnOutcome {
        val response = voiceClient.send(
            pcm = request.pcm16,
            appsManifest = request.registry.toManifestJson(),
            session = request.sessionId,
            screenSnapshot = request.screenSnapshot,
            activeConnection = callbacks.activeConnectionRef,
            transcriptListener = { heard -> callbacks.onStatus(heard) }
        )
        if (scope.isCancelled()) return VoiceTurnOutcome.Cancelled
        if (response.question.isNotEmpty()) return VoiceTurnOutcome.AskUser(response.question)
        if (response.text.isEmpty()) return VoiceTurnOutcome.Failed("No speech heard")
        if (response.action.isEmpty()) {
            return if (response.error.isEmpty()) {
                VoiceTurnOutcome.Completed("")
            } else {
                VoiceTurnOutcome.Failed("${response.text}\n${response.error}")
            }
        }
        return VoiceTurnOutcome.DeferredAction(response.text, response.action, response.actionData)
    }
}

/** Strategy B: Composes any swappable [SpeechTranscriber] with any swappable [TvAgentOrchestrator] directly on TV. */
internal class StandaloneVoicePipeline(
    private val transcriber: SpeechTranscriber,
    private val orchestrator: TvAgentOrchestrator
) : VoiceTurnPipeline {
    override val supportsLanPartialEndpointing: Boolean = false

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
        is VoiceBackendConfig.LanRelay -> LanHostVoicePipeline(voiceClient)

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
                maxSteps = backend.maxAgentSteps
            )
            StandaloneVoicePipeline(transcriber, orchestrator)
        }
    }
}
