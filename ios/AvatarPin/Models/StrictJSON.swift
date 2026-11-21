import Foundation

/// 工程文件（`AvatarPinProject.json`）的"严格 JSON"底层工具。
///
/// 这里刻意**不使用** `JSONDecoder` 的 `keyDecodingStrategy` 或 `JSONSerialization`，
/// 而是自己维护一份 `[String: JSONValue]` 树，原因有三个：
///
/// 1. **契约是 `additionalProperties: false`**：未知字段必须报错，而 `Decodable` 默认
///    对未知字段静默忽略——那样一旦某端多写了一个 `path` 字段，两端就会在"看起来
///    能读"的状态下悄悄漂移。这里宁可让解码失败，也不接受来路不明的字段。
/// 2. **写出时必须精确控制"哪些字段省略"**：可选字段为 nil/0（例如 `rotationDeg == 0`）
///    时不落盘，避免同一份工程在两端反复读写后体积膨胀、diff 噪音变大。
/// 3. **整数与浮点必须分得清**：`width/height/zIndex/timestampMs` 是整数，
///    `0.5` 不能被当成 `Int64`。`JSONSerialization` 会把它们统一成 `NSNumber`，
///    判断类型时容易踩坑，所以这里用显式的 `JSONValue` 枚举。
///
/// 全部是纯 Swift（Foundation 之外无依赖），因此可以在 XCTest 里逐条断言。

// MARK: - Schema 不变量（与 contracts/avatarpin-project.schema.json 一一对应）

/// 工程协议里所有"魔法数字"的唯一来源。
///
/// `ios/scripts/check_project.py` 会从本文件与 schema 双向核对数值、枚举与键名，
/// 任何一端改动而另一端没跟上，静态校验就会失败。
enum ProjectSchema {
    /// 协议主版本。破坏性变更才 +1，新增可选字段保持同一版本。
    static let currentVersion = 1

    /// 归一化量的收敛精度：1e-6 ≈ 4K 画布下 0.004px，肉眼不可见，
    /// 但足以抹掉 JSON 往返带来的浮点抖动（0.1 + 0.2 之类）。
    static let quantizeDecimals = 6

    enum Bounds {
        static let centerMin = 0.0
        static let centerMax = 1.0
        static let faceSizeMin = 0.001
        static let faceSizeMax = 1.0
        static let confidenceMin = 0.0
        static let confidenceMax = 1.0
        static let rotationMin = -180.0
        static let rotationMax = 180.0
        static let scaleMin = 0.5
        static let scaleMax = 3.0
        static let lockedDiameterMin = 0.06
        static let lockedDiameterMax = 0.45
        static let borderWidthMin = 0.0
        static let borderWidthMax = 0.05
        static let canvasSideMin = 1
        static let canvasSideMax = 20000
        static let durationMsMax = 120_000
        static let zIndexMin = -1024
        static let zIndexMax = 1024
        static let displayOrderMin = 0
        static let displayOrderMax = 64
        static let peopleMax = 64
        static let stickersMax = 128
        static let keyframesMax = 512
        static let uncertainRangesMax = 128
        static let localRefMaxLength = 128
        static let pinnedToPersonIdMaxLength = 64
    }

    /// `$defs/canvas.properties.orientation.enum`
    static let orientations = ["up", "right", "down", "left"]

    /// `$defs/source.properties.kind.enum`
    static let sourceKinds = ["photo", "livePhoto", "motionPhoto"]

    /// `$defs/source.properties.formatFamily.enum`
    static let formatFamilies = [
        "appleLivePhoto", "standardMotionPhoto", "legacyMotionPhoto",
        "pairedFiles", "vendorUnknown", "stillImage",
    ]

    /// `$defs/keyframe.properties.source.enum`
    /// （`$defs/faceTrack.properties.source.enum` 与之取值相同，Schema 里是两份 enum）
    static let keyframeSources = ["automatic", "userCorrection"]

