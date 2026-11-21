import Foundation

/// 动态照片的一个关键帧：某个时间点上的脸框。
///
/// 时间单位统一是**毫秒**（与契约一致）。用整数而不是浮点，避免 2.9999999 秒
/// 这类比对自己说话都不清的边界；视频逐帧采样本来就以毫秒为单位。
struct Keyframe: Equatable {
    let timestampMs: Int64
    let centerX: Double
    let centerY: Double
    let width: Double
    let height: Double
    let confidence: Double
    let source: KeyframeSource
    let rotationDeg: Double

    init(timestampMs: Int64, face: FaceRect, source: KeyframeSource) throws {
        guard timestampMs >= 0, timestampMs <= Int64(ProjectSchema.Bounds.durationMsMax) else {
            throw ProjectCodingError.outOfRange(path: "keyframe.timestampMs", value: "\(timestampMs)", min: 0, max: Double(ProjectSchema.Bounds.durationMsMax))
        }
        self.timestampMs = timestampMs
        self.centerX = face.centerX
        self.centerY = face.centerY
        self.width = face.width
        self.height = face.height
        self.confidence = face.confidence
        self.source = source
        self.rotationDeg = face.rotationDeg
    }

    /// 几何量还原成 `FaceRect`（渲染与自动定位都只认识 FaceRect）。
    var faceRect: FaceRect {
        FaceRect.unchecked(
            centerX: centerX, centerY: centerY, width: width, height: height,
            rotationDeg: rotationDeg, confidence: confidence
        )
    }

    /// 只改 `source`（把整条轨迹的自动结果标记为用户已确认）。
    func retagged(as newSource: KeyframeSource) -> Keyframe {
        Keyframe(
            timestampMs: timestampMs,
            validatedFace: faceRect,
            source: newSource
        )
    }

    private init(timestampMs: Int64, validatedFace face: FaceRect, source: KeyframeSource) {
        self.timestampMs = timestampMs
        self.centerX = face.centerX
        self.centerY = face.centerY
        self.width = face.width
        self.height = face.height
        self.confidence = face.confidence
        self.source = source
        self.rotationDeg = face.rotationDeg
    }

    private static let keys: Set<String> = [
        "timestampMs", "centerX", "centerY", "width", "height", "rotationDeg", "confidence", "source",
    ]

    static func decode(_ value: JSONValue, path: String) throws -> Keyframe {
        let fields = try JSONFields(value, path: path)
        try fields.rejectUnknownFields(declared: keys)
        let timestamp = try fields.requireInt("timestampMs", min: 0, max: Int64(ProjectSchema.Bounds.durationMsMax))
        let face = try FaceRect(
            centerX: fields.requireDouble("centerX", min: ProjectSchema.Bounds.centerMin, max: ProjectSchema.Bounds.centerMax),
            centerY: fields.requireDouble("centerY", min: ProjectSchema.Bounds.centerMin, max: ProjectSchema.Bounds.centerMax),
            width: fields.requireDouble("width", min: ProjectSchema.Bounds.faceSizeMin, max: ProjectSchema.Bounds.faceSizeMax),
            height: fields.requireDouble("height", min: ProjectSchema.Bounds.faceSizeMin, max: ProjectSchema.Bounds.faceSizeMax),
            rotationDeg: fields.optionalDouble("rotationDeg", min: ProjectSchema.Bounds.rotationMin, max: ProjectSchema.Bounds.rotationMax) ?? 0,
            confidence: fields.requireDouble("confidence", min: ProjectSchema.Bounds.confidenceMin, max: ProjectSchema.Bounds.confidenceMax)
        )
        let sourceRaw = try fields.requireEnum("source", allowed: ProjectSchema.keyframeSources)
        guard let source = KeyframeSource(rawValue: sourceRaw) else {
            throw ProjectCodingError.invalidPattern(path: "\(path).source", pattern: "keyframeSource")
        }
        return try Keyframe(timestampMs: timestamp, face: face, source: source)
    }

    func encode() -> JSONValue {
        var object: [String: JSONValue] = [
            "timestampMs": .number(Double(timestampMs)),
            "centerX": .number(centerX),
            "centerY": .number(centerY),
            "width": .number(width),
            "height": .number(height),
            "confidence": .number(confidence),
            "source": .string(source.rawValue),
        ]
        // 与 FaceRect 同一规则：0 表示正立，省略以减小体积并保持两端输出可比
        if rotationDeg != 0 { object["rotationDeg"] = .number(rotationDeg) }
        return .object(object)
    }
}

/// 动态照片里的人脸轨迹。
///
/// 轨迹只回答"这个人的脸在第几毫秒出现在画面的哪里"，不回答"这是谁"。
/// 身份关联全靠"不跨人"的策略保证：宁可断开轨迹（用户能修），也不把头像贴到别人脸上。
struct FaceTrack: Equatable {
    let interpolation: Interpolation
    let source: KeyframeSource
    /// 封面对应的时间点：封面帧的 `PersonSlot.coverFace` 与这里的插值结果应该一致。
    let anchorTimestampMs: Int64
    /// 按 timestampMs 升序且唯一。
    let keyframes: [Keyframe]
    /// 不可靠区间，闭区间 `[startMs, endMs]`。UI 必须显式提示，不能假装准确。
    let uncertainRangesMs: [ClosedRange<Int64>]

