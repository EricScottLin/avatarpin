import Foundation

/// 自动定位参数：**头像直径 = 脸框宽度 × scale**，默认 1.15。
///
/// 为什么是"相对脸宽"而不是"屏幕像素"：同一份工程要在三端、任意分辨率下得到同样的
/// 相对位置，只有归一化几何能做到；屏幕尺寸、导出分辨率都只影响最后的缩放。
struct AutoPlacement: Equatable {
    /// 蓝图约定的默认系数（`web/src/geometry.mjs`、`AvatarGeometry.kt`、这里三处必须相同）。
    static let defaultScale = 1.15

    let scale: Double
    let offsetX: Double
    let offsetY: Double
    /// 用户锁定过的直径（归一化到画布宽度）；nil 表示继续跟随脸宽。
    let lockedDiameter: Double?

    init(scale: Double = AutoPlacement.defaultScale, offsetX: Double = 0, offsetY: Double = 0, lockedDiameter: Double? = nil) throws {
        self.scale = try ModelValidation.requireRange(scale, path: "placement.auto.scale", min: ProjectSchema.Bounds.scaleMin, max: ProjectSchema.Bounds.scaleMax)
        self.offsetX = try ModelValidation.requireRange(offsetX, path: "placement.auto.offsetX", min: -1, max: 1)
        self.offsetY = try ModelValidation.requireRange(offsetY, path: "placement.auto.offsetY", min: -1, max: 1)
        if let lockedDiameter {
            _ = try ModelValidation.requireRange(
                lockedDiameter, path: "placement.auto.lockedDiameter",
                min: ProjectSchema.Bounds.lockedDiameterMin, max: ProjectSchema.Bounds.lockedDiameterMax
            )
        }
        self.lockedDiameter = lockedDiameter
    }

    private static let keys: Set<String> = ["scale", "offsetX", "offsetY", "lockedDiameter"]

    static func decode(_ value: JSONValue, path: String) throws -> AutoPlacement {
        let fields = try JSONFields(value, path: path)
        try fields.rejectUnknownFields(declared: keys)
        return try AutoPlacement(
            scale: fields.requireDouble("scale", min: ProjectSchema.Bounds.scaleMin, max: ProjectSchema.Bounds.scaleMax),
            offsetX: fields.requireDouble("offsetX", min: -1, max: 1),
            offsetY: fields.requireDouble("offsetY", min: -1, max: 1),
            lockedDiameter: fields.optionalDouble("lockedDiameter", min: ProjectSchema.Bounds.lockedDiameterMin, max: ProjectSchema.Bounds.lockedDiameterMax)
        )
    }

    func encode() -> JSONValue {
        var object: [String: JSONValue] = [
            "scale": .number(scale),
            "offsetX": .number(offsetX),
            "offsetY": .number(offsetY),
        ]
        // "未锁定"与 null 语义相同，省略即可（契约允许，Android 端同样省略）
        if let lockedDiameter { object["lockedDiameter"] = .number(lockedDiameter) }
        return .object(object)
    }

    func with(scale: Double? = nil, offsetX: Double? = nil, offsetY: Double? = nil,
              lockedDiameter: Double?? = nil) throws -> AutoPlacement {
        try AutoPlacement(
            scale: scale ?? self.scale,
            offsetX: offsetX ?? self.offsetX,
            offsetY: offsetY ?? self.offsetY,
            lockedDiameter: lockedDiameter ?? self.lockedDiameter
        )
    }
}

/// 用户手动修正。
///
/// **只要 manual 非 nil，任何自动重算（重新检测、重新跟踪）都不得覆盖它。**
/// 这是"用户说了算"的落库形式：自动结果可以随便变，manual 只在用户主动拖动/缩放/旋转
/// 或点击"恢复自动位置"时才变。
struct ManualPlacement: Equatable {
    let scale: Double
    let offsetX: Double
    let offsetY: Double
    let rotationDeg: Double

