package app.avatarpin.editor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import app.avatarpin.render.AvatarCompositor
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 头像素材库：把用户选中的"头像照片"处理成可复用、可持久化的贴纸素材。
 *
 * 三条产品约束：
 * 1. **头像不是人脸数据**：只保存裁好的小图（最长边 256px），不保存 embedding/特征，
 *    也不保存原始照片路径——这点与工程文件的 `x-forbiddenKeys` 一致；
 * 2. **用户能选**：同一张图里可以自动裁出所有人脸（"用合照里每个人当头像"），
 *    也可以框选任意区域；
 * 3. **可重复使用**：`avatarRef` 用 `local-<hash>` 标识（内容寻址，与契约里的 `local-` 前缀一致）。
 *    当前实现只在**内存**里持有素材（同一编辑会话内复用），会话结束即丢弃；
 *    落盘（应用私有目录 + 随工程删除）留给"工程可再编辑"的后续版本，
 *    `encodePng`/`decodePng` 已经提供了序列化所需的两半，届时只需接一个目录。
 *    `uuid:/asset:` 前缀留给"引用工程里已保存的头像"。
 */
object AvatarStore {

    const val AVATAR_MAX_SIZE = 256
    const val DEFAULT_BORDER_WIDTH = 0.004
    const val DEFAULT_BORDER_COLOR = "#FFFFFF"

    data class AvatarAsset(
        val ref: String,
        val width: Int,
        val height: Int,
        /** RGBA 缓冲（内存中直接复用，避免反复解码）。 */
        val image: AvatarCompositor.RgbaImage,
    )

    /**
     * 从整张照片里裁出一个圆形头像。
     *
     * @param box 裁剪框（相对整图归一化的中心 + 宽高），通常来自人脸检测结果
     * @param paddingRatio 外扩比例：人脸框贴太紧会切掉头发和下巴，默认外扩 25%
     */
    fun cropAvatar(
        photo: AvatarCompositor.RgbaImage,
        box: app.avatarpin.model.FaceRect,
        paddingRatio: Double = 0.25,
    ): AvatarCompositor.RgbaImage {
        val centerX = box.centerX * photo.width
        val centerY = box.centerY * photo.height
        // 以"脸宽"为基准取正方形边长，再按像素宽高比换算成 y 方向尺寸
        val side = max(8.0, box.width * (1 + paddingRatio) * photo.width)
        val half = side / 2
        val left = (centerX - half).coerceIn(0.0, max(0.0, photo.width - side))
        val top = (centerY - half).coerceIn(0.0, max(0.0, photo.height - side))
        val size = min(side, min(photo.width.toDouble(), photo.height.toDouble()))

        val outSize = AVATAR_MAX_SIZE
        val out = AvatarCompositor.RgbaImage(outSize, outSize, IntArray(outSize * outSize * 4))
        val radius = outSize / 2.0
        for (y in 0 until outSize) {
            for (x in 0 until outSize) {
                val dx = x + 0.5 - radius
                val dy = y + 0.5 - radius
                val distance = kotlin.math.hypot(dx, dy)
                val j = (y * outSize + x) * 4
                if (distance > radius) continue
                // 双线性插值采样，避免缩小后出现锯齿
                val sx = left + (x + 0.5) / outSize * size
                val sy = top + (y + 0.5) / outSize * size
                sampleBilinear(photo, sx, sy, out.data, j)
                // 边缘 1px 抗锯齿
                out.data[j + 3] = (out.data[j + 3] * (radius - distance).coerceIn(0.0, 1.0)).toInt().coerceIn(0, 255)
            }
        }
        return out
    }

    /** 双线性采样（越界按边缘像素处理）。 */
    internal fun sampleBilinear(src: AvatarCompositor.RgbaImage, x: Double, y: Double, dst: IntArray, dstIndex: Int) {
        val x0 = kotlin.math.floor(x - 0.5).toInt().coerceIn(0, src.width - 1)
        val y0 = kotlin.math.floor(y - 0.5).toInt().coerceIn(0, src.height - 1)
        val x1 = (x0 + 1).coerceAtMost(src.width - 1)
        val y1 = (y0 + 1).coerceAtMost(src.height - 1)
        val fx = (x - 0.5) - x0
        val fy = (y - 0.5) - y0
        val i00 = (y0 * src.width + x0) * 4
        val i10 = (y0 * src.width + x1) * 4
        val i01 = (y1 * src.width + x0) * 4
        val i11 = (y1 * src.width + x1) * 4
        for (c in 0 until 4) {
            val top = src.data[i00 + c] * (1 - fx) + src.data[i10 + c] * fx
            val bottom = src.data[i01 + c] * (1 - fx) + src.data[i11 + c] * fx
            dst[dstIndex + c] = (top * (1 - fy) + bottom * fy).toInt().coerceIn(0, 255)
        }
    }

    /**
     * 生成默认头像（没有照片可裁时）——纯色圆底 + 序号，保证导出永远有东西可贴。
     * 这不是"占位符缺陷"，而是刻意的降级：用户可以先出图再替换头像。
     */
    fun placeholder(index: Int, size: Int = AVATAR_MAX_SIZE): AvatarCompositor.RgbaImage {
        val palette = listOf(
            "#FFB74D", "#4FC3F7", "#81C784", "#F06292", "#9575CD", "#FFD54F", "#4DB6AC", "#A1887F",
        )
        val color = AvatarCompositor.parseHex(palette[index.mod(palette.size)])
        val out = AvatarCompositor.RgbaImage(size, size, IntArray(size * size * 4))
        val radius = size / 2.0
        for (y in 0 until size) {
            for (x in 0 until size) {
                val dx = x + 0.5 - radius
                val dy = y + 0.5 - radius
                val distance = kotlin.math.hypot(dx, dy)
                val j = (y * size + x) * 4
                if (distance > radius) continue
                // 柔和径向渐变，让占位头像看起来像"素材"而不是报错图标
                val shade = 0.82 + 0.18 * (1 - distance / radius)
                out.data[j] = (color[0] * shade).toInt().coerceIn(0, 255)
                out.data[j + 1] = (color[1] * shade).toInt().coerceIn(0, 255)
                out.data[j + 2] = (color[2] * shade).toInt().coerceIn(0, 255)
                out.data[j + 3] = 255
            }
        }
        return out
    }

