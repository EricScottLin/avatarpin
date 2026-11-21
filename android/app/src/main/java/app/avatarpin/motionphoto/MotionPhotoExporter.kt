package app.avatarpin.motionphoto

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * 动态照片导出流水线（Android）。
 *
 * 数据流：原图（含内嵌视频）→ 探测出视频区间 → 把视频**原样复制**成临时 mp4 →
 * 用系统 [MediaExtractor]/[MediaMuxer] 校验并统一容器（不重新编码）→ 与合成后的新主图
 * 一起交给 [MotionPhotoPackager] 写出标准 Motion Photo 1.0 → 回读自检 → 交给调用方落盘。
 *
 * 产品红线：
 * 1. **原始声音必须保留**：音视频轨直接 passthrough 复制；复制后强制校验音频轨仍在。
 * 2. **失败不留垃圾**：中间文件写在 `cacheDir/export-<uuid>/`，无论成功失败都在 `finally` 删除。
 * 3. **写库前自检**：结果必须能被自己的探测实现识别、且音频轨仍在，才允许写 MediaStore。
 * 4. **绝不修改原图**：只读原文件，输出永远是新的文件与新的 MediaStore 行。
 *
 * 能力状态：`codeReady` —— 需要真机验收（图库能否播放、声音是否同步），见
 * `docs/reports/ANDROID_DEVICE_REPORT.md`。JVM 单测覆盖结构层（打包/自检/区间复制），
 * 平台层（MediaMuxer）由 Robolectric 跑通"无编解码器时安全降级"的分支。
 */
object MotionPhotoExporter {

    sealed class ExportError(message: String, cause: Throwable? = null) : Exception(message, cause) {
        object InputNotMotionPhoto : ExportError("源文件不是可识别的动态照片")
        object NoVideoTrack : ExportError("源文件中找不到视频轨")
        class AudioLost(val reason: String) : ExportError("原始声音无法保留：$reason")
        class MuxFailed(val reason: String) : ExportError("视频封装失败：$reason")
        class VerifyFailed(val reason: String) : ExportError("导出结果自检失败：$reason")
        class Io(val reason: String, cause: Throwable) : ExportError("读写失败：$reason", cause)
    }

    /** 导出结果（用于 UI 展示与真机报告）。 */
    data class Result(
        val outputFile: File,
        val bytes: Long,
        val durationMs: Long?,
        val hasAudio: Boolean,
        val family: String,
        /** 实际发生的降级（空表示无损）。必须原样展示给用户，不允许静默降级。 */
        val degradations: List<String> = emptyList(),
    ) {
        val isLossless: Boolean get() = degradations.isEmpty()
    }

    /**
     * 导出动态照片。
     *
     * @param source 原动态照片文件（只读，不会被修改）
     * @param composedJpeg 已合成头像的新主图 JPEG（像素尺寸/方向必须与原主图一致）
     * @param outputFile 目标文件
     * @param cacheDir 临时目录（通常 `context.cacheDir`）
     */
    fun export(
        source: File,
        composedJpeg: ByteArray,
        outputFile: File,
        cacheDir: File,
        presentationTimestampUs: Long? = null,
    ): Result {
        val degradations = ArrayList<String>()
        val workDir = File(cacheDir, "export-" + java.util.UUID.randomUUID()).apply { mkdirs() }
        try {
            val bundle = MotionPhotoProbe.probe(source) ?: throw ExportError.InputNotMotionPhoto
            val videoFile = File(workDir, "video.mp4")
            copyRange(source, videoFile, bundle.video.range.offset, bundle.video.range.length)
            if (videoFile.length() != bundle.video.range.length) {
                throw ExportError.Io("视频区间复制不完整", java.io.EOFException())
            }
            val normalized = normalizeContainer(videoFile, workDir, degradations)
            val packed = MotionPhotoPackager.pack(
                MotionPhotoPackager.Options(
                    jpegBytes = composedJpeg,
                    videoBytes = normalized.readBytes(),
                    sourceBundle = bundle,
                    presentationTimestampUs = presentationTimestampUs ?: bundle.cover.presentationUs,
                ),
            )
            val result = MotionPhotoProbe.probe(packed) ?: throw ExportError.VerifyFailed("打包结果不被识别为动态照片")
            if (bundle.video.hasAudio && !result.video.hasAudio) {
                throw ExportError.AudioLost("封装后音频轨丢失")
            }
            if (result.video.range.length != normalized.length()) {
                throw ExportError.VerifyFailed("视频长度与封装声明不一致")
            }
            writeAtomically(outputFile, packed)
            return Result(
                outputFile = outputFile,
                bytes = outputFile.length(),
                durationMs = result.video.durationMs,
                hasAudio = result.video.hasAudio,
                family = result.family.wireName,
                degradations = degradations,
            )
        } finally {
            workDir.deleteRecursively()
        }
    }

