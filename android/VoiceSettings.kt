package local.tvvoice

import android.content.Context
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** Opaque reference to an encrypted secret in [SecretStore]; never carries plaintext in toString(). */
@JvmInline
internal value class SecretRef(val alias: String)

internal sealed interface VoiceBackendConfig {
    data class LanRelay(val endpoint: String, val tokenRef: SecretRef) : VoiceBackendConfig

    /**
     * 100% Standalone On-TV Voice Harness (zero LAN host required):
     * combines a pluggable Speech-to-Text engine (local Vosk or BYOK cloud audio)
     * with a pluggable universal BYOK LLM provider + autonomous multi-step TV agent loop.
     */
    data class Standalone(
        val asrProviderId: String,
        val asrModel: String,
        val asrEndpoint: String,
        val asrApiKeyRef: SecretRef,
        val llmProviderId: String,
        val llmModel: String,
        val llmEndpoint: String,
        val llmApiKeyRef: SecretRef,
        val maxAgentSteps: Int
    ) : VoiceBackendConfig
}

internal enum class MicCaptureSource(val id: String, val displayName: String, val subtitle: String) {
    AUTO("auto", "Auto (Calibrated)", "Uses best empirically calibrated Android AudioSource"),
    VOICE_RECOGNITION("voice_recognition", "Voice Recognition", "Standard Android far-field speech recognition source"),
    VOICE_COMMUNICATION("voice_communication", "Voice Communication", "Engages OEM hardware AEC/AGC when available"),
    UNPROCESSED("unprocessed", "Unprocessed Raw", "Bypasses OEM DSP where Android HAL supports it"),
    MIC("mic", "Standard Mic", "Generic microphone capture source fallback");

    companion object {
        fun fromId(raw: String?): MicCaptureSource = when (raw?.trim()?.lowercase()) {
            "voice_recognition" -> VOICE_RECOGNITION
            "voice_communication" -> VOICE_COMMUNICATION
            "unprocessed" -> UNPROCESSED
            "mic" -> MIC
            else -> AUTO
        }
    }
}

internal data class MicCalibrationConfig(
    val audioSourceId: String = MicCaptureSource.AUTO.id,
    val calibratedSourceId: String = MicCaptureSource.VOICE_RECOGNITION.id,
    val channelModeId: String = FloatDecimator.ChannelMode.AVERAGE.id,
    val gainTrimDb: Int = 0,
    val wakeSensitivityId: String = WakeSensitivity.BALANCED.id,
    val calibratedNoiseRms: Float = 0f,
    val calibratedSpeechRms: Float = 0f,
    val calibratedSummary: String = ""
) {
    fun effectiveSource(): MicCaptureSource {
        val chosen = MicCaptureSource.fromId(audioSourceId)
        return if (chosen == MicCaptureSource.AUTO) {
            MicCaptureSource.fromId(calibratedSourceId).let {
                if (it == MicCaptureSource.AUTO) MicCaptureSource.VOICE_RECOGNITION else it
            }
        } else {
            chosen
        }
    }

    fun channelMode(): FloatDecimator.ChannelMode = FloatDecimator.ChannelMode.fromId(channelModeId)

    fun wakeSensitivity(): WakeSensitivity = WakeSensitivity.fromId(wakeSensitivityId)
}

internal data class PrivacyPolicy(
    val handsFreeWake: Boolean = true,
    val playbackGuard: Boolean = true,
    val shareUiTree: Boolean = true,
    val shareScreenshots: Boolean = false,
    val shareVideoFrames: Boolean = false
)

internal data class VoiceSettings(
    val backend: VoiceBackendConfig,
    val privacy: PrivacyPolicy,
    val maxAgentSteps: Int = VoiceSettingsStore.DEFAULT_AGENT_STEPS,
    val micCalibration: MicCalibrationConfig = MicCalibrationConfig()
)

