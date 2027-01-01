package local.tvvoice

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.Activity
import com.composables.icons.lucide.ArrowRight
import com.composables.icons.lucide.ArrowUpRight
import com.composables.icons.lucide.AudioLines
import com.composables.icons.lucide.Bot
import com.composables.icons.lucide.Camera
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.Cpu
import com.composables.icons.lucide.Globe
import com.composables.icons.lucide.KeyRound
import com.composables.icons.lucide.Laptop
import com.composables.icons.lucide.LayoutGrid
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Mic
import com.composables.icons.lucide.Network
import com.composables.icons.lucide.RotateCw
import com.composables.icons.lucide.Server
import com.composables.icons.lucide.Settings2
import com.composables.icons.lucide.Shield
import com.composables.icons.lucide.ShieldCheck
import com.composables.icons.lucide.SlidersHorizontal
import com.composables.icons.lucide.Sparkles
import com.composables.icons.lucide.Video
import com.composables.icons.lucide.Volume2
import com.composables.ui.components.AlertDialog
import com.composables.ui.components.Button
import com.composables.ui.components.ButtonSize
import com.composables.ui.components.ButtonStyle
import com.composables.ui.components.HorizontalSeparator
import com.composables.ui.components.Icon
import com.composables.ui.components.IndeterminateProgressIndicator
import com.composables.ui.components.Radio
import com.composables.ui.components.RadioGroup
import com.composables.ui.components.Switch
import com.composables.ui.components.Text
import com.composables.ui.components.TextField
import com.composables.ui.components.VerticalSeparator
import com.composables.ui.theme.ColorScheme
import com.composables.ui.theme.ComposablesTheme
import com.composables.ui.theme.LocalColorScheme
import com.composables.ui.theme.backgroundColor
import com.composables.ui.theme.borderColor
import com.composables.ui.theme.colors
import com.composables.ui.theme.largeShape
import com.composables.ui.theme.mediumShape
import com.composables.ui.theme.mutedColor
import com.composables.ui.theme.onBackgroundColor
import com.composables.ui.theme.onPanelColor
import com.composables.ui.theme.panelColor
import com.composables.ui.theme.shapes
import com.composeunstyled.theme.Theme

internal enum class SettingsCategory(val title: String, val caption: String, val icon: ImageVector) {
    BACKEND("AI & Host", "Run Standalone on TV or connect a LAN host", Lucide.Server),
    PRIVACY("Privacy & Wake", "Local wake detection and screen-sharing gates", Lucide.ShieldCheck),
    STATUS("Bringup & Status", "System readiness, device info, and quick actions", Lucide.Activity)
}

internal enum class AccessibilityReadiness { DISABLED, WAITING_FOR_ANDROID, ACTIVE }

internal data class PickerOption(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val icon: ImageVector? = null
)

internal sealed interface SettingsDialogState {
    data class Picker(
        val title: String,
        val subtitle: String,
        val options: List<PickerOption>,
        val selectedId: String,
        val onSelect: (PickerOption) -> Unit
    ) : SettingsDialogState

    data class TextInput(
        val title: String,
        val subtitle: String = "",
        val initial: String,
        val hint: String,
        val secret: Boolean = false,
        val confirmLabel: String = "Save",
        val onConfirm: (String) -> Unit
    ) : SettingsDialogState

    data class DeviceLogin(val displayName: String, val auth: HostAuthState, val checking: Boolean = false) :
        SettingsDialogState

    data class Info(val title: String, val message: String, val monospace: Boolean = false) : SettingsDialogState

    data class Calibration(
        val title: String,
        val detail: String,
        val running: Boolean,
        val statusBadge: String = "",
        val voiceDetected: Boolean = false,
        val progressFraction: Float = 0f,
        val micLevelFraction: Float? = null,
        val results: List<String> = emptyList()
    ) : SettingsDialogState
}

internal data class SettingsUiState(
    val selectedCategory: SettingsCategory = SettingsCategory.BACKEND,
    val settings: VoiceSettings,
    val hasRelayToken: Boolean = false,
    val hasLlmApiKey: Boolean = false,
    val hasAsrApiKey: Boolean = false,
    val hostCheckOk: Boolean? = null,
    val hostCheckTesting: Boolean = false,
    val hostCheckMessage: String = "Not tested yet",
    val hostConfig: HostConfigState? = null,
    val hostConfigError: String? = null,
    val hostConfigLoading: Boolean = false,
    val llmCheckOk: Boolean? = null,
    val llmCheckTesting: Boolean = false,
    val llmCheckMessage: String = "Not tested yet",
    val accessibility: AccessibilityReadiness = AccessibilityReadiness.DISABLED,
    val micGranted: Boolean = false,
    val assistantActive: Boolean = false,
    val canOpenVoiceSettings: Boolean = false,
    val tvIp: String = "Unavailable",
    val wakeEngine: String = "Vosk Local Grammar",
    val dialog: SettingsDialogState? = null
)

internal interface SettingsActions {
    fun onSelectCategory(category: SettingsCategory)

    fun onSelectBackendMode(standalone: Boolean)

    fun onEditHostUrl()

    fun onOpenHostPairing()

    fun onTestHostConnection()

    fun onLoadHostCapabilities()

    fun onPickHostAsrModel(cfg: HostConfigState)

    fun onPickHostAsrHardware(cfg: HostConfigState)

    fun onPickHostAgentTool(cfg: HostConfigState)

    fun onPickHostAgentModel(cfg: HostConfigState)

    fun onPickHostReasoningEffort(cfg: HostConfigState)

    fun onPickHostProfile(cfg: HostConfigState)

    fun onOpenHostSignIn(cfg: HostConfigState)

    fun onPickStandaloneAsrProvider()

    fun onEditStandaloneAsrModel()

    fun onEditStandaloneAsrEndpoint()

    fun onEditStandaloneAsrKey()

    fun onPickStandaloneLlmProvider()

    fun onEditStandaloneLlmModel()

    fun onEditStandaloneLlmKey()

    fun onEditStandaloneLlmEndpoint()

    fun onTestStandaloneProvider()

    fun onPickAutonomousSteps()

    fun onToggleHandsFreeWake(enabled: Boolean)

    fun onTogglePlaybackGuard(enabled: Boolean)

    fun onRunMicCalibration()

    fun onPickWakeSensitivity()

    fun onPickMicGainTrim()

    fun onPickMicCaptureSource()

