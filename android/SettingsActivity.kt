package local.tvvoice

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.composables.icons.lucide.AudioLines
import com.composables.icons.lucide.Bot
import com.composables.icons.lucide.Cpu
import com.composables.icons.lucide.Globe
import com.composables.icons.lucide.KeyRound
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Mic
import com.composables.icons.lucide.Server
import com.composables.icons.lucide.SlidersHorizontal
import com.composables.icons.lucide.Sparkles
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * 10-foot Android TV Settings Activity powered by Composables UI (`com.composables:ui`).
 */
class SettingsActivity : ComponentActivity() {
    private lateinit var store: VoiceSettingsStore
    private val netExecutor = Executors.newSingleThreadExecutor()

    private var hostCheckGen: Long = 0L
    private var hostConfigGen: Long = 0L
    private var llmCheckGen: Long = 0L

    private var uiState by mutableStateOf(
        SettingsUiState(
            settings = VoiceSettings(
                backend = VoiceBackendConfig.LanRelay("", SecretRef(VoiceSettingsStore.SECRET_RELAY_TOKEN)),
                privacy = PrivacyPolicy()
            )
        )
    )

    private val actionsDelegate = object : SettingsActions {
        override fun onSelectCategory(category: SettingsCategory) = handleSelectCategory(category)

        override fun onSelectBackendMode(standalone: Boolean) = handleSelectBackendMode(standalone)

        override fun onEditHostUrl() = handleEditHostUrl()

        override fun onOpenHostPairing() = handleOpenHostPairing()

        override fun onTestHostConnection() = testRelayHealth()

        override fun onLoadHostCapabilities() = refreshHostConfig()

        override fun onPickHostAsrModel(cfg: HostConfigState) = handlePickHostAsrModel(cfg)

        override fun onPickHostAsrHardware(cfg: HostConfigState) = handlePickHostAsrHardware(cfg)

        override fun onPickHostAgentTool(cfg: HostConfigState) = handlePickHostAgentTool(cfg)

        override fun onPickHostAgentModel(cfg: HostConfigState) = handlePickHostAgentModel(cfg)

        override fun onPickHostReasoningEffort(cfg: HostConfigState) = handlePickHostReasoningEffort(cfg)

        override fun onPickHostProfile(cfg: HostConfigState) = handlePickHostProfile(cfg)

        override fun onOpenHostSignIn(cfg: HostConfigState) = handleOpenHostSignIn(cfg)

        override fun onPickStandaloneAsrProvider() = handlePickStandaloneAsrProvider()

        override fun onEditStandaloneAsrModel() = handleEditStandaloneAsrModel()

        override fun onEditStandaloneAsrEndpoint() = handleEditStandaloneAsrEndpoint()

        override fun onEditStandaloneAsrKey() = handleEditStandaloneAsrKey()

        override fun onPickStandaloneLlmProvider() = handlePickStandaloneLlmProvider()

        override fun onEditStandaloneLlmModel() = handleEditStandaloneLlmModel()

        override fun onEditStandaloneLlmKey() = handleEditStandaloneLlmKey()

        override fun onEditStandaloneLlmEndpoint() = handleEditStandaloneLlmEndpoint()

        override fun onTestStandaloneProvider() = handleTestStandaloneProvider()

        override fun onPickAutonomousSteps() = handlePickAutonomousSteps()

        override fun onToggleHandsFreeWake(enabled: Boolean) = handleToggleHandsFreeWake(enabled)

        override fun onTogglePlaybackGuard(enabled: Boolean) = handleTogglePlaybackGuard(enabled)

        override fun onRunMicCalibration() = handleRunMicCalibration()

        override fun onPickWakeSensitivity() = handlePickWakeSensitivity()

        override fun onPickMicGainTrim() = handlePickMicGainTrim()

        override fun onPickMicCaptureSource() = handlePickMicCaptureSource()

        override fun onPickMicChannelMode() = handlePickMicChannelMode()

        override fun onToggleShareUiTree(enabled: Boolean) = handleToggleShareUiTree(enabled)

        override fun onToggleShareScreenshots(enabled: Boolean) = handleToggleShareScreenshots(enabled)

        override fun onToggleShareVideoFrames(enabled: Boolean) = handleToggleShareVideoFrames(enabled)

        override fun onOpenAccessibilitySettings() = handleOpenAccessibilitySettings()

        override fun onRequestMicPermission() = handleRequestMicPermission()

        override fun onOpenDefaultAssistantSettings() = handleOpenDefaultAssistantSettings()

        override fun onShowPairingGuide() = handleShowPairingGuide()

        override fun onRestartWakeListener() = handleRestartWakeListener()

        override fun onOpenAppDetailsSettings() = handleOpenAppDetailsSettings()

        override fun onCheckDeviceLogin(displayName: String, auth: HostAuthState) =
            handleCheckDeviceLogin(displayName, auth)

        override fun onDismissDialog() = handleDismissDialog()
    }

    private val accessibilityObserver: () -> Unit = { runOnUiThread { refreshSystemState() } }
    private val accessibilitySettingsObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            refreshSystemState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = VoiceSettingsStore(this)
        refreshSystemState()

        setContent {
            SettingsScreen(state = uiState, actions = actionsDelegate)
        }

