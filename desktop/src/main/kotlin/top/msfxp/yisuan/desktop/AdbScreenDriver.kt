package top.msfxp.yisuan.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.msfxp.yisuan.core.ScreenDriver
import top.msfxp.yisuan.core.ScreenFrame
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.random.Random

/** 封装 JVM BufferedImage 的跨平台屏幕帧实现。 */
class BufferedImageFrame(val image: BufferedImage) : ScreenFrame {
    override val width: Int get() = image.width
    override val height: Int get() = image.height
    override fun close() = Unit
}

/** Windows 桌面端 ADB 屏幕驱动（全链路超时保护）。 */
class AdbScreenDriver(
    private val adbPath: String,
    private val logger: (String) -> Unit = {},
) : ScreenDriver {

    override val displayName: String = "ADB"
    override val pollIntervalMs: Long = 150L
    override val verifyBeforeTap: Boolean = false

    @Volatile
    var connectedSerial: String? = null
        private set

    /** 检测并缓存当前在线的第一个 ADB 设备序列号。 */
    fun refreshDevice(): String? {
        val out = execText(listOf(adbPath, "devices"), 3000L) ?: run {
            connectedSerial = null
            return null
        }
        val serial = out.lineSequence()
            .drop(1)
            .map { it.trim() }
            .firstOrNull { it.endsWith("\tdevice") || it.contains(" device") }
            ?.split(Regex("\\s+"))
            ?.firstOrNull()
        connectedSerial = serial
        return serial
    }

    override fun isReady(): Boolean = connectedSerial != null || refreshDevice() != null

    override fun notReadyTitle(): String = "未连接 ADB 设备"

    override fun notReadyLog(): String = "请通过 USB 连接手机并开启 USB 调试"

    override suspend fun captureFrame(): ScreenFrame? = withContext(Dispatchers.IO) {
        val serial = connectedSerial ?: refreshDevice() ?: return@withContext null
        val img = captureRaw(serial) ?: capturePng(serial) ?: return@withContext null
        BufferedImageFrame(img)
    }

    private fun captureRaw(serial: String): BufferedImage? {
        val data = execBytes(listOf(adbPath, "-s", serial, "exec-out", "screencap"), 4000L) ?: return null
        if (data.size < 16) return null
        val header = ByteBuffer.wrap(data, 0, 12).order(ByteOrder.LITTLE_ENDIAN)
        val w = header.int
        val h = header.int
        val fmt = header.int
        val pixelBytes = w * h * 4
        if (fmt != 1 || w <= 0 || h <= 0 || (data.size != pixelBytes + 12 && data.size != pixelBytes + 16)) {
            return null
        }
        val offset = data.size - pixelBytes
        val argb = IntArray(w * h)
        var src = offset
        for (i in argb.indices) {
            val r = data[src].toInt() and 0xFF
            val g = data[src + 1].toInt() and 0xFF
            val b = data[src + 2].toInt() and 0xFF
            val a = data[src + 3].toInt() and 0xFF
            argb[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
            src += 4
        }
        return BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB).apply {
            setRGB(0, 0, w, h, argb, 0, w)
        }
    }

    private fun capturePng(serial: String): BufferedImage? {
        val pngBytes = execBytes(listOf(adbPath, "-s", serial, "exec-out", "screencap", "-p"), 4000L) ?: return null
        return runCatching { ImageIO.read(ByteArrayInputStream(pngBytes)) }.getOrNull()
    }

    override suspend fun tap(x: Int, y: Int): Boolean = withContext(Dispatchers.IO) {
        val serial = connectedSerial ?: refreshDevice() ?: return@withContext false
        val tx = (x + Random.nextInt(-4, 5)).coerceAtLeast(1)
        val ty = (y + Random.nextInt(-4, 5)).coerceAtLeast(1)
        val ok = execStatus(listOf(adbPath, "-s", serial, "shell", "input", "tap", "$tx", "$ty"), 2500L)
        if (!ok) logger("ADB 点击失败 ($tx, $ty)")
        ok
    }

    private fun execText(cmd: List<String>, timeoutMs: Long): String? {
        val bytes = execBytes(cmd, timeoutMs) ?: return null
        return bytes.toString(Charsets.UTF_8)
    }

    private fun execStatus(cmd: List<String>, timeoutMs: Long): Boolean {
        val proc = runCatching { ProcessBuilder(cmd).redirectErrorStream(true).start() }.getOrNull() ?: return false
        return try {
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            finished && proc.exitValue() == 0
        } catch (_: Exception) {
            false
        } finally {
            proc.destroyForcibly()
        }
    }

    private fun execBytes(cmd: List<String>, timeoutMs: Long): ByteArray? {
        val proc = runCatching { ProcessBuilder(cmd).start() }.getOrNull() ?: return null
        return try {
            val out = ByteArrayOutputStream(2 * 1024 * 1024)
            val readerThread = Thread {
                runCatching {
                    proc.inputStream.use { input ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return null
            }
            readerThread.join(1000L)
            if (proc.exitValue() != 0) null else out.toByteArray()
        } catch (_: Exception) {
            null
        } finally {
            proc.destroyForcibly()
        }
    }

    companion object {
        fun resolveAdbPath(projectRoot: File): String {
            val bundled = File(projectRoot, "tools/adb.exe")
            return if (bundled.exists()) bundled.absolutePath else "adb"
        }
    }
}
