package com.lingmou.wificam.plugins

import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 时间水印：在照片右下角烧录时间与自定义文字，取证/看护场景有用 */
class WatermarkPlugin : CameraPlugin {
    override val id = "watermark"
    override val name = "时间水印"
    override val desc = "给照片右下角烧录拍摄时间与自定义文字"

    override val params = listOf(
        PluginParam("text", "自定义水印文字", "灵眸 WiFiCam")
    )

    override fun onPhoto(ctx: PluginContext, file: File) {
        runCatching {
            val src = BitmapFactory.decodeFile(file.absolutePath) ?: return
            val bmp = src.copy(android.graphics.Bitmap.Config.ARGB_8888, true) ?: return
            val canvas = Canvas(bmp)
            val size = (bmp.width / 34f).coerceAtLeast(18f)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = size
                setShadowLayer(3f, 1f, 1f, Color.BLACK)
            }
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            val label = PluginManager.param(this, "text").ifBlank { "灵眸 WiFiCam" }
            val lines = listOf(label, stamp)
            val margin = size * 0.8f
            lines.forEachIndexed { i, line ->
                val y = bmp.height - margin - (lines.size - 1 - i) * (size * 1.35f)
                canvas.drawText(line, margin, y, paint)
            }
            FileOutputStream(file).use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, it) }
            src.recycle()
            bmp.recycle()
        }
    }
}