    /// `$defs/faceTrack.properties.interpolation.enum`
    static let interpolations = ["linear", "held"]

    /// `$defs/personSlot.properties.status.enum`
    static let personStatuses = ["unassigned", "ready", "needsReview", "trackingUncertain"]

    /// `$defs/style.properties.shape.enum`
    static let shapes = ["circle", "original"]

    /// `x-forbiddenKeys`：任何情况下都不得出现在工程文件里的键。
    ///
    /// 这些键代表"身份 / 位置 / 媒体句柄"——写进去就等于把隐私带进了可分享的文件。
    /// 之所以在**写出后**再扫一遍，是因为模型层可能从别的模块拿到一个脏字典；
    /// 宁可抛错，也不能让 `path`/`facePrint` 之类的键混进结果。
    static let forbiddenKeys: Set<String> = [
        "path", "filePath", "uri", "url", "assetIdentifier", "localIdentifier", "phAssetId",
        "gps", "latitude", "longitude", "location",
        "name", "personName", "faceVector", "embedding", "faceEmbedding", "descriptor",
        "cloudId", "email", "phone", "facePrint", "biometricTemplate",
    ]

    /// `avatarRef` 允许的三种不透明本地引用形式（`$defs/localRef.pattern`）。
    ///
    /// 故意不接受 `file://`、`content://`、`ph://` 或相册 UUID 之外的任何东西：
    /// 引用越"具体"，工程文件越容易被拿去定位用户的原始照片。
    static let localRefPattern = #"^(local-[A-Za-z0-9._-]+|uuid:[0-9a-fA-F-]{36}|asset:[0-9]{1,9})$"#

    /// `personSlot.id` / `sticker.id` 允许的形式。
    static let entityIdPattern =
        #"^([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}|uuid:[0-9a-fA-F-]{36})$"#

    /// `#RRGGBB`。
    static let hexColorPattern = #"^#[0-9A-Fa-f]{6}$"#
}

// MARK: - 错误

/// 解码/编码错误。错误信息**只包含字段路径与原因**，绝不拼接素材内容，
/// 否则错误日志本身就成了隐私泄露渠道（见 docs/PRIVACY.md）。
enum ProjectCodingError: Error, Equatable, CustomStringConvertible {
    case invalidJSON(String)
    case unknownField(path: String, key: String)
    case missingField(path: String, key: String)
    case wrongType(path: String, expected: String, actual: String)
    case outOfRange(path: String, value: String, min: Double?, max: Double?)
    case invalidPattern(path: String, pattern: String)
    case unsupportedVersion(Int)
    case limitExceeded(path: String, limit: Int)
    case emptyCollection(path: String)
    case forbiddenKey(path: String, key: String)
    case notNormalized(path: String, value: Double)
    case invariant(String)

    var description: String {
        switch self {
        case .invalidJSON(let reason):
            return "JSON 无效：\(reason)"
        case .unknownField(let path, let key):
            return "\(path.isEmpty ? "/" : path) 出现契约外字段「\(key)」"
        case .missingField(let path, let key):
            return "\(path.isEmpty ? "/" : path) 缺少必填字段「\(key)」"
        case .wrongType(let path, let expected, let actual):
            return "\(path) 类型错误：期望 \(expected)，实际 \(actual)"
        case .outOfRange(let path, let value, let min, let max):
            return "\(path) 超出范围：\(value)（允许 \(min.map(String.init) ?? "-∞")…\(max.map(String.init) ?? "∞")）"
        case .invalidPattern(let path, _):
            return "\(path) 格式不符合契约（\(pattern)）"
        case .unsupportedVersion(let version):
            return "不支持的 schemaVersion：\(version)"
        case .limitExceeded(let path, let limit):
            return "\(path) 超过数量上限 \(limit)"
        case .emptyCollection(let path):
            return "\(path) 不能为空"
        case .forbiddenKey(let path, let key):
            return "\(path) 出现禁止键「\(key)」"
        case .notNormalized(let path, let value):
            return "\(path) 的值 \(value) 无法收敛到 6 位小数"
        case .invariant(let message):
            return "模型不变量被破坏：\(message)"
        }
    }
}

