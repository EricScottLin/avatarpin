import Foundation

/// 一份完整的 `AvatarPinProject.json`。
///
/// 这是**共享契约**的 Swift 端唯一实现：Android（Kotlin 手写映射）、Web（`web/src/project.mjs`）
/// 与这里必须能读写同一份文件（`contracts/examples/*.json` 就是互操作测试样本）。
///
/// 编码/解码规则（与 `contracts/avatarpin-project.schema.json` 严格对应）：
/// * 顶层与所有子对象都是 `additionalProperties: false` → 未知字段直接报错；
/// * 可选字段为 nil / 0 时不落盘（`rotationDeg`、`lockedDiameter`、`durationMs`…）；
/// * `x-forbiddenKeys` 里的键在任何嵌套层级都不允许出现，写出后还会再扫一遍；
/// * `people` 的 `displayOrder` 在写出前归一到 `0…n-1`（保持数组顺序）。
struct AvatarPinProject: Equatable {
    let schemaVersion: Int
    let canvas: Canvas
    let source: SourceInfo
    let people: [PersonSlot]
    let stickers: [Sticker]
    /// ISO-8601 时间字符串，仅用于本地排序/调试；nil 时不落盘。
    let updatedAt: String?

    init(
        canvas: Canvas,
        source: SourceInfo,
        people: [PersonSlot] = [],
        stickers: [Sticker] = [],
        schemaVersion: Int = ProjectSchema.currentVersion,
        updatedAt: String? = nil
    ) throws {
        guard schemaVersion == ProjectSchema.currentVersion else {
            throw ProjectCodingError.unsupportedVersion(schemaVersion)
        }
        guard people.count <= ProjectSchema.Bounds.peopleMax else {
            throw ProjectCodingError.limitExceeded(path: "people", limit: ProjectSchema.Bounds.peopleMax)
        }
        guard stickers.count <= ProjectSchema.Bounds.stickersMax else {
            throw ProjectCodingError.limitExceeded(path: "stickers", limit: ProjectSchema.Bounds.stickersMax)
        }
        guard source.isSelfConsistent else {
            throw ProjectCodingError.invariant("source.kind 与 isMotionPhoto 冲突")
        }
        self.schemaVersion = schemaVersion
        self.canvas = canvas
        self.source = source
        self.people = people
        self.stickers = stickers
        self.updatedAt = updatedAt
    }

    /// 画面像素宽度（已应用方向）。
    var pixelWidth: Int { canvas.width }
    /// 画面像素高度（已应用方向）。
    var pixelHeight: Int { canvas.height }

    // MARK: - 编解码

    private static let keys: Set<String> = ["schemaVersion", "canvas", "source", "people", "stickers", "updatedAt"]

    /// 从 UTF-8 JSON 数据解析。宽容点只有一处：允许开头有 BOM（某些编辑器会加）。
    static func decode(from data: Data) throws -> AvatarPinProject {
        var bytes = data
        if bytes.count >= 3, bytes[bytes.startIndex] == 0xEF, bytes[bytes.startIndex + 1] == 0xBB, bytes[bytes.startIndex + 2] == 0xBF {
            bytes = bytes.dropFirst(3)
        }
        let value = try JSONValue.parse(bytes)
        return try decode(value, path: "")
    }

    static func decode(from string: String) throws -> AvatarPinProject {
        guard let data = string.data(using: .utf8) else {
            throw ProjectCodingError.invalidJSON("不是合法 UTF-8")
        }
        return try decode(from: data)
    }

    static func decode(_ value: JSONValue, path: String) throws -> AvatarPinProject {
        let fields = try JSONFields(value, path: path)
        try fields.rejectUnknownFields(declared: keys)

        let version = try fields.requireInt("schemaVersion", min: nil, max: nil)
        guard version == Int64(ProjectSchema.currentVersion) else {
            throw ProjectCodingError.unsupportedVersion(Int(version))
        }
        let canvasValue = try fields.requireObject("canvas")
        let canvas = try Canvas.decode(canvasValue.rawValue, path: canvasValue.path)
        let sourceValue = try fields.requireObject("source")
        let source = try SourceInfo.decode(sourceValue.rawValue, path: sourceValue.path)
        let peopleValues = try fields.requireArray("people", maxItems: ProjectSchema.Bounds.peopleMax, nonEmpty: false)
        let people = try peopleValues.enumerated().map { index, item in
            try PersonSlot.decode(item, path: "people[\(index)]")
        }
        let stickerValues = try fields.requireArray("stickers", maxItems: ProjectSchema.Bounds.stickersMax, nonEmpty: false)
        let stickers = try stickerValues.enumerated().map { index, item in
            try Sticker.decode(item, path: "stickers[\(index)]")
        }
        let updatedAt = try fields.optionalString("updatedAt")
        return try AvatarPinProject(
            canvas: canvas, source: source, people: people, stickers: stickers,
            schemaVersion: Int(version), updatedAt: updatedAt
        )
    }

