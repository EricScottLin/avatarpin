import CoreGraphics
import XCTest
@testable import AvatarPin

/// 几何规则测试。
///
/// 这些数字不是"实现细节"，而是**三端共享的产品规则**（`docs/CONTRACTS.md` §几何）：
/// 直径 = max(脸宽, 脸高 × 0.72) × scale，默认 scale 1.15，夹在 0.06…0.45；
/// `lockedDiameter` 优先；手动位置永远优先于自动。任何一端改了公式，
/// 同一份工程文件在三端就会画出不同结果——所以这里逐条钉死。
final class AvatarGeometryTests: XCTestCase {

    private func face(
        centerX: Double = 0.5, centerY: Double = 0.5,
        width: Double = 0.2, height: Double = 0.25,
        rotationDeg: Double = 0, confidence: Double = 0.9
    ) throws -> FaceRect {
        try FaceRect(centerX: centerX, centerY: centerY, width: width, height: height, rotationDeg: rotationDeg, confidence: confidence)
    }

    // MARK: 直径公式

    func testDiameterUsesFaceWidthTimesDefaultScale() throws {
        let rect = try face(width: 0.2, height: 0.1) // 高 × 0.72 = 0.072 < 宽 0.2
        let circle = AvatarGeometry.avatarForFace(rect, placement: Placement())
        XCTAssertEqual(circle.diameter, 0.2 * AvatarGeometry.defaultFaceScale, accuracy: 1e-9)
        XCTAssertEqual(circle.centerX, 0.5, accuracy: 1e-9)
        XCTAssertEqual(circle.centerY, 0.5, accuracy: 1e-9)
    }

    func testDiameterFallsBackToFaceHeightRatio() throws {
        // 脸很窄很高（侧脸/被遮挡）：用 高 × 0.72 兜底，避免头像小到看不见
        let rect = try face(width: 0.05, height: 0.2)
        let circle = AvatarGeometry.avatarForFace(rect, placement: Placement())
        XCTAssertEqual(circle.diameter, 0.2 * AvatarGeometry.heightFallbackRatio * AvatarGeometry.defaultFaceScale, accuracy: 1e-9)
    }

    func testDiameterIsClampedToContractRange() throws {
        // 顶到上限：脸几乎占满画面
        let huge = AvatarGeometry.avatarForFace(
            try face(width: 1.0, height: 1.0),
            placement: Placement(auto: try AutoPlacement(scale: 3.0))
        )
        XCTAssertEqual(huge.diameter, AvatarGeometry.maxDiameter, accuracy: 1e-9)
        // 顶到下限：极小的脸（也被 clamp 抬高到 0.06）
        let tiny = AvatarGeometry.avatarForFace(
            try face(width: 0.001, height: 0.001),
            placement: Placement(auto: try AutoPlacement(scale: 0.5))
        )
        XCTAssertEqual(tiny.diameter, AvatarGeometry.minDiameter, accuracy: 1e-9)
    }

    func testLockedDiameterTakesPrecedenceOverScale() throws {
        var auto = try AutoPlacement(scale: 3.0)
        auto = try auto.with(lockedDiameter: .some(0.12))
        let circle = AvatarGeometry.avatarForFace(try face(width: 0.2, height: 0.3), placement: Placement(auto: auto))
        XCTAssertEqual(circle.diameter, 0.12, accuracy: 1e-9, "锁定直径必须无视 scale 与脸大小")
    }

    // MARK: 手动优先

    func testManualPlacementWinsOverAuto() throws {
        let manual = try ManualPlacement(scale: 1.4, offsetX: 0.1, offsetY: -0.05, rotationDeg: 15)
        let rect = try face(centerX: 0.4, centerY: 0.6, width: 0.2, height: 0.2)
        let circle = AvatarGeometry.avatarForFace(rect, placement: Placement(auto: try AutoPlacement(), manual: manual))
        // 手动缩放以"脸的基准尺寸"为基准（脸宽 0.2 → 0.2 × 1.4）
        XCTAssertEqual(circle.diameter, 0.2 * 1.4, accuracy: 1e-9)
        XCTAssertEqual(circle.centerX, 0.5, accuracy: 1e-9)
        XCTAssertEqual(circle.centerY, 0.55, accuracy: 1e-9)
        XCTAssertEqual(circle.rotationDeg, 15, accuracy: 1e-9)
    }

    func testAutoOffsetAndScaleApply() throws {
        let auto = try AutoPlacement(scale: 1.3, offsetX: 0.05, offsetY: 0.02)
        let rect = try face(centerX: 0.3, centerY: 0.7, width: 0.2, height: 0.2)
        let circle = AvatarGeometry.avatarForFace(rect, placement: Placement(auto: auto))
        XCTAssertEqual(circle.centerX, 0.35, accuracy: 1e-9)
        XCTAssertEqual(circle.centerY, 0.72, accuracy: 1e-9)
        XCTAssertEqual(circle.diameter, 0.2 * 1.3, accuracy: 1e-9)
    }