    fun onPickMicChannelMode()

    fun onToggleShareUiTree(enabled: Boolean)

    fun onToggleShareScreenshots(enabled: Boolean)

    fun onToggleShareVideoFrames(enabled: Boolean)

    fun onOpenAccessibilitySettings()

    fun onRequestMicPermission()

    fun onOpenDefaultAssistantSettings()

    fun onShowPairingGuide()

    fun onRestartWakeListener()

    fun onOpenAppDetailsSettings()

    fun onCheckDeviceLogin(displayName: String, auth: HostAuthState)

    fun onDismissDialog()
}

private val AccentEmeraldBg = Color(0x2622C55E)
private val AccentEmeraldFg = Color(0xFF4ADE80)
private val AccentAmberBg = Color(0x26F59E0B)
private val AccentAmberFg = Color(0xFFFBBF24)
private val FocusCardBg = Color(0xFF27272A)
private val FocusRingBright = Color(0xFFF5F5F5)
private val ActiveSidebarBg = Color(0xFF232326)

@Composable
internal fun SettingsScreen(state: SettingsUiState, actions: SettingsActions) {
    CompositionLocalProvider(LocalColorScheme provides ColorScheme.Dark) {
        ComposablesTheme {
            val initialFocus = remember { FocusRequester() }
            LaunchedEffect(Unit) {
                runCatching { initialFocus.requestFocus() }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Theme[colors][backgroundColor])
            ) {
                Row(modifier = Modifier.fillMaxSize()) {
                    SettingsSidebar(
                        state = state,
                        initialFocus = initialFocus,
                        onSelectCategory = actions::onSelectCategory
                    )
                    VerticalSeparator()
                    SettingsDetailPane(
                        state = state,
                        actions = actions,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    )
                }

                SettingsDialogHost(
                    dialog = state.dialog,
                    onCheckDeviceLogin = actions::onCheckDeviceLogin,
                    onDismiss = actions::onDismissDialog
                )
            }
        }
    }
}

