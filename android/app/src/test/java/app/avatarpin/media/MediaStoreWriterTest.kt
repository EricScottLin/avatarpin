package app.avatarpin.media

import android.graphics.Bitmap
import android.provider.MediaStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [MediaStoreWriter] 的 JVM 级测试。
 *
 * 真机上"相册里能不能看到"必须按真机清单验证；这里守着的是**红线**：
 * - 只 INSERT 新行，从不修改/删除已有媒体（绝不碰用户原图）；
 * - 写入失败时必须把刚插入的那一行删掉，不能在相册里留 0 字节坏文件；
 * - 文件名做安全化处理，内容为空直接拒绝。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MediaStoreWriterTest {

    private val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()

    /**
     * 注意：Robolectric 没有真正的 MediaStore provider，无法端到端测"插入一行并写入"。
     * 因此这里测的是**能被证明的部分**：写入的字段、文件名安全化、空内容拒绝，
     * 以及"相册集合/发布状态"这些会直接决定用户看到什么的常量。
     * 真正的相册可见性属于真机项（A7/A12），见 docs/DEVICE_TEST_CHECKLIST.md。
     */
    @Test
    fun `pending row carries album mime type and pending flag`() {
        val row = MediaStoreWriter.pendingRow("AvatarPin-1", "image/jpeg", isMotion = false)
        assertEquals("AvatarPin-1.jpg", row.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))
        assertEquals("image/jpeg", row.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertEquals(MediaStoreWriter.ALBUM, row.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
        assertEquals("写入过程中必须是 pending，写完才发布", "1", row.getAsString(MediaStore.MediaColumns.IS_PENDING))
        assertEquals("AvatarPin 照片", row.getAsString(MediaStore.Images.Media.DESCRIPTION))
    }

    @Test
    fun `motion photo row is still image-jpeg so galleries index it as a picture`() {
        val row = MediaStoreWriter.pendingRow("AvatarPin-motion", "image/jpeg", isMotion = true)
        assertEquals("动态照片是 JPEG + 内嵌 MP4，MIME 必须是 image/jpeg", "image/jpeg", row.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertEquals("AvatarPin 动态照片", row.getAsString(MediaStore.Images.Media.DESCRIPTION))
    }

    @Test
    fun `published row clears the pending flag`() {
        assertEquals("0", MediaStoreWriter.publishedRow().getAsString(MediaStore.MediaColumns.IS_PENDING))
    }

    @Test
    fun `file name is sanitized and gets a jpg extension`() {
        val row = MediaStoreWriter.pendingRow("../../evil name/with:chars", "image/jpeg", isMotion = false)
        val displayName = row.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)!!
        assertTrue("必须带 .jpg", displayName.endsWith(".jpg"))
        assertTrue("不能包含路径分隔符", !displayName.contains("/") && !displayName.contains("\\"))
        assertTrue("不能包含冒号等特殊字符", !displayName.contains(":"))
        assertTrue("不允许路径穿越", !displayName.contains(".."))
        assertTrue("sanitize 结果同样安全", !MediaStoreWriter.sanitize("../../x").contains(".."))
        assertEquals("AvatarPin", MediaStoreWriter.sanitize(""))
    }

    @Test
    fun `long names are truncated`() {
        val row = MediaStoreWriter.pendingRow("x".repeat(500), "image/jpeg", isMotion = false)
        val displayName = row.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)!!
        assertTrue("文件名不能无限长（会撑爆文件系统文件名限制）", displayName.length <= 128)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `empty payload is rejected`() {
        MediaStoreWriter.saveStill(context, ByteArray(0), "empty")
    }

    @Test
    fun `album is under DCIM and no storage permission is needed on API 29+`() {
        assertEquals("DCIM/AvatarPin", MediaStoreWriter.ALBUM)
        assertTrue("Android 10+ 走 MediaStore，不需要 WRITE_EXTERNAL_STORAGE", !MediaStoreWriter.needsLegacyWritePermission())
    }

    @Test
    fun `collection points at the images volume`() {
        val uri = MediaStoreWriter.collection()
        assertEquals("content", uri.scheme)
        assertTrue("必须写图片集合，否则相册看不到", uri.toString().contains("images"))
    }

    @Test
    fun `bitmap round trip through ImageCodec keeps size and orientation`() {
        val bitmap = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.RED) }
        val image = ImageCodec.fromBitmap(bitmap)
        assertEquals(64, image.width)
        assertEquals(32, image.height)
        val back = ImageCodec.toBitmap(image)
        assertEquals(android.graphics.Color.RED, back.getPixel(10, 10))
    }

    @Test
    fun `jpeg encode then decode keeps dimensions`() {
        val bitmap = Bitmap.createBitmap(120, 90, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GREEN) }
        val bytes = ImageCodec.encodeJpeg(ImageCodec.fromBitmap(bitmap), quality = 95)
        assertTrue("JPEG 必须以 SOI 开头", bytes.size > 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte())
        val decoded = ImageCodec.decode(bytes, maxDimension = 4096)
        assertEquals(120, decoded.width)
        assertEquals(90, decoded.height)
    }

    @Test
    fun `decode downscales but keeps aspect ratio`() {
        val bitmap = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        val bytes = ImageCodec.encodeJpeg(ImageCodec.fromBitmap(bitmap))
        val decoded = ImageCodec.decode(bytes, maxDimension = 100)
        assertEquals(100, decoded.width)
        assertEquals(50, decoded.height)
    }
}
