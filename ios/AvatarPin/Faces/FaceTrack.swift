import Foundation

/// 动态照片的人脸轨迹：把逐帧检测流组装成轨迹、按时间插值、写入用户修正。
///
/// 产品红线（来自 `docs/attachments/04` 的"算法管线"）：
/// 1. **绝不串脸**：新检测框只能关联到"上一帧同一张脸"，代价超过阈值就新开一条轨迹，
///    而不是硬塞给最近的人。串脸比漏检糟得多——用户会把别人的头像贴到这张脸上。
/// 2. **用户修正优先**：任何自动重算（重新检测、重新采样）都不得覆盖
///    `source = userCorrection` 的关键帧。
/// 3. **不可靠要显式化**：轨迹中断、跳变过大、脸太小，必须写入 `uncertainRangesMs`
///    并把槽位标成 `trackingUncertain`，让用户知道"这一段可能不准"，而不是假装平滑。
///
/// **能力状态：`codeReady`，待真机验收。** 阈值（1.6 / 2.5 / 400ms…）是按 Android 端
/// 同一套公式与合成样本调出来的，真机上的实际跟踪质量必须用 3 秒、1–4 人、正脸轻动的
/// 受测样本验证；这里不做任何"已验证"承诺。
enum FaceTrackBuilder {

    /// 关联代价上限：`dist(center)/faceSize + |Δarea|/area`。
    ///
    /// 取值权衡：太大 → 两人靠近时串脸（把别人的头像贴到这张脸上，最严重的错误）；
    /// 太小 → 同一人被切成多段轨迹（用户看到"同一个人出现两次"，可恢复）。
    /// 因此取偏保守的值，并配合 `maxAssociationJumpRatio` 的硬上限。
    /// 与 Android `FaceTrackBuilder.ASSOCIATION_COST_LIMIT` 相同。
    static let associationCostLimit = 1.6

    /// 相邻两帧中心位移超过该值（相对脸宽）直接判定断裂，不受代价阈值影响。
    static let maxAssociationJumpRatio = 2.5

    /// 中断超过该时长即判定轨迹断裂（毫秒）。手机常见 30fps 采样，400ms ≈ 12 帧。
    static let gapToleranceMs: Int64 = 400

    /// 断裂后多久之内重新出现的人脸，视为"同一人被重新捕获"（毫秒）。
    static let maxReacquireMs: Int64 = 2_000

    /// 重新捕获的代价阈值（比关联上限宽）：2.8 约等于"人快速移动了 2.5 个脸宽"。
    /// 再宽就有把别人认错的风险，宁可让轨迹断开（用户可修正）。
    static let reacquireCostLimit = 2.8

    /// 两次采样中心位移超过该值（相对脸宽）视为跳变。
    static let maxJumpRatio = 1.5

    /// 小于该宽度（占画面宽度）的脸不自动跟踪，标 `needsReview`。
    static let minTrackableFaceWidth = 0.03

