package com.cnp.mycam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

enum class MyCamIcon {
    MIRROR,
    FLASH,
    SWITCH_CAMERA,
    ORIENTATION,
    SETTINGS,
}

class MyCamIconButton(
    context: Context,
    private val icon: MyCamIcon,
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    var active: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    init {
        isClickable = true
        isFocusable = true
        contentDescription = when (icon) {
            MyCamIcon.MIRROR -> "좌우반전"
            MyCamIcon.FLASH -> "플래시"
            MyCamIcon.SWITCH_CAMERA -> "앞뒤 카메라 전환"
            MyCamIcon.ORIENTATION -> "가로 세로 전환"
            MyCamIcon.SETTINGS -> "설정"
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = 56.dp()
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width, height).toFloat() * 0.67f
        val cx = width / 2f
        val cy = height / 2f
        val color = if (active) Color.rgb(45, 212, 191) else Color.WHITE
        paint.reset()
        paint.isAntiAlias = true
        paint.color = color
        paint.alpha = if (isPressed) 190 else 255
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeWidth = 2.4f.dp()
        paint.style = Paint.Style.STROKE
        paint.setShadowLayer(5f.dp(), 0f, 1.5f.dp(), Color.argb(180, 0, 0, 0))

        when (icon) {
            MyCamIcon.MIRROR -> drawMirror(canvas, cx, cy, size)
            MyCamIcon.FLASH -> drawFlash(canvas, cx, cy, size)
            MyCamIcon.SWITCH_CAMERA -> drawCameraSwitch(canvas, cx, cy, size)
            MyCamIcon.ORIENTATION -> drawOrientation(canvas, cx, cy, size)
            MyCamIcon.SETTINGS -> drawSettings(canvas, cx, cy, size)
        }
    }

    private fun drawMirror(canvas: Canvas, cx: Float, cy: Float, size: Float) {
        val top = cy - size * 0.24f
        val bottom = cy + size * 0.24f
        canvas.drawLine(cx, top, cx, bottom, paint)

        path.reset()
        path.moveTo(cx - size * 0.07f, top)
        path.lineTo(cx - size * 0.31f, cy)
        path.lineTo(cx - size * 0.07f, bottom)
        path.close()
        canvas.drawPath(path, paint)

        path.reset()
        path.moveTo(cx + size * 0.07f, top)
        path.lineTo(cx + size * 0.31f, cy)
        path.lineTo(cx + size * 0.07f, bottom)
        path.close()
        canvas.drawPath(path, paint)
    }

    private fun drawFlash(canvas: Canvas, cx: Float, cy: Float, size: Float) {
        path.reset()
        path.moveTo(cx + size * 0.06f, cy - size * 0.34f)
        path.lineTo(cx - size * 0.17f, cy + size * 0.02f)
        path.lineTo(cx + size * 0.02f, cy + size * 0.02f)
        path.lineTo(cx - size * 0.08f, cy + size * 0.34f)
        path.lineTo(cx + size * 0.22f, cy - size * 0.08f)
        path.lineTo(cx + size * 0.04f, cy - size * 0.08f)
        path.close()
        paint.style = Paint.Style.FILL_AND_STROKE
        canvas.drawPath(path, paint)
    }

    private fun drawCameraSwitch(canvas: Canvas, cx: Float, cy: Float, size: Float) {
        val body = RectF(cx - size * 0.28f, cy - size * 0.16f, cx + size * 0.28f, cy + size * 0.18f)
        canvas.drawRoundRect(body, 6f.dp(), 6f.dp(), paint)
        canvas.drawCircle(cx, cy + size * 0.02f, size * 0.09f, paint)

        drawArrow(canvas, cx - size * 0.25f, cy - size * 0.26f, cx + size * 0.14f, cy - size * 0.26f, true)
        drawArrow(canvas, cx + size * 0.25f, cy + size * 0.30f, cx - size * 0.14f, cy + size * 0.30f, false)
    }

    private fun drawArrow(canvas: Canvas, startX: Float, startY: Float, endX: Float, endY: Float, right: Boolean) {
        canvas.drawLine(startX, startY, endX, endY, paint)
        val dir = if (right) 1f else -1f
        canvas.drawLine(endX, endY, endX - dir * 7f.dp(), endY - 5f.dp(), paint)
        canvas.drawLine(endX, endY, endX - dir * 7f.dp(), endY + 5f.dp(), paint)
    }

    private fun drawOrientation(canvas: Canvas, cx: Float, cy: Float, size: Float) {
        val landscape = RectF(cx - size * 0.34f, cy - size * 0.12f, cx + size * 0.10f, cy + size * 0.16f)
        val portrait = RectF(cx - size * 0.03f, cy - size * 0.30f, cx + size * 0.25f, cy + size * 0.24f)
        canvas.drawRoundRect(landscape, 5f.dp(), 5f.dp(), paint)
        canvas.drawRoundRect(portrait, 5f.dp(), 5f.dp(), paint)

        drawArrow(canvas, cx - size * 0.26f, cy - size * 0.26f, cx + size * 0.12f, cy - size * 0.26f, true)
        drawArrow(canvas, cx + size * 0.26f, cy + size * 0.30f, cx - size * 0.12f, cy + size * 0.30f, false)
    }

    private fun drawSettings(canvas: Canvas, cx: Float, cy: Float, size: Float) {
        canvas.drawCircle(cx, cy, size * 0.17f, paint)
        canvas.drawCircle(cx, cy, size * 0.07f, paint)
        for (i in 0 until 8) {
            val angle = (Math.PI * 2.0 * i / 8.0).toFloat()
            val inner = size * 0.24f
            val outer = size * 0.32f
            canvas.drawLine(
                cx + cos(angle) * inner,
                cy + sin(angle) * inner,
                cx + cos(angle) * outer,
                cy + sin(angle) * outer,
                paint,
            )
        }
    }

    private fun Int.dp(): Int = (this * resources.displayMetrics.density).toInt()
    private fun Float.dp(): Float = this * resources.displayMetrics.density
}