@Composable
private fun SettingsSidebar(
    state: SettingsUiState,
    initialFocus: FocusRequester,
    onSelectCategory: (SettingsCategory) -> Unit
) {
    val ready = state.micGranted && state.accessibility == AccessibilityReadiness.ACTIVE
    val healthText = when {
        ready -> "TV harness ready"
        state.accessibility == AccessibilityReadiness.DISABLED -> "Enable Accessibility"
        state.accessibility == AccessibilityReadiness.WAITING_FOR_ANDROID -> "Accessibility pending"
        else -> "Grant Mic permission"
    }

    Column(
        modifier = Modifier
            .width(272.dp)
            .fillMaxHeight()
            .background(Theme[colors][panelColor])
            .padding(horizontal = 24.dp, vertical = 28.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(horizontal = 4.dp)
        ) {
            Image(
                painter = painterResource(id = R.drawable.ic_launcher),
                contentDescription = "TV Voice",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .size(40.dp)
                    .clip(Theme[shapes][mediumShape])
            )
            Column {
                Text(
                    text = "TV Voice",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = Theme[colors][onPanelColor]
                )
                Text(
                    text = "Privacy TV Harness",
                    fontSize = 12.sp,
                    color = Theme[colors][mutedColor]
                )
            }
        }

        HorizontalSeparator()

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            SettingsCategory.entries.forEach { cat ->
                var tabFocused by remember { mutableStateOf(false) }
                val isSelected = state.selectedCategory == cat
                Button(
                    onClick = { onSelectCategory(cat) },
                    style = if (tabFocused || isSelected) ButtonStyle.Secondary else ButtonStyle.Outlined,
                    shape = Theme[shapes][mediumShape],
                    borderWidth = 0.dp,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (cat == SettingsCategory.BACKEND) {
                                Modifier.focusRequester(initialFocus)
                            } else {
                                Modifier
                            }
                        )
                        .onFocusChanged {
                            tabFocused = it.isFocused
                            if (it.isFocused && state.selectedCategory != cat) {
                                onSelectCategory(cat)
                            }
                        }
                        .clip(Theme[shapes][mediumShape])
                        .background(
                            when {
                                tabFocused -> FocusCardBg
                                isSelected -> ActiveSidebarBg
                                else -> Theme[colors][panelColor]
                            }
                        )
                        .then(
                            if (tabFocused) {
                                Modifier.border(2.dp, FocusRingBright, Theme[shapes][mediumShape])
                            } else if (isSelected) {
                                Modifier.border(1.dp, Theme[colors][borderColor], Theme[shapes][mediumShape])
                            } else {
                                Modifier
                            }
                        )
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = cat.icon,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = when {
                                tabFocused || isSelected -> FocusRingBright
                                else -> Theme[colors][mutedColor]
                            }
                        )
                        Text(
                            text = cat.title,
                            fontSize = 15.sp,
                            fontWeight = if (tabFocused || isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            color = when {
                                tabFocused || isSelected -> FocusRingBright
                                else -> Theme[colors][onPanelColor]
                            },
                            singleLine = true
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.weight(1f))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .fillMaxWidth()
                .clip(Theme[shapes][mediumShape])
                .background(Theme[colors][backgroundColor])
                .border(1.dp, Theme[colors][borderColor], Theme[shapes][mediumShape])
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(if (ready) AccentEmeraldFg else AccentAmberFg)
            )
            Text(
                text = healthText,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = Theme[colors][onPanelColor],
                singleLine = true,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun SettingsDetailPane(state: SettingsUiState, actions: SettingsActions, modifier: Modifier = Modifier) {
    val scrollState = rememberScrollState()
    LaunchedEffect(state.selectedCategory) {
        scrollState.scrollTo(0)
    }

    Column(
        modifier = modifier.padding(horizontal = 36.dp, vertical = 28.dp)
    ) {
        Text(
            text = state.selectedCategory.title,
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold,
            color = Theme[colors][onBackgroundColor]
        )
        Text(
            text = state.selectedCategory.caption,
            fontSize = 14.sp,
            color = Theme[colors][mutedColor],
            modifier = Modifier.padding(top = 4.dp, bottom = 18.dp)
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(scrollState)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            when (state.selectedCategory) {
                SettingsCategory.BACKEND -> BackendPane(state, actions)
                SettingsCategory.PRIVACY -> PrivacyPane(state, actions)
                SettingsCategory.STATUS -> StatusPane(state, actions)
            }
        }
    }
}

@Composable
private fun BackendPane(state: SettingsUiState, actions: SettingsActions) {
    val isStandalone = state.settings.backend is VoiceBackendConfig.Standalone

    // Segmented backend mode selector with explicit Active status pill
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "ACTIVE VOICE BACKEND",
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.1.sp,
            color = Theme[colors][mutedColor],
            modifier = Modifier.padding(horizontal = 4.dp)
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clip(Theme[shapes][largeShape])
                .background(Theme[colors][panelColor])
                .border(1.dp, Theme[colors][borderColor], Theme[shapes][largeShape])
                .padding(6.dp)
        ) {
            BackendModeSegment(
                icon = Lucide.Server,
                label = "Local LAN Host",
                active = !isStandalone,
                modifier = Modifier.weight(1f),
                onClick = { if (isStandalone) actions.onSelectBackendMode(false) }
            )
            BackendModeSegment(
                icon = Lucide.Sparkles,
                label = "Standalone On-TV",
                active = isStandalone,
                modifier = Modifier.weight(1f),
                onClick = { if (!isStandalone) actions.onSelectBackendMode(true) }
            )
        }
    }

    when (val backend = state.settings.backend) {
        is VoiceBackendConfig.LanRelay -> {
            val relay = backend
            SettingsSection(title = "Host Connection (Docker · Linux · macOS · Windows · Pi)") {
                SettingsValueRow(
                    icon = Lucide.Globe,
                    title = "Host Server URL",
                    subtitle = "LAN relay endpoint",
                    value = relay.endpoint.ifBlank { "Not set" },
                    monoValue = true,
                    onClick = actions::onEditHostUrl
                )
                HorizontalSeparator()
                SettingsValueRow(
                    icon = Lucide.KeyRound,
                    title = "Pair With Host",
                    subtitle = if (state.hasRelayToken) {
                        "Paired (encrypted in Keystore) · press to re-pair with 6-char code"
                    } else {
                        "Enter the 6-character pairing code shown when your host starts"
                    },
                    value = if (state.hasRelayToken) "Paired" else "Not paired",
                    onClick = actions::onOpenHostPairing
                )
                HorizontalSeparator()
                SettingsCommandRow(
                    icon = Lucide.Activity,
                    title = "Test Host Connection",
                    subtitle = state.hostCheckMessage,
                    loading = state.hostCheckTesting,
                    badgeText = when (state.hostCheckOk) {
                        true -> "Connected"
                        false -> "Failed"
                        null -> null
                    },
                    badgeOk = state.hostCheckOk == true,
                    onClick = actions::onTestHostConnection
                )
            }

            val cfg = state.hostConfig
            SettingsSection(title = "Host Transcription & Agent") {
                if (cfg == null) {
                    SettingsCommandRow(
                        icon = Lucide.RotateCw,
                        title = "Load Host Capabilities",
                        subtitle = state.hostConfigError ?: "Fetch installed tools, models, and transcription hardware",
                        loading = state.hostConfigLoading,
                        onClick = actions::onLoadHostCapabilities
                    )
                } else {
                    val asrSubtitle = when {
                        cfg.asrError.isNotEmpty() -> cfg.asrError
                        cfg.asrStatus.startsWith("loading:") -> "Loading ${cfg.asrStatus.removePrefix("loading:")}…"
                        else -> "Running on ${cfg.asrDevice.ifBlank { cfg.asrDevicePref }} · pick any Whisper model"
                    }
                    SettingsValueRow(
                        icon = Lucide.AudioLines,
                        title = "Transcription Model",
                        subtitle = asrSubtitle,
                        value = cfg.asrModel.ifBlank { "default" },
                        monoValue = true,
                        onClick = { actions.onPickHostAsrModel(cfg) }
                    )
                    HorizontalSeparator()
                    val hwLabel = when (cfg.asrDevicePref) {
                        "cuda" -> "CUDA GPU"
                        "gpu" -> "GPU / NPU"
                        "cpu" -> "CPU (int8)"
                        else -> "Auto (${cfg.asrDevice.ifBlank { "auto" }})"
                    }
                    SettingsValueRow(
                        icon = Lucide.Cpu,
                        title = "Transcription Hardware",
                        subtitle = cfg.acceleratorSummary(),
                        value = hwLabel,
                        onClick = { actions.onPickHostAsrHardware(cfg) }
                    )
                    HorizontalSeparator()
                    val currentTool = cfg.currentTool()
                    SettingsValueRow(
                        icon = Lucide.Bot,
                        title = "Agent Tool",
                        subtitle = currentTool?.subscriptionLabel ?: "Subscription CLI harness on host",
                        value = currentTool?.displayName ?: cfg.orchestrator,
                        onClick = { actions.onPickHostAgentTool(cfg) }
                    )
                    HorizontalSeparator()
                    SettingsValueRow(
                        icon = Lucide.Sparkles,
                        title = "Agent Model",
                        subtitle = "Model used by ${currentTool?.displayName ?: cfg.orchestrator}",
                        value = cfg.model,
                        monoValue = true,
                        onClick = { actions.onPickHostAgentModel(cfg) }
                    )
                    HorizontalSeparator()
                    SettingsValueRow(
                        icon = Lucide.SlidersHorizontal,
                        title = "Reasoning Effort",
                        subtitle = "Thinking depth vs. response latency",
                        value = cfg.reasoningEffort.replaceFirstChar { it.uppercaseChar() },
                        onClick = { actions.onPickHostReasoningEffort(cfg) }
                    )
                    HorizontalSeparator()
                    SettingsValueRow(
                        icon = Lucide.KeyRound,
                        title = "Subscription Profile",
                        subtitle = "Switch saved auth profiles under /data/auth",
                        value = cfg.subscriptionProfile,
                        monoValue = true,
                        onClick = { actions.onPickHostProfile(cfg) }
                    )
                    HorizontalSeparator()
                    val signedIn = currentTool?.signedIn == true
                    val toolLabel = currentTool?.displayName ?: cfg.orchestrator
                    SettingsCommandRow(
                        icon = Lucide.Shield,
                        title = "Sign In / Account",
                        subtitle = if (signedIn) {
                            "Signed in to $toolLabel (${cfg.subscriptionProfile})"
                        } else {
                            "Authenticate $toolLabel via browser code or API key"
                        },
                        badgeText = if (signedIn) "Signed in" else "Sign in",
                        badgeOk = signedIn,
                        trailingIcon = Lucide.ChevronRight,
                        onClick = { actions.onOpenHostSignIn(cfg) }
                    )
                }
            }
        }

        is VoiceBackendConfig.Standalone -> {
            val standalone = backend
            val asrSpec = AsrProviderCatalog.byId(standalone.asrProviderId)
            val llmSpec = LlmProviderCatalog.byId(standalone.llmProviderId)

            SettingsSection(title = "Speech Recognition (Voice → Text)") {
                SettingsValueRow(
                    icon = Lucide.Mic,
                    title = "Transcription Engine",
                    subtitle = asrSpec.subtitle,
                    value = asrSpec.displayName,
                    onClick = actions::onPickStandaloneAsrProvider
                )
                if (asrSpec.id != AsrProviderCatalog.VOSK_LOCAL) {
                    HorizontalSeparator()
                    SettingsValueRow(
                        icon = Lucide.AudioLines,
                        title = "Transcription Model",
                        subtitle = "Any Whisper or provider speech model ID",
                        value = standalone.asrModel,
                        monoValue = true,
                        onClick = actions::onEditStandaloneAsrModel
                    )
                    HorizontalSeparator()
                    SettingsValueRow(
                        icon = Lucide.Globe,
                        title = "Transcription Endpoint",
                        subtitle = "Speaches, whisper.cpp, or cloud STT URL",
                        value = standalone.asrEndpoint.ifBlank { asrSpec.defaultEndpoint },
                        monoValue = true,
                        onClick = actions::onEditStandaloneAsrEndpoint
                    )
                    if (asrSpec.requiresApiKey) {
                        HorizontalSeparator()
                        SettingsValueRow(
                            icon = Lucide.KeyRound,
                            title = "Audio API Key",
                            subtitle = "Optional · reuses LLM API Key when left blank",
                            value = if (state.hasAsrApiKey) SecretStore.MASKED_PLACEHOLDER else "Uses LLM key",
                            onClick = actions::onEditStandaloneAsrKey
                        )
                    }
                }
            }

            SettingsSection(title = "On-TV Agent Harness (BYOK LLM)") {
                SettingsValueRow(
                    icon = Lucide.Sparkles,
                    title = "Model Provider",
                    subtitle = "Choose any BYOK cloud provider or local Ollama endpoint",
                    value = llmSpec.displayName,
                    onClick = actions::onPickStandaloneLlmProvider
                )
                HorizontalSeparator()
                SettingsValueRow(
                    icon = Lucide.Cpu,
                    title = "Model ID",
                    subtitle = "Model powering the on-TV autonomous agent",
                    value = standalone.llmModel,
                    monoValue = true,
                    onClick = actions::onEditStandaloneLlmModel
                )
                HorizontalSeparator()
                SettingsValueRow(
                    icon = Lucide.KeyRound,
                    title = "API Key (BYOK)",
                    subtitle = if (llmSpec.requiresApiKey) {
                        "AES-256-GCM encrypted in Android Keystore"
                    } else {
                        "Optional for local Ollama / LM Studio servers"
                    },
                    value = if (state.hasLlmApiKey) SecretStore.MASKED_PLACEHOLDER else "Not set",
                    onClick = actions::onEditStandaloneLlmKey
                )
                HorizontalSeparator()
                SettingsValueRow(
                    icon = Lucide.Globe,
                    title = "API Endpoint",
                    subtitle = "Provider URL (or local Ollama / OpenAI-compatible URL)",
                    value = standalone.llmEndpoint.ifBlank { llmSpec.defaultBaseUrl },
                    monoValue = true,
                    onClick = actions::onEditStandaloneLlmEndpoint
                )
            }

            SettingsSection(title = "Verification") {
                SettingsCommandRow(
                    icon = Lucide.Activity,
                    title = "Test Model Connection",
                    subtitle = state.llmCheckMessage,
                    loading = state.llmCheckTesting,
                    badgeText = when (state.llmCheckOk) {
                        true -> "Connected"
                        false -> "Failed"
                        null -> null
                    },
                    badgeOk = state.llmCheckOk == true,
                    onClick = actions::onTestStandaloneProvider
                )
            }
        }
    }

    // Shared Autonomous Steps section visible for BOTH Local LAN Host & Standalone TV
    val stepsLabel = when (state.settings.maxAgentSteps) {
        1 -> "1 · Fast Single-Step"
        4 -> "4 · Multi-Step"
        else -> "${state.settings.maxAgentSteps} · Deep Agent"
    }
    SettingsSection(title = "Autonomous Agent Loop") {
        SettingsValueRow(
            icon = Lucide.SlidersHorizontal,
            title = "Autonomous Steps",
            subtitle = "Shared Observe → Act → Verify loop budget for Local Host and Standalone TV",
            value = stepsLabel,
            onClick = actions::onPickAutonomousSteps
        )
    }
}

@Composable
private fun BackendModeSegment(
    icon: ImageVector,
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    Button(
        onClick = onClick,
        style = if (focused || active) ButtonStyle.Secondary else ButtonStyle.Outlined,
        shape = Theme[shapes][mediumShape],
        borderWidth = 0.dp,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        modifier = modifier
            .onFocusChanged { focused = it.isFocused }
            .clip(Theme[shapes][mediumShape])
            .background(
                when {
                    focused -> FocusCardBg
                    active -> ActiveSidebarBg
                    else -> Color.Transparent
                }
            )
            .then(
                when {
                    focused -> Modifier.border(2.dp, FocusRingBright, Theme[shapes][mediumShape])
                    active -> Modifier.border(1.dp, Theme[colors][borderColor], Theme[shapes][mediumShape])
                    else -> Modifier
                }
            )
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(17.dp),
                tint = if (focused || active) FocusRingBright else Theme[colors][mutedColor]
            )
            Text(
                text = label,
                fontSize = 14.5.sp,
                fontWeight = if (active || focused) FontWeight.SemiBold else FontWeight.Medium,
                color = if (focused || active) Theme[colors][onPanelColor] else Theme[colors][mutedColor],
                singleLine = true
            )
            if (active) {
                StatusPill(
                    label = "Active",
                    bg = AccentEmeraldBg,
                    fg = AccentEmeraldFg,
                    icon = Lucide.Check
                )
            }
        }
    }
}