    /// 把逐帧检测流组装为轨迹。
    ///
    /// - Parameter frameSamples: 以时间为序的逐帧采样结果（每帧带时间戳，可能检测到 0…n 张脸）。
    ///   空帧（整帧没检测到人）**不能跳过**：它代表"这一帧没有观测"，是断档判定的依据。
    /// - Parameter interpolation: 插值方式；`held` 用于"脸出画时冻结贴纸"的保守场景。
    /// - Parameter anchorTimestampMs: 封面对应的时间点（轨迹锚点）。
    static func build(
        frameSamples: [FrameSample],
        interpolation: Interpolation = .linear,
        anchorTimestampMs: Int64? = nil
    ) -> [FaceTrack] {
        let frames = frameSamples.map(\.detections)
        let anchor = anchorTimestampMs ?? frameSamples.first(where: { !$0.detections.isEmpty })?.timestampMs ?? 0
        var open: [MutableTrack] = []
        var done: [MutableTrack] = []
        var serial: Int64 = 0

        for (index, frame) in frames.enumerated() {
            // 空帧（0 张脸）也要参与循环：它是断档判定的依据——跳过它，
            // 上一帧的人会一直"挂着"，断档永远不会触发。
            // 时间戳取自 `FrameSample`（而不是"第一个检测结果的时间"），正是为了让空帧可定位，
            // 否则"整帧没人脸"就等于丢了时间信息。
            let frameTime = frameSamples[index].timestampMs

            // 贪心关联：先把所有候选配对按代价排序，再依次认领，避免"先到先得"抢占。
            var pairs: [(trackIndex: Int, detectionIndex: Int, cost: Double)] = []
            for (trackIndex, track) in open.enumerated() {
                guard let last = track.last() else { continue }
                for (detectionIndex, detection) in frame.enumerated() {
                    let cost = associationCost(last.faceRect, detection.rect)
                    let jump = hypot(detection.rect.centerX - last.centerX, detection.rect.centerY - last.centerY)
                        / max(1e-6, last.width)
                    if cost <= associationCostLimit && jump <= maxAssociationJumpRatio {
                        pairs.append((trackIndex, detectionIndex, cost))
                    }
                }
            }
            pairs.sort { $0.cost < $1.cost }
            var matchedTrackIndices = Set<Int>()
            var usedDetectionIndices = Set<Int>()
            for pair in pairs {
                guard !matchedTrackIndices.contains(pair.trackIndex),
                      !usedDetectionIndices.contains(pair.detectionIndex) else { continue }
                matchedTrackIndices.insert(pair.trackIndex)
                usedDetectionIndices.insert(pair.detectionIndex)
                open[pair.trackIndex].add(frame[pair.detectionIndex])
            }

            // 未匹配上的轨迹：**先不丢弃**。本帧漏检（侧脸、遮挡、单帧抖动）非常常见，
            // 立刻切段会把同一个人拆成两条轨迹（UI 里出现两张"同一人"的卡片，还会重复贴头像）。
            // 这里只做"超时收尾"：隔了超过容差仍未匹配才算断档，并把断档起点记为不可靠时段的起点。
            // 收尾时机用"断档起点"而不是当前帧时间，否则会把整段有效画面也标成不可靠。
            var stillOpen: [MutableTrack] = []
            for (trackIndex, track) in open.enumerated() {
                if matchedTrackIndices.contains(trackIndex) {
                    stillOpen.append(track)
                    continue
                }
                guard let last = track.last() else { continue }
                // >= 而不是 >：采样时间戳常有毫秒级抖动，正好等于容差时也必须收尾
                if frameTime - last.timestampMs >= gapToleranceMs {
                    track.markUncertain(startMs: last.timestampMs + gapToleranceMs + 1)
                    done.append(track)
                } else {
                    stillOpen.append(track)
                }
            }
            open = stillOpen

            // 新出现的脸：开新轨迹或"接续"最近断裂的轨迹。
            // 同一段视频里，上一帧已关闭的轨迹、本帧又检测到人脸 → 说明中间出现了断档
            //（快速位移/跳变过大），属于"同一个人被切成两段"而不是画面里凭空多出一个人，
            // 因此接续到最近的轨迹上，由 add() 标出不可靠时段，避免 UI 出现重复卡片。
            let reacquirable = done.filter { track in
                guard let lastKeyframe = track.keyframes.last else { return false }
                let delta = frameTime - lastKeyframe.timestampMs
                return delta > 0 && delta < maxReacquireMs
            }.sorted { ($0.keyframes.last?.timestampMs ?? 0) > ($1.keyframes.last?.timestampMs ?? 0) }

            for (index, detection) in frame.enumerated() where !usedDetectionIndices.contains(index) {
                if let candidate = reacquirable.first(where: { associationCost($0.keyframes.last!.faceRect, detection.rect) <= reacquireCostLimit }) {
                    candidate.add(detection) // add() 会因间隔过大而把这一段标成不可靠（正是我们要的诚实标注）
                    done.removeAll { $0 === candidate }
                    open.append(candidate)
                    continue
                }
                let track = MutableTrack(serial: serial)
                serial += 1
                track.add(detection)
                open.append(track)
            }
        }
        done.append(contentsOf: open)

        return done
            .filter { !$0.keyframes.isEmpty }
            .sorted { left, right in
                let leftMax = left.keyframes.map(\.width).max() ?? 0
                let rightMax = right.keyframes.map(\.width).max() ?? 0
                if leftMax != rightMax { return leftMax > rightMax }
                let leftStart = left.keyframes.first?.timestampMs ?? 0
                let rightStart = right.keyframes.first?.timestampMs ?? 0
                if leftStart != rightStart { return leftStart < rightStart }
                return left.serial < right.serial
            }
            .compactMap { track in
                try? track.toFaceTrack(interpolation: interpolation, anchor: anchor)
            }
    }

    /// 关联代价：中心距离 / 脸尺寸 + 面积变化率。
    static func associationCost(_ a: FaceRect, _ b: FaceRect) -> Double {
        let faceSize = max(1e-6, (a.width + a.height + b.width + b.height) / 4)
        let distance = hypot(a.centerX - b.centerX, a.centerY - b.centerY)
        let sizeDelta = abs(a.width * a.height - b.width * b.height) / max(1e-9, a.width * a.height)
        return distance / faceSize + sizeDelta
    }

