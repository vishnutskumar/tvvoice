package local.tvvoice

import android.app.Dialog
import android.content.Context
import android.content.res.AssetManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Single Source of Truth for bundled Geist & Geist Mono variable typefaces (API 30+).
 */
internal object TvFonts {
    private var regular: Typeface? = null
    private var medium: Typeface? = null
    private var semiBold: Typeface? = null
    private var bold: Typeface? = null
    private var monoMedium: Typeface? = null

    fun init(context: Context) {
        if (regular != null) return
        val am = context.applicationContext.assets
        regular = loadWeight(am, "fonts/Geist.ttf", 400, Typeface.SANS_SERIF)
        medium = loadWeight(am, "fonts/Geist.ttf", 500, Typeface.SANS_SERIF)
        semiBold = loadWeight(am, "fonts/Geist.ttf", 600, Typeface.SANS_SERIF)
        bold = loadWeight(am, "fonts/Geist.ttf", 700, Typeface.DEFAULT_BOLD)
        monoMedium = loadWeight(am, "fonts/GeistMono.ttf", 500, Typeface.MONOSPACE)
    }

    private fun loadWeight(am: AssetManager, path: String, weight: Int, fallback: Typeface): Typeface = try {
        Typeface.Builder(am, path)
            .setFontVariationSettings("'wght' $weight")
            .build() ?: fallback
    } catch (_: Exception) {
        fallback
    }

    val REGULAR: Typeface get() = regular ?: Typeface.SANS_SERIF
    val MEDIUM: Typeface get() = medium ?: Typeface.SANS_SERIF
    val SEMIBOLD: Typeface get() = semiBold ?: Typeface.SANS_SERIF
    val BOLD: Typeface get() = bold ?: Typeface.DEFAULT_BOLD
    val MONO: Typeface get() = monoMedium ?: Typeface.MONOSPACE
}

/** Single Source of Truth for tinted Lucide VectorDrawable icons. */
internal object TvIcons {
    fun create(context: Context, name: String, sizeDp: Int, tint: Int): ImageView {
        val sz = (sizeDp * context.resources.displayMetrics.density).toInt()
        val resId = context.resources.getIdentifier("ic_lucide_$name", "drawable", context.packageName)
        return ImageView(context).apply {
            if (resId != 0) setImageResource(resId)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setColorFilter(tint, PorterDuff.Mode.SRC_IN)
            layoutParams = LinearLayout.LayoutParams(sz, sz)
        }
    }

    fun tint(view: ImageView, color: Int) {
        view.setColorFilter(color, PorterDuff.Mode.SRC_IN)
    }
}

/**
 * 10-foot Android TV design tokens implementing a clear 4-state visual grammar:
 * - Ivory lift: actionable settings & commands
 * - Amber pill: setup / attention required
 * - Green pill: healthy verified status (non-focusable)
 * - Plain Geist Mono: read-only diagnostic telemetry (non-focusable)
 */
internal object TvDesignTokens {
    // Tinted deep slate-obsidian neutrals
    const val BG_CANVAS = 0xFF0B0E14.toInt()
    const val BG_RAIL = 0xFF0F131C.toInt()
    const val BG_GROUP = 0xFF141923.toInt()
    const val BG_RAIL_SELECTED = 0xFF182030.toInt()
    const val BG_SEGMENT_TRACK = 0xFF0E121B.toInt()
    const val BG_SEGMENT_ACTIVE = 0xFF222C3E.toInt()

    // Floating ivory focus surface (actionable controls only)
    const val FOCUS_BG_TOP = 0xFFF2F6FB.toInt()
    const val FOCUS_BG_BOTTOM = 0xFFE3EBF4.toInt()
    const val FOCUS_BORDER_SUBTLE = 0x40FFFFFF
    const val FOCUS_INK_PRIMARY = 0xFF0B0E14.toInt()
    const val FOCUS_INK_SECONDARY = 0xFF3B4759.toInt()
    const val FOCUS_INK_ACCENT = 0xFF0C5A52.toInt()

    // Semi-transparent hairline borders
    const val BORDER_HAIRLINE = 0x14FFFFFF
    const val BORDER_DIVIDER = 0x10FFFFFF
    const val BORDER_RAIL_ACTIVE = 0x28FFFFFF