    // MARK: 边界与像素换算

    func testClampKeepsCircleInsideCanvasWithEpsilonFloor() {
        // 贴左上角：圆心必须至少留出半径，否则头像会被裁掉一半
        let circle = AvatarGeometry.clampCircle(centerX: 0, centerY: 0, diameter: 0.2, rotationDeg: 0)
        XCTAssertGreaterThanOrEqual(circle.centerX, 0.1)
        XCTAssertGreaterThanOrEqual(circle.centerY, 0.1)
        // 贴右下角同理
        let bottomRight = AvatarGeometry.clampCircle(centerX: 1, centerY: 1, diameter: 0.2, rotationDeg: 0)
        XCTAssertLessThanOrEqual(bottomRight.centerX, 0.9)
        XCTAssertLessThanOrEqual(bottomRight.centerY, 0.9)
    }

    func testTinyDiameterStillHasPositiveRadiusInPixels() {
        // 直径下限 × 极小画布时，半径按 EPSILON 取整也必须 ≥ 1px，
        // 否则 `CGContext.fillEllipse` 会画出 0 像素（"头像凭空消失"）。
        let pixels = AvatarGeometry.toPixels(
            AvatarGeometry.AvatarCircle(centerX: 0.5, centerY: 0.5, diameter: AvatarGeometry.minDiameter, rotationDeg: 0),
            canvasWidth: 8, canvasHeight: 8
        )
        XCTAssertGreaterThanOrEqual(pixels.radiusPx, 1)
    }

    func testPixelConversionMatchesNormalizedGeometry() {
        let circle = AvatarGeometry.AvatarCircle(centerX: 0.25, centerY: 0.75, diameter: 0.2, rotationDeg: 0)
        let pixels = AvatarGeometry.toPixels(circle, canvasWidth: 1000, canvasHeight: 2000)
        XCTAssertEqual(pixels.centerXPx, 250, accuracy: 1e-6)
        XCTAssertEqual(pixels.centerYPx, 1500, accuracy: 1e-6)
        // 直径以**画布宽度**为基准（与契约 diameterByCanvasWidth 一致）
        XCTAssertEqual(pixels.radiusPx, 100, accuracy: 1e-6)
    }

    func testContainsUsesDiameterRelativeToWidth() {
        let circle = AvatarGeometry.AvatarCircle(centerX: 0.5, centerY: 0.5, diameter: 0.2, rotationDeg: 0)
        XCTAssertTrue(AvatarGeometry.contains(circle, x: 0.5, y: 0.5, canvasWidth: 1000, canvasHeight: 2000))
        // 归一化的 y 方向半径 = 0.1 * 1000 / 2000 = 0.05
        XCTAssertFalse(AvatarGeometry.contains(circle, x: 0.5, y: 0.6, canvasWidth: 1000, canvasHeight: 2000))
        XCTAssertTrue(AvatarGeometry.contains(circle, x: 0.5, y: 0.54, canvasWidth: 1000, canvasHeight: 2000))
    }

    // MARK: 阅读顺序

    func testReadingOrderGroupsRowsThenLeftToRight() throws {
        // 上排两人（y 接近），下排一人；中间那张脸的 y 差在阈值内应视为同一排
        let topLeft = try face(centerX: 0.2, centerY: 0.3, width: 0.1, height: 0.1)
        let topRight = try face(centerX: 0.8, centerY: 0.34, width: 0.1, height: 0.1)
        let bottom = try face(centerX: 0.5, centerY: 0.8, width: 0.1, height: 0.1)
        let ordered = AvatarGeometry.orderFaces([topRight, bottom, topLeft])
        XCTAssertEqual(ordered.map(\.centerX), [0.2, 0.8, 0.5])
        let people = EditorCore.people(from: [topRight, bottom, topLeft])
        XCTAssertEqual(people.map(\.displayOrder), [0, 1, 2])
        XCTAssertEqual(people.map(\.coverFace.centerX), [0.2, 0.8, 0.5])
    }

    func testReadingOrderSeparatesRowsBeyondThreshold() throws {
        // 中位脸高 0.1 → 阈值 0.06；y 差 0.1 必须分成两排
        let first = try face(centerX: 0.7, centerY: 0.2, width: 0.1, height: 0.1)
        let second = try face(centerX: 0.3, centerY: 0.4, width: 0.1, height: 0.1)
        let ordered = AvatarGeometry.orderFaces([second, first])
        XCTAssertEqual(ordered.map(\.centerY), [0.2, 0.4])
    }

    // MARK: 交互几何