    /// 合并重叠/相邻的不可靠区间（按起点排序）。
    static func mergeRanges(_ ranges: [ClosedRange<Int64>]) -> [ClosedRange<Int64>] {
        ranges.filter { $0.lowerBound <= $0.upperBound }
            .sorted { $0.lowerBound < $1.lowerBound }
            .reduce(into: [ClosedRange<Int64>]()) { accumulator, range in
                if let last = accumulator.last, range.lowerBound <= last.upperBound + 1 {
                    accumulator[accumulator.count - 1] = last.lowerBound...max(last.upperBound, range.upperBound)
                } else {
                    accumulator.append(range)
                }
            }
    }

    /// 构建过程中的可变轨迹。
    private final class MutableTrack {
        let serial: Int64
        var keyframes: [Keyframe] = []
        /// 不可靠时段的"起点标记"；`toFaceTrack` 会把它延伸成真正的区间。
        var uncertaintyMarkers: [Int64] = []

        init(serial: Int64) { self.serial = serial }

        func last() -> Keyframe? { keyframes.last }

        func add(_ detection: FaceDetection) {
            if let previous = keyframes.last {
                let gap = detection.timestampMs - previous.timestampMs
                // 断档：同一轨迹两帧之间隔太久，这段时间没有观测，必须显式标"不可靠"
                if gap > gapToleranceMs {
                    markUncertain(startMs: previous.timestampMs + gapToleranceMs + 1)
                }
                let jump = hypot(detection.rect.centerX - previous.centerX, detection.rect.centerY - previous.centerY)
                    / max(1e-6, previous.width)
                if jump > maxJumpRatio {
                    markUncertain(startMs: previous.timestampMs)
                }
            }
            if let keyframe = try? Keyframe(timestampMs: detection.timestampMs, face: detection.rect, source: .automatic) {
                // 同一时间戳重复采样（采样器抖动）时保留先到的，避免违反"关键帧唯一"
                if keyframes.last?.timestampMs != keyframe.timestampMs {
                    keyframes.append(keyframe)
                }
            }
        }

        func markUncertain(startMs: Int64) {
            if let last = uncertaintyMarkers.last, startMs <= last + gapToleranceMs {
                uncertaintyMarkers[uncertaintyMarkers.count - 1] = last
            } else {
                uncertaintyMarkers.append(startMs)
            }
        }

        func toFaceTrack(interpolation: Interpolation, anchor: Int64) throws -> FaceTrack {
            let sorted = keyframes.sorted { $0.timestampMs < $1.timestampMs }
            var ranges: [ClosedRange<Int64>] = []
            for marker in uncertaintyMarkers {
                // 起点区间 → 真正的不可靠时段：延伸到下一个关键帧之前（那一段确实没有观测）
                if let next = sorted.first(where: { $0.timestampMs > marker }) {
                    ranges.append(marker...max(marker, next.timestampMs - 1))
                } else {
                    ranges.append(marker...marker)
                }
            }
            return try FaceTrack(
                interpolation: interpolation,
                source: .automatic,
                anchorTimestampMs: anchor,
                keyframes: sorted,
                uncertainRangesMs: mergeRanges(ranges)
            )
        }
    }
}

/// 一帧的采样结果：时间戳 + 该帧检测到的所有人脸。
///
/// 时间戳放在帧上而不是每条检测上，是因为"整帧没检测到脸"也必须占有时间轴位置
/// （断档判定依赖它）。
struct FrameSample: Equatable {
    let timestampMs: Int64
    let detections: [FaceDetection]

    init(timestampMs: Int64, detections: [FaceDetection] = []) {
        self.timestampMs = timestampMs
        self.detections = detections
    }
}

/// 轨迹查询与修正。
///
/// 插值规则（`docs/CONTRACTS.md` 明确定义，三端单测锁定）：
/// 1. `t ≤ k0.t` → 取 `k0`；
/// 2. `t ≥ kn.t` → 取 `kn`；
/// 3. 相邻关键帧之间 `u = (t - ta) / (tb - ta)`：`linear` 逐分量线性插值，`held` 取左侧；
/// 4. 落在 `uncertainRangesMs` 内时插值照用，但状态必须标 `trackingUncertain`。
enum FaceTrackEvaluator {