@Composable
private fun PrivacyPane(state: SettingsUiState, actions: SettingsActions) {
    val privacy = state.settings.privacy
    val cal = state.settings.micCalibration

    SettingsSection(title = "On-Device Audio & Wake") {
        SettingsSwitchRow(
            icon = Lucide.Mic,
            title = "Hands-Free \"Hey TV\" Wake",
            subtitle = "100% local wake detection while TV screen is on",
            checked = privacy.handsFreeWake,
            onCheckedChange = actions::onToggleHandsFreeWake
        )
        HorizontalSeparator()
        SettingsSwitchRow(
            icon = Lucide.Volume2,
            title = "Strict Playback False-Wake Guard",
            subtitle = "Tightens wake confidence and rejects TV dialogue while media is playing",
            checked = privacy.playbackGuard,
            onCheckedChange = actions::onTogglePlaybackGuard
        )
    }

    SettingsSection(title = "Microphone & Room Calibration") {
        SettingsCommandRow(
            icon = Lucide.AudioLines,
            title = "Calibrate TV Mic & Room",
            subtitle = cal.calibratedSummary.ifBlank {
                "Probe TV audio sources, stereo channels, room noise, and couch voice"
            },
            badgeText = if (cal.calibratedSummary.isNotBlank()) "Calibrated" else "Run",
            badgeOk = cal.calibratedSummary.isNotBlank(),
            trailingIcon = Lucide.ChevronRight,
            onClick = actions::onRunMicCalibration
        )
        HorizontalSeparator()
        val sens = cal.wakeSensitivity()
        SettingsValueRow(
            icon = Lucide.SlidersHorizontal,
            title = "Wake Sensitivity",
            subtitle = sens.subtitle,
            value = sens.displayName,
            onClick = actions::onPickWakeSensitivity
        )
        HorizontalSeparator()
        val trimLabel = when {
            cal.gainTrimDb > 0 -> "+${cal.gainTrimDb} dB"
            cal.gainTrimDb < 0 -> "${cal.gainTrimDb} dB"
            else -> "0 dB (Default)"
        }
        SettingsValueRow(
            icon = Lucide.Activity,
            title = "Microphone Gain Trim",
            subtitle = "Digital preamp sensitivity trim (applied live before wake & speech)",
            value = trimLabel,
            monoValue = true,
            onClick = actions::onPickMicGainTrim
        )
        HorizontalSeparator()
        val srcSpec = MicCaptureSource.fromId(cal.audioSourceId)
        val srcValue = if (srcSpec == MicCaptureSource.AUTO) {
            "Auto (${cal.effectiveSource().displayName})"
        } else {
            srcSpec.displayName
        }
        SettingsValueRow(
            icon = Lucide.Cpu,
            title = "Capture Profile (Android HAL)",
            subtitle = srcSpec.subtitle,
            value = srcValue,
            onClick = actions::onPickMicCaptureSource
        )
        HorizontalSeparator()
        SettingsValueRow(
            icon = Lucide.Settings2,
            title = "Stereo Mic Channel",
            subtitle = "Choose best mic channel if one stereo channel is weak or phase-inverted",
            value = MicCalibrationManager.channelLabel(cal.channelMode()),
            onClick = actions::onPickMicChannelMode
        )
    }

    SettingsSection(title = "Context Sharing Boundaries") {
        SettingsSwitchRow(
            icon = Lucide.LayoutGrid,
            title = "Share Foreground UI Tree",
            subtitle = "Enables on-screen selection and foreground app detection",
            checked = privacy.shareUiTree,
            onCheckedChange = actions::onToggleShareUiTree
        )
        HorizontalSeparator()
        SettingsSwitchRow(
            icon = Lucide.Camera,
            title = "Share Screen Snapshot",
            subtitle = "Sends one scaled frame only for visual screen selection",
            checked = privacy.shareScreenshots,
            onCheckedChange = actions::onToggleShareScreenshots
        )
        HorizontalSeparator()
        SettingsSwitchRow(
            icon = Lucide.Video,
            title = "Allow Realtime Video Frames",
            subtitle = "Opt-in multimodal video stream for BYOK realtime SDKs (preview)",
            checked = privacy.shareVideoFrames,
            onCheckedChange = actions::onToggleShareVideoFrames
        )
    }
}

