package top.msfxp.yisuan

import android.content.Context
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/** 引擎搜索实时评估信息。 */
data class EngineInfo(
    val depth: Int = 0,
    val scoreCp: Int? = null,
    val mate: Int? = null,
    val nps: Long = 0L,
    val pv: List<String> = emptyList(),
    val bestMove: String? = null,
) {
    fun winRatePercent(): Float {
        if (mate != null) return if (mate > 0) 100f else 0f
        if (scoreCp == null) return 50f
        val v = 1.0 / (1.0 + exp(-scoreCp / 260.0))
        return (v * 1000.0).roundToInt() / 10f
    }

    fun scoreText(): String {
        if (mate != null) {
            return if (mate > 0) "绝杀 ${abs(mate)}步" else "被杀 ${abs(mate)}步"
        }
        if (scoreCp == null) return "评估中"
        val sign = if (scoreCp >= 0) "+" else ""
        return "${sign}${scoreCp}分"
    }
}

/** 管理 Android ARM64 原生 Pikafish 子进程与 UCI 通信。 */
class PikafishEngine(private val context: Context) {

    @Volatile
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null
    private val lock = Any()

    var threads: Int = 4
        private set
    var hashMb: Int = 128
        private set

    fun start(threads: Int = 4, hashMb: Int = 128) = synchronized(lock) {
        this.threads = threads.coerceIn(1, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
        this.hashMb = hashMb.coerceIn(32, 1024)

        val exe = File(context.applicationInfo.nativeLibraryDir, "libpikafish.so")
        require(exe.exists()) { "未找到 Pikafish 引擎二进制: ${exe.absolutePath}" }

        val nnueFile = ensureNnueExtracted()
        val pb = ProcessBuilder(exe.absolutePath)
            .directory(nnueFile.parentFile)
            .redirectErrorStream(true)
        val proc = pb.start()
        process = proc
        writer = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
        reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))

        send("uci")
        waitFor("uciok")
        send("setoption name Threads value ${this.threads}")
        send("setoption name Hash value ${this.hashMb}")
        send("setoption name EvalFile value ${nnueFile.name}")
        send("isready")
        waitFor("readyok")
    }

    fun configure(threads: Int, hashMb: Int) = synchronized(lock) {
        if (process == null) return
        val newTh = threads.coerceIn(1, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
        val newHash = hashMb.coerceIn(32, 1024)
        if (newTh != this.threads) {
            this.threads = newTh
            send("setoption name Threads value $newTh")
        }
        if (newHash != this.hashMb) {
            this.hashMb = newHash
            send("setoption name Hash value $newHash")
        }
        send("isready")
        waitFor("readyok")
    }

    fun newGame() = synchronized(lock) {
        if (process == null || process?.isAlive != true) {
            start(threads, hashMb)
        }
        send("ucinewgame")
        send("isready")
        waitFor("readyok")
    }

    fun searchBestMove(
        fen: String,
        moveTimeMs: Int,
        moves: List<String> = emptyList(),
        onInfo: ((EngineInfo) -> Unit)? = null,
    ): EngineInfo = synchronized(lock) {
        if (process == null || process?.isAlive != true) {
            start(threads, hashMb)
        }
        if (moves.isNotEmpty()) {
            send("position fen $fen moves ${moves.joinToString(" ")}")
        } else {
            send("position fen $fen")
        }
        send("go movetime ${moveTimeMs.coerceAtLeast(200)}")

        var latest = EngineInfo()
        val r = reader ?: return latest
        while (true) {
            val line = r.readLine()?.trim() ?: break
            if (line.startsWith("info ") && line.contains(" pv ")) {
                parseInfoLine(line)?.let {
                    latest = it
                    onInfo?.invoke(it)
                }
            } else if (line.startsWith("bestmove ")) {
                val parts = line.split(" ")
                val mv = parts.getOrNull(1)?.takeIf { it != "(none)" }
                latest = latest.copy(bestMove = mv)
                break
            }
        }
        return latest
    }

    fun stopSearch() {
        try {
            if (process?.isAlive == true) {
                writer?.apply {
                    write("stop\n")
                    flush()
                }
            }
        } catch (_: Exception) {
        }
    }

    fun close() {
        try {
            if (process?.isAlive == true) {
                writer?.write("quit\n")
                writer?.flush()
            }
        } catch (_: Exception) {
        }
        try {
            process?.destroy()
        } catch (_: Exception) {
        }
        process = null
        writer = null
        reader = null
    }

    private fun ensureNnueExtracted(): File {
        val outFile = File(context.filesDir, "pikafish.nnue")
        if (outFile.exists() && outFile.length() > 10_000_000L) {
            return outFile
        }
        context.assets.open("pikafish.nnue").use { input ->
            outFile.outputStream().use { output ->
                input.copyTo(output, bufferSize = 256 * 1024)
            }
        }
        return outFile
    }

    private fun send(cmd: String) {
        writer?.apply {
            write(cmd)
            write("\n")
            flush()
        }
    }

    private fun waitFor(token: String) {
        val r = reader ?: return
        while (true) {
            val line = r.readLine()?.trim() ?: break
            if (line == token) return
        }
    }

    private fun parseInfoLine(line: String): EngineInfo? {
        val depth = DEPTH_RE.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val cp = CP_RE.find(line)?.groupValues?.get(1)?.toIntOrNull()
        val mate = MATE_RE.find(line)?.groupValues?.get(1)?.toIntOrNull()
        val nps = NPS_RE.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val pv = PV_RE.find(line)?.groupValues?.get(1)?.split(" ") ?: emptyList()
        return EngineInfo(depth = depth, scoreCp = cp, mate = mate, nps = nps, pv = pv)
    }

    companion object {
        private val DEPTH_RE = Regex("\\bdepth\\s+(\\d+)")
        private val CP_RE = Regex("\\bscore\\s+cp\\s+(-?\\d+)")
        private val MATE_RE = Regex("\\bscore\\s+mate\\s+(-?\\d+)")
        private val NPS_RE = Regex("\\bnps\\s+(\\d+)")
        private val PV_RE = Regex("\\bpv\\s+(.+)$")
    }
}