    /// 取 `timeMs` 时刻的人脸框。空轨迹返回 nil（调用方保持原位）。
    static func rect(at timeMs: Int64, track: FaceTrack) -> FaceRect? {
        // 同一时间戳既有关键帧又有修正时，修正优先（用户最后的话算数）——
        // 用"时间升序 + 修正排后"的稳定排序，让后面的覆盖前面的。
        let frames = track.keyframes.sorted { left, right in
            if left.timestampMs != right.timestampMs { return left.timestampMs < right.timestampMs }
            return (left.source == .userCorrection ? 1 : 0) < (right.source == .userCorrection ? 1 : 0)
        }
        guard let first = frames.first else { return nil }
        if timeMs <= first.timestampMs { return first.faceRect }
        guard let last = frames.last else { return nil }
        if timeMs >= last.timestampMs { return last.faceRect }

        var left = first
        var right = last
        for index in 0..<(frames.count - 1) where frames[index].timestampMs <= timeMs && timeMs <= frames[index + 1].timestampMs {
            left = frames[index]
            right = frames[index + 1]
            break
        }
        // 关键帧时刻必须精确返回该帧（修正值不能被插值"洗掉"）
        if timeMs == right.timestampMs { return right.faceRect }
        if timeMs == left.timestampMs { return left.faceRect }
        if right.timestampMs == left.timestampMs { return left.faceRect }
        if track.interpolation == .held { return left.faceRect }
        let t = Double(timeMs - left.timestampMs) / Double(right.timestampMs - left.timestampMs)
        return FaceRect.unchecked(
            centerX: lerp(left.centerX, right.centerX, t),
            centerY: lerp(left.centerY, right.centerY, t),
            width: lerp(left.width, right.width, t),
            height: lerp(left.height, right.height, t),
            rotationDeg: InteractionGeometry.normalizeDegrees(lerp(left.rotationDeg, right.rotationDeg, t)),
            // 取较低置信度：插值出来的值不该比两端更有把握
            confidence: min(left.confidence, right.confidence)
        )
    }

    /// 该时刻轨迹是否处于"不可靠"区间。
    static func isUncertain(at timeMs: Int64, track: FaceTrack) -> Bool {
        track.uncertainRangesMs.contains { timeMs >= $0.lowerBound && timeMs <= $0.upperBound }
    }

    /// 写入用户修正关键帧。
    ///
    /// 自动关键帧保持不动；同时间戳的自动关键帧被替换。这是**唯一**可以覆盖轨迹的入口
    /// （重新检测不经过这里）。
    static func withCorrection(_ track: FaceTrack, timeMs: Int64, rect: FaceRect) throws -> FaceTrack {
        guard let corrected = try? Keyframe(timestampMs: timeMs, face: rect, source: .userCorrection) else {
            return track
        }
        var frames = track.keyframes.filter { $0.timestampMs != timeMs }
        frames.append(corrected)
        frames.sort { $0.timestampMs < $1.timestampMs }
        // 用户修正之后，之前标记的"不可靠区间"若被单点覆盖则移除（该时刻现在有可靠观测）
        let ranges = track.uncertainRangesMs.filter { range in
            if timeMs < range.lowerBound || timeMs > range.upperBound { return true }
            return range.lowerBound != range.upperBound
        }
        return try FaceTrack(
            interpolation: track.interpolation,
            source: .userCorrection,
            anchorTimestampMs: track.anchorTimestampMs,
            keyframes: frames,
            uncertainRangesMs: ranges
        )
    }

    /// 撤回某时刻的用户修正（恢复为自动值）。
    ///
    /// 关键点：删除修正帧会留下时间空洞（轨迹会"停在"上一关键帧直到下一帧），
    /// 因此先用**未修正的关键帧**插值算出该时刻的自动值，再以 `automatic` 关键帧补回，
    /// 时间轴保持连续。修正被撤回后，原先因修正而收窄的不可靠区间**保守地不恢复**。
    static func withoutCorrection(_ track: FaceTrack, timeMs: Int64) -> FaceTrack {
        let hasCorrection = track.keyframes.contains { $0.timestampMs == timeMs && $0.source == .userCorrection }
        guard hasCorrection else { return track }
        let automaticOnly = try? FaceTrack(
            interpolation: track.interpolation,
            source: .automatic,
            anchorTimestampMs: track.anchorTimestampMs,
            keyframes: track.keyframes.filter { !($0.timestampMs == timeMs && $0.source == .userCorrection) },
            uncertainRangesMs: track.uncertainRangesMs
        )
        guard let automaticOnly else { return track }
        var kept = automaticOnly.keyframes
        if let interpolated = rect(at: timeMs, track: automaticOnly),
           let keyframe = try? Keyframe(timestampMs: timeMs, face: interpolated, source: .automatic) {
            kept.append(keyframe)
        }
        kept.sort { $0.timestampMs < $1.timestampMs }
        let source: KeyframeSource = kept.contains { $0.source == .userCorrection } ? .userCorrection : .automatic
        guard let result = try? FaceTrack(
            interpolation: track.interpolation,
            source: source,
            anchorTimestampMs: track.anchorTimestampMs,
            keyframes: kept,
            uncertainRangesMs: track.uncertainRangesMs
        ) else {
            return track
        }
        return result
    }

