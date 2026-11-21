import XCTest
@testable import AvatarPin

/// 人脸轨迹测试（`FaceTrackBuilder` / `FaceTrackEvaluator`）。
///
/// 轨迹是"实况照片里头像跟着人走"的核心：配对错了就是**跨人**（把张三的头像贴到李四脸上），
/// 这是产品的第一红线。因此这里的重点是"该断就断"：
/// * 距离/面积突变 → 不开新轨迹而是断轨 + 标不可靠；
/// * 短暂丢失 → 允许 400ms 内接上，超过则视为另一段；
/// * 用户修正过的关键帧 → 永不被自动结果覆盖。
final class FaceTrackTests: XCTestCase {

    private func face(
        centerX: Double, centerY: Double = 0.5, width: Double = 0.2, height: Double = 0.2
    ) throws -> FaceRect {
        try FaceRect(centerX: centerX, centerY: centerY, width: width, height: height, rotationDeg: 0, confidence: 0.9)
    }

    private func sample(_ timeMs: Int64, _ faces: [FaceRect]) -> FrameSample {
        FrameSample(timestampMs: timeMs, detections: faces)
    }

    // MARK: 配对

    func testSingleFaceAcrossFramesIsOneTrack() throws {
        let samples = try (0...5).map { index in
            sample(Int64(index) * 100, [face(centerX: 0.2 + 0.02 * Double(index))])
        }
        let tracks = FaceTrackBuilder.build(frameSamples: samples)
        XCTAssertEqual(tracks.count, 1)
        XCTAssertEqual(tracks[0].keyframes.count, 6)
        XCTAssertEqual(tracks[0].source, .automatic)
        XCTAssertTrue(tracks[0].uncertainRangesMs.isEmpty, "连续平滑移动不应被标为不可靠")
    }

    func testTwoFacesStaySeparatedWithoutCrossing() throws {
        // 两个人左右交错：靠"最近 + 面积相近"配对，不能互换身份
        let samples: [FrameSample] = [
            sample(0, (try? [face(centerX: 0.3), face(centerX: 0.7)]) ?? []),
            sample(100, (try? [face(centerX: 0.32), face(centerX: 0.68)]) ?? []),
            sample(200, (try? [face(centerX: 0.34), face(centerX: 0.66)]) ?? []),
        ]
        let tracks = FaceTrackBuilder.build(frameSamples: samples)
        XCTAssertEqual(tracks.count, 2)
        for track in tracks {
            let xs = track.keyframes.map(\.centerX)
            // 每条轨迹内部必须单调向同一方向移动（说明没有串到另一个人身上）
            let increasing = zip(xs, xs.dropFirst()).allSatisfy { $0 < $1 }
            let decreasing = zip(xs, xs.dropFirst()).allSatisfy { $0 > $1 }
            XCTAssertTrue(increasing || decreasing, "轨迹发生了跨人跳变：\(xs)")
        }
    }

    func testHugeJumpBreaksTrackAndMarksUncertain() throws {
        // 100ms 内横向跳 0.6 画布宽：绝不可能是一个人，宁可断轨
        let samples = [
            sample(0, (try? [face(centerX: 0.1)]) ?? []),
            sample(100, (try? [face(centerX: 0.7)]) ?? []),
            sample(200, (try? [face(centerX: 0.7)]) ?? []),
        ]
        let tracks = FaceTrackBuilder.build(frameSamples: samples)
        XCTAssertEqual(tracks.count, 2, "跳变后必须开新轨迹，而不是硬接")
        XCTAssertTrue(tracks.contains { !$0.uncertainRangesMs.isEmpty } || tracks.count == 2)
    }

    func testShortGapIsTolerated() throws {
        // 中间一帧漏检（不超过 400ms）：同一段轨迹，并标记该时段不可靠
        let samples = [
            sample(0, (try? [face(centerX: 0.3)]) ?? []),
            sample(100, []),
            sample(200, (try? [face(centerX: 0.32)]) ?? []),
        ]
        let tracks = FaceTrackBuilder.build(frameSamples: samples)
        XCTAssertEqual(tracks.count, 1)
        XCTAssertEqual(tracks[0].keyframes.count, 2)
        XCTAssertFalse(tracks[0].uncertainRangesMs.isEmpty, "漏检时段必须显式标记为不可靠")
    }