// MARK: - JSON 值

/// 一个最小的 JSON 值树。
///
/// - `number` 保留 `Double`，但 `int(_:)` 只在"值本身是整数"时成功，
///   这样 `1.5` 永远不会被悄悄截断成 `1` 写进 `width` 字段。
/// - `object` 用 `[String: JSONValue]` 保存，顺序无关（JSON 对象本来无序）。
enum JSONValue: Equatable {
    case null
    case bool(Bool)
    case number(Double)
    case string(String)
    case array([JSONValue])
    case object([String: JSONValue])

    /// 解析 UTF-8 JSON 文本。拒绝尾随垃圾、重复键（`JSONSerialization` 默认会静默覆盖）。
    static func parse(_ data: Data) throws -> JSONValue {
        // 先自己扫一遍重复键：JSONSerialization 对重复键"后者胜"，会把本该报错的
        // 文件读成一份看起来正常的数据，这是跨端不一致的经典来源。
        try DuplicateKeyScanner.check(data)
        do {
            let object = try JSONSerialization.jsonObject(with: data, options: [.fragmentsAllowed])
            return JSONValue.fromFoundation(object)
        } catch let error as ProjectCodingError {
            throw error
        } catch {
            throw ProjectCodingError.invalidJSON(error.localizedDescription)
        }
    }

    /// 生成**确定性**的紧凑 JSON（键按字母序），便于测试与 diff。
    func serializedData() throws -> Data {
        try JSONSerialization.data(withJSONObject: foundationObject(), options: [.sortedKeys, .withoutEscapingSlashes])
    }

    func foundationObject() -> Any {
        switch self {
        case .null: return NSNull()
        case .bool(let value): return value
        case .number(let value): return value
        case .string(let value): return value
        case .array(let items): return items.map { $0.foundationObject() }
        case .object(let members):
            var out = [String: Any](minimumCapacity: members.count)
            for (key, value) in members { out[key] = value.foundationObject() }
            return out
        }
    }

    static func fromFoundation(_ any: Any) -> JSONValue {
        switch any {
        case is NSNull:
            return .null
        case let value as Bool:
            return .bool(value)
        case let value as NSNumber:
            // `true` 在 Foundation 里也是 NSNumber：先判 Bool 再判数值，避免布尔被读成 1。
            return .number(value.doubleValue)
        case let value as String:
            return .string(value)
        case let value as [Any]:
            return .array(value.map(JSONValue.fromFoundation))
        case let value as [String: Any]:
            var out = [String: JSONValue](minimumCapacity: value.count)
            for (key, item) in value { out[key] = JSONValue.fromFoundation(item) }
            return .object(out)
        default:
            return .null
        }
    }

    var typeName: String {
        switch self {
        case .null: return "null"
        case .bool: return "boolean"
        case .number: return "number"
        case .string: return "string"
        case .array: return "array"
        case .object: return "object"
        }
    }

    /// 只为"整数型"字段提供：`1.0000001` 这种浮点噪音一律视为类型错误，
    /// 绝不截断——截断会让越界值悄悄变成合法值。
    var integer: Int64? {
        guard case .number(let value) = self, value.isFinite, value.rounded() == value,
              abs(value) <= 9_007_199_254_740_992 else { return nil }
        return Int64(value)
    }
}