@Composable
private fun StatusPane(state: SettingsUiState, actions: SettingsActions) {
    val needsSetup =
        (state.accessibility != AccessibilityReadiness.ACTIVE) ||
            (!state.micGranted) ||
            (!state.assistantActive && state.canOpenVoiceSettings)

    if (needsSetup) {
        SettingsSection(title = "Needs Setup") {
            var first = true
            if (state.accessibility == AccessibilityReadiness.DISABLED) {
                first = false
                SettingsSetupRow(
                    icon = Lucide.SlidersHorizontal,
                    title = "Accessibility Service",
                    subtitle = "Required for Back cancel, close app, and screen navigation",
                    ctaLabel = "Enable",
                    onClick = actions::onOpenAccessibilitySettings
                )
            } else if (state.accessibility == AccessibilityReadiness.WAITING_FOR_ANDROID) {
                first = false
                SettingsSetupRow(
                    icon = Lucide.SlidersHorizontal,
                    title = "Accessibility Service (Waiting for Android)",
                    subtitle = "Android paused the service after an update — toggle TV Voice off & back on",
                    ctaLabel = "Open",
                    onClick = actions::onOpenAccessibilitySettings
                )
            }
            if (!state.micGranted) {
                if (!first) HorizontalSeparator()
                first = false
                SettingsSetupRow(
                    icon = Lucide.Mic,
                    title = "Microphone Permission",
                    subtitle = "Required for hands-free \"Hey TV\" wake and voice commands",
                    ctaLabel = "Grant",
                    onClick = actions::onRequestMicPermission
                )
            }
            if (!state.assistantActive && state.canOpenVoiceSettings) {
                if (!first) HorizontalSeparator()
                SettingsSetupRow(
                    icon = Lucide.Bot,
                    title = "Default Digital Assistant",
                    subtitle = "Bind TV Voice as your Android TV VoiceInteractionService",
                    ctaLabel = "Enable",
                    onClick = actions::onOpenDefaultAssistantSettings
                )
            }
        }
    }

    val anyHealthy =
        state.accessibility != AccessibilityReadiness.DISABLED || state.assistantActive || state.micGranted
    if (anyHealthy) {
        SettingsSection(title = "System Status") {
            var first = true
            if (state.accessibility == AccessibilityReadiness.ACTIVE) {
                first = false
                SettingsVerifiedStatusRow(Lucide.SlidersHorizontal, "Accessibility Service", "Active")
            } else if (state.accessibility == AccessibilityReadiness.WAITING_FOR_ANDROID) {
                first = false
                SettingsDiagnosticRow(Lucide.SlidersHorizontal, "Accessibility Service", "Waiting for Android")
            }
            if (state.assistantActive) {
                if (!first) HorizontalSeparator()
                first = false
                SettingsVerifiedStatusRow(Lucide.Bot, "Default Digital Assistant", "Active")
            }
            if (state.micGranted) {
                if (!first) HorizontalSeparator()
                SettingsVerifiedStatusRow(Lucide.Mic, "Microphone Permission", "Granted")
            }
        }
    }

    val activePipeline = when (val b = state.settings.backend) {
        is VoiceBackendConfig.LanRelay -> {
            val cfg = state.hostConfig
            if (cfg != null) {
                "LAN · ${cfg.asrModel} (${cfg.asrDevice}) → ${cfg.orchestrator}"
            } else {
                "LAN Host"
            }
        }

        is VoiceBackendConfig.Standalone -> {
            val asr = if (b.asrProviderId == AsrProviderCatalog.VOSK_LOCAL) {
                "Local Vosk"
            } else {
                AsrProviderCatalog.byId(b.asrProviderId).displayName
            }
            val llm = LlmProviderCatalog.byId(b.llmProviderId).displayName
            "Standalone · $asr → $llm"
        }
    }

    SettingsSection(title = "Device Information") {
        SettingsDiagnosticRow(Lucide.Network, "This TV’s LAN IP", state.tvIp)
        HorizontalSeparator()
        SettingsDiagnosticRow(Lucide.AudioLines, "Local Wake Engine", state.wakeEngine)
        HorizontalSeparator()
        SettingsDiagnosticRow(Lucide.Server, "Active Voice Pipeline", activePipeline)
    }

    SettingsSection(title = "Actions") {
        SettingsCommandRow(
            icon = Lucide.Laptop,
            title = "Pair a Host Computer",
            subtitle = "Show LAN pairing steps for Linux, macOS, Windows, or Pi",
            trailingIcon = Lucide.ChevronRight,
            onClick = actions::onShowPairingGuide
        )
        HorizontalSeparator()
        SettingsCommandRow(
            icon = Lucide.RotateCw,
            title = "Restart Wake Listener",
            subtitle = "Reload on-device \"Hey TV\" audio pipeline",
            onClick = actions::onRestartWakeListener
        )
        HorizontalSeparator()
        SettingsCommandRow(
            icon = Lucide.Settings2,
            title = "Accessibility Settings",
            subtitle = "Open Android TV system accessibility services",
            trailingIcon = Lucide.ArrowUpRight,
            onClick = actions::onOpenAccessibilitySettings
        )
        HorizontalSeparator()
        SettingsCommandRow(
            icon = Lucide.Shield,
            title = "App Permissions & Info",
            subtitle = "Manage microphone, storage, and Android TV system settings",
            trailingIcon = Lucide.ArrowUpRight,
            onClick = actions::onOpenAppDetailsSettings
        )
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title.uppercase(),
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.8.sp,
            color = Theme[colors][mutedColor],
            modifier = Modifier.padding(horizontal = 4.dp)
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(Theme[shapes][largeShape])
                .background(Theme[colors][panelColor])
                .border(1.dp, Theme[colors][borderColor], Theme[shapes][largeShape])
        ) {
            content()
        }
    }
}

