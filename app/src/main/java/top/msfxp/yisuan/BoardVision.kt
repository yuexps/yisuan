package top.msfxp.yisuan

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.Log
import top.msfxp.yisuan.core.BoardGrid
import top.msfxp.yisuan.core.BoardRecognizer
import top.msfxp.yisuan.core.BoardState
import top.msfxp.yisuan.core.ScreenFrame
import top.msfxp.yisuan.core.YoloPostProcessor
import top.msfxp.yisuan.device.BitmapScreenFrame
import java.nio.FloatBuffer
import kotlin.math.roundToInt

/** Android ONNX 视觉识别层（后处理与网格回归全部复用 core.YoloPostProcessor）。 */
class BoardVision(private val context: Context) : BoardRecognizer {

    private val ortEnv: OrtEnvironment = OrtEnvironment.getEnvironment()
    private var session: OrtSession? = null
    private var inputName: String = "images"

    private val pixelBuf = IntArray(YoloPostProcessor.INPUT_AREA)
    private val inputBuf = FloatArray(3 * YoloPostProcessor.INPUT_AREA)
    private val filterPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    init {
        ensureLoaded()
    }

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
        runCatching { session?.close() }
        session = null
    }

    override fun detectBoardGrid(frame: ScreenFrame): BoardGrid? {
        val bmp = (frame as? BitmapScreenFrame)?.bitmap ?: return null
        val (boardBox, pieces) = runYolo(bmp)
        return YoloPostProcessor.fitBoardGrid(boardBox, pieces, bmp.width, bmp.height)
    }

    override fun recognizeBoard(frame: ScreenFrame, grid: BoardGrid): Pair<BoardState, Float> {
        val bmp = (frame as? BitmapScreenFrame)?.bitmap
            ?: return Pair(BoardState.fromGrid(Array(BoardState.ROWS) { CharArray(BoardState.COLS) { BoardState.EMPTY } }), 0f)
        val (boardBox, pieces) = runYolo(bmp, roiGrid = grid)
        return YoloPostProcessor.mapToBoard(boardBox, pieces, grid)
    }

    @Synchronized
    private fun runYolo(
        bitmap: Bitmap,
        roiGrid: BoardGrid? = null,
        confTh: Float = 0.45f,
    ): Pair<YoloPostProcessor.BoardBox?, List<YoloPostProcessor.DetPiece>> {
        val sess = session ?: run {
            if (!ensureLoaded()) return Pair(null, emptyList())
            session ?: return Pair(null, emptyList())
        }

        val meta = YoloPostProcessor.computeLetterbox(bitmap.width, bitmap.height)
        val roi = roiGrid?.let { YoloPostProcessor.computeRoiRect(it, meta) }
        val canvasBmp = Bitmap.createBitmap(
            YoloPostProcessor.INPUT_SIZE,
            YoloPostProcessor.INPUT_SIZE,
            Bitmap.Config.ARGB_8888,
        )
        try {
            val canvas = Canvas(canvasBmp)
            canvas.drawColor(Color.rgb(114, 114, 114))
            if (roi != null) {
                val srcRect = Rect(roi.srcX1, roi.srcY1, roi.srcX2, roi.srcY2)
                val dstRect = Rect(roi.dstX1, roi.dstY1, roi.dstX2, roi.dstY2)
                canvas.drawBitmap(bitmap, srcRect, dstRect, filterPaint)
            } else {
                val nw = (bitmap.width * meta.scale).roundToInt().coerceAtLeast(1)
                val nh = (bitmap.height * meta.scale).roundToInt().coerceAtLeast(1)
                val dstRect = Rect(meta.padX, meta.padY, meta.padX + nw, meta.padY + nh)
                canvas.drawBitmap(bitmap, null, dstRect, filterPaint)
            }
            canvasBmp.getPixels(
                pixelBuf,
                0,
                YoloPostProcessor.INPUT_SIZE,
                0,
                0,
                YoloPostProcessor.INPUT_SIZE,
                YoloPostProcessor.INPUT_SIZE,
            )
        } finally {
            canvasBmp.recycle()
        }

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

    companion object {
        private const val TAG = "Yisuan"
        private const val MODEL_ASSET = "xiangqi_yolo.onnx"
    }
}
