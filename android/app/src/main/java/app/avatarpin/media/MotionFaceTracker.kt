package app.avatarpin.media

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import app.avatarpin.face.FaceTrackBuilder

/**
 * 动态照片的视频逐帧采样（用于人脸轨迹）。
 *
 * 流程：从原文件里取出内嵌视频 → 临时写成 mp4 → MediaExtractor 选视频轨 →
 * MediaCodec 解码 → 按 [stepMs] 抽帧 → 平台 FaceDetector 检测 → 交给
 * [FaceTrackBuilder] 组装轨迹 → 清理临时文件。
 *
 * **性能取舍**：30fps × 3 秒 = 90 帧，全部解码 + 检测在低端机上要几秒到十几秒。
 * 因此默认 120ms 采一次（约 25 帧/3 秒），并限制最长处理时长（默认 4 秒），
 * 既够画出平滑轨迹，也不至于让用户等到怀疑卡死。超出时长的部分标记为"未采样"。
 *
 * **诚实标注**：逐帧跟踪的质量（是否串脸、是否抖动）只能靠真机报告证明，
 * 因此能力矩阵里标 `codeReady`；本类不做任何"已验证"意义上的承诺。
 */
object MotionFaceTracker {

    data class TrackerOptions(
        /** 相邻采样点的时间间隔（毫秒）。 */
        val stepMs: Long = 120,
        /** 最长处理时长（毫秒）；超过部分不采样。 */
        val maxDurationMs: Long = 4000,
        /** 解码目标长边（越小越快，但小脸会漏检）。 */
        val targetLongestSide: Int = 480,
        /** 最多跟踪的人脸数。 */
        val maxFaces: Int = 16,
    )

    data class TrackerResult(
        val tracks: List<app.avatarpin.model.FaceTrack>,
        val sampledFrames: Int,
        val durationMs: Long,
        /** 因为时长/解码限制没有采样的时段（UI 需提示"这一段头像可能不动"）。 */
        val unsampledRangeMs: LongRange?,
        val warnings: List<String> = emptyList(),
    )

