package com.lingmou.wificam

import android.content.Context
import android.os.BatteryManager
import com.lingmou.wificam.plugins.PluginManager
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale

/**
 * 零依费的局域网 HTTP 服务（ServerSocket 手写，不引第三方库）：
 *  - /            网页控制台（assets/web/index.html）
 *  - /stream.mjpg MJPEG 实时流（多客户端共享同一份最新帧）
 *  - /snapshot.jpg 单帧快照
 *  - /api/...     远程控制 REST 接口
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
            ss.bind(InetSocketAddress(port), 32)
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
            val socket: Socket? = try {
                ss.accept()
            } catch (t: Throwable) {
                if (running) Thread.sleep(150)
                null
            }
            if (socket == null) continue
            Thread({ handle(socket) }, "wificam-conn").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handle(socket: Socket) {
        requestCount++
        try {
            socket.soTimeout = 15000
            socket.tcpNoDelay = true
            val head = readHead(socket.getInputStream()) ?: return
            val firstLine = head.lineSequence().firstOrNull() ?: return
            val parts = firstLine.split(' ')
            if (parts.size < 2) return
            val target = parts[1]
            val path = target.substringBefore('?')
            val query = parseQuery(target.substringAfter('?', ""))
            if (!authorized(query)) {
                sendText(socket, 403, "Access denied. 请在网址后加 ?pin=你的访问密码")
                return
            }
            route(socket, path, query)
        } catch (_: Throwable) {
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readHead(input: InputStream): String? {
        val buf = ByteArray(8192)
        var len = 0
        while (len < buf.size) {
            val b = input.read()
            if (b < 0) return if (len == 0) null else String(buf, 0, len, Charsets.UTF_8)
            buf[len++] = b.toByte()
            if (len >= 4 &&
                buf[len - 4] == 13.toByte() && buf[len - 3] == 10.toByte() &&
                buf[len - 2] == 13.toByte() && buf[len - 1] == 10.toByte()
            ) break
        }
        return String(buf, 0, len, Charsets.UTF_8)
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in raw.split('&')) {
            if (pair.isEmpty()) continue
            val key = decode(pair.substringBefore('='))
            val value = decode(pair.substringAfter('=', ""))
            if (key.isNotEmpty()) out[key] = value
        }
        return out
    }

    private fun decode(s: String): String = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    private fun authorized(query: Map<String, String>): Boolean {
        val pin = Prefs.pin
        return pin.isEmpty() || query["pin"] == pin
    }

    // ------------------------------------------------------------------ 路由

    private fun route(socket: Socket, path: String, q: Map<String, String>) {
        when (path) {
            "/", "/index.html" -> sendHtml(socket)

            "/stream.mjpg" -> {
                service.ensureCamera(3000)
                streamMjpeg(socket)
            }

            "/snapshot.jpg" -> {
                service.ensureCamera(3000)
                val jpeg = engine.latestJpeg
                if (jpeg == null) sendText(socket, 503, "画面还没准备好，请先开启推流")
                else sendJpeg(socket, jpeg)
            }

            "/api/status" -> sendJson(socket, statusJson())

            "/api/wake" -> {
                val ok = service.ensureCamera(3500)
                sendJson(socket, result(ok, if (ok) "摄像头已唤醒" else "唤醒失败，请检查相机"))
            }

            "/api/sleep" -> {
                service.stopStream()
                sendJson(socket, result(true, "摄像头已释放（省电），下次观看会自动唤醒"))
            }

            "/api/power" -> {
                val on = q["on"]?.let { it == "1" || it == "true" } ?: !Prefs.powerSave
                Prefs.powerSave = on
                q["idle"]?.toIntOrNull()?.let { Prefs.idleSec = it }
                val msg = if (on) "省电模式已开：无人观看 ${Prefs.idleSec}s 后自动关摄像头" else "省电模式已关：摄像头保持常开"
                sendJson(socket, result(true, msg))
            }

            "/api/cloud" -> {
                q["host"]?.takeIf { it.isNotBlank() }?.let { Prefs.cloudHost = it }
                q["port"]?.toIntOrNull()?.let { Prefs.cloudPort = it }
                q["token"]?.takeIf { it.isNotBlank() }?.let { Prefs.cloudToken = it }
                val on = q["on"]?.let { it == "1" || it == "true" } ?: Prefs.cloudOn
                Prefs.cloudOn = on
                if (on) RemoteTunnel.restart(context) else RemoteTunnel.stop()
                val url = RemoteTunnel.remoteUrl(context)
                val msg = if (on) "远端已开启：$url" else "远端已关闭"
                sendJson(socket, result(true, msg))
            }

            "/api/photo" -> {
                service.ensureCamera(3000)
                val f = service.capturePhoto(q["prefix"] ?: "WEB")
                val msg = if (f != null) "已保存 " + f.name else "拍摄失败，请检查相机"
                sendJson(socket, result(f != null, msg))
            }

            "/api/record/start" -> {
                val ok = service.startRecord()
                sendJson(socket, result(ok, if (ok) "开始录像" else "录像启动失败"))
            }

            "/api/record/stop" -> {
                val ok = service.stopRecord()
                sendJson(socket, result(ok, if (ok) "已保存录像" else "当前没有在录像"))
            }

            "/api/timer" -> {
                val interval = q["interval"]?.toIntOrNull() ?: 0
                val count = q["count"]?.toIntOrNull() ?: 0
                if (interval <= 0) {
                    service.setTimer(0, 0)
                    sendJson(socket, result(true, "定时拍照已停止"))
                } else {
                    service.setTimer(interval, count)
                    val tail = if (count > 0) "，共 " + count + " 张" else "，不限张数"
                    sendJson(socket, result(true, "定时拍照已开启：每 " + interval + " 秒一张" + tail))
                }
            }

            "/api/night" -> {
                val on = q["on"]?.let { it == "1" || it == "true" } ?: Prefs.nightOn
                val start = q["start"]?.toIntOrNull()
                val end = q["end"]?.toIntOrNull()
                val interval = q["interval"]?.toIntOrNull()
                val useLong = q["long"]?.let { it == "1" || it == "true" }
                val shot = q["shot"]?.toIntOrNull()
                shot?.let { Prefs.nightShotSec = it }
                service.setNightWatch(on, start, end, interval, useLong)
                val msg = if (on) {
                    "夜间巡检已开：" + Prefs.nightStartHour + "点 → 次日" + Prefs.nightEndHour +
                        "点，每 " + Prefs.nightIntervalSec + "s 一张" +
                        if (Prefs.nightUseLong) "（夜视长曝光 " + Prefs.nightShotSec + "s）" else ""
                } else "夜间巡检已关"
                sendJson(socket, result(true, msg))
            }

            "/api/nightshot" -> {
                val sec = (q["sec"]?.toIntOrNull() ?: Prefs.nightShotSec).let { if (it >= 30) 30 else 10 }
                Prefs.nightShotSec = sec
                service.touch()
                // 长曝光要等 10~30s，先回话再后台拍，避免网页端等到超时
                sendJson(socket, result(true, "夜视长曝光 ${sec}s 已开始，拍完会自动出现在「文件库 · 照片」"))
                Thread({
                    runCatching { service.nightShot(sec) }
                }, "nightshot-web").start()
            }

            "/api/torch" -> {
                val on = q["on"] == "1"
                val ok = engine.setTorch(on)
                val msg = if (!ok) "该镜头不支持补光灯" else if (on) "补光灯已开" else "补光灯已关"
                sendJson(socket, result(ok, msg))
            }

            "/api/switch" -> {
                val facing = engine.switchCamera()
                val name = if (facing == 1) "前置" else "后置"
                sendJson(socket, result(true, "已切换到" + name + "镜头"))
            }

            "/api/zoom" -> {
                val v = q["v"]?.toFloatOrNull() ?: 1f
                engine.setZoom(v)
                sendJson(socket, result(true, "变焦 " + String.format(Locale.US, "%.1f", v) + "x"))
            }

            "/api/exposure" -> {
                val v = q["v"]?.toIntOrNull() ?: 0
                engine.setExposure(v)
                sendJson(socket, result(true, "曝光补偿 " + v))
            }

            "/api/settings" -> {
                val fps = q["fps"]?.toIntOrNull() ?: Prefs.fps
                val quality = q["quality"]?.toIntOrNull() ?: Prefs.quality
                val size = q["size"]?.toIntOrNull() ?: Prefs.longSide
                val rotate = q["rotate"]?.toIntOrNull() ?: Prefs.rotate
                Prefs.fps = fps
                Prefs.quality = quality
                Prefs.longSide = size
                Prefs.rotate = rotate
                engine.applyStreamSettings(fps, quality, size, rotate)
                sendJson(
                    socket,
                    result(true, "画面参数已应用：" + fps + "fps / 画质" + quality + " / 长边" + size + " / 旋转" + rotate + "°")
                )
            }

            "/api/files" -> sendJson(socket, filesJson())

            "/api/file" -> {
                val f = service.resolveMedia(q["name"], q["type"])
                if (f == null) sendText(socket, 404, "文件不存在") else sendFile(socket, f)
            }

            "/api/delete" -> {
                val ok = service.deleteMedia(q["name"], q["type"])
                sendJson(socket, result(ok, if (ok) "已删除" else "删除失败"))
            }

            "/api/logs" -> sendJson(socket, logsJson())

            "/api/plugins" -> sendJson(socket, pluginsJson())

            "/api/plugin" -> {
                val ok = service.updatePlugin(q)
                sendJson(socket, result(ok, if (ok) "插件已更新" else "插件不存在"))
            }

            "/api/stream/start" -> {
                service.startStream()
                sendJson(socket, result(true, "已开始推流"))
            }

            "/api/stream/stop" -> {
                service.stopStream()
                sendJson(socket, result(true, "已停止推流"))
            }

            "/api/restart" -> {
                sendJson(socket, result(true, "服务正在重建，2 秒后请刷新页面"))
                Thread {
                    Thread.sleep(400)
                    runCatching { service.restartServer() }
                }.apply { isDaemon = true }.start()
            }

            else -> sendText(socket, 404, "404 Not Found: " + path)
        }
    }

    // ------------------------------------------------------------------ 实时流

    private fun streamMjpeg(socket: Socket) {
        val out = BufferedOutputStream(socket.getOutputStream(), 96 * 1024)
        val boundary = "--wificamframe"
        out.write(
            ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=wificamframe\r\n" +
                "Cache-Control: no-store, no-cache, must-revalidate\r\n" +
                "Pragma: no-cache\r\n" +
                "Connection: close\r\n\r\n").toByteArray()
        )
        out.flush()
        clientCount++
        var last = -1L
        try {
            while (running && !socket.isClosed) {
                service.touch()
                val jpeg = engine.latestJpeg
                val seq = engine.latestSeq
                if (jpeg != null && seq != last) {
                    last = seq
                    out.write((boundary + "\r\n" +
                        "Content-Type: image/jpeg\r\n" +
                        "Content-Length: " + jpeg.size + "\r\n\r\n").toByteArray())
                    out.write(jpeg)
                    out.write("\r\n".toByteArray())
                    out.flush()
                } else {
                    Thread.sleep(8)
                }
            }
        } catch (_: Throwable) {
        } finally {
            clientCount = (clientCount - 1).coerceAtLeast(0)
            runCatching { socket.close() }
        }
    }

    // ------------------------------------------------------------------ JSON

    private fun result(ok: Boolean, msg: String): String =
        "{\"ok\":" + ok + ",\"msg\":\"" + esc(msg) + "\"}"

    private fun statusJson(): String {
        val fs = engine.frameSize
        return "{" +
            "\"streaming\":" + engine.running + "," +
            "\"recording\":" + engine.recording + "," +
            "\"fps\":" + engine.encodedFps + "," +
            "\"width\":" + fs.width + "," +
            "\"height\":" + fs.height + "," +
            "\"clients\":" + clientCount + "," +
            "\"battery\":" + battery() + "," +
            "\"powered\":" + service.isCharging + "," +
            "\"url\":\"" + esc(service.url()) + "\"," +
            "\"port\":" + Prefs.port + "," +
            "\"pinRequired\":" + Prefs.pin.isNotEmpty() + "," +
            "\"timerInterval\":" + service.timerInterval + "," +
            "\"timerRemaining\":" + service.timerRemaining + "," +
            "\"zoom\":" + String.format(Locale.US, "%.2f", engine.zoomRatio()) + "," +
            "\"maxZoom\":" + String.format(Locale.US, "%.1f", engine.maxZoom()) + "," +
            "\"torch\":" + engine.torchOn + "," +
            "\"exposure\":" + engine.exposureIndex() + "," +
            "\"limitFps\":" + Prefs.fps + "," +
            "\"quality\":" + Prefs.quality + "," +
            "\"longSide\":" + Prefs.longSide + "," +
            "\"rotate\":" + Prefs.rotate + "," +
            "\"storagePhotosMb\":" + String.format(Locale.US, "%.1f", service.mediaSizeMb("photo")) + "," +
            "\"storageRecordsMb\":" + String.format(Locale.US, "%.1f", service.mediaSizeMb("record")) + "," +
            "\"powerSave\":" + Prefs.powerSave + "," +
            "\"idleSec\":" + Prefs.idleSec + "," +
            "\"deviceId\":\"" + esc(service.deviceId()) + "\"," +
            "\"cloud\":{" +
            "\"on\":" + Prefs.cloudOn + "," +
            "\"connected\":" + RemoteTunnel.connected + "," +
            "\"host\":\"" + esc(Prefs.cloudHost) + "\"," +
            "\"port\":" + Prefs.cloudPort + "," +
            "\"url\":\"" + esc(RemoteTunnel.remoteUrl(context)) + "\"," +
            "\"state\":\"" + esc(RemoteTunnel.lastEvent) + "\"," +
            "\"error\":\"" + esc(RemoteTunnel.lastError) + "\"" +
            "}," +
            "\"night\":{" +
            "\"on\":" + Prefs.nightOn + "," +
            "\"active\":" + service.nightActive() + "," +
            "\"start\":" + Prefs.nightStartHour + "," +
            "\"end\":" + Prefs.nightEndHour + "," +
            "\"interval\":" + Prefs.nightIntervalSec + "," +
            "\"useLong\":" + Prefs.nightUseLong + "," +
            "\"shotSec\":" + Prefs.nightShotSec + "," +
            "\"shots\":" + service.nightShots +
            "}," +
            "\"requests\":" + requestCount +
            "}"
    }

    private fun filesJson(): String {
        val sb = StringBuilder("[")
        var first = true
        val sources = listOf("photo" to service.photosDir(), "record" to service.recordsDir())
        for ((type, dir) in sources) {
            val files = runCatching {
                dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }
            }.getOrNull() ?: emptyList()
            for (f in files) {
                if (!first) sb.append(',')
                first = false
                sb.append("{\"name\":\"").append(esc(f.name)).append("\"")
                sb.append(",\"type\":\"").append(type).append("\"")
                sb.append(",\"mb\":").append(String.format(Locale.US, "%.2f", f.length() / 1048576.0))
                sb.append(",\"time\":").append(f.lastModified())
                sb.append("}")
            }
        }
        sb.append("]")
        return sb.toString()
    }

    private fun pluginsJson(): String {
        val sb = StringBuilder("[")
        PluginManager.all.forEachIndexed { i, p ->
            if (i > 0) sb.append(',')
            sb.append("{\"id\":\"").append(esc(p.id)).append("\"")
            sb.append(",\"name\":\"").append(esc(p.name)).append("\"")
            sb.append(",\"desc\":\"").append(esc(p.desc)).append("\"")
            sb.append(",\"enabled\":").append(PluginManager.isEnabled(p))
            sb.append(",\"params\":[")
            p.params.forEachIndexed { j, k ->
                if (j > 0) sb.append(',')
                sb.append("{\"key\":\"").append(esc(k.key)).append("\"")
                sb.append(",\"label\":\"").append(esc(k.label)).append("\"")
                sb.append(",\"value\":\"").append(esc(PluginManager.param(p, k.key))).append("\"}")
            }
            sb.append("]}")
        }
        sb.append("]")
        return sb.toString()
    }

    private fun logsJson(): String {
        val list = EventBus.dump()
        val sb = StringBuilder("[")
        list.forEachIndexed { i, line ->
            if (i > 0) sb.append(',')
            sb.append('"').append(esc(line)).append('"')
        }
        sb.append("]")
        return sb.toString()
    }

    private fun esc(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) sb.append(' ') else sb.append(c)
            }
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------ 响应

    private fun sendJson(socket: Socket, json: String) {
        val body = json.toByteArray(Charsets.UTF_8)
        val out = socket.getOutputStream()
        out.write(
            ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: " + body.size + "\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n").toByteArray()
        )
        out.write(body)
        out.flush()
    }

    private fun sendText(socket: Socket, code: Int, text: String) {
        val body = text.toByteArray(Charsets.UTF_8)
        val out = socket.getOutputStream()
        out.write(
            ("HTTP/1.1 " + code + " " + (if (code == 200) "OK" else "ERR") + "\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: " + body.size + "\r\n" +
                "Connection: close\r\n\r\n").toByteArray()
        )
        out.write(body)
        out.flush()
    }

    private fun sendHtml(socket: Socket) {
        val html = indexHtml ?: runCatching {
            context.assets.open("web/index.html").bufferedReader().use { it.readText() }
        }.getOrNull() ?: "<h3>assets/web/index.html 缺失</h3>"
        indexHtml = html
        val body = html.toByteArray(Charsets.UTF_8)
        val out = socket.getOutputStream()
        out.write(
            ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: " + body.size + "\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n").toByteArray()
        )
        out.write(body)
        out.flush()
    }

    private fun sendJpeg(socket: Socket, jpeg: ByteArray) {
        val out = BufferedOutputStream(socket.getOutputStream())
        out.write(
            ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: " + jpeg.size + "\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n").toByteArray()
        )
        out.write(jpeg)
        out.flush()
    }

    private fun sendFile(socket: Socket, file: File) {
        if (!file.exists() || !file.isFile) {
            sendText(socket, 404, "文件不存在")
            return
        }
        val mime = when (file.extension.lowercase(Locale.US)) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "mp4" -> "video/mp4"
            "3gp" -> "video/3gpp"
            else -> "application/octet-stream"
        }
        val total = file.length()
        val out = BufferedOutputStream(socket.getOutputStream(), 96 * 1024)
        out.write(
            ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: " + mime + "\r\n" +
                "Content-Length: " + total + "\r\n" +
                "Accept-Ranges: none\r\n" +
                "Connection: close\r\n\r\n").toByteArray()
        )
        runCatching {
            file.inputStream().use { ins ->
                val buf = ByteArray(96 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
        }
        out.flush()
    }

    private fun battery(): Int = runCatching {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }.getOrDefault(0)
}
