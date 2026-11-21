package app.avatarpin.editor

import app.avatarpin.model.Canvas
import app.avatarpin.model.FaceRect
import app.avatarpin.model.FaceTrack
import app.avatarpin.model.Keyframe
import app.avatarpin.model.KeyframeSource
import app.avatarpin.model.Orientation
import app.avatarpin.model.PersonSlot
import app.avatarpin.model.SlotStatus
import app.avatarpin.model.SourceInfo
import app.avatarpin.render.AvatarCompositor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * "动态照片导出的每一帧，头像都要贴在那个人脸上" 的像素级测试（不需要设备）。
 *
 * 这是导出链路里最容易悄悄错的一环：封面贴对了、播放时头像却停在第一帧的位置。
 * 这里把导出侧真正用到的两步串起来——[EditorCore.atTimestamp] + [AvatarCompositor.renderFrame]——
 * 在合成出来的**假视频帧**上断言"头像跟着脸走"。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MotionFrameRenderTest {

    private val canvas = Canvas(Orientation.UP, 640, 480)

    /** 造一帧灰底 + 指定位置一个亮块的"视频帧"。 */
    private fun frame(faceCenterX: Double, faceCenterY: Double = 0.5, faceW: Double = 0.12): AvatarCompositor.RgbaImage {
        val data = IntArray(canvas.width * canvas.height * 4)
        for (y in 0 until canvas.height) {
            for (x in 0 until canvas.width) {
                val i = (y * canvas.width + x) * 4
                data[i] = 30; data[i + 1] = 30; data[i + 2] = 30; data[i + 3] = 255
            }
        }
        val cx = (faceCenterX * canvas.width).toInt()
        val cy = (faceCenterY * canvas.height).toInt()
        val half = (faceW * canvas.width / 2).toInt()
        for (y in (cy - half)..(cy + half)) {
            for (x in (cx - half)..(cx + half)) {
                if (x !in 0 until canvas.width || y !in 0 until canvas.height) continue
                val i = (y * canvas.width + x) * 4
                data[i] = 240; data[i + 1] = 200; data[i + 2] = 160; data[i + 3] = 255
            }
        }
        return AvatarCompositor.RgbaImage(canvas.width, canvas.height, data)
    }

    private fun avatar(): AvatarCompositor.RgbaImage = AvatarStore.placeholder(0)

    private fun personWithTrack(vararg keyframes: Keyframe, manual: Boolean = false): PersonSlot {
        val first = keyframes.minByOrNull { it.timestampMs }!!
        return PersonSlot(
            id = "11111111-2222-4333-8444-555555555555",
            displayOrder = 0,
            coverFace = FaceRect(first.centerX, first.centerY, first.width, first.height, 0.0, 0.95),
            avatarRef = "local-test",
            placement = if (manual) {
                app.avatarpin.model.Placement(
                    manual = app.avatarpin.model.ManualPlacement(scale = 1.15, offsetX = 0.0, offsetY = 0.0),
                )
            } else {
                app.avatarpin.model.Placement()
            },
            track = FaceTrack(
                interpolation = app.avatarpin.model.Interpolation.LINEAR,
                source = KeyframeSource.AUTOMATIC,
                anchorTimestampMs = keyframes.minOf { it.timestampMs },
                keyframes = keyframes.toList(),
            ),
            status = SlotStatus.READY,
        )
    }

    private fun projectOf(person: PersonSlot): app.avatarpin.model.AvatarPinProject = EditorCore.toProject(
        canvas,
        SourceInfo(
            kind = SourceInfo.SourceKind.LIVE_PHOTO,
            isMotionPhoto = true,
            durationMs = 3000,
            coverTimestampMs = 0,
            hasAudio = true,
        ),
        listOf(person),
    )

    /** 找出输出帧里"头像的白色描边"的重心 x，用来判断头像实际画在哪。 */
    private fun stickerCenterX(rendered: AvatarCompositor.RgbaImage, original: AvatarCompositor.RgbaImage): Double {
        var sum = 0.0
        var count = 0
        for (y in 0 until rendered.height) {
            for (x in 0 until rendered.width) {
                val i = (y * rendered.width + x) * 4
                val same = rendered.data[i] == original.data[i] && rendered.data[i + 1] == original.data[i + 1] &&
                    rendered.data[i + 2] == original.data[i + 2]
                if (!same) {
                    sum += x
                    count++
                }
            }
        }
        return if (count == 0) -1.0 else sum / count
    }

    @Test
    fun `sticker follows the track on every exported frame`() {
        // 人脸从左走到右：0ms 在 0.25，3000ms 在 0.75
        val person = personWithTrack(
            Keyframe(0, 0.25, 0.5, 0.12, 0.16, 0.95, KeyframeSource.AUTOMATIC),
            Keyframe(3000, 0.75, 0.5, 0.12, 0.16, 0.95, KeyframeSource.AUTOMATIC),
        )
        val project = projectOf(person)
        val avatars = mapOf("local-test" to avatar())

        val samples = listOf(0L to 0.25, 1000L to 0.42, 1500L to 0.50, 2000L to 0.58, 3000L to 0.75)
        samples.forEach { (timeMs, expectedFaceX) ->
            val source = frame(expectedFaceX)
            val frameProject = EditorCore.atTimestamp(project, timeMs)
            val rendered = AvatarCompositor.renderFrame(source, frameProject, avatars)
            val cx = stickerCenterX(rendered, source) / canvas.width
            assertEquals("${timeMs}ms 时头像应贴在该帧的人脸上", expectedFaceX, cx, 0.02)
        }
    }

    @Test
    fun `manual placement never follows the track`() {
        // 用户手动摆过头像 → 播放/导出全程停在用户放的位置，而不是被轨迹拖走
        val person = personWithTrack(
            Keyframe(0, 0.25, 0.5, 0.12, 0.16, 0.95, KeyframeSource.AUTOMATIC),
            Keyframe(3000, 0.75, 0.5, 0.12, 0.16, 0.95, KeyframeSource.AUTOMATIC),
            manual = true,
        )
        val project = projectOf(person)
        val avatars = mapOf("local-test" to avatar())
        val atStart = stickerCenterX(AvatarCompositor.renderFrame(frame(0.25), EditorCore.atTimestamp(project, 0), avatars), frame(0.25))
        val atEnd = stickerCenterX(AvatarCompositor.renderFrame(frame(0.75), EditorCore.atTimestamp(project, 3000), avatars), frame(0.75))
        assertEquals("手动位置在 0ms", atStart, atEnd, 0.5)
    }

    @Test
    fun `unreliable track is surfaced instead of silently applied`() {
        // 轨迹在 1000–2000ms 标为不可靠：状态必须变成 trackingUncertain（UI 会提示），
        // 但头像仍然停在插值位置而不是消失——"静默不贴"和"静默贴错"都不允许。
        val person = personWithTrack(
            Keyframe(0, 0.25, 0.5, 0.12, 0.16, 0.95, KeyframeSource.AUTOMATIC),
            Keyframe(3000, 0.75, 0.5, 0.12, 0.16, 0.95, KeyframeSource.AUTOMATIC),
        ).let { it.copy(track = it.track!!.copy(uncertainRangesMs = listOf(1000L..2000L))) }
        val project = projectOf(person)
        val during = EditorCore.atTimestamp(project, 1500)
        assertEquals(SlotStatus.TRACKING_UNCERTAIN, during.people[0].status)
        val avatars = mapOf("local-test" to avatar())
        val source = frame(0.5)
        val rendered = AvatarCompositor.renderFrame(source, during, avatars)
        assertTrue("不可靠区间里仍然照常绘制（只是状态有标记）", stickerCenterX(rendered, source) > 0)
    }

    @Test
    fun `still photos keep their static position`() {
        // 静态照片没有时间轴：即使工程里带着轨迹（例如从动态照片转存），
        // 导出也必须用 coverFace 的位置，而不是"第 2 秒的插值位置"。
        val stillPerson = PersonSlot(
            id = "11111111-2222-4333-8444-555555555555",
            displayOrder = 0,
            coverFace = FaceRect(0.30, 0.5, 0.12, 0.16, 0.0, 0.95),
            avatarRef = "local-test",
            placement = app.avatarpin.model.Placement(),
            track = null,
            status = SlotStatus.READY,
        )
        val still = EditorCore.toProject(
            canvas,
            SourceInfo(SourceInfo.SourceKind.PHOTO, isMotionPhoto = false),
            listOf(stillPerson),
        )
        val shifted = EditorCore.atTimestamp(still, 2000)
        assertEquals("静态照片的工程不受时间影响", still.people[0].coverFace, shifted.people[0].coverFace)
        val avatars = mapOf("local-test" to avatar())
        val source = frame(0.30)
        val cx = stickerCenterX(AvatarCompositor.renderFrame(source, shifted, avatars), source) / canvas.width
        assertEquals("头像就贴在被检测到的那张脸上", 0.30, cx, 0.02)
    }
}
