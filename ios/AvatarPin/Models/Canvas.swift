import Foundation

/// 画布：**已应用 EXIF / 视频旋转之后**的像素尺寸。
///
/// 为什么必须记录"已应用方向后的尺寸"：手机拍的照片像素往往是横着存的，
/// 靠 EXIF 方向标记竖过来。所有归一化坐标（0…1）都基于"用户看到的画面"，
/// 如果画布用原始像素尺寸，竖着的人脸会被贴到画面外。
struct Canvas: Equatable {
    enum Orientation: String, CaseIterable {
        case up
        case right
        case down
        case left

        /// 从 EXIF 方向值（1…8）映射到"顺时针旋转多少"。
        /// 镜像方向（2/4/5/7）在 iPhone 上几乎不会出现在 Photos 资源里，
        /// 这里与 Android 端保持一致：按旋转处理、不额外做水平翻转。
        init(exifOrientation: Int) {
            switch exifOrientation {
            case 3, 4: self = .down
            case 5, 6, 7: self = .right
            case 8: self = .left
            default: self = .up
            }
        }

        /// 该方向下宽高是否互换。
        var swapsDimensions: Bool { self == .right || self == .left }
    }

    let orientation: Orientation
    let width: Int
    let height: Int

    init(orientation: Orientation, width: Int, height: Int) throws {
        guard width >= ProjectSchema.Bounds.canvasSideMin, width <= ProjectSchema.Bounds.canvasSideMax else {
            throw ProjectCodingError.outOfRange(
                path: "canvas.width", value: "\(width)",
                min: Double(ProjectSchema.Bounds.canvasSideMin), max: Double(ProjectSchema.Bounds.canvasSideMax)
            )
        }
        guard height >= ProjectSchema.Bounds.canvasSideMin, height <= ProjectSchema.Bounds.canvasSideMax else {
            throw ProjectCodingError.outOfRange(
                path: "canvas.height", value: "\(height)",
                min: Double(ProjectSchema.Bounds.canvasSideMin), max: Double(ProjectSchema.Bounds.canvasSideMax)
            )
        }
        self.orientation = orientation
        self.width = width
        self.height = height
    }

    /// 宽高比（预览布局用）。
    var aspectRatio: Double { Double(width) / Double(height) }

    /// 仅用于"已由像素尺寸保证合法"的场合（例如解码得到的图像尺寸、文件头读到的尺寸）。
    /// 仍会夹到契约允许的范围，避免把 70000px 的畸形文件写进工程。
    static func unchecked(width: Int, height: Int) -> Canvas {
        Canvas(
            validatedOrientation: .up,
            validatedWidth: min(max(width, ProjectSchema.Bounds.canvasSideMin), ProjectSchema.Bounds.canvasSideMax),
            validatedHeight: min(max(height, ProjectSchema.Bounds.canvasSideMin), ProjectSchema.Bounds.canvasSideMax)
        )
    }

    private init(validatedOrientation orientation: Orientation, validatedWidth width: Int, validatedHeight height: Int) {
        self.orientation = orientation
        self.width = width
        self.height = height
    }

    // MARK: 编解码

    private static let keys: Set<String> = ["orientation", "width", "height"]

    static func decode(_ value: JSONValue, path: String) throws -> Canvas {
        let fields = try JSONFields(value, path: path)
        try fields.rejectUnknownFields(declared: keys)
        let orientationRaw = try fields.requireEnum("orientation", allowed: ProjectSchema.orientations)
        let width = try fields.requireInt(
            "width", min: Int64(ProjectSchema.Bounds.canvasSideMin), max: Int64(ProjectSchema.Bounds.canvasSideMax)
        )
        let height = try fields.requireInt(
            "height", min: Int64(ProjectSchema.Bounds.canvasSideMin), max: Int64(ProjectSchema.Bounds.canvasSideMax)
        )
        guard let orientation = Orientation(rawValue: orientationRaw) else {
            throw ProjectCodingError.invalidPattern(path: "\(path).orientation", pattern: "orientation")
        }
        return try Canvas(orientation: orientation, width: Int(width), height: Int(height))
    }

    func encode() -> JSONValue {
        .object([
            "orientation": .string(orientation.rawValue),
            "width": .number(Double(width)),
            "height": .number(Double(height)),
        ])
    }
}

/// 来源素材的结构性信息。
///
/// 只保存**可公开的容器信息**（种类、是否动态、时长、有没有声音），
/// 不保存文件名、相册标识符或任何能定位到原片的句柄——这正是 `x-forbiddenKeys` 的用意。
struct SourceInfo: Equatable {
    enum Kind: String, CaseIterable {
        case photo
        case livePhoto
        case motionPhoto
    }

