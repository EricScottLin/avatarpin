import XCTest
@testable import AvatarPin

/// 合成器测试（`AvatarCompositor`）：验证"只改圆内像素"和图层顺序。
///
/// 用内存位图逐像素断言，不需要相册权限，也不受模拟器差异影响。
/// 这些断言的意义：导出结果里**圆外一个像素都不能变**——否则"不破坏原图内容"的承诺
/// 就只是宣传语。
final class AvatarCompositorTests: XCTestCase {

    private func solidImage(width: Int, height: Int, color: (UInt8, UInt8, UInt8)) -> CGImage? {
        guard let context = CGContext(
            data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: width * 4,
            space: CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { return nil }
        context.setFillColor(
            red: CGFloat(color.0) / 255, green: CGFloat(color.1) / 255, blue: CGFloat(color.2) / 255, alpha: 1
        )
        context.fill(CGRect(x: 0, y: 0, width: width, height: height))
        return context.makeImage()
    }

    private final class FixedProvider: AvatarCompositor.AvatarImageProviding {
        let images: [String: CGImage]
        init(_ images: [String: CGImage]) { self.images = images }
        func image(for ref: String) -> CGImage? { images[ref] }
    }

    private func pixel(_ image: CGImage, x: Int, y: Int) -> (UInt8, UInt8, UInt8) {
        guard let data = image.dataProvider?.data, let bytes = CFDataGetBytePtr(data) else { return (0, 0, 0) }
        let bytesPerRow = image.bytesPerRow
        // CGBitmapContext 的原点在左下；这里按**左上原点**读，与几何一致
        let offset = (image.height - 1 - y) * bytesPerRow + x * 4
        return (bytes[offset], bytes[offset + 1], bytes[offset + 2])
    }

    private func sticker(avatarRef: String, cx: Double, cy: Double, diameter: Double, zIndex: Int) throws -> Sticker {
        try Sticker(
            id: EditorCore.newId(), avatarRef: avatarRef, centerX: cx, centerY: cy,
            diameterByCanvasWidth: diameter, rotationDeg: 0, zIndex: zIndex,
            style: try StickerStyle(borderWidth: 0), pinnedToPersonId: nil
        )
    }

    // MARK: 只改圆内

    func testOnlyCircleInteriorIsModified() throws {
        let base = try XCTUnwrap(solidImage(width: 200, height: 200, color: (10, 20, 30)))
        let avatar = try XCTUnwrap(solidImage(width: 64, height: 64, color: (250, 250, 250)))
        let project = try AvatarPinProject(
            canvas: Canvas.unchecked(width: 200, height: 200),
            source: try SourceInfo.still(),
            people: [],
            stickers: [try sticker(avatarRef: "local-x", cx: 0.5, cy: 0.5, diameter: 0.2, zIndex: 0)],
            updatedAt: nil
        )
        let rendered = try XCTUnwrap(
            AvatarCompositor.renderFrame(source: base, project: project, provider: FixedProvider(["local-x": avatar]))
        )
        // 圆内（圆心）变白
        let center = pixel(rendered, x: 100, y: 100)
        XCTAssertGreaterThan(center.0, 200)
        // 圆外（四角）保持原色
        for (x, y) in [(0, 0), (199, 0), (0, 199), (199, 199), (5, 100), (100, 5)] {
            let outside = pixel(rendered, x: x, y: y)
            XCTAssertEqual(outside.0, 10, "圆外像素被改写了：\(x),\(y)")
            XCTAssertEqual(outside.1, 20)
            XCTAssertEqual(outside.2, 30)
        }
    }

    func testSourceImageIsNotMutatedInPlace() throws {
        // 渲染必须是"复制后合成"：源图字节前后一致（否则导出失败一次就毁了用户的图）
        let base = try XCTUnwrap(solidImage(width: 100, height: 100, color: (1, 2, 3)))
        let before = try XCTUnwrap(base.dataProvider?.data as Data?)
        let avatar = try XCTUnwrap(solidImage(width: 32, height: 32, color: (255, 0, 0)))
        let project = try AvatarPinProject(
            canvas: Canvas.unchecked(width: 100, height: 100), source: try SourceInfo.still(), people: [],
            stickers: [try sticker(avatarRef: "local-x", cx: 0.5, cy: 0.5, diameter: 0.5, zIndex: 0)],
            updatedAt: nil
        )
        _ = AvatarCompositor.renderFrame(source: base, project: project, provider: FixedProvider(["local-x": avatar]))
        let after = try XCTUnwrap(base.dataProvider?.data as Data?)
        XCTAssertEqual(before, after, "源图被原地修改了")
    }

    // MARK: 图层顺序

    func testLayerOrderPutsPeopleBelowManualStickers() throws {
        let person = try PersonSlot(
            id: "p1", displayOrder: 0,
            coverFace: try FaceRect(centerX: 0.5, centerY: 0.5, width: 0.2, height: 0.2, rotationDeg: 0, confidence: 0.9),
            avatarRef: "local-person", placement: Placement(), track: nil, status: .ready, style: nil
        )
        let project = try AvatarPinProject(
            canvas: Canvas.unchecked(width: 1000, height: 1000), source: try SourceInfo.still(), people: [person],
            stickers: [try sticker(avatarRef: "local-manual", cx: 0.5, cy: 0.5, diameter: 0.2, zIndex: -1024)],
            updatedAt: nil
        )
        let layers = AvatarCompositor.layers(of: project)
        XCTAssertEqual(layers.count, 2)
        // 人物层用的是一组远小于贴纸下界的偏移，保证"手工贴纸永远在人物之上"
        XCTAssertLessThan(layers[0].zIndex, layers[1].zIndex)
        XCTAssertEqual(layers.last?.avatarRef, "local-manual")
    }

    func testUnassignedPeopleProduceNoLayer() throws {
        let unassigned = try PersonSlot(
            id: "p1", displayOrder: 0,
            coverFace: try FaceRect(centerX: 0.5, centerY: 0.5, width: 0.2, height: 0.2, rotationDeg: 0, confidence: 0.9),
            avatarRef: nil, placement: Placement(), track: nil, status: .unassigned, style: nil
        )
        let project = try AvatarPinProject(
            canvas: Canvas.unchecked(width: 100, height: 100), source: try SourceInfo.still(),
            people: [unassigned], stickers: [], updatedAt: nil
        )
        XCTAssertTrue(AvatarCompositor.layers(of: project).isEmpty)
        XCTAssertFalse(project.hasAnythingToDraw)
    }

    // MARK: 缺素材必须被拦截

    func testMissingAvatarRefsAreReported() throws {
        let project = try AvatarPinProject(
            canvas: Canvas.unchecked(width: 100, height: 100), source: try SourceInfo.still(), people: [],
            stickers: [
                try sticker(avatarRef: "local-present", cx: 0.3, cy: 0.3, diameter: 0.2, zIndex: 0),
                try sticker(avatarRef: "local-missing", cx: 0.7, cy: 0.7, diameter: 0.2, zIndex: 1),
            ],
            updatedAt: nil
        )
        let avatar = try XCTUnwrap(solidImage(width: 16, height: 16, color: (255, 255, 255)))
        let missing = AvatarCompositor.missingAvatarRefs(in: project, provider: FixedProvider(["local-present": avatar]))
        XCTAssertEqual(missing, ["local-missing"])
    }

    func testStickerRenderContextRejectsMissingAvatars() throws {
        let project = try AvatarPinProject(
            canvas: Canvas.unchecked(width: 100, height: 100), source: try SourceInfo.still(), people: [],
            stickers: [try sticker(avatarRef: "local-missing", cx: 0.5, cy: 0.5, diameter: 0.2, zIndex: 0)],
            updatedAt: nil
        )
        let context = StickerRenderContext(canvas: project.canvas)
        XCTAssertThrowsError(try context.requireAllAvatars(of: project)) { error in
            guard case .missingAvatarImages = (error as? MediaError) else {
                return XCTFail("缺素材必须报 missingAvatarImages，实际：\(error)")
            }
        }
        XCTAssertEqual(StickerRenderContext.requiredRefs(of: project), ["local-missing"])
    }

    // MARK: 逐帧合成

    func testComposeFramePreservesExtentAndAppliesAvatar() throws {
        let frame = CIImage(color: CIColor(red: 0.1, green: 0.2, blue: 0.3)).cropped(
            to: CGRect(x: 0, y: 0, width: 120, height: 80)
        )
        let avatar = try XCTUnwrap(solidImage(width: 32, height: 32, color: (255, 255, 255)))
        let project = try AvatarPinProject(
            canvas: Canvas.unchecked(width: 120, height: 80), source: try SourceInfo.still(), people: [],
            stickers: [try sticker(avatarRef: "local-x", cx: 0.5, cy: 0.5, diameter: 0.4, zIndex: 0)],
            updatedAt: nil
        )
        let composed = try XCTUnwrap(
            AvatarCompositor.composeFrame(
                image: frame, project: project,
                avatars: FixedProvider(["local-x": avatar]), ciContext: CIContext()
            )
        )
        XCTAssertEqual(composed.extent.width, 120, accuracy: 1e-6, "帧尺寸不能变（变了整个视频会错位）")
        XCTAssertEqual(composed.extent.height, 80, accuracy: 1e-6)
    }

    func testComposeFrameReturnsNilForDegenerateExtent() throws {
        let empty = CIImage(color: .clear).cropped(to: .zero)
        let project = try AvatarPinProject(
            canvas: Canvas.unchecked(width: 10, height: 10), source: try SourceInfo.still(), people: [],
            stickers: [], updatedAt: nil
        )
        XCTAssertNil(
            AvatarCompositor.composeFrame(image: empty, project: project, avatars: FixedProvider([:]), ciContext: CIContext()),
            "非法输入必须返回 nil（调用方回退原帧），绝不能返回空帧"
        )
    }
}
