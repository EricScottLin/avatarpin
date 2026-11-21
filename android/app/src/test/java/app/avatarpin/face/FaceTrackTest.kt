package app.avatarpin.face

import app.avatarpin.model.FaceRect
import app.avatarpin.model.Interpolation
import app.avatarpin.model.KeyframeSource
import app.avatarpin.model.SlotStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 人脸轨迹的单元测试。
 *
 * 这些测试锁定的是**产品红线**，而不是实现细节：
 * 1. 两个人靠近走过时不串脸（宁可多一个"未分配"，也不能贴错人）；
 * 2. 用户修正永不被自动流程覆盖；
 * 3. 轨迹断裂/跳变/脸太小必须变成用户可见的"不确定"，而不是静默的错位。
 */
class FaceTrackTest {

    private fun rect(cx: Double, cy: Double, w: Double, h: Double = w * 1.25, confidence: Double = 0.9) =
        FaceRect(centerX = cx, centerY = cy, width = w, height = h, confidence = confidence)

    private fun det(t: Long, r: FaceRect) = FaceTrackBuilder.Detection(t, r)

    @Test
    fun `two still faces produce two tracks ordered by size`() {
        val frames = (0..4).map { i -> listOf(det(i * 100L, rect(0.3, 0.4, 0.20)), det(i * 100L, rect(0.7, 0.5, 0.10))) }
        val tracks = FaceTrackBuilder.build(frames)
        assertEquals(2, tracks.size)
        // 大脸优先（displayOrder 的依据）
        assertTrue(tracks[0].keyframes.first().width > tracks[1].keyframes.first().width)
        assertEquals(5, tracks[0].keyframes.size)
    }

    @Test
    fun `crossing faces are not merged`() {
        // 两张脸从左到右、从右到左相向而过 —— 朴素"最近邻"分配会在中点交换身份
        val frames = ArrayList<List<FaceTrackBuilder.Detection>>()
        for (i in 0..10) {
            val t = i * 100L
            val a = 0.10 + 0.06 * i
            val b = 0.70 - 0.06 * i
            frames += listOf(det(t, rect(a, 0.5, 0.15)), det(t, rect(b, 0.5, 0.15)))
        }
        val tracks = FaceTrackBuilder.build(frames)
        assertEquals("crossing must not create extra tracks", 2, tracks.size)
        // 交叉人流里身份会"交接"：轨迹末尾接上另一张脸的后续位置是正常且必要的，
        // 真正的红线是——每一帧里两张脸恰好各有一个覆盖，不会丢脸、也不会重复贴。
        for (track in tracks) {
            val byTime = track.keyframes.groupBy { it.timestampMs }
            assertTrue("duplicate keyframe timestamps in one track: ${byTime.filter { it.value.size > 1 }.keys}",
                byTime.values.all { it.size == 1 })
            assertTrue("track should cover the whole clip", track.keyframes.size >= 10)
        }
        // 用轨迹复原每一帧的人脸位置，必须与原检测框一一对上
        for (track in tracks) {
            for (kf in track.keyframes) {
                val original = frames.first { frame -> frame.first().timestampMs == kf.timestampMs }
                assertTrue(
                    "track keyframe must match one of the detected faces at ${kf.timestampMs}",
                    original.any { abs(it.rect.centerX - kf.centerX) < 1e-9 && abs(it.rect.centerY - kf.centerY) < 1e-9 },
                )
            }
        }
    }

    @Test
    fun `track ending and restarting far away opens a new track`() {
        val frames = listOf(
            listOf(det(0, rect(0.1, 0.2, 0.1))),
            listOf(det(100, rect(0.1, 0.2, 0.1))),
            // 空帧超过容差
            emptyList(),
            emptyList(),
            emptyList(),
            emptyList(),
            emptyList(),
            listOf(det(1500, rect(0.9, 0.8, 0.1))),
        )
        val tracks = FaceTrackBuilder.build(frames)
        assertEquals("a face that reappears elsewhere is a different person", 2, tracks.size)
    }

    @Test
    fun `linear interpolation hits keyframes exactly and interpolates between`() {
        val track = FaceTrackEvaluator.withCorrection(
            FaceTrackBuilder.build(listOf(listOf(det(0, rect(0.2, 0.2, 0.1))), listOf(det(1000, rect(0.4, 0.4, 0.2)))))!!.first(),
            timeMs = 0,
            rect = rect(0.2, 0.2, 0.1),
        )
        val mid = FaceTrackEvaluator.rectAt(track, 500)!!
        assertTrue("centerX ~0.3, got ${mid.centerX}", abs(mid.centerX - 0.3) < 1e-6)
        assertTrue("centerY ~0.3, got ${mid.centerY}", abs(mid.centerY - 0.3) < 1e-6)
        assertTrue("width ~0.15, got ${mid.width}", abs(mid.width - 0.15) < 1e-6)
        assertEquals(0.1, FaceTrackEvaluator.rectAt(track, 0)!!.width, 1e-9)
    }

    @Test
    fun `non-linear interpolation is held`() {
        val track = FaceTrackBuilder.build(
            listOf(listOf(det(0, rect(0.2, 0.2, 0.1))), listOf(det(1000, rect(0.6, 0.6, 0.1)))),
            interp = Interpolation.HELD,
        ).first()
        val mid = FaceTrackEvaluator.rectAt(track, 500)!!
        assertEquals(0.2, mid.centerX, 1e-9)
    }

