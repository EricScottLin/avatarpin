import AVFoundation
import CoreGraphics
import Foundation
import Photos
import Vision

/// 视频逐帧采样 + 人脸检测（实时照片/动态照片的轨迹来源）。
///
/// **能力状态：`codeReady`，待真机验收。** 采样步长、分辨率、时长上限都是"够用就好"的经验值，
/// 实际耗时与检测质量（尤其侧脸、遮挡）必须在真机上按 `docs/ACCEPTANCE.md` D3/D8 验证。
///
/// 性能取舍：
/// * 30fps × 3 秒 = 90 帧，全部解码 + Vision 检测在中端机上要几秒到十几秒；
/// * 因此默认 **120ms 采样一次**（约 25 帧/3 秒），并把处理分辨率压到长边 480；
/// * 超过 `maxDurationMs` 的部分不采样，并在 UI 上明确提示"这一段头像保持不动"。
///   宁可少贴、也要告诉用户，绝不假装整段都跟踪准确。
enum MotionFaceSampler {

    struct Options {
        /// 相邻采样点的时间间隔（毫秒）。
        var stepMs: Int64 = 120
        /// 最长处理时长（毫秒）；超出部分不采样。
        var maxDurationMs: Int64 = 4_000
        /// 解码目标长边（越小越快，但小脸会漏检）。
        var targetLongestSide: Int = 480
        /// 单帧最多检测的人脸数。
        var maxFaces: Int = 16
        /// Vision 置信度下限（低于它视为"这一帧没看到这张脸"）。
        var minimumConfidence: Float = 0.3

        static let `default` = Options()
    }

    struct Result {
        let frameSamples: [FrameSample]
        let durationMs: Int64
        /// 因为时长上限没有采样的时段（UI 必须提示"这一段头像不动"）。
        let unsampledRangeMs: ClosedRange<Int64>?
        /// 用户可读的警告（解码失败、没有人脸…）。
        let warnings: [String]
    }

    /// 从配对视频里按固定步长抽帧并检测人脸。
    ///
    /// 必须在后台执行（会阻塞数秒）。`AVAssetImageGenerator` 的 `requestedTimeToleranceBefore/After`
    /// 设为 `zero`：默认的"就近关键帧"会让时间戳与画面错位几百毫秒，轨迹就会整体早/晚。
    static func sample(videoURL: URL, options: Options = .default) async throws -> Result {
        let asset = AVURLAsset(url: videoURL)
        let duration = (try? await asset.load(.duration)) ?? .zero
        let durationMs = Int64((duration.seconds * 1000).rounded())
        let generator = AVAssetImageGenerator(asset: asset)
        generator.appliesPreferredTrackTransform = true // 应用视频旋转，与画布坐标系一致
        generator.requestedTimeToleranceBefore = .zero
        generator.requestedTimeToleranceAfter = .zero
        // `maximumSize` 只限制"最大值"：长边按比例缩到 `targetLongestSide` 以内
        generator.maximumSize = CGSize(width: options.targetLongestSide, height: options.targetLongestSide)

        let limitMs = min(max(durationMs, 0), options.maxDurationMs)
        var samples: [FrameSample] = []
        var warnings: [String] = []
        var timeMs: Int64 = 0
        while timeMs <= limitMs {
            let time = CMTime(value: timeMs, timescale: 1000)
            do {
                let (image, _) = try await generator.image(at: time)
                let detections = try detect(in: image, options: options).map {
                    FaceDetection(timestampMs: timeMs, rect: $0)
                }
                // 空帧也要保留：`FaceTrackBuilder` 靠它判断"这一帧没有观测"
                samples.append(FrameSample(timestampMs: timeMs, detections: detections))
            } catch {
                // 单帧解码失败不打断整体：这一帧视为"没有观测"
                samples.append(FrameSample(timestampMs: timeMs, detections: []))
                if samples.count == 1 {
                    warnings.append("视频解码失败，将只处理封面画面")
                }
            }
            timeMs += max(options.stepMs, 16)
        }
        if samples.allSatisfy({ $0.detections.isEmpty }) {
            warnings.append("视频里没有检测到可跟踪的人脸，头像将停在封面位置")
        }
        let unsampled: ClosedRange<Int64>? = durationMs > options.maxDurationMs
            ? options.maxDurationMs...durationMs
            : nil
        if unsampled != nil {
            warnings.append("只跟踪了前 \(options.maxDurationMs / 1000) 秒，之后头像保持不动")
        }
        return Result(frameSamples: samples, durationMs: durationMs, unsampledRangeMs: unsampled, warnings: warnings)
    }

    /// 在一帧上做人脸检测（复用 `FaceDetector` 的坐标转换，保证与静态照片同一套规则）。
    static func detect(in image: CGImage, options: Options) throws -> [FaceRect] {
        try FaceDetector.detect(in: image, options: FaceDetector.Options(
            minimumConfidence: options.minimumConfidence,
            maximumFaceCount: options.maxFaces,
            needsOrientation: false
        ))
    }
}