    func testDragIsRelativeToGestureStartNotAccumulated() throws {
        let start = AvatarGeometry.AvatarCircle(centerX: 0.5, centerY: 0.5, diameter: 0.2, rotationDeg: 0)
        let once = InteractionGeometry.dragTo(start: start, startX: 0.5, startY: 0.5, currentX: 0.6, currentY: 0.5)
        let twice = InteractionGeometry.dragTo(start: start, startX: 0.5, startY: 0.5, currentX: 0.6, currentY: 0.5)
        XCTAssertEqual(once.centerX, 0.6, accuracy: 1e-9)
        XCTAssertEqual(once, twice, "同一个手势状态必须得到同一个结果（幂等），否则快速拖动会漂移")
    }

    func testPinchAndRotatePreserveCenter() throws {
        let start = AvatarGeometry.AvatarCircle(centerX: 0.4, centerY: 0.6, diameter: 0.2, rotationDeg: 0)
        let pinched = InteractionGeometry.pinchTo(start: start, factor: 1.5)
        XCTAssertEqual(pinched.centerX, start.centerX)
        XCTAssertEqual(pinched.centerY, start.centerY)
        XCTAssertEqual(pinched.diameter, 0.3, accuracy: 1e-9)
        let rotated = InteractionGeometry.rotateTo(start: start, deltaDeg: 90)
        XCTAssertEqual(rotated.rotationDeg, 90, accuracy: 1e-9)
        XCTAssertEqual(rotated.diameter, start.diameter)
    }

    func testNormalizeDegreesWrapsIntoHalfOpenRange() {
        XCTAssertEqual(InteractionGeometry.normalizeDegrees(0), 0, accuracy: 1e-9)
        XCTAssertEqual(InteractionGeometry.normalizeDegrees(190), -170, accuracy: 1e-9)
        XCTAssertEqual(InteractionGeometry.normalizeDegrees(-190), 170, accuracy: 1e-9)
        XCTAssertEqual(InteractionGeometry.normalizeDegrees(540), 180, accuracy: 1e-9)
    }

    func testHitTestPicksTopmostSticker() throws {
        let bottom = try Sticker(
            id: EditorCore.newId(), avatarRef: "local-a", centerX: 0.5, centerY: 0.5,
            diameterByCanvasWidth: 0.3, rotationDeg: 0, zIndex: 0, style: nil, pinnedToPersonId: "p-low"
        )
        let top = try Sticker(
            id: EditorCore.newId(), avatarRef: "local-b", centerX: 0.5, centerY: 0.5,
            diameterByCanvasWidth: 0.1, rotationDeg: 0, zIndex: 5, style: nil, pinnedToPersonId: "p-high"
        )
        let hit = InteractionGeometry.hitTest([bottom, top], x: 0.5, y: 0.5, canvasWidth: 1000, canvasHeight: 1000)
        XCTAssertEqual(hit?.pinnedToPersonId, "p-high")
        // 只有大圆覆盖、小圆不覆盖的位置 → 命中的是大圆
        let edge = InteractionGeometry.hitTest([bottom, top], x: 0.5, y: 0.56, canvasWidth: 1000, canvasHeight: 1000)
        XCTAssertEqual(edge?.pinnedToPersonId, "p-low")
    }

    func testNextTopZAlwaysIncreases() throws {
        let stickers = try [
            Sticker(id: EditorCore.newId(), avatarRef: "local-a", centerX: 0.5, centerY: 0.5,
                    diameterByCanvasWidth: 0.1, rotationDeg: 0, zIndex: -3, style: nil, pinnedToPersonId: nil),
            Sticker(id: EditorCore.newId(), avatarRef: "local-b", centerX: 0.5, centerY: 0.5,
                    diameterByCanvasWidth: 0.1, rotationDeg: 0, zIndex: 7, style: nil, pinnedToPersonId: nil),
        ]
        XCTAssertEqual(InteractionGeometry.nextTopZ(stickers), 8)
        XCTAssertEqual(InteractionGeometry.nextTopZ([]), 0)
    }

    // MARK: 头像裁剪

    func testCropRectExpandsAroundFaceAndStaysInsideCanvas() throws {
        let rect = AvatarCropGeometry.cropRect(face: try face(centerX: 0.5, centerY: 0.5, width: 0.2, height: 0.2))
        // 外扩 25% → 边长 0.25
        XCTAssertEqual(rect.width, 0.25, accuracy: 1e-9)
        XCTAssertEqual(rect.height, 0.25, accuracy: 1e-9)
        XCTAssertEqual(rect.midX, 0.5, accuracy: 1e-9)
        XCTAssertEqual(rect.midY, 0.5, accuracy: 1e-9)

        // 贴边的脸：矩形必须被推回画面内，不能裁出黑边
        let corner = AvatarCropGeometry.cropRect(face: try face(centerX: 0.05, centerY: 0.95, width: 0.2, height: 0.2))
        XCTAssertGreaterThanOrEqual(corner.minX, 0)
        XCTAssertGreaterThanOrEqual(corner.minY, 0)
        XCTAssertLessThanOrEqual(corner.maxX, 1)
        XCTAssertLessThanOrEqual(corner.maxY, 1)
    }
}
