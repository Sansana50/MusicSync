package com.musicsync.app

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 线程安全的运行日志缓存，最多保留最近 200 条记录。
 */
object SyncLogStore {
    private const val MAX_LINES = 200
    private val lines = ArrayDeque<String>(MAX_LINES)
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    @Synchronized
    fun append(message: String) {
        val ts = timeFormat.format(Date())
        if (lines.size >= MAX_LINES) {
            lines.removeFirst()
        }
        lines.addLast("[$ts] $message")
        for (listener in listeners) {
            listener()
        }
    }

    @Synchronized
    fun snapshot(): String {
        return lines.joinToString("\n")
    }

    @Synchronized
    fun clear() {
        lines.clear()
        for (listener in listeners) {
            listener()
        }
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }
}