@Composable
private fun SettingsValueRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    value: String,
    monoValue: Boolean = false,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val rowShape = Theme[shapes][mediumShape]
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 3.dp)
            .clip(rowShape)
            .background(if (focused) FocusCardBg else Theme[colors][panelColor])
            .then(
                if (focused) Modifier.border(2.dp, FocusRingBright, rowShape) else Modifier
            )
    ) {
        Button(
            onClick = onClick,
            style = if (focused) ButtonStyle.Secondary else ButtonStyle.Outlined,
            shape = rowShape,
            borderWidth = 0.dp,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused }
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = if (focused) FocusRingBright else Theme[colors][onPanelColor]
            )
            Spacer(modifier = Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 15.5.sp,
                    fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (focused) FocusRingBright else Theme[colors][onPanelColor]
                )
                Text(
                    text = subtitle,
                    fontSize = 12.5.sp,
                    color = Theme[colors][mutedColor],
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(14.dp))
            Text(
                text = value,
                fontSize = if (monoValue) 13.sp else 14.sp,
                fontFamily = if (monoValue) FontFamily.Monospace else FontFamily.Default,
                color = if (focused) FocusRingBright else Theme[colors][mutedColor],
                singleLine = true,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 260.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Icon(
                imageVector = Lucide.ChevronRight,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = if (focused) FocusRingBright else Theme[colors][mutedColor]
            )
        }
    }
}

