package com.lingmou.wificam

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.lingmou.wificam.plugins.PluginContext
import com.lingmou.wificam.plugins.PluginManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

/**
 * 前台服务：持有摄像头、HTTP 服务、定时任务，息屏/后台也能持续对外提供画面。
 */
class StreamService : Service() {

    companion object {
        const val ACTION_START = "com.lingmou.wificam.action.START"
        const val ACTION_STOP = "com.lingmou.wificam.action.STOP"
        const val ACTION_PHOTO = "com.lingmou.wificam.action.PHOTO"
        const val ACTION_RECORD = "com.lingmou.wificam.action.RECORD"
        private const val CHANNEL_ID = "wificam_service"
        private const val NOTIFY_ID = 1001

        fun start(ctx: Context) {
            val i = Intent(ctx, StreamService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun stop(ctx: Context) {
            val i = Intent(ctx, StreamService::class.java).setAction(ACTION_STOP)
            runCatching { ctx.startService(i) }
        }
    }

    inner class LocalBinder : Binder() {
        val service: StreamService get() = this@StreamService
    }

    private val binder = LocalBinder()
    private lateinit var owner: AppLifecycleOwner
    lateinit var engine: CameraEngine
        private set
    private var server: WebServer? = null
    private var scope: CoroutineScope? = null
    private var timerJob: Job? = null

    @Volatile
    var timerInterval = 0
        private set

    @Volatile
    var timerRemaining = 0
        private set

    val streaming: Boolean get() = engine.running

    val clientCount: Int get() = server?.clientCount ?: 0
    val requestCount: Long get() = server?.requestCount ?: 0L

    private val isChargingFlag: Boolean
        get() = runCatching {
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        }.getOrDefault(false)

    val isCharging: Boolean get() = isChargingFlag

    fun photosDir(): File = File(getExternalFilesDir(null) ?: filesDir, "photos")

    fun recordsDir(): File = File(getExternalFilesDir(null) ?: filesDir, "records")

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        PluginManager.bootstrap(this)
        owner = AppLifecycleOwner()
        engine = CameraEngine(this, owner)
        engine.photosDir = photosDir()
        engine.recordsDir = recordsDir()
        photosDir().mkdirs()
        recordsDir().mkdirs()

        val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = s

        PluginManager.attach(
            PluginContext(this, photosDir(), recordsDir(), s) { prefix -> capturePhoto(prefix) }
        )

        engine.onFrame = { frame ->
            PluginManager.enabled().forEach { p ->
                runCatching { p.onFrame(PluginManager.ctx, frame) }
            }
        }
        engine.onPhotoSaved = { file ->
            PluginManager.enabled().forEach { p ->
                runCatching { p.onPhoto(PluginManager.ctx, file) }
            }
        }
        engine.onRecordingChanged = { rec, file ->
            if (!rec && file != null) {
                PluginManager.enabled().forEach { p ->
                    runCatching { p.onRecordingDone(PluginManager.ctx, file) }
                }
            }
            updateNotification()
        }
        engine.onLog = { updateNotification() }

        createChannel()
        startForegroundCompat()
        startServer()
        EventBus.log("服务已启动，访问 ${url()}")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PHOTO -> capturePhoto("NOTI")
            ACTION_RECORD -> {
                if (engine.recording) stopRecord() else startRecord()
            }

            ACTION_STOP -> {
                stopStream()
                stopSelf()
            }

            else -> startStream()
        }
        updateNotification()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        timerJob?.cancel()
        server?.stop()
        engine.shutdown()
        scope?.cancel()
        EventBus.log("服务已停止")
        super.onDestroy()
    }

    // ---------------- 摄像头 / HTTP ----------------

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun startStream() {
        if (!hasCameraPermission()) {
            EventBus.log("缺少相机权限，无法启动画面")
            return
        }
        engine.start()
        updateNotification()
    }

    fun stopStream() {
        engine.stop()
        updateNotification()
    }

    private fun startServer() {
        server = WebServer(this, engine, this)
        val ok = server?.start(Prefs.port) ?: false
        if (!ok) {
            val alt = Prefs.port + 1
            if (alt <= 65535) {
                server?.start(alt)
                EventBus.log("原端口被占用，改用 $alt")
            }
        }
    }

