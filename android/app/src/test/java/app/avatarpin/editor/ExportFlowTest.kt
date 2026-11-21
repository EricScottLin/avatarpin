package app.avatarpin.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 导出前**红线检查**的单元测试。
 *
 * 这些断言对应"用户点导出时到底会发生什么"里最危险的几种情况：
 * 缺头像素材、没有贴任何东西、工程文件里出现禁用键。
 * 主图尺寸/方向的检查在 [app.avatarpin.motionphoto.MotionPhotoPackagerTest] 里覆盖。
 */
class ExportFlowTest {

    private fun canvas() = app.avatarpin.model.Canvas(app.avatarpin.model.Orientation.UP, 1200, 1600)

    private fun sourceInfo(motion: Boolean = false) = app.avatarpin.model.SourceInfo(
        kind = if (motion) app.avatarpin.model.SourceInfo.SourceKind.MOTION_PHOTO else app.avatarpin.model.SourceInfo.SourceKind.PHOTO,
        isMotionPhoto = motion,
        durationMs = if (motion) 3000L else null,
        coverTimestampMs = if (motion) 500L else null,
        hasAudio = motion,
    )

    private fun face(x: Double = 0.5) = app.avatarpin.model.FaceRect(x, 0.5, 0.15, 0.18, 0.0, 0.95)

    @Test
    fun `export is blocked when nothing is assigned`() {
        val project = EditorCore.toProject(canvas(), sourceInfo(), EditorCore.peopleFromFaces(listOf(face())))
        assertTrue("没有贴任何头像时导出按钮必须禁用", !EditorCore.hasAnythingToDraw(project))
    }

    @Test
    fun `missing avatar assets are reported before writing anything`() {
        val people = EditorCore.peopleFromFaces(listOf(face())).map { EditorCore.assignAvatar(it, "local-missing") }
        val project = EditorCore.toProject(canvas(), sourceInfo(), people)
        val missing = app.avatarpin.render.AvatarCompositor.missingAvatarRefs(project, emptyMap())
        assertEquals(listOf("local-missing"), missing)
    }

    @Test
    fun `no avatar files are ever referenced by path`() {
        val people = EditorCore.peopleFromFaces(listOf(face())).map { EditorCore.assignAvatar(it, "local-abc") }
        val json = EditorCore.toProject(canvas(), sourceInfo(), people).toJsonString()
        listOf("content://", "/storage/", "/data/", "file://").forEach { fragment ->
            assertTrue("工程文件不得包含路径片段：$fragment", !json.contains(fragment))
        }
    }

    @Test
    fun `motion export requires a motion source`() {
        val still = EditorCore.toProject(canvas(), sourceInfo(motion = false), emptyList())
        assertTrue("静态照片没有视频，UI 不能提供动态导出", !still.source.isMotionPhoto)
        val motion = EditorCore.toProject(canvas(), sourceInfo(motion = true), emptyList())
        assertTrue(motion.source.isMotionPhoto)
        assertEquals(3000L, motion.source.durationMs)
    }

    @Test
    fun `at timestamp is a no-op for still photos`() {
        val people = EditorCore.peopleFromFaces(listOf(face())).map { EditorCore.assignAvatar(it, "local-abc") }
        val project = EditorCore.toProject(canvas(), sourceInfo(motion = false), people)
        val shifted = EditorCore.atTimestamp(project, 12_345)
        assertEquals(project.people.map { it.coverFace }, shifted.people.map { it.coverFace })
    }
}
