import CoreGraphics
import CoreImage
import Foundation

/// 头像圆合成器（**纯几何 + CoreGraphics**，不依赖 PhotoKit）。
///
/// 为什么自己画而不是直接 `UIImage` 叠加：导出时必须能精确控制"只改圆内像素"，
/// 并且要与 Web (`web/src/render.mjs`) / Android (`AvatarCompositor.kt`) 的合成规则一致
/// （同一份工程文件，三端出同一张图）。规则：
///
/// * 只有圆（含描边环，可旋转）覆盖的像素会被改写，**圆外一个像素都不动**（非破坏性）；
/// * 圆内按"内容反向旋转"的正方形区域采样头像图，居中裁剪成圆形；
/// * 描边宽度以**画布宽度**为基准（与直径同口径），缩放时描边比例不变；
/// * 顺序：先人物（`displayOrder` 小的在下），再手工贴纸（按 `zIndex`），统一从小到大绘制。
///
/// 本类刻意不处理"从相册读图"：输入是已经解码好的 `CGImage`，因此可以在 XCTest 里
/// 用内存位图逐像素断言（不需要相册权限，也不需要真机）。
enum AvatarCompositor {

    /// 一层待绘制的头像。
    struct Layer: Equatable {
        var circle: AvatarGeometry.AvatarCircle
        var avatarRef: String
        var style: StickerStyle?
        var zIndex: Int
    }

    /// 头像图缓存协议：渲染一次导出可能要用到几十个头像，反复解码既慢又费内存。
    ///
    /// 用协议而不是具体类型，是为了让失败路径可测：单元测试可以注入"故意缺图"的缓存，
    /// 验证导出前检查真的会拦截（缺图时绝不能画出灰色占位圆）。
    protocol AvatarImageProviding {
        func image(for ref: String) -> CGImage?
    }

    /// 简单的字典缓存实现（UI 预览与导出共用同一份素材）。
    final class AvatarImageCache: AvatarImageProviding {
        private var storage: [String: CGImage] = [:]
        private let lock = NSLock()
        /// 下一级来源（例如已预热的 `AvatarStoreSyncCache`）：本类没命中时回退查询。
        private let fallback: (any AvatarImageProviding)?
        /// 已验证过"确实没有"的引用，避免逐帧重复查询上层来源。
        private var knownMissing: Set<String> = []

        init(provider: (any AvatarImageProviding)? = nil) {
            self.fallback = provider
        }

        /// 把预热好的素材一次性搬进本地缓存（导出前调用，之后渲染线程全走本地字典）。
        func adopt(from provider: any AvatarImageProviding, refs: [String]) {
            for ref in refs {
                if let image = provider.image(for: ref) {
                    store(image, for: ref)
                }
            }
        }

        /// 预校验：返回缺失的引用列表（导出前必须为空）。
        func missing(refs: [String]) -> [String] {
            refs.filter { image(for: $0) == nil }
        }

        func image(for ref: String) -> CGImage? {
            lock.lock()
            if let cached = storage[ref] {
                lock.unlock()
                return cached
            }
            let isKnownMissing = knownMissing.contains(ref)
            lock.unlock()
            guard !isKnownMissing, let fallback, let image = fallback.image(for: ref) else { return nil }
            store(image, for: ref)
            return image
        }

        func store(_ image: CGImage, for ref: String) {
            lock.lock()
            storage[ref] = image
            lock.unlock()
        }

        func remove(_ ref: String) {
            lock.lock()
            storage.removeValue(forKey: ref)
            knownMissing.insert(ref)
            lock.unlock()
        }

        var allRefs: [String] {
            lock.lock()
            defer { lock.unlock() }
            return storage.keys.sorted()
        }
    }

    /// 图层顺序：人物按 `displayOrder`（越大越上）→ 手工贴纸按 `zIndex`（同值保持数组顺序）。
    ///
    /// 人物层的 zIndex 用一个远小于贴纸 zIndex 下界的偏移，保证"手工贴纸永远在人物头像之上"，
    /// 同时人物之间仍能按 displayOrder 稳定排序。
    static func layers(of project: AvatarPinProject) -> [Layer] {
        var layers: [Layer] = []
        for person in project.people where AvatarGeometry.draws(person) {
            guard let avatarRef = person.avatarRef else { continue }
            layers.append(
                Layer(
                    circle: AvatarGeometry.avatarForPerson(person),
                    avatarRef: avatarRef,
                    style: person.style,
                    zIndex: personLayerBase + person.displayOrder
                )
            )
        }
        for sticker in project.stickers {
            layers.append(
                Layer(
                    circle: AvatarGeometry.AvatarCircle(
                        centerX: sticker.centerX, centerY: sticker.centerY,
                        diameter: sticker.diameterByCanvasWidth, rotationDeg: sticker.rotationDeg
                    ),
                    avatarRef: sticker.avatarRef,
                    style: sticker.style,
                    zIndex: sticker.zIndex
                )
            )
        }
        return InteractionGeometry.sortedByZ(layers, zIndex: { $0.zIndex })
    }

