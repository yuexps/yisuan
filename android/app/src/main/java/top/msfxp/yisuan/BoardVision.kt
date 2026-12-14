package top.msfxp.yisuan

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 9x10 交叉点网格（支持梯形透视）。 */
data class BoardGrid(
    val x0: Float,
    val y0: Float,
    val dx: Float,
    val dy: Float,
    val screenW: Int,
    val screenH: Int,
    val dxTop: Float = dx,
    val dxBot: Float = dx,
) {
    fun cellCenter(row: Int, col: Int): Pair<Int, Int> {
        val xMid = x0 + 4f * dx
        val rowDx = dxTop + (dxBot - dxTop) * (row / 9f)
        val cx = xMid + (col - 4f) * rowDx
        val cy = y0 + row * dy
        return Pair(cx.roundToInt(), cy.roundToInt())
    }
}

/** ONNX 棋盘定位与棋子识别。 */
class BoardVision(private val context: Context) {

    private val ortEnv: OrtEnvironment = OrtEnvironment.getEnvironment()
    private var session: OrtSession? = null
    private var inputName: String = "images"

    private data class BoardBox(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val score: Float)
    private data class DetPiece(val code: Char, val score: Float, val cx: Float, val cy: Float, val bw: Float, val bh: Float)

    init {
        ensureLoaded()
    }

    fun isReady(): Boolean = session != null