    // Semantic status & pill tokens
    const val ACCENT = 0xFF7BE8D8.toInt()
    const val ACCENT_ON = 0xFF0A1418.toInt()
    const val STATUS_OK = 0xFF4ADE80.toInt()
    const val STATUS_WARN = 0xFFF6C778.toInt()
    const val STATUS_MUTED = 0xFF64748B.toInt()

    // Verified green pill (passive system health)
    const val PILL_OK_BG = 0xFF16332C.toInt()
    const val PILL_OK_FG = 0xFF80DCB5.toInt()

    // Attention amber pill (action-required setup)
    const val PILL_WARN_BG = 0xFF392D1C.toInt()
    const val PILL_WARN_FG = 0xFFF6C778.toInt()

    // Info callout (BYOK preview)
    const val INFO_BG = 0xFF151F30.toInt()
    const val INFO_BORDER = 0xFF263B5C.toInt()
    const val INFO_ACCENT = 0xFF91B9F7.toInt()

    // Typography & icon hierarchy
    const val TEXT_PRIMARY = 0xFFE5EBF3.toInt()
    const val TEXT_PASSIVE = 0xFFC3CDDC.toInt()
    const val TEXT_DIAG_LABEL = 0xFFAAB6C8.toInt()
    const val TEXT_DIAG_VALUE = 0xFFE0E7F1.toInt()
    const val TEXT_SECONDARY = 0xFF94A3B8.toInt()
    const val TEXT_MUTED = 0xFF64748B.toInt()
    const val ICON_ACTIVE = 0xFFCBD5E1.toInt()
    const val ICON_PASSIVE = 0xFF8996AA.toInt()

    val EASE_OUT_EXPO = PathInterpolator(0.16f, 1f, 0.3f, 1f)
    const val MOTION_MS = 150L

    fun makeFocusedDrawable(cornerRadiusPx: Float, strokePx: Int): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(FOCUS_BG_TOP, FOCUS_BG_BOTTOM)
    ).apply {
        cornerRadius = cornerRadiusPx
        setStroke(strokePx, FOCUS_BORDER_SUBTLE)
    }

    fun makePillDrawable(color: Int, cornerRadiusPx: Float): GradientDrawable = GradientDrawable().apply {
        cornerRadius = cornerRadiusPx
        setColor(color)
    }
}

/** Custom-drawn tactile pill Toggle Switch (adapts cleanly on both dark and luminous focused rows). */
internal class TvSwitchView(context: Context, initialChecked: Boolean) : View(context) {
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1).toFloat()
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackRect = RectF()

    var isChecked: Boolean = initialChecked
        set(value) {
            field = value
            invalidate()
        }

    var onLightSurface: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    init {
        isFocusable = false
        isClickable = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(dp(50), dp(28))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h / 2f
        val inset = dp(1).toFloat()
        trackRect.set(inset, inset, w - inset, h - inset)

        trackPaint.color = when {
            isChecked && onLightSurface -> TvDesignTokens.FOCUS_INK_ACCENT
            isChecked -> TvDesignTokens.ACCENT
            onLightSurface -> 0xFFCBD5E1.toInt()
            else -> 0xFF1F2736.toInt()
        }
        canvas.drawRoundRect(trackRect, r, r, trackPaint)

        borderPaint.color = when {
            isChecked -> 0x00000000
            onLightSurface -> 0x26000000
            else -> TvDesignTokens.BORDER_HAIRLINE
        }
        canvas.drawRoundRect(trackRect, r, r, borderPaint)

        val thumbRadius = (h - dp(8)) / 2f
        val thumbCx = if (isChecked) w - r else r
        thumbPaint.color = when {
            isChecked && onLightSurface -> 0xFFF8FAFC.toInt()
            isChecked -> TvDesignTokens.ACCENT_ON
            onLightSurface -> 0xFF0F172A.toInt()
            else -> TvDesignTokens.TEXT_PRIMARY
        }
        canvas.drawCircle(thumbCx, r, thumbRadius, thumbPaint)
    }

    private fun dp(size: Int): Int = (size * resources.displayMetrics.density).toInt()
}

