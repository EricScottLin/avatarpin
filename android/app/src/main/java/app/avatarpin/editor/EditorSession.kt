package app.avatarpin.editor

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import app.avatarpin.face.FaceDetectorService
import app.avatarpin.face.FaceTrackBuilder
import app.avatarpin.media.ImageCodec
import app.avatarpin.media.MotionFaceTracker
import app.avatarpin.motionphoto.MotionPhotoExporter
import app.avatarpin.media.PhotoMetadata
import app.avatarpin.model.AvatarPinProject
import app.avatarpin.model.Canvas
import app.avatarpin.model.FaceRect
import app.avatarpin.model.Keyframe
import app.avatarpin.model.PersonSlot
import app.avatarpin.model.SlotStatus
import app.avatarpin.model.SourceInfo
import app.avatarpin.model.Sticker
import app.avatarpin.motionphoto.MotionPhotoPackager
import app.avatarpin.motionphoto.MotionPhotoProbe
import app.avatarpin.render.AvatarCompositor
import java.io.File

/**
 * 一次"编辑会话"的编排层：把平台能力（解码、检测、跟踪、导出）串成编辑器需要的步骤。
 *
 * 分层的理由：`EditorCore` 是纯状态机（可在 JVM 上逐条断言），本项目其余部分
 * （Compose UI / 导出 / 相册）只通过本类访问平台 API。所有耗时操作都是**同步阻塞**的，
 * 由调用方（ViewModel）放到 IO 线程；这样单元测试可以直接调用、不需要协程调度器。
 */
class EditorSession(private val context: Context) {

    /** 导入结果：原始字节 + 画布 + 检测到的人 + 探测到的格式信息。 */
    data class Opened(
        val uri: Uri,
        val sourceBytes: ByteArray,
        val canvas: Canvas,
        val people: List<PersonSlot>,
        val project: AvatarPinProject,
        val hasGps: Boolean,
        val isMotionPhoto: Boolean,
        val trackWarnings: List<String>,
        val faceCount: Int,
        /** 原始 MIME（存档恢复时需要把它写回 meta，便于下次恢复时少一次探测）。 */
        val mimeType: String? = null,
    )

    /**
     * 打开一张照片（静态或动态）。
     *
     * @param onProgress 进度回调用在 UI 上显示"正在识别人脸 / 正在跟踪视频"，
     *   参数是给用户看的中文文案。
     */
    fun open(uri: Uri, onProgress: (String) -> Unit = {}): Opened {
        onProgress("读取图片…")
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalArgumentException("无法打开图片")
        return openBytes(uri, bytes, context.contentResolver.getType(uri), null, onProgress)
    }

    /**
     * 从内存字节打开（与 [open] 同一流程）。单测直接喂按钮字节，避免依赖 ContentResolver。
     */
    fun openBytes(
        uri: Uri,
        bytes: ByteArray,
        mimeType: String?,
        sourceFile: File? = null,
        onProgress: (String) -> Unit = {},
    ): Opened {
        val meta = PhotoMetadata.read(bytes, mimeType)

        onProgress("识别人脸…")
        val upright: Bitmap = loadUprightBitmap(bytes, meta.exifOrientation)
        val detections = try {
            detectFacesBlocking(upright)
        } finally {
            upright.recycle()
        }
        var tracks = emptyList<app.avatarpin.model.FaceTrack>()
        val warnings = ArrayList<String>()

        val bundle = (sourceFile?.let { runCatching { MotionPhotoProbe.probe(it) }.getOrNull() })
            ?: runCatching { MotionPhotoProbe.probe(bytes) }.getOrNull()
        var isMotion = bundle != null
        if (isMotion && bundle != null) {
            onProgress("跟踪视频中的人脸…")
            val workDir = File(context.cacheDir, "track-" + java.util.UUID.randomUUID()).apply { mkdirs() }
            try {
                val video = File(workDir, "video.mp4")
                // 视频区间来自原文件；没有原文件时用内存字节落一份临时副本
                val container = sourceFile ?: File(workDir, "source.bin").also { it.writeBytes(bytes) }
                MotionPhotoExporter.copyRange(
                    container,
                    video,
                    bundle.video.range.offset,
                    bundle.video.range.length,
                )
                val tracked = MotionFaceTracker.track(video.absolutePath, workDir)
                tracks = tracked.tracks
                warnings += tracked.warnings
                if (tracked.unsampledRangeMs != null) {
                    warnings += "只跟踪了前 ${tracked.unsampledRangeMs.first / 1000} 秒，之后头像保持不动"
                }
            } catch (e: Exception) {
                // 跟踪失败不是致命错误：退化为"只贴封面帧"，并在 UI 上明说
                isMotion = false
                warnings += "视频跟踪失败，将只处理封面画面：" + (e.message ?: e.javaClass.simpleName)
            } finally {
                workDir.deleteRecursively()
            }
        }

        // 把静态检测结果与视频轨迹按"离封面帧最近的关键帧"配对
        val people = buildPeople(detections, tracks)
        val sourceInfo = if (bundle != null && isMotion) {
            EditorCore.motionSource(
                family = bundle.family.wireName,
                durationMs = bundle.video.durationMs,
                coverTimestampMs = bundle.cover.coverMs.toLong(),
                hasAudio = bundle.video.hasAudio,
                kind = SourceInfo.SourceKind.MOTION_PHOTO,
            )
        } else {
            SourceInfo(kind = SourceInfo.SourceKind.PHOTO, isMotionPhoto = false)
        }
        val project = EditorCore.toProject(meta.canvas, sourceInfo, people)
        return Opened(
            uri = uri,
            sourceBytes = bytes,
            canvas = meta.canvas,
            people = people,
            project = project,
            hasGps = meta.hasGps,
            isMotionPhoto = isMotion,
            trackWarnings = warnings,
            faceCount = detections.size,
            mimeType = mimeType,
        )
    }