    /** 计算稳定的素材引用：内容哈希，避免同一头像重复存储。 */
    fun refFor(image: AvatarCompositor.RgbaImage): String {
        var hash = 0xcbf29ce484222325uL // FNV-1a 64
        for (byte in image.data) {
            hash = (hash xor (byte.toLong() and 0xFF).toULong()) * 0x100000001b3uL
        }
        val hex = java.lang.Long.toHexString(hash.toLong()).padStart(16, '0')
        return "local-" + hex
    }

    /** 贴纸描边：白色细边让头像在深色/浅色背景上都清晰（设计稿的默认样式）。 */
    fun withBorder(borderColor: Int = Color.WHITE, borderWidthPx: Float): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = borderWidthPx
        color = borderColor
    }
}

/**
 * 头像照片里的"可选脸"预览：把整张照片缩放后画出所有人脸框，让用户点选。
 */
object AvatarPickerRenderer {

    fun renderPickable(
        photo: Bitmap,
        faces: List<app.avatarpin.model.FaceRect>,
        selected: Int?,
        sizePx: Int,
    ): Bitmap {
        val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
        // 居中裁成正方形（cover 语义），与最终头像的裁切方式一致
        val side = min(photo.width, photo.height).toFloat()
        val srcRect = RectF(
            (photo.width.toFloat() - side) / 2f,
            (photo.height.toFloat() - side) / 2f,
            (photo.width.toFloat() + side) / 2f,
            (photo.height.toFloat() + side) / 2f,
        )
        canvas.drawBitmap(photo, android.graphics.Rect(srcRect.left.toInt(), srcRect.top.toInt(), srcRect.right.toInt(), srcRect.bottom.toInt()), RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()), paint)

        val stroke = AvatarStore.withBorder(Color.WHITE, max(1.5f, sizePx * 0.006f))
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40FFC107 }
        val highlight = AvatarStore.withBorder(Color.parseColor("#FFC107"), max(2.5f, sizePx * 0.012f))
        faces.forEachIndexed { index, face ->
            // 人脸坐标相对"整图"，这里要换算到 cover 裁切后的坐标系
            val px = ((face.centerX * photo.width - srcRect.left) / side * sizePx).toFloat()
            val py = ((face.centerY * photo.height - srcRect.top) / side * sizePx).toFloat()
            val pw = (face.width * photo.width / side * sizePx).toFloat()
            val ph = (face.height * photo.height / side * sizePx).toFloat()
            val rect = RectF(px - pw / 2, py - ph / 2, px + pw / 2, py + ph / 2)
            canvas.drawOval(rect, fill)
            canvas.drawOval(rect, if (index == selected) highlight else stroke)
        }
        if (faces.isEmpty()) {
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = sizePx * 0.06f
                typeface = Typeface.DEFAULT_BOLD
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText("没有检测到人脸，可直接框选", sizePx / 2f, sizePx * 0.94f, textPaint)
        }
        return out
    }

    /** 把圆形头像画到方形预览上（列表项用）。 */
    fun renderAvatarTile(image: AvatarCompositor.RgbaImage, sizePx: Int, selected: Boolean): Bitmap {
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val argb = IntArray(image.width * image.height)
        for (i in argb.indices) {
            val j = i * 4
            argb[i] = (image.data[j + 3] shl 24) or
                (image.data[j] shl 16) or (image.data[j + 1] shl 8) or image.data[j + 2]
        }
        val src = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        src.setPixels(argb, 0, image.width, 0, 0, image.width, image.height)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
        canvas.drawBitmap(
            src,
            android.graphics.Rect(0, 0, src.width, src.height),
            RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()),
            paint,
        )
        src.recycle()
        if (selected) {
            canvas.drawCircle(
                sizePx / 2f, sizePx / 2f, sizePx / 2f - sizePx * 0.03f,
                AvatarStore.withBorder(Color.parseColor("#FFC107"), sizePx * 0.06f),
            )
        }
        return bitmap
    }

    /** 头像 PNG 编解码（持久化到应用私有目录）。 */
    fun encodePng(image: AvatarCompositor.RgbaImage): ByteArray {
        val bitmap = app.avatarpin.media.ImageCodec.toBitmap(image)
        return try {
            ByteArrayOutputStream().use { stream ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
                stream.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    fun decodePng(bytes: ByteArray): AvatarCompositor.RgbaImage {
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw IllegalArgumentException("头像素材损坏")
        return try {
            app.avatarpin.media.ImageCodec.fromBitmap(bitmap)
        } finally {
            bitmap.recycle()
        }
    }
}

/** 简单一致性校验，供 UI 在保存前快速检查（避免写出 1px 的"头像"）。 */
internal fun avatarIsUsable(image: AvatarCompositor.RgbaImage): Boolean =
    image.width >= 32 && image.height >= 32 && abs(image.width - image.height) <= 2