    /**
     * 采样并组装轨迹。必须在后台线程调用（会阻塞数秒）。
     *
     * @param videoPath 已从原文件抽出的视频（由调用方负责删除）
     */
    fun track(videoPath: String, workDir: java.io.File, options: TrackerOptions = TrackerOptions()): TrackerResult {
        val warnings = ArrayList<String>()
        val frames = ArrayList<List<FaceTrackBuilder.Detection>>()
        val sampler = app.avatarpin.face.FaceDetectorService.FrameFaceSampler(options.targetLongestSide, options.maxFaces)
        var durationMs = 0L
        var decodedFrames = 0

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(videoPath)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                if (candidate.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    trackIndex = i
                    format = candidate
                    break
                }
            }
            if (trackIndex < 0 || format == null) {
                warnings += "视频中没有可解码的画面轨"
                return TrackerResult(emptyList(), 0, 0, null, warnings)
            }
            extractor.selectTrack(trackIndex)
            durationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION) / 1000
            } else {
                0L
            }
            val width = format.getInteger(MediaFormat.KEY_WIDTH)
            val height = format.getInteger(MediaFormat.KEY_HEIGHT)
            val scale = minOf(1.0, options.targetLongestSide.toDouble() / maxOf(width, height))
            val targetWidth = (width * scale).toInt().coerceAtLeast(16) and 0xFFFE
            val targetHeight = (height * scale).toInt().coerceAtLeast(16)

            val instance = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = instance
            instance.configure(format, null, null, 0)
            instance.start()
            val info = MediaCodec.BufferInfo()
            var sawInputEos = false
            var sawOutputEos = false
            var lastSampledMs = Long.MIN_VALUE / 2
            val videoDuration = if (durationMs > 0) minOf(durationMs, options.maxDurationMs) else options.maxDurationMs

            while (!sawOutputEos) {
                if (!sawInputEos) {
                    val inIndex = instance.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val buffer = instance.getInputBuffer(inIndex) ?: continue
                        val sampleSize = extractor.readSampleData(buffer, 0)
                        if (sampleSize < 0) {
                            instance.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEos = true
                        } else {
                            // 超过时长上限就不再送样本（浪费解码时间）
                            val sampleTimeMs = extractor.sampleTime / 1000
                            instance.queueInputBuffer(inIndex, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                            if (sampleTimeMs > videoDuration + options.stepMs) sawInputEos = true
                        }
                    }
                }
                val outIndex = instance.dequeueOutputBuffer(info, 10_000)
                when {
                    outIndex >= 0 -> {
                        val presentationMs = info.presentationTimeUs / 1000
                        val shouldSample = presentationMs - lastSampledMs >= options.stepMs &&
                            presentationMs <= videoDuration
                        if (info.size > 0 && shouldSample) {
                            val image = instance.getOutputImage(outIndex)
                            val bitmap: Bitmap? = image?.let {
                                Bitmap.createBitmap(it.width, it.height, Bitmap.Config.ARGB_8888).also { bmp ->
                                    copyImageToBitmap(it, bmp)
                                }
                            }
                            if (bitmap != null) {
                                try {
                                    val scaled = if (bitmap.width != targetWidth || bitmap.height != targetHeight) {
                                        Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
                                    } else {
                                        bitmap
                                    }
                                    val faces = sampler.detect(scaled).map { rect ->
                                        // FaceDetector 只看画面内部，这里把宽高按"整帧"归一
                                        FaceTrackBuilder.Detection(presentationMs, normalize(rect))
                                    }
                                    frames += faces
                                    lastSampledMs = presentationMs
                                    decodedFrames++
                                    if (scaled != bitmap) scaled.recycle()
                                } finally {
                                    bitmap.recycle()
                                }
                            }
                        }
                        instance.releaseOutputBuffer(outIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) sawOutputEos = true
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                }
            }
        } catch (e: Exception) {
            Log.w("AvatarPin", "video sampling failed: ${e.message}")
            warnings += "视频解码失败：" + (e.message ?: e.javaClass.simpleName)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }

        val tracks = FaceTrackBuilder.build(frames)
        val unsampled = if (durationMs > options.maxDurationMs) {
            options.maxDurationMs until durationMs
        } else {
            null
        }
        if (frames.isEmpty()) warnings += "没有采样到可跟踪的人脸"
        return TrackerResult(tracks.toList(), decodedFrames, durationMs, unsampled, warnings)
    }

    /** 把解码出的 YUV Image 画进位图（平台 Bitmap 不能直接从 Image 创建）。 */
    private fun copyImageToBitmap(image: android.media.Image, target: Bitmap) {
        val yuv = android.graphics.YuvImage(
            yuvBytes(image),
            android.graphics.ImageFormat.NV21,
            image.width,
            image.height,
            null,
        )
        java.io.ByteArrayOutputStream().use { stream ->
            yuv.compressToJpeg(android.graphics.Rect(0, 0, image.width, image.height), 90, stream)
            val bytes = stream.toByteArray()
            val decoded = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (decoded != null) {
                android.graphics.Canvas(target).drawBitmap(decoded, 0f, 0f, null)
                decoded.recycle()
            }
        }
    }

    /** YUV_420_888 → NV21（平台 FaceDetector/YuvImage 的输入格式）。 */
    private fun yuvBytes(image: android.media.Image): ByteArray {
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val width = image.width
        val height = image.height
        val out = ByteArray(width * height * 3 / 2)
        var offset = 0
        val yBuffer = yPlane.buffer
        val rowStride = yPlane.rowStride
        val pixelStride = yPlane.pixelStride
        for (row in 0 until height) {
            val base = row * rowStride
            for (col in 0 until width) {
                out[offset++] = yBuffer.get(base + col * pixelStride)
            }
        }
        val chromaHeight = height / 2
        val chromaWidth = width / 2
        val vBuffer = vPlane.buffer
        val uBuffer = uPlane.buffer
        for (row in 0 until chromaHeight) {
            for (col in 0 until chromaWidth) {
                val vIndex = row * vPlane.rowStride + col * vPlane.pixelStride
                val uIndex = row * uPlane.rowStride + col * uPlane.pixelStride
                out[offset++] = vBuffer.get(vIndex)
                out[offset++] = uBuffer.get(uIndex)
            }
        }
        return out
    }

    /** 采样器返回的坐标本来就是相对该帧的归一化值，这里只做防御性夹取。 */
    private fun normalize(rect: app.avatarpin.model.FaceRect): app.avatarpin.model.FaceRect =
        rect.copy(
            centerX = rect.centerX.coerceIn(0.0, 1.0),
            centerY = rect.centerY.coerceIn(0.0, 1.0),
            width = rect.width.coerceIn(0.01, 1.0),
            height = rect.height.coerceIn(0.01, 1.0),
        )
}
