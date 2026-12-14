package top.msfxp.yisuan.desktop

import top.msfxp.yisuan.core.BoardState
import top.msfxp.yisuan.core.Cell
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.GradientPaint
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.Path2D
import java.awt.image.BufferedImage
import javax.swing.JPanel
import javax.swing.Timer
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** 矢量象棋棋盘预览组件。 */
class XiangqiBoardPanel : JPanel() {

    private data class MoveAnim(
        val piece: Char,
        val from: Cell,
        val to: Cell,
        val startNs: Long,
    )

    private var board: BoardState? = null
    private var bestMove: Pair<Cell, Cell>? = null
    private var isPreviewArrow: Boolean = false
    private var lastOppMove: Pair<Cell, Cell>? = null
    private var lastMyMove: Pair<Cell, Cell>? = null
    private var moveAnim: MoveAnim? = null
    private var boardBgCache: BufferedImage? = null

    private val riverFont = Font("KaiTi", Font.BOLD, 22)
    private val pieceFont = Font("KaiTi", Font.BOLD, 21)

    private val animTimer = Timer(12) {
        val anim = moveAnim
        if (anim == null || System.nanoTime() - anim.startNs >= MOVE_ANIM_NS) {
            moveAnim = null
            stopAnimTimer()
        }
        repaint()
    }

    init {
        preferredSize = Dimension(PAD_X * 2 + CELL * 8, PAD_Y * 2 + CELL * 9)
        isOpaque = false
    }

    fun updateState(
        newBoard: BoardState?,
        moveCells: Pair<Cell, Cell>?,
        oppMoveCells: Pair<Cell, Cell>? = null,
        myMoveCells: Pair<Cell, Cell>? = null,
        isPreview: Boolean = false,
    ) {
        val prev = board
        if (prev != null && newBoard != null && prev != newBoard) {
            val single = detectSingleMove(prev, newBoard)
            if (single != null) {
                moveAnim = MoveAnim(single.first, single.second, single.third, System.nanoTime())
                if (!animTimer.isRunning) animTimer.start()
            } else {
                moveAnim = null
                stopAnimTimer()
            }
        } else if (newBoard == null) {
            moveAnim = null
            stopAnimTimer()
        }
        board = newBoard
        bestMove = moveCells
        isPreviewArrow = isPreview
        lastOppMove = oppMoveCells
        lastMyMove = myMoveCells
        repaint()
    }

    private fun stopAnimTimer() {
        if (animTimer.isRunning) animTimer.stop()
    }

    /** 检测前后盘面是否为单子移动。 */
    private fun detectSingleMove(prev: BoardState, next: BoardState): Triple<Char, Cell, Cell>? {
        var src: Cell? = null
        var dst: Cell? = null
        var movedPiece = BoardState.EMPTY
        for (r in 0 until BoardState.ROWS) {
            for (c in 0 until BoardState.COLS) {
                val p = prev.pieceAt(r, c)
                val n = next.pieceAt(r, c)
                if (p == n) continue
                if (p != BoardState.EMPTY && n == BoardState.EMPTY) {
                    if (src != null) return null
                    src = Cell(r, c)
                    movedPiece = p
                } else if (n != BoardState.EMPTY) {
                    if (dst != null) return null
                    dst = Cell(r, c)
                } else {
                    return null
                }
            }
        }
        val s = src ?: return null
        val d = dst ?: return null
        if (next.pieceAt(d.row, d.col) != movedPiece) return null
        return Triple(movedPiece, s, d)
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)

