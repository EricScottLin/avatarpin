import AVFoundation
import CoreGraphics
import CoreImage
import Foundation
import Photos
import PHLivePhoto
import UIKit

/// Live Photo 导出（**真机核心能力，`codeReady`，待真机验收**）。
///
/// 流程（"复制后重封装"的 Apple 原生等价物，不手写容器格式）：
/// 1. 用户选中的 `PHAsset` 必须是实况照片（`mediaSubtypes.contains(.photoLive)`）；
/// 2. 取配对视频（`.pairedVideo`）原样写成临时文件——**不转码、不重编码**，声音因此逐字节保留；
/// 3. 把合成好头像的封面图写成临时 JPEG（与预览使用同一份 `OverlayRenderer` 输出）；
/// 4. `PHLivePhotoEditingContext`：`frameProcessor` 在**每一帧**上叠加同一套归一化几何
///    （轨迹按 `FaceTrackEvaluator` 插值），`saveLivePhoto(to:options:)` 生成新的实况照片；
/// 5. 用 `PHAssetCreationRequest` **新建**资源写入相册；原资产从不设置 `contentEditingOutput`，
///    因此原图字节与元数据完全不变。
///
/// 必须真机验收的点（`docs/ACCEPTANCE.md` D 类）：
/// * 导出的新资源在相册里确实显示为 `.photoLive`；
/// * 长按能播放、**有原始声音**、音画同步；
/// * 封面帧头像位置与编辑器预览一致（偏差 ≤ 画布宽 1%）；
/// * 播放过程中头像覆盖的是**对应的人**（不跨人）；
/// * 取消/失败后相册与临时目录都没有残留。
///
/// 任何一条不通过，`contracts/export-capabilities.json` 里 iOS 的
/// `apple-live-photo-new-asset` 都不允许从 `codeReady` 改成 `verified`。
enum LivePhotoExporter {

    /// 导出结果（用于 UI 提示与真机报告）。
    struct Result {
        /// 实际写出并保存的封面图尺寸（应等于 `project.canvas`）。
        let canvasWidth: Int
        let canvasHeight: Int
        /// 配对视频时长。
        let durationMs: Int64?
        /// 配对视频是否真的带音轨（由 AVAsset 读出，不猜）。
        let hasAudio: Bool
        /// 实际发生的降级说明（空表示无损）。必须原样展示给用户，**禁止静默降级**。
        let degradations: [String]

        var isLossless: Bool { degradations.isEmpty }
    }

    /// 导出所需的输入（由 `EditorSession` 准备）。
    struct Request {
        let pairedVideoURL: URL
        let project: AvatarPinProject
        /// 已合成头像的封面 CGImage（尺寸必须与 `project.canvas` 一致）。
        let composedCover: CGImage
        let avatars: AvatarCompositor.AvatarImageProviding
        /// 工作目录（调用方创建并负责清理）。
        let workDirectory: URL
    }

    /// 导出并保存到相册。
    ///
    /// - Parameter durationMs: 源素材登记的时长；nil 时以配对视频实际时长为准。
    /// - Parameter progress: 0…1，供 UI 显示"正在合成每一帧"。
    static func export(
        _ request: Request,
        durationMs: Int64? = nil,
        saveToLibrary: Bool = true,
        progress: ((Double) -> Void)? = nil
    ) async throws -> Result {
        // 0) 前置检查：缺头像素材时直接失败。绝不能把"灰色占位圆"写进成品。
        try request.project.validateForWrite()
        let missing = AvatarCompositor.missingAvatarRefs(in: request.project, provider: request.avatars)
        guard missing.isEmpty else { throw MediaError.missingAvatarImages(refs: missing) }
        guard request.project.hasAnythingToDraw else { throw MediaError.notEnoughContent }

        // 1) 读配对视频的真实音轨信息（不猜）
        let videoAsset = AVURLAsset(url: request.pairedVideoURL)
        let audioTracks = (try? await videoAsset.loadTracks(withMediaType: .audio)) ?? []
        let hasAudio = !audioTracks.isEmpty
        let assetDuration = (try? await videoAsset.load(.duration)) ?? .zero
        let assetDurationMs = Int64((assetDuration.seconds * 1000).rounded())
        let videoDurationMs = durationMs ?? assetDurationMs
        let totalSeconds = max(assetDuration.seconds, 0.001)

        // 2) 封面写成临时 JPEG 文件（`PHLivePhotoEditingContext` 只接受文件 URL）
        let coverURL = try PhotoLibraryService.writeTemporaryJPEG(
            image: request.composedCover, in: request.workDirectory
        )
        defer { try? FileManager.default.removeItem(at: coverURL) }

        guard let editingContext = PHLivePhotoEditingContext(photoURL: coverURL, videoURL: request.pairedVideoURL) else {
            throw MediaError.livePhotoExportFailed(reason: "无法创建编辑上下文（源素材可能已损坏或不在本机）")
        }

        // 逐帧合成需要 CIContext：创建一次复用，别在每帧里 new（那是 60fps 下的性能灾难）
        let ciContext = CIContext(options: [.cacheIntermediates: false])
        let avatarCache = AvatarImageCache(provider: request.avatars)

        // 3) 逐帧合成：
        //    - `frame.image` 是 CIImage，坐标系左下原点；几何是左上原点，转换集中在
        //      `AvatarCompositor.composeFrame` 一处完成；
        //    - 每一帧都按时间取轨迹插值（`EditorCore.atTimestamp`），保证"播放到哪一帧，
        //      头像就在那个人脸上"，而不是全程用封面位置；
        //    - 任何一步失败都返回 `frame.image`（原帧），绝不返回空帧——空帧会让整段视频黑屏。
        editingContext.frameProcessor = { frame, timestamp, cancel in
            if cancel.pointee { return nil }
            let timeMs = Int64((timestamp.seconds * 1000).rounded())
            let frameProject = EditorCore.atTimestamp(request.project, timeMs: timeMs)
            let composed = AvatarCompositor.composeFrame(
                image: frame.image,
                project: frameProject,
                avatars: avatarCache,
                ciContext: ciContext
            )
            progress?(max(0, min(1, timestamp.seconds / totalSeconds)))
            return composed ?? frame.image
        }

        // 4) 保存为新的实况照片（iOS 17 API）。**不修改原始资源**。
        let outputURL = request.workDirectory.appendingPathComponent("live-\(UUID().uuidString).livephoto")
        defer { try? FileManager.default.removeItem(at: outputURL) }

        // 不传任何"替换关键帧/静音"选项：本版本要求"原声保留、封面即合成图"，
        // 任何需要额外选项的能力都留到真机验收后再逐个打开。
        let options: PHLivePhotoEditingOption? = nil
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            // completion 在内部队列回调，因此用 continuation 桥接到 async
            editingContext.saveLivePhoto(to: outputURL, options: options) { success, error in
                if success {
                    continuation.resume()
                } else {
                    let reason = error?.localizedDescription ?? "未知错误"
                    continuation.resume(throwing: MediaError.livePhotoExportFailed(reason: reason))
                }
            }
        }
        progress?(0.98)

