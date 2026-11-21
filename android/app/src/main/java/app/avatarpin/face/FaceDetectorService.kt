package app.avatarpin.face

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.media.FaceDetector
import app.avatarpin.model.FaceRect
import android.util.Log

/**
 * 人脸检测（离线）。
 *
 * **能力现状（必须诚实标注）**：
 * - 静态照片：优先用 ML Kit 面部检测（`mlkit-face-detection`，随 APK 离线内置），
 *   可给出置信度、眼睛位置与轮廓，精度好；
 * - 视频逐帧跟踪：ML Kit 的输入是静态图，若每帧都走 ML Kit，低端机上 30fps×3 秒
 *   （约 90 帧）的耗时不可接受；因此提供 [FrameFaceSampler]，用 Android 自带的
 *   `android.media.FaceDetector` 做快速采样（它能给出 0.0–1.0 的置信度，但只支持正面、
 *   且对光照敏感）。
 *
 * 这也是为什么 `docs/PLAN.md` 里把"动态照片逐帧跟踪"的能力标为 **codeReady / 待真机评估**，
 * 而不是"已支持"：检测质量与设备性能必须靠真机报告（D 类验收）证明。
 * 若真机报告显示采样精度不足，降级方案是"只在封面帧检测 + 明确提示用户"，
 * 绝不用不可靠轨迹覆盖视频内容（宁可少贴，不能贴错）。
 */
object FaceDetectorService {

    /** 检测结果（已归一化到"已应用方向后的画面"，0…1）。 */
    data class Detected(val rect: FaceRect, val landmarks: Map<String, PointF> = emptyMap())