/// 扫描 JSON 文本里的重复键。
///
/// 实现方式是最小状态机：只跟踪对象上下文的键字符串，跳过字符串内容里的引号。
/// 这不是完整的 JSON 解析器（真正的解析仍交给 JSONSerialization），
/// 只负责"重复键必须报错"这一条契约外保证。
enum DuplicateKeyScanner {
    static func check(_ data: Data) throws {
        guard let text = String(data: data, encoding: .utf8) else {
            throw ProjectCodingError.invalidJSON("不是合法 UTF-8")
        }
        var stack: [[String: Void]] = []
        // 0 = 期待键或 `}`，1 = 期待冒号，2 = 期待值或 `,`
        var expectingKey = true
        var pendingKey = ""
        var index = text.startIndex
        while index < text.endIndex {
            let character = text[index]
            index = text.index(after: index)
            switch character {
            case "\"":
                var buffer = ""
                var escaped = false
                while index < text.endIndex {
                    let current = text[index]
                    index = text.index(after: index)
                    if escaped {
                        buffer.append(current)
                        escaped = false
                    } else if current == "\\" {
                        escaped = true
                    } else if current == "\"" {
                        break
                    } else {
                        buffer.append(current)
                    }
                }
                if expectingKey {
                    pendingKey = buffer
                    expectingKey = false
                }
            case "{":
                stack.append([:])
                expectingKey = true
            case "}":
                if !stack.isEmpty { stack.removeLast() }
                expectingKey = false
            case ":":
                guard var scope = stack.popLast() else { break }
                if scope.keys.contains(pendingKey) {
                    throw ProjectCodingError.invalidJSON("重复键「\(pendingKey)」")
                }
                scope[pendingKey] = ()
                stack.append(scope)
            case ",":
                if !stack.isEmpty { expectingKey = true }
            default:
                break
            }
        }
    }
}

// MARK: - 逐字段访问器

/// 只读的 JSON 对象视图：每个 `require*` 方法都同时完成"未知键 / 缺失 / 类型 / 范围"四件事。
///
/// 之所以把校验放在这里而不是各个模型的 `init` 里，是为了保证**同一套规则只写一遍**：
/// 以后新增字段，只要记得在这里加访问器，就不会出现"某个字段漏了范围校验"。
struct JSONFields {
    let path: String
    private var members: [String: JSONValue]

    init(_ value: JSONValue, path: String) throws {
        guard case .object(let members) = value else {
            throw ProjectCodingError.wrongType(path: path.isEmpty ? "/" : path, expected: "object", actual: value.typeName)
        }
        self.members = members
        self.path = path
    }

    /// 未知字段一律报错（`additionalProperties: false`）。
    /// 例外是禁用键：单独给出"禁止键"错误，让日志/测试一眼能看出是隐私问题而不是拼写问题。
    func rejectUnknownFields(declared: Set<String>) throws {
        for key in members.keys.sorted() where !declared.contains(key) {
            if ProjectSchema.forbiddenKeys.contains(key) {
                throw ProjectCodingError.forbiddenKey(path: path.isEmpty ? "/" : path, key: key)
            }
            throw ProjectCodingError.unknownField(path: path, key: key)
        }
    }

    func child(_ key: String) -> String { path.isEmpty ? key : "\(path).\(key)" }

    /// 原始值（供需要整体透传的地方使用，例如嵌套对象）。
    var rawValue: JSONValue { .object(members) }

    func has(_ key: String) -> Bool { members[key] != nil }

    func member(_ key: String) -> JSONValue? { members[key] }

    func requireObject(_ key: String) throws -> JSONFields {
        guard let value = members[key] else { throw ProjectCodingError.missingField(path: path, key: key) }
        return try JSONFields(value, path: child(key))
    }

    func requireString(_ key: String) throws -> String {
        guard let value = members[key] else { throw ProjectCodingError.missingField(path: path, key: key) }
        guard case .string(let text) = value else {
            throw ProjectCodingError.wrongType(path: child(key), expected: "string", actual: value.typeName)
        }
        return text
    }

    func requireBool(_ key: String) throws -> Bool {
        guard let value = members[key] else { throw ProjectCodingError.missingField(path: path, key: key) }
        guard case .bool(let flag) = value else {
            throw ProjectCodingError.wrongType(path: child(key), expected: "boolean", actual: value.typeName)
        }
        return flag
    }

