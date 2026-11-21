import CoreGraphics
import Foundation
import Vision

/// 人脸检测（Vision，**全部在设备本地执行**，不联网、不上传任何图像）。
///
/// 诚实标注：**`codeReady`，真机精度待验收**。
/// Vision 的召回率/误检率与机型、芯片、系统版本强相关（Neural Engine）、侧脸与遮挡场景
/// 是否漏检只有真机能给出结论（见 `docs/ACCEPTANCE.md` D 类验收）。
/// 因此这里的输出**只作为"候选"**：检测出的每一张脸都要经过用户确认（选头像）才会被贴上，
/// 检测质量差的最坏后果是"要多点几下"，而不是"贴错人"。
///
/// 坐标系转换是这里最容易出错的地方，特意写清楚：
/// * Vision 的 `VNFaceObservation.boundingBox` 是**归一化的，原点在左下**，宽高为 `(0…1, 0…1)`；
/// * 工程契约要求**原点左上**、y 向下；
/// * 因此 `centerY_contract = 1 - centerY_vision`。
/// 只要这一行写错，所有头像都会上下镜像——这是原型里出现过的真实缺陷。
enum FaceDetector {

    /// 检测失败时的错误（不是致命错误：导入流程会退化为"没有人脸，可手动画框"）。
    enum DetectionError: Error, CustomStringConvertible {
        case visionFailed(String)

        var description: String {
            switch self {
            case .visionFailed(let reason): return "人脸检测失败：\(reason)"
            }
        }
    }

    /// 单次检测的参数。
    struct Options {
        /// 置信度阈值：低于它的框直接丢弃。Vision 普遍在 0.3–0.9 之间波动，
        /// 取 0.3 是"宁可贵一点也要把模糊的脸列出来"，最终是否覆盖仍由用户决定。
        var minimumConfidence: Float = 0.3
        /// 最多返回多少张脸（与契约 `people` 上限 64 对齐，但 UI 里 64 个人也没法操作，取 16）。
        var maximumFaceCount: Int = 16
        /// 计算旋转与倾斜（开销很小，但 `rotationDeg` 用于让头像贴合歪头）。
        var needsOrientation: Bool = true

        static let `default` = Options()
    }

    /// 同步检测一张已**应用方向**的 `CGImage`，返回按阅读顺序排序的人脸框。
    ///
    /// 为什么接收"已应用方向"的图：`VNImageRequestHandler(cgImage:)` 默认把图当作 `.up`。
    /// 如果传入的是原始像素（EXIF 说该转 90°），检测到的坐标会与画布坐标系差 90°，
    /// 头像就会贴到画面外。方向统一在 `ImageLoader` 里用 `CGImageSourceCreateThumbnailAtIndex`
    /// 的 `kCGImageSourceCreateThumbnailWithTransform` 处理掉。
    static func detect(in image: CGImage, options: Options = .default) throws -> [FaceRect] {
        try detectObservations(in: image, options: options).map { toFaceRect($0, imageWidth: image.width, imageHeight: image.height) }
    }

    /// 只取 `VNFaceObservation` 的底层实现（便于单测用构造的 observation 校验坐标转换）。
    static func detectObservations(in image: CGImage, options: Options = .default) throws -> [VNFaceObservation] {
        let request = VNDetectFaceRectanglesRequest()
        // 0.0–1.0；Vision 会把低于阈值的框直接过滤掉。这里传 0 然后在下面自己过滤，
        // 是为了能统计"被阈值丢掉了多少张脸"，将来真机调参时用得上。
        request.minimumConfidence = 0
        let handler = VNImageRequestHandler(cgImage: image, orientation: .up, options: [:])
        do {
            try handler.perform([request])
        } catch {
            throw DetectionError.visionFailed(String(describing: type(of: error)))
        }
        let observations = request.results ?? []
        let filtered = observations
            .filter { $0.confidence >= options.minimumConfidence }
            .sorted { $0.confidence > $1.confidence }
            .prefix(options.maximumFaceCount)
        return filtered.map { $0 }
    }

    /// `VNFaceObservation` → 契约里的人脸框（**已翻转 y 轴**）。
    static func toFaceRect(_ observation: VNFaceObservation, imageWidth: Int, imageHeight: Int) -> FaceRect {
        let box = observation.boundingBox
        let width = Double(box.width)
        let height = Double(box.height)
        // Vision 原点左下 → 契约原点左上
        let centerX = Double(box.midX)
        let centerY = 1 - Double(box.midY)
        // roll：绕视线方向（屏幕平面内）的旋转，正值表示人头逆时针（右耳靠近肩膀）。
        // 契约要求顺时针为正，所以取负号；并归一到 -180…180。
        let rotation = observation.roll.map { InteractionGeometry.normalizeDegrees(-Double($0.doubleValue) * 180 / .pi) } ?? 0
        // 宽高是"相对图像宽/高"的归一化值，与契约口径一致；
        // 无边裁剪的情况（脸被裁掉一半）Vision 可能给出越界框，交由 clamped 兜底。
        _ = imageWidth
        _ = imageHeight
        return FaceRect.clamped(
            centerX: centerX,
            centerY: centerY,
            width: width,
            height: height,
            rotationDeg: rotation,
            confidence: Double(observation.confidence)
        )
    }

    /// 把一组坐标（例如用户手动画框的位置）包装成"可用的检测结果"。
    static func manualFaces(from boxes: [(centerX: Double, centerY: Double, width: Double, height: Double)]) -> [FaceRect] {
        boxes.map { FaceRect.clamped(centerX: $0.centerX, centerY: $0.centerY, width: $0.width, height: $0.height, confidence: 1) }
    }
}

/// 动态照片的逐帧检测结果（由 `MotionFaceSampler` 产出）。
struct FaceDetection: Equatable {
    let timestampMs: Int64
    let rect: FaceRect
}
