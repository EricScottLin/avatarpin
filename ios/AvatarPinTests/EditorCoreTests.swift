import CoreGraphics
import XCTest
@testable import AvatarPin

/// 编辑状态机测试（`EditorCore`）。
///
/// 这里覆盖的是**产品红线**，不是实现细节：
/// * 未分配的脸绝不被覆盖；
/// * 用户手动位置永不被自动重算覆盖；
/// * 脸太小 / 置信度低必须显式标"待确认"，不允许悄悄贴；
/// * 动态照片某时刻"看不清"必须标 `trackingUncertain`，并且不影响静态行为。
final class EditorCoreTests: XCTestCase {

    private func face(
        centerX: Double = 0.5, centerY: Double = 0.5,
        width: Double = 0.2, height: Double = 0.25, confidence: Double = 0.9
    ) throws -> FaceRect {
        try FaceRect(centerX: centerX, centerY: centerY, width: width, height: height, rotationDeg: 0, confidence: confidence)
    }

    private func canvas() -> Canvas {
        Canvas.unchecked(width: 1200, height: 1600)
    }

    private func stillSource() throws -> SourceInfo {
        try SourceInfo.still()
    }

    private func project(people: [PersonSlot], stickers: [Sticker] = []) throws -> AvatarPinProject {
        try AvatarPinProject(
            canvas: canvas(), source: stillSource(), people: people, stickers: stickers, updatedAt: "2024-05-01T00:00:00Z"
        )
    }

    private func person(
        index: Int = 0, avatarRef: String? = nil, status: SlotStatus = .unassigned,
        face rect: FaceRect? = nil, track: FaceTrack? = nil
    ) throws -> PersonSlot {
        try PersonSlot(
            id: "person-\(index)-\(UUID().uuidString.prefix(8))",
            displayOrder: index,
            coverFace: try rect ?? face(),
            avatarRef: avatarRef,
            placement: Placement(),
            track: track,
            status: status,
            style: nil
        )
    }

    // MARK: 检测 → 槽位

    func testPeopleFromFacesFollowsReadingOrder() throws {
        let faces = [
            try face(centerX: 0.8, centerY: 0.3, width: 0.1, height: 0.1),
            try face(centerX: 0.2, centerY: 0.32, width: 0.1, height: 0.1),
        ]
        let people = EditorCore.people(from: faces)
        XCTAssertEqual(people.count, 2)
        XCTAssertEqual(people.map(\.displayOrder), [0, 1])
        XCTAssertEqual(people[0].coverFace.centerX, 0.2, accuracy: 1e-9)
        XCTAssertTrue(people.allSatisfy { $0.avatarRef == nil && $0.status == .unassigned })
    }

    func testTinyOrLowConfidenceFaceIsNeedsReviewImmediately() throws {
        let tiny = EditorCore.people(from: [try face(width: 0.02, height: 0.02, confidence: 0.99)])
        XCTAssertEqual(tiny.first?.status, .needsReview, "脸宽 < 0.03 时必须提示用户确认")

        let blurry = EditorCore.people(from: [try face(width: 0.2, height: 0.2, confidence: 0.2)])
        XCTAssertEqual(blurry.first?.status, .needsReview, "置信度 < 0.5 时必须提示用户确认")

        let normal = EditorCore.people(from: [try face(width: 0.2, height: 0.2, confidence: 0.9)])
        XCTAssertEqual(normal.first?.status, .unassigned)
    }

    // MARK: 分配 / 取消

    func testAssignAvatarMarksReady() throws {
        let person = try person()
        let assigned = EditorCore.assignAvatar(person, avatarRef: "local-abc")
        XCTAssertEqual(assigned.avatarRef, "local-abc")
        XCTAssertEqual(assigned.status, .ready)
        XCTAssertNotNil(assigned.style, "首次分配应带上默认白描边样式")
        XCTAssertTrue(AvatarGeometry.draws(assigned))
    }

