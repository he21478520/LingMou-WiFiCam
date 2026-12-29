package com.lingmou.wificam

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.InputType
import android.view.LayoutInflater
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.lingmou.wificam.plugins.PluginManager
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var service: StreamService? = null
    private var bound = false
    private lateinit var previewView: PreviewView
    private lateinit var tvDot: TextView
    private lateinit var tvLive: TextView
    private lateinit var tvStats: TextView
    private lateinit var tvUrl: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnPush: MaterialButton
    private lateinit var btnRecord: MaterialButton
    private lateinit var seekFps: SeekBar
    private lateinit var seekQuality: SeekBar
    private lateinit var tvFps: TextView
    private lateinit var tvQuality: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var logListener: ((String) -> Unit)? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val cameraOk = result[Manifest.permission.CAMERA] ?: hasPermission(Manifest.permission.CAMERA)
            if (cameraOk) {
                StreamService.start(this)
                bindServiceNow()
            } else {
                toast("需要相机权限才能工作")
            }
        }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = binder as? StreamService.LocalBinder ?: return
            service = local.service
            bound = true
            local.service.engine.setPreviewSurface(previewView.surfaceProvider)
            refreshAll()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            service = null
            refreshAll()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        PluginManager.bootstrap(this)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.preview)
        tvDot = findViewById(R.id.tvDot)
        tvLive = findViewById(R.id.tvLive)
        tvStats = findViewById(R.id.tvStats)
        tvUrl = findViewById(R.id.tvUrl)
        tvLog = findViewById(R.id.tvLog)
        btnPush = findViewById(R.id.btnPush)
        btnRecord = findViewById(R.id.btnRecord)
        seekFps = findViewById(R.id.seekFps)
        seekQuality = findViewById(R.id.seekQuality)
        tvFps = findViewById(R.id.tvFps)
        tvQuality = findViewById(R.id.tvQuality)

        setupSettings()
        setupButtons()
        renderPlugins()

        val listener: (String) -> Unit = { line ->
            runOnUiThread { tvLog.text = EventBus.dump().take(8).joinToString("\n") }
        }
        logListener = listener
        EventBus.addListener(listener)
        tvLog.text = EventBus.dump().take(8).joinToString("\n").ifBlank { "事件日志" }

        ensurePermissionsAndStart()
        handler.post(statusTick)
    }

    override fun onStart() {
        super.onStart()
        bindServiceNow()
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(statusTick)
        if (bound) {
            runCatching { unbindService(connection) }
            bound = false
        }
    }

    override fun onRestart() {
        super.onRestart()
        handler.post(statusTick)
    }

    override fun onDestroy() {
        logListener?.let { EventBus.removeListener(it) }
        service?.engine?.setPreviewSurface(null)
        super.onDestroy()
    }

    private fun bindServiceNow() {
        if (bound) return
        val i = Intent(this, StreamService::class.java)
        runCatching { bindService(i, connection, Context.BIND_AUTO_CREATE) }
    }

    private fun hasPermission(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun ensurePermissionsAndStart() {
        val need = mutableListOf(Manifest.permission.CAMERA)
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && !hasPermission(Manifest.permission.POST_NOTIFICATIONS)) {
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (need.any { !hasPermission(it) }) {
            permissionLauncher.launch(need.toTypedArray())
        } else {
            StreamService.start(this)
            bindServiceNow()
        }
    }

    // ---------------- 状态刷新 ----------------

    private val statusTick = object : Runnable {
        override fun run() {
            refreshAll()
            handler.postDelayed(this, 1000)
        }
    }

    private fun refreshAll() {
        val svc = service
        if (svc == null) {
            tvDot.text = "● 服务未连接"
            tvLive.text = "IDLE"
            tvStats.text = "正在连接服务…"
            btnPush.text = "启动服务"
        } else {
            val running = svc.streaming
            tvDot.text = if (running) "● 在线" else "● 待启动"
            tvDot.setTextColor(ContextCompat.getColor(this, if (running) R.color.ok else R.color.text_dim))
            tvLive.text = if (running) "LIVE" else "IDLE"
            tvLive.setTextColor(ContextCompat.getColor(this, if (running) R.color.ok else R.color.text_dim))
            val eng = svc.engine
            tvStats.text = String.format(
                Locale.US,
                "%s · %dx%d · %dfps(上限%d) · 画质%d · 观看%d · 请求%d",
                if (running) "推流中" else "未推流",
                eng.frameSize.width, eng.frameSize.height,
                eng.encodedFps, Prefs.fps, Prefs.quality,
                svc.clientCount, svc.requestCount
            )
            tvUrl.text = svc.url()
            btnPush.text = if (running) "停止画面" else "启动服务"
            btnRecord.text = if (eng.recording) "停止录像" else "录像"
            val remote = findViewById<TextView>(R.id.tvRemoteUrl)
            remote.text = when {
                !Prefs.cloudOn -> "云端远程：未开启"
                RemoteTunnel.connected -> "云端远程：" + RemoteTunnel.remoteUrl(this)
                else -> "云端远程：连接中（" + RemoteTunnel.lastEvent + "）"
            }
            val nightHint = findViewById<TextView>(R.id.tvNightHint)
            nightHint.text = when {
                !Prefs.nightOn -> "夜拍期间请把手机固定住（三脚架/支架），手抖会糊"
                svc.nightActive() -> "夜间巡检进行中：每 ${Prefs.nightIntervalSec}s 一张 · 本次已拍 ${svc.nightShots} 张"
                else -> "夜间巡检已开，当前不在时间段（${Prefs.nightStartHour}:00 → 次日 ${Prefs.nightEndHour}:00）"
            }
        }
    }

    // ---------------- 设置 ----------------

    private fun setupSettings() {
        val sp = findViewById<android.widget.Spinner>(R.id.spResolution)
        val labels = resources.getStringArray(R.array.resolution_labels)
        val values = resources.getStringArray(R.array.resolution_values)
        val adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        sp.adapter = adapter
        val idx = values.indexOfFirst { it == Prefs.longSide.toString() }.let { if (it < 0) 0 else it }
        sp.setSelection(idx)
        sp.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                Prefs.longSide = values[position].toIntOrNull() ?: 1920
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        seekFps.max = 25
        seekFps.progress = (Prefs.fps - 5).coerceIn(0, 25)
        tvFps.text = "帧率上限：${Prefs.fps} fps"
        seekFps.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val v = progress + 5
                tvFps.text = "帧率上限：$v fps"
                Prefs.fps = v
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                service?.engine?.setFrameRate(Prefs.fps)
            }
        })

        seekQuality.max = 55
        seekQuality.progress = (Prefs.quality - 40).coerceIn(0, 55)
        tvQuality.text = "JPEG 画质：${Prefs.quality}"
        seekQuality.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val v = progress + 40
                tvQuality.text = "JPEG 画质：$v"
                Prefs.quality = v
                service?.engine?.jpegQuality = v
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        val etPort = findViewById<EditText>(R.id.etPort)
        val etPin = findViewById<EditText>(R.id.etPin)
        etPort.setText(Prefs.port.toString())
        etPin.setText(Prefs.pin)

        val swAudio = findViewById<MaterialSwitch>(R.id.swAudio)
        swAudio.isChecked = Prefs.recordAudio
        swAudio.setOnCheckedChangeListener { _, v -> Prefs.recordAudio = v }

        val swAuto = findViewById<MaterialSwitch>(R.id.swAutoStart)
        swAuto.isChecked = Prefs.autoStart
        swAuto.setOnCheckedChangeListener { _, v -> Prefs.autoStart = v }

        findViewById<MaterialButton>(R.id.btnSave).setOnClickListener {
            Prefs.port = etPort.text.toString().toIntOrNull()?.coerceIn(1024, 65535) ?: 8080
            Prefs.pin = etPin.text.toString()
            service?.restartServer()
            refreshAll()
            toast("设置已保存，服务已重启")
        }

        // ---------------- 夜间定时拍照 / 夜视长曝光 ----------------
        val swNight = findViewById<MaterialSwitch>(R.id.swNightWatch)
        val swNightLong = findViewById<MaterialSwitch>(R.id.swNightLong)
        val etNStart = findViewById<EditText>(R.id.etNightStart)
        val etNEnd = findViewById<EditText>(R.id.etNightEnd)
        val etNSec = findViewById<EditText>(R.id.etNightSec)
        swNight.isChecked = Prefs.nightOn
        swNightLong.isChecked = Prefs.nightUseLong
        etNStart.setText(Prefs.nightStartHour.toString())
        etNEnd.setText(Prefs.nightEndHour.toString())
        etNSec.setText(Prefs.nightIntervalSec.toString())

        fun applyNight() {
            val start = etNStart.text.toString().toIntOrNull()?.coerceIn(0, 23) ?: Prefs.nightStartHour
            val end = etNEnd.text.toString().toIntOrNull()?.coerceIn(0, 23) ?: Prefs.nightEndHour
            val sec = etNSec.text.toString().toIntOrNull()?.coerceIn(10, 3600) ?: Prefs.nightIntervalSec
            etNStart.setText(start.toString())
            etNEnd.setText(end.toString())
            etNSec.setText(sec.toString())
            service?.setNightWatch(swNight.isChecked, start, end, sec, swNightLong.isChecked)
        }

        swNight.setOnCheckedChangeListener { _, v ->
            applyNight()
            toast(if (v) "夜间定时拍照已开：没人看时自动巡检" else "夜间定时拍照已关")
        }
        swNightLong.setOnCheckedChangeListener { _, v ->
            Prefs.nightUseLong = v
            toast(if (v) "夜拍改用长曝光：${Prefs.nightShotSec} 秒一张" else "夜拍改回普通快拍")
        }
        listOf(etNStart, etNEnd, etNSec).forEach { et ->
            et.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) applyNight() }
        }

        fun doNightShot(sec: Int) {
            val svc = service
            if (svc == null) {
                toast("服务未就绪")
                return
            }
            Prefs.nightShotSec = sec
            toast("夜视长曝光 ${sec}s 开始，请保持手机不动…")
            Thread({
                val r = runCatching { svc.nightShot(sec) }.getOrNull()
                runOnUiThread {
                    when {
                        r == null -> toast("夜拍失败")
                        r.first -> toast("夜拍完成：${r.second}")
                        else -> toast("夜拍失败：${r.second}")
                    }
                    refreshAll()
                }
            }, "nightshot-ui").start()
        }

        findViewById<MaterialButton>(R.id.btnNight10).setOnClickListener { doNightShot(10) }
        findViewById<MaterialButton>(R.id.btnNight30).setOnClickListener { doNightShot(30) }

        // ---------------- 省电 / 云端 / 升级 ----------------
        val swPower = findViewById<MaterialSwitch>(R.id.swPowerSave)
        val etIdle = findViewById<EditText>(R.id.etIdleSec)
        swPower.isChecked = Prefs.powerSave
        etIdle.setText(Prefs.idleSec.toString())
        swPower.setOnCheckedChangeListener { _, v ->
            Prefs.powerSave = v
            toast(if (v) "省电模式已开：没人看会自动关摄像头" else "省电模式已关：摄像头保持常开")
        }
        etIdle.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                Prefs.idleSec = etIdle.text.toString().toIntOrNull() ?: 20
                etIdle.setText(Prefs.idleSec.toString())
            }
        }

        val swCloud = findViewById<MaterialSwitch>(R.id.swCloud)
        val etHost = findViewById<EditText>(R.id.etCloudHost)
        val etCPort = findViewById<EditText>(R.id.etCloudPort)
        val etCToken = findViewById<EditText>(R.id.etCloudToken)
        etHost.setText(Prefs.cloudHost)
        etCPort.setText(Prefs.cloudPort.toString())
        swCloud.isChecked = Prefs.cloudOn

        fun applyCloud() {
            Prefs.cloudHost = etHost.text.toString().ifBlank { Prefs.cloudHost }
            Prefs.cloudPort = etCPort.text.toString().toIntOrNull() ?: Prefs.cloudPort
            val t = etCToken.text.toString().trim()
            if (t.isNotEmpty()) Prefs.cloudToken = t
            etCToken.setText("")
            if (Prefs.cloudOn) RemoteTunnel.restart(this) else RemoteTunnel.stop()
            refreshAll()
        }

        swCloud.setOnCheckedChangeListener { _, v ->
            Prefs.cloudOn = v
            applyCloud()
            toast(if (v) "正在连接云端…" else "云端远程已关闭")
        }
        findViewById<MaterialButton>(R.id.btnCloudCopy).setOnClickListener {
            val url = RemoteTunnel.remoteUrl(this)
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("remote", url))
            toast("远程地址已复制：$url")
        }
        findViewById<MaterialButton>(R.id.btnUpgrade).setOnClickListener {
            Updater.checkAndUpgrade(this) { msg -> toast(msg) }
        }
        findViewById<TextView>(R.id.tvVersion).text =
            "当前版本 v" + Updater.currentVersionName(this) + " · 云端地址需在服务器放行端口后可用"
    }

    // ---------------- 按钮 ----------------

    private fun setupButtons() {
        btnPush.setOnClickListener {
            val svc = service
            if (svc == null) {
                StreamService.start(this)
                bindServiceNow()
                toast("服务启动中…")
                return@setOnClickListener
            }
            if (svc.streaming) svc.stopStream() else svc.startStream()
            handler.postDelayed({ refreshAll() }, 600)
        }

        findViewById<MaterialButton>(R.id.btnPhoto).setOnClickListener {
            val f = service?.capturePhoto("IMG")
            toast(if (f != null) "已拍照：${f.name}" else "拍照失败，画面还没准备好")
        }

        btnRecord.setOnClickListener {
            val svc = service ?: return@setOnClickListener toast("服务未就绪")
            if (svc.engine.recording) {
                svc.stopRecord()
                toast("已停止录像")
            } else {
                val ok = svc.startRecord()
                toast(if (ok) "开始录像" else "录像启动失败（该设备可能不支持推流+录像并行）")
            }
            handler.postDelayed({ refreshAll() }, 400)
        }

        findViewById<MaterialButton>(R.id.btnTimer).setOnClickListener { showTimerDialog() }

        findViewById<MaterialButton>(R.id.btnTorch).setOnClickListener {
            val eng = service?.engine ?: return@setOnClickListener toast("服务未就绪")
            val on = !eng.torchOn
            val ok = eng.setTorch(on)
            toast(if (ok) (if (on) "补光灯已打开" else "补光灯已关闭") else "该设备没有补光灯")
        }

        findViewById<MaterialButton>(R.id.btnSwitch).setOnClickListener {
            service?.engine?.switchCamera()
        }

        findViewById<MaterialButton>(R.id.btnCopy).setOnClickListener {
            val url = service?.url() ?: tvUrl.text.toString()
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("url", url))
            toast("地址已复制")
        }

        findViewById<MaterialButton>(R.id.btnOpen).setOnClickListener {
            val url = service?.url() ?: return@setOnClickListener
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        }
    }

    private fun showTimerDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }
        val etInterval = EditText(this).apply {
            hint = "间隔秒数（例如 10）"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("10")
        }
        val etCount = EditText(this).apply {
            hint = "拍几张（0 = 不限）"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("0")
        }
        box.addView(etInterval)
        box.addView(etCount)
        AlertDialog.Builder(this)
            .setTitle("定时拍照")
            .setView(box)
            .setPositiveButton("开始") { _, _ ->
                val interval = etInterval.text.toString().toIntOrNull() ?: 10
                val count = etCount.text.toString().toIntOrNull() ?: 0
                service?.setTimer(interval, count)
                toast("定时拍照已设置：每 ${interval}s 一张")
            }
            .setNeutralButton("停止") { _, _ ->
                service?.setTimer(0, 0)
                toast("定时拍照已停止")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 插件 ----------------

    private fun renderPlugins() {
        val container = findViewById<LinearLayout>(R.id.pluginContainer)
        container.removeAllViews()
        val inflater = LayoutInflater.from(this)
        PluginManager.all.forEach { plugin ->
            val row = inflater.inflate(R.layout.item_plugin, container, false)
            row.findViewById<TextView>(R.id.tvPluginName).text = plugin.name
            row.findViewById<TextView>(R.id.tvPluginDesc).text = plugin.desc
            val sw = row.findViewById<MaterialSwitch>(R.id.swPlugin)
            sw.isChecked = PluginManager.isEnabled(plugin)
            sw.setOnCheckedChangeListener { _, checked ->
                PluginManager.setEnabled(plugin, checked)
                if (checked && isServiceReady()) {
                    runCatching { plugin.onStarted(PluginManager.ctx) }
                }
            }
            row.setOnClickListener { showPluginParams(plugin) }
            container.addView(row)
        }
    }

    private fun isServiceReady() = service != null

    private fun showPluginParams(plugin: com.lingmou.wificam.plugins.CameraPlugin) {
        if (plugin.params.isEmpty()) {
            toast("该插件没有可调参数")
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }
        val edits = mutableMapOf<String, EditText>()
        plugin.params.forEach { p ->
            val label = TextView(this).apply {
                text = p.label
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_dim))
                textSize = 12f
                setPadding(0, 16, 0, 2)
            }
            val et = EditText(this).apply {
                setText(PluginManager.param(plugin, p.key))
                inputType = if (p.numeric) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT
            }
            edits[p.key] = et
            box.addView(label)
            box.addView(et)
        }
        AlertDialog.Builder(this)
            .setTitle(plugin.name)
            .setView(androidx.core.widget.NestedScrollView(this).apply { addView(box) })
            .setPositiveButton("保存") { _, _ ->
                edits.forEach { (k, v) -> PluginManager.setParam(plugin, k, v.text.toString()) }
                toast("已保存")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