/** Small semantic status dot (green/amber/slate) for the compact rail readiness badge. */
internal class TvStatusDotView(context: Context, initialColor: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = initialColor }

    var dotColor: Int = initialColor
        set(value) {
            field = value
            paint.color = value
            invalidate()
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val sz = (9 * resources.displayMetrics.density).toInt()
        setMeasuredDimension(sz, sz)
    }

    override fun onDraw(canvas: Canvas) {
        val r = minOf(width, height) / 2f
        canvas.drawCircle(width / 2f, height / 2f, r, paint)
    }
}

/** Tactile luminous lift + press feedback helper (GPU scale/elevation only, ease-out-expo). */
internal object TvFocusMotion {
    fun attachLuminousFocus(
        view: View,
        cornerRadiusPx: Float,
        normalBg: () -> Int = { 0x00000000 },
        normalBorderColor: () -> Int = { 0x00000000 },
        onFocusChanged: ((Boolean) -> Unit)? = null
    ) {
        val density = view.resources.displayMetrics.density
        val strokePx = (1 * density).toInt().coerceAtLeast(1)
        val focusElevation = 10f * density

        fun applyVisual(focused: Boolean) {
            view.background = if (focused) {
                TvDesignTokens.makeFocusedDrawable(cornerRadiusPx, strokePx)
            } else {
                GradientDrawable().apply {
                    cornerRadius = cornerRadiusPx
                    setColor(normalBg())
                    val b = normalBorderColor()
                    if (b != 0) setStroke(strokePx, b)
                }
            }
            view.elevation = if (focused) focusElevation else 0f
        }

        applyVisual(view.hasFocus())
        view.setOnFocusChangeListener { v, hasFocus ->
            applyVisual(hasFocus)
            val targetScale = if (hasFocus) 1.018f else 1.0f
            v.animate()
                .scaleX(targetScale)
                .scaleY(targetScale)
                .setDuration(TvDesignTokens.MOTION_MS)
                .setInterpolator(TvDesignTokens.EASE_OUT_EXPO)
                .start()
            onFocusChanged?.invoke(hasFocus)
        }
        view.setOnKeyListener { v, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    v.animate().scaleX(0.985f).scaleY(0.985f).setDuration(70L).start()
                } else if (event.action == KeyEvent.ACTION_UP) {
                    val rest = if (v.hasFocus()) 1.018f else 1.0f
                    v.animate()
                        .scaleX(rest)
                        .scaleY(rest)
                        .setDuration(110L)
                        .setInterpolator(TvDesignTokens.EASE_OUT_EXPO)
                        .start()
                }
            }
            false
        }
    }
}

/** Grouped settings surface container with 1 px semi-transparent border and hairline dividers. */
internal class TvSectionGroup(context: Context) : LinearLayout(context) {
    private val density = resources.displayMetrics.density

    init {
        orientation = VERTICAL
        background = GradientDrawable().apply {
            cornerRadius = 15f * density
            setColor(TvDesignTokens.BG_GROUP)
            setStroke((1 * density).toInt().coerceAtLeast(1), TvDesignTokens.BORDER_HAIRLINE)
        }
    }

    fun addGroupedRow(row: View) {
        if (childCount > 0) {
            val divider = View(context).apply {
                setBackgroundColor(TvDesignTokens.BORDER_DIVIDER)
                layoutParams = LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (1 * density).toInt().coerceAtLeast(1)
                ).apply {
                    marginStart = (22 * density).toInt()
                    marginEnd = (22 * density).toInt()
                }
            }
            addView(divider)
        }
        addView(row)
    }

    companion object {
        fun makeHeader(context: Context, title: String): TextView {
            val density = context.resources.displayMetrics.density
            return TextView(context).apply {
                text = title.uppercase()
                textSize = 11.5f
                letterSpacing = 0.10f
                setTextColor(TvDesignTokens.TEXT_MUTED)
                typeface = TvFonts.SEMIBOLD
                setPadding((6 * density).toInt(), (18 * density).toInt(), 0, (8 * density).toInt())
            }
        }
    }
}

