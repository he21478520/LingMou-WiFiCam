package com.lingmou.wificam.viewer

import android.content.Context
import android.net.wifi.WifiManager
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 与摄像头端 HTTP 接口通讯的小工具（HttpURLConnection，无第三方库） */
object Net {

    private val pool = Executors.newFixedThreadPool(4)

    fun get(
        base: String,
        path: String,
        params: Map<String, String> = emptyMap(),
        pin: String = "",
        token: String = "",
        timeout: Int = 4000,
        cb: (String?) -> Unit
    ) {
        pool.execute { cb(request(base, path, params, pin, timeout, token)) }
    }

    fun request(
        base: String,
        path: String,
        params: Map<String, String>,
        pin: String,
        timeout: Int,
        token: String = ""
    ): String? {
        var conn: HttpURLConnection? = null
        try {
            val query = ArrayList<String>()
            for ((k, v) in params) query.add(k + "=" + URLEncoder.encode(v, "UTF-8"))
            if (pin.isNotEmpty()) query.add("pin=" + URLEncoder.encode(pin, "UTF-8"))
            if (token.isNotEmpty()) query.add("token=" + URLEncoder.encode(token, "UTF-8"))
            val url = base.trimEnd('/') + path + (if (query.isEmpty()) "" else "?" + query.joinToString("&"))
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeout
                readTimeout = timeout
                useCaches = false
                setRequestProperty("Connection", "close")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            return BufferedInputStream(conn.inputStream).bufferedReader().use { it.readText() }
        } catch (t: Throwable) {
            return null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}

/** 局域网自动发现：拿本机 IP 推 /24 网段，挨个问 /api/status */
object Lan {

    fun localPrefix(context: Context): String? {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return null
            @Suppress("DEPRECATION")
            val ip = wm.connectionInfo.ipAddress
            if (ip == 0) return null
            "${ip and 0xFF}.${(ip shr 8) and 0xFF}.${(ip shr 16) and 0xFF}"
        } catch (t: Throwable) {
            null
        }
    }

    fun scan(context: Context, onDone: (List<String>) -> Unit) {
        val prefix = localPrefix(context)
        if (prefix == null) {
            onDone(emptyList())
            return
        }
        val found = CopyOnWriteArrayList<String>()
        val latch = CountDownLatch(254)
        val workers = Executors.newFixedThreadPool(32)
        for (i in 1..254) {
            workers.execute {
                try {
                    val body = Net.request("http://$prefix.$i:8080", "/api/status", emptyMap(), "", 500)
                    if (body != null && body.contains("\"streaming\"")) {
                        found.add("http://$prefix.$i:8080")
                    }
                } catch (_: Throwable) {
                } finally {
                    latch.countDown()
                }
            }
        }
        Thread({
            runCatching { latch.await(13, TimeUnit.SECONDS) }
            workers.shutdownNow()
            onDone(found.toList())
        }, "lan-scan").apply { isDaemon = true }.start()
    }
}
