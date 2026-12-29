package com.lingmou.wificam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 夜视长曝光拍照。
 *
 * CameraX 的 ImageCapture 不支持手动曝光，所以这里直接用 Camera2：
 *  - 硬件支持长曝光（SENSOR_INFO_EXPOSURE_TIME_RANGE 能给到 1s 以上）时，
 *    用 AE OFF + 手动曝光时间（10s / 30s）+ 高 ISO 拍一张，暗光下能明显出影；
 *  - 硬件只给到 1/10s 这类短曝光时，退化为「多帧叠加」：连拍 6 张高感短曝光，
 *    在内存里做像素平均，把噪点压下去、亮度自然上去。
 *
 * 使用前必须先把 CameraX 释放（StreamService 会先 stopStream），否则相机会被占用。
 */
object NightShot {

    data class Result(val ok: Boolean, val file: File?, val msg: String)

    private const val TAG = "NightShot"
    private const val BURST_FRAMES = 6
    private const val BURST_LONG_SIDE = 1280

    fun snapshot(context: Context, outDir: File, requestedSec: Int): Result {
        if (!outDir.exists()) outDir.mkdirs()
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return Result(false, null, "没有相机服务")
        val cameraId = pickBackCamera(manager) ?: return Result(false, null, "找不到后置摄像头")

        val chars = runCatching { manager.getCameraCharacteristics(cameraId) }
            .getOrElse { return Result(false, null, "读取相机参数失败：${it.message}") }

        val expRange: Range<Long>? = runCatching {
            chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        }.getOrNull()
        val isoRange: Range<Int>? = runCatching {
            chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        }.getOrNull()
        val maxExpSec = (expRange?.upper?.toDouble() ?: 0.0) / 1e9
        val maxIso = isoRange?.upper ?: 1600
        val minIso = isoRange?.lower ?: 100

        val want = requestedSec.coerceIn(1, 60)
        val useLong = maxExpSec >= want * 0.5

        // CameraX 刚释放时相机可能还占着，先等一下；失败再补一次
        var last: Result? = null
        for (attempt in 0 until 2) {
            runCatching { Thread.sleep(if (attempt == 0) 300L else 900L) }
            val r = runCatching {
                if (useLong) {
                    val effSec = minOf(want.toDouble(), maxExpSec)
                    val iso = clampIso(maxIso, minIso, 3200)
                    val one = captureStill(
                        context, manager, cameraId, chars,
                        exposureNs = (effSec * 1e9).toLong(),
                        iso = iso,
                        requiredSec = effSec,
                        prefix = "NIGHT_LONG"
                    )
                    if (one.ok) one.copy(msg = "夜视长曝光 ${fmt(effSec)}s · ISO $iso 已保存：${one.file?.name}")
                    else one
                } else {
                    val expNs = (minOf(maxExpSec.coerceAtLeast(0.05), 0.5) * 1e9).toLong()
                    val iso = clampIso(maxIso, minIso, 6400)
                    burstStack(context, manager, cameraId, chars, expNs, iso)
                }
            }.getOrElse { t ->
                Log.w(TAG, "night capture attempt $attempt failed", t)
                Result(false, null, "夜拍失败：${t.message ?: t.javaClass.simpleName}")
            }
            if (r.ok) return r
            last = r
        }
        return last ?: Result(false, null, "夜拍失败")
    }

    private fun fmt(v: Double): String =
        if (v >= 1.0) String.format(Locale.US, "%.0f", v) else String.format(Locale.US, "1/%.0f", 1.0 / v)

    private fun clampIso(maxIso: Int, minIso: Int, want: Int): Int =
        want.coerceIn(minIso.coerceAtLeast(50), maxIso.coerceAtLeast(minIso))

