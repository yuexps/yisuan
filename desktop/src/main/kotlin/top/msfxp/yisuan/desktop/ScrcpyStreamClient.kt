package top.msfxp.yisuan.desktop

import java.awt.image.BufferedImage
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.random.Random

/** 基于 scrcpy-server 的低延迟视频流与控制通道客户端。 */
class ScrcpyStreamClient(
    private val adbPath: String,
    private val serverJar: File,
    private val ffmpegPath: String,
    private val logger: (String) -> Unit = {},
) : AutoCloseable {

    @Volatile
    private var activeSerial: String? = null

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var latestFrame: BufferedImage? = null

    @Volatile
    private var latestFrameMs: Long = 0L

    @Volatile
    private var videoWidth: Int = 0

    @Volatile
    private var videoHeight: Int = 0

    private var serverProc: Process? = null
    private var ffmpegProc: Process? = null
    private var videoSocket: Socket? = null
    private var controlSocket: Socket? = null
    private var lastStartFailMs: Long = 0L

    private val lock = Any()
    private val controlWriteLock = Any()

    /** 获取当前设备最新解码帧。 */
    fun captureFrame(serial: String): BufferedImage? {
        if (!ensureConnected(serial)) return null
        val frame = latestFrame
        if (frame != null && System.currentTimeMillis() - latestFrameMs <= FRAME_STALE_MS) {
            return frame
        }
        val deadline = System.currentTimeMillis() + 1500L
        while (running && System.currentTimeMillis() < deadline) {
            val f = latestFrame
            if (f != null && System.currentTimeMillis() - latestFrameMs <= FRAME_STALE_MS) return f
            Thread.sleep(20L)
        }
        if (!running) return null
        return latestFrame?.takeIf { System.currentTimeMillis() - latestFrameMs <= FRAME_STALE_MS }
    }

    /** 通过 scrcpy 控制通道直接注入触摸点击。 */
    fun tap(serial: String, x: Int, y: Int): Boolean {
        if (!ensureConnected(serial)) return false
        val w = videoWidth
        val h = videoHeight
        val sock = controlSocket ?: return false
        if (w <= 0 || h <= 0) return false

        val tx = (x + Random.nextInt(-3, 4)).coerceIn(1, w - 1)
        val ty = (y + Random.nextInt(-3, 4)).coerceIn(1, h - 1)
        return synchronized(controlWriteLock) {
            try {
                val out = sock.getOutputStream()
                out.write(buildTouchPacket(ACTION_DOWN, tx, ty, w, h, 0xFFFF))
                out.flush()
                Thread.sleep(Random.nextLong(30L, 48L))
                out.write(buildTouchPacket(ACTION_UP, tx, ty, w, h, 0x0000))
                out.flush()
                true
            } catch (e: Exception) {
                logger("scrcpy 点击异常: ${e.message}")
                close()
                false
            }
        }
    }

    private fun ensureConnected(serial: String): Boolean {
        if (!serverJar.exists()) {
            if (System.currentTimeMillis() - lastStartFailMs >= RETRY_COOLDOWN_MS) {
                lastStartFailMs = System.currentTimeMillis()
                logger("未找到 scrcpy-server: ${serverJar.name}")
            }
            return false
        }
        if (running && activeSerial == serial) return true
        if (System.currentTimeMillis() - lastStartFailMs < RETRY_COOLDOWN_MS) return false
        if (!startStream(serial)) {
            lastStartFailMs = System.currentTimeMillis()
            return false
        }
        return true
    }

    private fun startStream(serial: String): Boolean = synchronized(lock) {
        if (running && activeSerial == serial) return true
        stopLocked()

        if (!execOk(listOf(adbPath, "-s", serial, "push", serverJar.absolutePath, REMOTE_SERVER_PATH), 5000L)) {
            return false
        }
        if (!execOk(listOf(adbPath, "-s", serial, "forward", "tcp:$LOCAL_PORT", "localabstract:scrcpy"), 3000L)) {
            return false
        }

        val srv = runCatching {
            ProcessBuilder(
                adbPath, "-s", serial, "shell",
                "CLASSPATH=$REMOTE_SERVER_PATH",
                "app_process", "/", "com.genymobile.scrcpy.Server", SERVER_VERSION,
                "tunnel_forward=true", "control=true", "audio=false", "video=true",
                "send_device_meta=false", "send_frame_meta=false", "send_dummy_byte=true",
                "cleanup=false", "max_size=640", "max_fps=20",
                "video_bit_rate=2000000", "video_codec_options=repeat-previous-frame-after:long=33000",
            ).redirectErrorStream(true).start()
        }.getOrNull() ?: return false

        val ready = runCatching {
            val br = BufferedReader(InputStreamReader(srv.inputStream, Charsets.UTF_8))
            var ok = false
            for (i in 0 until 5) {
                val line = br.readLine() ?: break
                if (line.contains("Device:")) {
                    ok = true
                    break
                }
            }
            ok
        }.getOrDefault(false)
        if (!ready) {
            srv.destroyForcibly()
            logger("scrcpy-server 启动失败")
            return false
        }

        // adb forward 在服务端未 listen 前会立刻 EOF，通过 dummy byte 重试确认就绪
        var vSock: Socket? = null
        var vIn: BufferedInputStream? = null
        val connectDeadline = System.currentTimeMillis() + 2000L
        while (System.currentTimeMillis() < connectDeadline) {
            val candidate = runCatching {
                Socket("127.0.0.1", LOCAL_PORT).apply { soTimeout = 4000; tcpNoDelay = true }
            }.getOrNull()
            if (candidate != null) {
                val input = BufferedInputStream(candidate.getInputStream(), 65536)
                val dummy = runCatching { input.read() }.getOrDefault(-1)
                if (dummy >= 0) {
                    vSock = candidate
                    vIn = input
                    break
                }
                runCatching { candidate.close() }
            }
            Thread.sleep(80L)
        }

        val cSock = if (vSock != null) {
            runCatching { Socket("127.0.0.1", LOCAL_PORT).apply { soTimeout = 4000; tcpNoDelay = true } }.getOrNull()
        } else {
            null
        }
        if (vSock == null || vIn == null || cSock == null) {
            runCatching { vSock?.close() }
            runCatching { cSock?.close() }
            srv.destroyForcibly()
            logger("scrcpy 通道握手超时")
            return false
        }

        val meta = ByteArray(16)
        if (!readExact(vIn, meta, 16)) {
            runCatching { vSock.close() }
            runCatching { cSock.close() }
            srv.destroyForcibly()
            logger("scrcpy 视频元数据读取失败")
            return false
        }
        val metaBuf = ByteBuffer.wrap(meta).order(ByteOrder.BIG_ENDIAN)
        metaBuf.int // codecId
        metaBuf.int // flags
        val vidW = metaBuf.int
        val vidH = metaBuf.int
        if (vidW <= 0 || vidH <= 0) {
            runCatching { vSock.close() }
            runCatching { cSock.close() }
            srv.destroyForcibly()
            return false
        }

        val ff = runCatching {
            ProcessBuilder(
                ffmpegPath, "-hide_banner", "-loglevel", "error",
                "-threads", "1", "-probesize", "32768", "-analyzeduration", "100000",
                "-f", "h264", "-i", "pipe:0",
                "-fps_mode", "passthrough", "-f", "image2pipe", "-vcodec", "bmp", "pipe:1",
            ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        }.getOrNull()
        if (ff == null) {
            runCatching { vSock.close() }
            runCatching { cSock.close() }
            srv.destroyForcibly()
            return false
        }

        activeSerial = serial
        serverProc = srv
        ffmpegProc = ff
        videoSocket = vSock
        controlSocket = cSock
        videoWidth = vidW
        videoHeight = vidH
        latestFrame = null
        latestFrameMs = 0L
        running = true

        startPumpThread(vIn, ff)
        startDecodeThread(ff)
        logger("scrcpy 视频与控制通道已就绪 (${vidW}x${vidH})")
        return true
    }

    private fun buildTouchPacket(action: Int, x: Int, y: Int, w: Int, h: Int, pressure: Int): ByteArray =
        ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN).apply {
            put(MSG_INJECT_TOUCH_EVENT.toByte())
            put(action.toByte())
            putLong(-2L)
            putInt(x)
            putInt(y)
            putShort(w.toShort())
            putShort(h.toShort())
            putShort(pressure.toShort())
            putInt(0)
            putInt(0)
        }.array()

    private fun startPumpThread(input: BufferedInputStream, ff: Process) {
        Thread({
            val buf = ByteArray(65536)
            try {
                val out = ff.outputStream
                while (running) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    out.flush()
                }
            } catch (_: Exception) {
            } finally {
                if (running) close()
            }
        }, "scrcpy-pump").apply { isDaemon = true; start() }
    }

    private fun startDecodeThread(ff: Process) {
        Thread({
            try {
                val input = BufferedInputStream(ff.inputStream, 256 * 1024)
                val header = ByteArray(54)
                while (running) {
                    if (!readExact(input, header, 54)) break
                    if (header[0] != 0x42.toByte() || header[1] != 0x4D.toByte()) break
                    val fileSize = leInt(header, 2)
                    val pixelOffset = leInt(header, 10)
                    val w = leInt(header, 18)
                    val rawH = leInt(header, 22)
                    val bpp = (header[28].toInt() and 0xFF) or ((header[29].toInt() and 0xFF) shl 8)
                    val h = abs(rawH)
                    val bodyLen = fileSize - 54
                    if (w <= 0 || h <= 0 || bpp != 24 || bodyLen <= 0 || pixelOffset < 54) break

                    val skipExtra = pixelOffset - 54
                    if (skipExtra > 0 && !skipExact(input, skipExtra)) break
                    val pixelLen = fileSize - pixelOffset
                    val pixelBytes = ByteArray(pixelLen)
                    if (!readExact(input, pixelBytes, pixelLen)) break

                    latestFrame = decodeBmp24(pixelBytes, w, h, topDown = rawH < 0)
                    latestFrameMs = System.currentTimeMillis()
                }
            } catch (_: Exception) {
            } finally {
                if (running) close()
            }
        }, "scrcpy-decode").apply { isDaemon = true; start() }
    }

    private fun decodeBmp24(data: ByteArray, w: Int, h: Int, topDown: Boolean): BufferedImage {
        val stride = ((w * 3 + 3) / 4) * 4
        val argb = IntArray(w * h)
        for (row in 0 until h) {
            val srcRow = if (topDown) row else (h - 1 - row)
            var srcIdx = srcRow * stride
            var dstIdx = row * w
            for (col in 0 until w) {
                val b = data[srcIdx].toInt() and 0xFF
                val g = data[srcIdx + 1].toInt() and 0xFF
                val r = data[srcIdx + 2].toInt() and 0xFF
                argb[dstIdx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                srcIdx += 3
            }
        }
        return BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB).apply {
            setRGB(0, 0, w, h, argb, 0, w)
        }
    }

    private fun execOk(cmd: List<String>, timeoutMs: Long): Boolean {
        val proc = runCatching { ProcessBuilder(cmd).redirectErrorStream(true).start() }.getOrNull() ?: return false
        return try {
            proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS) && proc.exitValue() == 0
        } catch (_: Exception) {
            false
        } finally {
            proc.destroyForcibly()
        }
    }

    private fun readExact(input: BufferedInputStream, dst: ByteArray, len: Int): Boolean {
        var off = 0
        while (off < len) {
            val n = input.read(dst, off, len - off)
            if (n <= 0) return false
            off += n
        }
        return true
    }

    private fun skipExact(input: BufferedInputStream, count: Int): Boolean {
        var rem = count
        while (rem > 0) {
            val n = input.skip(rem.toLong()).toInt()
            if (n <= 0) {
                if (input.read() < 0) return false
                rem--
            } else {
                rem -= n
            }
        }
        return true
    }

    private fun leInt(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    override fun close() = synchronized(lock) {
        stopLocked()
    }

    private fun stopLocked() {
        running = false
        val serial = activeSerial
        activeSerial = null
        latestFrame = null
        latestFrameMs = 0L
        videoWidth = 0
        videoHeight = 0
        runCatching { controlSocket?.close() }
        controlSocket = null
        runCatching { videoSocket?.close() }
        videoSocket = null
        runCatching { ffmpegProc?.destroyForcibly() }
        ffmpegProc = null
        runCatching { serverProc?.destroyForcibly() }
        serverProc = null
        if (serial != null) {
            runCatching {
                ProcessBuilder(adbPath, "-s", serial, "forward", "--remove", "tcp:$LOCAL_PORT").start()
                    .waitFor(1000L, TimeUnit.MILLISECONDS)
            }
        }
    }

    companion object {
        private const val SERVER_VERSION = "5.1"
        private const val REMOTE_SERVER_PATH = "/data/local/tmp/scrcpy-server.jar"
        private const val LOCAL_PORT = 27189
        private const val FRAME_STALE_MS = 2500L
        private const val RETRY_COOLDOWN_MS = 5000L
        private const val MSG_INJECT_TOUCH_EVENT = 2
        private const val ACTION_DOWN = 0
        private const val ACTION_UP = 1

        fun resolveServerJar(projectRoot: File): File = File(projectRoot, "tools/scrcpy-server-v$SERVER_VERSION")

        fun resolveFfmpegPath(projectRoot: File): String {
            val bundled = File(projectRoot, "tools/ffmpeg.exe")
            return if (bundled.exists()) bundled.absolutePath else "ffmpeg"
        }
    }
}
