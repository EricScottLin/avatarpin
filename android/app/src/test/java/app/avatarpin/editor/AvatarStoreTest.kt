package app.avatarpin.editor

import android.graphics.Bitmap
import android.graphics.Color
import app.avatarpin.media.ImageCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [AvatarStore] 与 [AvatarCompositor] 的像素级测试（Robolectric，无需设备）。
 *
 * 这些测试守着"用户看到的就是导出的"这条红线：
 * - 头像裁切必须落在检测框附近，且是正方形/圆形；
 * - 占位头像必须是**确定性的**（同一个人每次生成都一样，撤销/重开不会换图）；
 * - ref 必须由内容决定（相同内容 → 相同 ref），否则工程文件里的引用会失效；
 * - 合成时贴纸以外区域的像素必须**逐字节不变**（非破坏性）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AvatarStoreTest {

    private fun photo(width: Int = 400, height: Int = 300): app.avatarpin.render.AvatarCompositor.RgbaImage {
        val data = IntArray(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = (y * width + x) * 4
                data[i] = 40
                data[i + 1] = 60
                data[i + 2] = 80
                data[i + 3] = 255
            }
        }
        // 在中间画一个"脸"：一块亮红色区域，方便断言裁切中心
        val faceCx = (0.5 * width).toInt()
        val faceCy = (0.4 * height).toInt()
        val half = (0.1 * width).toInt()
        for (y in (faceCy - half)..(faceCy + half)) {
            for (x in (faceCx - half)..(faceCx + half)) {
                if (x !in 0 until width || y !in 0 until height) continue
                val i = (y * width + x) * 4
                data[i] = 255
                data[i + 1] = 0
                data[i + 2] = 0
                data[i + 3] = 255
            }
        }
        return app.avatarpin.render.AvatarCompositor.RgbaImage(width, height, data)
    }

    private fun centerPixel(image: app.avatarpin.render.AvatarCompositor.RgbaImage): IntArray {
        val i = ((image.height / 2) * image.width + image.width / 2) * 4
        return intArrayOf(image.data[i], image.data[i + 1], image.data[i + 2], image.data[i + 3])
    }

    @Test
    fun `cropping an avatar follows the face box`() {
        val source = photo()
        val face = app.avatarpin.model.FaceRect(0.5, 0.4, 0.2, 0.26, 0.0, 0.95)
        val avatar = AvatarStore.cropAvatar(source, face)
        assertTrue("头像必须是正方形", avatar.width == avatar.height)
        assertTrue("不能超过最大尺寸", avatar.width <= AvatarStore.AVATAR_MAX_SIZE)
        val center = centerPixel(avatar)
        assertTrue("裁出来的中心必须是脸（红色区域）", center[0] > 200 && center[1] < 60 && center[2] < 60)
        assertEquals("头像必须是不透明的", 255, center[3])
        assertEquals("源图不能被改动", 255, source.data[3])
    }

    @Test
    fun `padding ratio widens the crop`() {
        val source = photo()
        val face = app.avatarpin.model.FaceRect(0.5, 0.4, 0.1, 0.13, 0.0, 0.95)
        val tight = AvatarStore.cropAvatar(source, face, paddingRatio = 0.0)
        val padded = AvatarStore.cropAvatar(source, face, paddingRatio = 0.5)
        assertTrue("外扩后看到的内容更多（同一块脸占比更小）", padded.width >= tight.width)
    }

    @Test
    fun `crop near the edge stays inside the source`() {
        val source = photo()
        // 人脸贴在左上角：裁切框会被推回画面内，而不是读越界
        val avatar = AvatarStore.cropAvatar(source, app.avatarpin.model.FaceRect(0.02, 0.02, 0.2, 0.26, 0.0, 0.9))
        assertTrue(avatar.width > 0 && avatar.height > 0)
        assertEquals(avatar.width * avatar.height * 4, avatar.data.size)
    }

    @Test
    fun `placeholder avatars are deterministic per person`() {
        val a1 = AvatarStore.placeholder(0)
        val a2 = AvatarStore.placeholder(0)
        val b = AvatarStore.placeholder(1)
        assertTrue("同一个人每次生成必须完全一致", a1.data.contentEquals(a2.data))
        assertNotEquals("不同人应该长得不一样", AvatarStore.refFor(a1), AvatarStore.refFor(b))
        assertTrue("占位头像必须是圆形（角上透明）", a1.data[3] == 0)
        assertEquals("中心必须不透明", 255, centerPixel(a1)[3])
    }

    @Test
    fun `ref is content addressed and stable`() {
        val source = photo()
        val avatar = AvatarStore.cropAvatar(source, app.avatarpin.model.FaceRect(0.5, 0.4, 0.2, 0.26, 0.0, 0.95))
        val ref1 = AvatarStore.refFor(avatar)
        val ref2 = AvatarStore.refFor(avatar.copy())
        assertEquals(ref1, ref2)
        assertTrue("ref 必须是 local- 前缀的内容摘要，不能包含路径", ref1.startsWith("local-"))
        assertTrue("ref 不能泄露任何路径信息", !ref1.contains("/") && !ref1.contains(":"))
        val other = AvatarStore.refFor(AvatarStore.placeholder(0))
        assertNotEquals("不同内容必须不同 ref", ref1, other)
    }

    @Test
    fun `compositing a sticker leaves the rest of the photo untouched`() {
        val source = photo()
        val before = source.data.copyOf()
        val avatar = AvatarStore.placeholder(0)
        val face = app.avatarpin.model.FaceRect(0.5, 0.4, 0.2, 0.26, 0.0, 0.95)
        val person = EditorCore.assignAvatar(EditorCore.peopleFromFaces(listOf(face))[0], "local-x")
        val project = EditorCore.toProject(
            app.avatarpin.model.Canvas(app.avatarpin.model.Orientation.UP, source.width, source.height),
            app.avatarpin.model.SourceInfo(app.avatarpin.model.SourceInfo.SourceKind.PHOTO, false),
            listOf(person),
        )
        val rendered = app.avatarpin.render.AvatarCompositor.renderFrame(source, project, mapOf("local-x" to avatar))
        assertEquals("输出尺寸必须与源一致", source.width, rendered.width)
        assertEquals(source.height, rendered.height)

        val cx = person.coverFace.centerX * rendered.width
        val cy = person.coverFace.centerY * rendered.height
        var untouched = 0
        var changed = 0
        for (y in 0 until rendered.height) {
            for (x in 0 until rendered.width) {
                val i = (y * rendered.width + x) * 4
                val same = rendered.data[i] == before[i] && rendered.data[i + 1] == before[i + 1] &&
                    rendered.data[i + 2] == before[i + 2] && rendered.data[i + 3] == before[i + 3]
                val distance = kotlin.math.hypot(x - cx, y - cy)
                if (distance > rendered.width * 0.2) {
                    assertTrue("贴纸之外的像素必须逐字节不变", same)
                    untouched++
                } else if (!same) {
                    changed++
                }
            }
        }
        assertTrue("确实画了东西", changed > 100)
        assertTrue("照片主体还在", untouched > rendered.width * rendered.height / 2)
        assertTrue("源图必须保持不变", source.data.contentEquals(before))
    }

    @Test
    fun `unassigned people are never covered`() {
        val source = photo()
        val before = source.data.copyOf()
        val person = EditorCore.peopleFromFaces(listOf(app.avatarpin.model.FaceRect(0.5, 0.4, 0.2, 0.26, 0.0, 0.95)))[0]
        val project = EditorCore.toProject(
            app.avatarpin.model.Canvas(app.avatarpin.model.Orientation.UP, source.width, source.height),
            app.avatarpin.model.SourceInfo(app.avatarpin.model.SourceInfo.SourceKind.PHOTO, false),
            listOf(person),
        )
        val rendered = app.avatarpin.render.AvatarCompositor.renderFrame(source, project, emptyMap())
        assertTrue("没分配头像 → 照片一个像素都不能变", rendered.data.contentEquals(before))
    }

    @Test
    fun `circular avatar has transparent corners and opaque middle`() {
        val bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val circular = ImageCodec.circularAvatar(ImageCodec.fromBitmap(bitmap), 64)
        assertEquals(64, circular.width)
        assertEquals(64, circular.height)
        assertEquals("四角必须透明（圆形遮罩）", 0, circular.data[3])
        assertEquals("中心必须不透明", 255, circular.data[(32 * 64 + 32) * 4 + 3])
    }
}
