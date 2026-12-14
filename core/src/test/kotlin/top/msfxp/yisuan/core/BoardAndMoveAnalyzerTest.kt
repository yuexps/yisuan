package top.msfxp.yisuan.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BoardAndMoveAnalyzerTest {

    private val initialRedBoard = BoardState.fromRows(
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
            "RNBAKABNR",
        ),
    )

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
    fun `我方中炮与对手黑车沉底精确识别`() {
        val afterRed = initialRedBoard.applyUci("h2e2", Side.RED)
        assertEquals("炮二平五", initialRedBoard.formatMoveCn("h2e2", Side.RED))

        val myChange = MoveAnalyzer.analyze(initialRedBoard, afterRed, Side.RED)
        assertEquals(BoardChange.ExactMove(Side.RED, "h2e2"), myChange)

        val afterBlack = afterRed.applyUci("a9a8", Side.RED)
        val oppChange = MoveAnalyzer.analyze(afterRed, afterBlack, Side.RED)
        assertEquals(BoardChange.ExactMove(Side.BLACK, "a9a8"), oppChange)
    }

    @Test
    fun `对手落点被白光圈遮挡漏认时仍能判定对手已动`() {
        val before = BoardState.fromRows(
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
                "....KA...",
            ),
        )
        val afterOccluded = BoardState.fromRows(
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
        val change = MoveAnalyzer.analyze(before, afterOccluded, Side.RED)
        assertTrue(change is BoardChange.OpponentMovedFuzzy)
    }

    @Test
    fun `动画特效导致棋子骤减两子及以上判定为无效脏帧`() {
        val dropped = BoardState.fromRows(
            listOf(
                "rnbakabnr",
                ".........",
                ".c.....c.",
                "p.p.p.p.p",
                ".........",
                ".........",
                "P.P.P.P.P",
                ".........",
                ".........",
                "RNBAKABNR",
            ),
        )
        assertEquals(BoardChange.InvalidDrop, MoveAnalyzer.analyze(initialRedBoard, dropped, Side.RED))
    }

    @Test
    fun `悔棋匹配历史快照并精确恢复当时回合`() {
        val afterRed = initialRedBoard.applyUci("h2e2", Side.RED)
        val afterBlack = afterRed.applyUci("h7e7", Side.RED)
        val history = listOf(
            HistorySnapshot(initialRedBoard, myTurn = true, moveCount = 0),
            HistorySnapshot(afterRed, myTurn = false, moveCount = 1),
            HistorySnapshot(afterBlack, myTurn = true, moveCount = 2),
        )

        val undoToStart = MoveAnalyzer.findUndoSnapshot(history, initialRedBoard)
        assertNotNull(undoToStart)
        assertTrue(undoToStart!!.myTurn)

        val undoToAfterRed = MoveAnalyzer.findUndoSnapshot(history, afterRed)
        assertNotNull(undoToAfterRed)
        assertFalse(undoToAfterRed!!.myTurn)
    }

    @Test
    fun `将帅照面与越界仕相被判为非法盘面`() {
        val flyingGeneral = BoardState.fromRows(
            listOf(
                "....k....",
                ".........",
                ".........",
                ".........",
                ".........",
                ".........",
                ".........",
                ".........",
                ".........",
                "....K....",
            ),
        )
        assertFalse(flyingGeneral.validate().isValid)

        val badAdvisor = BoardState.fromRows(
            listOf(
                "....kab.r",
                "....a..c.",
                "..c.b.n..",
                "p.pR..p.p",
                "....C....",
                "......P..",
                "P.P.P...P",
                "......NC.",
                "........R",
                ".raAKAB..",
            ),
        )
        assertFalse(badAdvisor.validate().isValid)
        val cleaned = badAdvisor.sanitized()
        assertTrue(cleaned.validate().isValid)
        assertEquals(BoardState.EMPTY, cleaned.pieceAt(9, 2))

        val tooManyRooks = BoardState.fromRows(
            listOf(
                "....k....",
                "....p....",
                ".........",
                ".........",
                ".........",
                ".........",
                ".........",
                "R........",
                ".........",
                "R...K...R",
            ),
        )
        assertFalse(tooManyRooks.validate().isValid)
    }
}