    func testAssignAvatarToSmallFaceKeepsNeedsReview() throws {
        let person = try person(face: try face(width: 0.02, height: 0.02))
        let assigned = EditorCore.assignAvatar(person, avatarRef: "local-abc")
        XCTAssertEqual(assigned.status, .needsReview, "小脸即使贴了头像也要继续提醒")
        XCTAssertTrue(AvatarGeometry.draws(assigned), "待复核状态仍应参与导出（否则用户会以为没贴上）")
    }

    func testTrackingUncertainSurvivesAssignment() throws {
        let person = try person(status: .trackingUncertain)
        let assigned = EditorCore.assignAvatar(person, avatarRef: "local-abc")
        XCTAssertEqual(assigned.status, .trackingUncertain)
    }

    func testUnassignClearsAvatarStyleAndManual() throws {
        let manual = try ManualPlacement(scale: 1.4, offsetX: 0.1, offsetY: 0.1, rotationDeg: 30)
        let base = try person(avatarRef: "local-abc", status: .ready)
        let withManual = base.with(placement: Placement(auto: try AutoPlacement(), manual: manual), style: .some(try StickerStyle()))
        let cleared = EditorCore.unassignAvatar(withManual)
        XCTAssertNil(cleared.avatarRef)
        XCTAssertEqual(cleared.status, .unassigned)
        XCTAssertNil(cleared.placement.manual, "取消分配后人工修正随之失效（那个偏移是给那张头像用的）")
        XCTAssertFalse(AvatarGeometry.draws(cleared))
    }

    // MARK: 手动优先

    func testApplyManualRecordsOffsetRelativeToFace() throws {
        let person = try person(face: try face(centerX: 0.4, centerY: 0.6, width: 0.2, height: 0.2))
        let circle = AvatarGeometry.AvatarCircle(centerX: 0.5, centerY: 0.5, diameter: 0.3, rotationDeg: 20)
        let moved = EditorCore.applyManual(person, circle: circle)
        let manual = try XCTUnwrap(moved.placement.manual)
        XCTAssertEqual(manual.offsetX, 0.1, accuracy: 1e-9)
        XCTAssertEqual(manual.offsetY, -0.1, accuracy: 1e-9)
        XCTAssertEqual(manual.scale, 0.3 / 0.2, accuracy: 1e-9, "manual.scale 以脸基准尺寸为口径")
        XCTAssertEqual(manual.rotationDeg, 20, accuracy: 1e-9)

        // 手动结果再走一遍几何：得到的圆必须与用户放下时一致（往返一致）
        let recomputed = AvatarGeometry.avatarForPerson(moved)
        XCTAssertEqual(recomputed.centerX, 0.5, accuracy: 1e-9)
        XCTAssertEqual(recomputed.centerY, 0.5, accuracy: 1e-9)
        XCTAssertEqual(recomputed.diameter, 0.3, accuracy: 1e-9)
    }

    func testAutomaticRecomputationNeverOverridesManualPlacement() throws {
        let person = try person(face: try face(centerX: 0.4, centerY: 0.4, width: 0.2, height: 0.2))
        let moved = EditorCore.applyManual(
            person,
            circle: AvatarGeometry.AvatarCircle(centerX: 0.31, centerY: 0.45, diameter: 0.25, rotationDeg: 0)
        )
        // 模拟"人脸位置变了"（重新检测 / 动态照片换帧）
        let shiftedFace = try face(centerX: 0.7, centerY: 0.2, width: 0.3, height: 0.3)
        let shifted = moved.with(coverFace: shiftedFace)
        let circle = AvatarGeometry.avatarForPerson(shifted)
        // 手动偏移是"相对脸的"，所以跟随人脸一起移动：偏移量保持不变
        XCTAssertEqual(circle.centerX, 0.7 + (0.31 - 0.4), accuracy: 1e-9)
        XCTAssertEqual(circle.centerY, 0.2 + (0.45 - 0.4), accuracy: 1e-9)
        XCTAssertEqual(circle.diameter, 0.3 * 0.25 / 0.2, accuracy: 1e-9, "手动缩放按同一比例跟随脸变大")
    }

