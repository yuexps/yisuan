package top.msfxp.yisuan.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 跨平台 YOLO 检测框与网格回归后处理器（Android / Desktop 共用）。 */
object YoloPostProcessor {

    const val INPUT_SIZE = 640
    const val INPUT_AREA = INPUT_SIZE * INPUT_SIZE

    private val YOLO_CLASSES = charArrayOf(
        'n', 'b', 'a', 'k', 'r', 'c', 'p',  // 0..6 黑方
        'R', 'N', 'A', 'K', 'B', 'C', 'P',  // 7..13 红方
    )

    data class BoardBox(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val score: Float)
    data class DetPiece(val code: Char, val score: Float, val cx: Float, val cy: Float, val bw: Float, val bh: Float)
    data class LetterboxMeta(val scale: Float, val padX: Int, val padY: Int, val srcW: Int, val srcH: Int)
    data class RoiRect(
        val srcX1: Int,
        val srcY1: Int,
        val srcX2: Int,
        val srcY2: Int,
        val dstX1: Int,
        val dstY1: Int,
        val dstX2: Int,
        val dstY2: Int,
    )

    fun computeLetterbox(srcW: Int, srcH: Int): LetterboxMeta {
        val scale = min(INPUT_SIZE.toFloat() / srcW, INPUT_SIZE.toFloat() / srcH)
        val nw = (srcW * scale).roundToInt().coerceAtLeast(1)
        val nh = (srcH * scale).roundToInt().coerceAtLeast(1)
        val padX = (INPUT_SIZE - nw) / 2
        val padY = (INPUT_SIZE - nh) / 2
        return LetterboxMeta(scale = scale, padX = padX, padY = padY, srcW = srcW, srcH = srcH)
    }

    /** 计算棋盘外扩 ROI 在原图与 Letterbox 画布中的对应区域。 */
    fun computeRoiRect(grid: BoardGrid, meta: LetterboxMeta, marginCells: Float = 1.15f): RoiRect? {
        val maxDx = max(grid.dx, max(grid.dxTop, grid.dxBot))
        val xMid = grid.x0 + 4f * grid.dx
        val halfW = (4f + marginCells) * maxDx
        val srcX1 = (xMid - halfW).roundToInt().coerceIn(0, meta.srcW)
        val srcX2 = (xMid + halfW).roundToInt().coerceIn(srcX1, meta.srcW)
        val srcY1 = (grid.y0 - marginCells * grid.dy).roundToInt().coerceIn(0, meta.srcH)
        val srcY2 = (grid.y0 + (9f + marginCells) * grid.dy).roundToInt().coerceIn(srcY1, meta.srcH)

        val dstX1 = (meta.padX + srcX1 * meta.scale).roundToInt().coerceIn(0, INPUT_SIZE)
        val dstY1 = (meta.padY + srcY1 * meta.scale).roundToInt().coerceIn(0, INPUT_SIZE)
        val dstX2 = (meta.padX + srcX2 * meta.scale).roundToInt().coerceIn(dstX1, INPUT_SIZE)
        val dstY2 = (meta.padY + srcY2 * meta.scale).roundToInt().coerceIn(dstY1, INPUT_SIZE)

        if (srcX2 <= srcX1 || srcY2 <= srcY1 || dstX2 <= dstX1 || dstY2 <= dstY1) return null
        return RoiRect(srcX1, srcY1, srcX2, srcY2, dstX1, dstY1, dstX2, dstY2)
    }

    /** 将 ARGB 像素数组转为 CHW 归一化 Float 缓冲。 */
    fun argbToChwFloat(pixels: IntArray, outBuf: FloatArray) {
        val inv255 = 1f / 255f
        for (i in 0 until INPUT_AREA) {
            val p = pixels[i]
            outBuf[i] = ((p shr 16) and 0xFF) * inv255
            outBuf[INPUT_AREA + i] = ((p shr 8) and 0xFF) * inv255
            outBuf[INPUT_AREA * 2 + i] = (p and 0xFF) * inv255
        }
    }

    /** 解析 YOLO 原始输出张量并执行 NMS。 */
    fun decodeOutput(
        rawOut: Array<FloatArray>,
        meta: LetterboxMeta,
        confTh: Float = 0.45f,
    ): Pair<BoardBox?, List<DetPiece>> {
        var bestBoard: BoardBox? = null
        val rawPieces = ArrayList<DetPiece>(48)
        for (row in rawOut) {
            val obj = row[4]
            if (obj <= confTh) continue
            var bestCls = 0
            var bestProb = row[5]
            for (c in 1 until 15) {
                val pr = row[5 + c]
                if (pr > bestProb) {
                    bestProb = pr
                    bestCls = c
                }
            }
            val score = obj * bestProb
            if (score <= confTh) continue

            val cx = (row[0] - meta.padX) / meta.scale
            val cy = (row[1] - meta.padY) / meta.scale
            val bw = row[2] / meta.scale
            val bh = row[3] / meta.scale
            if (bestCls == 14) {
                if (score >= 0.45f && (bestBoard == null || score > bestBoard.score)) {
                    bestBoard = BoardBox(cx - bw * 0.5f, cy - bh * 0.5f, cx + bw * 0.5f, cy + bh * 0.5f, score)
                }
            } else {
                rawPieces.add(DetPiece(YOLO_CLASSES[bestCls], score, cx, cy, bw, bh))
            }
        }
        return Pair(bestBoard, nmsPieces(rawPieces, 0.45f))
    }

