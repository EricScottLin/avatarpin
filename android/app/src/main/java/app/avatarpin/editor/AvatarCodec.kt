package app.avatarpin.editor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.avatarpin.render.AvatarCompositor
import java.io.ByteArrayOutputStream

/**
 * 头像的 PNG 编解码：落盘/读回的**唯一**序列化入口。
 *
 * 为什么单独一个对象：
 * - 持久化（[AvatarRepository]）与测试都只依赖它，不依赖 UI 渲染代码；
 * - 编解码一律走 `Bitmap.compress(PNG)`，即"重绘后落盘"，原始照片的 EXIF/GPS
 *   不可能被顺带写进头像文件（隐私红线，见 docs/PRIVACY.md）。
 */
object AvatarCodec {

    /** PNG 文件头（\x89PNG\r\n\x1a\n）。 */
    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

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
        // 先认 PNG 魔数再交给 BitmapFactory：不同 Android 版本/测试环境对"垃圾字节"
        // 的宽容度不一样，有的会解出一张莫名其妙的图。我们只保存 PNG，
        // 不是 PNG 就一定是被替换/损坏了，直接拒绝比"试着解一下"更安全。
        require(bytes.size > PNG_SIGNATURE.size && PNG_SIGNATURE.indices.all { bytes[it] == PNG_SIGNATURE[it] }) {
            "头像素材损坏（不是 PNG）"
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw IllegalArgumentException("头像素材损坏")
        return try {
            app.avatarpin.media.ImageCodec.fromBitmap(bitmap)
        } finally {
            bitmap.recycle()
        }
    }
}
