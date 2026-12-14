package top.msfxp.yisuan

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** 全屏透明不拦截触摸的推荐着法箭头覆盖层（外圈避开棋子文字区）。 */
class OverlayArrowView(context: Context) : View(context) {

    private var srcX = 0f
    private var srcY = 0f
    private var dstX = 0f
    private var dstY = 0f
    private var cellRadius = 48f
    private var hasArrow = false

    private val srcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E60D6EFD")
        style = Paint.Style.STROKE
        strokeWidth = 8f
    }

    private val dstPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E6198754")
        style = Paint.Style.STROKE
        strokeWidth = 8f
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC0D6EFD")
        style = Paint.Style.STROKE
        strokeWidth = 10f
        strokeCap = Paint.Cap.ROUND
    }

    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E60D6EFD")
        style = Paint.Style.FILL
    }

    fun showArrow(x1: Float, y1: Float, x2: Float, y2: Float, dx: Float) {
        post {
            animate().cancel()
            alpha = 1f
            srcX = x1
            srcY = y1
            dstX = x2
            dstY = y2
            cellRadius = (dx * 0.43f).coerceIn(28f, 70f)
            hasArrow = true
            invalidate()
        }
    }

    fun clearArrow(fadeOut: Boolean = false) {
        post {
            if (!hasArrow) return@post
            animate().cancel()
            if (fadeOut) {
                animate()
                    .alpha(0f)
                    .setDuration(180L)
                    .withEndAction {
                        hasArrow = false
                        alpha = 1f
                        invalidate()
                    }
                    .start()
            } else {
                hasArrow = false
                alpha = 1f
                invalidate()
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!hasArrow) return

        // 在起止棋子外缘画空心环，避免遮挡棋子中心汉字影响识别
        canvas.drawCircle(srcX, srcY, cellRadius, srcPaint)
        canvas.drawCircle(dstX, dstY, cellRadius, dstPaint)

        val angle = atan2((dstY - srcY).toDouble(), (dstX - srcX).toDouble())
        val startX = srcX + (cellRadius * cos(angle)).toFloat()
        val startY = srcY + (cellRadius * sin(angle)).toFloat()
        val endX = dstX - (cellRadius * cos(angle)).toFloat()
        val endY = dstY - (cellRadius * sin(angle)).toFloat()

        canvas.drawLine(startX, startY, endX, endY, linePaint)

        val arrowLen = 30f
        val arrowAngle = Math.toRadians(28.0)
        val p1x = endX - (arrowLen * cos(angle - arrowAngle)).toFloat()
        val p1y = endY - (arrowLen * sin(angle - arrowAngle)).toFloat()
        val p2x = endX - (arrowLen * cos(angle + arrowAngle)).toFloat()
        val p2y = endY - (arrowLen * sin(angle + arrowAngle)).toFloat()

        val path = Path().apply {
            moveTo(endX, endY)
            lineTo(p1x, p1y)
            lineTo(p2x, p2y)
            close()
        }
        canvas.drawPath(path, headPaint)
    }
}
