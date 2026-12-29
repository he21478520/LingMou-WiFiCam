package com.lingmou.wificam.plugins

import com.lingmou.wificam.EventBus
import java.io.File

/** 存储守护：目录超过上限时自动删除最旧的文件，避免手机被录像塞满 */
class StorageGuardPlugin : CameraPlugin {
    override val id = "storage"
    override val name = "存储守护"
    override val desc = "照片+录像总量超过上限时自动清理最旧文件（默认 2000MB）"

    override val params = listOf(
        PluginParam("maxmb", "总量上限(MB)", "2000", true)
    )

    override fun onStarted(ctx: PluginContext) = enforce(ctx)

    override fun onPhoto(ctx: PluginContext, file: File) = enforce(ctx)

    override fun onRecordingDone(ctx: PluginContext, file: File) = enforce(ctx)

    private fun enforce(ctx: PluginContext) {
        val limitMb = PluginManager.paramInt(this, "maxmb").coerceAtLeast(200)
        val files = (ctx.photosDir.listFiles()?.toList().orEmpty() +
            ctx.recordsDir.listFiles()?.toList().orEmpty())
            .filter { it.isFile }
            .sortedBy { it.lastModified() }
        var total = files.sumOf { it.length() } / (1024L * 1024L)
        if (total <= limitMb) return
        for (f in files) {
            if (total <= limitMb) break
            val sizeMb = (f.length() / (1024L * 1024L)).coerceAtLeast(1L)
            if (f.delete()) {
                total -= sizeMb
                EventBus.log("存储守护：清理 ${f.name}")
            }
        }
    }
}