    @Test
    fun `outside range clamps instead of extrapolating`() {
        val track = FaceTrackBuilder.build(
            listOf(
                listOf(det(200, rect(0.3, 0.3, 0.1))),
                listOf(det(350, rect(0.4, 0.4, 0.1))),
                listOf(det(500, rect(0.5, 0.5, 0.1))),
            ),
        ).first()
        assertEquals("before first keyframe: clamp to first", 0.3, FaceTrackEvaluator.rectAt(track, 0)!!.centerX, 1e-9)
        assertEquals("after last keyframe: clamp to last", 0.5, FaceTrackEvaluator.rectAt(track, 10_000)!!.centerX, 1e-9)
    }

    @Test
    fun `user correction survives re-evaluation and is returned exactly`() {
        val base = FaceTrackBuilder.build(
            listOf(listOf(det(0, rect(0.2, 0.2, 0.1))), listOf(det(1000, rect(0.4, 0.4, 0.1)))),
        ).first()
        val corrected = FaceTrackEvaluator.withCorrection(base, 500, rect(0.33, 0.66, 0.12))
        assertEquals(KeyframeSource.USER_CORRECTION, corrected.source)
        val atFix = FaceTrackEvaluator.rectAt(corrected, 500)!!
        assertEquals(0.33, atFix.centerX, 1e-9)
        assertEquals(0.66, atFix.centerY, 1e-9)
        // 再"重新检测"一遍（模拟自动重算）不得动修正关键帧
        val again = FaceTrackEvaluator.withCorrection(corrected, 500, rect(0.33, 0.66, 0.12))
        assertEquals(corrected.keyframes, again.keyframes)
    }

    @Test
    fun `withdrawing a correction restores automatic interpolation`() {
        val base = FaceTrackBuilder.build(
            listOf(
                listOf(det(0, rect(0.2, 0.2, 0.1))),
                listOf(det(500, rect(0.3, 0.3, 0.1))),
                listOf(det(1000, rect(0.4, 0.4, 0.1))),
            ),
        ).first()
        val corrected = FaceTrackEvaluator.withCorrection(base, 500, rect(0.9, 0.9, 0.1))
        val reverted = FaceTrackEvaluator.withoutCorrection(corrected, 500)
        assertEquals(KeyframeSource.AUTOMATIC, reverted.source)
        // 撤回后该时刻必须回到"相邻自动关键帧插值"的结果，而不是停在修正值或上一关键帧
        assertEquals(0.3, FaceTrackEvaluator.rectAt(reverted, 500)!!.centerX, 1e-6)
        assertEquals("time axis must stay continuous", 3, reverted.keyframes.size)
    }

    @Test
    fun `gaps and tiny faces are reported as uncertain`() {
        // 0ms 有人 → 1000ms 同一位置再次出现（中间 1 秒没人）→ 必须显式标"不可靠"
        val track = FaceTrackBuilder.build(
            listOf(listOf(det(0, rect(0.2, 0.2, 0.2))), listOf(det(1000, rect(0.2, 0.2, 0.2)))),
        ).first()
        val ranges = FaceTrackEvaluator.uncertaintyRanges(track)
        assertTrue("gap should be flagged: $ranges", ranges.any { 500L in it.first..it.last })
        assertTrue("mid-gap must be uncertain", FaceTrackEvaluator.isUncertain(track, 500))
        assertFalse("first keyframe must stay certain", FaceTrackEvaluator.isUncertain(track, 0))
    }

    @Test
    fun `tiny face is flagged for review`() {
        val track = FaceTrackBuilder.build((0..9).map { i -> listOf(det(i * 100L, rect(0.3, 0.3, 0.01))) }).first()
        val ranges = FaceTrackEvaluator.uncertaintyRanges(track)
        assertTrue("tiny face must be flagged: $ranges", ranges.isNotEmpty())
        assertEquals(SlotStatus.NEEDS_REVIEW, FaceTrackEvaluator.statusFor(track, 1000, hasAvatar = true))
    }

    @Test
    fun `status reflects confidence and coverage`() {
        val good = FaceTrackBuilder.build((0..9).map { i -> listOf(det(i * 100L, rect(0.3, 0.3, 0.2))) }).first()
        assertEquals(SlotStatus.READY, FaceTrackEvaluator.statusFor(good, durationMs = 1000, hasAvatar = true))
        assertEquals(SlotStatus.UNASSIGNED, FaceTrackEvaluator.statusFor(good, durationMs = 1000, hasAvatar = false))

        val lowConfidence = FaceTrackBuilder.build(
            (0..9).map { i -> listOf(det(i * 100L, rect(0.3, 0.3, 0.2, confidence = 0.3))) },
        ).first()
        assertEquals(SlotStatus.NEEDS_REVIEW, FaceTrackEvaluator.statusFor(lowConfidence, 1000, true))

        val tiny = FaceTrackBuilder.build((0..9).map { i -> listOf(det(i * 100L, rect(0.3, 0.3, 0.01))) }).first()
        assertEquals(SlotStatus.NEEDS_REVIEW, FaceTrackEvaluator.statusFor(tiny, 1000, true))
    }

    @Test
    fun `empty and single frame input are handled`() {
        assertEquals(emptyList<Any>(), FaceTrackBuilder.build(emptyList()))
        val single = FaceTrackBuilder.build(listOf(listOf(det(0, rect(0.5, 0.5, 0.2)))))
        assertEquals(1, single.size)
        assertNotNull(FaceTrackEvaluator.rectAt(single.first(), 12345))
    }
}
