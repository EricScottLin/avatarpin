import AVFoundation
import Foundation
import CoreGraphics
import ImageIO
import Photos
import UniformTypeIdentifiers

/// PhotoKit 相册访问：**只读用户明确选中的那一张**，绝不自行扫描全盘相册。
///
/// 权限策略（与 `android/.../MediaStoreWriter.kt` 的"只 INSERT 新行"一致）：
/// * 读取：用 PhotosPicker（`PHPickerViewController` / SwiftUI `PhotosPicker`），
///   **不需要**相册权限——用户选了什么就只能访问什么；
/// * 写入：需要 `NSPhotoLibraryAddUsageDescription`（"仅添加"权限），
///   即使用户拒绝"读取全部照片"也能保存新照片；
/// * 任何情况下都不请求"完整相册读取"权限，也不枚举用户的照片库。
///
/// **能力状态：`codeReady`，待真机验收。** 权限弹窗文案、受限模式（Limited Library）、
/// iCloud 未下载原片的行为都必须在真机 + 真实 Apple ID 下验证。
enum PhotoLibraryService {

    /// 权限状态（给 UI 展示，不给用户看原始枚举）。
    enum AccessState: Equatable {
        case addOnlyGranted
        case denied
        case restricted
        case notDetermined

        var canWrite: Bool { self == .addOnlyGranted }
    }

    /// 请求"仅添加"权限。只请求 add-only：本应用永远不需要读取用户整个相册。
    static func accessState() async -> AccessState {
        let status = PHPhotoLibrary.authorizationStatus(for: .addOnly)
        switch status {
        case .authorized, .limited:
            // `.limited` 只对读权限有意义，写权限下等价于已授权
            return .addOnlyGranted
        case .denied:
            return .denied
        case .restricted:
            return .restricted
        case .notDetermined:
            return .notDetermined
        @unknown default:
            return .notDetermined
        }
    }

    /// 请求 add-only 权限（会弹系统弹窗）。返回是否可写入。
    static func requestWriteAccess() async -> Bool {
        let current = await accessState()
        if current == .addOnlyGranted { return true }
        if current == .denied || current == .restricted { return false }
        return await withCheckedContinuation { continuation in
            PHPhotoLibrary.requestAuthorization(for: .addOnly) { newStatus in
                continuation.resume(returning: newStatus == .authorized || newStatus == .limited)
            }
        }
    }

    /// 从 PhotosPicker 拿到的 `PhotosPickerItem.itemIdentifier` 解析出 `PHAsset`。
    ///
    /// PhotosPicker 的 itemIdentifier 是**临时的**：它只在这一刻有效，不写入工程文件、
    /// 不写日志（见 docs/PRIVACY.md）。因此这个函数只用于"本次导入"，
    /// `PHAsset.localIdentifier` 也只在内存里存在，绝不落盘。
    static func asset(fromItemIdentifier identifier: String?) async -> PHAsset? {
        guard let identifier else { return nil }
        let result = PHAsset.fetchAssets(withLocalIdentifiers: [identifier], options: nil)
        return result.firstObject
    }

    /// 读取素材的结构信息（是否实况照片、时长、是否有声音、封面时间）。
    ///
    /// 这里**只读结构元数据**：不读 EXIF 里的 GPS（`PHAsset.location` 一次都不碰），
    /// 也不读取用户名等信息。
    static func probe(asset: PHAsset) async throws -> SourceProbe {
        let isLivePhoto = asset.mediaSubtypes.contains(.photoLive)
        guard isLivePhoto else {
            return SourceProbe(
                source: try .still(),
                videoURL: nil,
                pairedVideoResource: nil
            )
        }
        // 实况照片的"视频"是配对资源（pairedVideo），不是独立 PHAsset。
        let resources = PHAssetResource.assetResources(for: asset)
        // P0 清单第 1 条：不要写死 `source.heic` / `originalFilename`，用真实资源类型判断。
        // 预览资源可能被系统"以当前编辑版"替换，导出必须用 `.photo` + `.pairedVideo` 这一对
        // （`.fullSizePhoto` 是原始版，可能与用户当前看到的封面不一致）。
        let photoResource = resources.first { $0.type == .photo } ?? resources.first { $0.type == .fullSizePhoto }
        let videoResource = resources.first { $0.type == .pairedVideo }
        guard photoResource != nil, let videoResource else {
            // 被系统标记为 live 但没有配对视频（iCloud 未下载、或资源损坏）
            return SourceProbe(source: try .still(), videoURL: nil, pairedVideoResource: nil)
        }
        // 时长用 `PHAsset.duration`：PhotoKit 已经解析过配对视频，不需要为了探测元数据
        // 先写一份临时文件（写文件、读 AVAsset 都更慢，而且临时文件本身就是隐私面）。
        let durationMs = Int64((asset.duration * 1000).rounded())
        // 实况照片通常带有声音，但"通常"不能写进契约：是否有音轨由导出阶段
        // 读出配对视频后用 `AVAsset` 确认（`LivePhotoExporter` 会回填真实值）。
        let hasAudio = false
        let source = try SourceInfo.appleLivePhoto(
            durationMs: min(max(durationMs, 0), Int64(ProjectSchema.Bounds.durationMsMax)),
            coverTimestampMs: 0, // 实况照片的封面就是第 0 帧（系统也会用 `photoTime` 校正）
            hasAudio: hasAudio
        )
        return SourceProbe(source: source, videoURL: nil, pairedVideoResource: videoResource)
    }

