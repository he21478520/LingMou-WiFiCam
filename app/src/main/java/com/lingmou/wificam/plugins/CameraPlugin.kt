package com.lingmou.wificam.plugins

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import java.io.File

/** 一帧灰度缩略图，供插件做轻量分析（移动侦测、亮度统计等） */
class GrayFrame(
    val cols: Int,
    val rows: Int,
    val data: ByteArray,
    val timestamp: Long
) {
    fun at(x: Int, y: Int): Int = data[y * cols + x].toInt() and 0xFF
}

/** 插件可调参数 */
data class PluginParam(
    val key: String,
    val label: String,
    val default: String,
    val numeric: Boolean = false
)

/** 插件运行环境 */
class PluginContext(
    val app: Context,
    val photosDir: File,
    val recordsDir: File,
    val scope: CoroutineScope,
    /** 让插件主动抓拍一张，prefix 用于文件名，返回保存的文件 */
    val capturePhoto: (String) -> File?
)

/**
 * 摄像头插件接口：实现任一回调即可接入，无需改动主流程。
 */
interface CameraPlugin {
    val id: String
    val name: String
    val desc: String

    /** 可在界面上编辑的参数 */
    val params: List<PluginParam>
        get() = emptyList()

    fun onStarted(ctx: PluginContext) {}
    fun onFrame(ctx: PluginContext, frame: GrayFrame) {}
    fun onMotion(ctx: PluginContext, score: Int) {}
    fun onPhoto(ctx: PluginContext, file: File) {}
    fun onRecordingDone(ctx: PluginContext, file: File) {}
}