/** Compact segmented 2-option selector with Geist typography & luminous focus lift. */
internal class TvSegmentedControl(
    context: Context,
    leftLabel: String,
    rightLabel: String,
    isRightSelected: Boolean,
    onSelect: (Boolean) -> Unit
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val pad = (4 * density).toInt()
        setPadding(pad, pad, pad, pad)
        background = GradientDrawable().apply {
            cornerRadius = 12f * density
            setColor(TvDesignTokens.BG_SEGMENT_TRACK)
            setStroke((1 * density).toInt().coerceAtLeast(1), TvDesignTokens.BORDER_HAIRLINE)
        }
        addView(makeSegment(leftLabel, selected = !isRightSelected) { onSelect(false) })
        addView(makeSegment(rightLabel, selected = isRightSelected) { onSelect(true) })
    }

    fun focusSelectedSegment(isRightSelected: Boolean) {
        val idx = if (isRightSelected) 1 else 0
        if (idx < childCount) getChildAt(idx).requestFocus()
    }

    private fun makeSegment(label: String, selected: Boolean, onClick: () -> Unit): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            setPadding((16 * density).toInt(), (11 * density).toInt(), (16 * density).toInt(), (11 * density).toInt())
            layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val checkIcon = if (selected) {
            TvIcons.create(context, "check", 15, TvDesignTokens.PILL_OK_FG).apply {
                (layoutParams as LayoutParams).marginEnd = (7 * density).toInt()
            }
        } else {
            null
        }
        val tv = TextView(context).apply {
            text = label
            textSize = 14.5f
            gravity = Gravity.CENTER
            typeface = if (selected) TvFonts.SEMIBOLD else TvFonts.MEDIUM
            setTextColor(if (selected) TvDesignTokens.TEXT_PRIMARY else TvDesignTokens.TEXT_SECONDARY)
        }
        checkIcon?.let { row.addView(it) }
        row.addView(tv)
        TvFocusMotion.attachLuminousFocus(
            view = row,
            cornerRadiusPx = 9f * density,
            normalBg = { if (selected) TvDesignTokens.BG_SEGMENT_ACTIVE else 0x00000000 },
            onFocusChanged = { focused ->
                tv.setTextColor(
                    when {
                        focused -> TvDesignTokens.FOCUS_INK_PRIMARY
                        selected -> TvDesignTokens.TEXT_PRIMARY
                        else -> TvDesignTokens.TEXT_SECONDARY
                    }
                )
                checkIcon?.let { icon ->
                    TvIcons.tint(icon, if (focused) TvDesignTokens.FOCUS_INK_ACCENT else TvDesignTokens.PILL_OK_FG)
                }
            }
        )
        row.setOnClickListener { onClick() }
        return row
    }
}

internal data class TvPickerOption(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val iconName: String? = null
)

/**
 * Modern 10-foot Android TV option picker sheet matching the Geist + Lucide + ivory focus system.
 * Opens focused directly on the currently selected option and supports smooth D-pad scrolling.
 */
