package com.lingmou.wificam.plugins

import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** 插件用到的极简 HTTP 工具（JSON POST / 文件 multipart 上传） */
internal object HttpUtil {
    private val COUNTER = AtomicInteger()
    private val pool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "plugin-http-${COUNTER.incrementAndGet()}").apply { isDaemon = true }
    }

    fun runAsync(block: () -> Unit) {
        pool.execute {
            runCatching { block() }
        }
    }

    fun postJson(url: String, json: String, timeoutMs: Int = 8000): Int {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "POST"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            conn.responseCode
        } finally {
            conn.disconnect()
        }
    }

    fun uploadMultipart(url: String, file: java.io.File, field: String = "file"): Int {
        val boundary = "----wificam${System.currentTimeMillis()}"
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 8000
            conn.readTimeout = 30000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            DataOutputStream(conn.outputStream).use { out ->
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"$field\"; filename=\"${file.name}\"\r\n")
                out.writeBytes("Content-Type: application/octet-stream\r\n\r\n")
                file.inputStream().use { it.copyTo(out) }
                out.writeBytes("\r\n--$boundary--\r\n")
                out.flush()
            }
            conn.responseCode
        } finally {
            conn.disconnect()
        }
    }
}