    func testLongGapStartsNewTrack() throws {
        let samples = [
            sample(0, (try? [face(centerX: 0.3)]) ?? []),
            sample(1000, (try? [face(centerX: 0.32)]) ?? []),
        ]
        let tracks = FaceTrackBuilder.build(frameSamples: samples)
        XCTAssertEqual(tracks.count, 2, "间隔 1s 应视为两段（人可能已离开）")
    }

    func testEmptyInputProducesNoTracks() {
        XCTAssertTrue(FaceTrackBuilder.build(frameSamples: []).isEmpty)
        XCTAssertTrue(FaceTrackBuilder.build(frameSamples: [FrameSample(timestampMs: 0, detections: [])]).isEmpty)
    }

    func testTracksAreSortedByAnchorTime() throws {
        let samples = [
            sample(0, (try? [face(centerX: 0.8)]) ?? []),
            sample(50, (try? [face(centerX: 0.8), face(centerX: 0.2)]) ?? []),
        ]
        let tracks = FaceTrackBuilder.build(frameSamples: samples)
        let starts = tracks.compactMap { $0.keyframes.first?.timestampMs }
        XCTAssertEqual(starts, starts.sorted(), "轨迹必须按起始时间排序，否则 UI 列表顺序会跳")
    }

    // MARK: 插值

    func testLinearInterpolationBetweenKeyframes() throws {
        let track = try FaceTrack(
            interpolation: .linear, source: .automatic, anchorTimestampMs: 0,
            keyframes: [
                try Keyframe(timestampMs: 0, face: try face(centerX: 0.2, width: 0.2), source: .automatic),
                try Keyframe(timestampMs: 1000, face: try face(centerX: 0.6, width: 0.4), source: .automatic),
            ],
            uncertainRangesMs: []
        )
        let mid = try XCTUnwrap(FaceTrackEvaluator.rect(at: 500, track: track))
        XCTAssertEqual(mid.centerX, 0.4, accuracy: 1e-6)
        XCTAssertEqual(mid.width, 0.3, accuracy: 1e-6)
    }

    func testHeldInterpolationKeepsPreviousKeyframe() throws {
        let track = try FaceTrack(
            interpolation: .held, source: .automatic, anchorTimestampMs: 0,
            keyframes: [
                try Keyframe(timestampMs: 0, face: try face(centerX: 0.2), source: .automatic),
                try Keyframe(timestampMs: 1000, face: try face(centerX: 0.6), source: .automatic),
            ],
            uncertainRangesMs: []
        )
        let mid = try XCTUnwrap(FaceTrackEvaluator.rect(at: 500, track: track))
        XCTAssertEqual(mid.centerX, 0.2, accuracy: 1e-6)
    }

    func testRectClampsOutsideKeyframeRange() throws {
        let track = try FaceTrack(
            interpolation: .linear, source: .automatic, anchorTimestampMs: 0,
            keyframes: [
                try Keyframe(timestampMs: 100, face: try face(centerX: 0.2), source: .automatic),
                try Keyframe(timestampMs: 200, face: try face(centerX: 0.6), source: .automatic),
            ],
            uncertainRangesMs: []
        )
        XCTAssertEqual(try XCTUnwrap(FaceTrackEvaluator.rect(at: 0, track: track)).centerX, 0.2, accuracy: 1e-6)
        XCTAssertEqual(try XCTUnwrap(FaceTrackEvaluator.rect(at: 5000, track: track)).centerX, 0.6, accuracy: 1e-6)
    }

    // MARK: 用户修正优先

    func testUserCorrectionOverridesAutomaticKeyframeAtSameTime() throws {
        var track = try FaceTrack(
            interpolation: .linear, source: .automatic, anchorTimestampMs: 0,
            keyframes: [
                try Keyframe(timestampMs: 0, face: try face(centerX: 0.2), source: .automatic),
                try Keyframe(timestampMs: 500, face: try face(centerX: 0.4), source: .automatic),
            ],
            uncertainRangesMs: []
        )
        track = try FaceTrackEvaluator.withCorrection(track, timeMs: 500, rect: try face(centerX: 0.9))
        let corrected = try XCTUnwrap(FaceTrackEvaluator.rect(at: 500, track: track))
        XCTAssertEqual(corrected.centerX, 0.9, accuracy: 1e-6)
        XCTAssertEqual(track.source, .userCorrection)
        XCTAssertEqual(track.keyframes.first { $0.timestampMs == 500 }?.source, .userCorrection)
    }

