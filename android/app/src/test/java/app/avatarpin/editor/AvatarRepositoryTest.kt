package app.avatarpin.editor

import app.avatarpin.render.AvatarCompositor
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [AvatarRepository] 的测试：持久化必须"能读回来、读不回来要说清楚、不能被路径穿透"。
 *
 * 用 Robolectric 是因为编解码走 `Bitmap`（不需要真机）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AvatarRepositoryTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun repo(dir: File = File(temp.root, "avatars")): AvatarRepository = AvatarRepository(dir)

    /**
     * 断言"该看见的像素完全一致"。
     *
     * 不能直接 `assertArrayEquals`：Android 的 `Bitmap` 用**预乘 alpha** 存像素，
     * 全透明像素（a=0）的 RGB 在 `compress(PNG)` 往返后会变成 0。这不是数据丢失——
     * 那种像素本来就看不出颜色；真正要守住的是"不透明区域逐字节不变、透明区域仍然透明"。
     */
    private fun assertSameVisiblePixels(
        expected: AvatarCompositor.RgbaImage,
        actual: AvatarCompositor.RgbaImage,
    ) {
        assertEquals("尺寸必须一致", expected.width to expected.height, actual.width to actual.height)
        for (i in expected.data.indices step 4) {
            val expectedAlpha = expected.data[i + 3]
            if (expectedAlpha == 0) {
                assertEquals("原本透明的位置必须仍然透明（像素 $i）", 0, actual.data[i + 3])
            } else {
                for (channel in 0..3) {
                    assertEquals(
                        "不透明像素必须逐字节一致（像素 $i 通道 $channel）",
                        expected.data[i + channel],
                        actual.data[i + channel],
                    )
                }
            }
        }
    }

    private fun image(seed: Int, size: Int = 32): AvatarCompositor.RgbaImage {
        val data = IntArray(size * size * 4)
        for (i in 0 until size * size) {
            data[i * 4] = (seed * 37 + i) % 256
            data[i * 4 + 1] = (seed * 11 + i * 3) % 256
            data[i * 4 + 2] = (seed + i * 7) % 256
            // 圆形遮罩：角落透明，避免"存进去和读出来不一样"因为 alpha 被误处理
            val x = i % size
            val y = i / size
            val dx = x - size / 2.0
            val dy = y - size / 2.0
            data[i * 4 + 3] = if (dx * dx + dy * dy <= (size / 2.0) * (size / 2.0)) 255 else 0
        }
        return AvatarCompositor.RgbaImage(size, size, data)
    }

    @Test
    fun `put then get round-trips every pixel`() {
        val repository = repo()
        val source = image(seed = 3)
        val ref = repository.put(source)
        val loaded = repository.get(ref)
        assertNotNull("保存过的头像必须能读回来", loaded)
        assertEquals(source.width, loaded!!.width)
        assertEquals(source.height, loaded.height)
        assertSameVisiblePixels(source, loaded)
    }

    @Test
    fun `put is content addressed and idempotent`() {
        val repository = repo()
        val source = image(seed = 7)
        val first = repository.put(source)
        val second = repository.put(source)
        assertEquals("同一内容必须得到同一个 ref", first, second)
        assertTrue("ref 是 local- 加 16 位十六进制", Regex("^local-[0-9a-f]{16}$").matches(first))
        assertEquals("重复保存不应产生第二份文件", 1, repository.refs().size)
    }

    @Test
    fun `different images get different refs`() {
        val repository = repo()
        val a = repository.put(image(seed = 1))
        val b = repository.put(image(seed = 2))
        assertEquals(2, repository.refs().size)
        assertTrue(a != b)
    }

    @Test
    fun `survives a restart`() {
        val dir = File(temp.root, "avatars")
        val ref = AvatarRepository(dir).put(image(seed = 9))
        // 新实例模拟"进程被杀后重新打开"
        val reopened = AvatarRepository(dir)
        assertEquals("重启后仍应能列出这张头像", listOf(ref), reopened.refs())
        assertSameVisiblePixels(image(seed = 9), reopened.get(ref)!!)
    }

    @Test
    fun `missing avatar returns null instead of throwing`() {
        val repository = repo()
        assertNull(repository.get("local-00000000000000ff"))
        assertFalse(repository.contains("local-00000000000000ff"))
    }

    @Test
    fun `corrupt file returns null instead of crashing the editor`() {
        val dir = File(temp.root, "avatars")
        dir.mkdirs()
        val repository = repo(dir)

        // 1) 根本不是 PNG
        val garbageRef = "local-00000000000000aa"
        File(dir, "$garbageRef.png").writeText("这不是一张 PNG，只是一段文本")
        assertNull("非图片内容应当视为“不在了”", repository.get(garbageRef))

        // 2) 被截断的真 PNG：可能解码成 1×1，也必须拒绝（贴上去就是一个小点）
        val goodRef = repository.put(image(seed = 6))
        val goodBytes = File(dir, "$goodRef.png").readBytes()
        val truncatedRef = "local-00000000000000bb"
        File(dir, "$truncatedRef.png").writeBytes(goodBytes.copyOf(goodBytes.size / 3))
        assertNull("截断的 PNG 不能当作正常素材", repository.get(truncatedRef))
    }

    @Test
    fun `refs that could escape the directory are rejected`() {
        val dir = File(temp.root, "avatars")
        dir.mkdirs()
        val outside = File(temp.root, "outside.png")
        outside.writeBytes(byteArrayOf(1, 2, 3))
        val repository = repo(dir)
        val attacks = listOf(
            "../outside",
            "local-../outside",
            "local-0000000000000000/../../outside",
            outside.absolutePath,
            "../../etc/passwd",
            "local-ABCDEF0123456789", // 大写不合法
            "local-0123456789abcde",  // 15 位，太短
            "local-0123456789abcdef0", // 17 位，太长
            "local-",
            "",
            "uuid:00000000-0000-0000-0000-000000000000",
        )
        attacks.forEach { ref ->
            assertNull("非法 ref 不应被读取：$ref", repository.get(ref))
            assertFalse("非法 ref 不应被查询：$ref", repository.contains(ref))
            assertFalse("非法 ref 不应被删除：$ref", repository.delete(ref))
        }
        assertTrue("非法 ref 的操作不能碰到目录外的文件", outside.exists())
    }

    @Test
    fun `put refuses invalid ref`() {
        val repository = repo()
        try {
            repository.put(image(seed = 1), ref = "../../evil")
            throw AssertionError("非法 ref 必须被拒绝")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("avatarRef"))
        }
    }

    @Test
    fun `clear removes every stored avatar`() {
        val dir = File(temp.root, "avatars")
        val repository = repo(dir)
        repository.put(image(seed = 1))
        repository.put(image(seed = 2))
        assertEquals(2, repository.refs().size)
        assertEquals(2, repository.clear())
        assertEquals(0, repository.refs().size)
        assertTrue("目录本身可以保留", dir.isDirectory)
    }

    @Test
    fun `put leaves no temporary files behind`() {
        val dir = File(temp.root, "avatars")
        repo(dir).put(image(seed = 4))
        val leftovers = dir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue("必须清掉临时文件：$leftovers", leftovers.isEmpty())
    }

    @Test
    fun `directory is created on first write`() {
        val dir = File(temp.root, "deep/nested/avatars")
        assertFalse(dir.exists())
        val ref = repo(dir).put(image(seed = 5))
        assertTrue(dir.isDirectory)
        assertTrue(repo(dir).contains(ref))
    }
}
