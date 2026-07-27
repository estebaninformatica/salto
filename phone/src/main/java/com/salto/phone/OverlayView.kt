package com.salto.phone

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import com.salto.core.BodyState
import com.salto.core.Lm
import com.salto.core.PoseSnapshot
import kotlin.math.abs

/**
 * Draws the tracked body on top of the camera preview, plus meters for what the detector currently
 * thinks the body is doing. It is the phone's feedback that the tracking is actually working —
 * the player can stand in front of the phone and see themselves recognised before starting.
 */
class OverlayView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    /** Aspect ratio (w/h) of the analysed camera frames, so the skeleton lines up with the image. */
    var sourceAspect: Float = 0.75f

    private var snapshot: PoseSnapshot? = null
    private var body: BodyState = BodyState()
    private var label: String? = null
    private var labelAtMs = 0L

    private val bone = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 10f
    }
    private val joint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val meter = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    fun update(snapshot: PoseSnapshot?, body: BodyState, newLabel: String?) {
        this.snapshot = snapshot
        this.body = body
        if (newLabel != null) {
            label = newLabel
            labelAtMs = SystemClock.elapsedRealtime()
        }
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        val snap = snapshot
        val now = SystemClock.elapsedRealtime()

        // cover-fit the analysis frame onto the preview area
        val viewAspect = width.toFloat() / height.toFloat()
        val drawW: Float
        val drawH: Float
        if (viewAspect > sourceAspect) {
            drawW = width.toFloat()
            drawH = width / sourceAspect
        } else {
            drawH = height.toFloat()
            drawW = height * sourceAspect
        }
        val offX = (width - drawW) / 2f
        val offY = (height - drawH) / 2f

        if (snap != null && body.tracked) {
            val tint = when {
                body.isAirborne -> 0xFFFFE24A.toInt()
                body.isCrouching -> 0xFFFFB020.toInt()
                body.isOnOneLeg -> 0xFF7CFF4A.toInt()
                abs(body.leanX) > 0.5f -> 0xFFFF9BE0.toInt()
                else -> 0xFF22E7FF.toInt()
            }
            fun px(i: Int) = offX + snap.x(i) * drawW
            fun py(i: Int) = offY + snap.y(i) * drawH

            bone.color = tint
            bone.strokeWidth = 12f
            for ((a, b) in Lm.BONES) {
                if (snap.v(a) < 0.25f || snap.v(b) < 0.25f) continue
                canvas.drawLine(px(a), py(a), px(b), py(b), bone)
            }
            for (i in intArrayOf(
                Lm.LEFT_SHOULDER, Lm.RIGHT_SHOULDER, Lm.LEFT_ELBOW, Lm.RIGHT_ELBOW,
                Lm.LEFT_WRIST, Lm.RIGHT_WRIST, Lm.LEFT_HIP, Lm.RIGHT_HIP,
                Lm.LEFT_KNEE, Lm.RIGHT_KNEE, Lm.LEFT_ANKLE, Lm.RIGHT_ANKLE,
            )) {
                if (snap.v(i) < 0.25f) continue
                canvas.drawCircle(px(i), py(i), 8f, joint)
            }
            if (snap.v(Lm.NOSE) > 0.25f) {
                bone.strokeWidth = 8f
                canvas.drawCircle(px(Lm.NOSE), py(Lm.NOSE), 26f, bone)
            }
        }

        drawMeters(canvas)

        val shown = label
        if (shown != null && now - labelAtMs < 800L) {
            val a = 1f - (now - labelAtMs) / 800f
            text.textSize = height * 0.055f
            text.color = (0x00FFFFFF or ((255 * a).toInt() shl 24))
            canvas.drawText(shown, width / 2f, height * 0.42f, text)
        }

        if (!body.tracked) {
            text.textSize = height * 0.026f
            text.color = 0xCCFFFFFF.toInt()
            canvas.drawText("Apoyá el celu y alejate 2-3 metros", width / 2f, height * 0.58f, text)
        }
        postInvalidateOnAnimation()
    }

    private fun drawMeters(canvas: Canvas) {
        val w = width * 0.035f
        val h = height * 0.16f
        val gap = w * 0.7f
        var x = width - w - gap
        val bottom = height * 0.86f

        fun bar(value: Float, color: Int, tag: String) {
            val rect = RectF(x, bottom - h, x + w, bottom)
            meter.color = 0x55000000
            canvas.drawRoundRect(rect, w / 2f, w / 2f, meter)
            val filled = RectF(x, bottom - h * value.coerceIn(0f, 1f), x + w, bottom)
            meter.color = color
            canvas.drawRoundRect(filled, w / 2f, w / 2f, meter)
            text.textSize = w * 0.62f
            text.color = 0xCCFFFFFF.toInt()
            canvas.drawText(tag, x + w / 2f, bottom + w, text)
            x -= (w + gap)
        }

        bar(body.air, 0xFFFFE24A.toInt(), "SLT")
        bar(body.crouch, 0xFFFFB020.toInt(), "AGA")
        bar(abs(body.leanX), 0xFFFF9BE0.toInt(), "LAD")
        bar(if (body.isOnOneLeg) 1f else 0f, 0xFF7CFF4A.toInt(), "PIE")
        bar(maxOf(body.reachLeft, body.reachRight), 0xFF22E7FF.toInt(), "PIÑ")
    }
}
