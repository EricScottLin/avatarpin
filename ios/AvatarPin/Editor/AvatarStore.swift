import CoreGraphics
import Foundation
import ImageIO
import UIKit
import UniformTypeIdentifiers

/// 头像素材库：把用户选中的"头像照片/区域"处理成可复用、可持久化的贴纸素材。
///
/// 三条产品约束（与 Android `AvatarStore.kt` 相同）：
/// 1. **头像不是人脸数据**：只保存裁好的小图（最长边 256px），不保存 embedding/特征点，
///    也不保存原始照片路径——这点与工程文件的 `x-forbiddenKeys` 一致；
/// 2. **用户能选**：同一张图里可以自动裁出所有人脸（"用合照里每个人当头像"），
///    也可以对任意图片居中裁切；
/// 3. **可重复使用、可持久化**：素材存在应用**私有**目录（`Application Support/Avatars`），
///    `avatarRef` 是内容哈希（`local-<hex>`），与契约的 `local-` 前缀一致。
///    删除工程时一并删除素材；不写入相册、不上传。
///
/// 持久化格式：PNG（无损、带 alpha，圆形边界不需要额外蒙版）。头像图本身**不含**
/// 任何元数据（不写 EXIF/GPS/设备信息）。
actor AvatarStore {

    /// 头像最长边：256 足够 4K 画布下的清晰度，又不会让每张贴纸占几百 KB 内存。
    static let avatarMaxSize = 256

    struct AvatarAsset {
        let ref: String
        let image: CGImage
        let pixelSize: Int
    }

    private var cache: [String: CGImage] = [:]
    private let directory: URL

    init(directory: URL? = nil) {
        let base = directory ?? AvatarStore.defaultDirectory()
        self.directory = base
        try? FileManager.default.createDirectory(at: base, withIntermediateDirectories: true)
    }

    /// 应用私有目录（不在相册、不在共享容器）。
    static func defaultDirectory() -> URL {
        let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return support.appendingPathComponent("Avatars", isDirectory: true)
    }

    // MARK: 生成素材

    /// 从整张照片里裁出一个正方形头像（居中裁剪）。
    ///
    /// - Parameter face: 人脸框（归一化，已应用方向）；传入整图框（0.5,0.5,1,1）即为"整图居中裁切"。
    /// - Parameter paddingRatio: 外扩比例。人脸框贴太紧会切掉头发和下巴，默认 25%。
    /// - Returns: 素材引用（`local-<hash>`）。同样的内容永远得到同样的引用，便于去重。
    @discardableResult
    func cropAvatar(from image: CGImage, face: FaceRect, paddingRatio: Double = AvatarCropGeometry.defaultPaddingRatio) throws -> String {
        let rect = AvatarCropGeometry.cropRect(face: face, paddingRatio: paddingRatio)
        // 归一化 rect（原点左上）→ CGImage 的像素 rect（原点左上，CGRect 用于 cropping(to:) 时原点在左上）
        let pixelSize = min(image.width, image.height)
        let x = rect.minX * CGFloat(image.width)
        let y = rect.minY * CGFloat(image.height)
        let side = max(1, rect.width * CGFloat(min(image.width, image.height)))
        _ = pixelSize
        let cropRect = CGRect(
            x: x.rounded(), y: y.rounded(),
            width: min(side.rounded(), CGFloat(image.width)), height: min(side.rounded(), CGFloat(image.height))
        ).intersection(CGRect(x: 0, y: 0, width: image.width, height: image.height))
        guard !cropRect.isEmpty, let cropped = image.cropping(to: cropRect) else {
            throw MediaError.decodeFailed(reason: "裁切区域无效")
        }
        let square = try makeSquare(cropped, side: AvatarStore.avatarMaxSize)
        return try persist(square)
    }

    /// 把任意图片居中裁成正方形头像（用户从相册选了一张单独的图当头像）。
    func cropAvatar(from image: CGImage) throws -> String {
        let side = min(image.width, image.height)
        let rect = CGRect(
            x: Double(image.width - side) / 2, y: Double(image.height - side) / 2,
            width: Double(side), height: Double(side)
        )
        guard let cropped = image.cropping(to: rect) else {
            throw MediaError.decodeFailed(reason: "裁切失败")
        }
        let square = try makeSquare(cropped, side: AvatarStore.avatarMaxSize)
        return try persist(square)
    }

    /// 生成默认占位头像（没有照片可裁时）：纯色圆底 + 柔和渐变。
    ///
    /// 这不是"占位符缺陷"，而是刻意的降级：用户可以先把图导出来、之后再替换头像。
    func placeholderAvatar(index: Int) -> String? {
        let palette: [(Double, Double, Double)] = [
            (1.00, 0.72, 0.30), (0.31, 0.76, 0.97), (0.51, 0.78, 0.52), (0.94, 0.38, 0.57),
            (0.58, 0.46, 0.80), (1.00, 0.84, 0.31), (0.30, 0.71, 0.67), (0.63, 0.53, 0.49),
        ]
        let color = palette[index % palette.count]
        let size = AvatarStore.avatarMaxSize
        guard let context = CGContext(
            data: nil, width: size, height: size, bitsPerComponent: 8, bytesPerRow: 0,
            space: CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { return nil }
        let radius = Double(size) / 2
        for row in 0..<size {
            for column in 0..<size {
                let dx = Double(column) + 0.5 - radius
                let dy = Double(row) + 0.5 - radius
                let distance = hypot(dx, dy)
                guard distance <= radius else { continue }
                let shade = 0.82 + 0.18 * (1 - distance / radius)
                context.setFillColor(red: color.0 * shade, green: color.1 * shade, blue: color.2 * shade, alpha: 1)
                context.fill(CGRect(x: column, y: row, width: 1, height: 1))
            }
        }
        guard let image = context.makeImage() else { return nil }
        return try? persist(image)
    }

    // MARK: 查询

    /// 取素材图（内存缓存 → 磁盘）。
    func image(for ref: String) -> CGImage? {
        if let cached = cache[ref] { return cached }
        guard let data = try? Data(contentsOf: url(for: ref)),
              let source = CGImageSourceCreateWithData(data as CFData, nil),
              let image = CGImageSourceCreateImageAtIndex(source, 0, nil) else {
            return nil
        }
        cache[ref] = image
        return image
    }

    /// 已有的所有素材引用（头像栏展示用）。
    func allRefs() -> [String] {
        let files = (try? FileManager.default.contentsOfDirectory(atPath: directory.path)) ?? []
        return files.filter { $0.hasSuffix(".png") }.map { String($0.dropLast(4)) }.sorted()
    }

    /// 删除素材（"取消这个人的头像"且没人再引用它时）。
    func remove(ref: String) {
        cache.removeValue(forKey: ref)
        try? FileManager.default.removeItem(at: url(for: ref))
    }

    /// 清理没有被任何工程引用的素材（启动/退出时清理，避免私有目录无限增长）。
    func prune(keeping refs: Set<String>) {
        for existing in allRefs() where !refs.contains(existing) {
            remove(ref: existing)
        }
    }

    // MARK: 内部

    private func url(for ref: String) -> URL {
        directory.appendingPathComponent("\(ref).png")
    }

    /// 缩放到 `side × side` 的正方形（覆盖式裁剪，允许源图非正方形）。
    private func makeSquare(_ image: CGImage, side: Int) throws -> CGImage {
        guard let context = CGContext(
            data: nil, width: side, height: side, bitsPerComponent: 8, bytesPerRow: 0,
            space: CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { throw MediaError.decodeFailed(reason: "无法创建头像画布") }
        context.interpolationQuality = .high
        context.draw(image, in: CGRect(x: 0, y: 0, width: side, height: side))
        guard let result = context.makeImage() else {
            throw MediaError.decodeFailed(reason: "头像缩放失败")
        }
        return result
    }

    /// 写入磁盘并返回内容寻址的引用。
    private func persist(_ image: CGImage) throws -> String {
        let ref = AvatarStore.refFor(image)
        if cache[ref] != nil { return ref }
        let data = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(data, UTType.png.identifier as CFString, 1, nil) else {
            throw MediaError.decodeFailed(reason: "无法编码头像")
        }
        // 不写任何元数据：头像素材不含 EXIF/GPS/设备信息
        CGImageDestinationAddImage(destination, image, nil)
        guard CGImageDestinationFinalize(destination) else {
            throw MediaError.decodeFailed(reason: "头像编码失败")
        }
        do {
            try (data as Data).write(to: url(for: ref), options: .atomic)
        } catch {
            throw MediaError.decodeFailed(reason: "无法保存头像素材")
        }
        cache[ref] = image
        return ref
    }

    /// 内容寻址：FNV-1a 64 位哈希 + 尺寸，避免"同一张图存两份"。
    ///
    /// 用**像素内容**做哈希而不是随机 UUID：用户反复选同一张图不会产生重复素材。
    /// 注意哈希只覆盖像素字节，不包含任何来源信息（文件名、相册 ID 都不参与）。
    static func refFor(_ image: CGImage) -> String {
        var hash: UInt64 = 0xcbf2_9ce4_8422_2325
        let width = image.width
        let height = image.height
        // 抽样式哈希：每隔若干像素采样，避免为 256×256 图逐字节遍历（导出时可能同时处理几十张）
        if let data = image.dataProvider?.data, let bytes = CFDataGetBytePtr(data) {
            let count = CFDataGetLength(data)
            let stride = max(1, count / 4096)
            var index = 0
            while index < count {
                hash = (hash ^ UInt64(bytes[index])) &* 0x0000_0100_0000_01b3
                index += stride
            }
        }
        hash = (hash ^ UInt64(width & 0xFFFF)) &* 0x0000_0100_0000_01b3
        hash = (hash ^ UInt64(height & 0xFFFF)) &* 0x0000_0100_0000_01b3
        return "local-" + String(hash, radix: 16)
    }
}

/// actor → 同步渲染之间的桥：导出前 `AvatarStore.warm(_:)` 把 CGImage 放进这里，
/// 渲染回调（同步）直接取用。
///
/// 这是**唯一**允许"绕过 actor"的路径，因此范围被刻意压到最小：
/// * 只承载 CGImage（不含任何元数据/路径，不构成隐私面）；
/// * 每次导出结束由调用方 `clear()`，不长期持有；
/// * 用 `NSLock` 而不是 actor，是因为实况照片的帧回调无法 `await`。
final class AvatarStoreSyncCache: AvatarCompositor.AvatarImageProviding, @unchecked Sendable {
    static let shared = AvatarStoreSyncCache()
    private var storage: [String: CGImage] = [:]
    private let lock = NSLock()

    func store(_ image: CGImage, for ref: String) {
        lock.lock()
        storage[ref] = image
        lock.unlock()
    }

    func image(for ref: String) -> CGImage? {
        lock.lock()
        defer { lock.unlock() }
        return storage[ref]
    }

    func clear() {
        lock.lock()
        storage.removeAll()
        lock.unlock()
    }
}

extension AvatarStore {
    /// 把工程里用到的素材预热到同步缓存（导出线程直接可用）。
    func warm(refs: [String]) {
        for ref in refs {
            guard let image = image(for: ref) else { continue }
            cache[ref] = image
            AvatarStoreSyncCache.shared.store(image, for: ref)
        }
    }
}