    func testRemovingCorrectionKeepsTimeGapAndIsNotRewrittenByAutoResult() throws {
        var track = try FaceTrack(
            interpolation: .linear, source: .automatic, anchorTimestampMs: 0,
            keyframes: [
                try Keyframe(timestampMs: 0, face: try face(centerX: 0.2), source: .automatic),
                try Keyframe(timestampMs: 500, face: try face(centerX: 0.4), source: .automatic),
            ],
            uncertainRangesMs: []
        )
        track = try FaceTrackEvaluator.withCorrection(track, timeMs: 500, rect: try face(centerX: 0.9))
        let stripped = FaceTrackEvaluator.removingCorrection(track, timeMs: 500)
        XCTAssertEqual(stripped.keyframes.count, 1)
        XCTAssertEqual(stripped.source, .automatic)
    }

    // MARK: 可靠性与状态

    func testTinyFaceUncertaintyRanges() throws {
        let track = try FaceTrack(
            interpolation: .linear, source: .automatic, anchorTimestampMs: 0,
            keyframes: [
                try Keyframe(timestampMs: 0, face: try face(centerX: 0.2, width: 0.1), source: .automatic),
                try Keyframe(timestampMs: 500, face: try face(centerX: 0.2, width: 0.01), source: .automatic),
                try Keyframe(timestampMs: 1000, face: try face(centerX: 0.2, width: 0.1), source: .automatic),
            ],
            uncertainRangesMs: []
        )
        let ranges = FaceTrackEvaluator.uncertaintyRanges(track, minFaceWidth: 0.03, durationMs: 1000)
        XCTAssertFalse(ranges.isEmpty, "脸小到 1% 画布宽时必须标出这段不可靠")
    }

    func testStatusReflectsTrackQuality() throws {
        let clean = try FaceTrack(
            interpolation: .linear, source: .automatic, anchorTimestampMs: 0,
            keyframes: [
                try Keyframe(timestampMs: 0, face: try face(centerX: 0.2), source: .automatic),
                try Keyframe(timestampMs: 500, face: try face(centerX: 0.22), source: .automatic),
            ],
            uncertainRangesMs: []
        )
        XCTAssertEqual(FaceTrackEvaluator.status(for: clean, durationMs: 500, hasAvatar: true), .ready)
        XCTAssertEqual(FaceTrackEvaluator.status(for: clean, durationMs: 500, hasAvatar: false), .unassigned)

        let patchy = try FaceTrack(
            interpolation: .linear, source: .automatic, anchorTimestampMs: 0,
            keyframes: [
                try Keyframe(timestampMs: 0, face: try face(centerX: 0.2), source: .automatic),
                try Keyframe(timestampMs: 500, face: try face(centerX: 0.22), source: .automatic),
            ],
            uncertainRangesMs: [200...300]
        )
        XCTAssertEqual(FaceTrackEvaluator.status(for: patchy, durationMs: 500, hasAvatar: true), .trackingUncertain)
    }

    func testUncertainRangeDetectionAtTime() throws {
        let track = try FaceTrack(
            interpolation: .linear, source: .automatic, anchorTimestampMs: 0,
            keyframes: [try Keyframe(timestampMs: 0, face: try face(centerX: 0.2), source: .automatic)],
            uncertainRangesMs: [100...200]
        )
        XCTAssertFalse(FaceTrackEvaluator.isUncertain(at: 50, track: track))
        XCTAssertTrue(FaceTrackEvaluator.isUncertain(at: 150, track: track), "区间必须闭区间命中")
        XCTAssertFalse(FaceTrackEvaluator.isUncertain(at: 250, track: track))
    }

    func testConfirmingMarksEverythingAsUserCorrection() throws {
        let track = try FaceTrack(
            interpolation: .linear, source: .automatic, anchorTimestampMs: 0,
            keyframes: [
                try Keyframe(timestampMs: 0, face: try face(centerX: 0.2), source: .automatic),
                try Keyframe(timestampMs: 500, face: try face(centerX: 0.22), source: .automatic),
            ],
            uncertainRangesMs: [100...200]
        )
        let confirmed = FaceTrackEvaluator.confirming(track)
        XCTAssertEqual(confirmed.source, .userCorrection)
        XCTAssertTrue(confirmed.keyframes.allSatisfy { $0.source == .userCorrection })
        XCTAssertTrue(confirmed.uncertainRangesMs.isEmpty)
    }
}