    /** 由棋盘框与棋子坐标回归 9x10 透视网格。 */
    fun fitBoardGrid(
        boardBox: BoardBox?,
        pieces: List<DetPiece>,
        screenW: Int,
        screenH: Int,
    ): BoardGrid? {
        if (boardBox == null) return null
        val bwBox = boardBox.x2 - boardBox.x1
        val bhBox = boardBox.y2 - boardBox.y1
        if (bwBox < 160f || bhBox < 160f) return null

        val inPieces = pieces.filter {
            it.cx in (boardBox.x1 - 12f)..(boardBox.x2 + 12f) &&
                it.cy in (boardBox.y1 - 12f)..(boardBox.y2 + 12f)
        }
        val pw = if (inPieces.isNotEmpty()) median(inPieces.map { it.bw }) else bwBox / 9.2f
        val ph = if (inPieces.isNotEmpty()) median(inPieces.map { it.bh }) else bhBox / 10.2f

        // 在不同棋盘边框留白假设中择优作为初值，避免残局时底线棋子落出 0..9
        var bestMargin = 0.52f
        var bestInliers = -1
        var bestErrSum = Float.MAX_VALUE
        for (m in floatArrayOf(0.05f, 0.28f, 0.52f)) {
            val tx0 = boardBox.x1 + pw * m
            val tdx = (bwBox - pw * (2f * m)) / 8f
            val ty0 = boardBox.y1 + ph * m
            val tdy = (bhBox - ph * (2f * m)) / 9f
            if (tdx <= 1f || tdy <= 1f) continue
            var inliers = 0
            var errSum = 0f
            for (p in inPieces) {
                val rf = (p.cy - ty0) / tdy
                val cf = (p.cx - tx0) / tdx
                val ri = rf.roundToInt()
                val ci = cf.roundToInt()
                val er = abs(rf - ri)
                val ec = abs(cf - ci)
                if (ri in 0..9 && ci in 0..8 && er < 0.38f && ec < 0.38f) {
                    inliers++
                    errSum += er + ec
                }
            }
            if (inliers > bestInliers || (inliers == bestInliers && errSum < bestErrSum)) {
                bestInliers = inliers
                bestErrSum = errSum
                bestMargin = m
            }
        }

        var x0 = boardBox.x1 + pw * bestMargin
        var dx = (bwBox - pw * (2f * bestMargin)) / 8f
        var y0 = boardBox.y1 + ph * bestMargin
        var dy = (bhBox - ph * (2f * bestMargin)) / 9f
        var dxTop = dx
        var dxBot = dx

        if (inPieces.size >= 4) {
            val ptsR = ArrayList<Float>()
            val ptsC = ArrayList<Float>()
            val ptsX = ArrayList<Float>()
            val ptsY = ArrayList<Float>()
            for (p in inPieces) {
                val rf = (p.cy - y0) / dy
                val cf = (p.cx - x0) / dx
                val ri = rf.roundToInt()
                val ci = cf.roundToInt()
                if (ri in 0..9 && ci in 0..8 && abs(rf - ri) < 0.38f && abs(cf - ci) < 0.38f) {
                    ptsR.add(ri.toFloat())
                    ptsC.add(ci.toFloat())
                    ptsX.add(p.cx)
                    ptsY.add(p.cy)
                }
            }
            if (ptsR.size >= 4) {
                val rSpan = (ptsR.maxOrNull() ?: 0f) - (ptsR.minOrNull() ?: 0f)
                val cSpan = (ptsC.maxOrNull() ?: 0f) - (ptsC.minOrNull() ?: 0f)
                if (rSpan >= 3f) {
                    val (y0Fit, dyFit) = olsLine(ptsR, ptsY)
                    if (dyFit in (0.85f * dy)..(1.15f * dy)) {
                        y0 = y0Fit
                        dy = dyFit
                    }
                }
                if (cSpan >= 3f) {
                    val (x0Fit, dxFit) = olsLine(ptsC, ptsX)
                    if (dxFit in (0.85f * dx)..(1.15f * dx)) {
                        x0 = x0Fit
                        dx = dxFit
                        dxTop = dx
                        dxBot = dx
                    }
                    if (ptsR.size >= 6) {
                        val fitted = fitPerspective(ptsR, ptsC, ptsX, dx)
                        dxTop = fitted.first
                        dxBot = fitted.second
                    }
                }
            }
        }

        return BoardGrid(
            x0 = x0,
            y0 = y0,
            dx = dx,
            dy = dy,
            screenW = screenW,
            screenH = screenH,
            dxTop = dxTop,
            dxBot = dxBot,
        )
    }

