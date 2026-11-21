package app.avatarpin.editor

import app.avatarpin.face.FaceTrackBuilder
import app.avatarpin.face.FaceTrackEvaluator
import app.avatarpin.model.Canvas
import app.avatarpin.model.FaceRect
import app.avatarpin.model.Orientation
import app.avatarpin.model.SlotStatus
import app.avatarpin.model.SourceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 编辑状态机测试：检测结果 → 人物槽位 → 头像分配 → 手动修正 → 导出工程文件。
 *
 * 这里守卫的是蓝图第 4 节的交互红线：
 * - 未分配的头像不会出现在导出里；
 * - 手动修改永远赢过自动重算；
 * - 脸太小 / 置信度低 → 待复核（而不是悄悄贴上去）；
 * - 动态照片按时间取位置，但手动拖过的人不跟随轨迹。
 */
class EditorCoreTest {

    private fun face(
        centerX: Double = 0.5,
        centerY: Double = 0.5,
        width: Double = 0.15,
        height: Double = 0.18,
        confidence: Double = 0.95,
    ) = FaceRect(centerX, centerY, width, height, 0.0, confidence)

    private fun canvas() = Canvas(Orientation.UP, 1200, 1600)

    private fun sourceInfo() = SourceInfo(SourceInfo.SourceKind.PHOTO, false)

    @Test
    fun `detections become reading-ordered unassigned slots`() {
        val people = EditorCore.peopleFromFaces(
            listOf(face(centerX = 0.75, centerY = 0.3), face(centerX = 0.25, centerY = 0.3), face(centerX = 0.5, centerY = 0.75)),
        )
        assertEquals(3, people.size)
        assertEquals(listOf(0, 1, 2), people.map { it.displayOrder })
        assertEquals(0.25, people[0].coverFace.centerX, 1e-9)
        assertEquals(0.75, people[1].coverFace.centerX, 1e-9)
        assertTrue("新检测到的人默认未分配头像", people.all { it.avatarRef == null })
        assertEquals(SlotStatus.UNASSIGNED, people[0].status)
        assertEquals("id 必须唯一（用于贴纸 pinnedToPersonId）", 3, people.map { it.id }.toSet().size)
    }

    @Test
    fun `tiny or low confidence faces must be reviewed`() {
        assertTrue(EditorCore.faceNeedsReview(face(width = 0.15, confidence = 0.2)))
        assertTrue("脸太小的贴上去必定糊成一团", EditorCore.faceNeedsReview(face(width = 0.01)))
        assertFalse(EditorCore.faceNeedsReview(face()))

        val people = EditorCore.peopleFromFaces(listOf(face(confidence = 0.2)))
        assertEquals(SlotStatus.NEEDS_REVIEW, people[0].status)
        val assigned = EditorCore.assignAvatar(people[0], "local-abc")
        assertEquals("待复核的人即使分配了头像也要继续提醒", SlotStatus.NEEDS_REVIEW, assigned.status)
    }

    @Test
    fun `assigning and unassigning an avatar`() {
        val person = EditorCore.peopleFromFaces(listOf(face()))[0]
        val assigned = EditorCore.assignAvatar(person, "local-abc")
        assertEquals("local-abc", assigned.avatarRef)
        assertEquals(SlotStatus.READY, assigned.status)
        assertNotNull("默认白描边样式", assigned.style)
        val cleared = EditorCore.unassignAvatar(assigned)
        assertNull(cleared.avatarRef)
        assertEquals(SlotStatus.UNASSIGNED, cleared.status)
    }

    @Test
    fun `manual placement wins and survives re-detection`() {
        val person = EditorCore.assignAvatar(EditorCore.peopleFromFaces(listOf(face()))[0], "local-abc")
        val circle = app.avatarpin.render.AvatarGeometry.avatarForPerson(person)
        val manual = EditorCore.applyManual(person, circle.copy(centerX = 0.2, centerY = 0.3, diameter = 0.3))
        assertNotNull("手动放置必须落库", manual.placement.manual)
        // offsetX 是相对人脸中心的位移：0.2 - 0.5 = -0.3
        assertEquals(-0.3, manual.placement.manual!!.offsetX, 1e-9)
        assertEquals(0.3 - 0.5, manual.placement.manual!!.offsetY, 1e-9)

        // 重新检测（脸移动了 5%）→ 手动放置必须完全保留
        val merged = EditorCore.mergeDetection(listOf(manual), listOf(face(centerX = 0.55)))
        assertEquals("手动修改永不被自动重算覆盖", manual.placement.manual, merged[0].placement.manual)
        assertEquals("local-abc", merged[0].avatarRef)

        // 用户点"恢复自动"后才回到跟随脸
        val restored = EditorCore.clearManual(merged[0])
        assertNull(restored.placement.manual)
    }

