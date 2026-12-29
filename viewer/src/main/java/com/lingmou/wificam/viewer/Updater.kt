package com.lingmou.wificam.viewer

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** 监看端一键升级：读云端 /raw/viewer.json，比版本高就下载安装 */
object Updater {

    private fun sp(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences("viewer", Context.MODE_PRIVATE)

    fun currentVersionCode(ctx: Context): Int = runCatching {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode
    }.getOrDefault(1)

    fun currentVersionName(ctx: Context): String = runCatching {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"
    }.getOrDefault("?")

    fun checkAndUpgrade(ctx: Context, onMsg: (String) -> Unit) {
        val app = ctx.applicationContext
        val ui = Handler(Looper.getMainLooper())
        val url = sp(app).getString("updateUrl", "http://8.137.212.143:8088/raw/viewer.json") ?: ""
        Thread({
            fun say(m: String) = ui.post { onMsg(m) }
            try {
                say("正在检查更新…")
                val body = httpText(url)
                if (body == null) {
                    say("检查失败：连不上升级服务器")
                    return@Thread
                }
                val js = JSONObject(body)
                val newCode = js.optInt("versionCode", 0)
                val newName = js.optString("versionName", "")
                val apkUrl = js.optString("url", "")
                val cur = currentVersionCode(app)
                if (newCode <= cur) {
                    say("已是最新版本 v" + currentVersionName(app))
                    return@Thread
                }
                if (apkUrl.isEmpty()) {
                    say("升级包地址为空")
                    return@Thread
                }
                say("发现 v$newName，下载中…")
                val file = download(app, apkUrl) { p -> say("下载中… $p%") } ?: run {
                    say("下载失败")
                    return@Thread
                }
                ui.post { install(app, file) }
            } catch (t: Throwable) {
                say("升级失败：" + (t.message ?: "未知错误"))
            }
        }, "viewer-ota").apply { isDaemon = true }.start()
    }

    private fun httpText(url: String): String? {
        var c: HttpURLConnection? = null
        return try {
            c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                useCaches = false
                setRequestProperty("Connection", "close")
            }
            if (c.responseCode != 200) null else c.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { c?.disconnect() }
        }
    }

    private fun download(ctx: Context, url: String, onProgress: (Int) -> Unit): File? {
        var c: HttpURLConnection? = null
        return try {
            c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 20000
                useCaches = false
            }
            if (c.responseCode != 200) return null
            val total = c.contentLength.toLong()
            val dir = File(ctx.cacheDir, "ota").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val out = File(dir, "update.apk")
            var read = 0L
            var last = -1
            c.inputStream.use { ins ->
                out.outputStream().use { os ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        os.write(buf, 0, n)
                        read += n
                        if (total > 0) {
                            val pct = (read * 100 / total).toInt()
                            if (pct != last) {
                                last = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
            if (out.length() < 100 * 1024) null else out
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { c?.disconnect() }
        }
    }

    private fun install(ctx: Context, apk: File) {
        runCatching {
            val uri: Uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", apk)
            val i = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startActivity(i)
        }
    }
}
