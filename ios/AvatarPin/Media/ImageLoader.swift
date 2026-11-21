import AVFoundation
import CoreGraphics
import Foundation
import ImageIO
import Photos
import UIKit

/// 照片解码与"已应用方向"的位图加载。
///
/// 关键约束（蓝图 P0 清单第 6 条：渲染坐标在方向转换后仍正确）：
/// * 所有下游（Vision、归一化几何、导出）都只接受**已应用方向**的图；
/// * 方向应用必须用 `CGImageSourceCreateThumbnailAtIndex` + `kCGImageSourceCreateThumbnailWithTransform`，
///   它按 EXIF/HEIC 的方向元数据把像素真正转正，而不是"给 UIImage 挂个 orientation"；
/// * 后者（只挂 orientation）在"取 `cgImage`"时会丢掉方向，是 iOS 上最经典的"头像贴歪 90°"来源。
enum ImageLoader {

    /// 读取结果：方向已知、像素已转正。
    struct DecodedImage {
        let image: CGImage
        /// 原始像素尺寸（未应用方向），仅用于日志/诊断，不写入工程文件。
        let rawWidth: Int
        let rawHeight: Int
        /// 已应用方向后的画布尺寸（= `image.width × image.height`）。
        var canvas: Canvas { Canvas.unchecked(width: image.width, height: image.height) }
    }

    /// 从内存字节解码（相册资源先整体读入或流式读入后调用）。
    ///
    /// - Parameter maxPixelSize: 0 表示不缩放（导出用）；预览传 2048 之类即可。
    static func decode(data: Data, maxPixelSize: Int = 0) throws -> DecodedImage {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil) else {
            throw MediaError.decodeFailed(reason: "无法解析图片数据")
        }
        return try decode(source: source, maxPixelSize: maxPixelSize)
    }

    static func decode(url: URL, maxPixelSize: Int = 0) throws -> DecodedImage {
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil) else {
            throw MediaError.decodeFailed(reason: "无法打开图片文件")
        }
        return try decode(source: source, maxPixelSize: maxPixelSize)
    }

    static func decode(source: CGImageSource, maxPixelSize: Int = 0) throws -> DecodedImage {
        // 先读元数据拿原始尺寸（不触发解码）
        guard let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let pixelWidth = properties[kCGImagePropertyPixelWidth] as? Int,
              let pixelHeight = properties[kCGImagePropertyPixelHeight] as? Int,
              pixelWidth > 0, pixelHeight > 0 else {
            throw MediaError.decodeFailed(reason: "图片缺少尺寸信息")
        }
        var options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            // 这一项才是"真正把像素转正"，不是挂 orientation 标记
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
        ]
        if maxPixelSize > 0 {
            options[kCGImageSourceThumbnailMaxPixelSize] = maxPixelSize
        }
        guard let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else {
            throw MediaError.decodeFailed(reason: "无法生成图像")
        }
        return DecodedImage(image: image, rawWidth: pixelWidth, rawHeight: pixelHeight)
    }

    /// 从 `PHAsset` 的封面照片解码（不请求任何"原始版编辑"权限，不使用 `contentEditingOutput`）。
    ///
    /// 为什么用 `PHImageManager.requestImageDataAndOrientation`：
    /// * `requestImage` 默认可能返回 `PHImageManagerMaximumSize + opportunistic` 的"当前版本"，
    ///   尺寸不稳定；导出必须精确对应 `project.canvas`；
    /// * `requestImageDataAndOrientation` 给出的 `orientation` 配合 `kCGImageSourceCreateThumbnailWithTransform`
    ///   可以稳定得到"已转正的全分辨率"图。
    ///
    /// - Parameter networkAccessAllowed: 是否允许系统从 iCloud 下载原片。
    ///   这是 docs/PRIVACY.md 里唯一的网络例外（由 iOS 系统负责下载），必须在 UI 上明示。
    static func loadPhoto(
        asset: PHAsset,
        maxPixelSize: Int = 0,
        networkAccessAllowed: Bool = false
    ) async throws -> DecodedImage {
        let options = PHImageRequestOptions()
        options.isNetworkAccessAllowed = networkAccessAllowed
        options.deliveryMode = .highQualityFormat
        options.resizeMode = maxPixelSize > 0 ? .fast : .none
        options.version = .current

        return try await withCheckedThrowingContinuation { continuation in
            PHImageManager.default().requestImageDataAndOrientation(for: asset, options: options) { data, _, _, info in
                if let cancelled = info?[PHImageCancelledKey] as? Bool, cancelled {
                    continuation.resume(throwing: MediaError.cancelled)
                    return
                }
                if let error = info?[PHImageErrorKey] as? Error {
                    continuation.resume(throwing: MediaError.decodeFailed(reason: error.localizedDescription))
                    return
                }
                guard let data else {
                    continuation.resume(throwing: MediaError.decodeFailed(reason: "相册未返回图像数据"))
                    return
                }
                do {
                    continuation.resume(returning: try decode(data: data, maxPixelSize: maxPixelSize))
                } catch {
                    continuation.resume(throwing: error)
                }
            }
        }
    }
}

/// 媒体层错误。文案直接面向用户，因此都是中文、不包含文件名（隐私）。
enum MediaError: Error, CustomStringConvertible, Equatable {
    case decodeFailed(reason: String)
    case cancelled
    case permissionDenied
    case permissionLimited
    case assetUnavailable
    case notLivePhoto
    case livePhotoExportFailed(reason: String)
    case stillExportFailed(reason: String)
    case libraryWriteFailed(reason: String)
    case insufficientDiskSpace
    case missingAvatarImages(refs: [String])
    case notEnoughContent

    var description: String {
        switch self {
        case .decodeFailed(let reason): return "无法读取这张图片：\(reason)"
        case .cancelled: return "已取消"
        case .permissionDenied: return "没有相册访问权限，请到「设置」里允许访问照片"
        case .permissionLimited: return "当前只允许访问部分照片，可以重新选择"
        case .assetUnavailable: return "这张照片暂时不可用（可能只在 iCloud 上）"
        case .notLivePhoto: return "这不是实况照片，只能导出为普通照片"
        case .livePhotoExportFailed(let reason): return "实况照片导出失败：\(reason)"
        case .stillExportFailed(let reason): return "照片导出失败：\(reason)"
        case .libraryWriteFailed(let reason): return "保存到相册失败：\(reason)"
        case .insufficientDiskSpace: return "临时空间不足，无法开始导出"
        case .missingAvatarImages(let refs): return "有 \(refs.count) 个头像素材缺失，请重新选择"
        case .notEnoughContent: return "还没有贴任何头像：先给人物选头像再导出"
        }
    }

    /// 给日志用的稳定错误码（不含素材信息）。
    var logCode: String {
        switch self {
        case .decodeFailed: return "decode_failed"
        case .cancelled: return "cancelled"
        case .permissionDenied: return "permission_denied"
        case .permissionLimited: return "permission_limited"
        case .assetUnavailable: return "asset_unavailable"
        case .notLivePhoto: return "not_live_photo"
        case .livePhotoExportFailed: return "live_photo_export_failed"
        case .stillExportFailed: return "still_export_failed"
        case .libraryWriteFailed: return "library_write_failed"
        case .insufficientDiskSpace: return "disk_full"
        case .missingAvatarImages: return "missing_avatar_images"
        case .notEnoughContent: return "nothing_to_draw"
        }
    }
}