    /// 来源格式家族（与 `contracts/export-capabilities.json` 的 `family` 字段同名）。
    enum FormatFamily: String, CaseIterable {
        case appleLivePhoto
        case standardMotionPhoto
        case legacyMotionPhoto
        case pairedFiles
        case vendorUnknown
        case stillImage
    }

    let kind: Kind
    let isMotionPhoto: Bool
    let formatFamily: FormatFamily
    /// 视频时长（毫秒）。静态照片为 nil。
    let durationMs: Int64?
    /// 封面帧对应的时间点（毫秒）——轨迹的锚点。
    let coverTimestampMs: Int64?
    let hasAudio: Bool

    init(
        kind: Kind,
        isMotionPhoto: Bool,
        formatFamily: FormatFamily = .stillImage,
        durationMs: Int64? = nil,
        coverTimestampMs: Int64? = nil,
        hasAudio: Bool = false
    ) throws {
        let maxDuration = Int64(ProjectSchema.Bounds.durationMsMax)
        if let durationMs, durationMs < 0 || durationMs > maxDuration {
            throw ProjectCodingError.outOfRange(path: "source.durationMs", value: "\(durationMs)", min: 0, max: Double(maxDuration))
        }
        if let coverTimestampMs, coverTimestampMs < 0 || coverTimestampMs > maxDuration {
            throw ProjectCodingError.outOfRange(path: "source.coverTimestampMs", value: "\(coverTimestampMs)", min: 0, max: Double(maxDuration))
        }
        self.kind = kind
        self.isMotionPhoto = isMotionPhoto
        self.formatFamily = formatFamily
        self.durationMs = durationMs
        self.coverTimestampMs = coverTimestampMs
        self.hasAudio = hasAudio
    }

    /// 静态照片来源的便捷构造。
    static func still(family: FormatFamily = .stillImage) throws -> SourceInfo {
        try SourceInfo(kind: .photo, isMotionPhoto: false, formatFamily: family)
    }

    /// iOS Live Photo 来源：声音可选，时长来自 AVAsset。
    static func appleLivePhoto(durationMs: Int64?, coverTimestampMs: Int64?, hasAudio: Bool) throws -> SourceInfo {
        try SourceInfo(
            kind: .livePhoto,
            isMotionPhoto: true,
            formatFamily: .appleLivePhoto,
            durationMs: durationMs,
            coverTimestampMs: coverTimestampMs,
            hasAudio: hasAudio
        )
    }

    /// 仅用于"已校验过"的场合（例如 UI 里的占位来源、导出能力查询）。
    /// 调用方必须保证 `kind` 与 `isMotionPhoto` 自洽，否则会在 `AvatarPinProject` 构造时抛错。
    static func unchecked(
        kind: Kind, isMotionPhoto: Bool, formatFamily: FormatFamily,
        durationMs: Int64?, coverTimestampMs: Int64?, hasAudio: Bool
    ) -> SourceInfo {
        SourceInfo(
            validatedKind: kind, isMotionPhoto: isMotionPhoto, formatFamily: formatFamily,
            durationMs: durationMs, coverTimestampMs: coverTimestampMs, hasAudio: hasAudio
        )
    }

    private init(
        validatedKind kind: Kind, isMotionPhoto: Bool, formatFamily: FormatFamily,
        durationMs: Int64?, coverTimestampMs: Int64?, hasAudio: Bool
    ) {
        self.kind = kind
        self.isMotionPhoto = isMotionPhoto
        self.formatFamily = formatFamily
        self.durationMs = durationMs
        self.coverTimestampMs = coverTimestampMs
        self.hasAudio = hasAudio
    }

    /// `source.kind` 与 `isMotionPhoto` 必须自洽：photo ⇔ false，livePhoto/motionPhoto ⇔ true。
    /// 否则导出器可能对一张静态图走动态导出路径（或反过来），用户会拿到"不能播放的动态照片"。
    var isSelfConsistent: Bool {
        switch kind {
        case .photo: return !isMotionPhoto
        case .livePhoto, .motionPhoto: return isMotionPhoto
        }
    }

    // MARK: 编解码

    private static let keys: Set<String> = [
        "kind", "isMotionPhoto", "durationMs", "coverTimestampMs", "hasAudio", "formatFamily",
    ]