    /** 把内嵌视频区间流式复制成独立文件（64KB 缓冲，不整体读入内存）。 */
    fun copyRange(source: File, target: File, offset: Long, length: Long) {
        FileInputStream(source).use { input ->
            var skipped = 0L
            while (skipped < offset) {
                val step = input.skip(offset - skipped)
                if (step <= 0) throw ExportError.Io("源文件在视频区间前提前结束", java.io.EOFException())
                skipped += step
            }
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(64 * 1024)
                var remaining = length
                while (remaining > 0) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (read < 0) throw ExportError.Io("源文件视频区间被截断", java.io.EOFException())
                    output.write(buffer, 0, read)
                    remaining -= read
                }
            }
        }
    }

    /**
     * 用系统 MediaExtractor/MediaMuxer 统一容器（passthrough，不解码）。
     *
     * 为什么需要：部分厂商写入的视频品牌为 `3gp4`、缺少 `isom/mp42` 兼容声明，或带
     * 非常规 box 顺序，直接拼进 JPEG 后图库可能拒绝识别。重封装（sample 数据原样搬运，
     * 不经过编解码器）能统一成标准 mp4，同时**保持音频码流比特级不变**。
     * 重封装不可用时退化为原样复制，并把降级原因写进结果（不允许静默）。
     */
    internal fun normalizeContainer(videoFile: File, workDir: File, degradations: MutableList<String>): File {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            extractor.setDataSource(videoFile.absolutePath)
            var videoTrack = -1
            var audioTrack = -1
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                when (format.getString(MediaFormat.KEY_MIME)?.substringBefore('/')) {
                    "video" -> if (videoTrack < 0) videoTrack = i
                    "audio" -> if (audioTrack < 0) audioTrack = i
                }
            }
            if (videoTrack < 0) throw ExportError.NoVideoTrack
            if (audioTrack < 0) degradations.add("源视频本身无音轨")

            val target = File(workDir, "normalized.mp4")
            muxer = MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outVideo = muxer.addTrack(extractor.getTrackFormat(videoTrack))
            val outAudio = if (audioTrack >= 0) muxer.addTrack(extractor.getTrackFormat(audioTrack)) else -1
            muxer.start()
            copyTrack(extractor, videoTrack, muxer, outVideo)
            if (audioTrack >= 0) copyTrack(extractor, audioTrack, muxer, outAudio)
            muxer.stop()
            muxer.release()
            muxer = null
            target.takeIf { it.length() > 0 } ?: throw ExportError.MuxFailed("重封装产出为空文件")
        } catch (e: ExportError) {
            throw e
        } catch (e: Exception) {
            // 明确降级：使用原样复制的字节（结构仍合法，只是容器品牌可能非标准）
            degradations.add("视频容器未重封装（" + e.javaClass.simpleName + "），按原始字节写入")
            videoFile
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun copyTrack(extractor: MediaExtractor, trackIndex: Int, muxer: MediaMuxer, outTrack: Int) {
        extractor.selectTrack(trackIndex)
        val bufferInfo = MediaCodec.BufferInfo()
        val buffer: ByteBuffer = ByteBuffer.allocateDirect(1 shl 21) // 2MB，覆盖高码率 4K 单帧
        try {
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                // MediaMuxer 只认 MediaCodec 的 BUFFER_FLAG_*；MediaExtractor 的 SAMPLE_FLAG_* 数值不同，
                // 直接透传会让关键帧标记错位（部分机型播放器因此解不出画面）。这里只保留"同步帧"语义。
                val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                bufferInfo.set(0, size, extractor.sampleTime, flags)
                muxer.writeSampleData(outTrack, buffer, bufferInfo)
                if (!extractor.advance()) break
            }
        } finally {
            runCatching { extractor.unselectTrack(trackIndex) }
        }
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, target.name + ".part")
        try {
            FileOutputStream(temp).use { it.write(bytes) }
            if (target.exists() && !target.delete()) {
                throw ExportError.Io("无法覆盖目标文件", java.io.IOException(target.absolutePath))
            }
            if (!temp.renameTo(target)) {
                throw ExportError.Io("无法写入目标文件", java.io.IOException(target.absolutePath))
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /** 导出前检查：返回给用户看的理由（null 表示可以导出动态照片）。 */
    fun preflight(source: File): String? {
        val bundle = MotionPhotoProbe.probe(source) ?: return "这不是动态照片，只能导出为普通照片"
        if (bundle.video.durationMs == null) return "无法读取视频时长，动态照片导出可能失败"
        if (bundle.trailingUnclaimed > 0) return "视频后存在无法识别的数据，将剥离后导出"
        return null
    }
}