    /** 静态检测（阻塞等待 ML Kit 回调）。检测器初始化失败时返回空列表并记日志，不抛异常。 */
    private fun detectFacesBlocking(bitmap: Bitmap): List<FaceRect> {
        var result: List<FaceRect>? = null
        var error: Exception? = null
        val latch = java.util.concurrent.CountDownLatch(1)
        FaceDetectorService.detectInPhoto(
            context,
            bitmap,
            onSuccess = { detected ->
                result = detected.map { it.rect }
                latch.countDown()
            },
            onError = { e ->
                error = e
                latch.countDown()
            },
        )
        latch.await(30, java.util.concurrent.TimeUnit.SECONDS)
        if (error != null) android.util.Log.w("AvatarPin", "face detection failed", error)
        return result ?: emptyList()
    }

    /** 加载"正向"位图（已应用 EXIF 方向，坐标与画布一致）。 */
    private fun loadUprightBitmap(bytes: ByteArray, exifOrientation: Int): Bitmap {
        val bitmap = ImageCodec.toBitmap(ImageCodec.decode(bytes, 2048))
        // 复用 PhotoMetadata 的旋转逻辑（保证与画布尺寸推导用的是同一套规则）
        return PhotoMetadata.rotateByExif(bitmap, exifOrientation).also {
            if (it != bitmap) bitmap.recycle()
        }
    }

    /**
     * 把检测到的人脸与轨迹配对：轨迹按"首个关键帧更靠近封面"排序后依次绑定，
     * 绑定后槽位的 `track` 生效，播放/导出时按时间取位置。
     */
    fun buildPeople(detections: List<FaceRect>, tracks: List<app.avatarpin.model.FaceTrack>): List<PersonSlot> {
        val people = EditorCore.peopleFromFaces(detections)
        if (tracks.isEmpty()) return people
        val remaining = tracks.sortedBy { it.keyframes.firstOrNull()?.timestampMs ?: Long.MAX_VALUE }.toMutableList()
        return people.map { person ->
            val track = remaining.minByOrNull { track ->
                val first = track.keyframes.firstOrNull() ?: return@minByOrNull Double.MAX_VALUE
                kotlin.math.hypot(first.centerX - person.coverFace.centerX, first.centerY - person.coverFace.centerY)
            }
            if (track == null) {
                person.copy(status = SlotStatus.TRACKING_UNCERTAIN)
            } else {
                remaining.remove(track)
                person.copy(
                    track = track,
                    status = if (person.avatarRef == null) SlotStatus.UNASSIGNED else SlotStatus.READY,
                )
            }
        }
    }

    /**
     * 渲染导出用的主图。
     *
     * @param avatarsRef avatarRef → 圆形头像 RGBA（由 `AvatarStore` 提供）
     * @param frameTimestampMs 动态照片时取哪一帧的贴纸位置；null 表示静态照片/封面帧
     */
    fun render(
        opened: Opened,
        project: AvatarPinProject,
        avatars: Map<String, AvatarCompositor.RgbaImage>,
        frameTimestampMs: Long? = null,
    ): AvatarCompositor.RgbaImage {
        val missing = AvatarCompositor.missingAvatarRefs(project, avatars)
        require(missing.isEmpty()) { "缺少头像图：$missing" }
        val sourceImage = ImageCodec.decode(opened.sourceBytes, 4096)
        val effective = if (frameTimestampMs == null) {
            project
        } else {
            EditorCore.atTimestamp(project, frameTimestampMs)
        }
        return AvatarCompositor.renderFrame(sourceImage, effective, avatars)
    }

    /** 导出静态照片（JPEG）。返回值用于写 MediaStore 与展示"已保存"提示。 */
    fun exportStill(opened: Opened, project: AvatarPinProject, avatars: Map<String, AvatarCompositor.RgbaImage>): ByteArray {
        val rendered = render(opened, project, avatars)
        return ImageCodec.encodeJpeg(rendered, quality = 95)
    }

    /**
     * 导出动态照片。返回文件 + 降级说明；调用方负责把它写进 MediaStore（`RELATIVE_PATH=DCIM/AvatarPin`）。
     */
    fun exportMotion(
        opened: Opened,
        project: AvatarPinProject,
        avatars: Map<String, AvatarCompositor.RgbaImage>,
        outputFile: File,
    ): MotionPhotoExporter.Result {
        val jpeg = exportStill(opened, project, avatars)
        // 动态照片主图必须是 JPEG；源是 HEIC 时内容会变成 JPEG，容器不变，图库仍可播放
        val sourceFile = File(context.cacheDir, "source-" + java.util.UUID.randomUUID() + ".jpg")
        try {
            sourceFile.writeBytes(opened.sourceBytes)
            return MotionPhotoExporter.export(sourceFile, jpeg, outputFile, context.cacheDir)
        } finally {
            sourceFile.delete()
        }
    }

}