    static func decode(_ value: JSONValue, path: String) throws -> SourceInfo {
        let fields = try JSONFields(value, path: path)
        try fields.rejectUnknownFields(declared: keys)
        let kindRaw = try fields.requireEnum("kind", allowed: ProjectSchema.sourceKinds)
        guard let kind = try Kind(rawValue: kindRaw) else {
            throw ProjectCodingError.invalidPattern(path: "\(path).kind", pattern: "sourceKind")
        }
        let isMotion = try fields.requireBool("isMotionPhoto")
        let familyRaw = try fields.optionalString("formatFamily").map {
            guard ProjectSchema.formatFamilies.contains($0) else {
                throw ProjectCodingError.invalidPattern(path: "\(path).formatFamily", pattern: "formatFamily")
            }
            return $0
        }
        let family = familyRaw.flatMap(FormatFamily.init(rawValue:)) ?? (kind == .photo ? .stillImage : .vendorUnknown)
        let duration = try fields.optionalInt("durationMs", min: 0, max: Int64(ProjectSchema.Bounds.durationMsMax))
        let cover = try fields.optionalInt("coverTimestampMs", min: 0, max: Int64(ProjectSchema.Bounds.durationMsMax))
        let hasAudio = try fields.optionalBool("hasAudio") ?? false
        let info = try SourceInfo(
            kind: kind,
            isMotionPhoto: isMotion,
            formatFamily: family,
            durationMs: duration,
            coverTimestampMs: cover,
            hasAudio: hasAudio
        )
        guard info.isSelfConsistent else {
            throw ProjectCodingError.invariant("source.kind=\(kind.rawValue) 与 isMotionPhoto=\(isMotion) 冲突")
        }
        return info
    }

    func encode() -> JSONValue {
        var object: [String: JSONValue] = [
            "kind": .string(kind.rawValue),
            "isMotionPhoto": .bool(isMotionPhoto),
            "formatFamily": .string(formatFamily.rawValue),
        ]
        // 可选字段为 nil 时不落盘（契约允许省略；写 null 会让文件在多端往返时膨胀）
        if let durationMs { object["durationMs"] = .number(Double(durationMs)) }
        if let coverTimestampMs { object["coverTimestampMs"] = .number(Double(coverTimestampMs)) }
        // `hasAudio` 与契约示例一致：静态照片也显式写 false（Android 端同样如此，保持两端字节布局可比）
        object["hasAudio"] = .bool(hasAudio)
        return .object(object)
    }
}

/// 归一化人脸框。坐标系：已应用方向后的画面，原点左上，0…1。
///
/// 注意：这里保存的是**"一张脸在画面里的位置与大小"**，不是"这张脸是谁"。
/// 它不含 embedding / 特征点 / 姓名，所以即使工程文件被分享，也无法据此识别身份
/// （见 docs/attachments/04 的置信度与隐私规则）。
struct FaceRect: Equatable {
    let centerX: Double
    let centerY: Double
    let width: Double
    let height: Double
    /// 顺时针角度，-180…180；0 表示正立（写出时省略）。
    let rotationDeg: Double
    /// 检测质量，0…1。**不是**身份置信度。
    let confidence: Double

    init(
        centerX: Double,
        centerY: Double,
        width: Double,
        height: Double,
        rotationDeg: Double = 0,
        confidence: Double = 0
    ) throws {
        self.centerX = try ModelValidation.quantized(
            ModelValidation.requireRange(centerX, path: "face.centerX", min: ProjectSchema.Bounds.centerMin, max: ProjectSchema.Bounds.centerMax),
            path: "face.centerX"
        )
        self.centerY = try ModelValidation.quantized(
            ModelValidation.requireRange(centerY, path: "face.centerY", min: ProjectSchema.Bounds.centerMin, max: ProjectSchema.Bounds.centerMax),
            path: "face.centerY"
        )
        self.width = try ModelValidation.quantized(
            ModelValidation.requireRange(width, path: "face.width", min: ProjectSchema.Bounds.faceSizeMin, max: ProjectSchema.Bounds.faceSizeMax),
            path: "face.width"
        )
        self.height = try ModelValidation.quantized(
            ModelValidation.requireRange(height, path: "face.height", min: ProjectSchema.Bounds.faceSizeMin, max: ProjectSchema.Bounds.faceSizeMax),
            path: "face.height"
        )
        self.rotationDeg = try ModelValidation.quantized(
            ModelValidation.requireRange(rotationDeg, path: "face.rotationDeg", min: ProjectSchema.Bounds.rotationMin, max: ProjectSchema.Bounds.rotationMax),
            path: "face.rotationDeg"
        )
        self.confidence = try ModelValidation.quantized(
            ModelValidation.requireRange(confidence, path: "face.confidence", min: ProjectSchema.Bounds.confidenceMin, max: ProjectSchema.Bounds.confidenceMax),
            path: "face.confidence"
        )
    }

    /// 面积（用于 zIndex 排序：小脸贴在最上层）。
    var area: Double { width * height }