        if (uiState.settings.backend is VoiceBackendConfig.LanRelay) {
            refreshHostConfig()
        }
    }

    override fun onStart() {
        super.onStart()
        Shortcut.observeConnection(accessibilityObserver)
        for (setting in listOf(Settings.Secure.ACCESSIBILITY_ENABLED, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)) {
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(setting),
                false,
                accessibilitySettingsObserver
            )
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSystemState()
        WakeService.ensureStarted(this)
    }

    override fun onStop() {
        contentResolver.unregisterContentObserver(accessibilitySettingsObserver)
        Shortcut.removeConnectionObserver(accessibilityObserver)
        super.onStop()
    }

    override fun onDestroy() {
        netExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) refreshSystemState()
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshSystemState()
        WakeService.ensureStarted(this)
    }

    private fun refreshSystemState() {
        val loaded = store.load()
        val voiceInputIntent = Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)
        val canOpenVoice = packageManager.resolveActivity(voiceInputIntent, 0) != null
        val wakeEngine = try {
            if (assets.list("")?.contains(WakeDetectorFactory.MWW_MODEL_ASSET) == true) {
                "microWakeWord · INT8"
            } else {
                "Vosk Local Grammar"
            }
        } catch (_: Exception) {
            "Vosk Local Grammar"
        }

        uiState = uiState.copy(
            settings = loaded,
            hasRelayToken = store.hasRelayToken(),
            hasLlmApiKey = store.hasLlmApiKey(),
            hasAsrApiKey = store.hasAsrApiKey(),
            accessibility = accessibilityReadiness(),
            micGranted = microphoneGranted(),
            assistantActive = isDefaultAssistantActive(),
            canOpenVoiceSettings = canOpenVoice,
            tvIp = localIpv4Address() ?: "Unavailable",
            wakeEngine = wakeEngine
        )
    }

    private fun updateSecureWindowFlag(secret: Boolean) {
        if (secret) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun showDialog(dialog: SettingsDialogState) {
        val isSecret = (dialog is SettingsDialogState.TextInput && dialog.secret) ||
            dialog is SettingsDialogState.DeviceLogin
        updateSecureWindowFlag(isSecret)
        uiState = uiState.copy(dialog = dialog)
    }

    private fun handleDismissDialog() {
        val wasDeviceLogin = uiState.dialog is SettingsDialogState.DeviceLogin
        updateSecureWindowFlag(false)
        uiState = uiState.copy(dialog = null)
        if (wasDeviceLogin) refreshHostConfig()
    }

    private fun handleSelectCategory(category: SettingsCategory) {
        uiState = uiState.copy(selectedCategory = category)
        refreshSystemState()
    }

    private fun handleSelectBackendMode(standalone: Boolean) {
        store.saveBackendMode(standalone)
        refreshSystemState()
        if (!standalone && uiState.hostConfig == null) {
            refreshHostConfig()
        }
    }

    private fun handleEditHostUrl() {
        val relay = uiState.settings.backend as? VoiceBackendConfig.LanRelay ?: return
        showDialog(
            SettingsDialogState.TextInput(
                title = "Host Server URL",
                initial = relay.endpoint,
                hint = "https://192.168.1.10:8766",
                onConfirm = { value ->
                    store.saveRelayEndpoint(normalizeHostEndpoint(value))
                    hostCheckGen++
                    uiState = uiState.copy(
                        hostCheckOk = null,
                        hostConfig = null,
                        hostConfigError = null,
                        hostCheckMessage = "Endpoint updated — press to verify"
                    )
                    refreshSystemState()
                    refreshHostConfig()
                }
            )
        )
    }

    private fun handleOpenHostPairing() {
        showDialog(
            SettingsDialogState.TextInput(
                title = "Pair With Host",
                subtitle = "Enter the 6-character code printed by your host " +
                    "(or run: docker compose run --rm tvvoice pair-code)",
                initial = "",
                hint = "e.g. K7M-9P2",
                secret = true,
                confirmLabel = "Pair",
                onConfirm = { value ->
                    val code = value.trim()
                    if (code.isNotEmpty()) pairHostWithCode(code)
                }
            )
        )
    }

    private fun handlePickHostAsrModel(cfg: HostConfigState) {
        val opts = cfg.asrModels.map { m ->
            val tag = if (m.cached) "Preloaded" else "Downloads on select"
            PickerOption(m.id, m.id, "$tag · ${m.description}", Lucide.AudioLines)
        } + PickerOption("__custom__", "Custom Model ID…", "Any HuggingFace or CTranslate2 ID", Lucide.Globe)

        showDialog(
            SettingsDialogState.Picker(
                title = "Host Transcription Model",
                subtitle = "Hot-swaps Whisper model on the host without restarting",
                options = opts,
                selectedId = cfg.asrModel
            ) { picked ->
                if (picked.id == "__custom__") {
                    showDialog(
                        SettingsDialogState.TextInput(
                            title = "Custom Transcription Model",
                            initial = cfg.asrModel,
                            hint = "e.g. Systran/faster-whisper-medium.en",
                            onConfirm = { value ->
                                if (value.isNotBlank()) {
                                    applyHostConfigPatch(
                                        JSONObject().put("asr_model", value.trim())
                                    )
                                }
                            }
                        )
                    )
                } else {
                    applyHostConfigPatch(JSONObject().put("asr_model", picked.id))
                }
            }
        )
    }

    private fun handlePickHostAsrHardware(cfg: HostConfigState) {
        val accelSub = if (cfg.hasAccelerator()) {
            cfg.acceleratorNames().joinToString(" · ")
        } else {
            "Unavailable — no GPU or NPU accelerator detected"
        }
        val accelValue = if (cfg.cudaAvailable) "cuda" else "gpu"
        val currentSelection = if (cfg.asrDevicePref == "cuda" || cfg.asrDevicePref == "gpu") {
            accelValue
        } else {
            cfg.asrDevicePref
        }
        showDialog(
            SettingsDialogState.Picker(
                title = "Transcription Hardware",
                subtitle = "Use any host GPU/NPU accelerator or fall back to CPU",
                options = listOf(
                    PickerOption("auto", "Auto", "Uses detected GPU / NPU accelerator, else CPU int8", Lucide.Cpu),
                    PickerOption(accelValue, "GPU / NPU Accelerator", accelSub, Lucide.Sparkles),
                    PickerOption("cpu", "CPU (int8)", "Universal CPU fallback on any host", Lucide.Server)
                ),
                selectedId = currentSelection
            ) { picked ->
                applyHostConfigPatch(JSONObject().put("asr_device", picked.id))
            }
        )
    }

    private fun handlePickHostAgentTool(cfg: HostConfigState) {
        val opts = cfg.tools.map { t ->
            val status = when {
                !t.installed -> "Not installed on host"
                t.signedIn -> "Installed · Signed in"
                else -> "Installed · Sign in required"
            }
            PickerOption(t.id, t.displayName, "$status · ${t.subscriptionLabel}", Lucide.Bot)
        }
        showDialog(
            SettingsDialogState.Picker(
                title = "Host Agent Tool",
                subtitle = "Switch between installed subscription CLI harnesses",
                options = opts,
                selectedId = cfg.orchestrator
            ) { picked ->
                applyHostConfigPatch(JSONObject().put("orchestrator", picked.id))
            }
        )
    }

    private fun handlePickHostAgentModel(cfg: HostConfigState) {
        val currentTool = cfg.currentTool()
        val opts = currentTool?.models.orEmpty().map { m ->
            PickerOption(m, m, "Preset model", Lucide.Sparkles)
        } + PickerOption("__custom__", "Custom Model ID…", "Enter any model for this tool", Lucide.Globe)

        showDialog(
            SettingsDialogState.Picker(
                title = "Agent Model",
                subtitle = "Select a model for ${currentTool?.displayName ?: cfg.orchestrator}",
                options = opts,
                selectedId = cfg.model
            ) { picked ->
                if (picked.id == "__custom__") {
                    showDialog(
                        SettingsDialogState.TextInput(
                            title = "Agent Model ID",
                            initial = cfg.model,
                            hint = currentTool?.defaultModel.orEmpty(),
                            onConfirm = { value ->
                                if (value.isNotBlank()) applyHostConfigPatch(JSONObject().put("model", value.trim()))
                            }
                        )
                    )
                } else {
                    applyHostConfigPatch(JSONObject().put("model", picked.id))
                }
            }
        )
    }

    private fun handlePickHostReasoningEffort(cfg: HostConfigState) {
        val currentTool = cfg.currentTool()
        val efforts = currentTool?.efforts.orEmpty().ifEmpty { listOf("low", "medium", "high") }
        showDialog(
            SettingsDialogState.Picker(
                title = "Reasoning Effort",
                subtitle = "Supported effort levels for ${currentTool?.displayName ?: cfg.orchestrator}",
                options = efforts.map { e ->
                    PickerOption(e, e.replaceFirstChar { it.uppercaseChar() }, "", Lucide.SlidersHorizontal)
                },
                selectedId = cfg.reasoningEffort
            ) { picked ->
                applyHostConfigPatch(JSONObject().put("reasoning_effort", picked.id))
            }
        )
    }

    private fun handlePickHostProfile(cfg: HostConfigState) {
        val currentTool = cfg.currentTool()
        val profiles = currentTool?.profiles.orEmpty().ifEmpty { listOf("default") }
        val opts = profiles.map { p -> PickerOption(p, p, "Saved subscription profile", Lucide.KeyRound) } +
            PickerOption("__custom__", "Use Named Profile…", "Enter profile folder name", Lucide.Globe)

        showDialog(
            SettingsDialogState.Picker(
                title = "Subscription Profile",
                subtitle = "Switch subscriptions for ${currentTool?.displayName ?: cfg.orchestrator}",
                options = opts,
                selectedId = cfg.subscriptionProfile
            ) { picked ->
                if (picked.id == "__custom__") {
                    showDialog(
                        SettingsDialogState.TextInput(
                            title = "Subscription Profile Name",
                            initial = cfg.subscriptionProfile,
                            hint = "e.g. personal or work",
                            onConfirm = { value ->
                                if (value.isNotBlank()) {
                                    applyHostConfigPatch(JSONObject().put("subscription_profile", value.trim()))
                                }
                            }
                        )
                    )
                } else {
                    applyHostConfigPatch(JSONObject().put("subscription_profile", picked.id))
                }
            }
        )
    }

    private fun handleOpenHostSignIn(cfg: HostConfigState) {
        val tool = cfg.currentTool()
        val toolName = tool?.displayName ?: cfg.orchestrator
        val keyEnv = tool?.apiKeyEnv ?: "API_KEY"
        showDialog(
            SettingsDialogState.Picker(
                title = "Sign In to $toolName",
                subtitle = "Profile: ${cfg.subscriptionProfile} · authenticate directly from TV",
                options = listOf(
                    PickerOption(
                        "device",
                        "Browser / Device Code Login",
                        "Starts OAuth sign-in on host and shows verification URL & code",
                        Lucide.Globe
                    ),
                    PickerOption(
                        "apikey",
                        "Enter API Key / Token ($keyEnv)",
                        "Stores key 0600 on host for profile '${cfg.subscriptionProfile}'",
                        Lucide.KeyRound
                    )
                ),
                selectedId = ""
            ) { picked ->
                if (picked.id == "device") {
                    startHostDeviceLogin(cfg.orchestrator, cfg.subscriptionProfile, toolName)
                } else {
                    showDialog(
                        SettingsDialogState.TextInput(
                            title = "$toolName Key ($keyEnv)",
                            initial = "",
                            hint = "Paste API key or token",
                            secret = true,
                            onConfirm = { value ->
                                if (value.isNotBlank()) {
                                    saveHostToolApiKey(cfg.orchestrator, cfg.subscriptionProfile, value.trim())
                                }
                            }
                        )
                    )
                }
            }
        )
    }

    private fun handlePickStandaloneAsrProvider() {
        val standalone = store.loadStandaloneConfig()
        showDialog(
            SettingsDialogState.Picker(
                title = "Transcription Engine",
                subtitle = "Choose how spoken commands are converted to text",
                options = AsrProviderCatalog.PROVIDERS.map { spec ->
                    PickerOption(
                        id = spec.id,
                        title = spec.displayName,
                        subtitle = spec.subtitle,
                        icon = if (spec.id == AsrProviderCatalog.VOSK_LOCAL) Lucide.Mic else Lucide.AudioLines
                    )
                },
                selectedId = standalone.asrProviderId
            ) { picked ->
                store.saveAsrProvider(picked.id)
                refreshSystemState()
            }
        )
    }

    private fun handleEditStandaloneAsrModel() {
        val standalone = store.loadStandaloneConfig()
        val spec = AsrProviderCatalog.byId(standalone.asrProviderId)
        showDialog(
            SettingsDialogState.TextInput(
                title = "Transcription Model",
                initial = standalone.asrModel,
                hint = spec.defaultModel,
                onConfirm = { value ->
                    if (value.isNotBlank()) store.saveAsrModel(value)
                    refreshSystemState()
                }
            )
        )
    }

    private fun handleEditStandaloneAsrEndpoint() {
        val standalone = store.loadStandaloneConfig()
        val spec = AsrProviderCatalog.byId(standalone.asrProviderId)
        showDialog(
            SettingsDialogState.TextInput(
                title = "Transcription Endpoint",
                initial = standalone.asrEndpoint,
                hint = spec.defaultEndpoint,
                onConfirm = { value ->
                    store.saveAsrEndpoint(value)
                    refreshSystemState()
                }
            )
        )
    }

    private fun handleEditStandaloneAsrKey() {
        val standalone = store.loadStandaloneConfig()
        val spec = AsrProviderCatalog.byId(standalone.asrProviderId)
        showDialog(
            SettingsDialogState.TextInput(
                title = "${spec.displayName} API Key",
                initial = "",
                hint = "Leave blank to reuse LLM API key",
                secret = true,
                onConfirm = { value ->
                    store.saveAsrApiKey(value)
                    refreshSystemState()
                }
            )
        )
    }

    private fun handlePickStandaloneLlmProvider() {
        val standalone = store.loadStandaloneConfig()
        showDialog(
            SettingsDialogState.Picker(
                title = "Model Provider",
                subtitle = "Select the LLM powering the on-TV autonomous harness",
                options = LlmProviderCatalog.PROVIDERS.map { spec ->
                    val visionNote = if (spec.supportsVision) "Vision + Tools" else "Tools"
                    PickerOption(
                        id = spec.id,
                        title = spec.displayName,
                        subtitle = "${spec.defaultModel} · $visionNote",
                        icon = if (spec.requiresApiKey) Lucide.Sparkles else Lucide.Server
                    )
                },
                selectedId = standalone.llmProviderId
            ) { picked ->
                store.saveLlmProvider(picked.id)
                llmCheckGen++
                uiState = uiState.copy(
                    llmCheckOk = null,
                    llmCheckMessage = "Provider changed — press to verify"
                )
                refreshSystemState()
            }
        )
    }

    private fun handleEditStandaloneLlmModel() {
        val standalone = store.loadStandaloneConfig()
        val spec = LlmProviderCatalog.byId(standalone.llmProviderId)
        showDialog(
            SettingsDialogState.TextInput(
                title = "Model ID",
                initial = standalone.llmModel,
                hint = spec.defaultModel,
                onConfirm = { value ->
                    if (value.isNotBlank()) store.saveLlmModel(value)
                    llmCheckGen++
                    uiState = uiState.copy(llmCheckOk = null, llmCheckMessage = "Model updated — press to verify")
                    refreshSystemState()
                }
            )
        )
    }

    private fun handleEditStandaloneLlmKey() {
        val standalone = store.loadStandaloneConfig()
        val spec = LlmProviderCatalog.byId(standalone.llmProviderId)
        showDialog(
            SettingsDialogState.TextInput(
                title = "${spec.displayName} API Key",
                initial = "",
                hint = "Paste API key",
                secret = true,
                onConfirm = { value ->
                    store.saveLlmApiKey(value)
                    llmCheckGen++
                    uiState = uiState.copy(llmCheckOk = null, llmCheckMessage = "API key saved — press to verify")
                    refreshSystemState()
                }
            )
        )
    }

    private fun handleEditStandaloneLlmEndpoint() {
        val standalone = store.loadStandaloneConfig()
        val spec = LlmProviderCatalog.byId(standalone.llmProviderId)
        showDialog(
            SettingsDialogState.TextInput(
                title = "API Endpoint",
                initial = standalone.llmEndpoint,
                hint = spec.defaultBaseUrl,
                onConfirm = { value ->
                    store.saveLlmEndpoint(value)
                    llmCheckGen++
                    uiState = uiState.copy(llmCheckOk = null, llmCheckMessage = "Endpoint updated — press to verify")
                    refreshSystemState()
                }
            )
        )
    }

    private fun handleTestStandaloneProvider() {
        val cfg = store.loadStandaloneConfig()
        val apiKey = store.resolveLlmApiKey()
        val provider = LlmProviderCatalog.create(cfg, apiKey)
        val gen = ++llmCheckGen
        uiState = uiState.copy(
            llmCheckOk = null,
            llmCheckTesting = true,
            llmCheckMessage = "Testing ${provider.spec.displayName}…"
        )
        netExecutor.execute {
            val result = provider.probeHealth()
            runOnUiThread {
                if (!isFinishing && !isDestroyed && gen == llmCheckGen) {
                    uiState = uiState.copy(
                        llmCheckOk = result.ok,
                        llmCheckTesting = false,
                        llmCheckMessage = result.message
                    )
                }
            }
        }
    }

    private fun handlePickAutonomousSteps() {
        val current = store.loadMaxAgentSteps()
        showDialog(
            SettingsDialogState.Picker(
                title = "Autonomous Steps",
                subtitle = "Maximum Observe → Act → Verify steps per spoken command (Local Host & Standalone)",
                options = listOf(
                    PickerOption(
                        "1",
                        "1 · Fast Single-Step",
                        "Lowest latency · one tool call per command",
                        Lucide.SlidersHorizontal
                    ),
                    PickerOption(
                        "4",
                        "4 · Multi-Step",
                        "Balanced · launches apps, navigates, and verifies",
                        Lucide.SlidersHorizontal
                    ),
                    PickerOption(
                        "6",
                        "6 · Deep Agent",
                        "Complex multi-screen goals and retries",
                        Lucide.SlidersHorizontal
                    )
                ),
                selectedId = current.toString()
            ) { picked ->
                store.saveMaxAgentSteps(picked.id.toIntOrNull() ?: VoiceSettingsStore.DEFAULT_AGENT_STEPS)
                refreshSystemState()
            }
        )
    }

    private fun handleToggleHandsFreeWake(enabled: Boolean) {
        val privacy = store.load().privacy
        store.savePrivacy(privacy.copy(handsFreeWake = enabled))
        if (enabled) {
            try {
                startForegroundService(Intent(this, WakeService::class.java))
            } catch (_: IllegalStateException) {
            }
        } else {
            stopService(Intent(this, WakeService::class.java))
        }
        refreshSystemState()
    }

    private fun handleTogglePlaybackGuard(enabled: Boolean) {
        store.savePrivacy(store.load().privacy.copy(playbackGuard = enabled))
        refreshSystemState()
    }

    private fun handleRunMicCalibration() {
        if (!microphoneGranted()) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
            return
        }
        showDialog(
            SettingsDialogState.Calibration(
                title = "Calibrating TV Microphone",
                detail = "Preparing Android Audio HAL probe…",
                running = true,
                statusBadge = "Starting"
            )
        )
        netExecutor.execute {
            try {
                val res = MicCalibrationManager.runGuidedCalibration(this) { prog ->
                    runOnUiThread {
                        uiState = uiState.copy(
                            dialog = SettingsDialogState.Calibration(
                                title = prog.title,
                                detail = prog.detail,
                                running = true,
                                statusBadge = prog.statusBadge,
                                voiceDetected = prog.voiceDetected,
                                progressFraction = prog.progressFraction,
                                micLevelFraction = prog.micLevelFraction
                            )
                        )
                    }
                }
                runOnUiThread {
                    refreshSystemState()
                    uiState = uiState.copy(
                        dialog = SettingsDialogState.Calibration(
                            title = "Calibration Complete",
                            detail = "Applied optimal microphone settings for your TV and room.",
                            running = false,
                            statusBadge = "Saved",
                            voiceDetected = true,
                            results = res.detailLines
                        )
                    )
                }
            } catch (err: Exception) {
                runOnUiThread {
                    uiState = uiState.copy(
                        dialog = SettingsDialogState.Calibration(
                            title = "Calibration Failed",
                            detail = err.message ?: "Could not access built-in TV microphone.",
                            running = false,
                            statusBadge = "Error"
                        )
                    )
                }
            }
        }
    }

    private fun handlePickWakeSensitivity() {
        val cal = store.loadMicCalibration()
        showDialog(
            SettingsDialogState.Picker(
                title = "Wake Sensitivity",
                subtitle = "Adjust how strictly \"Hey TV\" is confirmed (applied live)",
                options = WakeSensitivity.entries.map { preset ->
                    PickerOption(preset.id, preset.displayName, preset.subtitle, Lucide.SlidersHorizontal)
                },
                selectedId = cal.wakeSensitivity().id
            ) { picked ->
                store.saveMicCalibration(cal.copy(wakeSensitivityId = picked.id))
                refreshSystemState()
            }
        )
    }

    private fun handlePickMicGainTrim() {
        val cal = store.loadMicCalibration()
        val presets = listOf(
            PickerOption(
                "-6",
                "-6 dB · Close / Loud Mic",
                "Reduces gain for hot mics or small rooms",
                Lucide.AudioLines
            ),
            PickerOption("0", "0 dB · Default", "Standard adaptive speech conditioning", Lucide.AudioLines),
            PickerOption(
                "6",
                "+6 dB · Far-Field Boost",
                "Helps soft voices and larger living rooms",
                Lucide.AudioLines
            ),
            PickerOption(
                "12",
                "+12 dB · Ultra-Quiet TV Mic",
                "Maximum boost for quiet built-in TV mics",
                Lucide.AudioLines
            )
        )
        showDialog(
            SettingsDialogState.Picker(
                title = "Microphone Gain Trim",
                subtitle = "Digital sensitivity trim applied live before wake and speech capture",
                options = presets,
                selectedId = cal.gainTrimDb.toString()
            ) { picked ->
                val db = picked.id.toIntOrNull() ?: 0
                store.saveMicCalibration(cal.copy(gainTrimDb = db))
                refreshSystemState()
            }
        )
    }

    private fun handlePickMicCaptureSource() {
        val cal = store.loadMicCalibration()
        showDialog(
            SettingsDialogState.Picker(
                title = "Capture Profile (Android HAL)",
                subtitle = "Select which standard Android AudioSource TV Voice opens",
                options = MicCaptureSource.entries.map { src ->
                    PickerOption(src.id, src.displayName, src.subtitle, Lucide.Cpu)
                },
                selectedId = MicCaptureSource.fromId(cal.audioSourceId).id
            ) { picked ->
                store.saveMicCalibration(cal.copy(audioSourceId = picked.id))
                refreshSystemState()
            }
        )
    }

    private fun handlePickMicChannelMode() {
        val cal = store.loadMicCalibration()
        val opts = listOf(
            PickerOption(
                FloatDecimator.ChannelMode.AVERAGE.id,
                "Dual-Mic Stereo",
                "Averages left & right mics (default)",
                Lucide.Mic
            ),
            PickerOption(
                FloatDecimator.ChannelMode.LEFT.id,
                "Left Mic Only",
                "Use if the right channel is silent or noisy",
                Lucide.Mic
            ),
            PickerOption(
                FloatDecimator.ChannelMode.RIGHT.id,
                "Right Mic Only",
                "Use if the left channel is silent or noisy",
                Lucide.Mic
            ),
            PickerOption(
                FloatDecimator.ChannelMode.INVERT_RIGHT.id,
                "Phase-Aligned Stereo",
                "Inverts right channel when mics have opposite polarity",
                Lucide.Mic
            )
        )
        showDialog(
            SettingsDialogState.Picker(
                title = "Stereo Mic Channel",
                subtitle = "Choose how 48 kHz stereo TV mics are combined before decimation",
                options = opts,
                selectedId = cal.channelMode().id
            ) { picked ->
                store.saveMicCalibration(cal.copy(channelModeId = picked.id))
                refreshSystemState()
            }
        )
    }

    private fun handleToggleShareUiTree(enabled: Boolean) {
        store.savePrivacy(store.load().privacy.copy(shareUiTree = enabled))
        refreshSystemState()
    }

    private fun handleToggleShareScreenshots(enabled: Boolean) {
        store.savePrivacy(store.load().privacy.copy(shareScreenshots = enabled))
        refreshSystemState()
    }

    private fun handleToggleShareVideoFrames(enabled: Boolean) {
        store.savePrivacy(store.load().privacy.copy(shareVideoFrames = enabled))
        refreshSystemState()
    }

    private fun handleOpenAccessibilitySettings() {
        val candidates = listOf(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
            Intent("android.settings.ACCESSIBILITY_TV_OEM_LINK"),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (intent in candidates) {
            val resolved = packageManager.resolveActivity(intent, 0) ?: continue
            val pkg = resolved.activityInfo?.packageName.orEmpty()
            if (pkg.contains("frameworkpackagestubs")) continue
            try {
                startActivity(intent)
                return
            } catch (_: Exception) {
            }
        }
        handleOpenAppDetailsSettings()
    }

    private fun handleRequestMicPermission() {
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
    }

    private fun handleOpenDefaultAssistantSettings() {
        try {
            startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
        } catch (_: Exception) {
        }
    }

    private fun handleShowPairingGuide() {
        val tvIp = uiState.tvIp
        val message = "One-time setup on any host (Linux, macOS, Windows, or Raspberry Pi) with Docker:\n\n" +
            "1. Start the Docker host:\n" +
            "   docker compose up -d\n\n" +
            "2. Install, pair, and configure TV Voice from the host:\n" +
            "   docker compose run --rm tvvoice install-apk $tvIp\n\n" +
            "3. Optional (for Android 11–12 TVs): pair Remote v2 D-pad control:\n" +
            "   docker compose run --rm tvvoice pair $tvIp"
        showDialog(SettingsDialogState.Info(title = "Pair a Host Computer", message = message, monospace = true))
    }

    private fun handleRestartWakeListener() {
        if (!microphoneGranted()) {
            Toast.makeText(this, "Grant Microphone permission first", Toast.LENGTH_SHORT).show()
            return
        }
        stopService(Intent(this, WakeService::class.java))
        try {
            startForegroundService(Intent(this, WakeService::class.java))
            Toast.makeText(this, "Wake listener restarted", Toast.LENGTH_SHORT).show()
        } catch (_: IllegalStateException) {
            Toast.makeText(this, "Could not restart wake listener", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleOpenAppDetailsSettings() {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
            }
            startActivity(intent)
        } catch (_: Exception) {
        }
    }

    private fun handleCheckDeviceLogin(displayName: String, auth: HostAuthState) {
        val base = store.resolveRelayEndpoint()
        val token = store.resolveRelayToken()
        val pin = store.resolveRelayCertPin(base)
        showDialog(SettingsDialogState.DeviceLogin(displayName, auth, checking = true))
        netExecutor.execute {
            val checked = HostConfigClient.checkAuthStatus(base, token, auth.orchestrator, auth.profile, pin)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (checked) {
                    is HostAuthResult.Ok -> {
                        if (checked.state.signedIn) {
                            Toast.makeText(this, "Signed in to $displayName!", Toast.LENGTH_SHORT).show()
                            handleDismissDialog()
                            refreshHostConfig()
                        } else {
                            showDialog(SettingsDialogState.DeviceLogin(displayName, checked.state, checking = false))
                        }
                    }

                    is HostAuthResult.Error -> {
                        Toast.makeText(this, checked.message, Toast.LENGTH_LONG).show()
                        showDialog(SettingsDialogState.DeviceLogin(displayName, auth, checking = false))
                    }
                }
            }
        }
    }

    private fun startHostDeviceLogin(orchestrator: String, profile: String, displayName: String) {
        val base = store.resolveRelayEndpoint()
        val token = store.resolveRelayToken()
        val pin = store.resolveRelayCertPin(base)
        Toast.makeText(this, "Starting $displayName login on host…", Toast.LENGTH_SHORT).show()
        netExecutor.execute {
            val res = HostConfigClient.startDeviceLogin(base, token, orchestrator, profile, pin)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (res) {
                    is HostAuthResult.Ok -> showDialog(SettingsDialogState.DeviceLogin(displayName, res.state))

                    is HostAuthResult.Error -> showDialog(
                        SettingsDialogState.Info("Could Not Start Login", res.message)
                    )
                }
            }
        }
    }

    private fun saveHostToolApiKey(orchestrator: String, profile: String, apiKey: String) {
        val base = store.resolveRelayEndpoint()
        val token = store.resolveRelayToken()
        val pin = store.resolveRelayCertPin(base)
        netExecutor.execute {
            val res = HostConfigClient.saveApiKey(base, token, orchestrator, profile, apiKey, pin)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (res) {
                    is HostAuthResult.Ok -> {
                        Toast.makeText(this, "Credentials saved on host (${res.state.envVar})", Toast.LENGTH_SHORT)
                            .show()
                        refreshHostConfig()
                    }

                    is HostAuthResult.Error -> showDialog(SettingsDialogState.Info("Could Not Save Key", res.message))
                }
            }
        }
    }

    private fun pairHostWithCode(code: String) {
        val base = store.resolveRelayEndpoint()
        val gen = ++hostCheckGen
        Toast.makeText(this, "Pairing with host…", Toast.LENGTH_SHORT).show()
        netExecutor.execute {
            val res = HostConfigClient.pairWithCode(base, code)
            runOnUiThread {
                if (isFinishing || isDestroyed || gen != hostCheckGen) return@runOnUiThread
                when (res) {
                    is HostPairResult.Paired -> {
                        val saved = store.saveHostPairing(base, res)
                        if (!saved) {
                            showDialog(
                                SettingsDialogState.Info(
                                    title = "Could Not Save Credential",
                                    message =
                                        "Host pairing succeeded, but Android Keystore failed to save the credential. " +
                                            "Generate a new pairing code on your host and try again."
                                )
                            )
                            return@runOnUiThread
                        }
                        hostCheckGen++
                        uiState = uiState.copy(hostConfig = null)
                        Toast.makeText(this, "Paired with host!", Toast.LENGTH_SHORT).show()
                        refreshSystemState()
                        testRelayHealth()
                    }

                    is HostPairResult.Error -> showDialog(SettingsDialogState.Info("Pairing Failed", res.message))
                }
            }
        }
    }

    private fun refreshHostConfig() {
        val base = store.resolveRelayEndpoint()
        val token = store.resolveRelayToken()
        val pin = store.resolveRelayCertPin(base)
        if (base.isBlank()) return
        val gen = ++hostConfigGen
        uiState = uiState.copy(hostConfigLoading = true)
        netExecutor.execute {
            val res = HostConfigClient.fetch(base, token, pin)
            runOnUiThread {
                if (isFinishing || isDestroyed || gen != hostConfigGen) return@runOnUiThread
                uiState = when (res) {
                    is HostConfigResult.Ok -> uiState.copy(
                        hostConfig = res.state,
                        hostConfigError = null,
                        hostConfigLoading = false
                    )

                    is HostConfigResult.Error -> uiState.copy(
                        hostConfigError = res.message,
                        hostConfigLoading = false
                    )
                }
            }
        }
    }

    private fun applyHostConfigPatch(patch: JSONObject) {
        val base = store.resolveRelayEndpoint()
        val token = store.resolveRelayToken()
        val pin = store.resolveRelayCertPin(base)
        val gen = ++hostConfigGen
        netExecutor.execute {
            val res = HostConfigClient.update(base, token, patch, pin)
            runOnUiThread {
                if (isFinishing || isDestroyed || gen != hostConfigGen) return@runOnUiThread
                when (res) {
                    is HostConfigResult.Ok -> {
                        uiState = uiState.copy(hostConfig = res.state, hostConfigError = null)
                        if (res.state.asrStatus.startsWith("loading:")) {
                            Toast.makeText(
                                this,
                                "Loading ${res.state.asrStatus.removePrefix("loading:")} on host…",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }

                    is HostConfigResult.Error -> showDialog(
                        SettingsDialogState.Info("Setting Not Available on Host", res.message)
                    )
                }
            }
        }
    }

    private fun testRelayHealth() {
        val base = store.resolveRelayEndpoint()
        val token = store.resolveRelayToken()
        val gen = ++hostCheckGen
        if (base.isBlank()) {
            uiState =
                uiState.copy(hostCheckOk = false, hostCheckTesting = false, hostCheckMessage = "Set a host URL first")
            return
        }
        uiState = uiState.copy(hostCheckOk = null, hostCheckTesting = true, hostCheckMessage = "Checking $base/health…")
        netExecutor.execute {
            val t0 = SystemClock.elapsedRealtime()
            var ok = false
            val msg = try {
                val pin = store.resolveRelayCertPin(base)
                val conn = LanTlsTrust.openConnection("$base/health", pinnedSha256 = pin).apply {
                    requestMethod = "GET"
                    connectTimeout = 2500
                    readTimeout = 2500
                    setRequestProperty(
                        HostConfigClient.API_VERSION_HEADER,
                        HostConfigClient.API_VERSION.toString()
                    )
                    if (token.isNotEmpty()) {
                        setRequestProperty("Authorization", "Bearer $token")
                    }
                }
                try {
                    val code = conn.responseCode
                    val ms = SystemClock.elapsedRealtime() - t0
                    if (code == 200) {
                        val body = conn.inputStream.bufferedReader().use { it.readText() }
                        val json = try {
                            JSONObject(body)
                        } catch (_: Exception) {
                            JSONObject()
                        }
                        val hostApiVer = json.optInt("api_version", HostConfigClient.API_VERSION)
                        if (hostApiVer != HostConfigClient.API_VERSION) {
                            "Update required · App API v${HostConfigClient.API_VERSION} vs Host v$hostApiVer"
                        } else {
                            ok = true
                            val details = listOf(
                                json.optString("orchestrator", ""),
                                json.optString("asr_device", ""),
                                json.optString("platform", "")
                            ).filter { it.isNotEmpty() }.joinToString(" · ")
                            if (details.isNotEmpty()) "Connected · $ms ms · $details" else "Connected · $ms ms"
                        }
                    } else {
                        "Host returned HTTP $code"
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (err: Exception) {
                "Unreachable (${err.javaClass.simpleName})"
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed && gen == hostCheckGen) {
                    uiState = uiState.copy(hostCheckOk = ok, hostCheckTesting = false, hostCheckMessage = msg)
                    if (ok) refreshHostConfig()
                }
            }
        }
    }

    private fun microphoneGranted(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun accessibilityReadiness(): AccessibilityReadiness {
        if (Shortcut.current() != null) return AccessibilityReadiness.ACTIVE
        val enabled = Settings.Secure.getInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
        val services = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        val shortcut = ComponentName(this, Shortcut::class.java)
        return if (enabled && services.orEmpty().split(':').any { ComponentName.unflattenFromString(it) == shortcut }) {
            AccessibilityReadiness.WAITING_FOR_ANDROID
        } else {
            AccessibilityReadiness.DISABLED
        }
    }

    private fun isDefaultAssistantActive(): Boolean {
        if (Assistant.isActive()) return true
        val configured = try {
            Settings.Secure.getString(contentResolver, "voice_interaction_service").orEmpty()
        } catch (_: Exception) {
            ""
        }
        return configured.startsWith("$packageName/")
    }

    private fun normalizeHostEndpoint(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) return trimmed
        return if (trimmed.contains(':')) "https://$trimmed" else "https://$trimmed:8766"
    }

    private fun localIpv4Address(): String? = try {
        val ifaces = NetworkInterface.getNetworkInterfaces()
        var found: String? = null
        while (ifaces != null && ifaces.hasMoreElements() && found == null) {
            val iface = ifaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    found = addr.hostAddress
                    break
                }
            }
        }
        found
    } catch (_: Exception) {
        null
    }
}
