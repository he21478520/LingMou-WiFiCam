package com.lingmou.wificam.plugins

import android.content.Context
import com.lingmou.wificam.Prefs
import java.io.File

/**
 * 插件注册中心。新增插件只要在 bootstrap() 里加一行。
 */
object PluginManager {
    private val plugins = mutableListOf<CameraPlugin>()

    /** 服务启动后才可用，插件回调里使用 */
    lateinit var ctx: PluginContext
    private var attached = false

    fun bootstrap(app: Context) {
        if (plugins.isNotEmpty()) return
        plugins.add(MotionPlugin())
        plugins.add(TimelapsePlugin())
        plugins.add(WebhookPlugin())
        plugins.add(UploadPlugin())
        plugins.add(WatermarkPlugin())
        plugins.add(StorageGuardPlugin())
    }

    fun attach(context: PluginContext) {
        ctx = context
        if (!attached) {
            attached = true
            // 所有插件都拿到启动回调，内部再按开关状态决定是否工作（延时摄影等需要常驻循环）
            plugins.forEach { p ->
                runCatching { p.onStarted(context) }
            }
        }
    }

    val all: List<CameraPlugin> get() = plugins

    fun find(id: String): CameraPlugin? = plugins.firstOrNull { it.id == id }

    private fun defaultEnabled(id: String): Boolean = id == "motion" || id == "watermark" || id == "storage"

    fun isEnabled(p: CameraPlugin): Boolean = Prefs.bool("plugin_on_${p.id}", defaultEnabled(p.id))

    fun setEnabled(p: CameraPlugin, on: Boolean) = Prefs.putBool("plugin_on_${p.id}", on)

    fun enabled(): List<CameraPlugin> = plugins.filter { isEnabled(it) }

    fun param(p: CameraPlugin, key: String): String {
        val def = p.params.firstOrNull { it.key == key }?.default ?: ""
        return Prefs.str("plugin_${p.id}_$key", def)
    }

    fun paramInt(p: CameraPlugin, key: String): Int =
        param(p, key).trim().toIntOrNull()
            ?: p.params.firstOrNull { it.key == key }?.default?.toIntOrNull() ?: 0

    fun setParam(p: CameraPlugin, key: String, value: String) {
        Prefs.putStr("plugin_${p.id}_$key", value.trim())
    }
}

/** 让插件安全地发事件、抓拍 */
internal fun PluginContext.safeCapture(prefix: String): File? =
    runCatching { capturePhoto(prefix) }.getOrNull()
