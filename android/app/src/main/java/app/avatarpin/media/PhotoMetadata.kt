package app.avatarpin.media

import android.content.Context
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import app.avatarpin.model.Canvas
import app.avatarpin.model.Orientation
import java.io.ByteArrayInputStream

/**
 * 读取原图的像素尺寸与方向。
 *
 * 为什么必须显式处理方向：手机拍的照片里像素往往是"横着存的"，靠 EXIF 方向标记竖过来。
 * 如果按原始像素建画布而不应用方向，所有人脸坐标都会旋转 90°，头像会贴到画面外。
 * 因此这里统一返回"已应用方向后的画布尺寸"，与 `AvatarPalette`/检测器使用同一坐标系。
 *
 * 绝不修改原文件：EXIF 只读。也绝不把 EXIF 里的位置/设备信息带进工程文件（隐私）。
 */
object PhotoMetadata {

    data class Info(
        val canvas: Canvas,
        /** EXIF 方向（1…8）；1 表示无需旋转。 */
        val exifOrientation: Int,
        val hasGps: Boolean,
        val mimeType: String?,
    )

    fun read(context: Context, uri: Uri): Info {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalArgumentException("无法读取图片：$uri")
        return read(bytes, context.contentResolver.getType(uri))
    }

    fun read(bytes: ByteArray, mimeType: String? = null): Info {
        val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        val rawWidth = options.outWidth
        val rawHeight = options.outHeight
        require(rawWidth > 0 && rawHeight > 0) { "无法解析图片尺寸" }

        val exif = runCatching { ExifInterface(ByteArrayInputStream(bytes)) }.getOrNull()
        val orientation = exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            ?: ExifInterface.ORIENTATION_NORMAL
        // 只判断"有没有位置信息"（用于导入时提醒用户），绝不读取/保存具体经纬度
        val hasGps = exif?.getAttribute(ExifInterface.TAG_GPS_LATITUDE) != null

        val rotated = orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
            orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
            orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
            orientation == ExifInterface.ORIENTATION_TRANSVERSE

        val (width, height) = if (rotated) rawHeight to rawWidth else rawWidth to rawHeight
        val uiOrientation = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> Orientation.RIGHT
            ExifInterface.ORIENTATION_ROTATE_180 -> Orientation.DOWN
            ExifInterface.ORIENTATION_ROTATE_270 -> Orientation.LEFT
            else -> Orientation.UP
        }
        return Info(
            canvas = Canvas(orientation = uiOrientation, width = width, height = height),
            exifOrientation = orientation,
            hasGps = hasGps,
            mimeType = mimeType,
        )
    }

    /**
     * 检测器/渲染用的"正向位图"：加载时按方向旋转，使坐标与 [Canvas] 一致。
     *
     * 返回的 Bitmap 由调用方负责 `recycle()`。
     */
    fun loadUpright(context: Context, uri: Uri, maxDimension: Int = 2048): android.graphics.Bitmap {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalArgumentException("无法读取图片：$uri")
        val info = read(bytes, context.contentResolver.getType(uri))
        val image = ImageCodec.decode(bytes, maxDimension)
        return rotateByExif(ImageCodec.toBitmap(image), info.exifOrientation)
    }

    /**
     * 按 EXIF 方向旋转/镜像位图，返回"正向"位图。
     *
     * 统一成这一处的原因是：画布尺寸推导（[read]）与像素旋转必须用同一套规则，
     * 否则检测坐标与画布之间会有 90° 的系统偏差。
     */
    fun rotateByExif(bitmap: android.graphics.Bitmap, exifOrientation: Int): android.graphics.Bitmap {
        val matrix = android.graphics.Matrix()
        when (exifOrientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> Unit
        }
        if (matrix.isIdentity) return bitmap
        // 调用方负责回收入参（这里不 recycle，避免同一位图被两个 owner 重复释放）
        return android.graphics.Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
}