    /** 将检测到的棋子映射到 10x9 不可变盘面。 */
    fun mapToBoard(
        boardBox: BoardBox?,
        pieces: List<DetPiece>,
        grid: BoardGrid,
    ): Pair<BoardState, Float> {
        val cells = Array(BoardState.ROWS) { CharArray(BoardState.COLS) { BoardState.EMPTY } }
        val scores = Array(BoardState.ROWS) { FloatArray(BoardState.COLS) }
        if (boardBox == null && pieces.isEmpty()) {
            return Pair(BoardState.fromGrid(cells), 0f)
        }

        val xMid = grid.x0 + 4f * grid.dx
        val padX = grid.dx * 0.5f
        val padY = grid.dy * 0.5f
        for (p in pieces) {
            if (boardBox != null) {
                if (p.cx !in (boardBox.x1 - padX)..(boardBox.x2 + padX) ||
                    p.cy !in (boardBox.y1 - padY)..(boardBox.y2 + padY)
                ) {
                    continue
                }
            }
            val rf = (p.cy - grid.y0) / grid.dy
            val ri = rf.roundToInt()
            if (ri !in 0..9 || abs(rf - ri) > 0.48f) continue
            val rowDx = grid.dxTop + (grid.dxBot - grid.dxTop) * (ri / 9f)
            val cf = (p.cx - xMid) / rowDx + 4f
            val ci = cf.roundToInt()
            if (ci !in 0..8 || abs(cf - ci) > 0.48f) continue
            if (p.score > scores[ri][ci]) {
                scores[ri][ci] = p.score
                cells[ri][ci] = p.code
            }
        }

        var minConf = 1f
        for (r in 0 until BoardState.ROWS) {
            for (c in 0 until BoardState.COLS) {
                if (scores[r][c] > 0f && scores[r][c] < minConf) minConf = scores[r][c]
            }
        }
        return Pair(BoardState.fromGrid(cells).sanitized(), minConf)
    }

    private fun fitPerspective(
        ptsR: List<Float>,
        ptsC: List<Float>,
        ptsX: List<Float>,
        dx: Float,
    ): Pair<Float, Float> {
        val upC = ArrayList<Float>()
        val upX = ArrayList<Float>()
        val upR = ArrayList<Float>()
        val dnC = ArrayList<Float>()
        val dnX = ArrayList<Float>()
        val dnR = ArrayList<Float>()
        for (i in ptsR.indices) {
            if (ptsR[i] <= 3f) {
                upC.add(ptsC[i]); upX.add(ptsX[i]); upR.add(ptsR[i])
            } else if (ptsR[i] >= 6f) {
                dnC.add(ptsC[i]); dnX.add(ptsX[i]); dnR.add(ptsR[i])
            }
        }
        if (upC.size < 3 || dnC.size < 3) return Pair(dx, dx)
        val upSpan = (upC.maxOrNull() ?: 0f) - (upC.minOrNull() ?: 0f)
        val dnSpan = (dnC.maxOrNull() ?: 0f) - (dnC.minOrNull() ?: 0f)
        if (upSpan < 4f || dnSpan < 4f) return Pair(dx, dx)

        val (_, dxUp) = olsLine(upC, upX)
        val (_, dxDn) = olsLine(dnC, dnX)
        val rSpan = dnR.average().toFloat() - upR.average().toFloat()
        if (rSpan < 3f) return Pair(dx, dx)

        val slope = (dxDn - dxUp) / rSpan
        return if (slope * 9f > 0f && slope * 9f <= dx * 0.14f) {
            Pair(dx - slope * 4.5f, dx + slope * 4.5f)
        } else {
            Pair(dx, dx)
        }
    }

    private fun nmsPieces(items: List<DetPiece>, iouThresh: Float): List<DetPiece> {
        if (items.isEmpty()) return emptyList()
        val sorted = items.sortedByDescending { it.score }
        val kept = ArrayList<DetPiece>(36)
        for (cand in sorted) {
            if (kept.none { iou(cand, it) > iouThresh }) {
                kept.add(cand)
            }
        }
        return kept
    }

    private fun iou(a: DetPiece, b: DetPiece): Float {
        val iw = max(0f, min(a.cx + a.bw * 0.5f, b.cx + b.bw * 0.5f) - max(a.cx - a.bw * 0.5f, b.cx - b.bw * 0.5f))
        val ih = max(0f, min(a.cy + a.bh * 0.5f, b.cy + b.bh * 0.5f) - max(a.cy - a.bh * 0.5f, b.cy - b.bh * 0.5f))
        val inter = iw * ih
        val union = a.bw * a.bh + b.bw * b.bh - inter + 1e-6f
        return inter / union
    }

    private fun olsLine(xs: List<Float>, ys: List<Float>): Pair<Float, Float> {
        val n = xs.size
        var xm = 0f
        var ym = 0f
        for (i in 0 until n) {
            xm += xs[i]
            ym += ys[i]
        }
        xm /= n
        ym /= n
        var num = 0f
        var den = 0f
        for (i in 0 until n) {
            val d = xs[i] - xm
            num += d * (ys[i] - ym)
            den += d * d
        }
        if (den < 1e-6f) return Pair(ym, 0f)
        val b = num / den
        return Pair(ym - b * xm, b)
    }

    private fun median(values: List<Float>): Float {
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }
}