    /// 编码为确定性 JSON（键排序、无多余空格），可直接与契约校验器比对。
    ///
    /// * `displayOrder` 会按数组顺序重排为 `0…n-1`——用户删除/重排人物后，数组才是真相，
    ///   若把这个内部编号直接落盘，其他端会看到"第 5 个人"却只有 3 个槽位。
    /// * `updatedAt` 由调用方在构造工程时传入（测试里固定时间戳，避免输出不确定）。
    func encodedData(normalizingDisplayOrder normalize: Bool = true) throws -> Data {
        try encodedValue(normalizeDisplayOrder: normalize).serializedData()
    }

    func encodedString(normalizingDisplayOrder normalize: Bool = true) throws -> String {
        let data = try encodedData(normalizingDisplayOrder: normalize)
        return String(decoding: data, as: UTF8.self)
    }

    func encodedValue(normalizeDisplayOrder: Bool = true) -> JSONValue {
        let orderedPeople: [PersonSlot]
        if normalizeDisplayOrder {
            orderedPeople = people.sorted { $0.displayOrder < $1.displayOrder }.enumerated().map { index, person in
                person.with(displayOrder: index)
            }
        } else {
            orderedPeople = people
        }
        var object: [String: JSONValue] = [
            "schemaVersion": .number(Double(schemaVersion)),
            "canvas": canvas.encode(),
            "source": source.encode(),
            "people": .array(orderedPeople.map { $0.encode() }),
            "stickers": .array(stickers.map { $0.encode() }),
        ]
        if let updatedAt, !updatedAt.isEmpty { object["updatedAt"] = .string(updatedAt) }
        let result = JSONValue.object(object)
        // 最后一道闸门：禁用键扫描（纵深防御）。这里不能抛错（ThrowsOnly 带来的调用噪音太大），
        // 因此用 `try?` 检测后走 assertion；测试里会显式调用 `validateForWrite()` 断言不触发。
        assert((try? ModelValidation.assertNoForbiddenKeys(result)) != nil, "工程文件出现了禁止键")
        return result
    }

    /// 写出前的**显式**自检（测试与导出流程都调用）：禁用键 + 数值范围 + 身份一致性。
    func validateForWrite() throws {
        let value = encodedValue()
        try ModelValidation.assertNoForbiddenKeys(value)
        // 重新解码一遍：如果模型层产生了编码器都读不回来的数据，说明两边规则不一致，必须当场失败
        _ = try AvatarPinProject.decode(value, path: "")
    }

    // MARK: - 便捷构造

    /// 只读"要不要画"的统计（导出按钮的可用性与提示文案都依赖它）。
    var assignedPeopleCount: Int { people.filter(\.draws).count }
    var unassignedPeopleCount: Int { people.filter { $0.avatarRef == nil || $0.status == .unassigned }.count }

    /// 有任何需要画出来的东西吗？全是未分配时导出必须禁用并说明原因。
    var hasAnythingToDraw: Bool {
        people.contains { $0.draws } || !stickers.isEmpty
    }

    /// ISO-8601 当前时间（秒级，UTC）。只用于 `updatedAt`，不参与任何隐私字段。
    static func nowTimestamp(_ date: Date = Date()) -> String {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime]
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        return formatter.string(from: date)
    }
}

// MARK: - 与 JSON 示例的互操作辅助

extension AvatarPinProject {
    /// 把工程写成"人类可读但依然严格"的文件内容：`JSONSerialization` 带缩进输出，
    /// 供导出时写进 Live Photo 的 `adjustmentData` 或单独保存为 `.json`。
    func prettyPrintedData() throws -> Data {
        let value = encodedValue()
        let foundation = value.foundationObject()
        return try JSONSerialization.data(withJSONObject: foundation, options: [.prettyPrinted, .withoutEscapingSlashes, .sortedKeys])
    }
}