    fun restartServer() {
        server?.stop()
        startServer()
        updateNotification()
    }

    // ---------------- 媒体 ----------------

    fun capturePhoto(prefix: String = "IMG"): File? = engine.capturePhoto(prefix)

    fun startRecord(): Boolean = engine.startRecording() != null

    fun stopRecord(): Boolean = engine.stopRecording()

    fun setTimer(intervalSec: Int, count: Int) {
        timerJob?.cancel()
        timerJob = null
        timerInterval = intervalSec.coerceAtLeast(0)
        if (timerInterval <= 0) {
            timerRemaining = 0
            EventBus.log("定时拍照已关闭")
            return
        }
        timerRemaining = count
        val s = scope ?: return
        timerJob = s.launch {
            var shot = 0
            while (isActive) {
                delay(timerInterval * 1000L)
                capturePhoto("TIMER")
                shot++
                if (count > 0) {
                    timerRemaining = (count - shot).coerceAtLeast(0)
                    if (shot >= count) break
                } else {
                    timerRemaining = -1
                }
            }
            timerRemaining = 0
            EventBus.log("定时拍照结束")
        }
        EventBus.log("定时拍照：每 ${timerInterval}s 一张，共 ${if (count <= 0) "不限" else count} 张")
    }

    fun resolveMedia(name: String?, type: String?): File? {
        if (name.isNullOrBlank() || name.contains('/') || name.contains("..")) return null
        val dir = if (type == "record") recordsDir() else photosDir()
        return File(dir, name)
    }

    fun deleteMedia(name: String?, type: String?): Boolean {
        val f = resolveMedia(name, type) ?: return false
        return f.exists() && f.delete()
    }

    fun mediaSizeMb(type: String): Double {
        val dir = if (type == "record") recordsDir() else photosDir()
        val total = dir.listFiles()?.sumOf { it.length() } ?: 0L
        return total / 1024.0 / 1024.0
    }

    fun updatePlugin(query: Map<String, String>): Boolean {
        val plugin = PluginManager.find(query["id"] ?: "") ?: return false
        query["on"]?.let { PluginManager.setEnabled(plugin, it == "1" || it == "true") }
        val key = query["key"]
        val value = query["value"]
        if (key != null && value != null) PluginManager.setParam(plugin, key, value)
        return true
    }

    // ---------------- 网络信息 ----------------

    fun ipAddress(): String {
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val ipInt = wm.connectionInfo.ipAddress
            if (ipInt != 0) {
                return String.format(
                    Locale.US, "%d.%d.%d.%d",
                    ipInt and 0xff, (ipInt shr 8) and 0xff, (ipInt shr 16) and 0xff, (ipInt shr 24) and 0xff
                )
            }
        }
        runCatching {
            val nifs = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (nif in nifs) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress ?: ""
                    }
                }
            }
        }
        return "127.0.0.1"
    }

    fun url(): String = "http://${ipAddress()}:${Prefs.port}/"

    // ---------------- 通知 ----------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW)
            ch.description = getString(R.string.channel_desc)
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val photoIntent = PendingIntent.getService(
            this, 1, Intent(this, StreamService::class.java).setAction(ACTION_PHOTO),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val recordIntent = PendingIntent.getService(
            this, 2, Intent(this, StreamService::class.java).setAction(ACTION_RECORD),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 3, Intent(this, StreamService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = buildString {
            append(if (engine.running) "在线 " else "未推流 ")
            append(url())
            append(" · ")
            append(if (engine.running) "${engine.encodedFps}fps ${engine.frameSize.width}x${engine.frameSize.height}" else "等待启动")
            if (engine.recording) append(" · 录像中")
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("灵眸 WiFiCam")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "拍照", photoIntent)
            .addAction(0, if (engine.recording) "停止录像" else "录像", recordIntent)
            .addAction(0, "停止服务", stopIntent)
            .build()
    }

    private fun startForegroundCompat() {
        var type = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (hasCameraPermission()) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        }
        runCatching {
            ServiceCompat.startForeground(this, NOTIFY_ID, buildNotification(), type)
        }
    }

    fun updateNotification() {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFY_ID, buildNotification())
        }
    }
}