    func testClearManualReturnsToAuto() throws {
        let person = try person(face: try face(width: 0.2, height: 0.2))
        let moved = EditorCore.applyManual(person, circle: AvatarGeometry.AvatarCircle(centerX: 0.6, centerY: 0.6, diameter: 0.2, rotationDeg: 0))
        XCTAssertNotNil(moved.placement.manual)
        let cleared = EditorCore.clearManual(moved)
        XCTAssertNil(cleared.placement.manual)
        let auto = AvatarGeometry.avatarForPerson(cleared)
        XCTAssertEqual(auto.centerX, 0.5, accuracy: 1e-9)
        XCTAssertEqual(auto.diameter, 0.2 * AvatarGeometry.defaultFaceScale, accuracy: 1e-9)
    }

    func testLockDiameterIsRespected() throws {
        let person = try person(face: try face(width: 0.2, height: 0.2))
        let locked = EditorCore.lockDiameter(person, diameter: 0.1)
        XCTAssertEqual(AvatarGeometry.avatarForPerson(locked).diameter, 0.1, accuracy: 1e-9)
        let unlocked = EditorCore.lockDiameter(locked, diameter: nil)
        XCTAssertEqual(
            AvatarGeometry.avatarForPerson(unlocked).diameter,
            0.2 * AvatarGeometry.defaultFaceScale, accuracy: 1e-9
        )
    }

    // MARK: 重新检测合并

    func testMergeDetectionKeepsAssignmentsForSamePeople() throws {
        let first = try face(centerX: 0.3, centerY: 0.5, width: 0.2, height: 0.2)
        let existing = [try person(index: 0, avatarRef: "local-aaa", status: .ready, face: first)]
        let merged = EditorCore.mergeDetection(
            existing: existing,
            faces: [try face(centerX: 0.31, centerY: 0.5, width: 0.2, height: 0.2)]
        )
        XCTAssertEqual(merged.count, 1)
        XCTAssertEqual(merged[0].avatarRef, "local-aaa")
        XCTAssertEqual(merged[0].id, existing[0].id, "同一人必须保持 id（否则选中状态与撤销栈都会断）")
        XCTAssertEqual(merged[0].coverFace.centerX, 0.31, accuracy: 1e-9)
    }

    func testMergeDetectionDowngradesWhenFaceMovedTooFar() throws {
        let existing = [try person(index: 0, avatarRef: "local-aaa", status: .ready, face: try face(centerX: 0.1, centerY: 0.1, width: 0.1, height: 0.1))]
        // 新检测在很远的另一侧：不能把原人的头像当成"这个人"贴上去
        let merged = EditorCore.mergeDetection(
            existing: existing,
            faces: [try face(centerX: 0.9, centerY: 0.9, width: 0.1, height: 0.1)]
        )
        XCTAssertEqual(merged.count, 1)
        XCTAssertEqual(merged[0].status, .needsReview, "身份不确定必须要求用户确认")
    }

    func testMergeDetectionHandlesFewerFaces() throws {
        let existing = [
            try person(index: 0, avatarRef: "local-aaa", status: .ready),
            try person(index: 1, avatarRef: "local-bbb", status: .ready, face: try face(centerX: 0.8, centerY: 0.8)),
        ]
        let merged = EditorCore.mergeDetection(existing: existing, faces: [try face(centerX: 0.5, centerY: 0.5)])
        XCTAssertEqual(merged.count, 1, "少检出的那条槽位被丢弃（照片里已经没有这张脸）")
    }

    func testIsProbablySamePersonRule() throws {
        let base = try face(centerX: 0.5, centerY: 0.5, width: 0.2, height: 0.2)
        XCTAssertTrue(EditorCore.isProbablySamePerson(base, try face(centerX: 0.55, centerY: 0.5, width: 0.2, height: 0.2)))
        XCTAssertFalse(EditorCore.isProbablySamePerson(base, try face(centerX: 0.9, centerY: 0.5, width: 0.2, height: 0.2)))
        XCTAssertFalse(EditorCore.isProbablySamePerson(base, try face(centerX: 0.5, centerY: 0.5, width: 0.5, height: 0.5)))
    }

    // MARK: 贴纸派生