    @Synchronized
    fun ensureLoaded(): Boolean {
        if (session != null) return true
        return try {
            val modelBytes = context.assets.open(MODEL_ASSET).use { it.readBytes() }
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(4)
            }
            val s = ortEnv.createSession(modelBytes, opts)
            inputName = s.inputNames.firstOrNull() ?: "images"
            session = s
            true
        } catch (e: Exception) {
            Log.e(TAG, "ONNX 模型加载失败: ${e.message}")
            false
        }
    }

    @Synchronized
    fun close() {
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
    }

    /** letterbox 预处理并推理。 */
    @Synchronized
    private fun runYolo(bitmap: Bitmap, confTh: Float = 0.35f): Pair<BoardBox?, List<DetPiece>> {
        val sess = session ?: run {
            if (!ensureLoaded()) return Pair(null, emptyList())
            session ?: return Pair(null, emptyList())
        }

        val w = bitmap.width
        val h = bitmap.height
        val scale = min(INPUT_SIZE.toFloat() / w, INPUT_SIZE.toFloat() / h)
        val nw = (w * scale).roundToInt().coerceAtLeast(1)
        val nh = (h * scale).roundToInt().coerceAtLeast(1)
        val padX = (INPUT_SIZE - nw) / 2
        val padY = (INPUT_SIZE - nh) / 2

        val resized = Bitmap.createScaledBitmap(bitmap, nw, nh, true)
        val canvasBmp = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(canvasBmp)
        canvas.drawColor(Color.rgb(114, 114, 114))
        canvas.drawBitmap(resized, padX.toFloat(), padY.toFloat(), Paint(Paint.FILTER_BITMAP_FLAG))
        resized.recycle()

        val area = INPUT_SIZE * INPUT_SIZE
        val pixels = IntArray(area)
        canvasBmp.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        canvasBmp.recycle()

        val inputData = FloatArray(3 * area)
        val inv255 = 1f / 255f
        for (i in 0 until area) {
            val p = pixels[i]
            inputData[i] = ((p shr 16) and 0xFF) * inv255
            inputData[area + i] = ((p shr 8) and 0xFF) * inv255
            inputData[area * 2 + i] = (p and 0xFF) * inv255
        }

        val shape = longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
        val rawOut: Array<FloatArray>
        OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(inputData), shape).use { tensor ->
            sess.run(mapOf(inputName to tensor)).use { result ->
                @Suppress("UNCHECKED_CAST")
                rawOut = (result[0].value as Array<Array<FloatArray>>)[0]
            }
        }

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

            val cx = (row[0] - padX) / scale
            val cy = (row[1] - padY) / scale
            val bw = row[2] / scale
            val bh = row[3] / scale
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

    private fun nmsPieces(items: List<DetPiece>, iouThresh: Float): List<DetPiece> {
        if (items.isEmpty()) return emptyList()
        val sorted = items.sortedByDescending { it.score }
        val kept = ArrayList<DetPiece>(36)
        for (cand in sorted) {
            var suppressed = false
            for (k in kept) {
                if (iou(cand, k) > iouThresh) {
                    suppressed = true
                    break
                }
            }
            if (!suppressed) kept.add(cand)
        }
        return kept
    }

    private fun iou(a: DetPiece, b: DetPiece): Float {
        val ax1 = a.cx - a.bw * 0.5f
        val ay1 = a.cy - a.bh * 0.5f
        val ax2 = a.cx + a.bw * 0.5f
        val ay2 = a.cy + a.bh * 0.5f
        val bx1 = b.cx - b.bw * 0.5f
        val by1 = b.cy - b.bh * 0.5f
        val bx2 = b.cx + b.bw * 0.5f
        val by2 = b.cy + b.bh * 0.5f
        val iw = max(0f, min(ax2, bx2) - max(ax1, bx1))
        val ih = max(0f, min(ay2, by2) - max(ay1, by1))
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
            val dx = xs[i] - xm
            num += dx * (ys[i] - ym)
            den += dx * dx
        }
        if (den < 1e-6f) return Pair(ym, 0f)
        val b = num / den
        return Pair(ym - b * xm, b)
    }

    /** 由棋盘框与棋子坐标回归 9x10 网格。 */
    fun detectBoardGrid(bitmap: Bitmap): BoardGrid? {
        val (boardBox, pieces) = runYolo(bitmap)
        if (boardBox == null) return null

        val bwBox = boardBox.x2 - boardBox.x1
        val bhBox = boardBox.y2 - boardBox.y1
        if (bwBox < 160f || bhBox < 160f) return null

        val inPieces = pieces.filter {
            it.cx in (boardBox.x1 - 10f)..(boardBox.x2 + 10f) &&
                it.cy in (boardBox.y1 - 10f)..(boardBox.y2 + 10f)
        }
        val pw = if (inPieces.isNotEmpty()) median(inPieces.map { it.bw }) else bwBox / 9.2f
        val ph = if (inPieces.isNotEmpty()) median(inPieces.map { it.bh }) else bhBox / 10.2f

        var x0 = boardBox.x1 + pw * 0.52f
        var dx = (bwBox - pw * 1.04f) / 8f
        var y0 = boardBox.y1 + ph * 0.52f
        var dy = (bhBox - ph * 1.04f) / 9f
        var dxTop = dx
        var dxBot = dx

        if (inPieces.size >= 6) {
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
            if (ptsR.size >= 6) {
                val rSpan = (ptsR.maxOrNull() ?: 0f) - (ptsR.minOrNull() ?: 0f)
                val cSpan = (ptsC.maxOrNull() ?: 0f) - (ptsC.minOrNull() ?: 0f)
                if (rSpan >= 4f) {
                    val (y0Fit, dyFit) = olsLine(ptsR, ptsY)
                    if (dyFit in (0.85f * dy)..(1.15f * dy)) {
                        y0 = y0Fit
                        dy = dyFit
                    }
                }
                if (cSpan >= 4f) {
                    val (x0Fit, dxFit) = olsLine(ptsC, ptsX)
                    if (dxFit in (0.85f * dx)..(1.15f * dx)) {
                        x0 = x0Fit
                        dx = dxFit
                        dxTop = dx
                        dxBot = dx
                    }
                    // 拟合梯形透视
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
                    if (upC.size >= 3 && dnC.size >= 3) {
                        val upCSpan = (upC.maxOrNull() ?: 0f) - (upC.minOrNull() ?: 0f)
                        val dnCSpan = (dnC.maxOrNull() ?: 0f) - (dnC.minOrNull() ?: 0f)
                        if (upCSpan >= 4f && dnCSpan >= 4f) {
                            val (_, dxUp) = olsLine(upC, upX)
                            val (_, dxDn) = olsLine(dnC, dnX)
                            val rUp = upR.average().toFloat()
                            val rDn = dnR.average().toFloat()
                            if (rDn - rUp >= 3f) {
                                val slope = (dxDn - dxUp) / (rDn - rUp)
                                if (slope * 9f > 0f && slope * 9f <= dx * 0.14f) {
                                    dxTop = dx - slope * 4.5f
                                    dxBot = dx + slope * 4.5f
                                }
                            }
                        }
                    }
                }
            }
        }

        val grid = BoardGrid(
            x0 = x0,
            y0 = y0,
            dx = dx,
            dy = dy,
            screenW = bitmap.width,
            screenH = bitmap.height,
            dxTop = dxTop,
            dxBot = dxBot,
        )
        Log.d(TAG, "Grid detected: $grid")
        return grid
    }

    /** 识别棋盘，返回盘面与最低置信度。 */
    fun recognizeBoard(bitmap: Bitmap, grid: BoardGrid): Pair<Array<CharArray>, Float> {
        val board = Array(10) { CharArray(9) { EMPTY } }
        val scores = Array(10) { FloatArray(9) }
        val (boardBox, pieces) = runYolo(bitmap)
        if (boardBox == null && pieces.isEmpty()) return Pair(board, 0f)

        val xMid = grid.x0 + 4f * grid.dx
        for (p in pieces) {
            if (boardBox != null) {
                val padX = grid.dx * 0.3f
                val padY = grid.dy * 0.3f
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
                board[ri][ci] = p.code
            }
        }

        var minConf = 1f
        for (r in 0 until 10) {
            for (c in 0 until 9) {
                if (scores[r][c] > 0f && scores[r][c] < minConf) minConf = scores[r][c]
            }
        }
        return Pair(board, minConf)
    }

    private fun median(values: List<Float>): Float {
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    companion object {
        private const val TAG = "Yisuan"
        private const val MODEL_ASSET = "xiangqi_yolo.onnx"
        private const val INPUT_SIZE = 640
        const val EMPTY = '.'

        private val YOLO_CLASSES = charArrayOf(
            'n', 'b', 'a', 'k', 'r', 'c', 'p',  // 0..6 黑方
            'R', 'N', 'A', 'K', 'B', 'C', 'P',  // 7..13 红方
        )

        private val INITIAL_RED_BOTTOM = arrayOf(
            "rnbakabnr".toCharArray(),
            ".........".toCharArray(),
            ".c.....c.".toCharArray(),
            "p.p.p.p.p".toCharArray(),
            ".........".toCharArray(),
            ".........".toCharArray(),
            "P.P.P.P.P".toCharArray(),
            ".C.....C.".toCharArray(),
            ".........".toCharArray(),
            "RNBAKABNR".toCharArray(),
        )

        private val PIECE_CN = mapOf(
            'K' to "帥", 'A' to "仕", 'B' to "相", 'N' to "馬", 'R' to "車", 'C' to "炮", 'P' to "兵",
            'k' to "將", 'a' to "士", 'b' to "象", 'n' to "馬", 'r' to "車", 'c' to "炮", 'p' to "卒",
        )

        fun detectMySide(board: Array<CharArray>): Char? {
            var redK = -1
            var blkK = -1
            for (r in 0 until 10) {
                for (c in 0 until 9) {
                    when (board[r][c]) {
                        'K' -> redK = r
                        'k' -> blkK = r
                    }
                }
            }
            if (redK >= 5 && blkK in 0..4) return 'w'
            if (blkK >= 5 && redK in 0..4) return 'b'
            return null
        }

        fun validateBoard(board: Array<CharArray>): Pair<Boolean, String> {
            var redK = 0
            var blkK = 0
            var redCnt = 0
            var blkCnt = 0
            for (r in 0 until 10) {
                for (c in 0 until 9) {
                    val ch = board[r][c]
                    if (ch == EMPTY) continue
                    if (ch == 'K') redK++
                    if (ch == 'k') blkK++
                    if (ch.isUpperCase()) redCnt++ else blkCnt++
                }
            }
            if (redK != 1 || blkK != 1) return Pair(false, "将帅异常(红$redK/黑$blkK)")
            if (redCnt > 16 || blkCnt > 16) return Pair(false, "棋子数异常")
            if (detectMySide(board) == null) return Pair(false, "将帅半区异常")
            return Pair(true, "ok")
        }

        fun flipBoard(board: Array<CharArray>): Array<CharArray> {
            return Array(10) { r -> CharArray(9) { c -> board[9 - r][8 - c] } }
        }

        fun boardsEqual(a: Array<CharArray>?, b: Array<CharArray>?): Boolean {
            if (a == null || b == null) return false
            for (r in 0 until 10) {
                if (!a[r].contentEquals(b[r])) return false
            }
            return true
        }

        fun copyBoard(board: Array<CharArray>): Array<CharArray> = Array(10) { r -> board[r].copyOf() }

        fun isInitialPosition(board: Array<CharArray>, mySide: Char): Boolean {
            val std = if (mySide == 'w') board else flipBoard(board)
            return boardsEqual(std, INITIAL_RED_BOTTOM)
        }

        fun boardToFen(board: Array<CharArray>, sideToMove: Char, mySide: Char): String {
            val std = if (mySide == 'w') board else flipBoard(board)
            val rows = ArrayList<String>(10)
            for (r in 0 until 10) {
                var empty = 0
                val sb = StringBuilder()
                for (c in 0 until 9) {
                    val ch = std[r][c]
                    if (ch == EMPTY) {
                        empty++
                    } else {
                        if (empty > 0) {
                            sb.append(empty)
                            empty = 0
                        }
                        sb.append(ch)
                    }
                }
                if (empty > 0) sb.append(empty)
                rows.add(sb.toString())
            }
            return "${rows.joinToString("/")} $sideToMove - - 0 1"
        }

        fun uciToScreenCells(move: String, mySide: Char): Pair<Pair<Int, Int>, Pair<Int, Int>> {
            var c1 = move[0] - 'a'
            var r1 = 9 - (move[1] - '0')
            var c2 = move[2] - 'a'
            var r2 = 9 - (move[3] - '0')
            if (mySide == 'b') {
                r1 = 9 - r1
                c1 = 8 - c1
                r2 = 9 - r2
                c2 = 8 - c2
            }
            return Pair(Pair(r1, c1), Pair(r2, c2))
        }

        fun screenCellsToUci(src: Pair<Int, Int>, dst: Pair<Int, Int>, mySide: Char): String {
            var (r1, c1) = src
            var (r2, c2) = dst
            if (mySide == 'b') {
                r1 = 9 - r1
                c1 = 8 - c1
                r2 = 9 - r2
                c2 = 8 - c2
            }
            return "${'a' + c1}${9 - r1}${'a' + c2}${9 - r2}"
        }

        fun countPieces(board: Array<CharArray>): Int {
            var cnt = 0
            for (r in 0 until 10) {
                for (c in 0 until 9) {
                    if (board[r][c] != EMPTY) cnt++
                }
            }
            return cnt
        }

        fun inferUciMove(prev: Array<CharArray>, curr: Array<CharArray>, mySide: Char): String? {
            val diffs = ArrayList<IntArray>(4)
            for (r in 0 until 10) {
                for (c in 0 until 9) {
                    if (prev[r][c] != curr[r][c]) {
                        diffs.add(intArrayOf(r, c, prev[r][c].code, curr[r][c].code))
                    }
                }
            }
            if (diffs.size != 2) return null
            val d0 = diffs[0]
            val d1 = diffs[1]
            val a0 = d0[2].toChar()
            val a1 = d0[3].toChar()
            val b0 = d1[2].toChar()
            val b1 = d1[3].toChar()
            if (a0 != EMPTY && a1 == EMPTY && b1 == a0 && (b0 == EMPTY || b0.isUpperCase() != a0.isUpperCase())) {
                return screenCellsToUci(Pair(d0[0], d0[1]), Pair(d1[0], d1[1]), mySide)
            }
            if (b0 != EMPTY && b1 == EMPTY && a1 == b0 && (a0 == EMPTY || a0.isUpperCase() != b0.isUpperCase())) {
                return screenCellsToUci(Pair(d1[0], d1[1]), Pair(d0[0], d0[1]), mySide)
            }
            return null
        }

        fun formatMoveCn(board: Array<CharArray>, uci: String, mySide: Char): String {
            if (uci.length < 4) return uci
            val std = if (mySide == 'w') board else flipBoard(board)
            val c1 = uci[0] - 'a'
            val r1 = 9 - (uci[1] - '0')
            val c2 = uci[2] - 'a'
            val r2 = 9 - (uci[3] - '0')
            val piece = if (r1 in 0..9 && c1 in 0..8) std[r1][c1] else EMPTY
            val name = PIECE_CN[piece] ?: "子"
            val isRed = piece.isUpperCase()
            val redCols = "九八七六五四三二一"
            val blkCols = "123456789"
            val redSteps = "零一二三四五六七八九"

            return if (isRed) {
                val src = redCols[c1]
                val dst = redCols[c2]
                when {
                    r1 == r2 -> "${name}${src}平${dst}"
                    piece in charArrayOf('N', 'B', 'A') -> "${name}${src}${if (r2 < r1) "进" else "退"}${dst}"
                    else -> "${name}${src}${if (r2 < r1) "进" else "退"}${redSteps[abs(r2 - r1)]}"
                }
            } else {
                val src = blkCols[c1]
                val dst = blkCols[c2]
                when {
                    r1 == r2 -> "${name}${src}平${dst}"
                    piece in charArrayOf('n', 'b', 'a') -> "${name}${src}${if (r2 > r1) "进" else "退"}${dst}"
                    else -> "${name}${src}${if (r2 > r1) "进" else "退"}${abs(r2 - r1)}"
                }
            }
        }

        fun isExactOpponentMove(prev: Array<CharArray>, curr: Array<CharArray>, mySide: Char): Boolean {
            fun isOpp(p: Char): Boolean = p != EMPTY && (if (mySide == 'w') p.isLowerCase() else p.isUpperCase())
            val diffs = ArrayList<Pair<Char, Char>>(4)
            for (r in 0 until 10) {
                for (c in 0 until 9) {
                    if (prev[r][c] != curr[r][c]) diffs.add(Pair(prev[r][c], curr[r][c]))
                }
            }
            if (diffs.size != 2) return false
            val (a0, a1) = diffs[0]
            val (b0, b1) = diffs[1]
            if (isOpp(a0) && a1 == EMPTY && b1 == a0 && !isOpp(b0)) return true
            if (isOpp(b0) && b1 == EMPTY && a1 == b0 && !isOpp(a0)) return true
            return false
        }

        fun hasOpponentPieceLeft(prev: Array<CharArray>, curr: Array<CharArray>, mySide: Char): Boolean {
            fun isOpp(p: Char): Boolean = p != EMPTY && (if (mySide == 'w') p.isLowerCase() else p.isUpperCase())
            for (r in 0 until 10) {
                for (c in 0 until 9) {
                    if (isOpp(prev[r][c]) && curr[r][c] == EMPTY) return true
                }
            }
            return false
        }

        fun isOpponentMove(prev: Array<CharArray>, curr: Array<CharArray>, mySide: Char): Boolean {
            fun isOpp(p: Char): Boolean = p != EMPTY && (if (mySide == 'w') p.isLowerCase() else p.isUpperCase())
            var left = 0
            var arrived = 0
            for (r in 0 until 10) {
                for (c in 0 until 9) {
                    val p0 = prev[r][c]
                    val p1 = curr[r][c]
                    if (p0 == p1) continue
                    if (isOpp(p0) && p1 == EMPTY) left++
                    if (isOpp(p1) && p1 != p0) arrived++
                }
            }
            return left >= 1 && arrived >= 1
        }
    }
}
