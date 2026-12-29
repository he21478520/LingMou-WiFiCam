package com.lingmou.wificam.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.AttributeSet
import android.view.SurfaceHolder
import android.view.SurfaceView
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * MJPEG 实时画面：连 /stream.mjpg，边收边解，直接画到 SurfaceView 上。
 * 断开后自动重连，并回调当前状态给界面。
 */
class MjpegView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : SurfaceView(context, attrs), SurfaceHolder.Callback {

    @Volatile
    var onFps: ((Int) -> Unit)? = null

    @Volatile
    var onState: ((String) -> Unit)? = null

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private var worker: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var streamUrl: String? = null

    @Volatile
    private var surfaceReady = false

    private var frames = 0
    private var fpsStamp = 0L

    init {
        holder.addCallback(this)
    }

    fun play(url: String) {
        stop()
        streamUrl = url
        running = true
        worker = Thread({ loop() }, "mjpeg-view").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        runCatching { worker?.interrupt() }
        worker = null
    }

    val isPlaying: Boolean get() = running

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceReady = true
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
    }

    private fun loop() {
        var lastNote = ""
        while (running) {
            val url = streamUrl ?: return
            var conn: HttpURLConnection? = null
            try {
                note("连接中…")
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 8000
                    useCaches = false
                    setRequestProperty("Connection", "close")
                }
                val code = conn.responseCode
                if (code != HttpURLConnection.HTTP_OK) {
                    note("HTTP $code")
                    Thread.sleep(1500)
                    continue
                }
                note("")
                val input = BufferedInputStream(conn.inputStream, 128 * 1024)
                while (running) {
                    val jpeg = readFrame(input) ?: break
                    val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: continue
                    drawFrame(bmp)
                    runCatching { bmp.recycle() }
                }
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                if (msg == lastNote) note("重连中…") else note("重连中：$msg")
                lastNote = msg
                runCatching { Thread.sleep(1000) }
            } finally {
                runCatching { conn?.disconnect() }
            }
        }
    }

    /** 从 multipart 流里取出下一张 JPEG（依 Content-Length 精确读取，不会错位） */
    private fun readFrame(input: InputStream): ByteArray? {
        var length = -1
        var guard = 0
        while (guard++ < 48) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) break
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                length = line.substringAfter(':').trim().toIntOrNull() ?: -1
            }
        }
        if (length <= 0 || length > 8 * 1024 * 1024) return null
        val buf = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(buf, read, length - read)
            if (n < 0) return null
            read += n
        }
        return buf
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == 10) return sb.toString().removeSuffix("\r")
            if (b != 13) sb.append(b.toChar())
            if (sb.length > 4096) return sb.toString()
        }
    }

    private fun drawFrame(bmp: Bitmap) {
        if (!surfaceReady || !running) return
        val holder = this.holder
        var canvas: Canvas? = null
        try {
            canvas = holder.lockCanvas() ?: return
            val vw = canvas.width
            val vh = canvas.height
            canvas.drawColor(Color.BLACK)
            if (vw > 0 && vh > 0) {
                val scale = minOf(vw.toFloat() / bmp.width, vh.toFloat() / bmp.height)
                val dw = (bmp.width * scale).toInt().coerceAtLeast(1)
                val dh = (bmp.height * scale).toInt().coerceAtLeast(1)
                val left = (vw - dw) / 2
                val top = (vh - dh) / 2
                canvas.drawBitmap(bmp, null, Rect(left, top, left + dw, top + dh), paint)
            }
            countFps()
        } catch (_: Throwable) {
        } finally {
            val c = canvas
            if (c != null) runCatching { holder.unlockCanvasAndPost(c) }
        }
    }

    private fun countFps() {
        frames++
        val now = System.currentTimeMillis()
        if (fpsStamp == 0L) fpsStamp = now
        if (now - fpsStamp >= 1000) {
            val fps = (frames * 1000 / (now - fpsStamp)).toInt()
            frames = 0
            fpsStamp = now
            post { onFps?.invoke(fps) }
        }
    }

    private fun note(s: String) {
        post { onState?.invoke(s) }
    }
}
