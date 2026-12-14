package top.msfxp.yisuan.core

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