    private fun pickBackCamera(manager: CameraManager): String? {
        val ids = runCatching { manager.cameraIdList }.getOrNull() ?: return null
        var fallback: String? = null
        for (id in ids) {
            val c = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val facing = c.get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK) return id
            if (fallback == null) fallback = id
        }
        return fallback
    }

    private fun jpegSize(chars: CameraCharacteristics): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = runCatching { map?.getOutputSizes(ImageFormat.JPEG) }.getOrNull()
            ?: return Size(1920, 1080)
        // 取不超过 12MP 的最大尺寸，避免老机器 OOM
        val limit = 12_000_000
        return sizes.filter { it.width.toLong() * it.height <= limit }.maxByOrNull {
            it.width.toLong() * it.height
        } ?: sizes.minByOrNull { it.width.toLong() * it.height } ?: Size(1920, 1080)
    }

    private fun orientationDegrees(context: Context, chars: CameraCharacteristics): Int {
        val sensor = runCatching { chars.get(CameraCharacteristics.SENSOR_ORIENTATION) }.getOrNull() ?: 90
        val facing = runCatching { chars.get(CameraCharacteristics.LENS_FACING) }.getOrNull()
        var displayRot = 0
        runCatching {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            val d = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY)
            displayRot = when (d.rotation) {
                android.view.Surface.ROTATION_90 -> 90
                android.view.Surface.ROTATION_180 -> 180
                android.view.Surface.ROTATION_270 -> 270
                else -> 0
            }
        }
        return if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
            ((sensor - displayRot) % 360 + 360) % 360
        } else {
            ((sensor + displayRot) % 360 + 360) % 360
        }
    }

    private class Session(val device: CameraDevice, val session: CameraCaptureSession, val reader: ImageReader)

    @Suppress("DEPRECATION")
    private fun openSession(
        manager: CameraManager,
        cameraId: String,
        handler: Handler,
        size: Size
    ): Session {
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
        val openLatch = CountDownLatch(1)
        var device: CameraDevice? = null
        var err: String? = null
        manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                device = camera
                openLatch.countDown()
            }

            override fun onDisconnected(camera: CameraDevice) {
                err = "相机被其它应用占用"
                runCatching { camera.close() }
                openLatch.countDown()
            }

            override fun onError(camera: CameraDevice, error: Int) {
                err = "相机打开失败（$error）"
                runCatching { camera.close() }
                openLatch.countDown()
            }
        }, handler)
        if (!openLatch.await(6, TimeUnit.SECONDS)) {
            runCatching { reader.close() }
            throw IllegalStateException("相机打开超时")
        }
        val cam = device ?: run {
            runCatching { reader.close() }
            throw IllegalStateException(err ?: "相机不可用")
        }

        val sessionLatch = CountDownLatch(1)
        var session: CameraCaptureSession? = null
        cam.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                session = s
                sessionLatch.countDown()
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                sessionLatch.countDown()
            }
        }, handler)
        if (!sessionLatch.await(6, TimeUnit.SECONDS) || session == null) {
            runCatching { cam.close() }
            runCatching { reader.close() }
            throw IllegalStateException("相机会话创建失败")
        }
        return Session(cam, session!!, reader)
    }

    /** 单张长曝光 */
    private fun captureStill(
        context: Context,
        manager: CameraManager,
        cameraId: String,
        chars: CameraCharacteristics,
        exposureNs: Long,
        iso: Int,
        requiredSec: Double,
        prefix: String
    ): Result {
        val handlerThread = HandlerThread("night-shot").apply { start() }
        val handler = Handler(handlerThread.looper)
        var s: Session? = null
        try {
            val sess = openSession(manager, cameraId, handler, jpegSize(chars))
            s = sess
            val builder = sess.device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            builder.addTarget(sess.reader.surface)
            applyManual(builder, chars, exposureNs, iso, context)
            builder.set(CaptureRequest.JPEG_ORIENTATION, orientationDegrees(context, chars))

            val done = CountDownLatch(1)
            var bytes: ByteArray? = null
            sess.reader.setOnImageAvailableListener({ rd ->
                val img = runCatching { rd.acquireNextImage() }.getOrNull()
                if (img != null) {
                    try {
                        val buf = img.planes[0].buffer
                        val arr = ByteArray(buf.remaining())
                        buf.get(arr)
                        bytes = arr
                    } finally {
                        img.close()
                    }
                }
                done.countDown()
            }, handler)

            sess.session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    // 曝光结束，图像马上就到
                }
            }, handler)

            val waitSec = requiredSec + 12.0
            if (!done.await(waitSec.toLong().coerceAtLeast(10), TimeUnit.SECONDS) || bytes == null) {
                return Result(false, null, "长曝光没有出图（拿不到传感器，或被占用）")
            }
            val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "photos")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "${prefix}_${stamp()}.jpg")
            file.writeBytes(bytes!!)
            EventBus.log("夜视长曝光拍照 ${file.name}")
            return Result(true, file, "已保存 ${file.name}")
        } finally {
            runCatching { s?.session?.close() }
            runCatching { s?.device?.close() }
            runCatching { s?.reader?.close() }
            runCatching { handlerThread.quitSafely() }
        }
    }

    /** 多帧叠加：硬件不支持长曝光时，用 6 张高感短曝光平均降噪增亮 */
    private fun burstStack(
        context: Context,
        manager: CameraManager,
        cameraId: String,
        chars: CameraCharacteristics,
        exposureNs: Long,
        iso: Int
    ): Result {
        val handlerThread = HandlerThread("night-burst").apply { start() }
        val handler = Handler(handlerThread.looper)
        var s: Session? = null
        val frames = ArrayList<ByteArray>(BURST_FRAMES)
        try {
            val size = jpegSize(chars)
            val sess = openSession(manager, cameraId, handler, size)
            s = sess
            val orientation = orientationDegrees(context, chars)

            for (i in 0 until BURST_FRAMES) {
                val done = CountDownLatch(1)
                var bytes: ByteArray? = null
                sess.reader.setOnImageAvailableListener({ rd ->
                    val img = runCatching { rd.acquireNextImage() }.getOrNull()
                    if (img != null) {
                        try {
                            val buf = img.planes[0].buffer
                            val arr = ByteArray(buf.remaining())
                            buf.get(arr)
                            bytes = arr
                        } finally {
                            img.close()
                        }
                    }
                    done.countDown()
                }, handler)
                val b = sess.device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                b.addTarget(sess.reader.surface)
                applyManual(b, chars, exposureNs, iso, context)
                b.set(CaptureRequest.JPEG_ORIENTATION, orientation)
                sess.session.capture(b.build(), null, handler)
                if (done.await(4000, TimeUnit.MILLISECONDS) && bytes != null) {
                    frames.add(bytes!!)
                }
            }
            if (frames.isEmpty()) return Result(false, null, "夜拍失败：相机没有返回图像")

            val merged = average(frames)
            if (merged == null) return Result(false, null, "夜拍失败：合成出错")

            val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "photos")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "NIGHT_STACK_${stamp()}.jpg")
            file.outputStream().use { out ->
                merged.compress(Bitmap.CompressFormat.JPEG, 92, out)
            }
            merged.recycle()
            EventBus.log("夜视叠加拍照 ${file.name}（${frames.size} 帧）")
            return Result(
                true, file,
                "硬件不支持长曝光，已用 ${frames.size} 帧叠加（等效 ${fmt(0.5)}s+，ISO $iso）"
            )
        } finally {
            runCatching { s?.session?.close() }
            runCatching { s?.device?.close() }
            runCatching { s?.reader?.close() }
            runCatching { handlerThread.quitSafely() }
        }
    }

    private fun applyManual(
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics,
        exposureNs: Long,
        iso: Int,
        context: Context
    ) {
        val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val exp = expRange?.let { it.clamp(exposureNs) } ?: exposureNs
        val sens = isoRange?.let { it.clamp(iso) } ?: iso

        builder.set(CaptureRequest.CONTROL_MODE, android.hardware.camera2.CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT, android.hardware.camera2.CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
        builder.set(CaptureRequest.CONTROL_AE_MODE, android.hardware.camera2.CameraMetadata.CONTROL_AE_MODE_OFF)
        builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
        builder.set(CaptureRequest.SENSOR_SENSITIVITY, sens)
        // FRAME_DURATION 必须 >= 曝光时间，否则部分机型直接掉帧不出图
        val frame = exp + 33_000_000L
        val maxFrame = runCatching { chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) }.getOrNull()
        builder.set(CaptureRequest.SENSOR_FRAME_DURATION, if (maxFrame != null && maxFrame > 0) frame.coerceAtMost(maxFrame) else frame)
        builder.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, android.hardware.camera2.CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_OFF)
        builder.set(CaptureRequest.CONTROL_AWB_MODE, android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AF_MODE, android.hardware.camera2.CameraMetadata.CONTROL_AF_MODE_OFF)
        builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, android.hardware.camera2.CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        runCatching {
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, android.hardware.camera2.CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        }
        runCatching {
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, android.hardware.camera2.CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
        }
        runCatching {
            builder.set(CaptureRequest.EDGE_MODE, android.hardware.camera2.CameraMetadata.EDGE_MODE_HIGH_QUALITY)
        }
        runCatching {
            builder.set(CaptureRequest.HOT_PIXEL_MODE, android.hardware.camera2.CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY)
        }
    }

    private fun Bitmap.safeRecycle() = runCatching { recycle() }

    private fun average(frames: List<ByteArray>): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(frames[0], 0, frames[0].size, opts)
        if (opts.outWidth <= 0) return null
        var sample = 1
        while (maxOf(opts.outWidth, opts.outHeight) / sample > BURST_LONG_SIDE) sample *= 2

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var w = 0
        var h = 0
        val sums = ArrayList<IntArray>(3)

        var used = 0
        for (bytes in frames) {
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: continue
            if (w == 0) {
                w = bmp.width
                h = bmp.height
                repeat(3) { sums.add(IntArray(w * h)) }
            }
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            val sr = sums[0]
            val sg = sums[1]
            val sb = sums[2]
            for (i in px.indices) {
                val c = px[i]
                sr[i] += (c shr 16) and 0xFF
                sg[i] += (c shr 8) and 0xFF
                sb[i] += c and 0xFF
            }
            used++
            bmp.safeRecycle()
        }
        if (used == 0 || w == 0) return null

        val out = IntArray(w * h)
        val sr = sums[0]
        val sg = sums[1]
        val sb = sums[2]
        for (i in out.indices) {
            val r = sr[i] / used
            val g = sg[i] / used
            val b = sb[i] / used
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun stamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())

    private fun <T : Comparable<T>> Range<T>.clamp(v: T): T = when {
        v < lower -> lower
        v > upper -> upper
        else -> v
    }
}
