package top.msfxp.yisuan

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 全局轻量运行日志缓冲（Service 写入，管理界面实时展示）。 */
object AppLog {
    private const val MAX_LINES = 60
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val lines = ArrayDeque<String>()
    private val lock = Any()

    @Volatile
    var onChanged: (() -> Unit)? = null

    fun add(msg: String) {
        val line = "[${fmt.format(Date())}] $msg"
        synchronized(lock) {
            lines.addLast(line)
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
        onChanged?.invoke()
    }

    fun dump(): String = synchronized(lock) {
        if (lines.isEmpty()) "暂无日志" else lines.joinToString("\n")
    }
}
