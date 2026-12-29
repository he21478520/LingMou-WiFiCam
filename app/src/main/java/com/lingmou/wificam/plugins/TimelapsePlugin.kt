package com.lingmou.wificam.plugins

import com.lingmou.wificam.EventBus
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** 慢速定时抓拍（延时摄影）：按固定间隔抓一张，适合看植物/装修/看护 */
class TimelapsePlugin : CameraPlugin {
    override val id = "timelapse"
    override val name = "延时摄影"
    override val desc = "按固定间隔自动抓拍，形成时间序列（默认 60 秒一张）"

    override val params = listOf(
        PluginParam("interval", "间隔秒数", "60", true)
    )

    private var started = false

    override fun onStarted(ctx: PluginContext) {
        if (started) return
        started = true
        ctx.scope.launch {
            while (isActive) {
                val interval = PluginManager.paramInt(this@TimelapsePlugin, "interval").coerceIn(5, 3600)
                delay(interval * 1000L)
                if (!PluginManager.isEnabled(this@TimelapsePlugin)) continue
                val f = ctx.safeCapture("LAPSE")
                if (f != null) EventBus.log("延时抓拍：${f.name}")
            }
        }
    }
}