    init(scale: Double, offsetX: Double, offsetY: Double, rotationDeg: Double = 0) throws {
        self.scale = try ModelValidation.requireRange(scale, path: "placement.manual.scale", min: ProjectSchema.Bounds.scaleMin, max: ProjectSchema.Bounds.scaleMax)
        self.offsetX = try ModelValidation.requireRange(offsetX, path: "placement.manual.offsetX", min: -1, max: 1)
        self.offsetY = try ModelValidation.requireRange(offsetY, path: "placement.manual.offsetY", min: -1, max: 1)
        self.rotationDeg = try ModelValidation.requireRange(rotationDeg, path: "placement.manual.rotationDeg", min: ProjectSchema.Bounds.rotationMin, max: ProjectSchema.Bounds.rotationMax)
    }

    private static let keys: Set<String> = ["scale", "offsetX", "offsetY", "rotationDeg"]

    static func decode(_ value: JSONValue, path: String) throws -> ManualPlacement {
        let fields = try JSONFields(value, path: path)
        try fields.rejectUnknownFields(declared: keys)
        return try ManualPlacement(
            scale: fields.requireDouble("scale", min: ProjectSchema.Bounds.scaleMin, max: ProjectSchema.Bounds.scaleMax),
            offsetX: fields.requireDouble("offsetX", min: -1, max: 1),
            offsetY: fields.requireDouble("offsetY", min: -1, max: 1),
            rotationDeg: fields.optionalDouble("rotationDeg", min: ProjectSchema.Bounds.rotationMin, max: ProjectSchema.Bounds.rotationMax) ?? 0
        )
    }

    func encode() -> JSONValue {
        // 契约里 manual 的 rotationDeg 是可选字段；0 表示"没转"，与 Android 端一致直接写出 0 也无害，
        // 但为了两端字节可比，这里与 FaceRect 采用同一规则：0 省略。
        var object: [String: JSONValue] = [
            "scale": .number(scale),
            "offsetX": .number(offsetX),
            "offsetY": .number(offsetY),
        ]
        if rotationDeg != 0 { object["rotationDeg"] = .number(rotationDeg) }
        return .object(object)
    }
}

/// 一个头像的最终放置参数（自动 + 可选的手动修正）。
struct Placement: Equatable {
    let auto: AutoPlacement
    let manual: ManualPlacement?

    init(auto: AutoPlacement = try! AutoPlacement(), manual: ManualPlacement? = nil) {
        self.auto = auto
        self.manual = manual
    }

    var isManual: Bool { manual != nil }

    /// 给几何计算用的"有效参数"：手动存在时手动参数全面接管（手动位置永远优先于自动）。
    var effective: Effective {
        guard let manual else {
            return Effective(scale: auto.scale, offsetX: auto.offsetX, offsetY: auto.offsetY,
                             lockedDiameter: auto.lockedDiameter, rotationDeg: 0, isManual: false)
        }
        return Effective(scale: manual.scale, offsetX: manual.offsetX, offsetY: manual.offsetY,
                         lockedDiameter: auto.lockedDiameter, rotationDeg: manual.rotationDeg, isManual: true)
    }

    /// 有效参数（与 `AvatarGeometry.EffectivePlacement` 同义，可互相赋值）。
    struct Effective {
        var scale: Double
        var offsetX: Double
        var offsetY: Double
        var lockedDiameter: Double?
        var rotationDeg: Double
        var isManual: Bool
    }

    private static let keys: Set<String> = ["auto", "manual"]

    static func decode(_ value: JSONValue, path: String) throws -> Placement {
        let fields = try JSONFields(value, path: path)
        try fields.rejectUnknownFields(declared: keys)
        let auto = try fields.requireObject("auto").flatMap { try AutoPlacement.decode($0.rawValue, path: $0.path) }
        let manual: ManualPlacement?
        if let manualFields = try fields.optionalObject("manual") {
            manual = try ManualPlacement.decode(manualFields.rawValue, path: manualFields.path)
        } else {
            manual = nil
        }
        return Placement(auto: auto, manual: manual)
    }

    func encode() -> JSONValue {
        // 契约里 `manual` 是 required 的（oneOf: null | object），所以必须显式写 null。
        .object([
            "auto": auto.encode(),
            "manual": manual?.encode() ?? .null,
        ])
    }
}

