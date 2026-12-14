package top.msfxp.yisuan.core

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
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
    val wdlWin: Int? = null,
    val wdlDraw: Int? = null,
    val wdlLoss: Int? = null,
    val nps: Long = 0L,
    val pv: List<String> = emptyList(),
    val bestMove: String? = null,
) {
    fun winRatePercent(): Float {
        if (mate != null) return if (mate > 0) 100f else 0f
        val raw = if (wdlWin != null && wdlDraw != null) {
            (((wdlWin + wdlDraw * 0.5) / 10.0) * 10.0).roundToInt() / 10f
        } else if (scoreCp != null) {
            val v = 1.0 / (1.0 + exp(-scoreCp / 260.0))
            (v * 1000.0).roundToInt() / 10f
        } else {
            50f
        }
        return raw.coerceIn(0.1f, 99.9f)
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

/** 跨平台线程安全 Pikafish UCI 进程管理（Android / Desktop 共用）。 */
class PikafishEngine(
    private val exeProvider: () -> File,
    private val nnueProvider: () -> File,
    private val logger: (String) -> Unit = {},
) {
    @Volatile
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null

    private val sessionLock = Any()
    private val writeLock = Any()

    @Volatile
    var threads: Int = 4
        private set

    @Volatile
    var hashMb: Int = 128
        private set

    fun currentProcess(): Process? = process

    fun start(threads: Int = 4, hashMb: Int = 128) = synchronized(sessionLock) {
        this.threads = clampThreads(threads)
        this.hashMb = clampHash(hashMb)
        restartProcessLocked()
    }

    fun configure(threads: Int, hashMb: Int) = synchronized(sessionLock) {
        val newTh = clampThreads(threads)
        val newHash = clampHash(hashMb)
        this.threads = newTh
        this.hashMb = newHash
        if (!isAlive()) return
        try {
            sendLocked("setoption name Threads value $newTh")
            sendLocked("setoption name Hash value $newHash")
            sendLocked("isready")
            waitForLocked("readyok")
        } catch (_: Exception) {
            restartProcessLocked()
        }
    }

    fun newGame() = synchronized(sessionLock) {
        ensureStartedLocked()
        try {
            sendLocked("ucinewgame")
            sendLocked("isready")
            waitForLocked("readyok")
        } catch (_: Exception) {
            restartProcessLocked()
            sendLocked("ucinewgame")
            sendLocked("isready")
            waitForLocked("readyok")
        }
    }

    /** 通过引擎 `go perft 1` 毫秒级获取当前局面全部合法 UCI 着法。 */
    fun legalMoves(fen: String, moves: List<String> = emptyList()): List<String> = synchronized(sessionLock) {
        ensureStartedLocked()
        return try {
            runPerft1Locked(fen, moves)
        } catch (e: IOException) {
            logger("引擎管道异常，自动重启: ${e.message}")
            restartProcessLocked()
            runPerft1Locked(fen, moves)
        }
    }

    fun searchBestMove(
        fen: String,
        moveTimeMs: Int,
        moves: List<String> = emptyList(),
        onInfo: ((EngineInfo) -> Unit)? = null,
    ): EngineInfo = synchronized(sessionLock) {
        ensureStartedLocked()
        return try {
            runSearchLocked(fen, moveTimeMs, moves, onInfo)
        } catch (e: IOException) {
            logger("引擎管道异常，自动重启: ${e.message}")
            restartProcessLocked()
            runSearchLocked(fen, moveTimeMs, moves, onInfo)
        }
    }

    fun stopSearch() {
        synchronized(writeLock) {
            try {
                if (process?.isAlive == true) {
                    writer?.write("stop\n")
                    writer?.flush()
                }
            } catch (_: Exception) {
            }
        }
    }

    fun close() {
        stopSearch()
        synchronized(sessionLock) {
            closeProcessLocked()
        }
    }

    private fun runPerft1Locked(fen: String, moves: List<String>): List<String> {
        val posCmd = if (moves.isNotEmpty()) {
            "position fen $fen moves ${moves.joinToString(" ")}"
        } else {
            "position fen $fen"
        }
        sendLocked(posCmd)
        sendLocked("go perft 1")

        val result = ArrayList<String>(48)
        val r = reader ?: throw IOException("引擎输出流未就绪")
        while (true) {
            val line = r.readLine()?.trim() ?: throw IOException("引擎意外退出")
            if (line.startsWith("Nodes searched:")) return result
            val match = PERFT_MOVE_RE.matchEntire(line)
            if (match != null) {
                result.add(match.groupValues[1])
            }
        }
    }

    private fun runSearchLocked(
        fen: String,
        moveTimeMs: Int,
        moves: List<String>,
        onInfo: ((EngineInfo) -> Unit)?,
    ): EngineInfo {
        val posCmd = if (moves.isNotEmpty()) {
            "position fen $fen moves ${moves.joinToString(" ")}"
        } else {
            "position fen $fen"
        }
        sendLocked(posCmd)
        sendLocked("go movetime ${moveTimeMs.coerceAtLeast(200)}")

        var latest = EngineInfo()
        var lastRawLine = ""
        val r = reader ?: throw IOException("引擎输出流未就绪")
        while (true) {
            val line = r.readLine()?.trim()
                ?: throw IOException(if (lastRawLine.isNotEmpty()) "引擎退出($lastRawLine)" else "引擎意外退出")
            when {
                line.startsWith("info ") && line.contains(" pv ") -> {
                    parseInfoLine(line)?.let {
                        latest = it
                        onInfo?.invoke(it)
                    }
                }
                line.startsWith("bestmove ") -> {
                    val mv = line.split(" ").getOrNull(1)?.takeIf { it != "(none)" && it.length >= 4 }
                    return latest.copy(bestMove = mv)
                }
                line.isNotEmpty() && !line.startsWith("info ") -> {
                    lastRawLine = line.take(60)
                }
            }
        }
    }

    private fun ensureStartedLocked() {
        if (!isAlive()) {
            restartProcessLocked()
        }
    }

    private fun restartProcessLocked() {
        closeProcessLocked()
        val exe = exeProvider()
        require(exe.exists()) { "未找到 Pikafish 引擎二进制: ${exe.absolutePath}" }
        val nnueFile = nnueProvider()
        require(nnueFile.exists()) { "未找到 NNUE 权重文件: ${nnueFile.absolutePath}" }

        val proc = ProcessBuilder(exe.absolutePath)
            .directory(nnueFile.parentFile)
            .redirectErrorStream(true)
            .start()

        synchronized(writeLock) {
            process = proc
            writer = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
            reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
        }

        sendLocked("uci")
        waitForLocked("uciok")
        sendLocked("setoption name Threads value $threads")
        sendLocked("setoption name Hash value $hashMb")
        sendLocked("setoption name UCI_ShowWDL value true")
        sendLocked("setoption name EvalFile value ${nnueFile.name}")
        sendLocked("isready")
        waitForLocked("readyok")
    }

    private fun closeProcessLocked() {
        synchronized(writeLock) {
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
    }

    private fun isAlive(): Boolean = process?.isAlive == true && writer != null && reader != null

    private fun sendLocked(cmd: String) {
        synchronized(writeLock) {
            val w = writer ?: throw IOException("引擎输入流未就绪")
            w.write(cmd)
            w.write("\n")
            w.flush()
        }
    }

    private fun waitForLocked(token: String) {
        val r = reader ?: throw IOException("引擎输出流未就绪")
        while (true) {
            val line = r.readLine()?.trim() ?: throw IOException("等待 $token 时引擎退出")
            if (line == token) return
        }
    }

    private fun clampThreads(v: Int): Int =
        v.coerceIn(1, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))

    private fun clampHash(v: Int): Int = v.coerceIn(32, 8192)

    private fun parseInfoLine(line: String): EngineInfo? {
        val depth = DEPTH_RE.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val cp = CP_RE.find(line)?.groupValues?.get(1)?.toIntOrNull()
        val mate = MATE_RE.find(line)?.groupValues?.get(1)?.toIntOrNull()
        val wdl = WDL_RE.find(line)
        val wdlWin = wdl?.groupValues?.get(1)?.toIntOrNull()
        val wdlDraw = wdl?.groupValues?.get(2)?.toIntOrNull()
        val wdlLoss = wdl?.groupValues?.get(3)?.toIntOrNull()
        val nps = NPS_RE.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val pv = PV_RE.find(line)?.groupValues?.get(1)?.split(" ") ?: emptyList()
        return EngineInfo(
            depth = depth,
            scoreCp = cp,
            mate = mate,
            wdlWin = wdlWin,
            wdlDraw = wdlDraw,
            wdlLoss = wdlLoss,
            nps = nps,
            pv = pv,
        )
    }

    companion object {
        private val DEPTH_RE = Regex("\\bdepth\\s+(\\d+)")
        private val CP_RE = Regex("\\bscore\\s+cp\\s+(-?\\d+)")
        private val MATE_RE = Regex("\\bscore\\s+mate\\s+(-?\\d+)")
        private val WDL_RE = Regex("\\bwdl\\s+(\\d+)\\s+(\\d+)\\s+(\\d+)")
        private val NPS_RE = Regex("\\bnps\\s+(\\d+)")
        private val PV_RE = Regex("\\bpv\\s+(.+)$")
        private val PERFT_MOVE_RE = Regex("^([a-i][0-9][a-i][0-9]):\\s*\\d+$")
    }
}
