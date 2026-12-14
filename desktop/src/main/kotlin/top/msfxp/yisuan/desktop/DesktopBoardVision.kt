package top.msfxp.yisuan.desktop

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import top.msfxp.yisuan.core.BoardGrid
import top.msfxp.yisuan.core.BoardRecognizer
import top.msfxp.yisuan.core.BoardState
import top.msfxp.yisuan.core.ScreenFrame
import top.msfxp.yisuan.core.YoloPostProcessor
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.roundToInt

/** 桌面端 ONNX Runtime JVM 视觉识别层（后处理全部复用 core.YoloPostProcessor）。 */
class DesktopBoardVision(private val modelFile: File) : BoardRecognizer, AutoCloseable {

    private val ortEnv: OrtEnvironment = OrtEnvironment.getEnvironment()
    private var session: OrtSession? = null
    private var inputName: String = "images"

    private val letterboxImg = BufferedImage(
        YoloPostProcessor.INPUT_SIZE,
        YoloPostProcessor.INPUT_SIZE,
        BufferedImage.TYPE_INT_ARGB,
    )
    private val pixelBuf = IntArray(YoloPostProcessor.INPUT_AREA)
    private val inputBuf = FloatArray(3 * YoloPostProcessor.INPUT_AREA)

    @Synchronized
    fun ensureLoaded(): Boolean {
        if (session != null) return true
        require(modelFile.exists()) { "未找到 YOLO 模型: ${modelFile.absolutePath}" }
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(4)
        }
        val s = ortEnv.createSession(modelFile.absolutePath, opts)
        inputName = s.inputNames.firstOrNull() ?: "images"
        session = s
        return true
    }

    @Synchronized
    override fun close() {
        runCatching { session?.close() }
        session = null
    }

    override fun detectBoardGrid(frame: ScreenFrame): BoardGrid? {
        val img = (frame as? BufferedImageFrame)?.image ?: return null
        val (boardBox, pieces) = runYolo(img)
        return YoloPostProcessor.fitBoardGrid(boardBox, pieces, img.width, img.height)
    }

    override fun recognizeBoard(frame: ScreenFrame, grid: BoardGrid): Pair<BoardState, Float> {
        val img = (frame as? BufferedImageFrame)?.image
            ?: return Pair(BoardState.fromGrid(Array(BoardState.ROWS) { CharArray(BoardState.COLS) { BoardState.EMPTY } }), 0f)
        val (boardBox, pieces) = runYolo(img, roiGrid = grid)
        return YoloPostProcessor.mapToBoard(boardBox, pieces, grid)
    }

    @Synchronized
    private fun runYolo(
        image: BufferedImage,
        roiGrid: BoardGrid? = null,
        confTh: Float = 0.45f,
    ): Pair<YoloPostProcessor.BoardBox?, List<YoloPostProcessor.DetPiece>> {
        val sess = session ?: run {
            ensureLoaded()
            session ?: return Pair(null, emptyList())
        }

        val meta = YoloPostProcessor.computeLetterbox(image.width, image.height)
        val roi = roiGrid?.let { YoloPostProcessor.computeRoiRect(it, meta) }

        val g = letterboxImg.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.color = Color(114, 114, 114)
            g.fillRect(0, 0, YoloPostProcessor.INPUT_SIZE, YoloPostProcessor.INPUT_SIZE)
            if (roi != null) {
                g.drawImage(
                    image,
                    roi.dstX1,
                    roi.dstY1,
                    roi.dstX2,
                    roi.dstY2,
                    roi.srcX1,
                    roi.srcY1,
                    roi.srcX2,
                    roi.srcY2,
                    null,
                )
            } else {
                val nw = (image.width * meta.scale).roundToInt().coerceAtLeast(1)
                val nh = (image.height * meta.scale).roundToInt().coerceAtLeast(1)
                g.drawImage(image, meta.padX, meta.padY, nw, nh, null)
            }
        } finally {
            g.dispose()
        }

        letterboxImg.getRGB(
            0,
            0,
            YoloPostProcessor.INPUT_SIZE,
            YoloPostProcessor.INPUT_SIZE,
            pixelBuf,
            0,
            YoloPostProcessor.INPUT_SIZE,
        )
        YoloPostProcessor.argbToChwFloat(pixelBuf, inputBuf)

        val shape = longArrayOf(1, 3, YoloPostProcessor.INPUT_SIZE.toLong(), YoloPostProcessor.INPUT_SIZE.toLong())
        val rawOut: Array<FloatArray>
        OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(inputBuf), shape).use { tensor ->
            sess.run(mapOf(inputName to tensor)).use { result ->
                @Suppress("UNCHECKED_CAST")
                rawOut = (result[0].value as Array<Array<FloatArray>>)[0]
            }
        }
        return YoloPostProcessor.decodeOutput(rawOut, meta, confTh)
    }
}
