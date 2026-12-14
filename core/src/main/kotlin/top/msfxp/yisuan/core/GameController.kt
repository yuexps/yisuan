package top.msfxp.yisuan.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
    ) {}
    fun onShowArrow(x1: Float, y1: Float, x2: Float, y2: Float, cellSize: Float) {}
    fun onClearArrow(fadeOut: Boolean = false) {}
    fun onLog(message: String)
}

/** 象棋自动对局状态机。 */
class GameController(
    private val recognizer: BoardRecognizer,
    private val engine: PikafishEngine,
    private val driverProvider: () -> ScreenDriver,
    private val configProvider: () -> GameConfig,
    private val ui: GameUiCallback,
) {
    private sealed interface VerifyResult {
        data class Next(val phase: Phase) : VerifyResult
        data object Unchanged : VerifyResult
        data object BoardUnavailable : VerifyResult
    }
    private enum class Phase {
        DETECTING,
        MY_TURN,
        WAIT_OPPONENT,
        GAME_OVER,
    }

    private class Session(
        var grid: BoardGrid,
        val mySide: Side,
        var board: BoardState,
        var baseFen: String,
    ) {
        val moveHistory = ArrayList<String>()
        val snapshots = ArrayList<HistorySnapshot>()
        var lastOppMove: Pair<Cell, Cell>? = null

        init {
            snapshots.add(HistorySnapshot(board, myTurn = true, moveCount = 0))
        }

        fun resetFen(newBoard: BoardState, sideToMove: Side) {
            board = newBoard
            baseFen = newBoard.toFen(sideToMove, mySide)
            moveHistory.clear()
        }

        fun recordSnapshot(newBoard: BoardState, myTurn: Boolean) {
            board = newBoard
            snapshots.add(HistorySnapshot(newBoard, myTurn = myTurn, moveCount = moveHistory.size))
            if (snapshots.size > MAX_SNAPSHOTS) {
                snapshots.removeAt(0)
            }
        }
    }

    private var phase: Phase = Phase.DETECTING
    private var session: Session? = null
    private var cachedGrid: BoardGrid? = null

    /** 主循环入口。 */
    suspend fun run() {
        val driver = driverProvider()
        if (!driver.isReady()) {
            ui.onStatusChanged(driver.notReadyTitle())
            ui.onLog(driver.notReadyLog())
            return
        }

        phase = Phase.DETECTING
        session = null
        cachedGrid = null
        ui.onClearArrow(false)
        ui.onLog("开始接管 (${driver.displayName})")

        while (currentCoroutineContext().isActive) {
            try {
                if (!driverProvider().isReady()) {
                    ui.onStatusChanged(driverProvider().notReadyTitle())
                    ui.onLog("控制权限已断开，停止接管")
                    return
                }
                when (phase) {
                    Phase.DETECTING -> stepDetectBoard()
                    Phase.MY_TURN -> stepMyTurn()
                    Phase.WAIT_OPPONENT -> stepWaitOpponent()
                    Phase.GAME_OVER -> stepWaitNewGame()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ui.onLog("循环异常已恢复: ${e.javaClass.simpleName}: ${e.message}")
                delay(600)
            }
        }
    }

    private suspend fun stepDetectBoard() {
        ui.onStatusChanged("识别棋盘...")
        engine.newGame()
        var lastLog = ""
        var missFrames = 0
        var prevBoard: BoardState? = null

        while (currentCoroutineContext().isActive) {
            val frame = captureAndRecognize(redetectGrid = true)
            if (frame == null) {
                prevBoard = null
                missFrames++
                if (missFrames == AWAY_THRESHOLD) {
                    ui.onStatusChanged("等待棋盘")
                }
                if (lastLog != "no_frame") {
                    ui.onLog("等待棋盘画面...")
                    lastLog = "no_frame"
                }
                delay(if (missFrames >= AWAY_THRESHOLD) 1000L else 400L)
                continue
            }
            val (board, grid) = frame
            val check = board.validate()
            if (!check.isValid) {
                prevBoard = null
                cachedGrid = null
                missFrames++
                if (missFrames == AWAY_THRESHOLD) {
                    ui.onStatusChanged("等待棋盘")
                }
                val msg = "识别中:${board.pieceCount()}子 ${check.reason}"
                if (lastLog != msg) {
                    ui.onLog(msg)
                    lastLog = msg
                }
                delay(if (missFrames >= AWAY_THRESHOLD) 1000L else 350L)
                continue
            }
            if (board != prevBoard) {
                prevBoard = board
                delay(280)
                continue
            }
            val mySide = board.detectMySide() ?: continue
            val isInit = board.isInitialPosition(mySide)
            val startMyTurn = if (isInit && mySide == Side.BLACK) false else configProvider().startMyTurn
            val firstMover = if (startMyTurn) mySide else mySide.opposite()

            val newSession = Session(
                grid = grid,
                mySide = mySide,
                board = board,
                baseFen = board.toFen(firstMover, mySide),
            )
            newSession.snapshots[0] = HistorySnapshot(board, myTurn = startMyTurn, moveCount = 0)
            session = newSession
            cachedGrid = grid
            ui.onBoardUpdated(board, mySide, null)
            phase = if (startMyTurn) Phase.MY_TURN else Phase.WAIT_OPPONENT
            ui.onLog("识别成功:${mySide.cnName}方 ${board.pieceCount()}子")
            return
        }
    }

    private suspend fun stepMyTurn() {
        val s = session ?: run {
            phase = Phase.DETECTING
            return
        }
        ui.onStatusChanged("思考中...")

        val searchResult = searchWithRecovery(s)
        val best = searchResult.bestMove
        if (best == null) {
            ui.onStatusChanged("对局结束")
            ui.onLog("无合法着法，等待新局或盘面变化")
            phase = Phase.GAME_OVER
            return
        }

        val moveCn = s.board.formatMoveCn(best, s.mySide)
        val wr = searchResult.winRatePercent()
        val (srcCell, dstCell) = BoardState.uciToCells(best, s.mySide)
        ui.onEvalUpdated(searchResult)

        val (x1, y1) = s.grid.cellCenter(srcCell.row, srcCell.col)
        val (x2, y2) = s.grid.cellCenter(dstCell.row, dstCell.col)
        val expectedBoard = s.board.applyMove(srcCell, dstCell)

        if (!configProvider().autoPlay) {
            ui.onMoveExecuted(moveCn, wr)
            ui.onBoardUpdated(s.board, s.mySide, Pair(srcCell, dstCell), s.lastOppMove)
            ui.onLog("$moveCn($best) D${searchResult.depth} ${wr}%")
            ui.onShowArrow(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), s.grid.dx)
            phase = waitManualMove(s, expectedBoard, best)
            return
        }

        val driver = driverProvider()
        if (driver.verifyBeforeTap) {
            val liveBoard = captureValidBoard(s.grid)
            if (liveBoard == null) {
                ui.onClearArrow(false)
                ui.onStatusChanged("等待返回")
                ui.onLog("已离开棋盘，取消本次落子")
                phase = waitReturnToBoard(s)
                return
            }
            if (liveBoard != s.board) {
                s.resetFen(liveBoard, s.mySide)
                s.recordSnapshot(liveBoard, myTurn = true)
                ui.onBoardUpdated(liveBoard, s.mySide, null)
                ui.onLog("思考期间盘面已变动，重新计算")
                phase = Phase.MY_TURN
                return
            }
        }

        ui.onStatusChanged("落子：$moveCn")
        ui.onMoveExecuted(moveCn, wr)
        ui.onBoardUpdated(s.board, s.mySide, Pair(srcCell, dstCell), s.lastOppMove)
        ui.onLog("$moveCn($best) D${searchResult.depth} ${wr}%")

        for (attempt in 0..1) {
            if (attempt > 0 && driver.verifyBeforeTap && captureValidBoard(s.grid) == null) {
                ui.onClearArrow(false)
                ui.onStatusChanged("等待棋盘")
                ui.onLog("棋盘被遮挡或已离开，暂停补点")
                phase = waitReturnToBoard(s)
                return
            }
            ui.onShowArrow(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), s.grid.dx)
            driver.tap(x1, y1)
            delay(Random.nextLong(150L, 220L))
            driver.tap(x2, y2)
            ui.onClearArrow(fadeOut = true)
            ui.onBoardUpdated(expectedBoard, s.mySide, Pair(srcCell, dstCell), null)
            delay(400L)

            when (val verify = verifyMyMove(s, expectedBoard, best)) {
                is VerifyResult.Next -> {
                    if (searchResult.mate == 1 && verify.phase == Phase.WAIT_OPPONENT) {
                        ui.onStatusChanged("已绝杀")
                        ui.onLog("一步绝杀，等待下一局")
                        phase = Phase.GAME_OVER
                        return
                    }
                    phase = verify.phase
                    return
                }
                VerifyResult.Unchanged -> {
                    if (attempt == 0) ui.onLog("落子未生效，补点一次")
                }
                VerifyResult.BoardUnavailable -> {
                    if (searchResult.mate == 1) {
                        ui.onStatusChanged("对局结束")
                        ui.onLog("已绝杀，等待下一局")
                        phase = Phase.GAME_OVER
                        return
                    }
                    ui.onStatusChanged("等待棋盘")
                    ui.onLog("棋盘被遮挡（可能已结算），等待恢复")
                    phase = waitReturnToBoard(s)
                    return
                }
            }
        }

        ui.onLog("落子校验未通过，重读盘面")
        delay(300)
        val fresh = captureStableValidBoard(s.grid)
        if (fresh == null) {
            ui.onStatusChanged("等待返回")
            phase = waitReturnToBoard(s)
            return
        }
        if (fresh != s.board) {
            s.resetFen(fresh, s.mySide)
            s.recordSnapshot(fresh, myTurn = true)
            ui.onBoardUpdated(fresh, s.mySide, null)
        }
        phase = Phase.MY_TURN
    }

    /** 离开棋盘后低频等待切回对局。 */
    private suspend fun waitReturnToBoard(s: Session): Phase {
        while (currentCoroutineContext().isActive) {
            delay(1000L)
            val frame = captureAndRecognize(redetectGrid = true) ?: continue
            val (board, newGrid) = frame
            if (!board.validate().isValid) continue
            s.grid = newGrid
            cachedGrid = newGrid
            ui.onBoardUpdated(board, s.mySide, null)
            ui.onLog("已切回对局，恢复接管")
            if (board != s.board) {
                s.resetFen(board, s.mySide)
                s.recordSnapshot(board, myTurn = true)
            }
            return Phase.MY_TURN
        }
        return Phase.DETECTING
    }

    private suspend fun waitManualMove(s: Session, expectedBoard: BoardState, suggestedUci: String): Phase {
        ui.onStatusChanged("推荐：${s.board.formatMoveCn(suggestedUci, s.mySide)}")
        while (currentCoroutineContext().isActive) {
            delay(driverProvider().pollIntervalMs)
            val cur = captureValidBoard(s.grid) ?: continue
            if (cur == s.board) continue
            ui.onClearArrow(true)
            if (cur == expectedBoard) {
                s.moveHistory.add(suggestedUci)
                s.recordSnapshot(cur, myTurn = false)
                ui.onBoardUpdated(cur, s.mySide, null)
                return Phase.WAIT_OPPONENT
            }
            val change = MoveAnalyzer.analyze(s.board, cur, s.mySide)
            if (change is BoardChange.ExactMove && change.mover == s.mySide) {
                s.moveHistory.add(change.uci)
                s.recordSnapshot(cur, myTurn = false)
                ui.onBoardUpdated(cur, s.mySide, null)
                return Phase.WAIT_OPPONENT
            }
            s.resetFen(cur, s.mySide)
            s.recordSnapshot(cur, myTurn = true)
            ui.onBoardUpdated(cur, s.mySide, null)
            return Phase.MY_TURN
        }
        return Phase.WAIT_OPPONENT
    }

    private suspend fun searchWithRecovery(s: Session): EngineInfo {
        val baseMs = configProvider().moveTimeMs
        val moveMs = (baseMs * Random.nextDouble(0.85, 1.15)).toInt().coerceAtLeast(250)
        val useHistory = s.moveHistory.isNotEmpty()
        val curFen = s.board.toFen(s.mySide, s.mySide)
        var lastPreviewUci: String? = null

        val onLiveInfo: (EngineInfo) -> Unit = { live ->
            ui.onEvalUpdated(live)
            val pvMove = live.pv.firstOrNull()?.takeIf { it.length >= 4 }
            if (pvMove != null && pvMove != lastPreviewUci) {
                lastPreviewUci = pvMove
                val cells = BoardState.uciToCells(pvMove, s.mySide)
                ui.onBoardUpdated(s.board, s.mySide, cells, s.lastOppMove)
            }
        }

        fun safeSearch(fen: String, moves: List<String> = emptyList()): EngineInfo? {
            return try {
                engine.searchBestMove(fen = fen, moveTimeMs = moveMs, moves = moves, onInfo = onLiveInfo)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ui.onLog("引擎搜索异常(${e.message})，将重读盘面")
                null
            }
        }

        var info = safeSearch(
            fen = if (useHistory) s.baseFen else curFen,
            moves = if (useHistory) s.moveHistory else emptyList(),
        )

        if (info?.bestMove == null && useHistory) {
            ui.onLog("历史步序失配，重置 FEN 重搜")
            s.resetFen(s.board, s.mySide)
            info = safeSearch(fen = curFen)
        }

        if (info?.bestMove == null) {
            delay(700)
            val frame = captureAndRecognize(redetectGrid = true)
            if (frame != null && frame.first.validate().isValid) {
                val (fresh, newGrid) = frame
                s.grid = newGrid
                cachedGrid = newGrid
                s.resetFen(fresh, s.mySide)
                ui.onBoardUpdated(fresh, s.mySide, null, s.lastOppMove)
                val freshFen = fresh.toFen(s.mySide, s.mySide)
                info = safeSearch(fen = freshFen)
            }
        }
        return info ?: EngineInfo()
    }

    private suspend fun verifyMyMove(s: Session, expectedBoard: BoardState, usedMove: String): VerifyResult {
        var sawValidBoard = false
        for (check in 0..2) {
            val cur = captureValidBoard(s.grid)
            if (cur == null) {
                delay(300)
                continue
            }
            sawValidBoard = true
            if (cur == expectedBoard) {
                s.moveHistory.add(usedMove)
                s.recordSnapshot(cur, myTurn = false)
                ui.onBoardUpdated(cur, s.mySide, BoardState.uciToCells(usedMove, s.mySide), null)
                return VerifyResult.Next(Phase.WAIT_OPPONENT)
            }
            if (cur == s.board) {
                if (check == 0) {
                    delay(300)
                    continue
                }
                return VerifyResult.Unchanged
            }
            val oppChange = MoveAnalyzer.analyze(expectedBoard, cur, s.mySide)
            if (oppChange is BoardChange.ExactMove && oppChange.mover == s.mySide.opposite() ||
                oppChange is BoardChange.OpponentMovedFuzzy
            ) {
                delay(320)
                val clean = captureValidBoard(s.grid) ?: cur
                val oppCn = applyFastReply(s, expectedBoard, clean, usedMove)
                ui.onBoardUpdated(clean, s.mySide, null, s.lastOppMove)
                ui.onLog(if (oppCn != null) "对方秒应: $oppCn" else "对方秒应，继续计算")
                return VerifyResult.Next(Phase.MY_TURN)
            }
            val fromOrig = MoveAnalyzer.analyze(s.board, cur, s.mySide)
            if (fromOrig is BoardChange.ExactMove && fromOrig.mover == s.mySide) {
                s.moveHistory.add(fromOrig.uci)
                s.recordSnapshot(cur, myTurn = false)
                ui.onBoardUpdated(cur, s.mySide, BoardState.uciToCells(fromOrig.uci, s.mySide), null)
                return VerifyResult.Next(Phase.WAIT_OPPONENT)
            }
            delay(300)
        }
        return if (sawValidBoard) VerifyResult.Unchanged else VerifyResult.BoardUnavailable
    }

    private fun applyFastReply(
        s: Session,
        expectedBoard: BoardState,
        cleanBoard: BoardState,
        usedMove: String,
    ): String? {
        val oppChange = MoveAnalyzer.analyze(expectedBoard, cleanBoard, s.mySide)
        val oppCn = if (oppChange is BoardChange.ExactMove && oppChange.mover == s.mySide.opposite()) {
            s.moveHistory.add(usedMove)
            s.moveHistory.add(oppChange.uci)
            s.lastOppMove = BoardState.uciToCells(oppChange.uci, s.mySide)
            expectedBoard.formatMoveCn(oppChange.uci, s.mySide)
        } else {
            s.lastOppMove = null
            s.resetFen(cleanBoard, s.mySide)
            null
        }
        s.recordSnapshot(cleanBoard, myTurn = true)
        return oppCn
    }

    private suspend fun stepWaitOpponent() {
        val s = session ?: run {
            phase = Phase.DETECTING
            return
        }
        val oppLabel = "等${s.mySide.opposite().cnName}方"
        ui.onStatusChanged(oppLabel)

        var candidate: BoardState? = null
        var stableFrames = 0
        var invalidFrames = 0
        var isAway = false

        while (currentCoroutineContext().isActive) {
            val pollMs = if (isAway) 1000L else driverProvider().pollIntervalMs
            delay(pollMs)

            val frame = captureAndRecognize(redetectGrid = isAway)
            if (frame == null) {
                invalidFrames++
                if (!isAway && invalidFrames >= AWAY_THRESHOLD) {
                    isAway = true
                    ui.onClearArrow(false)
                    ui.onStatusChanged("等待返回")
                    ui.onLog("已离开棋盘，挂起省电")
                }
                continue
            }

            val (board, newGrid) = frame
            if (!board.validate().isValid) {
                candidate = null
                stableFrames = 0
                invalidFrames++
                if (!isAway && invalidFrames >= AWAY_THRESHOLD) {
                    isAway = true
                    ui.onClearArrow(false)
                    ui.onStatusChanged("等待返回")
                    ui.onLog("已离开棋盘，挂起省电")
                }
                continue
            }

            if (isAway) {
                isAway = false
                invalidFrames = 0
                s.grid = newGrid
                cachedGrid = newGrid
                ui.onStatusChanged(oppLabel)
                ui.onLog("已切回对局，恢复监测")
            } else {
                invalidFrames = 0
            }

            if (board == s.board) {
                candidate = null
                stableFrames = 0
                continue
            }

            if (board.isInitialPosition(s.mySide) && !s.board.isInitialPosition(s.mySide)) {
                ui.onLog("检测到新对局，自动重置")
                phase = Phase.DETECTING
                return
            }

            val undo = MoveAnalyzer.findUndoSnapshot(s.snapshots, board)
            if (undo != null) {
                restoreUndo(s, undo)
                ui.onBoardUpdated(undo.board, s.mySide, null)
                ui.onLog("检测到悔棋，恢复至${if (undo.myTurn) "我方" else "对方"}回合")
                if (undo.myTurn) {
                    phase = Phase.MY_TURN
                    return
                }
                candidate = null
                stableFrames = 0
                continue
            }

            val change = MoveAnalyzer.analyze(s.board, board, s.mySide)
            if (change is BoardChange.InvalidDrop) {
                candidate = null
                stableFrames = 0
                continue
            }

            if (candidate == board) {
                stableFrames++
            } else {
                candidate = board
                stableFrames = 1
            }

            when (change) {
                is BoardChange.ExactMove -> {
                    if (change.mover == s.mySide.opposite() && stableFrames >= 2) {
                        val moveCn = s.board.formatMoveCn(change.uci, s.mySide)
                        s.moveHistory.add(change.uci)
                        s.lastOppMove = BoardState.uciToCells(change.uci, s.mySide)
                        s.recordSnapshot(board, myTurn = true)
                        ui.onBoardUpdated(board, s.mySide, null, s.lastOppMove)
                        ui.onLog("对方落子: $moveCn")
                        phase = Phase.MY_TURN
                        return
                    }
                    if (change.mover == s.mySide && stableFrames >= 3) {
                        s.resetFen(board, s.mySide.opposite())
                        s.recordSnapshot(board, myTurn = false)
                        ui.onBoardUpdated(board, s.mySide, null)
                        ui.onLog("同步手动落子")
                        candidate = null
                        stableFrames = 0
                    }
                }
                is BoardChange.OpponentMovedFuzzy -> {
                    val requiredFrames = if (change.reason == "对手棋子离位") 3 else 2
                    if (stableFrames >= requiredFrames) {
                        delay(300)
                        val clean = captureValidBoard(s.grid) ?: board
                        if (clean == s.board) {
                            candidate = null
                            stableFrames = 0
                            continue
                        }
                        val cleanChange = MoveAnalyzer.analyze(s.board, clean, s.mySide)
                        if (cleanChange is BoardChange.ExactMove && cleanChange.mover == s.mySide.opposite()) {
                            s.moveHistory.add(cleanChange.uci)
                        } else {
                            s.resetFen(clean, s.mySide)
                        }
                        s.recordSnapshot(clean, myTurn = true)
                        ui.onBoardUpdated(clean, s.mySide, null)
                        ui.onLog("对方已落子(${change.reason})")
                        phase = Phase.MY_TURN
                        return
                    }
                }
                is BoardChange.MyMovedFuzzy -> {
                    if (stableFrames >= 3) {
                        s.resetFen(board, s.mySide.opposite())
                        s.recordSnapshot(board, myTurn = false)
                        ui.onBoardUpdated(board, s.mySide, null)
                        ui.onLog("同步我方盘面变化")
                        candidate = null
                        stableFrames = 0
                    }
                }
                is BoardChange.OtherChange -> {
                    if (stableFrames >= 3) {
                        s.resetFen(board, s.mySide)
                        s.recordSnapshot(board, myTurn = true)
                        ui.onBoardUpdated(board, s.mySide, null)
                        ui.onLog("盘面已稳定变化，切换我方思考")
                        phase = Phase.MY_TURN
                        return
                    }
                }
                BoardChange.NoChange, BoardChange.InvalidDrop -> Unit
            }
        }
    }

    private suspend fun stepWaitNewGame() {
        val lastBoard = session?.board
        while (currentCoroutineContext().isActive) {
            delay(1000)
            val frame = captureAndRecognize(redetectGrid = cachedGrid == null) ?: continue
            val (board, _) = frame
            if (!board.validate().isValid) continue
            if (lastBoard == null || board != lastBoard) {
                ui.onLog("检测到盘面更新，恢复接管")
                phase = Phase.DETECTING
                return
            }
        }
    }

    private fun restoreUndo(s: Session, undo: HistorySnapshot) {
        val idx = s.snapshots.indexOf(undo)
        if (idx >= 0) {
            while (s.snapshots.size > idx + 1) {
                s.snapshots.removeAt(s.snapshots.lastIndex)
            }
        }
        val sideToMove = if (undo.myTurn) s.mySide else s.mySide.opposite()
        s.resetFen(undo.board, sideToMove)
    }

    private suspend fun captureValidBoard(grid: BoardGrid): BoardState? {
        val frame = driverProvider().captureFrame() ?: return null
        return frame.use {
            val (board, _) = recognizer.recognizeBoard(it, grid)
            if (board.validate().isValid) board else null
        }
    }

    private suspend fun captureStableValidBoard(grid: BoardGrid): BoardState? {
        var prev: BoardState? = null
        for (i in 0 until 4) {
            val cur = captureValidBoard(grid)
            if (cur != null && cur == prev) return cur
            prev = cur
            delay(220)
        }
        return prev
    }

    private suspend fun captureAndRecognize(redetectGrid: Boolean): Pair<BoardState, BoardGrid>? {
        val frame = driverProvider().captureFrame() ?: return null
        return frame.use {
            val prevGrid = cachedGrid
            val grid = if (redetectGrid || prevGrid == null) {
                recognizer.detectBoardGrid(it)?.also { g ->
                    val moved = prevGrid == null ||
                        kotlin.math.abs(g.x0 - prevGrid.x0) > 15f ||
                        kotlin.math.abs(g.y0 - prevGrid.y0) > 15f
                    cachedGrid = g
                    if (moved) {
                        ui.onLog("定位棋盘: (${g.x0.toInt()},${g.y0.toInt()}) ${g.dx.toInt()}x${g.dy.toInt()}")
                    }
                }
            } else {
                prevGrid
            } ?: return null
            val (board, _) = recognizer.recognizeBoard(it, grid)
            Pair(board, grid)
        }
    }

    companion object {
        private const val MAX_SNAPSHOTS = 16
        private const val AWAY_THRESHOLD = 9
    }
}
