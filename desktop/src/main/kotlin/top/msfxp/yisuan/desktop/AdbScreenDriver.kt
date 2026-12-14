package top.msfxp.yisuan.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.msfxp.yisuan.core.ScreenDriver
import top.msfxp.yisuan.core.ScreenFrame
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.TimeUnit

/** 封装 JVM BufferedImage 的跨平台屏幕帧实现。 */
class BufferedImageFrame(val image: BufferedImage) : ScreenFrame {
    override val width: Int get() = image.width
    override val height: Int get() = image.height
    override fun close() = Unit
}

/** Windows 桌面端 scrcpy 屏幕与控制驱动。 */
class AdbScreenDriver(
    private val adbPath: String,
    private val scrcpyClient: ScrcpyStreamClient,
) : ScreenDriver, AutoCloseable {

    override val displayName: String = "scrcpy"
    override val pollIntervalMs: Long = 60L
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
        val img = scrcpyClient.captureFrame(serial) ?: return@withContext null
        BufferedImageFrame(img)
    }

    override suspend fun tap(x: Int, y: Int): Boolean = withContext(Dispatchers.IO) {
        val serial = connectedSerial ?: refreshDevice() ?: return@withContext false
        scrcpyClient.tap(serial, x, y)
    }

    override fun close() {
        scrcpyClient.close()
    }

    private fun execText(cmd: List<String>, timeoutMs: Long): String? {
        val proc = runCatching { ProcessBuilder(cmd).redirectErrorStream(true).start() }.getOrNull() ?: return null
        return try {
            val text = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            if (proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS) && proc.exitValue() == 0) text else null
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
