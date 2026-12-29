package com.lingmou.wificam

import android.content.Context
import android.os.BatteryManager
import com.lingmou.wificam.plugins.PluginManager
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale

/**
 * 零依赖的局域网 HTTP 服务：
 *  - /            网页控制台（assets/web/index.html）
 *  - /stream.mjpg MJPEG 实时流（多客户端）
 *  - /api/...    远程控制接口
 */
class WebServer(
    private val context: Context,
    private val engine: CameraEngine,
    private val service: StreamService
) {

    @Volatile
    var running = false
        private set

    @Volatile
    var clientCount = 0
        private set

    @Volatile
    var requestCount = 0L
        private set

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var indexHtml: String? = null

    fun start(port: Int): Boolean {
        stop()
        return try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(port), 16)
            serverSocket = ss
            running = true
            acceptThread = Thread({ acceptLoop(ss) }, "wificam-http").apply {
                isDaemon = true
                start()
            }
            EventBus.log("HTTP 服务已启动，端口 $port")
            PluginManager.enabled().forEach { runCatching { it.onStarted(PluginManager.ctx) } }
            true
        } catch (t: Throwable) {
            EventBus.log("端口 $port 启动失败：${t.message}")
            false
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { acceptThread?.interrupt() }
        acceptThread = null
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            val socket = try {
                ss.accept()
            } catch (t: Throwable) {
                if (running) Thread.sleep(200)
                continue
            }
            Thread({ handle(socket) }, "wificam-conn").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 20000
            val input: InputStream = BufferedInputStream(socket.getInputStream())
            val requestLine = readLine(input) ?: return
            if (requestLine.isBlank()) return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.US)
            val target = parts[1]
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
            }

            val qIndex = target.indexOf('?')
            val path = if (qIndex >= 0) target.substring(0, qIndex) else target
            val query = parseQuery(if (qIndex >= 0) target.substring(qIndex + 1) else "")

            val out = BufferedOutputStream(socket.getOutputStream(), 32 * 1024)
            requestCount++

            val pin = Prefs.pin
            if (pin.isNotEmpty() && query["pin"] != pin) {
                sendText(out, "403 Forbidden", "需要访问密码，请在地址后加 ?pin=你的密码")
                return
            }

            if (method == "OPTIONS") {
                sendText(out, "200 OK", "")
                return
            }

            when {
                path == "/" || path == "/index.html" -> serveIndex(out, query)
                path == "/stream.mjpg" || path == "/video" -> serveMjpeg(out)
                path == "/snapshot.jpg" -> {
                    val jpeg = engine.latestJpeg
                    if (jpeg == null) sendText(out, "503 Service Unavailable", "画面还没准备好")
                    else send(out, "200 OK", "image/jpeg", jpeg)
                }
                path == "/api/status" -> sendJson(out, statusJson())
                path == "/api/photo" -> {
                    val f = service.capturePhoto(query["prefix"] ?: "WEB")
                    sendJson(out, if (f != null) okJson("已拍照 ${f.name}") else errJson("拍照失败"))
                }
                path == "/api/record/start" -> {
                    val ok = service.startRecord()
                    sendJson(out, if (ok) okJson("开始录像") else errJson("录像启动失败"))
                }
                path == "/api/record/stop" -> {
                    val ok = service.stopRecord()
                    sendJson(out, if (ok) okJson("已停止录像") else errJson("当前没有在录像"))
                }
                path == "/api/timer" -> {
                    val interval = query["interval"]?.toIntOrNull() ?: 0
                    val count = query["count"]?.toIntOrNull() ?: 0
                    service.setTimer(interval, count)
                    sendJson(out, okJson(if (interval <= 0) "定时拍照已关闭" else "每 $interval 秒拍 1 张，共 ${if (count <= 0) "不限" else count} 张"))
                }
                path == "/api/torch" -> {
                    val on = query["on"] == "1"
                    val ok = engine.setTorch(on)
                    sendJson(out, if (ok) okJson(if (on) "补光灯已打开" else "补光灯已关闭") else errJson("设备没有补光灯"))
                }
                path == "/api/switch" -> {
                    engine.switchCamera()
                    sendJson(out, okJson("已切换镜头"))
                }
                path == "/api/zoom" -> {
                    query["v"]?.toFloatOrNull()?.let { engine.setZoom(it) }
                    sendJson(out, okJson("缩放 ${String.format(Locale.US, "%.1f", engine.zoomRatio())}x"))
                }
                path == "/api/exposure" -> {
                    query["v"]?.toIntOrNull()?.let { engine.setExposure(it) }
                    sendJson(out, okJson("曝光补偿 ${engine.exposureIndex()}"))
                }
                path == "/api/settings" -> {
                    val fps = query["fps"]?.toIntOrNull() ?: Prefs.fps
                    val quality = query["quality"]?.toIntOrNull() ?: Prefs.quality
                    val size = query["size"]?.toIntOrNull() ?: Prefs.longSide
                    val rotate = query["rotate"]?.toIntOrNull() ?: Pre fs.rotate
                    engine.applyStreamSettings(fps, quality, size, rotate)
                    sendJson(out, okJson("设置已生效"))
                }
                path == "/api/files" -> sendJson(out, filesJson())
                path == "/api/file" -> serveFile(out, query["name"], query["type"])
                path == "/api/delete" -> {
                    val ok = service.deleteMedia(query["name"], query["type"])
                    sendJson(out, if (ok) okJson("已删除") else errJson("删除失败"))
                }
                path == "/api/logs" -> sendJson(out, logsJson())
                path == "/api/plugins" -> sendJson(out, pluginsJson())
                path == "/api/plugin" -> {
                    val res = service.updatePlugin(query)
                    sendJson(out, if (res) okJson("插件设置已保存") else errJson("插件不存在"))
                }
                path == "/api/stream/stop" -> {
                    service.stopStream()
                    sendJson(out, okJson("摄像头已关闭"))
                }
                path == "/api/stream/start" -> {
                    service.startStream()
                    sendJson(out, okJson("摄像头已启动"))
                }
                path == "/api/restart" -> {
                    service.restartServer()
                    sendJson(out, okJson("服务重启中，请 3 秒后刷新"))
                }
                else -> sendText(out, "404 Not Found", "接口不存在：$path")
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { socket.close() }
        }
    }

    // ---------------- 内容 ----------------

    private fun serveIndex(out: OutputStream, query: Map<String, String>) {
        val html = indexHtml ?: context.assets.open("web/index.html").bufferedReader().use { it.readText() }
            .also { indexHtml = it }
        send(out, "200 OK", "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
    }

    private fun serveMjpeg(out: OutputStream) {
        clientCount++
        try {
            out.write(
                ("HTTP/1.1 200 OK\r\n" +
                    "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                    "Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n" +
                    "Pragma: no-cache\r\n" +
                    "Connection: close\r\n\r\n").toByteArray()
            )
            out.flush()
            var lastSeq = -1L
            var lastSent = 0L
            while (running) {
                val jpeg = engine.latestJpeg
                val seq = engine.latestSeq
                if (jpeg == null) {
                    Thread.sleep(40)
                    continue
                }
                if (seq == lastSeq) {
                    Thread.sleep(6)
                    continue
                }
                val now = System.currentTimeMillis()
                if (now - lastSent < 24) {
                    Thread.sleep(4)
                    continue
                }
                out.write(("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpeg.size}\r\n\r\n").toByteArray())
                out.write(jpeg)
                out.write("\r\n".toByteArray())
                out.flush()
                lastSeq = seq
                lastSent = now
            }
        } catch (_: Throwable) {
        } finally {
            clientCount--
        }
    }

    private fun serveFile(out: OutputStream, name: String?, type: String?) {
        val file = service.resolveMedia(name, type)
        if (file == null || !file.exists()) {
            sendText(out, "404 Not Found", "文件不存在")
            return
        }
        val mime = when {
            file.name.endsWith(".mp4", true) -> "video/mp4"
            file.name.endsWith(".jpg", true) || file.name.endsWith(".jpeg", true) -> "image/jpeg"
            else -> "application/octet-stream"
        }
        val bytes = file.readBytes()
        val header = ("HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: ${bytes.size}\r\n" +
            "Content-Disposition: attachment; filename=\"${file.name}\"\r\n" +
            "Connection: close\r\n\r\n")
        out.write(header.toByteArray())
        out.write(bytes)
        out.flush()
    }

    // ---------------- JSON ----------------

    private fun serializeMap(map: Map<String, Any?>): String = buildString {
        append("{")
        var first = true
        map.forEach { (k, v) ->
            if (!first) append(",")
            first = false
            append("\"").append(k).append("\":")
            when (v) {
                null -> append("null")
                is Number -> append(v.toString())
                is Boolean -> append(v.toString())
                else -> append("\"").append(v.toString().replace("\\", "\\\\").replace("\"", "'")).append("\"")
            }
        }
        append("}")
    }

    fun statusJson(): String {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return serializeMap(
            linkedMapOf(
                "app" to "WiFiCam",
                "running" to engine.running,
                "streaming" to service.streaming,
                "recording" to engine.recording,
                "fps" to engine.encodedFps,
                "limitFps" to Prefs.fps,
                "quality" to Prefs.quality,
                "longSide" to Prefs.longSide,
                "width" to engine.frameSize.width,
                "height" to engine.frameSize.height,
                "clients" to clientCount,
                "requests" to requestCount,
                "port" to Prefs.port,
                "url" to service.url(),
                "ip" to service.ipAddress(),
                "battery" to level,
                "powered" to service.isCharging,
                "lens" to (if (engine.lensFacing == 1) "front" else "back"),
                "zoom" to engine.zoomRatio(),
                "maxZoom" to engine.maxZoom(),
                "exposure" to engine.exposureIndex(),
                "torch" to engine.torchOn,
                "rotate" to Prefs.rotate,
                "pinRequired" to Prefs.pin.isNotEmpty(),
                "timerRemaining" to service.timerRemaining,
                "timerInterval" to service.timerInterval,
                "storagePhotosMb" to (service.mediaSizeMb("photo")),
                "storageRecordsMb" to (service.mediaSizeMb("record")),
                "lastUpdate" to engine.latestAt
            )
        )
    }

    private fun filesJson(): String {
        val items = mutableListOf<String>()
        fun add(dir: File?, type: String) {
            dir?.listFiles()?.sortedByDescending { it.lastModified() }?.take(200)?.forEach { f ->
                items.add(
                    serializeMap(
                        linkedMapOf(
                            "name" to f.name,
                            "type" to type,
                            "size" to f.length(),
                            "mb" to String.format(Locale.US, "%.2f", f.length() / 1024.0 / 1024.0),
                            "time" to f.lastModified()
                        )
                    )
                )
            }
        }
        add(service.photosDir(), "photo")
        add(service.recordsDir(), "record")
        return "[" + items.joinToString(",") + "]"
    }

    private fun logsJson(): String {
        val list = EventBus.dump().take(40).joinToString(",") { "\"" + it.replace("\"", "'") + "\"" }
        return "[" + list + "]"
    }

    private fun pluginsJson(): String {
        val arr = PluginManager.all.joinToString(",") { p ->
            val params = p.params.joinToString(",") { param ->
                serializeMap(
                    linkedMapOf(
                        "key" to param.key,
                        "label" to param.label,
                        "value" to PluginManager.param(p, param.key)
                    )
                )
            }
            val head = serializeMap(
                linkedMapOf(
                    "id" to p.id,
                    "name" to p.name,
                    "desc" to p.desc,
                    "enabled" to PluginManager.isEnabled(p)
                )
            )
            head.dropLast(1) + ",\"params\":[" + params + "]}"
        }
        return "[" + arr + "]"
    }

    private fun okJson(msg: String) = "{\"ok\":true,\"msg\":\"${msg.replace("\"", "'")}\"}"
    private fun errJson(msg: String) = "{\"ok\":false,\"msg\":\"${msg.replace("\"", "'")}\"}"

    // ---------------- 基础 IO ----------------

    private fun send(out: OutputStream, status: String, mime: String, body: ByteArray) {
        val header = "HTTP/1.1 $status\r\nContent-Type: $mime\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray())
        out.write(body)
        out.flush()
    }

    private fun sendJson(out: OutputStream, json: String) =
        send(out, "200 OK", "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8))

    private fun sendText(out: OutputStream, status: String, text: String) =
        send(out, status, "text/plain; charset=utf-8", text.toByteArray(Charsets.UTF_8))

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        var b = input.read()
        if (b == -1) return null
        while (b != -1 && b != '\n'.code) {
            if (b != '\r'.code) sb.append(b.toChar())
            b = input.read()
        }
        return sb.toString()
    }

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isBlank()) return emptyMap()
        val map = mutableMapOf<String, String>()
        q.split("&").forEach { pair ->
            if (pair.isEmpty()) return@forEach
            val idx = pair.indexOf('=')
            val k = if (idx >= 0) pair.substring(0, idx) else pair
            val v = if (idx >= 0) pair.substring(idx + 1) else ""
            map[decode(k)] = decode(v)
        }
        return map
    }

    private fun decode(s: String): String = try {
        java.net.URLDecoder.decode(s, "UTF-8")
    } catch (_: Throwable) {
        s
    }
}
