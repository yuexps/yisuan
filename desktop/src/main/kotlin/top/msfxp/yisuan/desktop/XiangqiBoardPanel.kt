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
import java.awt.Polygon
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.Path2D
import javax.swing.JPanel
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** 矢量象棋棋盘预览组件。 */
class XiangqiBoardPanel : JPanel() {

    private var board: BoardState? = null
    private var bestMove: Pair<Cell, Cell>? = null
    private var lastOppMove: Pair<Cell, Cell>? = null

    init {
        preferredSize = Dimension(PAD_X * 2 + CELL * 8, PAD_Y * 2 + CELL * 9)
        isOpaque = false
    }

    fun updateState(
        newBoard: BoardState?,
        moveCells: Pair<Cell, Cell>?,
        oppMoveCells: Pair<Cell, Cell>? = null,
    ) {
        board = newBoard
        bestMove = moveCells
        lastOppMove = oppMoveCells
        repaint()
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)

            drawBoardSurface(g2)
            drawGridLines(g2)
            drawRiverText(g2)
            board?.let { drawPieces(g2, it) }
            lastOppMove?.let { drawOppMoveMarker(g2, it.first, it.second) }
            bestMove?.let { drawMoveArrow(g2, it.first, it.second) }
        } finally {
            g2.dispose()
        }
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
        g2.font = Font("KaiTi", Font.BOLD, 22)
        val y = PAD_Y + CELL * 4 + CELL / 2 + 8
        g2.drawString("楚 河", PAD_X + CELL * 1 + 6, y)
        g2.drawString("漢 界", PAD_X + CELL * 5 + 6, y)
    }

    private fun drawPieces(g2: Graphics2D, state: BoardState) {
        val radius = (CELL * 0.43).toInt()
        g2.font = Font("KaiTi", Font.BOLD, 21)
        val fm = g2.fontMetrics

        for (r in 0 until BoardState.ROWS) {
            for (c in 0 until BoardState.COLS) {
                val ch = state.pieceAt(r, c)
                if (ch == BoardState.EMPTY) continue
                val cx = PAD_X + c * CELL
                val cy = PAD_Y + r * CELL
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
        }
    }

    private fun drawOppMoveMarker(g2: Graphics2D, src: Cell, dst: Cell) {
        val sx = (PAD_X + src.col * CELL).toDouble()
        val sy = (PAD_Y + src.row * CELL).toDouble()
        val dx = (PAD_X + dst.col * CELL).toDouble()
        val dy = (PAD_Y + dst.row * CELL).toDouble()

        val dotR = 5.5
        g2.color = Color(0xFF, 0x95, 0x00, 210)
        g2.fill(Ellipse2D.Double(sx - dotR, sy - dotR, dotR * 2.0, dotR * 2.0))

        val ringR = CELL * 0.45
        g2.stroke = BasicStroke(2.4f)
        g2.color = Color(0xFF, 0x95, 0x00, 220)
        g2.draw(Ellipse2D.Double(dx - ringR, dy - ringR, ringR * 2.0, ringR * 2.0))
    }

    private fun drawMoveArrow(g2: Graphics2D, src: Cell, dst: Cell) {
        val x1 = (PAD_X + src.col * CELL).toDouble()
        val y1 = (PAD_Y + src.row * CELL).toDouble()
        val x2 = (PAD_X + dst.col * CELL).toDouble()
        val y2 = (PAD_Y + dst.row * CELL).toDouble()
        val radius = CELL * 0.435

        g2.stroke = BasicStroke(3.0f)
        g2.color = Color(0x00, 0x7A, 0xFF, 225)
        g2.draw(Ellipse2D.Double(x1 - radius, y1 - radius, radius * 2.0, radius * 2.0))
        g2.color = Color(0x34, 0xC7, 0x59, 235)
        g2.draw(Ellipse2D.Double(x2 - radius, y2 - radius, radius * 2.0, radius * 2.0))

        val angle = atan2(y2 - y1, x2 - x1)
        val sx = x1 + radius * cos(angle)
        val sy = y1 + radius * sin(angle)
        val ex = x2 - radius * cos(angle)
        val ey = y2 - radius * sin(angle)

        g2.color = Color(0x00, 0x7A, 0xFF, 210)
        g2.stroke = BasicStroke(3.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        g2.draw(Line2D.Double(sx, sy, ex, ey))

        val headLen = 13.0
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
    }
}