internal object TvPickerDialog {
    fun show(
        context: Context,
        title: String,
        subtitle: String,
        options: List<TvPickerOption>,
        selectedId: String,
        onSelected: (TvPickerOption) -> Unit
    ) {
        val density = context.resources.displayMetrics.density

        fun dp(v: Int): Int = (v * density).toInt()

        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(26), dp(24), dp(26), dp(22))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(TvDesignTokens.BG_RAIL)
                setStroke(dp(1).coerceAtLeast(1), TvDesignTokens.BORDER_RAIL_ACTIVE)
            }
        }

        card.addView(
            TextView(context).apply {
                text = title
                textSize = 22f
                typeface = TvFonts.BOLD
                setTextColor(TvDesignTokens.TEXT_PRIMARY)
                setPadding(dp(6), 0, dp(6), 0)
            }
        )
        if (subtitle.isNotBlank()) {
            card.addView(
                TextView(context).apply {
                    text = subtitle
                    textSize = 13.5f
                    typeface = TvFonts.REGULAR
                    setTextColor(TvDesignTokens.TEXT_SECONDARY)
                    setPadding(dp(6), dp(4), dp(6), dp(14))
                }
            )
        }

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(8))
        }
        val group = TvSectionGroup(context)
        var initialFocusView: View? = null

        for (opt in options) {
            val isSelected = opt.id == selectedId
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isClickable = true
                minimumHeight = dp(58)
                setPadding(dp(18), dp(12), dp(18), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            val leadingIcon = opt.iconName?.let { name ->
                TvIcons.create(
                    context,
                    name,
                    19,
                    if (isSelected) TvDesignTokens.ACCENT else TvDesignTokens.ICON_PASSIVE
                ).apply {
                    (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(14)
                }
            }
            leadingIcon?.let { row.addView(it) }

            val titleView = TextView(context).apply {
                text = opt.title
                textSize = 16f
                typeface = if (isSelected) TvFonts.SEMIBOLD else TvFonts.MEDIUM
                setTextColor(if (isSelected) TvDesignTokens.ACCENT else TvDesignTokens.TEXT_PRIMARY)
            }
            val subView = if (opt.subtitle.isNotBlank()) {
                TextView(context).apply {
                    text = opt.subtitle
                    textSize = 12.5f
                    typeface = TvFonts.REGULAR
                    setTextColor(TvDesignTokens.TEXT_SECONDARY)
                    setPadding(0, dp(2), 0, 0)
                }
            } else {
                null
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, dp(14), 0)
                addView(titleView)
                subView?.let { addView(it) }
            }
            row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val checkBadge = if (isSelected) {
                val icon = TvIcons.create(context, "check", 16, TvDesignTokens.PILL_OK_FG)
                LinearLayout(context).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    background = TvDesignTokens.makePillDrawable(TvDesignTokens.PILL_OK_BG, dp(999).toFloat())
                    tag = icon
                    addView(icon)
                }
            } else {
                null
            }
            checkBadge?.let { row.addView(it) }

            TvFocusMotion.attachLuminousFocus(
                view = row,
                cornerRadiusPx = dp(11).toFloat(),
                onFocusChanged = { focused ->
                    titleView.setTextColor(
                        when {
                            focused -> TvDesignTokens.FOCUS_INK_PRIMARY
                            isSelected -> TvDesignTokens.ACCENT
                            else -> TvDesignTokens.TEXT_PRIMARY
                        }
                    )
                    titleView.typeface = if (focused || isSelected) TvFonts.SEMIBOLD else TvFonts.MEDIUM
                    subView?.setTextColor(
                        if (focused) TvDesignTokens.FOCUS_INK_SECONDARY else TvDesignTokens.TEXT_SECONDARY
                    )
                    leadingIcon?.let { icon ->
                        TvIcons.tint(
                            icon,
                            when {
                                focused -> TvDesignTokens.FOCUS_INK_PRIMARY
                                isSelected -> TvDesignTokens.ACCENT
                                else -> TvDesignTokens.ICON_PASSIVE
                            }
                        )
                    }
                    checkBadge?.let { badge ->
                        badge.background = TvDesignTokens.makePillDrawable(
                            if (focused) TvDesignTokens.FOCUS_INK_PRIMARY else TvDesignTokens.PILL_OK_BG,
                            dp(999).toFloat()
                        )
                        (badge.tag as? ImageView)?.let { chk ->
                            TvIcons.tint(chk, if (focused) TvDesignTokens.FOCUS_BG_TOP else TvDesignTokens.PILL_OK_FG)
                        }
                    }
                }
            )
            row.setOnClickListener {
                dialog.dismiss()
                if (opt.id != selectedId) {
                    onSelected(opt)
                }
            }
            group.addGroupedRow(row)
            if (isSelected) initialFocusView = row
        }

        listContainer.addView(group)
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(listContainer)
        }
        val maxListHeight = (context.resources.displayMetrics.heightPixels * 0.62f).toInt()
        card.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        dialog.setContentView(card)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.72f)
            val widthPx = minOf(dp(580), (context.resources.displayMetrics.widthPixels * 0.72f).toInt())
            val estHeight = dp(115) + options.size * dp(64)
            val heightPx = if (estHeight > maxListHeight + dp(120)) {
                maxListHeight + dp(120)
            } else {
                ViewGroup.LayoutParams.WRAP_CONTENT
            }
            setLayout(widthPx, heightPx)
        }
        dialog.show()
        (initialFocusView ?: group.getChildAt(0))?.post {
            (initialFocusView ?: group.getChildAt(0))?.requestFocus()
        }
    }
}