    func testStickersAreDerivedWithSmallFacesOnTop() throws {
        let big = try person(index: 0, avatarRef: "local-big", status: .ready,
                             face: try face(centerX: 0.25, centerY: 0.5, width: 0.4, height: 0.4))
        let small = try person(index: 1, avatarRef: "local-small", status: .ready,
                               face: try face(centerX: 0.75, centerY: 0.5, width: 0.1, height: 0.1))
        let stickers = EditorCore.stickers(from: [small, big])
        XCTAssertEqual(stickers.count, 2)
        let smallSticker = try XCTUnwrap(stickers.first { $0.avatarRef == "local-small" })
        let bigSticker = try XCTUnwrap(stickers.first { $0.avatarRef == "local-big" })
        XCTAssertGreaterThan(smallSticker.zIndex, bigSticker.zIndex, "小脸必须在上层，否则会被大脸挡住")
        XCTAssertEqual(smallSticker.pinnedToPersonId, small.id)
        // zIndex 必须严格递增（倒挂会让排序不确定）
        XCTAssertEqual(stickers.map(\.zIndex), [0, 1])
    }

    func testUnassignedFacesProduceNoSticker() throws {
        let people = [
            try person(index: 0, avatarRef: nil, status: .unassigned),
            try person(index: 1, avatarRef: "local-ok", status: .ready, face: try face(centerX: 0.7, centerY: 0.3)),
        ]
        let stickers = EditorCore.stickers(from: people)
        XCTAssertEqual(stickers.count, 1)
        XCTAssertEqual(stickers[0].avatarRef, "local-ok")
    }

    func testRebuildRegeneratesPersonStickersAndKeepsPinnedOnes() throws {
        let manualSticker = try Sticker(
            id: EditorCore.newId(), avatarRef: "local-manual", centerX: 0.1, centerY: 0.1,
            diameterByCanvasWidth: 0.2, rotationDeg: 0, zIndex: 3, style: nil, pinnedToPersonId: nil
        )
        let base = try project(
            people: [try person(index: 0, avatarRef: "local-old", status: .ready)],
            stickers: [manualSticker]
        )
        let newPeople = [
            try person(index: 0, avatarRef: "local-new", status: .ready, face: try face(centerX: 0.3, centerY: 0.3))
        ]
        let rebuilt = EditorCore.rebuild(base, people: newPeople)
        XCTAssertTrue(rebuilt.stickers.contains { $0.id == manualSticker.id }, "手工贴纸不属于任何人物，必须保留")
        XCTAssertTrue(rebuilt.stickers.contains { $0.avatarRef == "local-new" })
        XCTAssertFalse(rebuilt.stickers.contains { $0.avatarRef == "local-old" }, "旧的人物贴纸必须被重建掉")
    }

    // MARK: 动态照片：按时间取帧

    func testAtTimestampInterpolatesTrackPositions() throws {
        let track = try FaceTrack(
            interpolation: .linear,
            source: .automatic,
            anchorTimestampMs: 0,
            keyframes: [
                try Keyframe(timestampMs: 0, face: try face(centerX: 0.2, centerY: 0.5, width: 0.2, height: 0.2), source: .automatic),
                try Keyframe(timestampMs: 1000, face: try face(centerX: 0.8, centerY: 0.5, width: 0.2, height: 0.2), source: .automatic),
            ],
            uncertainRangesMs: []
        )
        let slot = try person(index: 0, avatarRef: "local-aaa", status: .ready, face: try face(centerX: 0.2, centerY: 0.5), track: track)
        let base = try AvatarPinProject(canvas: canvas(), source: try SourceInfo.appleLivePhoto(durationMs: 1000, coverTimestampMs: 0, hasAudio: true), people: [slot], stickers: [], updatedAt: nil)

        let mid = EditorCore.atTimestamp(base, timeMs: 500)
        XCTAssertEqual(mid.people[0].coverFace.centerX, 0.5, accuracy: 1e-6)
        let early = EditorCore.atTimestamp(base, timeMs: 0)
        XCTAssertEqual(early.people[0].coverFace.centerX, 0.2, accuracy: 1e-6)
    }