            g2.drawImage(getOrBuildBoardCache(), 0, 0, null)
            board?.let { drawPieces(g2, it) }
            lastOppMove?.let { drawMoveMarker(g2, it.first, it.second, Color(0xFF, 0x95, 0x00, 220)) }
            lastMyMove?.let { drawMoveMarker(g2, it.first, it.second, Color(0x00, 0x7A, 0xFF, 215)) }
            bestMove?.let { drawMoveArrow(g2, it.first, it.second, isPreviewArrow) }
        } finally {
            g2.dispose()
        }
    }

    private fun getOrBuildBoardCache(): BufferedImage {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val cached = boardBgCache
        if (cached != null && cached.width == w && cached.height == h) return cached
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g2 = img.createGraphics()
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            drawBoardSurface(g2)
            drawGridLines(g2)
            drawRiverText(g2)
        } finally {
            g2.dispose()
        }
        boardBgCache = img
        return img
    }

    private fun drawBoardSurface(g2: Graphics2D) {
        val grad = GradientPaint(0f, 0f, Color(0xF3, 0xE2, 0xC3), width.toFloat(), height.toFloat(), Color(0xE6, 0xCC, 0xA0))
        g2.paint = grad
        g2.fillRoundRect(4, 4, width - 8, height - 8, 16, 16)

        g2.color = Color(0xC8, 0xAD, 0x82)
        g2.stroke = BasicStroke(1.5f)
        g2.drawRoundRect(4, 4, width - 8, height - 8, 16, 16)
    }

    private fun drawGridLines(g2: Graphics2D) {
        val left = PAD_X
        val right = PAD_X + CELL * 8
        val top = PAD_Y
        val bottom = PAD_Y + CELL * 9

        g2.color = Color(0x6E, 0x52, 0x33)
        g2.stroke = BasicStroke(1.2f)

        for (r in 0..9) {
            val y = top + r * CELL
            g2.drawLine(left, y, right, y)
        }
        for (c in 0..8) {
            val x = left + c * CELL
            if (c == 0 || c == 8) {
                g2.drawLine(x, top, x, bottom)
            } else {
                g2.drawLine(x, top, x, top + CELL * 4)
                g2.drawLine(x, top + CELL * 5, x, bottom)
            }
        }
        g2.drawLine(left + CELL * 3, top, left + CELL * 5, top + CELL * 2)
        g2.drawLine(left + CELL * 5, top, left + CELL * 3, top + CELL * 2)
        g2.drawLine(left + CELL * 3, top + CELL * 7, left + CELL * 5, bottom)
        g2.drawLine(left + CELL * 5, top + CELL * 7, left + CELL * 3, bottom)

        g2.stroke = BasicStroke(2.0f)
        g2.drawRect(left - 5, top - 5, CELL * 8 + 10, CELL * 9 + 10)
    }

    private fun drawRiverText(g2: Graphics2D) {
        g2.color = Color(0x7B, 0x5E, 0x3B, 175)
        g2.font = riverFont
        val y = PAD_Y + CELL * 4 + CELL / 2 + 8
        g2.drawString("楚 河", PAD_X + CELL * 1 + 6, y)
        g2.drawString("漢 界", PAD_X + CELL * 5 + 6, y)
    }

    private fun drawPieces(g2: Graphics2D, state: BoardState) {
        val radius = (CELL * 0.43).toInt()
        g2.font = pieceFont
        val anim = moveAnim

        for (r in 0 until BoardState.ROWS) {
            for (c in 0 until BoardState.COLS) {
                if (anim != null && anim.to.row == r && anim.to.col == c) continue
                val ch = state.pieceAt(r, c)
                if (ch == BoardState.EMPTY) continue
                drawSinglePiece(g2, ch, PAD_X + c * CELL, PAD_Y + r * CELL, radius)
            }
        }

        if (anim != null) {
            val rawT = ((System.nanoTime() - anim.startNs).toDouble() / MOVE_ANIM_NS).coerceIn(0.0, 1.0)
            val inv = 1.0 - rawT
            val ease = 1.0 - inv * inv * inv
            val sx = PAD_X + anim.from.col * CELL
            val sy = PAD_Y + anim.from.row * CELL
            val dx = PAD_X + anim.to.col * CELL
            val dy = PAD_Y + anim.to.row * CELL
            val cx = (sx + (dx - sx) * ease).toInt()
            val cy = (sy + (dy - sy) * ease).toInt()
            drawSinglePiece(g2, anim.piece, cx, cy, radius)
        }
    }

    private fun drawSinglePiece(g2: Graphics2D, ch: Char, cx: Int, cy: Int, radius: Int) {
        val fm = g2.fontMetrics
        val isRed = ch.isUpperCase()

        g2.color = Color(0, 0, 0, 42)
        g2.fillOval(cx - radius + 1, cy - radius + 2, radius * 2, radius * 2)

        g2.paint = GradientPaint(
            (cx - radius).toFloat(),
            (cy - radius).toFloat(),
            Color(0xFF, 0xFB, 0xF2),
            (cx + radius).toFloat(),
            (cy + radius).toFloat(),
            Color(0xEE, 0xDC, 0xBD),
        )
        g2.fillOval(cx - radius, cy - radius, radius * 2, radius * 2)

        g2.color = if (isRed) Color(0xC6, 0x28, 0x28) else Color(0x1D, 0x1D, 0x1F)
        g2.stroke = BasicStroke(1.6f)
        g2.drawOval(cx - radius, cy - radius, radius * 2, radius * 2)
        g2.stroke = BasicStroke(0.9f)
        g2.drawOval(cx - radius + 3, cy - radius + 3, (radius - 3) * 2, (radius - 3) * 2)

        val label = BoardState.PIECE_CN[ch] ?: ch.toString()
        val tx = cx - fm.stringWidth(label) / 2
        val ty = cy + (fm.ascent - fm.descent) / 2
        g2.drawString(label, tx, ty)
    }

    /** 绘制已落子起终点标记。 */
    private fun drawMoveMarker(g2: Graphics2D, src: Cell, dst: Cell, color: Color) {
        val sx = (PAD_X + src.col * CELL).toDouble()
        val sy = (PAD_Y + src.row * CELL).toDouble()
        val dx = (PAD_X + dst.col * CELL).toDouble()
        val dy = (PAD_Y + dst.row * CELL).toDouble()

        val dotR = 5.5
        g2.color = color
        g2.fill(Ellipse2D.Double(sx - dotR, sy - dotR, dotR * 2.0, dotR * 2.0))

        val ringR = CELL * 0.45
        g2.stroke = BasicStroke(2.4f)
        g2.draw(Ellipse2D.Double(dx - ringR, dy - ringR, ringR * 2.0, ringR * 2.0))
    }

    private fun drawMoveArrow(g2: Graphics2D, src: Cell, dst: Cell, preview: Boolean) {
        val x1 = (PAD_X + src.col * CELL).toDouble()
        val y1 = (PAD_Y + src.row * CELL).toDouble()
        val x2 = (PAD_X + dst.col * CELL).toDouble()
        val y2 = (PAD_Y + dst.row * CELL).toDouble()
        val radius = CELL * 0.435

        val alphaSrc = if (preview) 130 else 225
        val alphaDst = if (preview) 135 else 235
        val alphaLine = if (preview) 125 else 210

        val ringStroke = if (preview) {
            BasicStroke(2.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 10f, floatArrayOf(6f, 5f), 0f)
        } else {
            BasicStroke(3.0f)
        }
        g2.stroke = ringStroke
        g2.color = Color(0x00, 0x7A, 0xFF, alphaSrc)
        g2.draw(Ellipse2D.Double(x1 - radius, y1 - radius, radius * 2.0, radius * 2.0))
        g2.color = Color(0x34, 0xC7, 0x59, alphaDst)
        g2.draw(Ellipse2D.Double(x2 - radius, y2 - radius, radius * 2.0, radius * 2.0))

        val dist = hypot(x2 - x1, y2 - y1)
        val gap = dist - 2.0 * radius
        if (gap <= 3.0) return

        val angle = atan2(y2 - y1, x2 - x1)
        val sx = x1 + radius * cos(angle)
        val sy = y1 + radius * sin(angle)
        val ex = x2 - radius * cos(angle)
        val ey = y2 - radius * sin(angle)

        val headLen = (gap * 0.65).coerceIn(6.0, 13.0)
        g2.color = Color(0x00, 0x7A, 0xFF, alphaLine)
        if (gap > headLen * 0.9) {
            g2.stroke = if (preview) {
                BasicStroke(2.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 10f, floatArrayOf(7f, 6f), 0f)
            } else {
                BasicStroke(3.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            }
            g2.draw(Line2D.Double(sx, sy, ex, ey))
        }

        val headAngle = Math.toRadians(28.0)
        val arrowHead = Path2D.Double().apply {
            moveTo(ex, ey)
            lineTo(ex - headLen * cos(angle - headAngle), ey - headLen * sin(angle - headAngle))
            lineTo(ex - headLen * cos(angle + headAngle), ey - headLen * sin(angle + headAngle))
            closePath()
        }
        g2.fill(arrowHead)
    }

    companion object {
        private const val CELL = 48
        private const val PAD_X = 34
        private const val PAD_Y = 34
        private const val MOVE_ANIM_NS = 240_000_000L
    }
}