@Composable
private fun SettingsCommandRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    loading: Boolean = false,
    badgeText: String? = null,
    badgeOk: Boolean = true,
    trailingIcon: ImageVector? = null,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val rowShape = Theme[shapes][mediumShape]
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 3.dp)
            .clip(rowShape)
            .background(if (focused) FocusCardBg else Theme[colors][panelColor])
            .then(
                if (focused) Modifier.border(2.dp, FocusRingBright, rowShape) else Modifier
            )
    ) {
        Button(
            onClick = onClick,
            style = if (focused) ButtonStyle.Secondary else ButtonStyle.Outlined,
            shape = rowShape,
            borderWidth = 0.dp,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused }
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = if (focused) FocusRingBright else Theme[colors][onPanelColor]
            )
            Spacer(modifier = Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 15.5.sp,
                    fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (focused) FocusRingBright else Theme[colors][onPanelColor]
                )
                Text(
                    text = subtitle,
                    fontSize = 12.5.sp,
                    color = Theme[colors][mutedColor],
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (loading) {
                    Spacer(modifier = Modifier.height(8.dp))
                    IndeterminateProgressIndicator(modifier = Modifier.fillMaxWidth(0.5f))
                }
            }
            if (badgeText != null) {
                Spacer(modifier = Modifier.width(12.dp))
                StatusPill(
                    label = badgeText,
                    bg = if (badgeOk) AccentEmeraldBg else AccentAmberBg,
                    fg = if (badgeOk) AccentEmeraldFg else AccentAmberFg
                )
            }
            if (trailingIcon != null) {
                Spacer(modifier = Modifier.width(10.dp))
                Icon(
                    imageVector = trailingIcon,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (focused) FocusRingBright else Theme[colors][mutedColor]
                )
            }
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val rowShape = Theme[shapes][mediumShape]
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 3.dp)
            .clip(rowShape)
            .background(if (focused) FocusCardBg else Theme[colors][panelColor])
            .then(
                if (focused) Modifier.border(2.dp, FocusRingBright, rowShape) else Modifier
            )
    ) {
        Button(
            onClick = { onCheckedChange(!checked) },
            style = if (focused) ButtonStyle.Secondary else ButtonStyle.Outlined,
            shape = rowShape,
            borderWidth = 0.dp,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused }
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = if (focused) FocusRingBright else Theme[colors][onPanelColor]
            )
            Spacer(modifier = Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 15.5.sp,
                    fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (focused) FocusRingBright else Theme[colors][onPanelColor]
                )
                Text(
                    text = subtitle,
                    fontSize = 12.5.sp,
                    color = Theme[colors][mutedColor]
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = if (checked) "On" else "Off",
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (checked) AccentEmeraldFg else Theme[colors][mutedColor]
            )
            Spacer(modifier = Modifier.width(10.dp))
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                accessibilityLabel = title
            )
        }
    }
}

@Composable
private fun SettingsSetupRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    ctaLabel: String,
    onClick: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 14.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = AccentAmberFg
        )
        Spacer(modifier = Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 15.5.sp,
                fontWeight = FontWeight.Medium,
                color = Theme[colors][onPanelColor]
            )
            Text(
                text = subtitle,
                fontSize = 12.5.sp,
                color = Theme[colors][mutedColor]
            )
        }
        Spacer(modifier = Modifier.width(14.dp))
        Button(
            onClick = onClick,
            style = ButtonStyle.Primary,
            buttonSize = ButtonSize.Small
        ) {
            Text(ctaLabel, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
            Spacer(modifier = Modifier.width(6.dp))
            Icon(Lucide.ArrowRight, contentDescription = null, modifier = Modifier.size(15.dp))
        }
    }
}

@Composable
private fun SettingsVerifiedStatusRow(icon: ImageVector, title: String, badgeLabel: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 13.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(19.dp),
            tint = Theme[colors][mutedColor]
        )
        Spacer(modifier = Modifier.width(16.dp))
        Text(
            text = title,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = Theme[colors][onPanelColor],
            modifier = Modifier.weight(1f)
        )
        StatusPill(
            label = badgeLabel,
            bg = AccentEmeraldBg,
            fg = AccentEmeraldFg,
            icon = Lucide.Check
        )
    }
}

@Composable
private fun SettingsDiagnosticRow(icon: ImageVector, title: String, value: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 13.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(19.dp),
            tint = Theme[colors][mutedColor]
        )
        Spacer(modifier = Modifier.width(16.dp))
        Text(
            text = title,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = Theme[colors][mutedColor],
            singleLine = true
        )
        Spacer(modifier = Modifier.width(20.dp))
        Text(
            text = value,
            fontSize = 13.5.sp,
            fontFamily = FontFamily.Monospace,
            color = Theme[colors][onPanelColor],
            singleLine = true,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
            textAlign = androidx.compose.ui.text.style.TextAlign.End
        )
    }
}

@Composable
private fun StatusPill(label: String, bg: Color, fg: Color, icon: ImageVector? = null) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .padding(horizontal = 12.dp, vertical = 5.dp)
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = fg
            )
        }
        Text(
            text = label,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = fg
        )
    }
}