        // 5) 写入相册作为**新资源**
        if saveToLibrary {
            guard await PhotoLibraryService.requestWriteAccess() else { throw MediaError.permissionDenied }
            try await saveLivePhotoResource(at: outputURL)
        }
        progress?(1)

        var degradations: [String] = []
        if !hasAudio {
            // 没有音轨不是"我们造成的降级"，但必须如实告诉用户（这是源素材本身的情况）
            degradations.append("源实况照片没有音轨")
        }
        return Result(
            canvasWidth: request.project.canvas.width,
            canvasHeight: request.project.canvas.height,
            durationMs: videoDurationMs,
            hasAudio: hasAudio,
            degradations: degradations
        )
    }

    /// 把 `.livephoto` 包（一个目录，内含封面图 + .mov）作为新资源写入相册。
    ///
    /// `PHAssetCreationRequest.addResource(with:fileURL:options:)` 接受实况照片**包路径**：
    /// PhotoKit 会从包内结构同时取出封面与配对视频，一次性建成 `.photoLive` 资源。
    private static func saveLivePhotoResource(at url: URL) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            PHPhotoLibrary.shared().performChanges {
                let creationRequest = PHAssetCreationRequest.forAsset()
                let options = PHAssetResourceCreationOptions()
                // 不移动文件：临时目录的清理由调用方的 defer 负责
                options.shouldMoveFile = false
                creationRequest.addResource(with: .photo, fileURL: url, options: options)
            } completionHandler: { success, error in
                if success {
                    continuation.resume()
                } else {
                    continuation.resume(
                        throwing: MediaError.libraryWriteFailed(
                            reason: error?.localizedDescription ?? "系统未能识别导出的实况照片"
                        )
                    )
                }
            }
        }
    }
}

/// 静态照片导出：合成全分辨率主图 → JPEG → **新建**相册资源（可选附带工程 JSON）。
///
/// **能力状态：`codeReady`，待真机验收**（相册可见性、色彩是否偏移、HEIC 源转 JPEG 后的兼容性）。
/// 这部分不依赖 Live Photo，真机上应先跑通它，再跑实况导出。
enum StillPhotoExporter {

    struct Result {
        let canvasWidth: Int
        let canvasHeight: Int
        let jpegBytes: Int
    }

    /// 生成 JPEG 数据（不写相册；方便单测与"先预览再保存"）。
    static func makeJPEG(
        project: AvatarPinProject,
        source: CGImage,
        avatars: AvatarCompositor.AvatarImageProviding
    ) throws -> Data {
        let missing = AvatarCompositor.missingAvatarRefs(in: project, provider: avatars)
        guard missing.isEmpty else { throw MediaError.missingAvatarImages(refs: missing) }
        guard project.hasAnythingToDraw else { throw MediaError.notEnoughContent }
        guard let rendered = OverlayRenderer.exportFrame(source: source, project: project, avatars: avatars) else {
            throw MediaError.stillExportFailed(reason: "合成失败（画布尺寸与素材不一致）")
        }
        guard let data = OverlayRenderer.jpegData(rendered) else {
            throw MediaError.stillExportFailed(reason: "JPEG 编码失败")
        }
        return data
    }

    /// 导出并保存到相册（新资源，含工程 JSON 作为 adjustmentData）。
    @discardableResult
    static func export(
        project: AvatarPinProject,
        source: CGImage,
        avatars: AvatarCompositor.AvatarImageProviding,
        saveToLibrary: Bool = true
    ) async throws -> Result {
        let data = try makeJPEG(project: project, source: source, avatars: avatars)
        if saveToLibrary {
            // adjustmentData 是"可再编辑"的载体：PhotoKit 会把它与照片一起存下。
            // 里面是**归一化工程 JSON**，不含路径/相册标识/人脸特征（见 ProjectSchema.forbiddenKeys）。
            let adjustment = try? project.prettyPrintedData()
            try await PhotoLibraryService.saveStill(jpegData: data, adjustmentData: adjustment)
        }
        return Result(canvasWidth: project.canvas.width, canvasHeight: project.canvas.height, jpegBytes: data.count)
    }
}
