package com.lingmou.wificam.viewer

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.net.URLEncoder

/**
 * 监看端主界面：填 IP（或自动搜索）→ 原生播放 MJPEG → 直接按按钮远程拍照/录像。
 */
class ViewerActivity : AppCompatActivity() {

    private lateinit var edIp: EditText
    private lateinit var edPort: EditText
    private lateinit var edPin: EditText
    private lateinit var video: MjpegView
    private lateinit var tvState: TextView
    private lateinit var tvConn: TextView
    private lateinit var tvFps: TextView
    private lateinit var tvClients: TextView

    private val sp by lazy { getSharedPreferences("viewer", MODE_PRIVATE) }
    private val ui = Handler(Looper.getMainLooper())

    private var base = ""
    private var pin = ""
    private var last: JSONObject? = null
    private var fullscreen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_viewer)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        edIp = findViewById(R.id.edIp)
        edPort = findViewById(R.id.edPort)
        edPin = findViewById(R.id.edPin)
        video = findViewById(R.id.video)
        tvState = findViewById(R.id.tvState)
        tvConn = findViewById(R.id.tvConn)
        tvFps = findViewById(R.id.tvFps)
        tvClients = findViewById(R.id.tvClients)

        edIp.setText(sp.getString("host", ""))
        edPort.setText(sp.getString("port", "8080"))
        edPin.setText(sp.getString("pin", ""))

        video.onState = { s -> tvState.text = s; tvState.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE }
        video.onFps = { f -> tvFps.text = "$f fps" }

        findViewById<Button>(R.id.btnConnect).setOnClickListener { connect() }
        findViewById<Button>(R.id.btnScan).setOnClickListener { scan() }
        findViewById<Button>(R.id.btnPhoto).setOnClickListener { api("/api/photo") }
        findViewById<Button>(R.id.btnRec).setOnClickListener {
            val rec = last?.optBoolean("recording") == true
            api(if (rec) "/api/record/stop" else "/api/record/start")
        }
        findViewById<Button>(R.id.btnTorch).setOnClickListener {
            val on = if (last?.optBoolean("torch") == true) "0" else "1"
            api("/api/torch", mapOf("on" to on))
        }
        findViewById<Button>(R.id.btnSwitch).setOnClickListener { api("/api/switch") }
        findViewById<Button>(R.id.btnTimer).setOnClickListener {
            val running = (last?.optInt("timerInterval") ?: 0) > 0
            if (running) api("/api/timer", mapOf("interval" to "0"))
            else api("/api/timer", mapOf("interval" to "10", "count" to "0"))
        }
        findViewById<Button>(R.id.btnFull).setOnClickListener { toggleFullscreen() }
        findViewById<Button>(R.id.btnConsole).setOnClickListener { openConsole() }
    }

    override fun onResume() {
        super.onResume()
        ui.removeCallbacks(poll)
        ui.post(poll)
        if (base.isNotEmpty()) playStream()
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(poll)
        video.stop()
    }

    private val poll = object : Runnable {
        override fun run() {
            if (base.isNotEmpty()) {
                Net.get(base, "/api/status", pin = pin, timeout = 2500) { body ->
                    ui.post { applyStatus(body) }
                }
            }
            ui.postDelayed(this, 1500)
        }
    }

    private fun applyStatus(body: String?) {
        val js = runCatching { JSONObject(body ?: "") }.getOrNull()
        if (js == null) {
            tvConn.text = "离线"
            tvClients.text = "-"
            return
        }
        last = js
        tvConn.text = if (js.optBoolean("streaming")) "在线" else "未推流"
        tvClients.text = "观看 " + js.optInt("clients")
    }

    private fun playStream() {
        tvState.visibility = View.VISIBLE
        tvState.text = "连接中…"
        val suffix = if (pin.isEmpty()) "" else "?pin=" + URLEncoder.encode(pin, "UTF-8")
        video.play(base + "/stream.mjpg" + suffix)
    }

    private fun connect() {
        val rawHost = edIp.text.toString().trim()
            .removePrefix("http://").removePrefix("https://").trimEnd('/')
        if (rawHost.isEmpty()) {
            toast("先填摄像头手机上显示的 IP")
            return
        }
        val host = if (rawHost.contains(':')) rawHost.substringBefore(':') else rawHost
        var port = edPort.text.toString().trim()
        if (port.isEmpty()) port = if (rawHost.contains(':')) rawHost.substringAfter(':') else "8080"
        pin = edPin.text.toString().trim()
        base = "http://$host:$port"

        sp.edit().putString("host", host).putString("port", port).putString("pin", pin).apply()
        hideKeyboard()
        playStream()
        ui.removeCallbacks(poll)
        ui.post(poll)
        toast("正在连接 $base")
    }

    private fun api(path: String, params: Map<String, String> = emptyMap()) {
        if (base.isEmpty()) {
            toast("还没连接，请先填 IP 或搜索设备")
            return
        }
        Net.get(base, path, params, pin, 5000) { body ->
            val msg = runCatching { JSONObject(body ?: "").optString("msg") }.getOrNull()
            ui.post { toast(msg?.takeIf { it.isNotEmpty() } ?: "指令发送失败") }
        }
    }

    private fun scan() {
        val prefix = Lan.localPrefix(this)
        if (prefix == null) {
            toast("请先把手机连上 WiFi")
            return
        }
        toast("正在扫描 $prefix.1~254 …")
        Lan.scan(this) { found ->
            ui.post {
                if (found.isEmpty()) {
                    toast("没搜到设备，可手动输入 IP")
                    return@post
                }
                val items = found.map { it.removePrefix("http://") }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("发现 " + found.size + " 台摄像头")
                    .setItems(items) { _, which ->
                        edIp.setText(items[which].substringBefore(':'))
                        edPort.setText(items[which].substringAfter(':'))
                        connect()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }

    private fun openConsole() {
        if (base.isEmpty()) {
            toast("还没连接")
            return
        }
        val p = if (pin.isEmpty()) "" else "?pin=" + URLEncoder.encode(pin, "UTF-8")
        startActivity(Intent(this, WebConsoleActivity::class.java).putExtra("url", base + "/" + p))
    }

    private fun toggleFullscreen() {
        fullscreen = !fullscreen
        val ctrl = WindowInsetsControllerCompat(window, window.decorView)
        if (fullscreen) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            WindowCompat.setDecorFitsSystemWindows(window, true)
            ctrl.show(WindowInsetsCompat.Type.systemBars())
        }
        findViewById<Button>(R.id.btnFull).text = if (fullscreen) "退出全屏" else "全屏"
    }

    private fun hideKeyboard() {
        runCatching {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.hideSoftInputFromWindow(edIp.windowToken, 0)
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        super.onDestroy()
        ui.removeCallbacksAndMessages(null)
        video.stop()
    }
}