    /// 人物层的 zIndex 基准：低于 schema 里 `zIndex` 的下限（-1024），保证不会和手工贴纸抢层级。
    static let personLayerBase = -1_000_000

    /// 缺失头像图的引用（导出前必须为空，否则成品里会出现"没画出来的头像"）。
    static func missingAvatarRefs(in project: AvatarPinProject, provider: AvatarImageProviding) -> [String] {
        var missing: [String] = []
        for layer in layers(of: project) where provider.image(for: layer.avatarRef) == nil && !missing.contains(layer.avatarRef) {
            missing.append(layer.avatarRef)
        }
        return missing
    }

    /// 把头像圆画到上下文里。
    ///
    /// 坐标约定：调用方已经把上下文设为"画布像素坐标系、原点左上、y 向下"
    /// （`CGContext` 原生是 y 向上，转换在 `OverlayRenderer` 里做，这里只管算位置）。
    static func draw(
        _ circle: AvatarGeometry.AvatarCircle,
        avatar: CGImage?,
        style: StickerStyle?,
        canvasWidth: Int,
        canvasHeight: Int,
        in context: CGContext
    ) {
        let pixels = AvatarGeometry.toPixels(circle, canvasWidth: canvasWidth, canvasHeight: canvasHeight)
        let radius = pixels.radiusPx
        let borderWidth = max(0, (style?.borderWidth ?? 0) * Double(canvasWidth))
        let outerRadius = radius + borderWidth
        guard outerRadius > 0 else { return }
        let center = CGPoint(x: pixels.centerXPx, y: pixels.centerYPx)

        context.saveGState()
        defer { context.restoreGState() }

        // 1) 描边环：白色细边让头像在深色背景上也有清晰边界，属于设计稿的一部分，必须进导出结果
        if borderWidth > 0 {
            let rgb = style?.rgbComponents ?? (1, 1, 1)
            context.setFillColor(red: rgb.r, green: rgb.g, blue: rgb.b, alpha: 1)
            context.fillEllipse(in: CGRect(
                x: center.x - outerRadius, y: center.y - outerRadius,
                width: outerRadius * 2, height: outerRadius * 2
            ))
        }

        // 2) 圆内裁切 + 反向旋转（让头像内容保持"相对屏幕正立"的观感）
        context.addEllipse(in: CGRect(x: center.x - radius, y: center.y - radius, width: radius * 2, height: radius * 2))
        context.clip()
        context.translateBy(x: center.x, y: center.y)
        if circle.rotationDeg != 0 {
            context.rotate(by: -circle.rotationDeg * .pi / 180)
        }
        let avatarSide = radius * 2
        let avatarRect = CGRect(x: -radius, y: -radius, width: avatarSide, height: avatarSide)

        if let avatar {
            // 居中裁剪成方形：头像素材本身是方形（AvatarStore 保证），
            // 但外部传入的图可能不是正方形——宁可裁掉边缘，也不要拉变形。
            let side = min(avatar.width, avatar.height)
            let cropRect = CGRect(
                x: Double(avatar.width - side) / 2, y: Double(avatar.height - side) / 2,
                width: Double(side), height: Double(side)
            )
            let source = avatar.cropping(to: cropRect) ?? avatar
            context.interpolationQuality = .high
            // 注意：`style.shape == .original` 在这里同样按圆形绘制。契约允许 `original`
            // 表示"保留头像原图矩形"，但 MVP 只实现圆形；保留枚举是为了读写同一份文件不丢字段。
            // 若将来实现矩形覆盖，只需在这里分支——几何（圆心/直径）已经三端统一，不会影响契约。
            context.draw(source, in: avatarRect)
        } else {
            // 占位灰：**只允许出现在预览里**。导出前 `missingAvatarRefs` 必须为空。
            context.setFillColor(CGColor(gray: 0.78, alpha: 1))
            context.fill(avatarRect)
        }
    }

