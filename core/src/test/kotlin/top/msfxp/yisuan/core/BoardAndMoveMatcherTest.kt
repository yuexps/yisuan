package top.msfxp.yisuan.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BoardAndMoveMatcherTest {

    private val initialRedBoard = BoardState.initialBoard(Side.RED)

    @Test
    fun `初始红方盘面校验与FEN转换正确`() {
        assertTrue(initialRedBoard.validate().isValid)
        assertEquals(Side.RED, initialRedBoard.detectMySide())
        assertTrue(initialRedBoard.isInitialPosition(Side.RED))
        assertEquals(
            "rnbakabnr/9/1c5c1/p1p1p1p1p/9/9/P1P1P1P1P/1C5C1/9/RNBAKABNR w - - 0 1",
            initialRedBoard.toFen(Side.RED, Side.RED),
        )
    }

    @Test
    fun `精准对手走子命中满分合法着法`() {
        val afterRed = initialRedBoard.applyUci("h2e2", Side.RED)
        val afterBlack = afterRed.applyUci("b9c7", Side.RED)
        val legalOppMoves = listOf("a9a8", "b9c7", "b9a7", "h9g7", "c6c5")

        val outcome = MoveMatcher.matchObservation(afterRed, afterBlack, Side.RED, legalOppMoves)
        assertTrue(outcome is MatchOutcome.LegalMove)
        assertEquals("b9c7", (outcome as MatchOutcome.LegalMove).uci)
        assertEquals(5, outcome.score)
    }

    @Test
    fun `存在白点误检与无关子漏认时仍能精准匹配唯一合法着法`() {
        val truth = initialRedBoard.applyUci("h2e2", Side.RED)
        // 黑方走了 h9g7，但观测里：1) 起点 h9 残留白点被误认成 'p'；2) 左下角红车 a0 偶发漏认成空
        val realNext = truth.applyUci("h9g7", Side.RED)
        val noisyObs = BoardState.fromRows(
            listOf(
                "rnbakabpr", // h9(0,7) 残留噪声 'p'
                ".........",
                ".c....nc.", // g7(2,6) 出现黑马 'n'
                "p.p.p.p.p",
                ".........",
                ".........",
                "P.P.P.P.P",
                ".C..C....",
                ".........",
                ".NBAKABNR", // a0(9,0) 红车漏认
            ),
        )
        val legalOppMoves = listOf("a9a8", "b9c7", "h9g7", "h9i7", "c6c5")
        val outcome = MoveMatcher.matchObservation(truth, noisyObs, Side.RED, legalOppMoves)
        assertTrue(outcome is MatchOutcome.LegalMove)
        assertEquals("h9g7", (outcome as MatchOutcome.LegalMove).uci)
        assertEquals(realNext, outcome.nextBoard)
    }

    @Test
    fun `吃子目标格因白光圈漏认时仍能正确推演合法盘面`() {
        val truth = BoardState.fromRows(
            listOf(
                "....kab..",
                "...na....",
                "..c.b...c",
                "p...p.p.n",
                "..p......",
                "....r....",
                "P.....C..",
                "B...N....",
                ".R..A.r..",
                "....KAP..",
            ),
        )
        // 黑车从 (8,6) g1 吃掉红兵 (9,6) g0，但落点 g0 因白光圈被 YOLO 漏认成空
        val occludedObs = BoardState.fromRows(
            listOf(
                "....kab..",
                "...na....",
                "..c.b...c",
                "p...p.p.n",
                "..p......",
                "....r....",
                "P.....C..",
                "B...N....",
                ".R..A....",
                "....KA...",
            ),
        )
        val legalOppMoves = listOf("g1g0", "g1h1", "g1i1", "e4e3")
        val outcome = MoveMatcher.matchObservation(truth, occludedObs, Side.RED, legalOppMoves)
        assertTrue(outcome is MatchOutcome.LegalMove)
        assertEquals("g1g0", (outcome as MatchOutcome.LegalMove).uci)
        assertEquals('r', outcome.nextBoard.pieceAt(9, 6))
    }

    @Test
    fun `JJ象棋开局将两个红车误认成红马时仍能锁定标准32子开局真值`() {
        val jjObs = BoardState.fromRows(
            listOf(
                "rnbakabnr",
                ".........",
                ".c.....c.",
                "p.p.p.p.p",
                ".........",
                ".........",
                "P.P.P.P.P",
                ".C.....C.",
                ".........",
                "NNBAKABNN", // 两个 俥 被误认成 N
            ),
        )
        val matched = MoveMatcher.matchInitialBoard(jjObs)
        assertNotNull(matched)
        assertEquals(initialRedBoard, matched!!.first)
        assertEquals(Side.RED, matched.second)
    }

    @Test
    fun `悔棋匹配历史快照并恢复回合`() {
        val afterRed = initialRedBoard.applyUci("h2e2", Side.RED)
        val afterBlack = afterRed.applyUci("h7e7", Side.RED)
        val history = listOf(
            HistorySnapshot(initialRedBoard, myTurn = true, moveCount = 0),
            HistorySnapshot(afterRed, myTurn = false, moveCount = 1),
            HistorySnapshot(afterBlack, myTurn = true, moveCount = 2),
        )
        val outcome = MoveMatcher.matchObservation(
            truth = afterBlack,
            obs = initialRedBoard,
            mySide = Side.RED,
            legalMoves = listOf("e7e3", "a9a8"),
            snapshots = history,
        )
        assertTrue(outcome is MatchOutcome.Undo)
        assertTrue((outcome as MatchOutcome.Undo).snapshot.myTurn)
    }

    @Test
    fun `大面积遮挡或切离页面正确判定为不可见`() {
        val emptyObs = BoardState.fromRows(List(10) { "........." })
        val outcome = MoveMatcher.matchObservation(initialRedBoard, emptyObs, Side.RED, listOf("a9a8"))
        assertEquals(MatchOutcome.AwayOrOccluded, outcome)
        assertFalse(MoveMatcher.isBoardVisible(initialRedBoard, emptyObs))
    }
}