    init(
        interpolation: Interpolation = .linear,
        source: KeyframeSource = .automatic,
        anchorTimestampMs: Int64,
        keyframes: [Keyframe],
        uncertainRangesMs: [ClosedRange<Int64>] = []
    ) throws {
        guard !keyframes.isEmpty else { throw ProjectCodingError.emptyCollection(path: "track.keyframes") }
        guard keyframes.count <= ProjectSchema.Bounds.keyframesMax else {
            throw ProjectCodingError.limitExceeded(path: "track.keyframes", limit: ProjectSchema.Bounds.keyframesMax)
        }
        guard uncertainRangesMs.count <= ProjectSchema.Bounds.uncertainRangesMax else {
            throw ProjectCodingError.limitExceeded(path: "track.uncertainRangesMs", limit: ProjectSchema.Bounds.uncertainRangesMax)
        }
        guard anchorTimestampMs >= 0, anchorTimestampMs <= Int64(ProjectSchema.Bounds.durationMsMax) else {
            throw ProjectCodingError.outOfRange(path: "track.anchorTimestampMs", value: "\(anchorTimestampMs)", min: 0, max: Double(ProjectSchema.Bounds.durationMsMax))
        }
        let sorted = keyframes.sorted { $0.timestampMs < $1.timestampMs }
        // "关键帧按 timestampMs 升序、唯一"（docs/CONTRACTS.md）。模型层直接规范化，
        // 解码时也走这里，所以读进来的乱序文件会被纠正而不是让插值翻车。
        for index in 1..<max(sorted.count, 1) where sorted[index].timestampMs == sorted[index - 1].timestampMs {
            throw ProjectCodingError.invariant("track 存在重复时间戳的关键帧：\(sorted[index].timestampMs)ms")
        }
        self.interpolation = interpolation
        self.source = source
        self.anchorTimestampMs = anchorTimestampMs
        self.keyframes = sorted
        self.uncertainRangesMs = uncertainRangesMs.sorted { $0.lowerBound < $1.lowerBound }
    }

    private static let keys: Set<String> = [
        "interpolation", "source", "anchorTimestampMs", "keyframes", "uncertainRangesMs",
    ]

    static func decode(_ value: JSONValue, path: String) throws -> FaceTrack {
        let fields = try JSONFields(value, path: path)
        try fields.rejectUnknownFields(declared: keys)
        let interpolationRaw = try fields.requireEnum("interpolation", allowed: ProjectSchema.interpolations)
        guard let interpolation = Interpolation(rawValue: interpolationRaw) else {
            throw ProjectCodingError.invalidPattern(path: "\(path).interpolation", pattern: "interpolation")
        }
        let sourceRaw = try fields.requireEnum("source", allowed: ProjectSchema.keyframeSources)
        guard let source = KeyframeSource(rawValue: sourceRaw) else {
            throw ProjectCodingError.invalidPattern(path: "\(path).source", pattern: "keyframeSource")
        }
        let anchor = try fields.requireInt("anchorTimestampMs", min: 0, max: Int64(ProjectSchema.Bounds.durationMsMax))
        let keyframeValues = try fields.requireArray("keyframes", maxItems: ProjectSchema.Bounds.keyframesMax, nonEmpty: true)
        let keyframes = try keyframeValues.enumerated().map { index, item in
            try Keyframe.decode(item, path: "\(path).keyframes[\(index)]")
        }
        var ranges: [ClosedRange<Int64>] = []
        if fields.has("uncertainRangesMs"), case .array(let rangeValues)? = fields.member("uncertainRangesMs") {
            guard rangeValues.count <= ProjectSchema.Bounds.uncertainRangesMax else {
                throw ProjectCodingError.limitExceeded(path: "\(path).uncertainRangesMs", limit: ProjectSchema.Bounds.uncertainRangesMax)
            }
            for (index, item) in rangeValues.enumerated() {
                guard case .array(let pair) = item, pair.count == 2,
                      let start = pair[0].integer, let end = pair[1].integer else {
                    throw ProjectCodingError.wrongType(path: "\(path).uncertainRangesMs[\(index)]", expected: "[startMs, endMs]", actual: item.typeName)
                }
                guard start >= 0, end >= 0 else {
                    throw ProjectCodingError.outOfRange(path: "\(path).uncertainRangesMs[\(index)]", value: "\(start)…\(end)", min: 0, max: nil)
                }
                ranges.append(min(start, end)...max(start, end))
            }
        }
        return try FaceTrack(
            interpolation: interpolation, source: source, anchorTimestampMs: anchor,
            keyframes: keyframes, uncertainRangesMs: ranges
        )
    }

    func encode() -> JSONValue {
        .object([
            "interpolation": .string(interpolation.rawValue),
            "source": .string(source.rawValue),
            "anchorTimestampMs": .number(Double(anchorTimestampMs)),
            "keyframes": .array(keyframes.map { $0.encode() }),
            "uncertainRangesMs": .array(uncertainRangesMs.map { range in
                .array([.number(Double(range.lowerBound)), .number(Double(range.upperBound))])
            }),
        ])
    }

    /// 该时刻是否落在"不可靠区间"内（UI 据此显示黄色提示、状态置为 trackingUncertain）。
    func isUncertain(at timeMs: Int64) -> Bool {
        uncertainRangesMs.contains { timeMs >= $0.lowerBound && timeMs <= $0.upperBound }
    }

    func replacing(source: KeyframeSource, keyframes: [Keyframe], uncertainRangesMs: [ClosedRange<Int64>]) throws -> FaceTrack {
        try FaceTrack(
            interpolation: interpolation, source: source, anchorTimestampMs: anchorTimestampMs,
            keyframes: keyframes, uncertainRangesMs: uncertainRangesMs
        )
    }
}
