package top.msfxp.yisuan.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import top.msfxp.yisuan.OverlayArrowView
import top.msfxp.yisuan.R
import top.msfxp.yisuan.core.EngineInfo

/** 悬浮窗与箭头覆盖层 UI 控制器。 */
class OverlayController(
    private val context: Context,
    private val onToggleRun: () -> Unit,
    private val onClose: () -> Unit,
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var arrowView: OverlayArrowView? = null
    private var panelView: View? = null
    private var panelParams: WindowManager.LayoutParams? = null

    private var statusDot: View? = null
    private var tvHeader: TextView? = null
    private var tvCpu: TextView? = null
    private var tvWinRate: TextView? = null
    private var tvMate: TextView? = null
    private var btnStartPause: TextView? = null

    val isAttached: Boolean
        get() = panelView != null

    fun attach() {
        if (panelView != null) return
        val overlayType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

        val arrow = OverlayArrowView(context)
        val arrowParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
        }
        windowManager.addView(arrow, arrowParams)
        arrowView = arrow

        val panel = LayoutInflater.from(context).inflate(R.layout.overlay_panel, null)
        val panelWidthPx = (228 * context.resources.displayMetrics.density).toInt()
        val pParams = WindowManager.LayoutParams(
            panelWidthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 100
        }
        windowManager.addView(panel, pParams)
        panelView = panel
        panelParams = pParams

        statusDot = panel.findViewById(R.id.statusDot)
        tvHeader = panel.findViewById(R.id.tvHeader)
        tvCpu = panel.findViewById(R.id.tvCpu)
        tvWinRate = panel.findViewById(R.id.tvWinRate)
        tvMate = panel.findViewById(R.id.tvMate)
        btnStartPause = panel.findViewById(R.id.btnStartPause)
        val btnClose: TextView = panel.findViewById(R.id.btnClose)
        val dragHandle: View = panel.findViewById(R.id.dragHandle)

        setRunning(false)
        setupDrag(dragHandle)
        attachPressFeedback(btnStartPause)
        attachPressFeedback(btnClose)

        btnStartPause?.setOnClickListener { onToggleRun() }
        btnClose.setOnClickListener { onClose() }
    }

    fun detach() {
        panelView?.let { runCatching { windowManager.removeView(it) } }
        arrowView?.let { runCatching { windowManager.removeView(it) } }
        panelView = null
        arrowView = null
        panelParams = null
    }

    fun setRunning(running: Boolean) {
        mainHandler.post {
            btnStartPause?.text = if (running) "暂停" else "开始"
            btnStartPause?.backgroundTintList = ColorStateList.valueOf(
                Color.parseColor(if (running) "#FF3B30" else "#007AFF"),
            )
            if (!running) {
                statusDot?.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#8E8E93"))
            }
        }
    }

    fun setHeader(text: String) {
        val dotColor = when {
            text.contains("思考") || text.contains("识别") -> "#FF9500"
            text.contains("落子") || text.contains("就绪") || text.contains("绝杀") -> "#34C759"
            text.startsWith("等黑") || text.startsWith("等红") || text.startsWith("推荐") -> "#007AFF"
            text.contains("异常") || text.contains("未") -> "#FF3B30"
            else -> "#8E8E93"
        }
        mainHandler.post {
            tvHeader?.text = text
            statusDot?.backgroundTintList = ColorStateList.valueOf(Color.parseColor(dotColor))
        }
    }

    fun updateEval(info: EngineInfo) {
        val wr = info.winRatePercent()
        val wrText = "胜率 ${wr}%"
        val wrColor = when {
            wr >= 55f -> Color.parseColor("#248A3D")
            wr <= 45f -> Color.parseColor("#D70015")
            else -> Color.parseColor("#1D1D1F")
        }
        val mate = info.mate
        val mateText = when {
            mate == null -> ""
            mate > 0 -> "绝杀${mate}步"
            else -> "被杀${-mate}步"
        }
        val mateColor = if (mate != null && mate < 0) Color.parseColor("#D70015") else Color.parseColor("#C93400")
        mainHandler.post {
            tvWinRate?.text = wrText
            tvWinRate?.setTextColor(wrColor)
            tvMate?.text = mateText
            tvMate?.setTextColor(mateColor)
        }
    }

    fun updateCpu(percent: Int) {
        mainHandler.post {
            tvCpu?.text = "CPU ${percent}%"
        }
    }

    fun showArrow(x1: Float, y1: Float, x2: Float, y2: Float, cellSize: Float) {
        arrowView?.showArrow(x1, y1, x2, y2, cellSize)
    }

    fun clearArrow(fadeOut: Boolean = false) {
        arrowView?.clearArrow(fadeOut)
    }

    private fun attachPressFeedback(view: View?) {
        view?.setOnTouchListener { v, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> v.alpha = 0.70f
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.alpha = 1.0f
            }
            false
        }
    }

    private fun setupDrag(handle: View) {
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        val dm = context.resources.displayMetrics
        handle.setOnTouchListener { _, event ->
            val params = panelParams ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val pw = panelView?.width?.takeIf { it > 0 } ?: params.width
                    val ph = panelView?.height?.takeIf { it > 0 } ?: 120
                    val maxX = (dm.widthPixels - pw).coerceAtLeast(0)
                    val maxY = (dm.heightPixels - ph).coerceAtLeast(0)
                    params.x = (initX + (event.rawX - touchX).toInt()).coerceIn(0, maxX)
                    params.y = (initY + (event.rawY - touchY).toInt()).coerceIn(0, maxY)
                    windowManager.updateViewLayout(panelView, params)
                    true
                }
                else -> false
            }
        }
    }
}
