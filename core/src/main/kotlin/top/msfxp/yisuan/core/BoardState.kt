package top.msfxp.yisuan.core

import kotlin.math.abs

/** 阵营枚举（红方 w，黑方 b）。 */
enum class Side(val fenChar: Char, val cnName: String) {
    RED('w', "红"),
    BLACK('b', "黑"),
    ;

    fun opposite(): Side = if (this == RED) BLACK else RED

    fun owns(piece: Char): Boolean {
        if (piece == BoardState.EMPTY) return false
        return if (this == RED) piece.isUpperCase() else piece.isLowerCase()
    }
}

/** 屏幕坐标系交叉点（row: 0..9 上到下，col: 0..8 左到右）。 */
data class Cell(val row: Int, val col: Int) {
    fun isValid(): Boolean = row in 0..9 && col in 0..8
}

/** 盘面校验结果。 */
data class ValidationResult(val isValid: Boolean, val reason: String = "ok")

/** 不可变 10x9 棋盘快照，天然值相等且线程安全。 */
class BoardState private constructor(private val cells: String) {

    init {
        require(cells.length == ROWS * COLS) { "棋盘长度必须为 90，实际为 ${cells.length}" }
    }

    fun pieceAt(row: Int, col: Int): Char = cells[row * COLS + col]

    fun pieceCount(): Int = cells.count { it != EMPTY }

    /** 自动净化九宫外越界仕/士与过河相/象等特效误检噪声（如移动起点白点）。 */
    fun sanitized(): BoardState {
        val mySide = detectMySide() ?: return this
        val std = if (mySide == Side.RED) this else flipped()
        val arr = std.cells.toCharArray()
        var changed = false
        for (r in 0 until ROWS) {
            for (c in 0 until COLS) {
                val idx = r * COLS + c
                val ch = arr[idx]
                val impossible = when (ch) {
                    'A' -> r !in 7..9 || c !in 3..5
                    'a' -> r !in 0..2 || c !in 3..5
                    'B' -> r !in 5..9
                    'b' -> r !in 0..4
                    else -> false
                }
                if (impossible) {
                    arr[idx] = EMPTY
                    changed = true
                }
            }
        }
        if (!changed) return this
        val cleanedStd = BoardState(String(arr))
        return if (mySide == Side.RED) cleanedStd else cleanedStd.flipped()
    }

    /** 校验将帅唯一、九宫与半区合法、无将帅照面及双方棋子数上限。 */
    fun validate(): ValidationResult {
        var redK = 0
        var blkK = 0
        var redCnt = 0
        var blkCnt = 0
        for (ch in cells) {
            if (ch == EMPTY) continue
            if (ch == 'K') redK++
            if (ch == 'k') blkK++
            if (ch.isUpperCase()) redCnt++ else blkCnt++
        }
        if (redK != 1 || blkK != 1) return ValidationResult(false, "将帅异常(红$redK/黑$blkK)")
        if (redCnt > 16 || blkCnt > 16) return ValidationResult(false, "棋子数异常")
        val mySide = detectMySide() ?: return ValidationResult(false, "将帅半区异常")

        val std = if (mySide == Side.RED) this else flipped()
        var redKR = -1
        var redKC = -1
        var blkKR = -1
        var blkKC = -1
        val pieceCounts = IntArray(128)

        for (r in 0 until ROWS) {
            for (c in 0 until COLS) {
                val ch = std.pieceAt(r, c)
                if (ch == EMPTY) continue
                if (ch !in PIECE_CN) return ValidationResult(false, "未知棋子")
                pieceCounts[ch.code]++
                when (ch) {
                    'K' -> {
                        if (r !in 7..9 || c !in 3..5) return ValidationResult(false, "红帅越界")
                        redKR = r; redKC = c
                    }
                    'k' -> {
                        if (r !in 0..2 || c !in 3..5) return ValidationResult(false, "黑将越界")
                        blkKR = r; blkKC = c
                    }
                    'A' -> if (r !in 7..9 || c !in 3..5) return ValidationResult(false, "红仕越界")
                    'a' -> if (r !in 0..2 || c !in 3..5) return ValidationResult(false, "黑士越界")
                    'B' -> if (r !in 5..9) return ValidationResult(false, "红相过河")
                    'b' -> if (r !in 0..4) return ValidationResult(false, "黑象过河")
                }
            }
        }
        for (ch in charArrayOf('R', 'N', 'C', 'A', 'B', 'r', 'n', 'c', 'a', 'b')) {
            if (pieceCounts[ch.code] > 2) return ValidationResult(false, "棋子超限(${PIECE_CN[ch]})")
        }
        if (pieceCounts['P'.code] > 5 || pieceCounts['p'.code] > 5) {
            return ValidationResult(false, "兵卒超限")
        }
        if (redKC == blkKC) {
            var blocked = false
            for (r in (blkKR + 1) until redKR) {
                if (std.pieceAt(r, redKC) != EMPTY) {
                    blocked = true
                    break
                }
            }
            if (!blocked) return ValidationResult(false, "将帅照面")
        }
        return ValidationResult(true)
    }

    /** 根据将帅所在上下半区识别我方（下方）阵营。 */
    fun detectMySide(): Side? {
        var redKRow = -1
        var blkKRow = -1
        for (r in 0 until ROWS) {
            for (c in 0 until COLS) {
                when (pieceAt(r, c)) {
                    'K' -> redKRow = r
                    'k' -> blkKRow = r
                }
            }
        }
        return when {
            redKRow >= 5 && blkKRow in 0..4 -> Side.RED
            blkKRow >= 5 && redKRow in 0..4 -> Side.BLACK
            else -> null
        }
    }

