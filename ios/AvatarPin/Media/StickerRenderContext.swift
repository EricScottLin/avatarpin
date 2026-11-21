import CoreGraphics
import Foundation

/// 渲染桥：把"预热好的头像素材"包装成导出可直接使用的同步提供者。
///
/// 为什么需要它：头像素材存在 `AvatarStore`（actor，异步）里，而三处渲染——
/// SwiftUI 预览、静态导出、实况照片逐帧回调——都要求**同步**取图（尤其
/// `PHLivePhotoEditingContext.frameProcessor` 是同步回调，里面不能 `await`）。
///
/// 约定：导出前把工程里用到的引用全部预热进本对象；之后渲染线程只读。
/// 缺图时**不返回占位图**：`requireAllAvatars` 会报缺失列表并让导出失败——
/// 把灰色占位圆写进用户相册是不可接受的缺陷。
final class StickerRenderContext: AvatarCompositor.AvatarImageProviding, @unchecked Sendable {
    let canvasWidth: Int
    let canvasHeight: Int
    private let cache: AvatarCompositor.AvatarImageCache
    private let source: (any AvatarCompositor.AvatarImageProviding)?

    init(canvas: Canvas, provider: (any AvatarCompositor.AvatarImageProviding)? = nil) {
        self.canvasWidth = canvas.width
        self.canvasHeight = canvas.height
        self.source = provider
        self.cache = AvatarCompositor.AvatarImageCache(provider: provider)
    }

    /// 预热：把这些引用对应的图搬进本地缓存（之后渲染不再回查上层来源）。
    func warm(refs: [String]) {
        guard let source else { return }
        cache.adopt(from: source, refs: refs)
    }

    /// 工程里所有会被画出来的图层引用（去重，保持稳定顺序便于测试）。
    static func requiredRefs(of project: AvatarPinProject) -> [String] {
        var seen = Set<String>()
        var result: [String] = []
        for layer in AvatarCompositor.layers(of: project) where !seen.contains(layer.avatarRef) {
            seen.insert(layer.avatarRef)
            result.append(layer.avatarRef)
        }
        return result
    }

    /// 缺失的引用列表（导出前必须为空）。
    func missingRefs(of project: AvatarPinProject) -> [String] {
        cache.missing(refs: StickerRenderContext.requiredRefs(of: project))
    }

    /// 缺图或有"无可绘制内容"时抛错（导出前的统一前置检查）。
    func requireAllAvatars(of project: AvatarPinProject) throws {
        let missing = missingRefs(of: project)
        guard missing.isEmpty else { throw MediaError.missingAvatarImages(refs: missing) }
    }

    func image(for ref: String) -> CGImage? {
        cache.image(for: ref)
    }
}