    func requireDouble(_ key: String, min: Double?, max: Double?) throws -> Double {
        guard let value = members[key] else { throw ProjectCodingError.missingField(path: path, key: key) }
        guard case .number(let number) = value, number.isFinite else {
            throw ProjectCodingError.wrongType(path: child(key), expected: "number", actual: value.typeName)
        }
        if let min, number < min { throw ProjectCodingError.outOfRange(path: child(key), value: "\(number)", min: min, max: max) }
        if let max, number > max { throw ProjectCodingError.outOfRange(path: child(key), value: "\(number)", min: min, max: max) }
        return number
    }

    func requireInt(_ key: String, min: Int64?, max: Int64?) throws -> Int64 {
        guard let value = members[key] else { throw ProjectCodingError.missingField(path: path, key: key) }
        guard let number = value.integer else {
            throw ProjectCodingError.wrongType(path: child(key), expected: "integer", actual: value.typeName)
        }
        if let min, number < min { throw ProjectCodingError.outOfRange(path: child(key), value: "\(number)", min: Double(min), max: max.map(Double.init)) }
        if let max, number > max { throw ProjectCodingError.outOfRange(path: child(key), value: "\(number)", min: min.map(Double.init), max: Double(max)) }
        return number
    }

    func requireArray(_ key: String, maxItems: Int?, nonEmpty: Bool) throws -> [JSONValue] {
        guard let value = members[key] else { throw ProjectCodingError.missingField(path: path, key: key) }
        guard case .array(let items) = value else {
            throw ProjectCodingError.wrongType(path: child(key), expected: "array", actual: value.typeName)
        }
        if nonEmpty && items.isEmpty { throw ProjectCodingError.emptyCollection(path: child(key)) }
        if let maxItems, items.count > maxItems { throw ProjectCodingError.limitExceeded(path: child(key), limit: maxItems) }
        return items
    }

    /// 可空字段：缺失与 `null` 等价（契约里 `null` 表示"没有"，写出时省略）。
    func optionalObject(_ key: String) throws -> JSONFields? {
        guard let value = members[key] else { return nil }
        if case .null = value { return nil }
        return try JSONFields(value, path: child(key))
    }

    func optionalString(_ key: String) throws -> String? {
        guard let value = members[key] else { return nil }
        if case .null = value { return nil }
        guard case .string(let text) = value else {
            throw ProjectCodingError.wrongType(path: child(key), expected: "string", actual: value.typeName)
        }
        return text
    }

    func optionalBool(_ key: String) throws -> Bool? {
        guard let value = members[key] else { return nil }
        if case .null = value { return nil }
        guard case .bool(let flag) = value else {
            throw ProjectCodingError.wrongType(path: child(key), expected: "boolean", actual: value.typeName)
        }
        return flag
    }

    func optionalInt(_ key: String, min: Int64?, max: Int64?) throws -> Int64? {
        guard let value = members[key] else { return nil }
        if case .null = value { return nil }
        guard let number = value.integer else {
            throw ProjectCodingError.wrongType(path: child(key), expected: "integer", actual: value.typeName)
        }
        if let min, number < min { throw ProjectCodingError.outOfRange(path: child(key), value: "\(number)", min: Double(min), max: max.map(Double.init)) }
        if let max, number > max { throw ProjectCodingError.outOfRange(path: child(key), value: "\(number)", min: min.map(Double.init), max: Double(max)) }
        return number
    }

    func optionalDouble(_ key: String, min: Double?, max: Double?) throws -> Double? {
        guard let value = members[key] else { return nil }
        if case .null = value { return nil }
        return try requireDouble(key, min: min, max: max)
    }