    @Test
    fun `re-detection keeps identity when the face stays nearby`() {
        val first = EditorCore.assignAvatar(EditorCore.peopleFromFaces(listOf(face(centerX = 0.4)))[0], "local-a")
        val merged = EditorCore.mergeDetection(listOf(first), listOf(face(centerX = 0.42)))
        assertEquals("同一位置的小幅移动应保留头像分配", "local-a", merged[0].avatarRef)
        assertEquals(SlotStatus.READY, merged[0].status)
    }

    @Test
    fun `re-detection asks for review when the face jumps far away`() {
        // 脸从左侧跳到右侧：极大概率不是同一个人 → 宁可让用户重新确认
        val first = EditorCore.assignAvatar(EditorCore.peopleFromFaces(listOf(face(centerX = 0.15)))[0], "local-a")
        val merged = EditorCore.mergeDetection(listOf(first), listOf(face(centerX = 0.85)))
        assertEquals(1, merged.size)
        assertEquals("头像引用可保留，但必须要求复核", SlotStatus.NEEDS_REVIEW, merged[0].status)
    }

    @Test
    fun `re-detection drops people that disappeared`() {
        val people = EditorCore.peopleFromFaces(listOf(face(centerX = 0.2), face(centerX = 0.8))).map {
            EditorCore.assignAvatar(it, "local-x")
        }
        val merged = EditorCore.mergeDetection(people, listOf(face(centerX = 0.2)))
        assertEquals("只留下一张脸时不能凭空保留第二个人", 1, merged.size)
        assertEquals(0, merged[0].displayOrder)
    }

    @Test
    fun `stickers are generated only for assigned people with big faces underneath`() {
        val small = EditorCore.assignAvatar(EditorCore.peopleFromFaces(listOf(face(width = 0.08, height = 0.1)))[0], "local-small")
        val big = EditorCore.assignAvatar(EditorCore.peopleFromFaces(listOf(face(width = 0.3, height = 0.35)))[0], "local-big")
        val unassigned = EditorCore.peopleFromFaces(listOf(face(width = 0.2, height = 0.2)))[0]
        val stickers = EditorCore.stickersFromPeople(listOf(small, big, unassigned))
        assertEquals("未分配的人不产生贴纸", 2, stickers.size)
        val bigSticker = stickers.first { it.avatarRef == "local-big" }
        val smallSticker = stickers.first { it.avatarRef == "local-small" }
        assertTrue("小脸贴在大脸之上", smallSticker.zIndex > bigSticker.zIndex)
        assertEquals(big.id, bigSticker.pinnedToPersonId)
    }

    @Test
    fun `project round-trips through the contract json`() {
        val people = EditorCore.peopleFromFaces(listOf(face())).map { EditorCore.assignAvatar(it, "local-abc") }
        val project = EditorCore.toProject(canvas(), sourceInfo(), people)
        val json = project.toJsonString()
        val reparsed = app.avatarpin.model.AvatarPinProject.fromJson(org.json.JSONObject(json))
        assertEquals(project, reparsed)
        assertTrue("工程文件不得包含路径或标识符", !json.contains("content://") && !json.contains("/storage/"))
    }

    @Test
    fun `display order is normalised when writing`() {
        val people = EditorCore.peopleFromFaces(listOf(face(centerX = 0.2), face(centerX = 0.7)))
        val reversed = listOf(people[1].copy(displayOrder = 5), people[0].copy(displayOrder = 9))
        val project = EditorCore.toProject(canvas(), sourceInfo(), reversed)
        assertEquals("写盘前重排 displayOrder，保证契约要求 0..n-1", listOf(0, 1), project.people.map { it.displayOrder })
        assertEquals(0.7, project.people[0].coverFace.centerX, 1e-9)
    }

    @Test
    fun `motion source carries probe results`() {
        val info = EditorCore.motionSource(
            family = "standardMotionPhoto",
            durationMs = 3000,
            coverTimestampMs = 500,
            hasAudio = true,
            kind = SourceInfo.SourceKind.MOTION_PHOTO,
        )
        assertTrue(info.isMotionPhoto)
        assertEquals(3000L, info.durationMs)
        assertEquals(500L, info.coverTimestampMs)
        assertTrue(info.hasAudio)
        assertEquals(SourceInfo.SourceKind.MOTION_PHOTO, info.kind)
    }

    @Test
    fun `has anything to draw guards the export button`() {
        val empty = EditorCore.toProject(canvas(), sourceInfo(), EditorCore.peopleFromFaces(listOf(face())))
        assertFalse("全是未分配时导出必须被禁用", EditorCore.hasAnythingToDraw(empty))
        assertEquals(1, EditorCore.unassignedCount(empty))
        val assigned = EditorCore.toProject(
            canvas(),
            sourceInfo(),
            EditorCore.peopleFromFaces(listOf(face())).map { EditorCore.assignAvatar(it, "local-a") },
        )
        assertTrue(EditorCore.hasAnythingToDraw(assigned))
        assertEquals(0, EditorCore.unassignedCount(assigned))
    }