    /// 删除某时刻的用户修正（不补自动关键帧）。
    ///
    /// 与 `withoutCorrection` 的区别：这里**保留时间空洞**。导出时 `rect(at:)` 会在空洞里
    /// 按相邻关键帧插值（轨迹连续），但轨迹数据本身如实反映"该时刻没有观测"，
    /// 因此 `uncertaintyRanges` 会把它标为不可靠——这才是诚实的表达。
    static func removingCorrection(_ track: FaceTrack, timeMs: Int64) -> FaceTrack {
        let keyframes = track.keyframes.filter { !($0.timestampMs == timeMs && $0.source == .userCorrection) }
        guard !keyframes.isEmpty else { return track }
        let source: KeyframeSource = keyframes.contains { $0.source == .userCorrection } ? .userCorrection : .automatic
        return (try? FaceTrack(
            interpolation: track.interpolation,
            source: source,
            anchorTimestampMs: track.anchorTimestampMs,
            keyframes: keyframes,
            uncertainRangesMs: track.uncertainRangesMs
        )) ?? track
    }

    /// 需要提示用户的时段（轨迹断裂、跳变、脸过小）。
    ///
    /// 与 `track.uncertainRangesMs` 的区别：后者是**构轨时**记录的不可靠段，
    /// 这里额外把"关键帧之间的空洞"和"脸太小的采样点"也算进去——用户看到的时间线上
    /// 所有黄标都来自这个函数，因此它必须比构轨记录更保守。
    static func uncertaintyRanges(
        _ track: FaceTrack,
        minFaceWidth: Double = FaceTrackBuilder.minTrackableFaceWidth,
        durationMs: Int64 = Int64.max
    ) -> [ClosedRange<Int64>] {
        var ranges = track.uncertainRangesMs
        let sorted = track.keyframes.sorted { $0.timestampMs < $1.timestampMs }
        for index in 1..<max(sorted.count, 1) {
            let gap = sorted[index].timestampMs - sorted[index - 1].timestampMs
            if gap > FaceTrackBuilder.gapToleranceMs {
                ranges.append((sorted[index - 1].timestampMs + 1)...(sorted[index].timestampMs - 1))
            }
        }
        for keyframe in sorted where keyframe.width < minFaceWidth {
            ranges.append(keyframe.timestampMs...keyframe.timestampMs)
        }
        return FaceTrackBuilder.mergeRanges(ranges.filter { $0.lowerBound <= $0.upperBound && $0.lowerBound <= durationMs })
    }

    /// 根据轨迹质量给出槽位状态。
    static func status(for track: FaceTrack, durationMs: Int64, hasAvatar: Bool) -> SlotStatus {
        guard hasAvatar else { return .unassigned }
        let sorted = track.keyframes.sorted { $0.timestampMs < $1.timestampMs }
        let largestFace = sorted.map(\.width).max() ?? 0
        if largestFace < FaceTrackBuilder.minTrackableFaceWidth { return .needsReview }
        if sorted.contains(where: { $0.confidence < 0.5 }) { return .needsReview }
        let uncertainMs = uncertaintyRanges(track, durationMs: durationMs).reduce(Int64(0)) { $0 + ($1.upperBound - $1.lowerBound + 1) }
        if uncertainMs > durationMs / 4 { return .trackingUncertain }
        return .ready
    }

    /// 把整条轨迹标记为用户已确认（`confirmTrack` 用）：清空不可靠区间。
    static func confirming(_ track: FaceTrack) throws -> FaceTrack {
        try FaceTrack(
            interpolation: track.interpolation,
            source: .userCorrection,
            anchorTimestampMs: track.anchorTimestampMs,
            keyframes: track.keyframes.map { $0.retagged(as: .userCorrection) },
            uncertainRangesMs: []
        )
    }

    private static func lerp(_ a: Double, _ b: Double, _ t: Double) -> Double { a + (b - a) * t }
}
