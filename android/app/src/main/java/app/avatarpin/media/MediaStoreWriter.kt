package app.avatarpin.media

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException

/**
 * 把成品写进系统相册（MediaStore），**绝不覆盖原图**。
 *
 * 红线：
 * - 只 INSERT 新行，从不 UPDATE/DELETE 已有媒体（用户原照片必须保持字节不变）；
 * - 写失败时删除刚插入的空行，避免相册里出现 0 字节坏文件；
 * - 不写入任何位置信息（EXIF 里我们生成的主图本来就不含经纬度）。
 *
 * 能力状态：`codeReady` —— 需要真机验收（Android 13/14/15 的相册可见性与动态照片播放），
 * 见 `docs/reports/ANDROID_DEVICE_REPORT.md`。
 */
object MediaStoreWriter {

    /** 相册里的子目录（相对 DCIM）。 */
    const val ALBUM = "DCIM/AvatarPin"

    /** 写入静态照片，返回相册 URI 的字符串（失败抛异常，不返回 null）。 */
    fun saveStill(context: Context, jpeg: ByteArray, displayName: String): String =
        save(context, jpeg, displayName, "image/jpeg", isMotion = false)

    /**
     * 写入动态照片。
     *
     * 动态照片就是"JPEG + 内嵌 MP4"，所以 MIME 仍是 `image/jpeg`：
     * 相册据此按图片展示，并在支持时提供"播放动图"（Android 图库识别 XMP/Container）。
     */
    fun saveMotionPhoto(context: Context, file: File, displayName: String): String {
        val bytes = file.readBytes()
        return save(context, bytes, displayName, "image/jpeg", isMotion = true)
    }

    private fun save(
        context: Context,
        bytes: ByteArray,
        displayName: String,
        mimeType: String,
        isMotion: Boolean,
    ): String {
        require(bytes.isNotEmpty()) { "导出内容为空" }
        val resolver = context.contentResolver
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, sanitize(displayName) + ".jpg")
            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
            put(MediaStore.Images.Media.RELATIVE_PATH, ALBUM)
            put(MediaStore.Images.Media.IS_PENDING, 1)
            // 明确标为"我们自己生成的"，方便用户在图库里筛掉
            put(MediaStore.Images.Media.DESCRIPTION, if (isMotion) "AvatarPin 动态照片" else "AvatarPin 照片")
        }
        val uri: Uri = resolver.insert(collection, values)
            ?: throw IOException("无法在相册中创建文件（可能需要相册权限）")
        try {
            resolver.openOutputStream(uri, "w")?.use { stream ->
                stream.write(bytes)
                stream.flush()
            } ?: throw IOException("无法写入相册文件")
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            return uri.toString()
        } catch (error: Throwable) {
            // 不留半成品：删掉刚插入的行
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    /** 文件名只保留安全字符，避免图库/文件系统特殊字符问题。 */
    private fun sanitize(name: String): String =
        name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120).ifEmpty { "AvatarPin" }

    /** 旧系统需要 WRITE_EXTERNAL_STORAGE 时的检查（Android 10+ 走 MediaStore 不需要）。 */
    @Suppress("unused")
    fun needsLegacyWritePermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && !Environment.getExternalStorageState().equals(Environment.MEDIA_MOUNTED)

    @Suppress("unused")
    internal fun contentResolverOf(context: Context): ContentResolver = context.contentResolver
}