    /// 渲染整帧：**复制**源图再合成（绝不原地修改源图）。
    ///
    /// `source` 是已应用方向的全分辨率封面图；返回同尺寸的合成结果。
    /// 这是静态照片导出与 Live Photo 封面帧共用的唯一入口。
    static func renderFrame(
        source: CGImage,
        project: AvatarPinProject,
        provider: AvatarImageProviding
    ) -> CGImage? {
        let width = source.width
        let height = source.height
        let colorSpace = source.colorSpace ?? CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        guard let context = CGContext(
            data: nil, width: width, height: height,
            bitsPerComponent: 8, bytesPerRow: 0,
            space: colorSpace,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { return nil }

        // 原图为 Y 向上（CGImage 坐标）；先翻到"左上原点、y 向下"的绘制坐标系，
        // 这样所有归一化几何（左上原点）可以原样使用，不需要到处写 1 - y。
        context.translateBy(x: 0, y: CGFloat(height))
        context.scaleBy(x: 1, y: -1)
        context.draw(source, in: CGRect(x: 0, y: 0, width: width, height: height))

        for layer in layers(of: project) {
            draw(
                layer.circle,
                avatar: provider.image(for: layer.avatarRef),
                style: layer.style,
                canvasWidth: width,
                canvasHeight: height,
                in: context
            )
        }
        return context.makeImage()
    }
}

extension AvatarCompositor {
    /// 在实况照片的**单帧** `CIImage` 上叠加头像（封面帧与中间帧共用）。
    ///
    /// 为什么不用 `CIFilter` 链：CIFilter 版本需要在每帧重算"归一化 → 像素 + 翻转 y"，
    /// 一旦某处漏写就是"贴歪"，而这在真机上才看得出来。这里统一转成"左上原点"的
    /// CGContext 画一遍，与静态导出走同一段绘制代码（`renderFrame` 与 `draw` 的规则同源）。
    ///
    /// 坐标系：`CIImage` 原点左下、y 向上；工程几何原点左上、y 向下 →
    /// 先 `translate/scale` 翻成左上原点，画完 `makeImage()` 得到的 CGImage 再交回
    /// `CIImage(cgImage:)`（CI 会按自己的约定摆放），因此**调用方不需要再做翻转**。
    ///
    /// - Returns: 合成后的 CIImage；尺寸/输入非法时返回 nil，调用方应回退到原帧
    ///   （返回空帧会让整段视频黑屏，比贴错严重得多）。
    static func composeFrame(
        image: CIImage,
        project: AvatarPinProject,
        avatars: any AvatarImageProviding,
        ciContext: CIContext
    ) -> CIImage? {
        let extent = image.extent
        guard extent.width >= 1, extent.height >= 1, extent.width.isFinite, extent.height.isFinite else {
            return nil
        }
        let width = Int(extent.width.rounded())
        let height = Int(extent.height.rounded())
        let colorSpace = image.colorSpace ?? CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        // 视频帧可能是 10-bit/HLG：先转成 8-bit sRGB 再画。这是**有损**的，
        // 但只在 M2 级"HDR 无法无损保留"的场景发生，且契约已声明该能力不支持（degradeRules）。
        guard let context = CGContext(
            data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
            space: colorSpace, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { return nil }

        // 1) 把当前帧渲染成位图（按 extent 归一化到原点 0,0，防止非零 origin 造成整体偏移）
        let normalized = image.transformed(by: CGAffineTransform(translationX: -extent.origin.x, y: -extent.origin.y))
        guard let frameImage = ciContext.createCGImage(normalized, from: CGRect(x: 0, y: 0, width: width, height: height)) else {
            return nil
        }

        // 2) 翻成左上原点后绘制底图 + 头像（与静态导出同规则）
        context.translateBy(x: 0, y: CGFloat(height))
        context.scaleBy(x: 1, y: -1)
        context.draw(frameImage, in: CGRect(x: 0, y: 0, width: width, height: height))

        for layer in layers(of: project) {
            draw(
                layer.circle,
                avatar: avatars.image(for: layer.avatarRef),
                style: layer.style,
                canvasWidth: width,
                canvasHeight: height,
                in: context
            )
        }
        guard let composed = context.makeImage() else { return nil }
        return CIImage(cgImage: composed)
    }
}

/// 头像素材几何：把"头像照片"的某个区域裁成正方形头像。
///
/// 与 Android `AvatarStore.cropAvatar` 同一规则（外扩 25% 避免切掉头发和下巴），
/// 但这里只算**归一化矩形**，真正裁图交给 CoreGraphics（便于单测矩形本身）。
enum AvatarCropGeometry {
    /// 人脸框贴太紧会切掉头发和下巴，默认外扩 25%。
    static let defaultPaddingRatio = 0.25

    /// 计算头像源图里的裁剪矩形（归一化到源图 0…1，原点左上）。
    ///
    /// - 以**脸宽**为基准取正方形边长（再乘外扩系数）；
    /// - 然后把矩形推回画面内：贴边的脸不会裁出黑边，但也不会因为"推回"而放过小截。
    /// - 返回的宽高相对源图宽高分别归一化（源图非正方形时，视觉上仍是正方形）。
    static func cropRect(face: FaceRect, paddingRatio: Double = AvatarCropGeometry.defaultPaddingRatio) -> CGRect {
        let side = min(1.0, max(0.001, face.width * (1 + paddingRatio)))
        let half = side / 2
        var originX = face.centerX - half
        var originY = face.centerY - half
        originX = min(max(0, originX), max(0, 1 - side))
        originY = min(max(0, originY), max(0, 1 - side))
        return CGRect(x: originX, y: originY, width: side, height: side)
    }
}