    func testAtTimestampDoesNotOverrideManualPlacement() throws {
        let track = try FaceTrack(
            interpolation: .linear, source: .automatic, anchorTimestampMs: 0,
            keyframes: [
                try Keyframe(timestampMs: 0, face: try face(centerX: 0.2, centerY: 0.5), source: .automatic),
                try Keyframe(timestampMs: 1000, face: try face(centerX: 0.8, centerY: 0.5), source: .automatic),
            ],
            uncertainRangesMs: []
        )
        let manual = try ManualPlacement(scale: 1.2, offsetX: 0.05, offsetY: 0, rotationDeg: 0)
        let slot = try PersonSlot(
            id: "manual-person", displayOrder: 0,
            coverFace: try face(centerX: 0.2, centerY: 0.5), avatarRef: "local-aaa",
            placement: Placement(auto: try AutoPlacement(), manual: manual),
            track: track, status: .ready, style: nil
        )
        let base = try AvatarPinProject(canvas: canvas(), source: try SourceInfo.appleLivePhoto(durationMs: 1000, coverTimestampMs: 0, hasAudio: true), people: [slot], stickers: [], updatedAt: nil)
        let frame = EditorCore.atTimestamp(base, timeMs: 900)
        XCTAssertEqual(frame.people[0].coverFace.centerX, 0.2, accuracy: 1e-9, "手动拖过的人不跟随轨迹")
    }

    func testAtTimestampMarksUncertainRanges() throws {
        let track = try FaceTrack(
            interpolation: .linear, source: .automatic, anchorTimestampMs: 0,
            keyframes: [
                try Keyframe(timestampMs: 0, face: try face(), source: .automatic),
                try Keyframe(timestampMs: 2000, face: try face(centerX: 0.6), source: .automatic),
            ],
            uncertainRangesMs: [1500...1800]
        )
        let slot = try person(index: 0, avatarRef: "local-aaa", status: .ready, track: track)
        let base = try AvatarPinProject(canvas: canvas(), source: try SourceInfo.appleLivePhoto(durationMs: 2000, coverTimestampMs: 0, hasAudio: true), people: [slot], stickers: [], updatedAt: nil)
        XCTAssertEqual(EditorCore.atTimestamp(base, timeMs: 1600).people[0].status, .trackingUncertain)
        XCTAssertEqual(EditorCore.atTimestamp(base, timeMs: 1000).people[0].status, .ready)
    }

    func testConfirmTrackClearsUncertaintyAndTagsKeyframes() throws {
        let track = try FaceTrack(
            interpolation: .linear, source: .automatic, anchorTimestampMs: 0,
            keyframes: [
                try Keyframe(timestampMs: 0, face: try face(), source: .automatic),
                try Keyframe(timestampMs: 500, face: try face(centerX: 0.6), source: .automatic),
            ],
            uncertainRangesMs: [0...500]
        )
        let slot = try person(index: 0, avatarRef: "local-aaa", status: .trackingUncertain, track: track)
        let confirmed = EditorCore.confirmTrack(slot)
        XCTAssertEqual(confirmed.status, .ready)
        XCTAssertEqual(confirmed.track?.uncertainRangesMs, [])
        XCTAssertEqual(confirmed.track?.source, .userCorrection)
        XCTAssertTrue(confirmed.track?.keyframes.allSatisfy { $0.source == .userCorrection } ?? false)
    }

    // MARK: 计数

    func testUnassignedCountAndContentCheck() throws {
        let people = [
            try person(index: 0, avatarRef: "local-aaa", status: .ready),
            try person(index: 1, avatarRef: nil, status: .unassigned, face: try face(centerX: 0.8)),
        ]
        let proj = try project(people: people)
        XCTAssertEqual(EditorCore.unassignedCount(proj), 1)
        XCTAssertTrue(EditorCore.hasAnythingToDraw(proj))
        let empty = try project(people: [try person(index: 0, avatarRef: nil, status: .unassigned)])
        XCTAssertFalse(EditorCore.hasAnythingToDraw(empty), "全未分配时不能导出（否则导出一张和原图一样的图）")
    }
}
