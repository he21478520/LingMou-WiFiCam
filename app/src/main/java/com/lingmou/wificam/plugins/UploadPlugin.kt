package com.lingmou.wificam.plugins

import com.lingmou.wificam.EventBus
import java.io.File

/** 云上传：把新生成的照片/录像以 multipart 形式推到 NAS、图床、自建接口 */
class UploadPlugin : CameraPlugin {
    override val id = "upload"
    override val name = "文件云上传"
    override val desc = "新照片/录像自动 multipart POST 到指定接口（NAS、MinIO、自建服务）"

    override val params = listOf(
        PluginParam("url", "上传接口地址(http/https)", ""),
        PluginParam("field", "表单字段名", "file"),
        PluginParam("video", "上传录像(1/0)", "1", true)
    )

    private fun upload(file: File) {
        val url = PluginManager.param(this, "url").trim()
        if (!url.startsWith("http")) return
        val field = PluginManager.param(this, "field").ifBlank { "file" }
        HttpUtil.runAsync {
            val code = HttpUtil.uploadMultipart(url, file, field)
            EventBus.log("上传 ${file.name} -> HTTP $code")
        }
    }

    override fun onPhoto(ctx: PluginContext, file: File) = upload(file)

    override fun onRecordingDone(ctx: PluginContext, file: File) {
        if (PluginManager.paramInt(this, "video") == 1) upload(file)
    }
}
