package app.avatarpin.editor

import app.avatarpin.model.Canvas
import app.avatarpin.model.FaceRect
import app.avatarpin.model.Orientation
import app.avatarpin.model.SourceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [ProjectStore] 的测试：**存档能读回来、读不回来要干净地失败、损坏数据绝不进入编辑流程**。
 *
 * 不需要 Robolectric：这里只碰 JSON 与文件（`org.json` 在单测里可用）。
 */
class ProjectStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun store(dir: File = File(temp.root, "session")) = ProjectStore(dir)

    private fun project(people: Int = 2, updatedAt: String? = "2026-11-30T00:00:00Z") = run {
        val peopleList = (0 until people).map { index ->
            val face = FaceRect(0.3 + 0.2 * index, 0.4, 0.12, 0.16, 0.0, 0.95)
            EditorCore.assignAvatar(EditorCore.peopleFromFaces(listOf(face))[0], "local-0123456789abcde$index")
        }
        EditorCore.toProject(
            Canvas(Orientation.UP, 4032, 3024),
            SourceInfo(SourceInfo.SourceKind.PHOTO, isMotionPhoto = false),
            peopleList,
            updatedAt = updatedAt,
        )
    }

    private val fakeSource: ByteArray = ByteArray(2048) { (it % 251).toByte() }

    @Test
    fun `save then load returns the same project and source bytes`() {
        val store = store()
        val original = project()
        assertEquals(
            ProjectStore.SaveResult.Saved,
            store.save(original, fakeSource, "image/jpeg", savedAt = "2026-11-30T00:00:00Z"),
        )
        val snapshot = store.load()
        assertNotNull("存档必须能读回来", snapshot)
        assertEquals(original.canvas, snapshot!!.project.canvas)
        assertEquals(original.people.size, snapshot.project.people.size)
        assertEquals(
            original.people.map { it.coverFace },
            snapshot.project.people.map { it.coverFace },
        )
        assertEquals(
            original.people.map { it.avatarRef },
            snapshot.project.people.map { it.avatarRef },
        )
        assertTrue("源文件字节必须完整", snapshot.sourceBytes.contentEquals(fakeSource))
        assertEquals("image/jpeg", snapshot.mimeType)
        assertEquals("2026-11-30T00:00:00Z", snapshot.savedAt)
    }

    @Test
    fun `overwriting a session replaces every file`() {
        val store = store()
        store.save(project(people = 1), fakeSource, "image/jpeg")
        val second = ByteArray(4096) { 7 }
        store.save(project(people = 3), second, "image/heic", savedAt = "2026-12-01T00:00:00Z")
        val snapshot = store.load()!!
        assertEquals(3, snapshot.project.people.size)
        assertTrue(snapshot.sourceBytes.contentEquals(second))
        assertEquals("image/heic", snapshot.mimeType)
        assertEquals("2026-12-01T00:00:00Z", snapshot.savedAt)
    }

    @Test
    fun `no temporary files are left behind`() {
        val dir = File(temp.root, "session")
        store(dir).save(project(), fakeSource, "image/jpeg")
        val leftovers = dir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue("必须清掉临时文件：$leftovers", leftovers.isEmpty())
    }

    @Test
    fun `corrupted project json is treated as no session`() {
        val dir = File(temp.root, "session").apply { mkdirs() }
        File(dir, "source.bin").writeBytes(fakeSource)
        File(dir, "project.json").writeText("{ 这不是 JSON")
        assertNull("损坏的存档必须当作没有存档", store(dir).load())
        // hasSession 只看文件是否齐备（用于 UI 提示），真正的可用性由 load 判定
        assertTrue(store(dir).hasSession())
    }

    @Test
    fun `project with forbidden keys is rejected on load`() {
        val dir = File(temp.root, "session").apply { mkdirs() }
        File(dir, "source.bin").writeBytes(fakeSource)
        // 手工塞入一个禁用键（模拟"存档被改过/旧版本写过隐私字段"）
        val json = project().toJsonString().replaceFirst("{", """{"path":"/storage/emulated/0/DCIM/x.jpg",""")
        File(dir, "project.json").writeText(json)
        assertNull("带禁用键的存档绝不能进入编辑流程", store(dir).load())
    }

    @Test
    fun `missing source bytes is treated as no session`() {
        val dir = File(temp.root, "session").apply { mkdirs() }
        File(dir, "project.json").writeText(project().toJsonString())
        assertFalse("只有工程没有源文件不算完整存档", store(dir).hasSession())
        assertNull(store(dir).load())
    }

    @Test
    fun `oversized source is skipped instead of stored`() {
        val dir = File(temp.root, "session")
        val huge = ByteArray(ProjectStore.MAX_SOURCE_BYTES + 1)
        assertEquals(ProjectStore.SaveResult.SkippedTooLarge, store(dir).save(project(), huge, "image/jpeg"))
        assertNull("放弃存档时不能留下半份数据", store(dir).load())
        assertFalse(dir.exists() && (dir.listFiles()?.isNotEmpty() == true))
    }

    @Test
    fun `clear removes the session`() {
        val dir = File(temp.root, "session")
        val store = store(dir)
        store.save(project(), fakeSource, "image/jpeg")
        assertTrue(store.hasSession())
        store.clear()
        assertFalse(store.hasSession())
        assertNull(store.load())
    }

    @Test
    fun `empty store has no session`() {
        assertFalse(store().hasSession())
        assertNull(store().load())
    }

    @Test
    fun `missing meta file still restores the session`() {
        val dir = File(temp.root, "session")
        store(dir).save(project(), fakeSource, "image/jpeg")
        File(dir, "meta.json").delete()
        val snapshot = store(dir).load()
        assertNotNull("meta 只是辅助信息，缺了也要能恢复", snapshot)
        assertNull(snapshot!!.mimeType)
    }
}
