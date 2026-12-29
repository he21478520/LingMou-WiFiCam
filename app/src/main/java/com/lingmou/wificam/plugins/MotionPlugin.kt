package com.lingmou.wificam.plugins

import com.lingmou.wificam.EventBus
import kotlin.math.abs

/**
 * 移动侦测：对灰度网格做帧差，超过阈值判定为“有动静”，
 * 可自动抓拍一张并把事件广播给其它插件（Webhook 报警等）。
 */
class MotionPlugin : CameraPlugin {
    override val id = "motion"
    override val name = "移动侦测"
    override val desc = "画面出现移动时记录事件，可自动抓拍并触发报警插件"

    override val params = listOf(
        PluginParam("threshold", "灵敏度阈值(5-80，越小越灵敏)", "14", true),
        PluginParam("cooldown", "两次触发最小间隔(秒)", "10", true),
        PluginParam("autoshot", "触发时自动抓拍(1开/0关)", "1", true)
    )

    private var last: ByteArray? = null
    private var lastFireAt = 0L

    override fun onFrame(ctx: PluginContext, frame: GrayFrame) {
        val prev = last
        if (prev == null || prev.size != frame.data.size) {
            last = frame.data.copyOf()
            return
        }
        var diff = 0L
        for (i in frame.data.indices) {
            diff += abs((frame.data[i].toInt() and 0xFF) - (prev[i].toInt() and 0xFF))
        }
        val score = (diff / frame.data.size).toInt()
        last = frame.data.copyOf()

        val threshold = PluginManager.paramInt(this, "threshold").coerceIn(3, 90)
        if (score < threshold) return

        val now = System.currentTimeMillis()
        val cooldown = PluginManager.paramInt(this, "cooldown").coerceAtLeast(2) * 1000L
        if (now - lastFireAt < cooldown) return
        lastFireAt = now

        EventBus.log("移动侦测触发，强度 $score")
        if (PluginManager.paramInt(this, "autoshot") == 1) {
            ctx.safeCapture("MOTION")
        }
        PluginManager.enabled().forEach { p ->
            if (p.id != id) runCatching { p.onMotion(ctx, score) }
        }
    }
}
