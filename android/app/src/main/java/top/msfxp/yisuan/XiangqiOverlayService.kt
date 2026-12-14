package top.msfxp.yisuan

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

/** 前台悬浮服务：纯自动模式，紧凑悬浮窗带实时日志与单个开始/暂停按钮。 */
class XiangqiOverlayService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private lateinit var windowManager: WindowManager
    private lateinit var vision: BoardVision
    private lateinit var engine: PikafishEngine

    private var arrowView: OverlayArrowView? = null
    private var panelView: View? = null
    private var panelParams: WindowManager.LayoutParams? = null

    private var tvHeader: TextView? = null
    private var tvWinRate: TextView? = null
    private var tvMate: TextView? = null
    private var btnStartPause: TextView? = null

    private var gameJob: Job? = null
    private var cachedGrid: BoardGrid? = null

    @Volatile
    private var startMyTurn = true
    @Volatile
    private var useShizukuMode = true
    @Volatile
    private var moveTimeMs = 1500
    @Volatile
    private var threads = 4
    @Volatile
    private var hashMb = 256

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        vision = BoardVision(this)
        engine = PikafishEngine(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) return START_NOT_STICKY

        moveTimeMs = intent.getIntExtra(EXTRA_MOVE_TIME_MS, 1500)
        threads = intent.getIntExtra(EXTRA_THREADS, 4)
        hashMb = intent.getIntExtra(EXTRA_HASH_MB, 256)
        startMyTurn = intent.getBooleanExtra(EXTRA_START_MY_TURN, true)
        useShizukuMode = intent.getBooleanExtra(EXTRA_USE_SHIZUKU, true)

        if (intent.action == ACTION_UPDATE_CONFIG && panelView != null) {
            serviceScope.launch {
                engine.configure(threads = threads, hashMb = hashMb)
                val modeName = if (useShizukuMode) "Stellar" else "无障碍"
                appendLog("参数更新: $modeName ${threads}核/${hashMb}M ${moveTimeMs / 1000f}s")
            }
            return START_NOT_STICKY
        }

        startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)

        if (panelView == null) {
            setupOverlays()
        }
        isServiceRunning = true

        serviceScope.launch {
            updateHeader("加载中...")
            try {
                engine.start(threads = threads, hashMb = hashMb)
                updateHeader("就绪")
                appendLog("引擎就绪 (${threads}核/${hashMb}M)")
            } catch (e: Exception) {
                updateHeader("引擎异常")
                appendLog("启动失败: ${e.message}")
            }
        }

        return START_NOT_STICKY
    }

    private fun setupOverlays() {
        val overlayType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

        val arrow = OverlayArrowView(this)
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

        val panel = LayoutInflater.from(this).inflate(R.layout.overlay_panel, null)
        val panelWidthPx = (220 * resources.displayMetrics.density).toInt()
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

        tvHeader = panel.findViewById(R.id.tvHeader)
        tvWinRate = panel.findViewById(R.id.tvWinRate)
        tvMate = panel.findViewById(R.id.tvMate)
        btnStartPause = panel.findViewById(R.id.btnStartPause)
        val btnClose: TextView = panel.findViewById(R.id.btnClose)
        val dragHandle: View = panel.findViewById(R.id.dragHandle)

        setRunningVisual(false)
        setupDrag(dragHandle)
        attachPressFeedback(btnStartPause)
        attachPressFeedback(btnClose)

        btnStartPause?.setOnClickListener {
            if (gameJob?.isActive == true) stopGameLoop() else startGameLoop()
        }
        btnClose.setOnClickListener { stopSelf() }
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
        val dm = resources.displayMetrics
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

    private fun setRunningVisual(running: Boolean) {
        mainHandler.post {
            btnStartPause?.text = if (running) "暂停" else "开始"
            btnStartPause?.backgroundTintList = ColorStateList.valueOf(
                Color.parseColor(if (running) "#DC3545" else "#198754"),
            )
        }
    }

    private fun startGameLoop() {
        val ready = if (useShizukuMode) ShizukuBridge.isGranted() else AutoClickService.isAvailable()
        if (!ready) {
            updateHeader(if (useShizukuMode) "Stellar未授权" else "无障碍未开")
            appendLog(if (useShizukuMode) "请先在主界面授权 Stellar" else "请先在主界面开启无障碍")
            return
        }
        setRunningVisual(true)
        gameJob = serviceScope.launch {
            try {
                engine.newGame()
                cachedGrid = null
                arrowView?.clearArrow()
                updateHeader("识别棋盘...")
                appendLog("开始接管 (${if (useShizukuMode) "Stellar/ADB" else "无障碍"})")

                val (initBoard, mySide, initGrid) = waitValidBoard() ?: return@launch
                var grid = initGrid
                val sideCn = if (mySide == 'w') "红" else "黑"
                val isInit = BoardVision.isInitialPosition(initBoard, mySide)
                var myTurn = if (isInit && mySide == 'b') false else startMyTurn
                var lastBoard = BoardVision.copyBoard(initBoard)
                val history = ArrayDeque<Array<CharArray>>()
                history.addLast(BoardVision.copyBoard(initBoard))

                val firstMover = if (myTurn) mySide else if (mySide == 'w') 'b' else 'w'
                var baseFen = BoardVision.boardToFen(initBoard, firstMover, mySide)
                val moveHistory = ArrayList<String>()
                appendLog("识别成功:${sideCn}方 ${BoardVision.countPieces(initBoard)}子")

                while (isActive) {
                    if (myTurn) {
                        val outcome = thinkAndAct(lastBoard, mySide, grid, baseFen, moveHistory)
                        val moved = outcome.board ?: break
                        if (outcome.gameEnded) {
                            updateHeader("已绝杀")
                            appendLog("一步绝杀，对局结束")
                            break
                        }

                        if (outcome.usedMove != null) {
                            val (src, dst) = BoardVision.uciToScreenCells(outcome.usedMove, mySide)
                            val expected = applyScreenMove(lastBoard, src, dst)
                            when {
                                BoardVision.boardsEqual(moved, expected) -> moveHistory.add(outcome.usedMove)
                                outcome.nextMyTurn -> {
                                    val oppUci = BoardVision.inferUciMove(expected, moved, mySide)
                                    if (oppUci != null) {
                                        moveHistory.add(outcome.usedMove)
                                        moveHistory.add(oppUci)
                                    } else {
                                        baseFen = BoardVision.boardToFen(moved, mySide, mySide)
                                        moveHistory.clear()
                                    }
                                }
                                else -> {
                                    val oppSide = if (mySide == 'w') 'b' else 'w'
                                    baseFen = BoardVision.boardToFen(moved, oppSide, mySide)
                                    moveHistory.clear()
                                }
                            }
                        } else if (!BoardVision.boardsEqual(moved, lastBoard)) {
                            baseFen = BoardVision.boardToFen(moved, mySide, mySide)
                            moveHistory.clear()
                        }

                        lastBoard = moved
                        history.addLast(BoardVision.copyBoard(moved))
                        if (history.size > 8) history.removeFirst()
                        myTurn = outcome.nextMyTurn
                    } else {
                        updateHeader("等对方(${sideCn})")
                        val (next, newGrid) = waitOpponentMove(lastBoard, mySide, grid, history)
                        if (next == null) break
                        if (newGrid != null) {
                            grid = newGrid
                            cachedGrid = newGrid
                        }
                        val oppUci = BoardVision.inferUciMove(lastBoard, next, mySide)
                        if (oppUci != null) {
                            moveHistory.add(oppUci)
                        } else {
                            baseFen = BoardVision.boardToFen(next, mySide, mySide)
                            moveHistory.clear()
                        }
                        lastBoard = next
                        history.addLast(BoardVision.copyBoard(next))
                        if (history.size > 8) history.removeFirst()
                        myTurn = true
                    }
                }
            } catch (_: Exception) {
                updateHeader("已停止")
            } finally {
                setRunningVisual(false)
            }
        }
    }

    private fun stopGameLoop() {
        gameJob?.cancel()
        gameJob = null
        engine.stopSearch()
        arrowView?.clearArrow()
        setRunningVisual(false)
        updateHeader("已暂停")
        appendLog("已手动暂停")
    }

    private data class MoveOutcome(
        val board: Array<CharArray>?,
        val nextMyTurn: Boolean,
        val usedMove: String?,
        val gameEnded: Boolean = false,
    )

    private suspend fun thinkAndAct(
        boardInput: Array<CharArray>,
        side: Char,
        grid: BoardGrid,
        baseFen: String,
        moveHistory: MutableList<String>,
    ): MoveOutcome {
        var board = boardInput
        var curFen = BoardVision.boardToFen(board, side, side)
        updateHeader("思考中...")

        val useHist = moveHistory.isNotEmpty()
        val actualMoveMs = (moveTimeMs * Random.nextDouble(0.8, 1.2)).toInt().coerceAtLeast(250)
        var info = engine.searchBestMove(
            fen = if (useHist) baseFen else curFen,
            moveTimeMs = actualMoveMs,
            moves = if (useHist) moveHistory else emptyList(),
        ) { live ->
            updateEvalInfo(live)
        }

        // 若返回无着法，先排除历史步序错位或吃子/将军动画残影帧导致的临时非法局面
        if (info.bestMove == null && useHist) {
            moveHistory.clear()
            info = engine.searchBestMove(fen = curFen, moveTimeMs = actualMoveMs) { live ->
                updateEvalInfo(live)
            }
        }
        if (info.bestMove == null) {
            delay(600)
            val retryBmp = captureScreen()
            if (retryBmp != null) {
                val (rb, _) = vision.recognizeBoard(retryBmp, grid)
                retryBmp.recycle()
                if (BoardVision.validateBoard(rb).first) {
                    board = rb
                    curFen = BoardVision.boardToFen(board, side, side)
                    moveHistory.clear()
                    info = engine.searchBestMove(fen = curFen, moveTimeMs = actualMoveMs) { live ->
                        updateEvalInfo(live)
                    }
                }
            }
        }

        val best = info.bestMove ?: run {
            updateHeader("无着法")
            appendLog("无合法着法，对局结束")
            return MoveOutcome(null, false, null)
        }

        val moveCn = BoardVision.formatMoveCn(board, best, side)
        val wr = info.winRatePercent()
        updateHeader("落子：$moveCn")
        updateEvalInfo(info)
        updateLiveNotification(moveCn, "胜率 ${wr}%", wr.toInt().coerceIn(0, 100))
        appendLog("$moveCn($best) D${info.depth} ${wr}%")

        val (srcCell, dstCell) = BoardVision.uciToScreenCells(best, side)
        val (x1, y1) = grid.cellCenter(srcCell.first, srcCell.second)
        val (x2, y2) = grid.cellCenter(dstCell.first, dstCell.second)
        val expectedBoard = applyScreenMove(board, srcCell, dstCell)

        val ready = if (useShizukuMode) ShizukuBridge.isGranted() else AutoClickService.isAvailable()
        if (!ready) {
            appendLog("控制权限已断开，停止")
            return MoveOutcome(null, false, null)
        }

        val beforeCount = BoardVision.countPieces(board)
        var lastValidBoard: Array<CharArray>? = null

        for (attempt in 0..1) {
            arrowView?.showArrow(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), grid.dx)
            tapScreen(x1, y1)
            delay(Random.nextLong(180L, 260L))
            tapScreen(x2, y2)
            arrowView?.clearArrow(fadeOut = true)
            delay(450)

            var curBoard: Array<CharArray>? = null
            var ok = false
            for (check in 0..1) {
                val bmp = captureScreen() ?: continue
                val (b, _) = vision.recognizeBoard(bmp, grid)
                bmp.recycle()
                val (valid, _) = BoardVision.validateBoard(b)
                if (valid && BoardVision.countPieces(b) > beforeCount - 3) {
                    curBoard = b
                    ok = true
                    break
                }
                if (check == 0) delay(700)
            }

            if (ok && curBoard != null) lastValidBoard = curBoard
            if (ok && curBoard != null && !BoardVision.boardsEqual(curBoard, board)) {
                if (info.mate == 1) {
                    return MoveOutcome(curBoard, false, best, gameEnded = true)
                }
                if (!BoardVision.boardsEqual(curBoard, expectedBoard) && (
                        BoardVision.isOpponentMove(expectedBoard, curBoard, side) ||
                            BoardVision.hasOpponentPieceLeft(expectedBoard, curBoard, side)
                        )
                ) {
                    // 等 450ms 让吃子/将军特效与秒应动画落稳后再重抓干净盘面
                    delay(450)
                    val freshBmp = captureScreen()
                    if (freshBmp != null) {
                        val (fb, _) = vision.recognizeBoard(freshBmp, grid)
                        freshBmp.recycle()
                        if (BoardVision.validateBoard(fb).first) curBoard = fb
                    }
                    appendLog("对方秒应，继续计算")
                    return MoveOutcome(curBoard, true, best)
                }
                return MoveOutcome(curBoard, false, best)
            }
            if (attempt == 0) appendLog("未生效，补点一次")
        }

        appendLog("校验异常，重识当前盘面")
        delay(350)
        return MoveOutcome(lastValidBoard ?: board, true, null)
    }

    private suspend fun waitOpponentMove(
        refBoardInput: Array<CharArray>,
        mySide: Char,
        gridInput: BoardGrid,
        history: ArrayDeque<Array<CharArray>>,
    ): Pair<Array<CharArray>?, BoardGrid?> {
        var refBoard = refBoardInput
        var grid = gridInput
        var refCount = BoardVision.countPieces(refBoard)
        var stableCandidate: Array<CharArray>? = null
        var stableCount = 0
        var anomalyCandidate: Array<CharArray>? = null
        var anomalySince = 0L
        var awayFrames = 0
        var isAway = false

        while (serviceScope.isActive && gameJob?.isActive == true) {
            val pollMs = when {
                isAway -> 1000L
                useShizukuMode -> 350L
                else -> 650L
            }
            delay(pollMs)
            val bmp = captureScreen() ?: continue

            if (isAway) {
                val detected = vision.detectBoardGrid(bmp)
                if (detected == null) {
                    bmp.recycle()
                    continue
                }
                grid = detected
            }

            val (board, _) = vision.recognizeBoard(bmp, grid)
            bmp.recycle()

            val (ok, _) = BoardVision.validateBoard(board)
            if (!ok) {
                stableCandidate = null
                stableCount = 0
                anomalyCandidate = null
                awayFrames++
                if (!isAway && awayFrames >= 9) {
                    isAway = true
                    arrowView?.clearArrow()
                    updateHeader("等待返回")
                    appendLog("已离开棋盘，挂起省电")
                }
                continue
            }

            if (isAway) {
                isAway = false
                awayFrames = 0
                appendLog("已切回对局，恢复监测")
            } else {
                awayFrames = 0
            }

            if (BoardVision.boardsEqual(board, refBoard)) {
                stableCandidate = null
                stableCount = 0
                anomalyCandidate = null
                continue
            }

            if (BoardVision.countPieces(board) <= refCount - 2) {
                stableCandidate = null
                stableCount = 0
                anomalyCandidate = null
                continue
            }

            if (BoardVision.isExactOpponentMove(refBoard, board, mySide)) {
                appendLog("对方已落子")
                return Pair(board, grid)
            }

            if (!BoardVision.isOpponentMove(refBoard, board, mySide)) {
                // 命中历史盘面或棋子数增加（吃子复活）才是真正悔棋
                if (history.any { BoardVision.boardsEqual(it, board) } || BoardVision.countPieces(board) > refCount) {
                    refBoard = board
                    refCount = BoardVision.countPieces(refBoard)
                    anomalyCandidate = null
                    appendLog("检测到悔棋，已同步")
                    continue
                }
                // 对手有棋子离位但新落点因白光圈偶发漏认：连续稳定即切换我方回合，绝不死等
                if (BoardVision.hasOpponentPieceLeft(refBoard, board, mySide)) {
                    if (BoardVision.boardsEqual(stableCandidate, board)) {
                        stableCount++
                    } else {
                        stableCandidate = board
                        stableCount = 1
                    }
                    if (stableCount >= 2) {
                        appendLog("对方棋子已移动，继续思考")
                        return Pair(board, grid)
                    }
                    continue
                }
                val now = System.currentTimeMillis()
                if (BoardVision.boardsEqual(anomalyCandidate, board)) {
                    if (now - anomalySince >= 3500L) {
                        refBoard = board
                        refCount = BoardVision.countPieces(refBoard)
                        anomalyCandidate = null
                        appendLog("盘面稳定变化，已同步")
                    }
                } else {
                    anomalyCandidate = board
                    anomalySince = now
                }
                stableCandidate = null
                stableCount = 0
                continue
            }

            anomalyCandidate = null
            if (BoardVision.boardsEqual(stableCandidate, board)) {
                stableCount++
            } else {
                stableCandidate = board
                stableCount = 1
            }
            if (stableCount >= 2) {
                appendLog("对方已落子")
                return Pair(board, grid)
            }
        }
        return Pair(null, null)
    }

    private suspend fun waitValidBoard(): Triple<Array<CharArray>, Char, BoardGrid>? {
        var lastLog = ""
        while (serviceScope.isActive && gameJob?.isActive == true) {
            val bmp = captureScreen()
            if (bmp == null) {
                if (lastLog != "no_frame") {
                    appendLog("等待截屏授权(请确认无障碍已开)")
                    lastLog = "no_frame"
                }
                delay(500)
                continue
            }
            val grid = cachedGrid ?: vision.detectBoardGrid(bmp)?.also {
                cachedGrid = it
                appendLog("定位棋盘: (${it.x0.toInt()},${it.y0.toInt()}) ${it.dx.toInt()}x${it.dy.toInt()}")
            }
            if (grid == null) {
                bmp.recycle()
                if (lastLog != "no_grid") {
                    appendLog("未检测到棋盘")
                    lastLog = "no_grid"
                }
                delay(350)
                continue
            }
            val (board, _) = vision.recognizeBoard(bmp, grid)
            bmp.recycle()
            val (ok, reason) = BoardVision.validateBoard(board)
            if (!ok) {
                cachedGrid = null
                val msg = "识别中:${BoardVision.countPieces(board)}子 $reason"
                if (lastLog != msg) {
                    appendLog(msg)
                    lastLog = msg
                }
                delay(350)
                continue
            }
            val side = BoardVision.detectMySide(board) ?: continue
            return Triple(board, side, grid)
        }
        return null
    }

    private suspend fun captureScreen(): Bitmap? {
        return if (useShizukuMode) {
            ShizukuBridge.captureScreen()
        } else {
            AutoClickService.instance?.takeScreenshotBitmap()
        }
    }

    private fun tapScreen(x: Int, y: Int): Boolean {
        return if (useShizukuMode) {
            ShizukuBridge.tap(x, y)
        } else {
            AutoClickService.instance?.tap(x, y) == true
        }
    }

    private fun applyScreenMove(
        board: Array<CharArray>,
        src: Pair<Int, Int>,
        dst: Pair<Int, Int>,
    ): Array<CharArray> = BoardVision.copyBoard(board).apply {
        this[dst.first][dst.second] = this[src.first][src.second]
        this[src.first][src.second] = BoardVision.EMPTY
    }

    private fun updateHeader(text: String) {
        mainHandler.post { tvHeader?.text = text }
    }

    private fun updateEvalInfo(info: EngineInfo) {
        val wr = info.winRatePercent()
        val wrText = "胜率 ${wr}%"
        val wrColor = when {
            wr >= 55f -> Color.parseColor("#8CE99A")
            wr <= 45f -> Color.parseColor("#FF8787")
            else -> Color.parseColor("#E9ECEF")
        }
        val mate = info.mate
        val mateText = when {
            mate == null -> ""
            mate > 0 -> "绝杀${mate}步"
            else -> "被杀${-mate}步"
        }
        val mateColor = if (mate != null && mate < 0) Color.parseColor("#FF6B6B") else Color.parseColor("#FFD166")
        mainHandler.post {
            tvWinRate?.text = wrText
            tvWinRate?.setTextColor(wrColor)
            tvMate?.text = mateText
            tvMate?.setTextColor(mateColor)
        }
    }

    private fun appendLog(msg: String) {
        AppLog.add(msg)
    }

    private fun createNotificationChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "弈算实时对局", NotificationManager.IMPORTANCE_DEFAULT).apply {
            setSound(null, null)
            enableVibration(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun updateLiveNotification(title: String, detail: String, winRateInt: Int) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification(title, detail, winRateInt))
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(
        title: String = "弈算运行中",
        detail: String = "就绪",
        winRateInt: Int = 50,
    ): Notification {
        val extras = Bundle().apply {
            putBoolean("android.requestPromotedOngoing", true)
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(detail)
            .setShortCriticalText("$title ${winRateInt}%".take(12))
            .setProgress(100, winRateInt, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setExtras(extras)
            .setSmallIcon(R.drawable.ic_stat_yisuan)
            .build()
    }

    override fun onDestroy() {
        isServiceRunning = false
        stopGameLoop()
        serviceScope.cancel()
        engine.close()
        vision.close()
        panelView?.let { windowManager.removeView(it) }
        arrowView?.let { windowManager.removeView(it) }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "xiangqi_ai_channel"
        private const val NOTIF_ID = 1001

        @Volatile
        var isServiceRunning = false
            private set

        const val ACTION_UPDATE_CONFIG = "top.msfxp.yisuan.UPDATE_CONFIG"
        const val EXTRA_MOVE_TIME_MS = "move_time_ms"
        const val EXTRA_THREADS = "threads"
        const val EXTRA_HASH_MB = "hash_mb"
        const val EXTRA_START_MY_TURN = "start_my_turn"
        const val EXTRA_USE_SHIZUKU = "use_shizuku"
    }
}