    /// 枚举字段：只接受 schema 里列出的取值。
    func requireEnum(_ key: String, allowed: [String]) throws -> String {
        let text = try requireString(key)
        guard allowed.contains(text) else {
            throw ProjectCodingError.invalidPattern(path: child(key), pattern: allowed.joined(separator: "|"))
        }
        return text
    }
}

// MARK: - 校验工具

enum ModelValidation {
    /// 数值收敛到 6 位小数，并拒绝非有限值。
    static func quantized(_ value: Double, path: String) throws -> Double {
        guard value.isFinite else {
            throw ProjectCodingError.wrongType(path: path, expected: "finite number", actual: "\(value)")
        }
        let factor = pow(10.0, Double(ProjectSchema.quantizeDecimals))
        return (value * factor).rounded() / factor
    }

    static func requireRange(_ value: Double, path: String, min: Double, max: Double) throws -> Double {
        guard value.isFinite, value >= min, value <= max else {
            throw ProjectCodingError.outOfRange(path: path, value: "\(value)", min: min, max: max)
        }
        return value
    }

    static func requireMatch(_ text: String, pattern: String, path: String) throws -> String {
        guard text.range(of: pattern, options: .regularExpression) != nil else {
            throw ProjectCodingError.invalidPattern(path: path, pattern: pattern)
        }
        return text
    }

    /// 契约里的"不透明本地引用"：只允许 `local-*` / `uuid:*` / `asset:<数字>`。
    ///
    /// 这里不仅做正则，还**显式拒绝** URI scheme 与路径分隔符：即使将来有人放宽了正则，
    /// `ph://`、`file://`、`/var/mobile/...` 这些"能定位到用户原始照片"的字符串也进不来。
    static func validateLocalRef(_ ref: String, path: String) throws {
        let lowered = ref.lowercased()
        for scheme in ["file://", "content://", "ph://", "assets-library://", "http://", "https://"] where lowered.hasPrefix(scheme) {
            throw ProjectCodingError.invalidPattern(path: path, pattern: "localRef(禁止 \(scheme))")
        }
        guard !ref.contains("/"), !ref.contains("\\"), !ref.contains(":") || ref.hasPrefix("uuid:") || ref.hasPrefix("asset:") else {
            throw ProjectCodingError.invalidPattern(path: path, pattern: ProjectSchema.localRefPattern)
        }
        guard ref.count <= ProjectSchema.Bounds.localRefMaxLength else {
            throw ProjectCodingError.limitExceeded(path: path, limit: ProjectSchema.Bounds.localRefMaxLength)
        }
        _ = try requireMatch(ref, pattern: ProjectSchema.localRefPattern, path: path)
    }

    static func validateEntityId(_ id: String, path: String) throws {
        _ = try requireMatch(id, pattern: ProjectSchema.entityIdPattern, path: path)
    }

    static func validateHexColor(_ color: String, path: String) throws {
        _ = try requireMatch(color, pattern: ProjectSchema.hexColorPattern, path: path)
    }

    /// 写出前的最后一道闸门：递归扫描整棵 JSON 树，任何禁用键立刻失败。
    ///
    /// 这不是"重复校验"，而是**纵深防御**：模型层不应该产生禁用键，但工程文件会被
    /// 分享/备份/跨端读取，一旦漏写一次就再也收不回来，所以宁可在每次 `encode` 末尾多做一次 O(n) 扫描。
    static func assertNoForbiddenKeys(_ value: JSONValue, path: String = "") throws {
        switch value {
        case .object(let members):
            for (key, child) in members {
                if ProjectSchema.forbiddenKeys.contains(key) {
                    throw ProjectCodingError.forbiddenKey(path: path.isEmpty ? "/" : path, key: key)
                }
                try assertNoForbiddenKeys(child, path: path.isEmpty ? key : "\(path).\(key)")
            }
        case .array(let items):
            for (index, child) in items.enumerated() {
                try assertNoForbiddenKeys(child, path: "\(path)[\(index)]")
            }
        default:
            break
        }
    }
}
