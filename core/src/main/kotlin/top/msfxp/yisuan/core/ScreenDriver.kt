package top.msfxp.yisuan.core

/** 跨平台屏幕帧句柄，支持自动释放底层图像资源。 */
interface ScreenFrame : AutoCloseable {
    val width: Int
    val height: Int
    override fun close()
}

/** 跨平台屏幕采集与点击驱动抽象。 */
interface ScreenDriver {
    val displayName: String
    val pollIntervalMs: Long
    val verifyBeforeTap: Boolean get() = true

    fun isReady(): Boolean
    fun notReadyTitle(): String
    fun notReadyLog(): String
    suspend fun captureFrame(): ScreenFrame?
    suspend fun tap(x: Int, y: Int): Boolean
}

/** 跨平台棋盘识别器抽象（由各端 ONNX Runtime 实现）。 */
interface BoardRecognizer {
    fun detectBoardGrid(frame: ScreenFrame): BoardGrid?
    fun recognizeBoard(frame: ScreenFrame, grid: BoardGrid): Pair<BoardState, Float>
}