@Composable
private fun SettingsDialogHost(
    dialog: SettingsDialogState?,
    onCheckDeviceLogin: (String, HostAuthState) -> Unit,
    onDismiss: () -> Unit
) {
    when (dialog) {
        null -> Unit

        is SettingsDialogState.Picker -> {
            AlertDialog(
                visible = true,
                onDismissRequest = onDismiss,
                modifier = Modifier.widthIn(min = 460.dp, max = 640.dp),
                paneTitle = dialog.title
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = dialog.title,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Theme[colors][onPanelColor]
                        )
                        if (dialog.subtitle.isNotBlank()) {
                            Text(
                                text = dialog.subtitle,
                                fontSize = 13.5.sp,
                                color = Theme[colors][mutedColor]
                            )
                        }
                    }

                    HorizontalSeparator()

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        RadioGroup(
                            value = dialog.selectedId,
                            onValueChange = { pickedId ->
                                val picked = dialog.options.firstOrNull { it.id == pickedId }
                                if (picked != null) {
                                    onDismiss()
                                    dialog.onSelect(picked)
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                dialog.options.forEach { opt ->
                                    Radio(
                                        value = opt.id,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                            modifier = Modifier
                                                .weight(1f)
                                                .padding(vertical = 4.dp)
                                        ) {
                                            if (opt.icon != null) {
                                                Icon(
                                                    imageVector = opt.icon,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp),
                                                    tint = Theme[colors][onPanelColor]
                                                )
                                            }
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = opt.title,
                                                    fontSize = 15.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = Theme[colors][onPanelColor]
                                                )
                                                if (opt.subtitle.isNotBlank()) {
                                                    Text(
                                                        text = opt.subtitle,
                                                        fontSize = 12.5.sp,
                                                        color = Theme[colors][mutedColor]
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        Button(
                            onClick = onDismiss,
                            style = ButtonStyle.Secondary
                        ) {
                            Text("Cancel")
                        }
                    }
                }
            }
        }

        is SettingsDialogState.TextInput -> {
            val fieldState = rememberTextFieldState(initialText = dialog.initial)
            val maskOutput = remember {
                OutputTransformation {
                    if (length > 0) replace(0, length, "•".repeat(length))
                }
            }
            AlertDialog(
                visible = true,
                onDismissRequest = onDismiss,
                modifier = Modifier.widthIn(min = 460.dp, max = 600.dp),
                paneTitle = dialog.title
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(
                        text = dialog.title,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Theme[colors][onPanelColor]
                    )
                    if (dialog.subtitle.isNotBlank()) {
                        Text(
                            text = dialog.subtitle,
                            fontSize = 13.5.sp,
                            color = Theme[colors][mutedColor]
                        )
                    }
                    TextField(
                        state = fieldState,
                        modifier = Modifier.fillMaxWidth(),
                        accessibilityLabel = dialog.title,
                        placeholder = { Text(dialog.hint) },
                        lineLimits = TextFieldLineLimits.SingleLine,
                        outputTransformation = if (dialog.secret) maskOutput else null
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)
                    ) {
                        Button(onClick = onDismiss, style = ButtonStyle.Secondary) {
                            Text("Cancel")
                        }
                        Button(
                            onClick = {
                                val value = fieldState.text.toString()
                                onDismiss()
                                dialog.onConfirm(value)
                            },
                            style = ButtonStyle.Primary
                        ) {
                            Text(dialog.confirmLabel)
                        }
                    }
                }
            }
        }

        is SettingsDialogState.DeviceLogin -> {
            val auth = dialog.auth
            AlertDialog(
                visible = true,
                onDismissRequest = onDismiss,
                modifier = Modifier.widthIn(min = 460.dp, max = 620.dp),
                paneTitle = "${dialog.displayName} Sign-In"
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(
                        text = "${dialog.displayName} Sign-In",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Theme[colors][onPanelColor]
                    )
                    if (auth.signedIn) {
                        Text(
                            text = "${dialog.displayName} (${auth.profile}) is signed in and ready.",
                            fontSize = 14.sp,
                            color = AccentEmeraldFg
                        )
                    } else {
                        if (auth.verificationUrl.isNotEmpty()) {
                            Text(
                                text = "Open on your phone or laptop:",
                                fontSize = 13.sp,
                                color = Theme[colors][mutedColor]
                            )
                            Text(
                                text = auth.verificationUrl,
                                fontSize = 14.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Theme[colors][onPanelColor]
                            )
                        }
                        if (auth.userCode.isNotEmpty()) {
                            Text(
                                text = "Enter code:",
                                fontSize = 13.sp,
                                color = Theme[colors][mutedColor]
                            )
                            Text(
                                text = auth.userCode,
                                fontSize = 22.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                color = Theme[colors][onPanelColor]
                            )
                        }
                        if (auth.verificationUrl.isEmpty() && auth.userCode.isEmpty()) {
                            Text(
                                text = auth.detail.ifBlank {
                                    "If this CLI does not support headless device-code login, choose Enter API Key / Token instead."
                                },
                                fontSize = 13.5.sp,
                                color = Theme[colors][mutedColor]
                            )
                        }
                        if (dialog.checking) {
                            IndeterminateProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)
                    ) {
                        Button(onClick = onDismiss, style = ButtonStyle.Secondary) {
                            Text("Close")
                        }
                        if (!auth.signedIn) {
                            Button(
                                onClick = { onCheckDeviceLogin(dialog.displayName, auth) },
                                style = ButtonStyle.Primary,
                                enabled = !dialog.checking
                            ) {
                                Text("Check Status")
                            }
                        }
                    }
                }
            }
        }

        is SettingsDialogState.Info -> {
            AlertDialog(
                visible = true,
                onDismissRequest = onDismiss,
                modifier = Modifier.widthIn(min = 440.dp, max = 620.dp),
                paneTitle = dialog.title
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(
                        text = dialog.title,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Theme[colors][onPanelColor]
                    )
                    Text(
                        text = dialog.message,
                        fontSize = 13.5.sp,
                        fontFamily = if (dialog.monospace) FontFamily.Monospace else FontFamily.Default,
                        color = Theme[colors][mutedColor]
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        Button(onClick = onDismiss, style = ButtonStyle.Primary) {
                            Text("Close")
                        }
                    }
                }
            }
        }

        is SettingsDialogState.Calibration -> {
            AlertDialog(
                visible = true,
                onDismissRequest = { if (!dialog.running) onDismiss() },
                modifier = Modifier.widthIn(min = 500.dp, max = 680.dp),
                paneTitle = dialog.title
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = dialog.title,
                            fontSize = 19.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Theme[colors][onPanelColor],
                            modifier = Modifier.weight(1f)
                        )
                        if (dialog.statusBadge.isNotBlank()) {
                            Spacer(Modifier.width(12.dp))
                            val ok = !dialog.running || dialog.voiceDetected
                            StatusPill(
                                label = dialog.statusBadge,
                                bg = if (ok) AccentEmeraldBg else AccentAmberBg,
                                fg = if (ok) AccentEmeraldFg else AccentAmberFg
                            )
                        }
                    }
                    Text(
                        text = dialog.detail,
                        fontSize = 14.sp,
                        color = if (dialog.running) Theme[colors][onPanelColor] else AccentEmeraldFg
                    )
                    if (dialog.running) {
                        dialog.micLevelFraction?.let { level ->
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = "LIVE MICROPHONE LEVEL",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Theme[colors][mutedColor]
                                    )
                                    Text(
                                        text = if (dialog.voiceDetected) "Voice heard" else "Waiting for speech…",
                                        fontSize = 11.5.sp,
                                        color = if (dialog.voiceDetected) AccentEmeraldFg else AccentAmberFg
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(14.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(Theme[colors][backgroundColor])
                                        .border(1.dp, Theme[colors][borderColor], RoundedCornerShape(999.dp))
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth(level.coerceIn(0.03f, 1.0f))
                                            .height(14.dp)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(if (dialog.voiceDetected) AccentEmeraldFg else AccentAmberFg)
                                    )
                                }
                            }
                        }
                        if (dialog.progressFraction > 0f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Theme[colors][backgroundColor])
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(dialog.progressFraction.coerceIn(0.03f, 1.0f))
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(Theme[colors][onPanelColor])
                                )
                            }
                        } else {
                            IndeterminateProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                    if (dialog.results.isNotEmpty()) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(Theme[shapes][mediumShape])
                                .background(Theme[colors][backgroundColor])
                                .border(1.dp, Theme[colors][borderColor], Theme[shapes][mediumShape])
                                .padding(14.dp)
                        ) {
                            dialog.results.forEach { line ->
                                Text(
                                    text = line,
                                    fontSize = 13.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = Theme[colors][onPanelColor]
                                )
                            }
                        }
                    }
                    if (!dialog.running) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            Button(onClick = onDismiss, style = ButtonStyle.Primary) {
                                Text("Done")
                            }
                        }
                    }
                }
            }
        }
    }
}
