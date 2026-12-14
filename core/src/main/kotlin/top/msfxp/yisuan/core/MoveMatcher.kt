package top.msfxp.yisuan.core

/** 历史真值快照（用于悔棋匹配与回合恢复）。 */
data class HistorySnapshot(
    val board: BoardState,
    val myTurn: Boolean,
    val moveCount: Int,
)

/** 视觉观测与内部合法真值棋盘的匹配结果。 */
sealed interface MatchOutcome {
    data object AwayOrOccluded : MatchOutcome
    data object StayUnchanged : MatchOutcome
    data object NewGame : MatchOutcome
    data class Undo(val snapshot: HistorySnapshot) : MatchOutcome
    data class LegalMove(val uci: String, val score: Int, val nextBoard: BoardState) : MatchOutcome
}

/** 基于合法着法集合的最大似然盘面匹配器（容忍单格漏认、白点/光圈与边缘遮挡）。 */
object MoveMatcher {

    /** 计算两个盘面之间非空棋子完全一致的格数。 */
    fun matchedPieceCount(truth: BoardState, obs: BoardState): Int {
        var matched = 0
        for (r in 0 until BoardState.ROWS) {
            for (c in 0 until BoardState.COLS) {
                val t = truth.pieceAt(r, c)
                if (t != BoardState.EMPTY && obs.pieceAt(r, c) == t) matched++
            }
        }
        return matched
    }

    /** 计算两个盘面的总差异格数。 */
    fun diffCount(a: BoardState, b: BoardState): Int {
        var diff = 0
        for (r in 0 until BoardState.ROWS) {
            for (c in 0 until BoardState.COLS) {
                if (a.pieceAt(r, c) != b.pieceAt(r, c)) diff++
            }
        }
        return diff
    }

    /** 判断视觉观测是否可见（未切离棋盘也未被大弹窗遮挡）。 */
    fun isBoardVisible(truth: BoardState, obs: BoardState): Boolean {
        val total = truth.pieceCount()
        if (total == 0) return false
        val minRequired = (total * 0.55f).toInt().coerceAtLeast(3)
        return matchedPieceCount(truth, obs) >= minRequired
    }

    /** 检查是否匹配标准 32 子初始开局（允许少量字形误认，如 JJ 象棋 俥/傌）。 */
    fun matchInitialBoard(obs: BoardState): Pair<BoardState, Side>? {
        val side = obs.detectMySide() ?: return null
        val stdInit = BoardState.initialBoard(side)
        if (matchedPieceCount(stdInit, obs) >= 28 && obs.pieceCount() in 28..32) {
            return Pair(stdInit, side)
        }
        return null
    }

    /** 将原始视觉观测 obs 与当前真值 truth、合法着法列表及历史快照做统一最大似然匹配。 */
    fun matchObservation(
        truth: BoardState,
        obs: BoardState,
        mySide: Side,
        legalMoves: List<String>,
        snapshots: List<HistorySnapshot> = emptyList(),
    ): MatchOutcome {
        // 1. 精准无变化快速返回
        if (obs == truth) return MatchOutcome.StayUnchanged

        // 2. 检查是否被大弹窗遮挡或已切离棋盘
        if (!isBoardVisible(truth, obs)) {
            // 大面积不同时仍检查是否直接切到了 32 子新开局
            if (!truth.isInitialPosition(mySide)) {
                val init = BoardState.initialBoard(mySide)
                if (matchedPieceCount(init, obs) >= 28 && obs.pieceCount() in 28..32) {
                    return MatchOutcome.NewGame
                }
            }
            return MatchOutcome.AwayOrOccluded
        }

        // 3. 在合法着法集合中寻找最高局部证据得分着法
        var bestUci: String? = null
        var bestScore = 0
        var secondScore = 0
        for (uci in legalMoves) {
            val score = scoreCandidateMove(truth, obs, uci, mySide)
            if (score > bestScore) {
                secondScore = bestScore
                bestScore = score
                bestUci = uci
            } else if (score > secondScore) {
                secondScore = score
            }
        }

        // 4. 命中明确合法着法：满分 5 分或高分 >= 3 且显著优于次优候选
        if (bestUci != null && bestScore >= 3 && (bestScore >= 4 || bestScore > secondScore)) {
            val nextBoard = truth.applyUci(bestUci, mySide)
            return MatchOutcome.LegalMove(bestUci, bestScore, nextBoard)
        }

        // 5. 检查是否高度匹配历史快照（悔棋）
        val truthDiff = diffCount(truth, obs)
        var bestUndo: HistorySnapshot? = null
        var bestUndoDiff = Int.MAX_VALUE
        for (i in snapshots.lastIndex - 1 downTo 0) {
            val snap = snapshots[i]
            val d = diffCount(snap.board, obs)
            if (d < bestUndoDiff) {
                bestUndoDiff = d
                bestUndo = snap
            }
        }
        if (bestUndo != null && bestUndoDiff <= 1 && bestUndoDiff + 2 <= truthDiff) {
            return MatchOutcome.Undo(bestUndo)
        }

        // 6. 检查是否切回了 32 子新开局
        if (!truth.isInitialPosition(mySide)) {
            val init = BoardState.initialBoard(mySide)
            if (matchedPieceCount(init, obs) >= 28 && obs.pieceCount() in 28..32 && diffCount(init, obs) < truthDiff - 3) {
                return MatchOutcome.NewGame
            }
        }

        return MatchOutcome.StayUnchanged
    }

    /** 计算单步合法着法在 (src, dst) 两格上相对原盘面的局部证据得分（满分 5 分）。 */
    fun scoreCandidateMove(
        truth: BoardState,
        obs: BoardState,
        uci: String,
        mySide: Side,
    ): Int {
        val (src, dst) = BoardState.uciToCells(uci, mySide)
        val piece = truth.pieceAt(src.row, src.col)
        val origDst = truth.pieceAt(dst.row, dst.col)
        val obsSrc = obs.pieceAt(src.row, src.col)
        val obsDst = obs.pieceAt(dst.row, dst.col)

        var score = 0
        // 起点证据
        score += when {
            obsSrc == BoardState.EMPTY -> 2
            obsSrc == piece -> -3
            else -> 1
        }
        // 终点证据
        score += when {
            obsDst == piece -> 3
            origDst != BoardState.EMPTY && obsDst == origDst -> -3
            origDst != BoardState.EMPTY && obsDst == BoardState.EMPTY -> 1
            obsDst != BoardState.EMPTY && obsDst != origDst -> 1
            else -> 0
        }
        return score
    }
}
