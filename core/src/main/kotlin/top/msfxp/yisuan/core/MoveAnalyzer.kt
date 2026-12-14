package top.msfxp.yisuan.core

/** 单格差异记录。 */
data class CellDiff(
    val row: Int,
    val col: Int,
    val before: Char,
    val after: Char,
)

/** 历史盘面快照（记录当时轮到哪一方，用于悔棋精确恢复回合）。 */
data class HistorySnapshot(
    val board: BoardState,
    val myTurn: Boolean,
    val moveCount: Int,
)

/** 盘面变化语义分类。 */
sealed interface BoardChange {
    data object NoChange : BoardChange
    data object InvalidDrop : BoardChange
    data class ExactMove(val mover: Side, val uci: String) : BoardChange
    data class OpponentMovedFuzzy(val reason: String) : BoardChange
    data object MyMovedFuzzy : BoardChange
    data object OtherChange : BoardChange
}

/** 纯逻辑盘面差分分析器：区分精准单步走子、光圈遮挡模糊走子与特效脏帧。 */
object MoveAnalyzer {

    fun analyze(prev: BoardState, curr: BoardState, mySide: Side): BoardChange {
        if (prev == curr) return BoardChange.NoChange
        if (curr.pieceCount() <= prev.pieceCount() - 2) return BoardChange.InvalidDrop

        val diffs = collectDiffs(prev, curr)
        inferExactMove(diffs, mySide)?.let { return it }

        val oppSide = mySide.opposite()
        var oppLeft = 0
        var oppArrived = 0
        var myLeft = 0
        var myArrived = 0

        for (d in diffs) {
            if (oppSide.owns(d.before) && d.after == BoardState.EMPTY) oppLeft++
            if (oppSide.owns(d.after) && d.after != d.before) oppArrived++
            if (mySide.owns(d.before) && d.after == BoardState.EMPTY) myLeft++
            if (mySide.owns(d.after) && d.after != d.before) myArrived++
        }

        if (oppLeft >= 1 && oppArrived >= 1) {
            return BoardChange.OpponentMovedFuzzy("对手棋子移动(${diffs.size}格变化)")
        }
        if (oppLeft >= 1 && myArrived == 0) {
            return BoardChange.OpponentMovedFuzzy("对手棋子离位")
        }
        if (oppArrived >= 1 && myLeft == 0 && myArrived == 0) {
            return BoardChange.OpponentMovedFuzzy("对手新落点出现")
        }
        if (myLeft >= 1 && oppLeft == 0) {
            return BoardChange.MyMovedFuzzy
        }
        return BoardChange.OtherChange
    }

    /** 仅当盘面精准回退到历史栈中的某一帧时判定为悔棋。 */
    fun findUndoSnapshot(history: List<HistorySnapshot>, current: BoardState): HistorySnapshot? {
        for (i in history.lastIndex - 1 downTo 0) {
            if (history[i].board == current) return history[i]
        }
        return null
    }

    private fun collectDiffs(prev: BoardState, curr: BoardState): List<CellDiff> {
        val diffs = ArrayList<CellDiff>(4)
        for (r in 0 until BoardState.ROWS) {
            for (c in 0 until BoardState.COLS) {
                val p = prev.pieceAt(r, c)
                val n = curr.pieceAt(r, c)
                if (p != n) diffs.add(CellDiff(r, c, p, n))
            }
        }
        return diffs
    }

    private fun inferExactMove(diffs: List<CellDiff>, mySide: Side): BoardChange.ExactMove? {
        if (diffs.size != 2) return null
        val d0 = diffs[0]
        val d1 = diffs[1]
        matchSingleMove(d0, d1, mySide)?.let { return it }
        matchSingleMove(d1, d0, mySide)?.let { return it }
        return null
    }

    private fun matchSingleMove(src: CellDiff, dst: CellDiff, mySide: Side): BoardChange.ExactMove? {
        val piece = src.before
        if (piece == BoardState.EMPTY || src.after != BoardState.EMPTY) return null
        if (dst.after != piece) return null
        val mover = if (piece.isUpperCase()) Side.RED else Side.BLACK
        if (mover.owns(dst.before)) return null
        val uci = BoardState.cellsToUci(Cell(src.row, src.col), Cell(dst.row, dst.col), mySide)
        return BoardChange.ExactMove(mover, uci)
    }
}
