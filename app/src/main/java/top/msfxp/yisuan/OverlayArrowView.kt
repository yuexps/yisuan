package top.msfxp.yisuan

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** 全屏透明推荐着法箭头层。 */
class OverlayArrowView(context: Context) : View(context) {

    private var srcX = 0f
    private var srcY = 0f
    private var dstX = 0f
    private var dstY = 0f
    private var cellRadius = 48f
    private var hasArrow = false
    private var animAlpha = 0f
    private val arrowPath = Path()
    private var alphaAnimator: ValueAnimator? = null

    private val srcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0D6EFD")
        style = Paint.Style.STROKE
        strokeWidth = 8f
    }

    private val dstPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#198754")
        style = Paint.Style.STROKE
        strokeWidth = 8f
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0D6EFD")
        style = Paint.Style.STROKE
        strokeWidth = 10f
        strokeCap = Paint.Cap.ROUND
    }

    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0D6EFD")
        style = Paint.Style.FILL
    }

    fun showArrow(x1: Float, y1: Float, x2: Float, y2: Float, dx: Float) {
        post {
            val wasVisible = hasArrow && animAlpha > 0.5f
            cancelAnimator()
            srcX = x1
            srcY = y1
            dstX = x2
            dstY = y2
            cellRadius = (dx * 0.43f).coerceIn(28f, 70f)
            hasArrow = true
            if (wasVisible) {
                animAlpha = 1f
                invalidate()
            } else {
                startAlphaAnim(from = animAlpha, to = 1f, durationMs = 160L, hideOnEnd = false)
            }
        }
    }

    fun clearArrow(fadeOut: Boolean = false) {
        post {
            if (!hasArrow) return@post
            cancelAnimator()
            if (fadeOut && animAlpha > 0.05f) {
                startAlphaAnim(from = animAlpha, to = 0f, durationMs = 200L, hideOnEnd = true)
            } else {
                hasArrow = false
                animAlpha = 0f
                invalidate()
            }
        }
    }

    private fun startAlphaAnim(from: Float, to: Float, durationMs: Long, hideOnEnd: Boolean) {
        animAlpha = from
        val animator = ValueAnimator.ofFloat(from, to).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                animAlpha = it.animatedValue as Float
                invalidate()
            }
            if (hideOnEnd) {
                addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                    }
                    override fun onAnimationEnd(animation: Animator) {
                        if (!cancelled) {
                            hasArrow = false
                            animAlpha = 0f
                            invalidate()
                        }
                    }
                })
            }
        }
        alphaAnimator = animator
        animator.start()
    }

    private fun cancelAnimator() {
        alphaAnimator?.cancel()
        alphaAnimator = null
    }

    override fun onDetachedFromWindow() {
        cancelAnimator()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!hasArrow || animAlpha <= 0.01f) return

        val ringAlpha = (230 * animAlpha).toInt().coerceIn(0, 255)
        val lineAlpha = (204 * animAlpha).toInt().coerceIn(0, 255)
        srcPaint.alpha = ringAlpha
        dstPaint.alpha = ringAlpha
        linePaint.alpha = lineAlpha
        headPaint.alpha = ringAlpha

        canvas.drawCircle(srcX, srcY, cellRadius, srcPaint)
        canvas.drawCircle(dstX, dstY, cellRadius, dstPaint)

        val dist = hypot((dstX - srcX).toDouble(), (dstY - srcY).toDouble()).toFloat()
        val gap = dist - 2f * cellRadius
        if (gap <= 6f) return

        val angle = atan2((dstY - srcY).toDouble(), (dstX - srcX).toDouble())
        val startX = srcX + (cellRadius * cos(angle)).toFloat()
        val startY = srcY + (cellRadius * sin(angle)).toFloat()
        val endX = dstX - (cellRadius * cos(angle)).toFloat()
        val endY = dstY - (cellRadius * sin(angle)).toFloat()

        val arrowLen = (gap * 0.65f).coerceIn(10f, 30f)
        if (gap > arrowLen * 0.9f) {
            canvas.drawLine(startX, startY, endX, endY, linePaint)
        }

        val arrowAngle = Math.toRadians(28.0)
        val p1x = endX - (arrowLen * cos(angle - arrowAngle)).toFloat()
        val p1y = endY - (arrowLen * sin(angle - arrowAngle)).toFloat()
        val p2x = endX - (arrowLen * cos(angle + arrowAngle)).toFloat()
        val p2y = endY - (arrowLen * sin(angle + arrowAngle)).toFloat()

        arrowPath.reset()
        arrowPath.moveTo(endX, endY)
        arrowPath.lineTo(p1x, p1y)
        arrowPath.lineTo(p2x, p2y)
        arrowPath.close()
        canvas.drawPath(arrowPath, headPaint)
    }
}
