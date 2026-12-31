package local.tvvoice

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * 10-foot Android TV Settings UI using Geist / Geist Mono typography, Lucide VectorDrawable icons,
 * and a clear 4-state visual grammar:
 * - Focusable ivory cards: interactive editable settings & explicit actions only
 * - Amber CTA pills: setup items needing attention
 * - Tinted emerald check pills (non-focusable): healthy verified system statuses
 * - Plain Geist Mono readouts (non-focusable): diagnostic device telemetry
 */
class SettingsActivity : Activity() {
    private enum class Category(val title: String, val caption: String, val icon: String) {
        BACKEND("AI & Host", "Run Standalone on TV or connect a LAN host", "server"),
        PRIVACY("Privacy & Wake", "Local wake detection and screen-sharing gates", "shield_check"),
        STATUS("Bringup & Status", "System readiness, device info, and quick actions", "activity")
    }

    private enum class AccessibilityReadiness { DISABLED, WAITING_FOR_ANDROID, ACTIVE }

    private enum class TrailingIcon { NONE, CHEVRON, EXTERNAL }

    private data class RailViews(val root: View, val icon: ImageView, val label: TextView)

    private lateinit var store: VoiceSettingsStore
    private lateinit var detailScroll: ScrollView
    private lateinit var detailContainer: LinearLayout
    private lateinit var headerTitle: TextView
    private lateinit var headerSubtitle: TextView
    private lateinit var healthPillDot: TvStatusDotView
    private lateinit var healthPillText: TextView

    private val netExecutor = Executors.newSingleThreadExecutor()
    private var selectedCategory: Category = Category.BACKEND
    private var hostCheckMessage: String = "Not tested yet"
    private var hostCheckOk: Boolean? = null
    private var hostCheckGen: Long = 0L
    private var hostConfig: HostConfigState? = null
    private var hostConfigError: String? = null
    private var hostConfigGen: Long = 0L
    private var llmCheckMessage: String = "Not tested yet"
    private var llmCheckOk: Boolean? = null
    private var llmCheckGen: Long = 0L
    private val railItems = HashMap<Category, RailViews>()
    private val accessibilityObserver: () -> Unit = { refreshReadiness() }
    private val accessibilitySettingsObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            refreshReadiness()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TvFonts.init(this)
        store = VoiceSettingsStore(this)
        setContentView(buildRootLayout())
        renderCategory(Category.BACKEND, focusDetail = false)
        railItems[Category.BACKEND]?.root?.requestFocus()
        if (store.load().backend is VoiceBackendConfig.LanRelay) {
            refreshHostConfig(focusAfter = false)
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
        refreshReadiness()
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

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            val focused = currentFocus
            if (focused != null && isDescendantOf(focused, detailContainer)) {
                railItems[selectedCategory]?.root?.requestFocus()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) refreshReadiness()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshReadiness(focusDetail = true)
    }

