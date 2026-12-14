package top.msfxp.yisuan.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.abs
import kotlin.random.Random

/** 运行时配置。 */
data class GameConfig(
    val startMyTurn: Boolean = true,
    val moveTimeMs: Int = 1500,
    val autoPlay: Boolean = true,
)

/** 状态机向 UI 推送状态的回调。 */
interface GameUiCallback {
    fun onStatusChanged(text: String)
    fun onEvalUpdated(info: EngineInfo)
    fun onMoveExecuted(moveCn: String, winRatePercent: Float)
    fun onBoardUpdated(
        board: BoardState,
        mySide: Side,
        bestMoveCells: Pair<Cell, Cell>?,
        lastOppMoveCells: Pair<Cell, Cell>? = null,
        lastMyMoveCells: Pair<Cell, Cell>? = null,
        isPreview: Boolean = false,
    ) {}
    fun onShowArrow(x1: Float, y1: Float, x2: Float, y2: Float, cellSize: Float) {}
    fun onClearArrow(fadeOut: Boolean = false) {}
    fun onLog(message: String)
}

/** 基于「静止帧去抖 + 统一合法着法对齐」的对局控制器。 */
class GameController(
    private val recognizer: BoardRecognizer,
    private val engine: PikafishEngine,
    private val driverProvider: () -> ScreenDriver,
    private val configProvider: () -> GameConfig,
    private val ui: GameUiCallback,
) {
    private class Session(
        var grid: BoardGrid,
        val mySide: Side,
        var board: BoardState,
        var baseFen: String,
        var myTurn: Boolean,
    ) {
        val moveHistory = ArrayList<String>()
        val snapshots = ArrayList<HistorySnapshot>()
        var lastOppMove: Pair<Cell, Cell>? = null
        var isGameOver: Boolean = false

        var pendingTapUci: String? = null
        var pendingTapMate: Boolean = false
        var lastTapTimeMs: Long = 0L
        var tapRetryCount: Int = 0
        var suggestedUci: String? = null

        var allowDesyncResync: Boolean = false
        var desyncBoard: BoardState? = null
        var desyncSinceMs: Long = 0L

        var cachedMovesBoard: BoardState? = null
        var cachedMovesMyTurn: Boolean = false
        var cachedLegalMoves: List<String> = emptyList()
        var cachedAfterTapUci: String? = null
        var cachedAfterTapOppMoves: List<String> = emptyList()

        init {
            snapshots.add(HistorySnapshot(board, myTurn = myTurn, moveCount = 0))
        }

        fun resetFen(newBoard: BoardState, sideToMove: Side) {
            board = newBoard
            baseFen = newBoard.toFen(sideToMove, mySide)
            moveHistory.clear()
            invalidateMoveCache()
        }

        fun recordSnapshot(newBoard: BoardState, nextMyTurn: Boolean) {
            board = newBoard
            myTurn = nextMyTurn
            snapshots.add(HistorySnapshot(newBoard, myTurn = nextMyTurn, moveCount = moveHistory.size))
            if (snapshots.size > MAX_SNAPSHOTS) snapshots.removeAt(0)
            clearActionState()
            invalidateMoveCache()
        }

        fun clearActionState() {
            pendingTapUci = null
            pendingTapMate = false
            tapRetryCount = 0
            suggestedUci = null
            desyncBoard = null
            desyncSinceMs = 0L
        }

        fun invalidateMoveCache() {
            cachedMovesBoard = null
            cachedAfterTapUci = null
        }
    }

    private var session: Session? = null
    private var prevObs: BoardState? = null
    private var missFrames: Int = 0
    private var isAway: Boolean = false
    private var lastStatus: String = ""
    private var lastDetectLog: String = ""

    suspend fun run() {
        val driver = driverProvider()
        if (!driver.isReady()) {
            ui.onStatusChanged(driver.notReadyTitle())
            ui.onLog(driver.notReadyLog())
            return
        }

        resetRuntime()
        ui.onClearArrow(false)
        ui.onLog("开始接管 (${driver.displayName})")
        setStatus("识别棋盘...")
        engine.newGame()

        while (currentCoroutineContext().isActive) {
            try {
                if (!driverProvider().isReady()) {
                    setStatus(driverProvider().notReadyTitle())
                    ui.onLog("控制权限已断开，停止接管")
                    return
                }
                val delayMs = stepOnce()
                if (delayMs < 0L) return
                delay(delayMs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ui.onLog("循环异常已恢复: ${e.javaClass.simpleName}: ${e.message}")
                delay(600L)
            }
        }
    }

    private suspend fun stepOnce(): Long {
        val driver = driverProvider()
        val cur = session
        val frame = captureRawBoard(redetectGrid = cur == null || isAway)
        if (frame == null) {
            return onBoardMissing(cur)
        }

        val (obs, grid) = frame

        if (obs != prevObs) {
            prevObs = obs
            return if (cur == null) 280L else driver.pollIntervalMs
        }

        if (cur == null) {
            return initSessionFromStable(obs, grid)
        }

        if (!MoveMatcher.isBoardVisible(cur.board, obs)) {
            if (isFreshInitialBoard(cur, obs)) {
                ui.onLog("检测到新对局，自动重置")
                resetForNewGame()
                return 250L
            }
            if (cur.pendingTapMate) {
                markGameOver(cur, "已绝杀", "一步绝杀，对局已结束")
                return -1L
            }
            return onBoardMissing(cur)
        }

        if (isAway) {
            isAway = false
            missFrames = 0
            cur.grid = grid
            cur.allowDesyncResync = true
            ui.onLog("已切回对局，恢复监测")
        } else {
            missFrames = 0
        }

        if (reconcile(cur, obs)) {
            if (session == null) return 250L
            if (cur.isGameOver) return -1L
            if (cur.myTurn) return AFTER_OPP_MOVE_PAUSE_MS
        }

        if (cur.myTurn) {
            return handleMyTurn(cur)
        }

        setStatus("等${cur.mySide.opposite().cnName}方")
        return driver.pollIntervalMs
    }

    /** 将静止观测盘面与内部真值对齐。 */
    private fun reconcile(s: Session, obs: BoardState): Boolean {
        if (obs == s.board) {
            s.desyncBoard = null
            s.desyncSinceMs = 0L
            return false
        }

        val legalMoves = getCachedLegalMoves(s)
        when (val outcome = MoveMatcher.matchObservation(s.board, obs, s.mySide, legalMoves, s.snapshots)) {
            is MatchOutcome.LegalMove -> {
                applySingleMove(s, outcome)
                return true
            }
            is MatchOutcome.Undo -> {
                restoreUndo(s, outcome.snapshot)
                return true
            }
            MatchOutcome.NewGame -> {
                ui.onLog("检测到新对局，自动重置")
                resetForNewGame()
                return true
            }
            MatchOutcome.StayUnchanged, MatchOutcome.AwayOrOccluded -> Unit
        }

        val tapped = s.pendingTapUci
        if (s.myTurn && tapped != null && tryMatchTwoStep(s, obs, tapped)) {
            return true
        }

        if (s.allowDesyncResync && canDesyncResync(s, obs)) {
            val now = System.currentTimeMillis()
            if (s.desyncBoard != obs) {
                s.desyncBoard = obs
                s.desyncSinceMs = now
            } else if (now - s.desyncSinceMs >= DESYNC_STABLE_MS) {
                s.allowDesyncResync = false
                s.resetFen(obs, s.mySide)
                s.recordSnapshot(obs, nextMyTurn = true)
                ui.onBoardUpdated(obs, s.mySide, null)
                ui.onLog("盘面失步，已自动重同步")
                return true
            }
        } else {
            s.desyncBoard = null
            s.desyncSinceMs = 0L
        }
        return false
    }

    /** 匹配我方待确认着法与对方秒应。 */
    private fun tryMatchTwoStep(s: Session, obs: BoardState, tappedUci: String): Boolean {
        val afterMy = s.board.applyUci(tappedUci, s.mySide)
        val oppMoves = getCachedAfterTapOppMoves(s, tappedUci, afterMy)
        if (oppMoves.isEmpty()) return false
        val oppMatch = MoveMatcher.matchObservation(afterMy, obs, s.mySide, oppMoves)
        if (oppMatch !is MatchOutcome.LegalMove) return false

        val oppCn = afterMy.formatMoveCn(oppMatch.uci, s.mySide)
        s.moveHistory.add(tappedUci)
        s.moveHistory.add(oppMatch.uci)
        s.lastOppMove = BoardState.uciToCells(oppMatch.uci, s.mySide)
        s.allowDesyncResync = false
        s.recordSnapshot(oppMatch.nextBoard, nextMyTurn = true)
        ui.onBoardUpdated(oppMatch.nextBoard, s.mySide, null, s.lastOppMove)
        ui.onLog("对方秒应: $oppCn")
        return true
    }

    /** 应用单步合法着法并切换回合。 */
    private fun applySingleMove(s: Session, move: MatchOutcome.LegalMove) {
        val wasMyTurn = s.myTurn
        val wasMate = s.pendingTapMate && move.uci == s.pendingTapUci
        val moveCn = s.board.formatMoveCn(move.uci, s.mySide)
        s.moveHistory.add(move.uci)
        s.allowDesyncResync = false

        if (wasMyTurn) {
            ui.onClearArrow(fadeOut = true)
            s.lastOppMove = null
            s.recordSnapshot(move.nextBoard, nextMyTurn = false)
            ui.onBoardUpdated(
                board = move.nextBoard,
                mySide = s.mySide,
                bestMoveCells = null,
                lastOppMoveCells = null,
                lastMyMoveCells = BoardState.uciToCells(move.uci, s.mySide),
            )
            if (wasMate || getCachedLegalMoves(s).isEmpty()) {
                markGameOver(s, "已绝杀", if (wasMate) "一步绝杀，对局已结束" else "对方无合法着法，对局已结束")
            }
        } else {
            s.lastOppMove = BoardState.uciToCells(move.uci, s.mySide)
            s.recordSnapshot(move.nextBoard, nextMyTurn = true)
            ui.onBoardUpdated(move.nextBoard, s.mySide, null, s.lastOppMove)
            ui.onLog("对方落子: $moveCn")
        }
    }

    /** 处理我方回合思考与落子。 */
    private suspend fun handleMyTurn(s: Session): Long {
        val cfg = configProvider()
        val driver = driverProvider()

        if (!cfg.autoPlay) {
            if (s.suggestedUci == null) {
                val best = searchAndReport(s, showAsMove = false) ?: return -1L
                s.suggestedUci = best.first
                setStatus("推荐：${s.board.formatMoveCn(best.first, s.mySide)}")
            }
            return driver.pollIntervalMs
        }

        val now = System.currentTimeMillis()
        val pending = s.pendingTapUci
        if (pending != null) {
            if (now - s.lastTapTimeMs < TAP_RETRY_COOLDOWN_MS) {
                return driver.pollIntervalMs
            }
            if (s.tapRetryCount >= 1) {
                if (!s.allowDesyncResync) {
                    s.allowDesyncResync = true
                    setStatus("等待盘面同步")
                    ui.onLog("落子未确认，等待盘面同步")
                }
                return driver.pollIntervalMs
            }
            s.tapRetryCount++
            ui.onLog("落子未生效，补点一次")
            executeTap(s, pending, driver, showArrow = true)
            return AFTER_TAP_SETTLE_MS
        }

        val result = searchAndReport(s, showAsMove = true) ?: return -1L
        val (bestUci, isMateInOne) = result
        s.pendingTapUci = bestUci
        s.pendingTapMate = isMateInOne
        s.tapRetryCount = 0
        delay(ARROW_PREVIEW_BEFORE_TAP_MS)
        executeTap(s, bestUci, driver, showArrow = false)
        return AFTER_TAP_SETTLE_MS
    }

    /** 搜索最优着法并更新 UI。 */
    private suspend fun searchAndReport(s: Session, showAsMove: Boolean): Pair<String, Boolean>? {
        setStatus("思考中...")
        val info = searchWithRecovery(s)
        val best = info.bestMove
        if (best == null) {
            markGameOver(s, "对局结束", "无合法着法，对局已结束")
            return null
        }

        val moveCn = s.board.formatMoveCn(best, s.mySide)
        val wr = info.winRatePercent()
        val (srcCell, dstCell) = BoardState.uciToCells(best, s.mySide)
        val (x1, y1) = s.grid.cellCenter(srcCell.row, srcCell.col)
        val (x2, y2) = s.grid.cellCenter(dstCell.row, dstCell.col)

        ui.onEvalUpdated(info)
        ui.onMoveExecuted(moveCn, wr)
        ui.onBoardUpdated(s.board, s.mySide, Pair(srcCell, dstCell), s.lastOppMove)
        ui.onShowArrow(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), s.grid.dx)
        ui.onLog("$moveCn($best) D${info.depth} ${wr}%")
        if (showAsMove) setStatus("落子：$moveCn")
        return Pair(best, info.mate == 1)
    }

    /** 执行起终点点击。 */
    private suspend fun executeTap(s: Session, uci: String, driver: ScreenDriver, showArrow: Boolean) {
        if (driver.verifyBeforeTap) {
            val obs = captureRawBoard(s.grid)
            if (obs == null || !MoveMatcher.isBoardVisible(s.board, obs)) {
                ui.onClearArrow(false)
                isAway = true
                s.clearActionState()
                s.allowDesyncResync = true
                setStatus("等待返回")
                ui.onLog("已离开棋盘，取消本次落子")
                return
            }
        }
        val (srcCell, dstCell) = BoardState.uciToCells(uci, s.mySide)
        val (x1, y1) = s.grid.cellCenter(srcCell.row, srcCell.col)
        val (x2, y2) = s.grid.cellCenter(dstCell.row, dstCell.col)
        if (showArrow) {
            ui.onShowArrow(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), s.grid.dx)
            delay(ARROW_PREVIEW_BEFORE_TAP_MS)
        }
        driver.tap(x1, y1)
        delay(Random.nextLong(220L, 280L))
        driver.tap(x2, y2)
        delay(ARROW_HOLD_AFTER_TAP_MS)
        ui.onClearArrow(fadeOut = true)
        s.lastTapTimeMs = System.currentTimeMillis()
        prevObs = null
    }

    /** 根据静止盘面初始化对局会话。 */
    private fun initSessionFromStable(obs: BoardState, grid: BoardGrid): Long {
        val initMatch = MoveMatcher.matchInitialBoard(obs)
        val resolved: Pair<BoardState, Side>? = if (initMatch != null) {
            initMatch
        } else {
            val check = obs.validate()
            if (check.isValid) {
                obs.detectMySide()?.let { Pair(obs, it) }
            } else {
                val msg = "识别中:${obs.pieceCount()}子 ${check.reason}"
                if (lastDetectLog != msg) {
                    ui.onLog(msg)
                    lastDetectLog = msg
                }
                null
            }
        }

        if (resolved == null) {
            missFrames++
            if (missFrames == AWAY_THRESHOLD) setStatus("等待棋盘")
            return if (missFrames >= AWAY_THRESHOLD) 1000L else 350L
        }

        val (board, mySide) = resolved
        val isInit = board.isInitialPosition(mySide)
        val startMyTurn = if (isInit && mySide == Side.BLACK) false else configProvider().startMyTurn
        val firstMover = if (startMyTurn) mySide else mySide.opposite()

        session = Session(
            grid = grid,
            mySide = mySide,
            board = board,
            baseFen = board.toFen(firstMover, mySide),
            myTurn = startMyTurn,
        )
        missFrames = 0
        isAway = false
        lastDetectLog = ""
        ui.onBoardUpdated(board, mySide, null)
        ui.onLog("识别成功:${mySide.cnName}方 ${board.pieceCount()}子")
        return 100L
    }

    private fun onBoardMissing(cur: Session?): Long {
        prevObs = null
        missFrames++
        if (cur == null) {
            if (missFrames == AWAY_THRESHOLD) setStatus("等待棋盘")
            if (lastDetectLog != "no_frame") {
                ui.onLog("等待棋盘画面...")
                lastDetectLog = "no_frame"
            }
            return if (missFrames >= AWAY_THRESHOLD) 1000L else 400L
        }
        if (!isAway && missFrames >= AWAY_THRESHOLD) {
            isAway = true
            ui.onClearArrow(false)
            setStatus("等待返回")
            ui.onLog("已离开棋盘，挂起省电")
        }
        return if (isAway) 1000L else driverProvider().pollIntervalMs
    }

    private fun markGameOver(s: Session, title: String, log: String) {
        s.isGameOver = true
        s.clearActionState()
        ui.onClearArrow(false)
        setStatus(title)
        ui.onLog(log)
    }

    private fun resetForNewGame() {
        session = null
        prevObs = null
        missFrames = 0
        isAway = false
        lastDetectLog = ""
        ui.onClearArrow(false)
        setStatus("识别棋盘...")
        engine.newGame()
    }

    private fun resetRuntime() {
        session = null
        prevObs = null
        missFrames = 0
        isAway = false
        lastStatus = ""
        lastDetectLog = ""
    }

    private fun setStatus(text: String) {
        if (lastStatus != text) {
            lastStatus = text
            ui.onStatusChanged(text)
        }
    }

    private fun isFreshInitialBoard(s: Session, obs: BoardState): Boolean =
        MoveMatcher.matchInitialBoard(obs) != null && !s.board.isInitialPosition(s.mySide)

    private fun getCachedLegalMoves(s: Session): List<String> {
        if (s.cachedMovesBoard == s.board && s.cachedMovesMyTurn == s.myTurn) {
            return s.cachedLegalMoves
        }
        val sideToMove = if (s.myTurn) s.mySide else s.mySide.opposite()
        val moves = safeLegalMoves(
            fen = if (s.moveHistory.isNotEmpty()) s.baseFen else s.board.toFen(sideToMove, s.mySide),
            moves = s.moveHistory,
        )
        s.cachedMovesBoard = s.board
        s.cachedMovesMyTurn = s.myTurn
        s.cachedLegalMoves = moves
        return moves
    }

    private fun getCachedAfterTapOppMoves(s: Session, tappedUci: String, afterMy: BoardState): List<String> {
        if (s.cachedAfterTapUci == tappedUci && s.cachedMovesBoard == s.board) {
            return s.cachedAfterTapOppMoves
        }
        val moves = safeLegalMoves(
            fen = if (s.moveHistory.isNotEmpty()) s.baseFen else afterMy.toFen(s.mySide.opposite(), s.mySide),
            moves = if (s.moveHistory.isNotEmpty()) s.moveHistory + tappedUci else emptyList(),
        )
        s.cachedAfterTapUci = tappedUci
        s.cachedAfterTapOppMoves = moves
        return moves
    }

    private suspend fun searchWithRecovery(s: Session): EngineInfo {
        val baseMs = configProvider().moveTimeMs
        val moveMs = (baseMs * Random.nextDouble(0.85, 1.15)).toInt().coerceAtLeast(250)
        val useHistory = s.moveHistory.isNotEmpty()
        val curFen = s.board.toFen(s.mySide, s.mySide)
        var lastPreviewUci: String? = null
        var lastInfoPushMs = 0L

        val onLiveInfo: (EngineInfo) -> Unit = { live ->
            val now = System.currentTimeMillis()
            if (now - lastInfoPushMs >= LIVE_INFO_THROTTLE_MS) {
                lastInfoPushMs = now
                ui.onEvalUpdated(live)
                val pvMove = live.pv.firstOrNull()?.takeIf { it.length >= 4 && live.depth >= 6 }
                if (pvMove != null && pvMove != lastPreviewUci) {
                    lastPreviewUci = pvMove
                    ui.onBoardUpdated(
                        board = s.board,
                        mySide = s.mySide,
                        bestMoveCells = BoardState.uciToCells(pvMove, s.mySide),
                        lastOppMoveCells = s.lastOppMove,
                        isPreview = true,
                    )
                }
            }
        }

        fun safeSearch(fen: String, moves: List<String> = emptyList()): EngineInfo? = try {
            engine.searchBestMove(fen = fen, moveTimeMs = moveMs, moves = moves, onInfo = onLiveInfo)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ui.onLog("引擎搜索异常(${e.message})，重置 FEN 重试")
            null
        }

        var info = safeSearch(
            fen = if (useHistory) s.baseFen else curFen,
            moves = if (useHistory) s.moveHistory else emptyList(),
        )
        if (info?.bestMove == null && useHistory) {
            s.resetFen(s.board, s.mySide)
            info = safeSearch(fen = curFen)
        }
        return info ?: EngineInfo()
    }

    private fun safeLegalMoves(fen: String, moves: List<String> = emptyList()): List<String> = try {
        engine.legalMoves(fen, moves)
    } catch (_: Exception) {
        emptyList()
    }

    private fun restoreUndo(s: Session, undo: HistorySnapshot) {
        val idx = s.snapshots.indexOf(undo)
        if (idx >= 0) {
            while (s.snapshots.size > idx + 1) s.snapshots.removeAt(s.snapshots.lastIndex)
        }
        val sideToMove = if (undo.myTurn) s.mySide else s.mySide.opposite()
        s.allowDesyncResync = false
        s.myTurn = undo.myTurn
        s.clearActionState()
        s.resetFen(undo.board, sideToMove)
        ui.onBoardUpdated(undo.board, s.mySide, null)
        ui.onLog("检测到悔棋，恢复至${if (undo.myTurn) "我方" else "对方"}回合")
    }

    /** 判断观测盘面是否满足失步重同步条件。 */
    private fun canDesyncResync(s: Session, obs: BoardState): Boolean {
        if (obs == s.board || !obs.validate().isValid) return false
        if (obs.detectMySide() != s.mySide) return false
        for (r in 0 until BoardState.ROWS) {
            for (c in 0 until BoardState.COLS) {
                val o = obs.pieceAt(r, c)
                if (o != BoardState.EMPTY && o != s.board.pieceAt(r, c)) return true
            }
        }
        return false
    }

    private suspend fun captureRawBoard(grid: BoardGrid): BoardState? {
        val frame = driverProvider().captureFrame() ?: return null
        return frame.use { recognizer.recognizeBoard(it, grid).first }
    }

    private suspend fun captureRawBoard(redetectGrid: Boolean): Pair<BoardState, BoardGrid>? {
        val frame = driverProvider().captureFrame() ?: return null
        return frame.use {
            val prevGrid = session?.grid
            val grid = if (redetectGrid || prevGrid == null) {
                recognizer.detectBoardGrid(it)?.also { g ->
                    val moved = prevGrid == null || abs(g.x0 - prevGrid.x0) > 15f || abs(g.y0 - prevGrid.y0) > 15f
                    if (moved) {
                        ui.onLog("定位棋盘: (${g.x0.toInt()},${g.y0.toInt()}) ${g.dx.toInt()}x${g.dy.toInt()}")
                    }
                }
            } else {
                prevGrid
            } ?: return null
            Pair(recognizer.recognizeBoard(it, grid).first, grid)
        }
    }

    companion object {
        private const val MAX_SNAPSHOTS = 16
        private const val AWAY_THRESHOLD = 9
        private const val TAP_RETRY_COOLDOWN_MS = 1600L
        private const val DESYNC_STABLE_MS = 3000L
        private const val LIVE_INFO_THROTTLE_MS = 80L
        private const val AFTER_OPP_MOVE_PAUSE_MS = 260L
        private const val ARROW_PREVIEW_BEFORE_TAP_MS = 320L
        private const val ARROW_HOLD_AFTER_TAP_MS = 140L
        private const val AFTER_TAP_SETTLE_MS = 320L
    }
}
