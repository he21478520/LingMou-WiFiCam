package com.lingmou.wificam.plugins

import com.lingmou.wificam.EventBus
import java.io.File

/** 报警推送：移动侦测/拍照/录像事件以 JSON POST 到你指定的 Webhook（企业微信、钉钉、自建服务等） */
class WebhookPlugin : CameraPlugin {
    override val id = "webhook"
    override val name = "Webhook 报警"
    override val desc = "事件发生时向指定地址 POST JSON，可对接企业微信/钉钉机器人或自建服务"

    override val params = listOf(
        PluginParam("url", "Webhook 地址(http/https)", ""),
        PluginParam("motion", "移动事件推送(1/0)", "1", true),
        PluginParam("photo", "拍照事件推送(1/0)", "0", true),
        PluginParam("record", "录像事件推送(1/0)", "1", true)
    )

    private fun send(kind: String, detail: String) {
        val url = PluginManager.param(this, "url").trim()
        if (!url.startsWith("http")) return
        val json = buildString {
            append("{")
            append("\"app\":\"WiFiCam\",")
            append("\"kind\":\"").append(kind).append("\",")
            append("\"detail\":\"").append(detail.replace("\"", "'")).append("\",")
            append("\"time\":").append(System.currentTimeMillis())
            append("}")
        }
        HttpUtil.runAsync {
            val code = HttpUtil.postJson(url, json)
            EventBus.log("Webhook 推送 $kind -> HTTP $code")
        }
    }

    override fun onMotion(ctx: PluginContext, score: Int) {
        if (PluginManager.paramInt(this, "motion") == 1) send("motion", "侦测强度 $score")
    }

    override fun onPhoto(ctx: PluginContext, file: File) {
        if (PluginManager.paramInt(this, "photo") == 1) send("photo", file.name)
    }

    override fun onRecordingDone(ctx: PluginContext, file: File) {
        if (PluginManager.paramInt(this, "record") == 1) send("record", file.name)
    }
}