    private fun buildRootLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(TvDesignTokens.BG_CANVAS)
            clipChildren = false
            clipToPadding = false
        }

        // Left navigation rail
        val railColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(TvDesignTokens.BG_RAIL)
            setPadding(dp(40), dp(34), dp(22), dp(28))
            clipChildren = false
            clipToPadding = false
        }

        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, 0, dp(28))
        }
        val logoRes = resources.getIdentifier("ic_launcher", "drawable", packageName)
        if (logoRes != 0) {
            val logo = ImageView(this).apply {
                setImageResource(logoRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(12) }
            }
            brandRow.addView(logo)
        }
        val brandTextCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        brandTextCol.addView(
            TextView(this).apply {
                text = "TV Voice"
                textSize = 20f
                setTextColor(TvDesignTokens.TEXT_PRIMARY)
                typeface = TvFonts.BOLD
            }
        )
        brandTextCol.addView(
            TextView(this).apply {
                text = "Privacy TV Harness"
                textSize = 12f
                setTextColor(TvDesignTokens.TEXT_MUTED)
                typeface = TvFonts.REGULAR
            }
        )
        brandRow.addView(brandTextCol)
        railColumn.addView(brandRow)

        for (cat in Category.entries) {
            val item = buildRailItem(cat)
            railItems[cat] = item
            railColumn.addView(item.root)
        }

        // Compact live readiness badge at bottom of rail
        railColumn.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        val statusFooter = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(TvDesignTokens.BG_GROUP)
                setStroke(dp(1).coerceAtLeast(1), TvDesignTokens.BORDER_HAIRLINE)
            }
        }
        healthPillDot = TvStatusDotView(this, TvDesignTokens.STATUS_OK).apply {
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(10) }
        }
        healthPillText = TextView(this).apply {
            textSize = 12.5f
            setTextColor(TvDesignTokens.TEXT_SECONDARY)
            typeface = TvFonts.MEDIUM
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        statusFooter.addView(healthPillDot)
        statusFooter.addView(healthPillText)
        railColumn.addView(statusFooter)
        updateHealthSummary()

        root.addView(railColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.28f))

        val railDivider = View(this).apply {
            setBackgroundColor(TvDesignTokens.BORDER_HAIRLINE)
            layoutParams = LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), ViewGroup.LayoutParams.MATCH_PARENT)
        }
        root.addView(railDivider)

        // Right detail pane (clean, zero remote-specific footnote clutter)
        val rightColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(34), dp(32), dp(42), dp(28))
        }
        headerTitle = TextView(this).apply {
            textSize = 26f
            setTextColor(TvDesignTokens.TEXT_PRIMARY)
            typeface = TvFonts.BOLD
            setPadding(dp(12), 0, 0, 0)
        }
        headerSubtitle = TextView(this).apply {
            textSize = 14f
            setTextColor(TvDesignTokens.TEXT_SECONDARY)
            typeface = TvFonts.REGULAR
            setPadding(dp(12), dp(4), 0, dp(12))
        }
        rightColumn.addView(headerTitle)
        rightColumn.addView(headerSubtitle)

        detailContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(20))
        }
        detailScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = false
            addView(detailContainer)
        }
        rightColumn.addView(detailScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        root.addView(rightColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.72f))
        return root
    }

    private fun buildRailItem(category: Category): RailViews {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val icon = TvIcons.create(this, category.icon, 18, TvDesignTokens.ICON_PASSIVE).apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(12)
        }
        val title = TextView(this).apply {
            text = category.title
            textSize = 15.5f
            setTextColor(TvDesignTokens.TEXT_PRIMARY)
            typeface = TvFonts.MEDIUM
        }
        row.addView(icon)
        row.addView(title)
        val views = RailViews(row, icon, title)
        row.setOnFocusChangeListener { _, hasFocus ->
            styleRailItem(views, hasFocus, selectedCategory == category)
            if (hasFocus && selectedCategory != category) {
                renderCategory(category, focusDetail = false)
            }
        }
        row.setOnClickListener { renderCategory(category, focusDetail = true) }
        styleRailItem(views, focused = false, selected = selectedCategory == category)
        return views
    }

    private fun styleRailItem(views: RailViews, focused: Boolean, selected: Boolean) {
        val view = views.root
        view.background = if (focused) {
            TvDesignTokens.makeFocusedDrawable(dp(11).toFloat(), dp(1).coerceAtLeast(1))
        } else {
            GradientDrawable().apply {
                cornerRadius = dp(11).toFloat()
                setColor(if (selected) TvDesignTokens.BG_RAIL_SELECTED else 0x00000000)
                if (selected) setStroke(dp(1).coerceAtLeast(1), TvDesignTokens.BORDER_RAIL_ACTIVE)
            }
        }
        view.elevation = if (focused) dp(8).toFloat() else 0f
        val ink = when {
            focused -> TvDesignTokens.FOCUS_INK_PRIMARY
            selected -> TvDesignTokens.ACCENT
            else -> TvDesignTokens.TEXT_PRIMARY
        }
        val iconInk = when {
            focused -> TvDesignTokens.FOCUS_INK_PRIMARY
            selected -> TvDesignTokens.ACCENT
            else -> TvDesignTokens.ICON_PASSIVE
        }
        views.label.setTextColor(ink)
        views.label.typeface = if (focused || selected) TvFonts.SEMIBOLD else TvFonts.MEDIUM
        TvIcons.tint(views.icon, iconInk)
        val scale = if (focused) 1.02f else 1.0f
        view.animate()
            .scaleX(scale)
            .scaleY(scale)
            .setDuration(TvDesignTokens.MOTION_MS)
            .setInterpolator(TvDesignTokens.EASE_OUT_EXPO)
            .start()
    }

    private fun refreshReadiness(focusDetail: Boolean = false) {
        if (selectedCategory == Category.STATUS) {
            renderCategory(Category.STATUS, focusDetail)
        } else {
            updateHealthSummary()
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

    private fun updateHealthSummary(
        accessibility: AccessibilityReadiness = accessibilityReadiness(),
        mic: Boolean = microphoneGranted()
    ) {
        val ready = mic && accessibility == AccessibilityReadiness.ACTIVE
        healthPillDot.dotColor = if (ready) TvDesignTokens.STATUS_OK else TvDesignTokens.STATUS_WARN
        healthPillText.text = when {
            ready -> "TV harness ready"
            accessibility == AccessibilityReadiness.DISABLED -> "Enable Accessibility"
            accessibility == AccessibilityReadiness.WAITING_FOR_ANDROID -> "Accessibility pending"
            else -> "Grant Mic permission"
        }
    }

    private fun renderCategory(category: Category, focusDetail: Boolean, focusRowIndex: Int? = null) {
        val categoryChanged = category != selectedCategory
        val preservedIndex = if (focusDetail && focusRowIndex == null && !categoryChanged) {
            findFocusedRowIndex()
        } else {
            focusRowIndex
        }
        selectedCategory = category
        headerTitle.text = category.title
        headerSubtitle.text = category.caption
        for ((cat, views) in railItems) {
            styleRailItem(views, views.root.hasFocus(), cat == category)
        }
        detailContainer.removeAllViews()
        val accessibility = accessibilityReadiness()
        val microphoneGranted = microphoneGranted()
        updateHealthSummary(accessibility, microphoneGranted)
        when (category) {
            Category.BACKEND -> renderBackendPane()
            Category.PRIVACY -> renderPrivacyPane()
            Category.STATUS -> renderStatusPane(accessibility, microphoneGranted)
        }
        if (categoryChanged) {
            detailScroll.scrollTo(0, 0)
        }
        if (focusDetail) {
            val rows = collectFocusableRows(detailContainer)
            if (preservedIndex != null && preservedIndex in rows.indices) {
                rows[preservedIndex].requestFocus()
                return
            }
            val first = if (detailContainer.childCount > 0) detailContainer.getChildAt(0) else null
            if (first is TvSegmentedControl) {
                first.focusSelectedSegment(store.load().backend is VoiceBackendConfig.Standalone)
            } else if (rows.isNotEmpty()) {
                rows[0].requestFocus()
            } else {
                railItems[selectedCategory]?.root?.requestFocus()
            }
        }
    }

    private fun findFocusedRowIndex(): Int? {
        val focused = currentFocus ?: return null
        if (!isDescendantOf(focused, detailContainer)) return null
        val rows = collectFocusableRows(detailContainer)
        val idx = rows.indexOfFirst { it === focused }
        return if (idx >= 0) idx else null
    }

    private fun collectFocusableRows(container: ViewGroup): List<View> {
        val out = ArrayList<View>()
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            if (child.isFocusable && child.visibility == View.VISIBLE) {
                out.add(child)
            } else if (child is ViewGroup) {
                out.addAll(collectFocusableRows(child))
            }
        }
        return out
    }

    private fun renderBackendPane() {
        val settings = store.load()
        val isStandalone = settings.backend is VoiceBackendConfig.Standalone

        val segmented = TvSegmentedControl(
            context = this,
            leftLabel = "Local LAN Host",
            rightLabel = "Standalone On-TV",
            isRightSelected = isStandalone
        ) { pickStandalone ->
            if (pickStandalone != isStandalone) {
                store.saveBackendMode(pickStandalone)
                renderCategory(Category.BACKEND, focusDetail = true, focusRowIndex = if (pickStandalone) 1 else 0)
            }
        }
        detailContainer.addView(
            segmented,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        )

        if (!isStandalone) {
            val relay = settings.backend as VoiceBackendConfig.LanRelay
            detailContainer.addView(
                TvSectionGroup.makeHeader(this, "Host Connection (Docker · Linux · macOS · Windows · Pi)")
            )
            val connGroup = TvSectionGroup(this)
            connGroup.addGroupedRow(
                makeEditableRow(
                    iconName = "globe",
                    title = "Host Server URL",
                    subtitle = "LAN relay endpoint",
                    value = relay.endpoint.ifBlank { "Not set" },
                    monoValue = true
                ) {
                    showTextDialog(
                        title = "Host Server URL",
                        initial = relay.endpoint,
                        hint = "https://192.168.1.10:8766",
                        secret = false
                    ) { value ->
                        store.saveRelayEndpoint(normalizeHostEndpoint(value))
                        hostCheckGen++
                        hostCheckOk = null
                        hostConfig = null
                        hostConfigError = null
                        hostCheckMessage = "Endpoint updated — press to verify"
                        renderCategory(Category.BACKEND, focusDetail = true)
                        refreshHostConfig(focusAfter = false)
                    }
                }
            )
            connGroup.addGroupedRow(
                makeEditableRow(
                    iconName = "key_round",
                    title = "Pair With Host",
                    subtitle = if (store.hasRelayToken()) {
                        "Paired (encrypted in Keystore) · press to re-pair with 6-char code"
                    } else {
                        "Enter the 6-character pairing code shown when your host starts"
                    },
                    value = if (store.hasRelayToken()) "Paired" else "Not paired",
                    monoValue = false
                ) {
                    showHostPairingDialog()
                }
            )
            connGroup.addGroupedRow(
                makeCommandRow(
                    iconName = "activity",
                    title = "Test Host Connection",
                    subtitle = hostCheckMessage,
                    trailingIcon = TrailingIcon.NONE,
                    badgeText = when (hostCheckOk) {
                        true -> "Connected"
                        false -> "Failed"
                        null -> null
                    },
                    badgeOk = hostCheckOk == true
                ) {
                    testRelayHealth()
                }
            )
            detailContainer.addView(connGroup)

            renderHostAgentSection()
        } else {
            val standalone = settings.backend
            val asrSpec = AsrProviderCatalog.byId(standalone.asrProviderId)
            val llmSpec = LlmProviderCatalog.byId(standalone.llmProviderId)

            detailContainer.addView(TvSectionGroup.makeHeader(this, "Speech Recognition (Voice → Text)"))
            val asrGroup = TvSectionGroup(this)
            asrGroup.addGroupedRow(
                makeEditableRow(
                    iconName = "mic",
                    title = "Transcription Engine",
                    subtitle = asrSpec.subtitle,
                    value = asrSpec.displayName,
                    monoValue = false
                ) {
                    TvPickerDialog.show(
                        context = this,
                        title = "Transcription Engine",
                        subtitle = "Choose how spoken commands are converted to text",
                        options = AsrProviderCatalog.PROVIDERS.map { spec ->
                            TvPickerOption(
                                id = spec.id,
                                title = spec.displayName,
                                subtitle = spec.subtitle,
                                iconName = if (spec.id == AsrProviderCatalog.VOSK_LOCAL) "mic" else "audio_lines"
                            )
                        },
                        selectedId = asrSpec.id
                    ) { picked ->
                        store.saveAsrProvider(picked.id)
                        renderCategory(Category.BACKEND, focusDetail = true)
                    }
                }
            )
            if (asrSpec.id != AsrProviderCatalog.VOSK_LOCAL) {
                asrGroup.addGroupedRow(
                    makeEditableRow(
                        iconName = "audio_lines",
                        title = "Transcription Model",
                        subtitle = "Any Whisper or provider speech model ID",
                        value = standalone.asrModel,
                        monoValue = true
                    ) {
                        showTextDialog(
                            title = "Transcription Model",
                            initial = standalone.asrModel,
                            hint = asrSpec.defaultModel,
                            secret = false
                        ) { value ->
                            if (value.isNotBlank()) store.saveAsrModel(value)
                            renderCategory(Category.BACKEND, focusDetail = true)
                        }
                    }
                )
                asrGroup.addGroupedRow(
                    makeEditableRow(
                        iconName = "globe",
                        title = "Transcription Endpoint",
                        subtitle = "Speaches, whisper.cpp, or cloud STT URL",
                        value = standalone.asrEndpoint.ifBlank { asrSpec.defaultEndpoint },
                        monoValue = true
                    ) {
                        showTextDialog(
                            title = "Transcription Endpoint",
                            initial = standalone.asrEndpoint,
                            hint = asrSpec.defaultEndpoint,
                            secret = false
                        ) { value ->
                            store.saveAsrEndpoint(value)
                            renderCategory(Category.BACKEND, focusDetail = true)
                        }
                    }
                )
                if (asrSpec.requiresApiKey) {
                    asrGroup.addGroupedRow(
                        makeEditableRow(
                            iconName = "key_round",
                            title = "Audio API Key",
                            subtitle = "Optional · reuses LLM API Key when left blank",
                            value = if (store.hasAsrApiKey()) SecretStore.MASKED_PLACEHOLDER else "Uses LLM key",
                            monoValue = false
                        ) {
                            showTextDialog(
                                title = "${asrSpec.displayName} API Key",
                                initial = "",
                                hint = "Leave blank to reuse LLM API key",
                                secret = true
                            ) { value ->
                                store.saveAsrApiKey(value)
                                renderCategory(Category.BACKEND, focusDetail = true)
                            }
                        }
                    )
                }
            }
            detailContainer.addView(asrGroup)

            detailContainer.addView(TvSectionGroup.makeHeader(this, "On-TV Agent Harness (BYOK LLM)"))
            val llmGroup = TvSectionGroup(this)
            llmGroup.addGroupedRow(
                makeEditableRow(
                    iconName = "sparkles",
                    title = "Model Provider",
                    subtitle = "Choose any BYOK cloud provider or local Ollama endpoint",
                    value = llmSpec.displayName,
                    monoValue = false
                ) {
                    TvPickerDialog.show(
                        context = this,
                        title = "Model Provider",
                        subtitle = "Select the LLM powering the on-TV autonomous harness",
                        options = LlmProviderCatalog.PROVIDERS.map { spec ->
                            val visionNote = if (spec.supportsVision) "Vision + Tools" else "Tools"
                            TvPickerOption(
                                id = spec.id,
                                title = spec.displayName,
                                subtitle = "${spec.defaultModel} · $visionNote",
                                iconName = if (spec.requiresApiKey) "sparkles" else "server"
                            )
                        },
                        selectedId = llmSpec.id
                    ) { picked ->
                        store.saveLlmProvider(picked.id)
                        llmCheckGen++
                        llmCheckOk = null
                        llmCheckMessage = "Provider changed — press to verify"
                        renderCategory(Category.BACKEND, focusDetail = true)
                    }
                }
            )
            llmGroup.addGroupedRow(
                makeEditableRow(
                    iconName = "cpu",
                    title = "Model ID",
                    subtitle = "Model powering the on-TV autonomous agent",
                    value = standalone.llmModel,
                    monoValue = true
                ) {
                    showTextDialog(
                        title = "Model ID",
                        initial = standalone.llmModel,
                        hint = llmSpec.defaultModel,
                        secret = false
                    ) { value ->
                        if (value.isNotBlank()) store.saveLlmModel(value)
                        llmCheckGen++
                        llmCheckOk = null
                        llmCheckMessage = "Model updated — press to verify"
                        renderCategory(Category.BACKEND, focusDetail = true)
                    }
                }
            )
            llmGroup.addGroupedRow(
                makeEditableRow(
                    iconName = "key_round",
                    title = "API Key (BYOK)",
                    subtitle = if (llmSpec.requiresApiKey) {
                        "AES-256-GCM encrypted in Android Keystore"
                    } else {
                        "Optional for local Ollama / LM Studio servers"
                    },
                    value = if (store.hasLlmApiKey()) SecretStore.MASKED_PLACEHOLDER else "Not set",
                    monoValue = false
                ) {
                    showTextDialog(
                        title = "${llmSpec.displayName} API Key",
                        initial = "",
                        hint = "Paste API key",
                        secret = true
                    ) { value ->
                        store.saveLlmApiKey(value)
                        llmCheckGen++
                        llmCheckOk = null
                        llmCheckMessage = "API key saved — press to verify"
                        renderCategory(Category.BACKEND, focusDetail = true)
                    }
                }
            )
            llmGroup.addGroupedRow(
                makeEditableRow(
                    iconName = "globe",
                    title = "API Endpoint",
                    subtitle = "Provider URL (or local Ollama / OpenAI-compatible URL)",
                    value = standalone.llmEndpoint.ifBlank { llmSpec.defaultBaseUrl },
                    monoValue = true
                ) {
                    showTextDialog(
                        title = "API Endpoint",
                        initial = standalone.llmEndpoint,
                        hint = llmSpec.defaultBaseUrl,
                        secret = false
                    ) { value ->
                        store.saveLlmEndpoint(value)
                        llmCheckGen++
                        llmCheckOk = null
                        llmCheckMessage = "Endpoint updated — press to verify"
                        renderCategory(Category.BACKEND, focusDetail = true)
                    }
                }
            )
            val stepsLabel = when (standalone.maxAgentSteps) {
                1 -> "1 · Fast Single-Step"
                4 -> "4 · Multi-Step"
                else -> "${standalone.maxAgentSteps} · Deep Agent"
            }
            llmGroup.addGroupedRow(
                makeEditableRow(
                    iconName = "sliders_horizontal",
                    title = "Autonomous Steps",
                    subtitle = "Observe → Act → Verify loop budget per command",
                    value = stepsLabel,
                    monoValue = false
                ) {
                    TvPickerDialog.show(
                        context = this,
                        title = "Autonomous Steps",
                        subtitle = "Maximum Observe → Act → Verify steps per spoken command",
                        options = listOf(
                            TvPickerOption("1", "1 · Fast Single-Step", "Lowest latency · one tool call per command"),
                            TvPickerOption("4", "4 · Multi-Step", "Balanced · launches apps, navigates, and verifies"),
                            TvPickerOption("6", "6 · Deep Agent", "Complex multi-screen goals and retries")
                        ),
                        selectedId = standalone.maxAgentSteps.toString()
                    ) { picked ->
                        store.saveMaxAgentSteps(picked.id.toIntOrNull() ?: VoiceSettingsStore.DEFAULT_AGENT_STEPS)
                        renderCategory(Category.BACKEND, focusDetail = true)
                    }
                }
            )
            detailContainer.addView(llmGroup)

            detailContainer.addView(TvSectionGroup.makeHeader(this, "Verification"))
            val checkGroup = TvSectionGroup(this)
            checkGroup.addGroupedRow(
                makeCommandRow(
                    iconName = "activity",
                    title = "Test Model Connection",
                    subtitle = llmCheckMessage,
                    trailingIcon = TrailingIcon.NONE,
                    badgeText = when (llmCheckOk) {
                        true -> "Connected"
                        false -> "Failed"
                        null -> null
                    },
                    badgeOk = llmCheckOk == true
                ) {
                    testStandaloneProvider()
                }
            )
            detailContainer.addView(checkGroup)
        }
    }

    private fun renderPrivacyPane() {
        val privacy = store.load().privacy

        detailContainer.addView(TvSectionGroup.makeHeader(this, "On-Device Audio & Wake"))
        val wakeGroup = TvSectionGroup(this)
        wakeGroup.addGroupedRow(
            makeToggleRow(
                iconName = "mic",
                title = "Hands-Free \"Hey TV\" Wake",
                subtitle = "100% local wake detection while TV screen is on",
                checked = privacy.handsFreeWake
            ) { enabled ->
                store.savePrivacy(privacy.copy(handsFreeWake = enabled))
                if (enabled) {
                    try {
                        startForegroundService(Intent(this, WakeService::class.java))
                    } catch (_: IllegalStateException) {
                    }
                } else {
                    stopService(Intent(this, WakeService::class.java))
                }
                renderCategory(Category.PRIVACY, focusDetail = true)
            }
        )
        wakeGroup.addGroupedRow(
            makeToggleRow(
                iconName = "volume_2",
                title = "Strict Playback False-Wake Guard",
                subtitle = "Tightens wake confidence while video or music is playing",
                checked = privacy.playbackGuard
            ) { enabled ->
                store.savePrivacy(privacy.copy(playbackGuard = enabled))
                renderCategory(Category.PRIVACY, focusDetail = true)
            }
        )
        detailContainer.addView(wakeGroup)

        detailContainer.addView(TvSectionGroup.makeHeader(this, "Context Sharing Boundaries"))
        val shareGroup = TvSectionGroup(this)
        shareGroup.addGroupedRow(
            makeToggleRow(
                iconName = "layout_grid",
                title = "Share Foreground UI Tree",
                subtitle = "Enables on-screen selection and foreground app detection",
                checked = privacy.shareUiTree
            ) { enabled ->
                store.savePrivacy(privacy.copy(shareUiTree = enabled))
                renderCategory(Category.PRIVACY, focusDetail = true)
            }
        )
        shareGroup.addGroupedRow(
            makeToggleRow(
                iconName = "camera",
                title = "Share Screen Snapshot",
                subtitle = "Sends one scaled frame only for visual screen selection",
                checked = privacy.shareScreenshots
            ) { enabled ->
                store.savePrivacy(privacy.copy(shareScreenshots = enabled))
                renderCategory(Category.PRIVACY, focusDetail = true)
            }
        )
        shareGroup.addGroupedRow(
            makeToggleRow(
                iconName = "video",
                title = "Allow Realtime Video Frames",
                subtitle = "Opt-in multimodal video stream for BYOK realtime SDKs (preview)",
                checked = privacy.shareVideoFrames
            ) { enabled ->
                store.savePrivacy(privacy.copy(shareVideoFrames = enabled))
                renderCategory(Category.PRIVACY, focusDetail = true)
            }
        )
        detailContainer.addView(shareGroup)
    }

    private fun renderStatusPane(accessibility: AccessibilityReadiness, micGranted: Boolean) {
        val assistantActive = isDefaultAssistantActive()
        val voiceInputIntent = Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)
        val canOpenVoiceSettings = packageManager.resolveActivity(voiceInputIntent, 0) != null
        val tvIp = localIpv4Address() ?: "Unavailable"
        val wakeEngine = try {
            if (assets.list("")?.contains(WakeDetectorFactory.MWW_MODEL_ASSET) == true) {
                "microWakeWord · INT8"
            } else {
                "Vosk Local Grammar"
            }
        } catch (_: Exception) {
            "Vosk Local Grammar"
        }

        // B — Promote incomplete setup items to an amber Needs Setup group (actionable)
        val needsSetup =
            (accessibility == AccessibilityReadiness.DISABLED) || (!micGranted) ||
                (!assistantActive && canOpenVoiceSettings)
        if (needsSetup) {
            detailContainer.addView(TvSectionGroup.makeHeader(this, "Needs Setup"))
            val setupGroup = TvSectionGroup(this)
            if (accessibility == AccessibilityReadiness.DISABLED) {
                setupGroup.addGroupedRow(
                    makeSetupRequiredRow(
                        iconName = "sliders_horizontal",
                        title = "Accessibility Service",
                        subtitle = "Required for Back cancel, close app, and screen navigation",
                        ctaLabel = "Enable"
                    ) {
                        openAccessibilitySettings()
                    }
                )
            }
            if (!micGranted) {
                setupGroup.addGroupedRow(
                    makeSetupRequiredRow(
                        iconName = "mic",
                        title = "Microphone Permission",
                        subtitle = "Required for hands-free \"Hey TV\" wake and voice commands",
                        ctaLabel = "Grant"
                    ) {
                        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
                    }
                )
            }
            if (!assistantActive && canOpenVoiceSettings) {
                setupGroup.addGroupedRow(
                    makeSetupRequiredRow(
                        iconName = "bot",
                        title = "Default Digital Assistant",
                        subtitle = "Bind TV Voice as your Android TV VoiceInteractionService",
                        ctaLabel = "Enable"
                    ) {
                        try {
                            startActivity(voiceInputIntent)
                        } catch (_: Exception) {
                        }
                    }
                )
            }
            detailContainer.addView(setupGroup)
        }

        // C — Quiet, non-focusable System Status health report
        val anyHealthy = accessibility != AccessibilityReadiness.DISABLED || assistantActive || micGranted
        if (anyHealthy) {
            detailContainer.addView(TvSectionGroup.makeHeader(this, "System Status"))
            val statusGroup = TvSectionGroup(this)
            if (accessibility == AccessibilityReadiness.ACTIVE) {
                statusGroup.addGroupedRow(
                    makeVerifiedStatusRow("sliders_horizontal", "Accessibility Service", "Active")
                )
            } else if (accessibility == AccessibilityReadiness.WAITING_FOR_ANDROID) {
                statusGroup.addGroupedRow(
                    makeDiagnosticRow("sliders_horizontal", "Accessibility Service", "Waiting for Android")
                )
            }
            if (assistantActive) {
                statusGroup.addGroupedRow(makeVerifiedStatusRow("bot", "Default Digital Assistant", "Active"))
            }
            if (micGranted) {
                statusGroup.addGroupedRow(makeVerifiedStatusRow("mic", "Microphone Permission", "Granted"))
            }
            detailContainer.addView(statusGroup)
        }

        // D — Quiet, non-focusable Device Information telemetry (Geist Mono right-aligned)
        val activePipeline = when (val b = store.load().backend) {
            is VoiceBackendConfig.LanRelay -> {
                val cfg = hostConfig
                if (cfg != null) {
                    "LAN · ${cfg.asrModel} (${cfg.asrDevice}) → ${cfg.orchestrator}"
                } else {
                    "LAN Host"
                }
            }

            is VoiceBackendConfig.Standalone -> {
                val asr = AsrProviderCatalog.byId(b.asrProviderId).displayName
                val llm = LlmProviderCatalog.byId(b.llmProviderId).displayName
                "Standalone · $asr → $llm"
            }
        }
        detailContainer.addView(TvSectionGroup.makeHeader(this, "Device Information"))
        val infoGroup = TvSectionGroup(this)
        infoGroup.addGroupedRow(makeDiagnosticRow("network", "This TV’s LAN IP", tvIp))
        infoGroup.addGroupedRow(makeDiagnosticRow("audio_lines", "Local Wake Engine", wakeEngine))
        infoGroup.addGroupedRow(makeDiagnosticRow("server", "Active Voice Pipeline", activePipeline))
        detailContainer.addView(infoGroup)

        // A — Explicit actionable Commands & Destinations (every focus stop does real work!)
        detailContainer.addView(TvSectionGroup.makeHeader(this, "Actions"))
        val actionsGroup = TvSectionGroup(this)
        actionsGroup.addGroupedRow(
            makeCommandRow(
                iconName = "laptop",
                title = "Pair a Host Computer",
                subtitle = "Show LAN pairing steps for Linux, macOS, Windows, or Pi",
                trailingIcon = TrailingIcon.CHEVRON
            ) {
                showPairingGuideDialog(tvIp)
            }
        )
        actionsGroup.addGroupedRow(
            makeCommandRow(
                iconName = "rotate_cw",
                title = "Restart Wake Listener",
                subtitle = "Reload on-device \"Hey TV\" audio pipeline",
                trailingIcon = TrailingIcon.NONE
            ) {
                restartWakeListener(micGranted)
            }
        )
        actionsGroup.addGroupedRow(
            makeCommandRow(
                iconName = "settings_2",
                title = "Accessibility Settings",
                subtitle = "Open Android TV system accessibility services",
                trailingIcon = TrailingIcon.EXTERNAL
            ) {
                openAccessibilitySettings()
            }
        )
        actionsGroup.addGroupedRow(
            makeCommandRow(
                iconName = "shield",
                title = "App Permissions & Info",
                subtitle = "Manage microphone, storage, and Android TV system settings",
                trailingIcon = TrailingIcon.EXTERNAL
            ) {
                openAppDetailsSettings()
            }
        )
        detailContainer.addView(actionsGroup)
    }

    /** Type A: Interactive editable setting row with Lucide icon + value + Lucide chevron. */
    private fun makeEditableRow(
        iconName: String,
        title: String,
        subtitle: String,
        value: String,
        monoValue: Boolean,
        onClick: () -> Unit
    ): View {
        val leading = TvIcons.create(this, iconName, 20, TvDesignTokens.ICON_ACTIVE)
        val valueView = TextView(this).apply {
            text = value
            textSize = if (monoValue) 13.5f else 14.5f
            typeface = if (monoValue) TvFonts.MONO else TvFonts.REGULAR
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            maxWidth = dp(290)
            setTextColor(TvDesignTokens.TEXT_SECONDARY)
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        val chevron = TvIcons.create(this, "chevron_right", 18, TvDesignTokens.TEXT_MUTED).apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = dp(10)
        }
        val rightCluster = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(valueView)
            addView(chevron)
        }
        val row = makeInteractiveBaseRow(leading, title, subtitle) { focused ->
            TvIcons.tint(leading, if (focused) TvDesignTokens.FOCUS_INK_PRIMARY else TvDesignTokens.ICON_ACTIVE)
            valueView.setTextColor(if (focused) TvDesignTokens.FOCUS_INK_SECONDARY else TvDesignTokens.TEXT_SECONDARY)
            TvIcons.tint(chevron, if (focused) TvDesignTokens.FOCUS_INK_SECONDARY else TvDesignTokens.TEXT_MUTED)
        }
        row.addView(rightCluster)
        row.setOnClickListener { onClick() }
        return row
    }

    /** Type A: Interactive toggle switch row with Lucide icon. */
    private fun makeToggleRow(
        iconName: String,
        title: String,
        subtitle: String,
        checked: Boolean,
        onToggle: (Boolean) -> Unit
    ): View {
        val leading = TvIcons.create(this, iconName, 20, TvDesignTokens.ICON_ACTIVE)
        val toggle = TvSwitchView(this, checked)
        val row = makeInteractiveBaseRow(leading, title, subtitle) { focused ->
            TvIcons.tint(leading, if (focused) TvDesignTokens.FOCUS_INK_PRIMARY else TvDesignTokens.ICON_ACTIVE)
            toggle.onLightSurface = focused
        }
        row.addView(toggle)
        row.setOnClickListener {
            toggle.isChecked = !checked
            onToggle(!checked)
        }
        return row
    }

    /** Type A: Explicit action / command / external navigation row. */
    private fun makeCommandRow(
        iconName: String,
        title: String,
        subtitle: String,
        trailingIcon: TrailingIcon,
        badgeText: String? = null,
        badgeOk: Boolean = true,
        onClick: () -> Unit
    ): View {
        val leading = TvIcons.create(this, iconName, 20, TvDesignTokens.ICON_ACTIVE)
        val trailView: ImageView? = when (trailingIcon) {
            TrailingIcon.CHEVRON -> TvIcons.create(this, "chevron_right", 18, TvDesignTokens.TEXT_MUTED)
            TrailingIcon.EXTERNAL -> TvIcons.create(this, "arrow_up_right", 18, TvDesignTokens.TEXT_MUTED)
            TrailingIcon.NONE -> null
        }
        var pillContainer: LinearLayout? = null
        var pillText: TextView? = null
        if (badgeText != null) {
            val tv = TextView(this).apply {
                text = badgeText
                textSize = 13f
                typeface = TvFonts.SEMIBOLD
                setTextColor(if (badgeOk) TvDesignTokens.PILL_OK_FG else TvDesignTokens.PILL_WARN_FG)
            }
            pillText = tv
            pillContainer = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(5), dp(12), dp(5))
                background = TvDesignTokens.makePillDrawable(
                    if (badgeOk) TvDesignTokens.PILL_OK_BG else TvDesignTokens.PILL_WARN_BG,
                    dp(999).toFloat()
                )
                addView(tv)
            }
        }
        val row = makeInteractiveBaseRow(leading, title, subtitle) { focused ->
            TvIcons.tint(leading, if (focused) TvDesignTokens.FOCUS_INK_PRIMARY else TvDesignTokens.ICON_ACTIVE)
            trailView?.let {
                TvIcons.tint(it, if (focused) TvDesignTokens.FOCUS_INK_SECONDARY else TvDesignTokens.TEXT_MUTED)
            }
            pillContainer?.background = TvDesignTokens.makePillDrawable(
                when {
                    focused -> TvDesignTokens.FOCUS_INK_PRIMARY
                    badgeOk -> TvDesignTokens.PILL_OK_BG
                    else -> TvDesignTokens.PILL_WARN_BG
                },
                dp(999).toFloat()
            )
            pillText?.setTextColor(
                when {
                    focused -> TvDesignTokens.FOCUS_BG_TOP
                    badgeOk -> TvDesignTokens.PILL_OK_FG
                    else -> TvDesignTokens.PILL_WARN_FG
                }
            )
        }
        pillContainer?.let { row.addView(it) }
        trailView?.let { row.addView(it) }
        row.setOnClickListener { onClick() }
        return row
    }

    /** Type B: Action-required setup row with warm amber CTA pill (`Enable →` / `Grant →`). */
    private fun makeSetupRequiredRow(
        iconName: String,
        title: String,
        subtitle: String,
        ctaLabel: String,
        onClick: () -> Unit
    ): View {
        val leading = TvIcons.create(this, iconName, 20, TvDesignTokens.PILL_WARN_FG)
        val ctaText = TextView(this).apply {
            text = ctaLabel
            textSize = 13.5f
            typeface = TvFonts.SEMIBOLD
            setTextColor(TvDesignTokens.PILL_WARN_FG)
        }
        val arrow = TvIcons.create(this, "arrow_right", 15, TvDesignTokens.PILL_WARN_FG).apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = dp(6)
        }
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(7), dp(12), dp(7))
            background = TvDesignTokens.makePillDrawable(TvDesignTokens.PILL_WARN_BG, dp(999).toFloat())
            addView(ctaText)
            addView(arrow)
        }
        val row = makeInteractiveBaseRow(leading, title, subtitle) { focused ->
            TvIcons.tint(leading, if (focused) TvDesignTokens.FOCUS_INK_PRIMARY else TvDesignTokens.PILL_WARN_FG)
            pill.background = TvDesignTokens.makePillDrawable(
                if (focused) TvDesignTokens.FOCUS_INK_PRIMARY else TvDesignTokens.PILL_WARN_BG,
                dp(999).toFloat()
            )
            val pillFg = if (focused) TvDesignTokens.FOCUS_BG_TOP else TvDesignTokens.PILL_WARN_FG
            ctaText.setTextColor(pillFg)
            TvIcons.tint(arrow, pillFg)
        }
        row.addView(pill)
        row.setOnClickListener { onClick() }
        return row
    }

    /** Type C: Quiet, non-focusable healthy system status row with tinted emerald check pill. */
    private fun makeVerifiedStatusRow(iconName: String, title: String, badgeLabel: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = false
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            minimumHeight = dp(54)
            setPadding(dp(22), dp(12), dp(22), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val leading = TvIcons.create(this, iconName, 19, TvDesignTokens.ICON_PASSIVE).apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(16)
        }
        val label = TextView(this).apply {
            text = title
            textSize = 16f
            typeface = TvFonts.MEDIUM
            setTextColor(TvDesignTokens.TEXT_PASSIVE)
        }
        val checkIcon = TvIcons.create(this, "check", 15, TvDesignTokens.PILL_OK_FG).apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(6)
        }
        val pillText = TextView(this).apply {
            text = badgeLabel
            textSize = 13f
            typeface = TvFonts.SEMIBOLD
            setTextColor(TvDesignTokens.PILL_OK_FG)
        }
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(5), dp(13), dp(5))
            background = TvDesignTokens.makePillDrawable(TvDesignTokens.PILL_OK_BG, dp(999).toFloat())
            addView(checkIcon)
            addView(pillText)
        }
        row.addView(leading)
        row.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(pill)
        return row
    }

    /** Type D: Quiet, non-focusable diagnostic key-value readout with right-aligned Geist Mono. */
    private fun makeDiagnosticRow(iconName: String, title: String, value: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = false
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            minimumHeight = dp(54)
            setPadding(dp(22), dp(12), dp(22), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val leading = TvIcons.create(this, iconName, 19, TvDesignTokens.ICON_PASSIVE).apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(16)
        }
        val label = TextView(this).apply {
            text = title
            textSize = 15.5f
            typeface = TvFonts.MEDIUM
            setTextColor(TvDesignTokens.TEXT_DIAG_LABEL)
        }
        val valView = TextView(this).apply {
            text = value
            textSize = 14f
            typeface = TvFonts.MONO
            setTextColor(TvDesignTokens.TEXT_DIAG_VALUE)
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        row.addView(leading)
        row.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(valView)
        return row
    }

    private fun renderHostAgentSection() {
        val cfg = hostConfig
        detailContainer.addView(TvSectionGroup.makeHeader(this, "Host Transcription & Agent"))
        val group = TvSectionGroup(this)
        if (cfg == null) {
            group.addGroupedRow(
                makeCommandRow(
                    iconName = "rotate_cw",
                    title = "Load Host Capabilities",
                    subtitle = hostConfigError ?: "Fetch installed tools, models, and transcription hardware",
                    trailingIcon = TrailingIcon.NONE
                ) {
                    refreshHostConfig(focusAfter = true)
                }
            )
            detailContainer.addView(group)
            return
        }

        val asrSubtitle = when {
            cfg.asrError.isNotEmpty() -> cfg.asrError
            cfg.asrStatus.startsWith("loading:") -> "Loading ${cfg.asrStatus.removePrefix("loading:")}…"
            else -> "Running on ${cfg.asrDevice.ifBlank { cfg.asrDevicePref }} · pick any Whisper model"
        }
        group.addGroupedRow(
            makeEditableRow(
                iconName = "audio_lines",
                title = "Transcription Model",
                subtitle = asrSubtitle,
                value = cfg.asrModel.ifBlank { "default" },
                monoValue = true
            ) {
                val opts = cfg.asrModels.map { m ->
                    val tag = if (m.cached) "Preloaded" else "Downloads on select"
                    TvPickerOption(m.id, m.id, "$tag · ${m.description}", "audio_lines")
                } + TvPickerOption("__custom__", "Custom Model ID…", "Any HuggingFace or CTranslate2 ID", "globe")
                TvPickerDialog.show(
                    context = this,
                    title = "Host Transcription Model",
                    subtitle = "Hot-swaps Whisper model on the host without restarting",
                    options = opts,
                    selectedId = cfg.asrModel
                ) { picked ->
                    if (picked.id == "__custom__") {
                        showTextDialog(
                            title = "Custom Transcription Model",
                            initial = cfg.asrModel,
                            hint = "e.g. Systran/faster-whisper-medium.en",
                            secret = false
                        ) { value ->
                            if (value.isNotBlank()) applyHostConfigPatch(JSONObject().put("asr_model", value.trim()))
                        }
                    } else {
                        applyHostConfigPatch(JSONObject().put("asr_model", picked.id))
                    }
                }
            }
        )

        val hwLabel = when (cfg.asrDevicePref) {
            "cuda" -> "CUDA GPU"
            "cpu" -> "CPU (int8)"
            else -> "Auto (${cfg.asrDevice.ifBlank { "auto" }})"
        }
        group.addGroupedRow(
            makeEditableRow(
                iconName = "cpu",
                title = "Transcription Hardware",
                subtitle = if (cfg.cudaAvailable) "NVIDIA CUDA GPU detected on host" else "CPU-only host detected",
                value = hwLabel,
                monoValue = false
            ) {
                val cudaSub = if (cfg.cudaAvailable) "Available on this host" else "Unavailable — no CUDA GPU"
                TvPickerDialog.show(
                    context = this,
                    title = "Transcription Hardware",
                    subtitle = "Choose GPU or CPU execution for host Whisper",
                    options = listOf(
                        TvPickerOption("auto", "Auto", "Uses NVIDIA CUDA if available, else CPU int8", "cpu"),
                        TvPickerOption("cuda", "NVIDIA CUDA GPU", cudaSub, "cpu"),
                        TvPickerOption("cpu", "CPU (int8)", "Runs on any x86_64 or ARM64 host", "cpu")
                    ),
                    selectedId = cfg.asrDevicePref
                ) { picked ->
                    applyHostConfigPatch(JSONObject().put("asr_device", picked.id))
                }
            }
        )

        val currentTool = cfg.currentTool()
        group.addGroupedRow(
            makeEditableRow(
                iconName = "bot",
                title = "Agent Tool",
                subtitle = currentTool?.subscriptionLabel ?: "Subscription CLI harness on host",
                value = currentTool?.displayName ?: cfg.orchestrator,
                monoValue = false
            ) {
                val opts = cfg.tools.map { t ->
                    val status = when {
                        !t.installed -> "Not installed on host"
                        t.signedIn -> "Installed · Signed in"
                        else -> "Installed · Sign in required"
                    }
                    TvPickerOption(t.id, t.displayName, "$status · ${t.subscriptionLabel}", "bot")
                }
                TvPickerDialog.show(
                    context = this,
                    title = "Host Agent Tool",
                    subtitle = "Switch between installed subscription CLI harnesses (Tern / ACP style)",
                    options = opts,
                    selectedId = cfg.orchestrator
                ) { picked ->
                    applyHostConfigPatch(JSONObject().put("orchestrator", picked.id))
                }
            }
        )

        group.addGroupedRow(
            makeEditableRow(
                iconName = "sparkles",
                title = "Agent Model",
                subtitle = "Model used by ${currentTool?.displayName ?: cfg.orchestrator}",
                value = cfg.model,
                monoValue = true
            ) {
                val models = currentTool?.models.orEmpty()
                val opts = models.map { m -> TvPickerOption(m, m, "Preset model", "sparkles") } +
                    TvPickerOption("__custom__", "Custom Model ID…", "Enter any model for this tool", "globe")
                TvPickerDialog.show(
                    context = this,
                    title = "Agent Model",
                    subtitle = "Select a model for ${currentTool?.displayName ?: cfg.orchestrator}",
                    options = opts,
                    selectedId = cfg.model
                ) { picked ->
                    if (picked.id == "__custom__") {
                        showTextDialog(
                            title = "Agent Model ID",
                            initial = cfg.model,
                            hint = currentTool?.defaultModel.orEmpty(),
                            secret = false
                        ) { value ->
                            if (value.isNotBlank()) applyHostConfigPatch(JSONObject().put("model", value.trim()))
                        }
                    } else {
                        applyHostConfigPatch(JSONObject().put("model", picked.id))
                    }
                }
            }
        )

        group.addGroupedRow(
            makeEditableRow(
                iconName = "sliders_horizontal",
                title = "Reasoning Effort",
                subtitle = "Thinking depth vs. response latency",
                value = cfg.reasoningEffort.replaceFirstChar { it.uppercaseChar() },
                monoValue = false
            ) {
                val efforts = currentTool?.efforts.orEmpty().ifEmpty { listOf("low", "medium", "high") }
                TvPickerDialog.show(
                    context = this,
                    title = "Reasoning Effort",
                    subtitle = "Supported effort levels for ${currentTool?.displayName ?: cfg.orchestrator}",
                    options = efforts.map { e ->
                        TvPickerOption(e, e.replaceFirstChar { it.uppercaseChar() }, "", "sliders_horizontal")
                    },
                    selectedId = cfg.reasoningEffort
                ) { picked ->
                    applyHostConfigPatch(JSONObject().put("reasoning_effort", picked.id))
                }
            }
        )

        group.addGroupedRow(
            makeEditableRow(
                iconName = "key_round",
                title = "Subscription Profile",
                subtitle = "Switch saved auth profiles under /data/auth",
                value = cfg.subscriptionProfile,
                monoValue = true
            ) {
                val profiles = currentTool?.profiles.orEmpty().ifEmpty { listOf("default") }
                val opts = profiles.map { p -> TvPickerOption(p, p, "Saved subscription profile", "key_round") } +
                    TvPickerOption("__custom__", "Use Named Profile…", "Enter profile folder name", "globe")
                TvPickerDialog.show(
                    context = this,
                    title = "Subscription Profile",
                    subtitle = "Switch subscriptions for ${currentTool?.displayName ?: cfg.orchestrator}",
                    options = opts,
                    selectedId = cfg.subscriptionProfile
                ) { picked ->
                    if (picked.id == "__custom__") {
                        showTextDialog(
                            title = "Subscription Profile Name",
                            initial = cfg.subscriptionProfile,
                            hint = "e.g. personal or work",
                            secret = false
                        ) { value ->
                            if (value.isNotBlank()) {
                                applyHostConfigPatch(JSONObject().put("subscription_profile", value.trim()))
                            }
                        }
                    } else {
                        applyHostConfigPatch(JSONObject().put("subscription_profile", picked.id))
                    }
                }
            }
        )

        val signedIn = currentTool?.signedIn == true
        group.addGroupedRow(
            makeCommandRow(
                iconName = "shield",
                title = "Sign In / Account",
                subtitle = if (signedIn) {
                    "Signed in to ${currentTool?.displayName ?: cfg.orchestrator} (${cfg.subscriptionProfile})"
                } else {
                    "Authenticate ${currentTool?.displayName ?: cfg.orchestrator} via browser code or API key"
                },
                trailingIcon = TrailingIcon.CHEVRON,
                badgeText = if (signedIn) "Signed in" else "Sign in",
                badgeOk = signedIn
            ) {
                showHostAuthMethodPicker(cfg, currentTool)
            }
        )

        detailContainer.addView(group)
    }

    private fun showHostAuthMethodPicker(cfg: HostConfigState, tool: HostToolSpec?) {
        val toolName = tool?.displayName ?: cfg.orchestrator
        val keyEnv = tool?.apiKeyEnv ?: "API_KEY"
        TvPickerDialog.show(
            context = this,
            title = "Sign In to $toolName",
            subtitle = "Profile: ${cfg.subscriptionProfile} · authenticate directly from TV",
            options = listOf(
                TvPickerOption(
                    "device",
                    "Browser / Device Code Login",
                    "Starts OAuth sign-in on host and shows verification URL & code",
                    "globe"
                ),
                TvPickerOption(
                    "apikey",
                    "Enter API Key / Token ($keyEnv)",
                    "Stores key 0600 on host for profile '${cfg.subscriptionProfile}'",
                    "key_round"
                )
            ),
            selectedId = ""
        ) { picked ->
            if (picked.id == "device") {
                startHostDeviceLogin(cfg.orchestrator, cfg.subscriptionProfile, toolName)
            } else {
                showTextDialog(
                    title = "$toolName Key ($keyEnv)",
                    initial = "",
                    hint = "Paste API key or token",
                    secret = true
                ) { value ->
                    if (value.isNotBlank()) {
                        saveHostToolApiKey(cfg.orchestrator, cfg.subscriptionProfile, value.trim())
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
                    is HostAuthResult.Ok -> showDeviceLoginDialog(displayName, res.state)

                    is HostAuthResult.Error -> {
                        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                            .setTitle("Could Not Start Login")
                            .setMessage(res.message)
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
            }
        }
    }

    private fun showDeviceLoginDialog(displayName: String, auth: HostAuthState) {
        val body = buildString {
            if (auth.signedIn) {
                append("$displayName (${auth.profile}) is signed in and ready!")
            } else {
                if (auth.verificationUrl.isNotEmpty()) {
                    append("Open on your phone or laptop:\n  ").append(auth.verificationUrl).append("\n\n")
                }
                if (auth.userCode.isNotEmpty()) {
                    append("Enter code:\n  ").append(auth.userCode).append("\n\n")
                }
                if (auth.verificationUrl.isEmpty() && auth.userCode.isEmpty()) {
                    append(auth.detail).append("\n\n")
                    append(
                        "Tip: If this CLI does not support headless device-code login, choose 'Enter API Key / Token' instead."
                    )
                }
            }
        }
        val builder = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("$displayName Sign-In")
            .setMessage(body)
            .setNegativeButton("Close") { _, _ -> refreshHostConfig(focusAfter = true) }
        if (!auth.signedIn) {
            builder.setPositiveButton("Check Status") { _, _ ->
                val base = store.resolveRelayEndpoint()
                val token = store.resolveRelayToken()
                val pin = store.resolveRelayCertPin(base)
                netExecutor.execute {
                    val checked = HostConfigClient.checkAuthStatus(base, token, auth.orchestrator, auth.profile, pin)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        when (checked) {
                            is HostAuthResult.Ok -> {
                                if (checked.state.signedIn) {
                                    Toast.makeText(this, "Signed in to $displayName!", Toast.LENGTH_SHORT).show()
                                    refreshHostConfig(focusAfter = true)
                                } else {
                                    showDeviceLoginDialog(displayName, checked.state)
                                }
                            }

                            is HostAuthResult.Error -> {
                                Toast.makeText(this, checked.message, Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
            }
        }
        val dlg = builder.create()
        dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dlg.show()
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
                        Toast.makeText(
                            this,
                            "Credentials saved on host (${res.state.envVar})",
                            Toast.LENGTH_SHORT
                        ).show()
                        refreshHostConfig(focusAfter = true)
                    }

                    is HostAuthResult.Error -> {
                        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                            .setTitle("Could Not Save Key")
                            .setMessage(res.message)
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
            }
        }
    }

    private fun refreshHostConfig(focusAfter: Boolean) {
        val base = store.resolveRelayEndpoint()
        val token = store.resolveRelayToken()
        val pin = store.resolveRelayCertPin(base)
        if (base.isBlank()) return
        val gen = ++hostConfigGen
        netExecutor.execute {
            val res = HostConfigClient.fetch(base, token, pin)
            runOnUiThread {
                if (isFinishing || isDestroyed || gen != hostConfigGen) return@runOnUiThread
                when (res) {
                    is HostConfigResult.Ok -> {
                        hostConfig = res.state
                        hostConfigError = null
                    }

                    is HostConfigResult.Error -> {
                        hostConfigError = res.message
                    }
                }
                if (selectedCategory == Category.BACKEND) {
                    renderCategory(Category.BACKEND, focusDetail = focusAfter)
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
                        hostConfig = res.state
                        hostConfigError = null
                        if (res.state.asrStatus.startsWith("loading:")) {
                            Toast.makeText(
                                this,
                                "Loading ${res.state.asrStatus.removePrefix("loading:")} on host…",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        if (selectedCategory == Category.BACKEND) {
                            renderCategory(Category.BACKEND, focusDetail = true)
                        }
                    }

                    is HostConfigResult.Error -> {
                        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                            .setTitle("Setting Not Available on Host")
                            .setMessage(res.message)
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
            }
        }
    }

    /** Quiet informational callout banner (non-focusable; reserves amber for setup & green for verified). */
    private fun makeInfoCallout(title: String, body: String): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            isFocusable = false
            isClickable = false
            setPadding(dp(18), dp(14), dp(18), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(4)
            }
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(TvDesignTokens.INFO_BG)
                setStroke(dp(1).coerceAtLeast(1), TvDesignTokens.INFO_BORDER)
            }
        }
        val icon = TvIcons.create(this, "info", 19, TvDesignTokens.INFO_ACCENT).apply {
            (layoutParams as LinearLayout.LayoutParams).apply {
                marginEnd = dp(14)
                topMargin = dp(2)
            }
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(
            TextView(this).apply {
                text = title
                textSize = 14.5f
                typeface = TvFonts.SEMIBOLD
                setTextColor(TvDesignTokens.TEXT_PRIMARY)
            }
        )
        col.addView(
            TextView(this).apply {
                text = body
                textSize = 13f
                typeface = TvFonts.REGULAR
                setTextColor(TvDesignTokens.TEXT_SECONDARY)
                setPadding(0, dp(3), 0, 0)
            }
        )
        box.addView(icon)
        box.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return box
    }

    private fun makeInteractiveBaseRow(
        leadingIcon: ImageView,
        title: String,
        subtitle: String,
        onExtraFocus: ((Boolean) -> Unit)? = null
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            minimumHeight = dp(64)
            setPadding(dp(22), dp(14), dp(22), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        (leadingIcon.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(16)
        row.addView(leadingIcon)
        val titleView = TextView(this).apply {
            text = title
            textSize = 16.5f
            setTextColor(TvDesignTokens.TEXT_PRIMARY)
            typeface = TvFonts.MEDIUM
        }
        val subView = TextView(this).apply {
            text = subtitle
            textSize = 13f
            setTextColor(TvDesignTokens.TEXT_SECONDARY)
            typeface = TvFonts.REGULAR
            setPadding(0, dp(2), 0, 0)
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, dp(16), 0)
            addView(titleView)
            addView(subView)
        }
        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        TvFocusMotion.attachLuminousFocus(
            view = row,
            cornerRadiusPx = dp(12).toFloat(),
            onFocusChanged = { focused ->
                titleView.setTextColor(if (focused) TvDesignTokens.FOCUS_INK_PRIMARY else TvDesignTokens.TEXT_PRIMARY)
                titleView.typeface = if (focused) TvFonts.SEMIBOLD else TvFonts.MEDIUM
                subView.setTextColor(if (focused) TvDesignTokens.FOCUS_INK_SECONDARY else TvDesignTokens.TEXT_SECONDARY)
                onExtraFocus?.invoke(focused)
            }
        )
        return row
    }

    private fun showHostPairingDialog() {
        val input = EditText(this).apply {
            hint = "e.g. K7M-9P2"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        val dlg = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Pair With Host")
            .setMessage(
                "Enter the 6-character code printed by your host " +
                    "(or run: docker compose run --rm tvvoice pair-code)"
            )
            .setView(input)
            .setPositiveButton("Pair") { _, _ ->
                val code = input.text?.toString().orEmpty().trim()
                if (code.isNotEmpty()) pairHostWithCode(code)
            }
            .setNegativeButton("Cancel", null)
            .create()
        dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dlg.show()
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
                            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                .setTitle("Could Not Save Credential")
                                .setMessage(
                                    "Host pairing succeeded, but Android Keystore failed to save the credential. " +
                                        "Generate a new pairing code on your host and try again."
                                )
                                .setPositiveButton("OK", null)
                                .show()
                            return@runOnUiThread
                        }
                        hostCheckGen++
                        hostConfig = null
                        Toast.makeText(this, "Paired with host!", Toast.LENGTH_SHORT).show()
                        renderCategory(Category.BACKEND, focusDetail = true)
                        testRelayHealth()
                    }

                    is HostPairResult.Error -> {
                        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                            .setTitle("Pairing Failed")
                            .setMessage(res.message)
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
            }
        }
    }

    private fun showPairingGuideDialog(tvIp: String) {
        val message = "One-time setup on any host (Linux, macOS, Windows, or Raspberry Pi) with Docker:\n\n" +
            "1. Start the Docker host:\n" +
            "   docker compose up -d\n\n" +
            "2. Install, pair, and configure TV Voice from the host:\n" +
            "   docker compose run --rm tvvoice install-apk $tvIp\n\n" +
            "3. Optional (for Android 11–12 TVs): pair Remote v2 D-pad control:\n" +
            "   docker compose run --rm tvvoice pair $tvIp"
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Pair a Host Computer")
            .setMessage(message)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun restartWakeListener(micGranted: Boolean) {
        if (!micGranted) {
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

    private fun openAccessibilitySettings() {
        val candidates = listOf(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
            Intent("android.settings.ACCESSIBILITY_TV_OEM_LINK"),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (intent in candidates) {
            val resolved = packageManager.resolveActivity(intent, 0) ?: continue
            val pkg = resolved.activityInfo?.packageName.orEmpty()
            // Android TV maps ACTION_ACCESSIBILITY_SETTINGS to frameworkpackagestubs which only shows an error toast.
            if (pkg.contains("frameworkpackagestubs")) continue
            try {
                startActivity(intent)
                return
            } catch (_: Exception) {
            }
        }
        openAppDetailsSettings()
    }

    private fun openAppDetailsSettings() {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
            }
            startActivity(intent)
        } catch (_: Exception) {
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

    private fun testRelayHealth() {
        val base = store.resolveRelayEndpoint()
        val token = store.resolveRelayToken()
        val gen = ++hostCheckGen
        if (base.isBlank()) {
            hostCheckOk = false
            hostCheckMessage = "Set a host URL first"
            renderCategory(Category.BACKEND, focusDetail = true)
            return
        }
        hostCheckOk = null
        hostCheckMessage = "Checking $base/health…"
        renderCategory(Category.BACKEND, focusDetail = true)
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
                    hostCheckOk = ok
                    hostCheckMessage = msg
                    if (selectedCategory == Category.BACKEND) {
                        renderCategory(Category.BACKEND, focusDetail = true)
                    }
                    if (ok) refreshHostConfig(focusAfter = false)
                }
            }
        }
    }

    private fun testStandaloneProvider() {
        val cfg = store.loadStandaloneConfig()
        val apiKey = store.resolveLlmApiKey()
        val provider = LlmProviderCatalog.create(cfg, apiKey)
        val gen = ++llmCheckGen
        llmCheckOk = null
        llmCheckMessage = "Testing ${provider.spec.displayName}…"
        renderCategory(Category.BACKEND, focusDetail = true)
        netExecutor.execute {
            val result = provider.probeHealth()
            runOnUiThread {
                if (!isFinishing && !isDestroyed && gen == llmCheckGen) {
                    llmCheckOk = result.ok
                    llmCheckMessage = result.message
                    if (selectedCategory == Category.BACKEND) {
                        renderCategory(Category.BACKEND, focusDetail = true)
                    }
                }
            }
        }
    }

    private fun showTextDialog(
        title: String,
        initial: String,
        hint: String,
        secret: Boolean,
        onSave: (String) -> Unit
    ) {
        val input = EditText(this).apply {
            setText(initial)
            this.hint = hint
            setSingleLine(true)
            inputType = if (secret) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            }
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("Save") { _, _ -> onSave(input.text?.toString().orEmpty()) }
            .setNegativeButton("Cancel", null)
            .create()
        if (secret) {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        dialog.show()
    }

    private fun isDescendantOf(child: View, ancestor: ViewGroup): Boolean {
        var current: View? = child
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent as? View
        }
        return false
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

    private fun dp(size: Int): Int = (size * resources.displayMetrics.density).toInt()
}