/**
 * Single Source of Truth for TVVoice runtime configuration & privacy controls.
 * Ordinary settings live in private SharedPreferences; credentials live in [SecretStore].
 * Falls back cleanly to bundled local `res/raw/endpoint.txt` & `res/raw/token.txt` when unset.
 */
internal class VoiceSettingsStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val secrets = SecretStore(appContext)

    fun load(): VoiceSettings {
        val mode = prefs.getString(KEY_BACKEND_MODE, MODE_LAN_RELAY) ?: MODE_LAN_RELAY
        val backend = if (mode == MODE_STANDALONE || mode == LEGACY_MODE_REALTIME) {
            loadStandaloneConfig()
        } else {
            val configured = prefs.getString(KEY_RELAY_ENDPOINT, null)?.trim().orEmpty()
            val endpoint = configured.ifEmpty { readRawConfigLine("endpoint") }
            VoiceBackendConfig.LanRelay(
                endpoint = endpoint,
                tokenRef = SecretRef(SECRET_RELAY_TOKEN)
            )
        }
        val privacy = PrivacyPolicy(
            handsFreeWake = prefs.getBoolean(KEY_HANDS_FREE_WAKE, true),
            playbackGuard = prefs.getBoolean(KEY_PLAYBACK_GUARD, true),
            shareUiTree = prefs.getBoolean(KEY_SHARE_UI_TREE, true),
            shareScreenshots = prefs.getBoolean(KEY_SHARE_SCREENSHOTS, false),
            shareVideoFrames = prefs.getBoolean(KEY_SHARE_VIDEO, false)
        )
        return VoiceSettings(
            backend = backend,
            privacy = privacy,
            maxAgentSteps = loadMaxAgentSteps(),
            micCalibration = loadMicCalibration()
        )
    }

    fun loadMicCalibration(): MicCalibrationConfig = MicCalibrationConfig(
        audioSourceId = prefs.getString(KEY_MIC_AUDIO_SOURCE, MicCaptureSource.AUTO.id) ?: MicCaptureSource.AUTO.id,
        calibratedSourceId = prefs.getString(KEY_MIC_CALIBRATED_SOURCE, MicCaptureSource.VOICE_RECOGNITION.id)
            ?: MicCaptureSource.VOICE_RECOGNITION.id,
        channelModeId = prefs.getString(KEY_MIC_CHANNEL_MODE, FloatDecimator.ChannelMode.AVERAGE.id)
            ?: FloatDecimator.ChannelMode.AVERAGE.id,
        gainTrimDb = prefs.getInt(KEY_MIC_GAIN_TRIM_DB, 0).coerceIn(-6, 12),
        wakeSensitivityId = prefs.getString(KEY_WAKE_SENSITIVITY, WakeSensitivity.BALANCED.id)
            ?: WakeSensitivity.BALANCED.id,
        calibratedNoiseRms = prefs.getFloat(KEY_MIC_CAL_NOISE_RMS, 0f),
        calibratedSpeechRms = prefs.getFloat(KEY_MIC_CAL_SPEECH_RMS, 0f),
        calibratedSummary = prefs.getString(KEY_MIC_CAL_SUMMARY, "").orEmpty()
    )

    fun saveMicCalibration(cal: MicCalibrationConfig) {
        prefs.edit()
            .putString(KEY_MIC_AUDIO_SOURCE, cal.audioSourceId)
            .putString(KEY_MIC_CALIBRATED_SOURCE, cal.calibratedSourceId)
            .putString(KEY_MIC_CHANNEL_MODE, cal.channelModeId)
            .putInt(KEY_MIC_GAIN_TRIM_DB, cal.gainTrimDb.coerceIn(-6, 12))
            .putString(KEY_WAKE_SENSITIVITY, cal.wakeSensitivityId)
            .putFloat(KEY_MIC_CAL_NOISE_RMS, cal.calibratedNoiseRms)
            .putFloat(KEY_MIC_CAL_SPEECH_RMS, cal.calibratedSpeechRms)
            .putString(KEY_MIC_CAL_SUMMARY, cal.calibratedSummary)
            .apply()
    }

    fun loadMaxAgentSteps(): Int = prefs.getInt(KEY_MAX_AGENT_STEPS, DEFAULT_AGENT_STEPS).coerceIn(1, 8)

    fun loadStandaloneConfig(): VoiceBackendConfig.Standalone {
        val asrId = prefs.getString(KEY_ASR_PROVIDER, AsrProviderCatalog.VOSK_LOCAL) ?: AsrProviderCatalog.VOSK_LOCAL
        val asrSpec = AsrProviderCatalog.byId(asrId)
        val llmId = prefs.getString(KEY_LLM_PROVIDER, LlmProviderCatalog.DEFAULT_ID) ?: LlmProviderCatalog.DEFAULT_ID
        val llmSpec = LlmProviderCatalog.byId(llmId)
        val maxSteps = loadMaxAgentSteps()
        val asrEndpoint = prefs.getString(KEY_ASR_ENDPOINT, asrSpec.defaultEndpoint).orEmpty()
        val llmEndpoint = prefs.getString(KEY_LLM_ENDPOINT, llmSpec.defaultBaseUrl).orEmpty()
        return VoiceBackendConfig.Standalone(
            asrProviderId = asrSpec.id,
            asrModel = prefs.getString(KEY_ASR_MODEL, asrSpec.defaultModel).orEmpty().ifBlank { asrSpec.defaultModel },
            asrEndpoint = asrEndpoint,
            asrApiKeyRef = SecretRef(scopedAlias(SECRET_ASR_API_KEY, asrSpec.id, asrEndpoint)),
            llmProviderId = llmSpec.id,
            llmModel = prefs.getString(KEY_LLM_MODEL, llmSpec.defaultModel).orEmpty().ifBlank { llmSpec.defaultModel },
            llmEndpoint = llmEndpoint,
            llmApiKeyRef = SecretRef(scopedAlias(SECRET_LLM_API_KEY, llmSpec.id, llmEndpoint)),
            maxAgentSteps = maxSteps
        )
    }

    fun resolveRelayEndpoint(): String {
        val configured = prefs.getString(KEY_RELAY_ENDPOINT, null)?.trim().orEmpty()
        return configured.ifEmpty { readRawConfigLine("endpoint") }.trimEnd('/')
    }

    private fun relayTokenAlias(endpoint: String = resolveRelayEndpoint()): String =
        scopedAlias(SECRET_RELAY_TOKEN, "lan", endpoint)

    fun saveHostPairing(endpoint: String, pairing: HostPairResult.Paired): Boolean {
        if (!secrets.saveSecret(relayTokenAlias(endpoint), pairing.bearerToken, persist = true)) return false
        val key = "${KEY_RELAY_CERT_PIN_PREFIX}_${normalizeOrigin(endpoint)}"
        val editor = prefs.edit().putString(KEY_RELAY_ENDPOINT, endpoint).putString(KEY_BACKEND_MODE, MODE_LAN_RELAY)
        if (pairing.certPinSha256.isBlank()) editor.remove(key) else editor.putString(key, pairing.certPinSha256)
        return editor.commit()
    }

    fun resolveRelayCertPin(endpoint: String = resolveRelayEndpoint()): String {
        val key = "${KEY_RELAY_CERT_PIN_PREFIX}_${normalizeOrigin(endpoint)}"
        return prefs.getString(key, "")?.trim().orEmpty()
    }

    fun resolveRelayToken(endpoint: String = resolveRelayEndpoint()): String {
        val scoped = secrets.readSecret(relayTokenAlias(endpoint))?.trim().orEmpty()
        if (scoped.isNotEmpty()) return scoped
        val rawEndpoint = readRawConfigLine("endpoint").trimEnd('/')
        if (endpoint.isEmpty() || endpoint == rawEndpoint) {
            return secrets.readSecret(SECRET_RELAY_TOKEN)?.trim().orEmpty().ifEmpty { readRawConfigLine("token") }
        }
        return ""
    }

    fun hasRelayToken(endpoint: String = resolveRelayEndpoint()): Boolean = resolveRelayToken(endpoint).isNotEmpty()

    fun saveLlmApiKey(key: String): Boolean {
        val cfg = loadStandaloneConfig()
        return secrets.saveSecret(cfg.llmApiKeyRef.alias, key)
    }

    fun resolveLlmApiKey(): String {
        val cfg = loadStandaloneConfig()
        return secrets.readSecret(cfg.llmApiKeyRef.alias)?.trim().orEmpty()
    }

    fun hasLlmApiKey(): Boolean = resolveLlmApiKey().isNotEmpty()

    fun saveAsrApiKey(key: String): Boolean {
        val cfg = loadStandaloneConfig()
        return secrets.saveSecret(cfg.asrApiKeyRef.alias, key)
    }

    fun resolveAsrApiKey(): String {
        val cfg = loadStandaloneConfig()
        return secrets.readSecret(cfg.asrApiKeyRef.alias)?.trim().orEmpty()
    }

    fun hasAsrApiKey(): Boolean = resolveAsrApiKey().isNotEmpty()

    private fun scopedAlias(prefix: String, providerId: String, endpoint: String): String {
        val origin = normalizeOrigin(endpoint)
        val raw = "$providerId|$origin"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(StandardCharsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it) }
        return "$prefix.$providerId.$digest"
    }

    private fun normalizeOrigin(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return "default"
        return try {
            val u = URI(trimmed)
            val scheme = u.scheme?.lowercase().orEmpty()
            val host = u.host?.lowercase().orEmpty()
            val port = if (u.port > 0) ":${u.port}" else ""
            if (scheme.isNotEmpty() && host.isNotEmpty()) "$scheme://$host$port" else trimmed.lowercase()
        } catch (_: Exception) {
            trimmed.lowercase()
        }
    }

    fun saveBackendMode(isStandalone: Boolean) {
        prefs.edit().putString(KEY_BACKEND_MODE, if (isStandalone) MODE_STANDALONE else MODE_LAN_RELAY).apply()
    }

    fun saveRelayEndpoint(url: String) {
        prefs.edit().putString(KEY_RELAY_ENDPOINT, url.trim().trimEnd('/')).apply()
    }

    fun saveAsrProvider(providerId: String) {
        val spec = AsrProviderCatalog.byId(providerId)
        prefs.edit()
            .putString(KEY_ASR_PROVIDER, spec.id)
            .putString(KEY_ASR_MODEL, spec.defaultModel)
            .putString(KEY_ASR_ENDPOINT, spec.defaultEndpoint)
            .apply()
    }

    fun saveAsrModel(model: String) {
        prefs.edit().putString(KEY_ASR_MODEL, model.trim()).apply()
    }

    fun saveAsrEndpoint(endpoint: String) {
        prefs.edit().putString(KEY_ASR_ENDPOINT, endpoint.trim()).apply()
    }

    fun saveLlmProvider(providerId: String) {
        val spec = LlmProviderCatalog.byId(providerId)
        prefs.edit()
            .putString(KEY_LLM_PROVIDER, spec.id)
            .putString(KEY_LLM_MODEL, spec.defaultModel)
            .putString(KEY_LLM_ENDPOINT, spec.defaultBaseUrl)
            .apply()
    }

    fun saveLlmModel(model: String) {
        prefs.edit().putString(KEY_LLM_MODEL, model.trim()).apply()
    }

    fun saveLlmEndpoint(endpoint: String) {
        prefs.edit().putString(KEY_LLM_ENDPOINT, endpoint.trim()).apply()
    }

    fun saveMaxAgentSteps(steps: Int) {
        prefs.edit().putInt(KEY_MAX_AGENT_STEPS, steps.coerceIn(1, 8)).apply()
    }

    fun savePrivacy(privacy: PrivacyPolicy) {
        prefs.edit()
            .putBoolean(KEY_HANDS_FREE_WAKE, privacy.handsFreeWake)
            .putBoolean(KEY_PLAYBACK_GUARD, privacy.playbackGuard)
            .putBoolean(KEY_SHARE_UI_TREE, privacy.shareUiTree)
            .putBoolean(KEY_SHARE_SCREENSHOTS, privacy.shareScreenshots)
            .putBoolean(KEY_SHARE_VIDEO, privacy.shareVideoFrames)
            .apply()
    }

    private fun readRawConfigLine(resourceName: String): String {
        val resId = appContext.resources.getIdentifier(resourceName, "raw", appContext.packageName)
        if (resId == 0) return ""
        return try {
            BufferedReader(
                InputStreamReader(appContext.resources.openRawResource(resId), StandardCharsets.UTF_8)
            ).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: return ""
                    val trimmed = line.trim()
                    if (
                        trimmed.isNotEmpty() &&
                        !trimmed.startsWith("#") &&
                        !trimmed.startsWith("<") &&
                        !trimmed.contains("REPLACE_WITH_")
                    ) {
                        return trimmed
                    }
                }
                ""
            }
        } catch (_: IOException) {
            ""
        }
    }

    companion object {
        private const val PREFS_NAME = "tvvoice_settings"
        private const val KEY_BACKEND_MODE = "backend_mode"
        private const val KEY_RELAY_ENDPOINT = "relay_endpoint"
        private const val KEY_RELAY_CERT_PIN_PREFIX = "relay_cert_pin"
        private const val KEY_ASR_PROVIDER = "standalone_asr_provider"
        private const val KEY_ASR_MODEL = "standalone_asr_model"
        private const val KEY_ASR_ENDPOINT = "standalone_asr_endpoint"
        private const val KEY_LLM_PROVIDER = "standalone_llm_provider"
        private const val KEY_LLM_MODEL = "standalone_llm_model"
        private const val KEY_LLM_ENDPOINT = "standalone_llm_endpoint"
        private const val KEY_MAX_AGENT_STEPS = "standalone_max_steps"
        private const val KEY_HANDS_FREE_WAKE = "privacy_hands_free_wake"
        private const val KEY_PLAYBACK_GUARD = "privacy_playback_guard"
        private const val KEY_SHARE_UI_TREE = "privacy_share_ui_tree"
        private const val KEY_SHARE_SCREENSHOTS = "privacy_share_screenshots"
        private const val KEY_SHARE_VIDEO = "privacy_share_video"
        private const val KEY_MIC_AUDIO_SOURCE = "mic_audio_source"
        private const val KEY_MIC_CALIBRATED_SOURCE = "mic_calibrated_source"
        private const val KEY_MIC_CHANNEL_MODE = "mic_channel_mode"
        private const val KEY_MIC_GAIN_TRIM_DB = "mic_gain_trim_db"
        private const val KEY_WAKE_SENSITIVITY = "wake_sensitivity"
        private const val KEY_MIC_CAL_NOISE_RMS = "mic_cal_noise_rms"
        private const val KEY_MIC_CAL_SPEECH_RMS = "mic_cal_speech_rms"
        private const val KEY_MIC_CAL_SUMMARY = "mic_cal_summary"

        const val MODE_LAN_RELAY = "lan_relay"
        const val MODE_STANDALONE = "standalone_tv"
        private const val LEGACY_MODE_REALTIME = "realtime_sdk"

        const val SECRET_RELAY_TOKEN = "relay.bearer_token"
        const val SECRET_LLM_API_KEY = "standalone.llm_api_key"
        const val SECRET_ASR_API_KEY = "standalone.asr_api_key"
        private const val LEGACY_SECRET_REALTIME_API_KEY = "realtime.api_key"

        const val DEFAULT_AGENT_STEPS = 4
        val AGENT_STEP_PRESETS = listOf(1, 4, 6)
    }
}
