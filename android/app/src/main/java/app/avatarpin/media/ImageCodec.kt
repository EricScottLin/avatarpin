package app.avatarpin.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.avatarpin.render.AvatarCompositor
import java.io.ByteArrayOutputStream

/**
 * 位图 ↔ 纯 Kotlin 像素缓冲（[AvatarCompositor.RgbaImage]）的转换。
 *
 * 为什么还要自己转一次：合成规则必须能在 JVM 单测里逐像素验证，因此合成器只依赖
 * `IntArray`；真正的解码/编码交给平台（`BitmapFactory` / `Bitmap.compress`）。
 * 转换是**拷贝**：解码出的 Bitmap 用完立即 `recycle()`，不需要长时间攥着原生内存。
 */
object ImageCodec {

    /** 解码图片为 RGBA 缓冲；超大图按 [maxDimension] 降采样（避免低端机 OOM）。 */
    fun decode(bytes: ByteArray, maxDimension: Int = 4096): AvatarCompositor.RgbaImage {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (longest / sample > maxDimension) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: throw IllegalArgumentException("无法解码图片")
        return try {
            fromBitmap(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    fun fromBitmap(bitmap: Bitmap): AvatarCompositor.RgbaImage {
        val w = bitmap.width
        val h = bitmap.height
        val argb = IntArray(w * h)
        bitmap.getPixels(argb, 0, w, 0, 0, w, h)
        val out = IntArray(w * h * 4)
        for (i in argb.indices) {
            val pixel = argb[i]
            val j = i * 4
            // Android 的 ARGB_8888 是 (a<<24)|(r<<16)|(g<<8)|b；目标布局是 r,g,b,a
            out[j] = (pixel shr 16) and 0xFF
            out[j + 1] = (pixel shr 8) and 0xFF
            out[j + 2] = pixel and 0xFF
            out[j + 3] = (pixel ushr 24) and 0xFF
        }
        return AvatarCompositor.RgbaImage(w, h, out)
    }

    /** RGBA 缓冲 → JPEG 字节（质量可在 UI 里设定；默认 95 接近原画质）。 */
    fun encodeJpeg(image: AvatarCompositor.RgbaImage, quality: Int = 95): ByteArray {
        val bitmap = toBitmap(image)
        return try {
            ByteArrayOutputStream().use { stream ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)) {
                    throw IllegalStateException("JPEG 编码失败")
                }
                stream.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    fun toBitmap(image: AvatarCompositor.RgbaImage): Bitmap {
        val argb = IntArray(image.width * image.height)
        for (i in argb.indices) {
            val j = i * 4
            val r = image.data[j]
            val g = image.data[j + 1]
            val b = image.data[j + 2]
            val a = image.data[j + 3]
            argb[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(argb, image.width, image.height, Bitmap.Config.ARGB_8888)
    }

    /** 圆形头像图（居中等比缩放，透明角落）——用于把任意方形/非方形头像变成圆贴纸素材。 */
    fun circularAvatar(source: AvatarCompositor.RgbaImage, size: Int): AvatarCompositor.RgbaImage {
        val out = AvatarCompositor.RgbaImage(size, size, IntArray(size * size * 4))
        val scale = minOf(source.width, source.height).toDouble() / size
        val offsetX = (source.width - minOf(source.width, source.height)) / 2.0
        val offsetY = (source.height - minOf(source.width, source.height)) / 2.0
        val radius = size / 2.0
        for (y in 0 until size) {
            for (x in 0 until size) {
                val dx = x + 0.5 - radius
                val dy = y + 0.5 - radius
                val j = (y * size + x) * 4
                if (kotlin.math.hypot(dx, dy) > radius) continue // 圆外保持透明
                val sx = (offsetX + (x + 0.5) * scale).toInt().coerceIn(0, source.width - 1)
                val sy = (offsetY + (y + 0.5) * scale).toInt().coerceIn(0, source.height - 1)
                val si = (sy * source.width + sx) * 4
                out.data[j] = source.data[si]
                out.data[j + 1] = source.data[si + 1]
                out.data[j + 2] = source.data[si + 2]
                // 边缘 1px 抗锯齿
                val edge = radius - kotlin.math.hypot(dx, dy)
                out.data[j + 3] = (source.data[si + 3] * edge.coerceIn(0.0, 1.0)).toInt().coerceIn(0, 255)
            }
        }
        return out
    }
}
