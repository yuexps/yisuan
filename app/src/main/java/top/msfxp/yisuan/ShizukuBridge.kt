package top.msfxp.yisuan

import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** 基于 Shizuku / Stellar 兼容层的免无障碍截屏与点击桥接（全链路超时保护）。 */
object ShizukuBridge {

    const val REQ_CODE = 10086
    private const val CAPTURE_TIMEOUT_MS = 4000L
    private const val TAP_TIMEOUT_MS = 2500L

    private val ioExecutor = Executors.newCachedThreadPool()

    fun isServiceAlive(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    fun isGranted(): Boolean = try {
        isServiceAlive() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    fun requestPermission() {
        if (isServiceAlive()) {
            Shizuku.requestPermission(REQ_CODE)
        }
    }

    /** 获取无损画面（优先 RAW 帧，异常回退 PNG）。 */
    fun captureScreen(): Bitmap? {
        if (!isGranted()) return null
        return captureRaw() ?: capturePng()
    }

    private fun captureRaw(): Bitmap? {
        val data = execBytes(arrayOf("/system/bin/sh", "-c", "screencap"), CAPTURE_TIMEOUT_MS) ?: return null
        if (data.size < 16) return null
        val header = ByteBuffer.wrap(data, 0, 12).order(ByteOrder.LITTLE_ENDIAN)
        val w = header.int
        val h = header.int
        val fmt = header.int
        val pixelBytes = w * h * 4
        if (fmt != 1 || w <= 0 || h <= 0 || (data.size != pixelBytes + 12 && data.size != pixelBytes + 16)) {
            return null
        }
        val headerLen = data.size - pixelBytes
        return try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                copyPixelsFromBuffer(ByteBuffer.wrap(data, headerLen, pixelBytes))
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun capturePng(): Bitmap? {
        val data = execBytes(arrayOf("/system/bin/sh", "-c", "screencap -p"), CAPTURE_TIMEOUT_MS) ?: return null
        return try {
            BitmapFactory.decodeByteArray(data, 0, data.size)
        } catch (_: Throwable) {
            null
        }
    }

    /** 执行点击命令并带超时保护，防止子进程挂死。 */
    fun tap(x: Int, y: Int, jitter: Int = 4): Boolean {
        if (!isGranted()) return false
        val tx = (x + Random.nextInt(-jitter, jitter + 1)).coerceAtLeast(1)
        val ty = (y + Random.nextInt(-jitter, jitter + 1)).coerceAtLeast(1)
        val proc = newPrivilegedProcess(arrayOf("/system/bin/sh", "-c", "input tap $tx $ty")) ?: return false
        val future = ioExecutor.submit<Int> { proc.waitFor() }
        return try {
            val code = future.get(TAP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (code != 0) {
                val err = proc.errorStream.bufferedReader().readText().trim().take(80)
                AppLog.add("Stellar点击失败($code): $err")
                false
            } else {
                true
            }
        } catch (e: Throwable) {
            future.cancel(true)
            AppLog.add("Stellar点击超时/异常: ${e.javaClass.simpleName}")
            false
        } finally {
            destroyQuietly(proc)
        }
    }

    private fun execBytes(cmd: Array<String>, timeoutMs: Long): ByteArray? {
        val proc = newPrivilegedProcess(cmd) ?: return null
        val future = ioExecutor.submit<ByteArray?> {
            val out = ByteArrayOutputStream(16 * 1024 * 1024)
            proc.inputStream.use { input ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
            proc.waitFor()
            out.toByteArray()
        }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            future.cancel(true)
            null
        } finally {
            destroyQuietly(proc)
        }
    }

    private fun destroyQuietly(proc: Process) {
        try {
            proc.destroyForcibly()
        } catch (_: Throwable) {
            try {
                proc.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    private fun newPrivilegedProcess(cmd: Array<String>): Process? = try {
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java,
        )
        method.isAccessible = true
        method.invoke(null, cmd, null, null) as? Process
    } catch (_: Throwable) {
        null
    }
}
