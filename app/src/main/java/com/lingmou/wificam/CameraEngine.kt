package com.lingmou.wificam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.util.Log
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import com.lingmou.wificam.plugins.GrayFrame
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 摄像头引擎：CameraX 采集 -> NV21 旋转/缩放 -> JPEG（推流 + 拍照）；录像走 CameraX Recorder。
 */
class CameraEngine(private val context: Context, private val owner: AppLifecycleOwner) {

    var photosDir: File? = null
    var recordsDir: File? = null

    var onFrame: ((GrayFrame) -> Unit)? = null
    var onPhotoSaved: ((File) -> Unit)? = null
    var onRecordingChanged: ((Boolean, File?) -> Unit)? = null
    var onLog: ((String) -> Unit)? = null

    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "camera-analysis").apply { priority = Thread.NORM_PRIORITY }
    }
    private val mainExecutor = ContextCompat.getMainExecutor(context)

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var analysis: ImageAnalysis? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var preview: Preview? = null
    private var surfaceProvider: Preview.SurfaceProvider? = null

    @Volatile
    var running = false
        private set

    @Volatile
    var recording = false
        private set

    private var activeRecording: Recording? = null
    private var currentRecordFile: File? = null

    var lensFacing = CameraSelector.LENS_FACING_BACK
        private set

    @Volatile
    var frameSize: Size = Size(1280, 720)
        private set

    @Volatile
    var encodedFps = 0
        private set

    @Volatile
    var latestJpeg: ByteArray? = null
        private set

    @Volatile
    var latestSeq = 0L
        private set

    @Volatile
    var latestAt = 0L
        private set

    @Volatile
    var targetFps = 20

    @Volatile
    var jpegQuality = 70

    @Volatile
    var streamLongSide = 1920

    @Volatile
    var manualRotate = 0

    private class Img(val nv21: ByteArray, val w: Int, val h: Int)
    private class Raw(val nv21: ByteArray, val w: Int, val h: Int)

    @Volatile
    private var rawFrame: Raw? = null

    private var lastEncodedAt = 0L
    private var lastRawAt = 0L
    private var fpsWindowStart = 0L
    private var fpsFrames = 0

    fun setPreviewSurface(sp: Preview.SurfaceProvider?) {
        surfaceProvider = sp
        preview?.setSurfaceProvider(sp)
    }

    @SuppressLint("UnsafeOptInUsageError")
    fun start() {
        if (running) return
        targetFps = Prefs.fps
        jpegQuality = Prefs.quality
        streamLongSide = Prefs.longSide
        manualRotate = Prefs.rotate
        owner.resume()
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val p = future.get()
                provider = p
                bind(p)
                running = true
                EventBus.log("摄像头已启动 ${frameSize.width}x${frameSize.height}")
                onLog?.invoke("摄像头已启动")
            } catch (t: Throwable) {
                EventBus.log("摄像头启动失败：${t.message}")
            }
        }, mainExecutor)
    }

    private fun bind(p: ProcessCameraProvider) {
        val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
        val pv = Preview.Builder().build()
        pv.setSurfaceProvider(surfaceProvider)

        val longSide = if (Prefs.longSide >= 1920) 1920 else if (Prefs.longSide >= 1280) 1280 else 854
        val target = Size(longSide, longSide * 9 / 16)
        val rs = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(target, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
            )
            .build()

        val ia = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(rs)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build()
        ia.setAnalyzer(cameraExecutor) { proxy -> analyze(proxy) }

        val recorder = Recorder.Builder()
            .setQualitySelector(
                QualitySelector.from(
                    Quality.FHD,
                    FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
                )
            )
            .build()
        val vc = VideoCapture.withOutput(recorder)

        runCatching { p.unbindAll() }
        camera = try {
            val c = p.bindToLifecycle(owner, selector, pv, ia, vc)
            videoCapture = vc
            c
        } catch (t: Throwable) {
            EventBus.log("预览+分析+录像三路绑定失败，降级（录像暂不可用）：${t.message}")
            runCatching { p.unbindAll() }
            videoCapture = null
            runCatching { p.bindToLifecycle(owner, selector, pv, ia) }.getOrNull()
        }
        preview = pv
        analysis = ia
    }

    fun stop() {
        try {
            activeRecording?.stop()
        } catch (_: Throwable) {
        }
        runCatching { analysis?.clearAnalyzer() }
        runCatching { provider?.unbindAll() }
        running = false
        recording = false
        latestJpeg = null
        EventBus.log("摄像头已停止")
    }

    fun switchCamera(): Int {
        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK)
            CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
        val p = provider ?: return lensFacing
        if (!running) return lensFacing
        runCatching { analysis?.clearAnalyzer() }
        bind(p)
        EventBus.log(if (lensFacing == CameraSelector.LENS_FACING_FRONT) "切换到前置镜头" else "切换到后置镜头")
        return lensFacing
    }

    fun setTorch(on: Boolean): Boolean {
        val c = camera ?: return false
        if (!c.cameraInfo.hasFlashUnit()) return false
        c.cameraControl.enableTorch(on)
        torchOn = on
        return true
    }

    @Volatile
    var torchOn = false
        private set

    fun hasFlash(): Boolean = camera?.cameraInfo?.hasFlashUnit() == true

    fun zoomRatio(): Float = camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1f

    fun exposureIndex(): Int = camera?.cameraInfo?.exposureState?.exposureCompensationIndex ?: 0

    fun maxZoom(): Float = camera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1f

    fun setZoom(ratio: Float) {
        val max = maxZoom()
        camera?.cameraControl?.setZoomRatio(ratio.coerceIn(1f, max))
    }

    fun setExposure(index: Int) {
        val info = camera?.cameraInfo ?: return
        val range = info.exposureState.exposureCompensationRange
        val clamped = index.coerceIn(range.lower, range.upper)
        camera?.cameraControl?.setExposureCompensationIndex(clamped)
    }

    fun exposureRange(): IntRange {
        val r = camera?.cameraInfo?.exposureState?.exposureCompensationRange ?: return 0..0
        return r.lower..r.upper
    }

    fun setFrameRate(fps: Int) {
        targetFps = fps.coerceIn(5, 30)
        Prefs.fps = targetFps
    }

    fun applyStreamSettings(fps: Int, quality: Int, longSide: Int, rotate: Int) {
        targetFps = fps.coerceIn(5, 30)
        jpegQuality = quality.coerceIn(40, 95)
        streamLongSide = longSide
        manualRotate = ((rotate % 360) + 360) % 360
        Prefs.fps = targetFps
        Prefs.quality = jpegQuality
        Prefs.longSide = streamLongSide
        Prefs.rotate = manualRotate
    }

    // ---------------- 拍照 / 录像 ----------------

    fun capturePhoto(prefix: String = "IMG", quality: Int = 93): File? {
        val raw = rawFrame ?: return null
        val dir = photosDir ?: return null
        if (!dir.exists()) dir.mkdirs()
        val bytes = encode(Img(raw.nv21, raw.w, raw.h), quality)
        val file = File(dir, "${prefix}_${stamp()}.jpg")
        return try {
            file.writeBytes(bytes)
            EventBus.log("拍照已保存 ${file.name}")
            onPhotoSaved?.invoke(file)
            file
        } catch (t: Throwable) {
            EventBus.log("拍照保存失败：${t.message}")
            null
        }
    }

    @SuppressLint("MissingPermission")
    fun startRecording(prefix: String = "REC"): File? {
        if (recording) return null
        val vc = videoCapture ?: run {
            EventBus.log("当前设备不支持同时推流+录像")
            return null
        }
        val dir = recordsDir ?: return null
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, "${prefix}_${stamp()}.mp4")
        val opts = FileOutputOptions.Builder(file).build()
        var pending = vc.output.prepareRecording(context, opts)
        if (Prefs.recordAudio &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { pending = pending.withAudioEnabled() }
        }
        activeRecording = pending.start(mainExecutor) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    recording = true
                    currentRecordFile = file
                    EventBus.log("开始录像 ${file.name}")
                    onRecordingChanged?.invoke(true, file)
                }

                is VideoRecordEvent.Finalize -> {
                    recording = false
                    activeRecording = null
                    val err = event.error
                    if (err != VideoRecordEvent.Finalize.ERROR_NONE) {
                        EventBus.log("录像结束（错误码 $err）：${file.name}")
                    } else {
                        EventBus.log("录像完成 ${file.name}")
                        onRecordingChanged?.invoke(false, file)
                    }
                }

                else -> Unit
            }
        }
        return file
    }

    fun stopRecording(): Boolean {
        val r = activeRecording ?: return false
        runCatching { r.stop() }
        return true
    }

    fun deleteFile(file: File): Boolean = runCatching { file.delete() }.getOrDefault(false)

    // ---------------- 图像管线 ----------------

    @SuppressLint("UnsafeOptInUsageError")
    private fun analyze(image: ImageProxy) {
        try {
            val now = System.currentTimeMillis()
            val interval = 1000L / targetFps.coerceIn(5, 30)
            if (now - lastEncodedAt < interval) return
            lastEncodedAt = now

            var img = Img(yuvToNv21(image), image.width, image.height)
            val rotation = ((image.imageInfo.rotationDegrees + manualRotate) % 360 + 360) % 360
            if (rotation != 0) img = rotate(img, rotation)

            if (now - lastRawAt > 700) {
                rawFrame = Raw(img.nv21.copyOf(), img.w, img.h)
                lastRawAt = now
            }

            frameSize = Size(img.w, img.h)
            val scaled = scale(img, streamLongSide)
            latestJpeg = encode(scaled, jpegQuality)
            latestSeq++
            latestAt = now

            fpsFrames++
            if (fpsWindowStart == 0L) fpsWindowStart = now
            if (now - fpsWindowStart >= 1000) {
                encodedFps = fpsFrames
                fpsFrames = 0
                fpsWindowStart = now
            }

            onFrame?.invoke(makeGray(img))
        } catch (t: Throwable) {
            Log.w("WiFiCam", "analyze failed", t)
        } finally {
            image.close()
        }
    }

    private fun yuvToNv21(image: ImageProxy): ByteArray {
        val w = image.width
        val h = image.height
        val ySize = w * h
        val out = ByteArray(ySize + ySize / 2)
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        if (yPlane.pixelStride == 1 && yPlane.rowStride == w) {
            yBuf.get(out, 0, ySize)
        } else {
            var pos = 0
            for (r in 0 until h) {
                var idx = r * yPlane.rowStride
                for (c in 0 until w) {
                    out[pos++] = yBuf.get(idx)
                    idx += yPlane.pixelStride
                }
            }
        }

        val chromaHeight = h / 2
        val chromaWidth = w / 2
        var pos = ySize
        for (r in 0 until chromaHeight) {
            val uRow = r * uPlane.rowStride
            val vRow = r * vPlane.rowStride
            for (c in 0 until chromaWidth) {
                out[pos++] = vBuf.get(vRow + c * vPlane.pixelStride)
                out[pos++] = uBuf.get(uRow + c * uPlane.pixelStride)
            }
        }
        return out
    }

    private fun rotate(src: Img, degrees: Int): Img {
        val d = ((degrees % 360) + 360) % 360
        if (d == 0) return src
        val w = src.w
        val h = src.h
        val ySize = w * h
        val cw = w / 2
        val ch = h / 2

        if (d == 180) {
            val out = ByteArray(ySize * 3 / 2)
            var p = 0
            for (y in h - 1 downTo 0) {
                val row = y * w
                for (x in w - 1 downTo 0) out[p++] = src.nv21[row + x]
            }
            for (cy in ch - 1 downTo 0) {
                for (cx in cw - 1 downTo 0) {
                    val s = ySize + (cy * cw + cx) * 2
                    out[p++] = src.nv21[s]
                    out[p++] = src.nv21[s + 1]
                }
            }
            return Img(out, w, h)
        }

        val out = ByteArray(ySize * 3 / 2)
        if (d == 90) {
            // 顺时针 90：dstW = h
            for (x in 0 until w) {
                for (y in 0 until h) {
                    out[x * h + (h - 1 - y)] = src.nv21[y * w + x]
                }
            }
            for (cx in 0 until cw) {
                for (cy in 0 until ch) {
                    val s = ySize + (cy * cw + cx) * 2
                    val dIdx = ySize + (cx * ch + (ch - 1 - cy)) * 2
                    out[dIdx] = src.nv21[s]
                    out[dIdx + 1] = src.nv21[s + 1]
                }
            }
            return Img(out, h, w)
        }
        // 270：顺时针 270 = 逆时针 90
        for (x in 0 until w) {
            for (y in 0 until h) {
                out[(w - 1 - x) * h + y] = src.nv21[y * w + x]
            }
        }
        for (cx in 0 until cw) {
            for (cy in 0 until ch) {
                val s = ySize + (cy * cw + cx) * 2
                val dIdx = ySize + ((cw - 1 - cx) * ch + cy) * 2
                out[dIdx] = src.nv21[s]
                out[dIdx + 1] = src.nv21[s + 1]
            }
        }
        return Img(out, h, w)
    }

    private fun scale(src: Img, maxLong: Int): Img {
        val longSide = maxOf(src.w, src.h)
        if (maxLong <= 0 || longSide <= maxLong) return src
        val ratio = maxLong.toFloat() / longSide
        val dw = ((src.w * ratio).toInt()).and(0x7FFFFFFE)
        val dh = ((src.h * ratio).toInt()).and(0x7FFFFFFE)
        if (dw < 32 || dh < 32) return src
        val out = ByteArray(dw * dh * 3 / 2)
        for (y in 0 until dh) {
            val sy = y * src.h / dh
            val sRow = sy * src.w
            val dRow = y * dw
            for (x in 0 until dw) {
                out[dRow + x] = src.nv21[sRow + x * src.w / dw]
            }
        }
        val cw = dw / 2
        val chh = dh / 2
        val scw = src.w / 2
        val sch = src.h / 2
        val yDst = dw * dh
        val ySrc = src.w * src.h
        var p = yDst
        for (cy in 0 until chh) {
            val sy = cy * sch / chh
            for (cx in 0 until cw) {
                val sx = cx * scw / cw
                val s = ySrc + (sy * scw + sx) * 2
                out[p++] = src.nv21[s]
                out[p++] = src.nv21[s + 1]
            }
        }
        return Img(out, dw, dh)
    }

    private fun encode(img: Img, quality: Int): ByteArray {
        val bos = ByteArrayOutputStream(img.w * img.h / 2)
        YuvImage(img.nv21, ImageFormat.NV21, img.w, img.h, null)
            .compressToJpeg(Rect(0, 0, img.w, img.h), quality, bos)
        return bos.toByteArray()
    }

    private fun makeGray(img: Img): GrayFrame {
        val cols = 40
        val rows = 30
        val data = ByteArray(cols * rows)
        val w = img.w
        val h = img.h
        for (r in 0 until rows) {
            val y0 = r * h / rows
            val y1 = minOf(y0 + 2, h - 1)
            for (c in 0 until cols) {
                val x0 = c * w / cols
                val x1 = minOf(x0 + 2, w - 1)
                val sum = (img.nv21[y0 * w + x0].toInt() and 0xFF) +
                    (img.nv21[y0 * w + x1].toInt() and 0xFF) +
                    (img.nv21[y1 * w + x0].toInt() and 0xFF) +
                    (img.nv21[y1 * w + x1].toInt() and 0xFF)
                data[r * cols + c] = (sum / 4).toByte()
            }
        }
        return GrayFrame(cols, rows, data, System.currentTimeMillis())
    }

    private fun stamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())

    fun shutdown() {
        runCatching { analysis?.clearAnalyzer() }
        runCatching { provider?.unbindAll() }
        runCatching { cameraExecutor.shutdown() }
        runCatching { owner.destroy() }
    }
}