    /// 把配对视频导出到临时文件，返回 URL（调用方负责删除）。
    ///
    /// 用 `PHAssetResourceManager.writeData(for:toFile:)` 而不是 `requestAVAsset(forVideo:)`：
    /// 前者按**字节原样**复制配对视频（不转码、不改容器），正是"保留原声、不重新编码"所需要的。
    static func exportPairedVideo(resource: PHAssetResource, to directory: URL) async throws -> URL {
        let url = directory.appendingPathComponent("paired-video-\(UUID().uuidString).mov")
        let options = PHAssetResourceRequestOptions()
        options.isNetworkAccessAllowed = false // 需要下载时交给 UI 显式征得同意后再走另一条路径
        return try await withCheckedThrowingContinuation { continuation in
            PHAssetResourceManager.default().writeData(for: resource, toFile: url, options: options) { error in
                if let error {
                    continuation.resume(throwing: MediaError.livePhotoExportFailed(reason: error.localizedDescription))
                } else {
                    continuation.resume(returning: url)
                }
            }
        }
    }

    /// 把主图（已合成头像的 JPEG）写成临时文件，供 `PHLivePhotoEditingContext` 读取。
    static func writeTemporaryJPEG(_ data: Data, in directory: URL) throws -> URL {
        let url = directory.appendingPathComponent("composed-\(UUID().uuidString).jpg")
        do {
            try data.write(to: url, options: .atomic)
        } catch {
            throw MediaError.stillExportFailed(reason: "无法写入临时文件")
        }
        return url
    }

    /// 静态照片保存：**新建资源，绝不覆盖原图**。
    ///
    /// `.duplicate`：明确告诉相册这是新资源；不设置 `contentEditingOutput`，
    /// 因此原资产的字节与元数据完全不变（`docs/ACCEPTANCE.md` D7）。
    /// 把一张图片编码成 JPEG 临时文件（实况照片的封面必须是文件 URL，不能传内存数据）。
    ///
    /// 不写任何元数据：导出结果的 EXIF/GPS 不该继承原图（原图的位置信息尤其不能带出去）。
    static func writeTemporaryJPEG(image: CGImage, quality: Double = 0.95, suffix: String = "cover") throws -> URL {
        let url = temporaryURL(suffix: suffix)
        guard let destination = CGImageDestinationCreateWithURL(
            url as CFURL, UTType.jpeg.identifier as CFString, 1, nil
        ) else {
            throw MediaError.stillExportFailed(reason: "无法创建 JPEG 输出")
        }
        CGImageDestinationAddImage(destination, image, [kCGImageDestinationLossyCompressionQuality: quality] as CFDictionary)
        guard CGImageDestinationFinalize(destination) else {
            throw MediaError.stillExportFailed(reason: "JPEG 编码失败")
        }
        return url
    }

    static func saveStill(jpegData: Data, adjustmentData: Data?) async throws {
        guard await requestWriteAccess() else { throw MediaError.permissionDenied }
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            PHPhotoLibrary.shared().performChanges {
                let request = PHAssetCreationRequest.forAsset()
                request.addResource(with: .photo, data: jpegData, options: photoResourceOptions())
                if let adjustmentData {
                    // 工程文件随导出一起保存，便于"再次打开继续编辑"（带版本号的 AvatarPinProject.json）
                    request.addResource(with: .adjustmentData, data: adjustmentData, options: nil)
                }
            } completionHandler: { success, error in
                if success {
                    continuation.resume()
                } else {
                    continuation.resume(throwing: MediaError.libraryWriteFailed(reason: error?.localizedDescription ?? "未知错误"))
                }
            }
        }
    }

    /// 资源选项：只要"新建"，不请求替换/删除权限。
    private static func photoResourceOptions() -> PHAssetResourceCreationOptions {
        let options = PHAssetResourceCreationOptions()
        options.shouldMoveFile = false
        return options
    }

    /// 临时文件名：只用随机 UUID，绝不用素材原文件名（原文件名可能包含人名/地点）。
    static func temporaryURL(suffix: String) -> URL {
        FileManager.default.temporaryDirectory.appendingPathComponent("AvatarPin-\(UUID().uuidString).\(suffix)")
    }
}

/// 一次导入探测的结果。
struct SourceProbe {
    let source: SourceInfo
    /// 已抽出到本地的配对视频（实况照片才有；调用方负责删除）。
    let videoURL: URL?
    /// 配对视频资源（尚未写出时保留资源本身，供导出阶段按需写出）。
    let pairedVideoResource: PHAssetResource?

    var isLivePhoto: Bool { source.kind == .livePhoto && pairedVideoResource != nil }
}
