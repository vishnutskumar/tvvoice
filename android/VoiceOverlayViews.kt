package local.tvvoice

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.view.View
import android.widget.LinearLayout
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

internal enum class VoiceStage { READY, RECORDING, WAITING, RESULT, RETRY }

/** Bottom-right radial vignette container for the translucent TV Voice overlay. */
internal class CornerOverlayLayout(context: Context) : LinearLayout(context) {
    private val shade = Paint().apply {
        shader = RadialGradient(
            0f,
            0f,
            1f,
            intArrayOf(0xf0101420.toInt(), 0xdb101420.toInt(), 0x00101420),
            floatArrayOf(0f, 0.78f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    init {
        setWillNotDraw(false)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.translate(width.toFloat(), height.toFloat())
        canvas.scale(width.toFloat(), height.toFloat())
        canvas.drawRect(-1f, -1f, 0f, 0f, shade)
        canvas.restore()
    }
}

/** Zero-allocation canvas waveform & status indicator for TV Voice overlay states. */
internal class VoiceWaveView(context: Context) : View(context) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val ribbon = Path()
    private val spectrum: Shader = SweepGradient(
        0f,
        0f,
        intArrayOf(0xff83f9df.toInt(), 0xff7ddaff.toInt(), 0xffaa99ff.toInt(), 0xff83f9df.toInt()),
        null
    )

    var stage: VoiceStage = VoiceStage.READY
    var target: Float = 0f
    var level: Float = 0f
    private var previous: Long = 0L

    fun sample(amplitude: Float) {
        if (stage != VoiceStage.RECORDING) return
        target = amplitude
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.translate(width / 2f, height / 2f)
        val unit = width / 56f
        canvas.scale(unit, unit)
        val motion = ValueAnimator.areAnimatorsEnabled()
        val now = drawingTime
        val elapsed = minOf(100L, now - previous).toFloat()
        previous = now
        val response = if (target > level) 18f else 95f
        level += ((target - level) * (1.0 - exp((-elapsed / response).toDouble()))).toFloat()
        var phase = if (motion) (now % 2000L) * 0.003141593f else 0f
        ink.shader = spectrum
        ink.strokeWidth = 3.5f

        when (stage) {
            VoiceStage.WAITING -> {
                canvas.rotate(phase * 57.29578f)
                canvas.drawArc(-16f, -16f, 16f, 16f, 0f, 245f, false, ink)
                canvas.drawArc(-16f, -16f, 16f, 16f, 275f, 35f, false, ink)
            }

            VoiceStage.RETRY -> {
                ink.shader = null
                ink.color = 0xffffc38a.toInt()
                canvas.drawCircle(0f, 0f, 17f, ink)
                canvas.drawLine(0f, -8f, 0f, 2f, ink)
                canvas.drawPoint(0f, 9f, ink)
            }

            VoiceStage.RESULT -> {
                canvas.drawCircle(0f, 0f, 18f, ink)
                canvas.drawLine(-8f, 0f, -2f, 6f, ink)
                canvas.drawLine(-2f, 6f, 9f, -6f, ink)
            }

            VoiceStage.READY, VoiceStage.RECORDING -> {
                val voice = if (stage == VoiceStage.RECORDING) level else 0f
                phase *= voice
                if (voice > 0.02f) {
                    ink.strokeWidth = 2.6f
                    ink.alpha = 255
                    for (i in -2..2) {
                        val height = voice * (8f - 2.4f * abs(i))
                        canvas.drawLine(i * 4.5f, -height, i * 4.5f, height, ink)
                    }
                }
                for (strand in 0..1) {
                    ink.alpha = if (strand == 0) 155 else 255
                    ink.strokeWidth = if (strand == 0) 2.4f else 3.8f
                    ribbon.rewind()
                    for (i in 0..64) {
                        val angle = i * PI / 32.0
                        val ripple = sin(angle * 3.0 + phase + strand * PI)
                        val radius = 13.0 + voice * 7.0 + ripple * (1.2 + voice * 4.5)
                        val x = (cos(angle) * radius).toFloat()
                        val y = (sin(angle) * radius).toFloat()
                        if (i == 0) ribbon.moveTo(x, y) else ribbon.lineTo(x, y)
                    }
                    ribbon.close()
                    canvas.drawPath(ribbon, ink)
                }
            }
        }
        if (motion && (stage == VoiceStage.RECORDING || stage == VoiceStage.WAITING)) {
            postInvalidateOnAnimation()
        }
    }
}
