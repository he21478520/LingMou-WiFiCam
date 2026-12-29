package com.lingmou.wificam

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/** 轻量事件日志：同时供 App 界面和网页端 /api/logs 使用 */
object EventBus {
    private val buffer = ArrayDeque<String>()
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    @Synchronized
    fun log(msg: String) {
        val line = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date()) + "  " + msg
        buffer.addFirst(line)
        while (buffer.size > 80) buffer.removeLast()
        val snapshot = listeners.toList()
        for (l in snapshot) {
            try {
                l(line)
            } catch (_: Throwable) {
            }
        }
    }

    @Synchronized
    fun dump(): List<String> = buffer.toList()

    fun addListener(l: (String) -> Unit) = listeners.add(l)
    fun removeListener(l: (String) -> Unit) = listeners.remove(l)
}
