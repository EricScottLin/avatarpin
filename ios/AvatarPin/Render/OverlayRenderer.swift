import CoreGraphics
import ImageIO
import UIKit

/// 预览与导出共用的"画布渲染"层。
///
/// 目的只有一个：**保证预览和导出用同一份几何、同一个合成函数**。
/// 蓝图里点名过的缺陷是"预览很好看、导出错位"，根因通常是预览用 SwiftUI 的 `offset`
/// 摆坐标、导出用另一套坐标换算。这里两者都调用 `AvatarCompositor.renderFrame`，
/// 区别只是像素尺寸（预览缩放、导出全分辨率）。
enum OverlayRenderer {

    /// 把 `CGImage` 转成 `UIImage`（SwiftUI 展示用）。
    ///
    /// 明确指定 `scale: 1`：这里的图已经是"像素级"的，若交给系统按屏幕 scale 再缩放，
    /// 预览里贴纸边缘会变糊，和导出结果对不上。
    static func uiImage(_ image: CGImage) -> UIImage {
        UIImage(cgImage: image, scale: 1, orientation: .up)
    }

    /// 生成预览底图：把源图缩到长边 `maxSide` 以内。
    ///
    /// 为什么必须缩：一张 12MP 照片直接塞进 SwiftUI 会把内存顶到几百 MB，
    /// 而编辑只需要看清人脸。预览底图与导出图共用同一个 `AvatarCompositor`，
    /// 只是尺寸不同——几何是归一化的，所以缩放不会造成位置偏差。
    static func previewBase(_ source: CGImage, maxSide: Int) -> CGImage? {
        let longest = max(source.width, source.height)
        guard longest > maxSide, maxSide > 0 else { return source }
        let scale = Double(maxSide) / Double(longest)
        let width = max(1, Int((Double(source.width) * scale).rounded()))
        let height = max(1, Int((Double(source.height) * scale).rounded()))
        let colorSpace = source.colorSpace ?? CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        guard let context = CGContext(
            data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
            space: colorSpace, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { return nil }
        context.interpolationQuality = .high
        context.draw(source, in: CGRect(x: 0, y: 0, width: width, height: height))
        return context.makeImage()
    }

    /// 渲染**预览帧**：底图 + 全部贴纸（与导出完全同一套 `AvatarCompositor`）。
    static func previewFrame(base: CGImage, project: AvatarPinProject, avatars: AvatarCompositor.AvatarImageProviding) -> CGImage? {
        AvatarCompositor.renderFrame(source: base, project: project, provider: avatars)
    }

    /// 渲染**导出的全分辨率主图**。
    ///
    /// 与预览唯一的区别是输入底图分辨率与 `project.canvas` 必须一致：
    /// 如果底图是"已应用方向"的全分辨率图，而 canvas 记录的是别的尺寸，
    /// 归一化几何仍能画对位置，但描边宽度（相对画布宽度）会与实际像素不符。
    /// 因此这里显式断言两者一致，避免"看起来没问题、边缘却粗了一倍"。
    static func exportFrame(source: CGImage, project: AvatarPinProject, avatars: AvatarCompositor.AvatarImageProviding) -> CGImage? {
        guard source.width == project.canvas.width, source.height == project.canvas.height else {
            return nil
        }
        return AvatarCompositor.renderFrame(source: source, project: project, provider: avatars)
    }

    /// 编码为 JPEG（静态照片导出用）。`quality` 取 0.95：肉眼已无差别，又明显小于无损。
    static func jpegData(_ image: CGImage, quality: Double = 0.95) -> Data? {
        let data = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(data, "public.jpeg" as CFString, 1, nil) else {
            return nil
        }
        let properties: [CFString: Any] = [
            kCGImageDestinationLossyCompressionQuality: quality,
            // 明确不写任何元数据：导出文件不含 GPS、设备型号等（见 docs/PRIVACY.md）
        ]
        CGImageDestinationAddImage(destination, image, properties as CFDictionary)
        guard CGImageDestinationFinalize(destination) else { return nil }
        return data as Data
    }
}
