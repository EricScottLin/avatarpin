import CoreGraphics
import Foundation
import Photos
import UIKit

/// 一次"编辑会话"的编排层：把平台能力（相册导入、Vision 检测、轨迹、导出）串成编辑器需要的步骤。
///
/// 分层理由（与 Android `EditorSession` 相同）：`EditorCore` 是纯状态机（可逐条单测），
/// 其余部分（SwiftUI UI / 导出 / 相册）只通过本类访问平台 API，因此 UI 里不会藏业务规则。
///
/// 这是整个 iOS 工程里唯一"必须真机才能验证"的部分集合：
/// * `open` 的相册读取与 Vision 检测：**codeReady，真机精度待验**；
/// * `exportLivePhoto`：**codeReady，必须真机验收**（相册是否识别 .photoLive、声音、同步）；
/// * `exportStill`：**codeReady**（相册可见性、色彩）；
/// 类中的注释逐条标明了这台机器无法验证的假设，README 里也有同样的清单。
final class EditorSession {

    /// 导入结果。
    struct Opened {
        let assetIdentifier: String?
        let canvas: Canvas
        let project: AvatarPinProject
        /// 已应用方向的全分辨率封面图（导出用；预览用 `previewBase`）。
        let fullResolutionImage: CGImage
        let previewImage: CGImage
        let tracks: [FaceTrack]
        /// 用户可读的警告（跟踪失败、没有人脸、原图含位置信息但不读取…）。
        let warnings: [String]
        let detectedFaceCount: Int
        let probe: SourceProbe
    }

    /// 预览底图长边上限：1440 足够看清人脸，又不至于把 12MP 大图整张塞进内存。
    static let previewMaxSide = 1440

    private let store: AvatarStore

    init(avatarStore: AvatarStore = AvatarStore()) {
        self.store = avatarStore
    }

    // MARK: 导入

    /// 打开一张（静态或实况）照片。
    ///
    /// - Parameter networkAccessAllowed: 是否允许系统从 iCloud 下载原片。这是唯一允许的
    ///   "网络"行为（由 iOS 系统完成），UI 必须显式提示用户。
    /// - Parameter progress: 进度文案回调（给 UI 显示"正在识别人脸 / 正在跟踪视频"）。
    func open(
        asset: PHAsset,
        networkAccessAllowed: Bool = false,
        progress: @escaping (String) -> Void = { _ in }
    ) async throws -> Opened {
        var warnings: [String] = []

        progress("读取照片…")
        let decoded = try await ImageLoader.loadPhoto(
            asset: asset,
            maxPixelSize: 0,
            networkAccessAllowed: networkAccessAllowed
        )
        let full = decoded.image
        let canvas = decoded.canvas

        progress("识别人脸…")
        let faces: [FaceRect]
        do {
            faces = try FaceDetector.detect(in: full)
        } catch {
            // 检测失败不致命：用户仍可手工添加贴纸或换一张照片
            faces = []
            warnings.append("人脸检测失败，可以手动添加贴纸或换一张照片")
        }
        var people = EditorCore.people(from: faces)

        var tracks: [FaceTrack] = []
        var probe = try await PhotoLibraryService.probe(asset: asset)
        if probe.isLivePhoto {
            progress("跟踪视频中的人脸…")
            do {
                let videoURL = try await exportPairedVideoIfPossible(probe: probe, networkAccessAllowed: networkAccessAllowed)
                defer { if let videoURL { try? FileManager.default.removeItem(at: videoURL) } }
                if let videoURL {
                    let sampling = try await MotionFaceSampler.sample(videoURL: videoURL)
                    tracks = FaceTrackBuilder.build(
                        frameSamples: sampling.frameSamples,
                        anchorTimestampMs: probe.source.coverTimestampMs ?? 0
                    )
                    warnings.append(contentsOf: sampling.warnings)
                    // 时长/音轨以配对视频为准回填（`PHAsset.duration` 有时是四舍五入后的值）
                    probe = SourceProbe(
                        source: try SourceInfo.appleLivePhoto(
                            durationMs: sampling.durationMs,
                            coverTimestampMs: probe.source.coverTimestampMs ?? 0,
                            hasAudio: probe.source.hasAudio
                        ),
                        videoURL: videoURL,
                        pairedVideoResource: probe.pairedVideoResource
                    )
                    people = attach(tracks: tracks, to: people, durationMs: sampling.durationMs)
                }
            } catch {
                // 跟踪失败不是致命错误：退化为"只贴封面帧"，并在 UI 上明说
                warnings.append("视频跟踪失败，将只处理封面画面")
                probe = SourceProbe(
                    source: try SourceInfo.appleLivePhoto(
                        durationMs: probe.source.durationMs, coverTimestampMs: probe.source.coverTimestampMs,
                        hasAudio: probe.source.hasAudio
                    ),
                    videoURL: nil,
                    pairedVideoResource: probe.pairedVideoResource
                )
            }
        }

        if faces.isEmpty {
            warnings.append("没有检测到人脸：可以换一张照片，或稍后手动添加贴纸")
        }
        let project = try EditorCore.makeProject(
            canvas: canvas,
            source: probe.source,
            people: people,
            updatedAt: AvatarPinProject.nowTimestamp()
        )
        let preview = OverlayRenderer.previewBase(full, maxSide: EditorSession.previewMaxSide) ?? full
        return Opened(
            assetIdentifier: asset.localIdentifier,
            canvas: canvas,
            project: project,
            fullResolutionImage: full,
            previewImage: preview,
            tracks: tracks,
            warnings: warnings,
            detectedFaceCount: faces.count,
            probe: probe
        )
    }

