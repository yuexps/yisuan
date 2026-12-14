package top.msfxp.yisuan

import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** 线程安全的全局轻量运行日志缓冲。 */
object AppLog {
    private const val MAX_LINES = 80
    private val formatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val lines = ArrayDeque<String>()
    private val lock = Any()

    @Volatile
    var onChanged: (() -> Unit)? = null

    fun add(msg: String) {
        val line = "[${LocalTime.now().format(formatter)}] $msg"
        synchronized(lock) {
            lines.addLast(line)
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
        onChanged?.invoke()
    }

    fun clear() {
        synchronized(lock) {
            lines.clear()
        }
        onChanged?.invoke()
    }

    fun dump(): String = synchronized(lock) {
        if (lines.isEmpty()) "暂无日志" else lines.joinToString("\n")
    }
}