    /// 检测器输出的"脏"数据 → 合法人脸框。
    ///
    /// Vision 在个别设备/极端构图下可能给出中心略微越界或宽高为 0 的框；
    /// 与其让整个导入失败，不如把它**夹取到合法范围**并保留下来——
    /// 夹取后的框仍会走 `needsReview` 流程让用户确认，不会悄悄贴歪。
    static func clamped(
        centerX: Double,
        centerY: Double,
        width: Double,
        height: Double,
        rotationDeg: Double = 0,
        confidence: Double = 0
    ) -> FaceRect {
        // 兜底值：检测失败时给一个"明显需要复核"的小框，而不是 0 尺寸（会被契约拒绝）
        let safeWidth = width.isFinite ? min(max(width, ProjectSchema.Bounds.faceSizeMin), 1) : ProjectSchema.Bounds.faceSizeMin
        let safeHeight = height.isFinite ? min(max(height, ProjectSchema.Bounds.faceSizeMin), 1) : ProjectSchema.Bounds.faceSizeMin
        let safeConfidence = confidence.isFinite ? min(max(confidence, 0), 1) : 0
        let clampedX = centerX.isFinite ? min(max(centerX, 0), 1) : 0.5
        let clampedY = centerY.isFinite ? min(max(centerY, 0), 1) : 0.5
        let clampedRotation = rotationDeg.isFinite ? min(max(rotationDeg, -180), 180) : 0
        // 构造器仍可能因量化抛错，这里用 `try?` + 最终兜底保证函数总返回合法值
        if let rect = try? FaceRect(
            centerX: clampedX, centerY: clampedY, width: safeWidth, height: safeHeight,
            rotationDeg: clampedRotation, confidence: safeConfidence
        ) {
            return rect
        }
        // 理论上不可达；即便到达也必须返回契约合法值，否则整份工程都写不出去
        return FaceRect.unchecked(centerX: 0.5, centerY: 0.5, width: 0.03, height: 0.04, rotationDeg: 0, confidence: 0)
    }

    /// 仅用于"已经保证合法"的场景（例如上面的兜底）。绕过校验，因此是 internal。
    static func unchecked(
        centerX: Double, centerY: Double, width: Double, height: Double, rotationDeg: Double, confidence: Double
    ) -> FaceRect {
        FaceRect(validatedCenterX: centerX, validatedCenterY: centerY, validatedWidth: width, validatedHeight: height,
                 validatedRotation: rotationDeg, validatedConfidence: confidence)
    }

    private init(
        validatedCenterX centerX: Double, validatedCenterY centerY: Double,
        validatedWidth width: Double, validatedHeight height: Double,
        validatedRotation rotationDeg: Double, validatedConfidence confidence: Double
    ) {
        self.centerX = centerX
        self.centerY = centerY
        self.width = width
        self.height = height
        self.rotationDeg = rotationDeg
        self.confidence = confidence
    }

    // MARK: 编解码

    private static let keys: Set<String> = [
        "centerX", "centerY", "width", "height", "rotationDeg", "confidence",
    ]

    static func decode(_ value: JSONValue, path: String) throws -> FaceRect {
        let fields = try JSONFields(value, path: path)
        try fields.rejectUnknownFields(declared: keys)
        return try FaceRect(
            centerX: fields.requireDouble("centerX", min: ProjectSchema.Bounds.centerMin, max: ProjectSchema.Bounds.centerMax),
            centerY: fields.requireDouble("centerY", min: ProjectSchema.Bounds.centerMin, max: ProjectSchema.Bounds.centerMax),
            width: fields.requireDouble("width", min: ProjectSchema.Bounds.faceSizeMin, max: ProjectSchema.Bounds.faceSizeMax),
            height: fields.requireDouble("height", min: ProjectSchema.Bounds.faceSizeMin, max: ProjectSchema.Bounds.faceSizeMax),
            rotationDeg: fields.optionalDouble("rotationDeg", min: ProjectSchema.Bounds.rotationMin, max: ProjectSchema.Bounds.rotationMax) ?? 0,
            confidence: fields.requireDouble("confidence", min: ProjectSchema.Bounds.confidenceMin, max: ProjectSchema.Bounds.confidenceMax)
        )
    }

    func encode() -> JSONValue {
        var object: [String: JSONValue] = [
            "centerX": .number(centerX),
            "centerY": .number(centerY),
            "width": .number(width),
            "height": .number(height),
            "confidence": .number(confidence),
        ]
        // rotationDeg = 0 表示正立，与 Android 端一致：省略以保持两端输出可比
        if rotationDeg != 0 { object["rotationDeg"] = .number(rotationDeg) }
        return .object(object)
    }

    func with(centerX: Double? = nil, centerY: Double? = nil, width: Double? = nil, height: Double? = nil,
              rotationDeg: Double? = nil, confidence: Double? = nil) -> FaceRect {
        FaceRect(
            validatedCenterX: centerX ?? self.centerX,
            validatedCenterY: centerY ?? self.centerY,
            validatedWidth: width ?? self.width,
            validatedHeight: height ?? self.height,
            validatedRotation: rotationDeg ?? self.rotationDeg,
            validatedConfidence: confidence ?? self.confidence
        )
    }
}