/// 头像容器的样式。
struct StickerStyle: Equatable {
    enum Shape: String, CaseIterable {
        case circle
        case original
    }

    /// 设计稿默认值：白色 0.4% 画布宽的细边——让头像在深色/浅色背景上都清楚，
    /// 又不至于像"贴纸边框"那样抢戏。
    static let defaultBorderWidth = 0.004
    static let defaultBorderColor = "#FFFFFF"

    let shape: Shape
    /// 相对画布宽度（与直径同一口径，缩放时描边不会变粗变细）。
    let borderWidth: Double
    let borderColor: String

    init(shape: Shape = .circle, borderWidth: Double = StickerStyle.defaultBorderWidth,
         borderColor: String = StickerStyle.defaultBorderColor) throws {
        self.shape = shape
        self.borderWidth = try ModelValidation.requireRange(
            borderWidth, path: "style.borderWidth", min: ProjectSchema.Bounds.borderWidthMin, max: ProjectSchema.Bounds.borderWidthMax
        )
        try ModelValidation.validateHexColor(borderColor, path: "style.borderColor")
        self.borderColor = borderColor
    }

    private static let keys: Set<String> = ["shape", "borderWidth", "borderColor"]

    static func decode(_ value: JSONValue, path: String) throws -> StickerStyle {
        let fields = try JSONFields(value, path: path)
        try fields.rejectUnknownFields(declared: keys)
        let shapeRaw = try fields.optionalString("shape") ?? Shape.circle.rawValue
        guard let shape = Shape(rawValue: shapeRaw) else {
            throw ProjectCodingError.invalidPattern(path: "\(path).shape", pattern: ProjectSchema.shapes.joined(separator: "|"))
        }
        let width = try fields.optionalDouble("borderWidth", min: ProjectSchema.Bounds.borderWidthMin, max: ProjectSchema.Bounds.borderWidthMax)
            ?? StickerStyle.defaultBorderWidth
        let color = try fields.optionalString("borderColor") ?? StickerStyle.defaultBorderColor
        return try StickerStyle(shape: shape, borderWidth: width, borderColor: color)
    }

    func encode() -> JSONValue {
        .object([
            "shape": .string(shape.rawValue),
            "borderWidth": .number(borderWidth),
            "borderColor": .string(borderColor),
        ])
    }

    /// `#RRGGBB` → (r, g, b)，0…1。渲染层用；解析失败时退回白色（默认样式），不抛错。
    var rgbComponents: (r: Double, g: Double, b: Double) {
        let hex = borderColor.hasPrefix("#") ? String(borderColor.dropFirst()) : borderColor
        guard hex.count == 6, let value = UInt32(hex, radix: 16) else { return (1, 1, 1) }
        return (
            Double((value >> 16) & 0xFF) / 255.0,
            Double((value >> 8) & 0xFF) / 255.0,
            Double(value & 0xFF) / 255.0
        )
    }
}

/// 人物槽位状态。
enum SlotStatus: String, CaseIterable {
    /// 检测到但没分配头像 —— **导出时绝不覆盖**。
    case unassigned
    /// 有头像、定位可用。
    case ready
    /// 脸太小 / 置信度低 / 身份不确定：要用户在 UI 里确认。
    case needsReview
    /// 动态照片某段轨迹不可靠（`uncertainRangesMs` 非空）。
    case trackingUncertain

    /// 是否会真正画出贴纸。注意：`needsReview` 仍然画——用户已经选过头像，
    /// 只是提醒他看一眼；`unassigned` 与 `trackingUncertain` 不画（宁可不贴，不能贴错）。
    var isExportable: Bool { self == .ready || self == .needsReview }
}

/// 关键帧来源。
enum KeyframeSource: String, CaseIterable {
    case automatic
    /// 用户修正：优先级最高，自动重算不得覆盖。
    case userCorrection
}

/// 轨迹插值方式。
enum Interpolation: String, CaseIterable {
    /// 两帧之间线性插值（默认，画面平滑）。
    case linear
    /// 保持左侧关键帧（"保护优先"：宁可不动，也不要在遮挡时乱跑）。
    case held
}