    fun flipped(): BoardState = BoardState(cells.reversed())

    fun isInitialPosition(mySide: Side): Boolean {
        val std = if (mySide == Side.RED) this else flipped()
        return std.cells == INITIAL_RED_BOTTOM
    }

    /** 转换为标准红下黑上 FEN 字符串。 */
    fun toFen(sideToMove: Side, mySide: Side): String {
        val std = if (mySide == Side.RED) this else flipped()
        val rows = ArrayList<String>(ROWS)
        for (r in 0 until ROWS) {
            var empty = 0
            val sb = StringBuilder(COLS)
            for (c in 0 until COLS) {
                val ch = std.pieceAt(r, c)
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
        return "${rows.joinToString("/")} ${sideToMove.fenChar} - - 0 1"
    }

    /** 在屏幕坐标系上执行一步走子，返回新盘面。 */
    fun applyMove(src: Cell, dst: Cell): BoardState {
        val arr = cells.toCharArray()
        val srcIdx = src.row * COLS + src.col
        val dstIdx = dst.row * COLS + dst.col
        arr[dstIdx] = arr[srcIdx]
        arr[srcIdx] = EMPTY
        return BoardState(String(arr))
    }

    fun applyUci(uci: String, mySide: Side): BoardState {
        val (src, dst) = uciToCells(uci, mySide)
        return applyMove(src, dst)
    }

    /** 将 UCI 着法格式化为中文象棋记谱（如 炮二平五）。 */
    fun formatMoveCn(uci: String, mySide: Side): String {
        if (uci.length < 4) return uci
        val std = if (mySide == Side.RED) this else flipped()
        val c1 = uci[0] - 'a'
        val r1 = 9 - (uci[1] - '0')
        val c2 = uci[2] - 'a'
        val r2 = 9 - (uci[3] - '0')
        if (r1 !in 0..9 || c1 !in 0..8 || r2 !in 0..9 || c2 !in 0..8) return uci

        val piece = std.pieceAt(r1, c1)
        val name = PIECE_CN[piece] ?: "子"
        val isRed = piece.isUpperCase()
        return if (isRed) {
            val src = RED_COLS[c1]
            val dst = RED_COLS[c2]
            when {
                r1 == r2 -> "${name}${src}平${dst}"
                piece in charArrayOf('N', 'B', 'A') -> "${name}${src}${if (r2 < r1) "进" else "退"}${dst}"
                else -> "${name}${src}${if (r2 < r1) "进" else "退"}${RED_STEPS[abs(r2 - r1)]}"
            }
        } else {
            val src = BLK_COLS[c1]
            val dst = BLK_COLS[c2]
            when {
                r1 == r2 -> "${name}${src}平${dst}"
                piece in charArrayOf('n', 'b', 'a') -> "${name}${src}${if (r2 > r1) "进" else "退"}${dst}"
                else -> "${name}${src}${if (r2 > r1) "进" else "退"}${abs(r2 - r1)}"
            }
        }
    }

    override fun equals(other: Any?): Boolean = other is BoardState && cells == other.cells

    override fun hashCode(): Int = cells.hashCode()

    override fun toString(): String = cells

    companion object {
        const val ROWS = 10
        const val COLS = 9
        const val EMPTY = '.'

        private const val RED_COLS = "九八七六五四三二一"
        private const val BLK_COLS = "123456789"
        private const val RED_STEPS = "零一二三四五六七八九"

        private val INITIAL_RED_BOTTOM = listOf(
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
        ).joinToString("")

        val PIECE_CN: Map<Char, String> = mapOf(
            'K' to "帥", 'A' to "仕", 'B' to "相", 'N' to "馬", 'R' to "車", 'C' to "炮", 'P' to "兵",
            'k' to "將", 'a' to "士", 'b' to "象", 'n' to "馬", 'r' to "車", 'c' to "炮", 'p' to "卒",
        )

        fun initialBoard(mySide: Side): BoardState {
            val std = BoardState(INITIAL_RED_BOTTOM)
            return if (mySide == Side.RED) std else std.flipped()
        }

        fun fromGrid(grid: Array<CharArray>): BoardState {
            val sb = StringBuilder(ROWS * COLS)
            for (r in 0 until ROWS) {
                for (c in 0 until COLS) {
                    sb.append(grid[r][c])
                }
            }
            return BoardState(sb.toString())
        }

        fun fromRows(rows: List<String>): BoardState {
            require(rows.size == ROWS && rows.all { it.length == COLS }) { "盘面必须为 10 行 9 列" }
            return BoardState(rows.joinToString(""))
        }

        fun uciToCells(uci: String, mySide: Side): Pair<Cell, Cell> {
            var c1 = uci[0] - 'a'
            var r1 = 9 - (uci[1] - '0')
            var c2 = uci[2] - 'a'
            var r2 = 9 - (uci[3] - '0')
            if (mySide == Side.BLACK) {
                r1 = 9 - r1
                c1 = 8 - c1
                r2 = 9 - r2
                c2 = 8 - c2
            }
            return Pair(Cell(r1, c1), Cell(r2, c2))
        }

        fun cellsToUci(src: Cell, dst: Cell, mySide: Side): String {
            var r1 = src.row
            var c1 = src.col
            var r2 = dst.row
            var c2 = dst.col
            if (mySide == Side.BLACK) {
                r1 = 9 - r1
                c1 = 8 - c1
                r2 = 9 - r2
                c2 = 8 - c2
            }
            return "${'a' + c1}${9 - r1}${'a' + c2}${9 - r2}"
        }
    }
}
