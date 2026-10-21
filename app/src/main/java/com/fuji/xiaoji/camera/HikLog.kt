package com.fuji.xiaoji.camera

import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArraySet
import timber.log.Timber

/**
 * 海康摄像头日志：写 Timber（Logcat + 文件日志），同时保留最近若干行给页面上的日志面板。
 * 真机只能远程装包、没有 adb，所以关键步骤都要在页面上直接看得到。
 */
object HikLog {
    const val TAG = "HikCamera"
    private const val MAX_LINES = 500

    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    private val lines = ArrayDeque<String>()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun d(message: String) = log('D', message, null)
    fun i(message: String) = log('I', message, null)
    fun w(message: String, t: Throwable? = null) = log('W', message, t)
    fun e(message: String, t: Throwable? = null) = log('E', message, t)

    /** 面板上显示的最近日志。 */
    fun snapshot(): String = synchronized(lines) { lines.joinToString("\n") }

    /** 有新日志时回调（任意线程），用完记得 [removeListener]。 */
    fun addListener(listener: () -> Unit) = listeners.add(listener)

    fun removeListener(listener: () -> Unit) = listeners.remove(listener)

    private fun log(level: Char, message: String, t: Throwable?) {
        val tree = Timber.tag(TAG)
        when (level) {
            'D' -> tree.d(t, message)
            'I' -> tree.i(t, message)
            'W' -> tree.w(t, message)
            else -> tree.e(t, message)
        }
        val line = buildString {
            append(LocalTime.now().format(timeFormat)).append(' ').append(level).append(' ').append(message)
            if (t != null) append(" | ").append(t.javaClass.simpleName).append(": ").append(t.message)
        }
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
        listeners.forEach { it() }
    }
}
