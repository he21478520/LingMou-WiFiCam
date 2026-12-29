package com.lingmou.wificam

import android.content.Context
import android.provider.Settings
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 云端中继客户端（外网查看的关键）：
 *
 * 手机只主动【出站】连到自己的云服务器（默认 8.137.212.143:8088），注册成一台在线设备；
 * 外网浏览器/监看端访问 http://服务器/d/<deviceId>/... 时，中继把请求顺着这条长连接推进来，
 * 我们再把请求原样转给本机 127.0.0.1:8080 的 WebServer，响应原路返回。
 * 因此 MJPEG 实时流、REST 控制、文件下载全都是原样透传，不需要公网 IP、不需要路由器映射。
 */
object RemoteTunnel {

    @Volatile
    var connected = false
        private set

    @Volatile
    var lastError = ""
        private set

    @Volatile
    var lastEvent = "未启用"
        private set

    private var worker: Thread? = null
    private var keepAlive: Thread? = null
    private var sock: Socket? = null
    private var retry = 0

    /** 设备号：稳定、短、可读，例如 lingmou-8f3a2c */
    fun deviceId(ctx: Context): String {
        val cached = Prefs.str("cloudDeviceId", "")
        if (cached.isNotEmpty()) return cached
        val raw = runCatching {
            Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: ""
        }.getOrDefault("")
        val seed = if (raw.isEmpty()) System.currentTimeMillis().toString() else raw
        var h = 0
        for (c in seed) h = h * 31 + c.code
        val id = "lingmou-" + Integer.toHexString(h and 0xFFFFFF).padStart(6, '0')
        Prefs.putStr("cloudDeviceId", id)
        return id
    }

    /** 外网访问地址（可发给另一台手机/浏览器） */
    fun remoteUrl(ctx: Context): String {
        val pin = Prefs.pin
        val tail = if (pin.isEmpty()) "" else "?pin=$pin"
        return "http://${Prefs.cloudHost}:${Prefs.cloudPort}/d/${deviceId(ctx)}/$tail"
    }

    fun ensure(ctx: Context) {
        if (!Prefs.cloudOn) {
            lastEvent = "未启用"
            return
        }
        if (worker?.isAlive == true) return
        val t = Thread({ loop(ctx.applicationContext) }, "wificam-tunnel")
        t.isDaemon = true
        worker = t
        t.start()
    }

    fun restart(ctx: Context) {
        stop()
        ensure(ctx)
    }

    fun stop() {
        connected = false
        runCatching { sock?.close() }
        sock = null
        keepAlive?.interrupt()
        keepAlive = null
        worker?.interrupt()
        worker = null
        lastEvent = "已停止"
    }

    private fun loop(ctx: Context) {
        while (worker?.isAlive == true) {
            val host = Prefs.cloudHost
            val port = Prefs.cloudPort
            val token = Prefs.cloudToken
            val id = deviceId(ctx)
            if (host.isEmpty() || token.isEmpty()) {
                lastError = "服务器地址或令牌为空"
                lastEvent = "配置不完整"
                return
            }
            var s: Socket? = null
            try {
                lastEvent = "正在连接 $host:$port"
                s = Socket()
                s.connect(InetSocketAddress(host, port), 9000)
                s.tcpNoDelay = true
                s.soTimeout = 0
                sock = s
                val out = BufferedOutputStream(s.getOutputStream())
                out.write("REG $token $id\n".toByteArray())
                out.flush()
                connected = true
                retry = 0
                lastError = ""
                lastEvent = "已连上云端，外网可访问"
                EventBus.log("云端中继已连接：$host:$port ($id)")
                startKeepAlive(s)

                val input = BufferedInputStream(s.getInputStream())
                val line = StringBuilder()
                while (true) {
                    val b = input.read()
                    if (b < 0) break
                    if (b == 10) {
                        val text = line.toString().trim()
                        line.setLength(0)
                        if (text.isEmpty()) continue
                        if (text.startsWith("CONNECT ")) {
                            val sid = text.substringAfter("CONNECT ").trim()
                            Thread({ handleTunnel(ctx, sid) }, "wificam-tunnel-req").apply {
                                isDaemon = true
                                start()
                            }
                        }
                    } else if (b != 13) {
                        line.append(b.toChar())
                    }
                }
                lastEvent = "连接被服务器断开"
                EventBus.log("云端中继断开")
            } catch (t: Throwable) {
                lastError = t.message ?: "连接失败"
                lastEvent = "连接失败：" + lastError
                EventBus.log("云端中继异常：$lastError")
            } finally {
                connected = false
                runCatching { s?.close() }
                sock = null
            }
            if (worker?.isAlive != true) break
            retry = (retry + 1).coerceAtMost(6)
            val waitMs = (1000L shl (retry - 1)).coerceAtMost(15000L)
            lastEvent = "将在 ${waitMs / 1000} 秒后重连"
            runCatching { Thread.sleep(waitMs) }
        }
    }

    /** 心跳：让 NAT/运营商别把长连接掐掉 */
    private fun startKeepAlive(s: Socket) {
        keepAlive?.interrupt()
        val t = Thread({
            try {
                while (s.isConnected && !s.isClosed) {
                    Thread.sleep(25000)
                    val out = s.getOutputStream()
                    out.write("PING\n".toByteArray())
                    out.flush()
                }
            } catch (_: Throwable) {
            }
        }, "wificam-tunnel-ping")
        t.isDaemon = true
        keepAlive = t
        t.start()
    }

    /** 处理一个进来的 HTTP 请求：连回中继建数据通道，然后双向搬字节 */
    private fun handleTunnel(ctx: Context, sid: String) {
        if (sid.isEmpty()) return
        var data: Socket? = null
        var local: Socket? = null
        try {
            data = Socket()
            data.connect(InetSocketAddress(Prefs.cloudHost, Prefs.cloudPort), 9000)
            data.tcpNoDelay = true
            data.soTimeout = 0
            val dout = BufferedOutputStream(data.getOutputStream())
            dout.write("DATA $sid\n".toByteArray())
            dout.flush()

            local = Socket()
            local.connect(InetSocketAddress("127.0.0.1", Prefs.port), 3000)
            local.tcpNoDelay = true
            local.soTimeout = 60000

            val a = pump(data, local)
            a.start()
            pump(local, data).run()
            a.join(1500)
        } catch (t: Throwable) {
            EventBus.log("云端请求转发失败：${t.message}")
        } finally {
            runCatching { local?.close() }
            runCatching { data?.close() }
        }
    }

    private fun pump(src: Socket, dst: Socket): Thread {
        val t = Thread({
            val buf = ByteArray(32 * 1024)
            try {
                val ins: InputStream = BufferedInputStream(src.getInputStream(), 64 * 1024)
                val out = BufferedOutputStream(dst.getOutputStream(), 64 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    out.flush()
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { dst.close() }
                runCatching { src.close() }
            }
        }, "wificam-pump")
        t.isDaemon = true
        return t
    }
}