    /** ML Kit 可用性（运行时探测，不缓存错误原因，便于诊断）。 */
    fun mlKitAvailable(context: Context): Boolean = runCatching {
        val options = com.google.mlkit.vision.face.FaceDetectorOptions.Builder()
            .setPerformanceMode(com.google.mlkit.vision.face.FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .setLandmarkMode(com.google.mlkit.vision.face.FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setMinFaceSize(0.05f)
            .build()
        com.google.mlkit.vision.face.FaceDetection.getClient(options).close()
    }.isSuccess

    /**
     * 静态照片的人脸检测（ML Kit，异步）。返回按阅读顺序排序的结果。
     *
     * [onError] 会被调用而不是抛出（检测失败不应让"编辑照片"整体不可用，
     * 用户可以手动添加贴纸）。
     */
    fun detectInPhoto(
        context: Context,
        bitmap: Bitmap,
        onSuccess: (List<Detected>) -> Unit,
        onError: (Exception) -> Unit = {},
    ) {
        val options = com.google.mlkit.vision.face.FaceDetectorOptions.Builder()
            .setPerformanceMode(com.google.mlkit.vision.face.FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .setLandmarkMode(com.google.mlkit.vision.face.FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setMinFaceSize(0.05f)
            .build()
        val detector = com.google.mlkit.vision.face.FaceDetection.getClient(options)
        val input = com.google.mlkit.vision.common.InputImage.fromBitmap(bitmap, 0)
        detector.process(input)
            .addOnSuccessListener { faces ->
                detector.close()
                val width = bitmap.width.toDouble()
                val height = bitmap.height.toDouble()
                val detected = faces.map { face ->
                    val box = face.boundingBox
                    val landmarks = LinkedHashMap<String, PointF>()
                    face.getLandmark(com.google.mlkit.vision.face.FaceLandmark.LEFT_EYE)?.let {
                        landmarks["leftEye"] = it.position
                    }
                    face.getLandmark(com.google.mlkit.vision.face.FaceLandmark.RIGHT_EYE)?.let {
                        landmarks["rightEye"] = it.position
                    }
                    face.getLandmark(com.google.mlkit.vision.face.FaceLandmark.NOSE_BASE)?.let {
                        landmarks["nose"] = it.position
                    }
                    Detected(
                        rect = FaceRect(
                            centerX = box.exactCenterX().toDouble() / width,
                            centerY = box.exactCenterY().toDouble() / height,
                            width = box.width().toDouble() / width,
                            height = box.height().toDouble() / height,
                            rotationDeg = face.headEulerAngleZ.toDouble(),
                            // ML Kit 不直接给置信度（只有 trackingId 与轮廓），
                            // 这里用"轮廓点数量"作为把握程度：轮廓越完整说明越确定是脸。
                            confidence = confidenceFromContours(face),
                        ),
                        landmarks = landmarks,
                    )
                }
                onSuccess(app.avatarpin.render.InteractionGeometry.readingOrder(detected.map { it.rect })
                    .map { rect -> detected.first { it.rect === rect } })
            }
            .addOnFailureListener { error ->
                detector.close()
                onError(error as? Exception ?: Exception(error))
            }
    }

    /**
     * ML Kit 不暴露检测分数，用轮廓点数量近似（0.6–0.98）。
     * 少于 6 个轮廓点（侧脸、遮挡）会被压到 0.6 以下，从而触发 needsReview。
     */
    private fun confidenceFromContours(face: com.google.mlkit.vision.face.Face): Double {
        val contours = face.allContours.count { it.points.isNotEmpty() }
        return when {
            contours >= 12 -> 0.98
            contours >= 8 -> 0.92
            contours >= 6 -> 0.85
            contours >= 4 -> 0.7
            else -> 0.55
        }
    }

    /**
     * 逐帧采样（视频轨迹用）：用平台 `FaceDetector`，可控的采样间隔。
     *
     * 之所以在这里画到 RGB_565 临时画布：`FaceDetector.findFaces` 只接受 565 位图，
     * 且对输入分辨率敏感（太大很慢、太小漏检）。
     */
    class FrameFaceSampler(
        private val targetLongestSide: Int = 480,
        private val maxFaces: Int = 16,
    ) {
        private val paint = Paint()

        /** 对一帧做检测，返回归一化结果（调用方负责把帧缩放到统一尺寸后传入）。 */
        fun detect(bitmap: Bitmap): List<FaceRect> {
            val scale = minOf(1.0, targetLongestSide.toDouble() / maxOf(bitmap.width, bitmap.height))
            val width = (bitmap.width * scale).toInt().coerceAtLeast(8) and 0xFFFE // 565 位图要求偶数宽
            val height = (bitmap.height * scale).toInt().coerceAtLeast(8)
            val small = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
            try {
                val canvas = Canvas(small)
                paint.isFilterBitmap = true
                canvas.drawBitmap(
                    bitmap,
                    android.graphics.Rect(0, 0, bitmap.width, bitmap.height),
                    android.graphics.Rect(0, 0, width, height),
                    paint,
                )
                val detector = FaceDetector(width, height, maxFaces)
                val faces = arrayOfNulls<FaceDetector.Face>(maxFaces)
                val found = detector.findFaces(small, faces)
                val out = ArrayList<FaceRect>(found)
                for (i in 0 until found) {
                    val face = faces[i] ?: continue
                    val mid = PointF()
                    face.getMidPoint(mid)
                    val eyeDistance = face.eyesDistance()
                    // 用双眼间距推算脸宽：经验系数 2.4（覆盖脸颊），高度按 4:5 估计
                    // 归一化坐标：x 除以宽、y 除以高。FaceDetector 的 eyesDistance 是像素，
                    // 双眼间距约占脸宽的 1/2.4，脸高约为脸宽的 1.25 倍（正脸经验比例）。
                    val faceWidth = (eyeDistance * 2.4) / width
                    val faceHeight = faceWidth * 1.25 * (width.toDouble() / height)
                    out += FaceRect(
                        centerX = (mid.x / width).toDouble(),
                        centerY = (mid.y / height).toDouble(),
                        width = faceWidth,
                        height = faceHeight,
                        confidence = face.confidence().toDouble(),
                    )
                }
                return out
            } catch (e: Throwable) {
                // 平台检测器在某些设备上会抛异常：不打断导出流程，只是"这一帧没检测到"
                Log.w("AvatarPin", "face sampling failed: ${e.message}")
                return emptyList()
            } finally {
                small.recycle()
            }
        }
    }
}