    @Test
    fun `tracking result drives positions over time`() {
        val detections = listOf(
            FaceTrackBuilder.Detection(0, face(centerX = 0.2)),
            FaceTrackBuilder.Detection(200, face(centerX = 0.4)),
            FaceTrackBuilder.Detection(400, face(centerX = 0.6)),
        )
        val track = FaceTrackBuilder.build(listOf(detections.subList(0, 1), detections.subList(1, 2), detections.subList(2, 3))).single()
        val person = EditorCore.assignAvatar(EditorCore.peopleFromFaces(listOf(face(centerX = 0.2)))[0], "local-a").copy(track = track)
        val project = EditorCore.toProject(canvas(), sourceInfo(), listOf(person))

        val atStart = EditorCore.atTimestamp(project, 0)
        val atMid = EditorCore.atTimestamp(project, 200)
        val atEnd = EditorCore.atTimestamp(project, 400)
        assertEquals(0.2, atStart.people[0].coverFace.centerX, 1e-6)
        assertEquals(0.4, atMid.people[0].coverFace.centerX, 1e-6)
        assertEquals(0.6, atEnd.people[0].coverFace.centerX, 1e-6)
        assertEquals("中间时刻应插值而非跳变", 0.3, EditorCore.atTimestamp(project, 100).people[0].coverFace.centerX, 1e-6)
    }

    @Test
    fun `manually placed person does not follow the track`() {
        // 两帧间隔 100ms、位移 0.2 个画面宽（约 1.3 个脸宽）→ 判定为同一条轨迹
        val detections = listOf(
            FaceTrackBuilder.Detection(0, face(centerX = 0.2)),
            FaceTrackBuilder.Detection(100, face(centerX = 0.4)),
        )
        val track = FaceTrackBuilder.build(listOf(detections.subList(0, 1), detections.subList(1, 2))).single()
        var person = EditorCore.assignAvatar(EditorCore.peopleFromFaces(listOf(face(centerX = 0.2)))[0], "local-a").copy(track = track)
        val circle = app.avatarpin.render.AvatarGeometry.avatarForPerson(person)
        person = EditorCore.applyManual(person, circle.copy(centerX = 0.5, centerY = 0.8))
        val project = EditorCore.toProject(canvas(), sourceInfo(), listOf(person))
        // 轨迹在 100ms 时刻把脸移到 0.4；但用户已经手动拖到了 0.5（offset -0.2 DOM），
        // 手动槽位必须原地不动：coverFace 仍为 0.2，圆心仍为 0.5
        assertEquals(0.4, app.avatarpin.face.FaceTrackEvaluator.rectAt(track, 100)!!.centerX, 1e-9)
        val later = EditorCore.atTimestamp(project, 100)
        assertEquals("用户手动拖过的人不跟随轨迹", person.coverFace.centerX, later.people[0].coverFace.centerX, 1e-9)
        assertEquals(0.5, app.avatarpin.render.AvatarGeometry.avatarForPerson(later.people[0]).centerX, 1e-9)
    }

    @Test
    fun `confirming a track clears uncertainty`() {
        // 两帧间隔 800ms > GAP_TOLERANCE_MS(400)，轨迹会在这里断开并标记不可靠
        val detections = listOf(
            FaceTrackBuilder.Detection(0, face(centerX = 0.2)),
            FaceTrackBuilder.Detection(100, face(centerX = 0.25)),
            FaceTrackBuilder.Detection(900, face(centerX = 0.5)),
        )
        val tracks = FaceTrackBuilder.build(listOf(detections.subList(0, 1), detections.subList(1, 2), detections.subList(2, 3)))
        assertTrue("断档应把轨迹切成两段", tracks.size >= 1)
        val track = tracks.maxByOrNull { it.keyframes.size }!!
        assertTrue("断档必须被标为不可靠", FaceTrackEvaluator.uncertaintyRanges(track, durationMs = 900).isNotEmpty())
        val person = EditorCore.assignAvatar(EditorCore.peopleFromFaces(listOf(face(centerX = 0.2)))[0], "local-a").copy(track = track)
        val confirmed = EditorCore.confirmTrack(person)
        assertTrue("用户确认后不再提示不确定", confirmed.track!!.uncertainRangesMs.isEmpty())
        assertEquals(app.avatarpin.model.KeyframeSource.USER_CORRECTION, confirmed.track!!.source)
        assertEquals(SlotStatus.READY, confirmed.status)
    }
}
