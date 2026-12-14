package top.msfxp.yisuan

import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

/** 基于 Shizuku / Stellar 兼容层的免无障碍截屏与点击桥接。 */
object ShizukuBridge {

    const val REQ_CODE = 10086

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

    /** 通过 Stellar/Shizuku 执行 `screencap` 获取无损画面（优先 RAW 帧，异常时回退 PNG）。 */
    fun captureScreen(): Bitmap? {
        if (!isGranted()) return null
        return captureRaw() ?: capturePng()
    }

    private fun captureRaw(): Bitmap? {
        val data = execBytes(arrayOf("/system/bin/sh", "-c", "screencap")) ?: return null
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
        val data = execBytes(arrayOf("/system/bin/sh", "-c", "screencap -p")) ?: return null
        return try {
            BitmapFactory.decodeByteArray(data, 0, data.size)
        } catch (_: Throwable) {
            null
        }
    }

    /** 通过 Stellar/Shizuku 执行 `input tap` 点击屏幕（使用 ShizukuRemoteProcess 原生无参 waitFor）。 */
    fun tap(x: Int, y: Int, jitter: Int = 4): Boolean {
        if (!isGranted()) return false
        val tx = (x + Random.nextInt(-jitter, jitter + 1)).coerceAtLeast(1)
        val ty = (y + Random.nextInt(-jitter, jitter + 1)).coerceAtLeast(1)
        val proc = newPrivilegedProcess(arrayOf("/system/bin/sh", "-c", "input tap $tx $ty")) ?: return false
        return try {
            val code = proc.waitFor()
            if (code != 0) {
                val err = proc.errorStream.bufferedReader().readText().trim().take(80)
                AppLog.add("Stellar点击失败($code): $err")
                return false
            }
            true
        } catch (e: Throwable) {
            AppLog.add("Stellar点击异常: ${e.message}")
            false
        } finally {
            try {
                proc.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    private fun execBytes(cmd: Array<String>): ByteArray? {
        val proc = newPrivilegedProcess(cmd) ?: return null
        return try {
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
        } catch (_: Throwable) {
            null
        } finally {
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