    /// 从"盘上字节"打开（照片库外的来源，例如测试夹具、拖入的文件）。
    /// 与 `open(asset:)` 共用后续所有逻辑，便于在没有相册权限时也能跑通编辑链路。
    func open(imageData: Data, source: SourceInfo) async throws -> Opened {
        let decoded = try ImageLoader.decode(data: imageData, maxPixelSize: 0)
        let faces = (try? FaceDetector.detect(in: decoded.image)) ?? []
        let people = EditorCore.people(from: faces)
        let project = try EditorCore.makeProject(
            canvas: decoded.canvas,
            source: source,
            people: people,
            updatedAt: AvatarPinProject.nowTimestamp()
        )
        let preview = OverlayRenderer.previewBase(decoded.image, maxSide: EditorSession.previewMaxSide) ?? decoded.image
        return Opened(
            assetIdentifier: nil,
            canvas: decoded.canvas,
            project: project,
            fullResolutionImage: decoded.image,
            previewImage: preview,
            tracks: [],
            warnings: faces.isEmpty ? ["没有检测到人脸"] : [],
            detectedFaceCount: faces.count,
            probe: SourceProbe(source: source, videoURL: nil, pairedVideoResource: nil)
        )
    }

    private func exportPairedVideoIfPossible(probe: SourceProbe, networkAccessAllowed: Bool) async throws -> URL? {
        guard let resource = probe.pairedVideoResource else { return nil }
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("AvatarPin-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        // 注意：`PHAssetResourceRequestOptions.isNetworkAccessAllowed` 在服务层固定为 false，
        // 需要 iCloud 下载时由 `open(networkAccessAllowed:)` 的调用方决定是否重试，
        // 这里保持"不偷偷联网"。
        _ = networkAccessAllowed
        return try await PhotoLibraryService.exportPairedVideo(resource: resource, to: directory)
    }

    /// 把检测到的轨迹配对到人物槽位上：按"首个关键帧离封面脸最近"贪心绑定。
    ///
    /// 配对失败（轨迹比人多）的槽位标 `trackingUncertain`——**宁可提示，也不假装准确**。
    func attach(tracks: [FaceTrack], to people: [PersonSlot], durationMs: Int64) -> [PersonSlot] {
        guard !tracks.isEmpty else { return people }
        var remaining = tracks
        var result: [PersonSlot] = []
        for person in people {
            guard let track = remaining.min(by: { left, right in
                let leftStart = left.keyframes.first
                let rightStart = right.keyframes.first
                let leftDistance = leftStart.map { hypot($0.centerX - person.coverFace.centerX, $0.centerY - person.coverFace.centerY) } ?? .infinity
                let rightDistance = rightStart.map { hypot($0.centerX - person.coverFace.centerX, $0.centerY - person.coverFace.centerY) } ?? .infinity
                return leftDistance < rightDistance
            }) else {
                result.append(person.with(status: .trackingUncertain))
                continue
            }
            remaining.removeAll { $0 == track }
            result.append(EditorCore.attach(track: track, to: person, durationMs: durationMs))
        }
        return result
    }

    // MARK: 头像素材

    /// 用照片里第 `person` 个人脸所在的区域裁一个头像，返回素材引用。
    func avatarFromFace(of person: PersonSlot, in opened: Opened) async throws -> String {
        try await store.cropAvatar(from: opened.fullResolutionImage, face: person.coverFace)
    }

    /// 用一张独立图片做头像。
    func avatarFromImageData(_ data: Data) async throws -> String {
        let decoded = try ImageLoader.decode(data: data)
        return try await store.cropAvatar(from: decoded.image)
    }

    /// 生成占位头像。
    func placeholderAvatar(index: Int) async -> String? {
        await store.placeholderAvatar(index: index)
    }

    func avatarImage(for ref: String) async -> CGImage? {
        await store.image(for: ref)
    }

    func knownAvatarRefs() async -> [String] {
        await store.allRefs()
    }

    func removeAvatar(ref: String) async {
        await store.remove(ref: ref)
    }

    // MARK: 导出

    /// 渲染上下文：把工程需要的头像素材预热进同步缓存（导出/复制共用）。
    ///
    /// 返回的 `ctx` 只在本次导出内有效；调用方用 `defer { AvatarStoreSyncCache.shared.clear() }`
    /// 清理，避免长期持有用户头像位图。
    private func renderContext(for project: AvatarPinProject) async -> StickerRenderContext {
        let ctx = StickerRenderContext(canvas: project.canvas, provider: AvatarStoreSyncCache.shared)
        await store.warm(refs: StickerRenderContext.requiredRefs(of: project))
        ctx.warm(refs: StickerRenderContext.requiredRefs(of: project))
        return ctx
    }

    /// 导出静态照片（新相册资源，不修改原图）。
    ///
    /// **codeReady，待真机验收**：相册可见性、色彩（HDR→SDR）需要真机确认。
    @discardableResult
    func exportStill(
        opened: Opened,
        project: AvatarPinProject,
        saveToLibrary: Bool = true
    ) async throws -> StillPhotoExporter.Result {
        guard project.hasAnythingToDraw else { throw MediaError.notEnoughContent }
        let ctx = await renderContext(for: project)
        defer { AvatarStoreSyncCache.shared.clear() }
        try ctx.requireAllAvatars(of: project)
        return try await StillPhotoExporter.export(
            project: project,
            source: opened.fullResolutionImage,
            avatars: ctx,
            saveToLibrary: saveToLibrary
        )
    }

    /// 导出实况照片（新相册资源，原图与原件互不影响）。
    ///
    /// **codeReady，必须真机验收**：相册是否识别为 `.photoLive`、长按播放、原始声音、
    /// 音画同步、封面位置一致性（D2/D3/D4/D6）都只能真机判断。
    func exportLivePhoto(
        opened: Opened,
        project: AvatarPinProject,
        saveToLibrary: Bool = true,
        progress: @escaping (Double) -> Void = { _ in }
    ) async throws -> LivePhotoExporter.Result {
        guard opened.probe.isLivePhoto, let resource = opened.probe.pairedVideoResource else {
            throw MediaError.notLivePhoto
        }
        guard project.hasAnythingToDraw else { throw MediaError.notEnoughContent }

        // 工作目录：所有临时文件都在这里，无论成功失败都在 finally 清理干净
        let workDirectory = FileManager.default.temporaryDirectory
            .appendingPathComponent("AvatarPin-export-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: workDirectory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: workDirectory) }

        let videoURL = try await PhotoLibraryService.exportPairedVideo(resource: resource, to: workDirectory)

        let ctx = await renderContext(for: project)
        defer { AvatarStoreSyncCache.shared.clear() }
        try ctx.requireAllAvatars(of: project)

        // 封面帧：与预览完全相同的绘制路径（OverlayRenderer → 同一个 AvatarCompositor.draw）
        guard let cover = OverlayRenderer.exportFrame(source: opened.fullResolutionImage, project: project, avatars: ctx) else {
            throw MediaError.stillExportFailed(reason: "封面合成失败（画布尺寸与素材不一致）")
        }
        return try await LivePhotoExporter.export(
            LivePhotoExporter.Request(
                pairedVideoURL: videoURL,
                project: project,
                composedCover: cover,
                avatars: ctx,
                workDirectory: workDirectory
            ),
            durationMs: opened.probe.source.durationMs,
            saveToLibrary: saveToLibrary,
            progress: progress
        )
    }

    /// 把工程写成 JSON（导出附带 / 调试用）。
    func projectJSON(_ project: AvatarPinProject) throws -> Data {
        try project.prettyPrintedData()
    }
}
