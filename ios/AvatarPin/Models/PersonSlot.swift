import Foundation

/// 一个人物槽位：一张检测到的脸 + 用户给它的头像 + 定位参数（+ 动态照片的轨迹）。
///
/// 注意 `id` 是**本次编辑会话内的临时 UUID**，只用于把贴纸绑到人（`pinnedToPersonId`），
/// 不是任何平台的用户/相册标识符。删除工程文件后它就不再有任何含义。
struct PersonSlot: Equatable {
    let id: String
    let displayOrder: Int
    let coverFace: FaceRect
    /// 不透明本地头像引用；`nil` = 没分配。**没分配的人导出时绝不被覆盖。**
    let avatarRef: String?
    let placement: Placement
    let track: FaceTrack?
    let status: SlotStatus
    let style: StickerStyle?

    init(
        id: String,
        displayOrder: Int,
        coverFace: FaceRect,
        avatarRef: String? = nil,
        placement: Placement = Placement(),
        track: FaceTrack? = nil,
        status: SlotStatus = .unassigned,
        style: StickerStyle? = nil
    ) throws {
        try ModelValidation.validateEntityId(id, path: "person.id")
        _ = try ModelValidation.requireRange(
            Double(displayOrder), path: "person.displayOrder",
            min: Double(ProjectSchema.Bounds.displayOrderMin), max: Double(ProjectSchema.Bounds.displayOrderMax)
        )
        if let avatarRef { try ModelValidation.validateLocalRef(avatarRef, path: "person.avatarRef") }
        self.id = id
        self.displayOrder = displayOrder
        self.coverFace = coverFace
        self.avatarRef = avatarRef
        self.placement = placement
        self.track = track
        self.status = status
        self.style = style
    }

    private static let keys: Set<String> = [
        "id", "displayOrder", "coverFace", "avatarRef", "placement", "track", "status", "style",
    ]

    static func decode(_ value: JSONValue, path: String) throws -> PersonSlot {
        let fields = try JSONFields(value, path: path)
        try fields.rejectUnknownFields(declared: keys)
        let id = try fields.requireString("id")
        let order = try fields.requireInt("displayOrder", min: Int64(ProjectSchema.Bounds.displayOrderMin), max: Int64(ProjectSchema.Bounds.displayOrderMax))
        let coverFaceValue = fields.member("coverFace") ?? {
            throw ProjectCodingError.missingField(path: path, key: "coverFace")
        }()
        let coverFace = try FaceRect.decode(coverFaceValue, path: "\(path).coverFace")
        let avatarRef = try fields.optionalString("avatarRef")
        let placementValue = try fields.requireObject("placement")
        let placement = try Placement.decode(placementValue.rawValue, path: placementValue.path)
        var track: FaceTrack?
        if let trackFields = try fields.optionalObject("track") {
            track = try FaceTrack.decode(trackFields.rawValue, path: trackFields.path)
        }
        let statusRaw = try fields.requireEnum("status", allowed: ProjectSchema.personStatuses)
        guard let status = SlotStatus(rawValue: statusRaw) else {
            throw ProjectCodingError.invalidPattern(path: "\(path).status", pattern: "personStatus")
        }
        var style: StickerStyle?
        if let styleFields = try fields.optionalObject("style") {
            style = try StickerStyle.decode(styleFields.rawValue, path: styleFields.path)
        }
        return try PersonSlot(
            id: id, displayOrder: Int(order), coverFace: coverFace, avatarRef: avatarRef,
            placement: placement, track: track, status: status, style: style
        )
    }

    func encode() -> JSONValue {
        var object: [String: JSONValue] = [
            "id": .string(id),
            "displayOrder": .number(Double(displayOrder)),
            "coverFace": coverFace.encode(),
            // 契约里 avatarRef / track 是 required（oneOf null|…），必须显式写 null
            "avatarRef": avatarRef.map(JSONValue.string) ?? .null,
            "placement": placement.encode(),
            "track": track?.encode() ?? .null,
            "status": .string(status.rawValue),
        ]
        // style 是纯可选字段：没有样式时不写（与 Android 端一致）
        if let style { object["style"] = style.encode() }
        return .object(object)
    }

    // MARK: 便捷修改（不可变模型：每个操作返回新值，撤销栈才能保存快照）

    func with(
        id: String? = nil,
        displayOrder: Int? = nil,
        coverFace: FaceRect? = nil,
        avatarRef: String?? = nil,
        placement: Placement? = nil,
        track: FaceTrack?? = nil,
        status: SlotStatus? = nil,
        style: StickerStyle?? = nil
    ) -> PersonSlot {
        // 这里的所有字段在构造时已校验过，改动本身也由调用方用合法值构造，
        // 因此用 `try?` + 回退到原值即可（不会产生非法状态）。
        (try? PersonSlot(
            id: id ?? self.id,
            displayOrder: displayOrder ?? self.displayOrder,
            coverFace: coverFace ?? self.coverFace,
            avatarRef: avatarRef ?? self.avatarRef,
            placement: placement ?? self.placement,
            track: track ?? self.track,
            status: status ?? self.status,
            style: style ?? self.style
        )) ?? self
    }

    /// 是否会被真正画出来：有头像且状态允许。
    var draws: Bool {
        avatarRef != nil && status.isExportable
    }
}

/// 手工贴纸（不跟随任何脸）。
///
/// 在动态照片里，手工贴纸**固定在画面坐标**；只有通过人物列表分配的头像才跟随轨迹。
/// 这个区别必须写进数据模型，否则导出时无法判断该不该让它动。
struct Sticker: Equatable {
    let id: String
    let avatarRef: String
    let centerX: Double
    let centerY: Double
    let diameterByCanvasWidth: Double
    let rotationDeg: Double
    let zIndex: Int
    let style: StickerStyle?
    /// 非 nil 表示该贴纸由人物槽位生成并跟随人脸；手工贴纸为 nil。
    let pinnedToPersonId: String?

    init(
        id: String,
        avatarRef: String,
        centerX: Double,
        centerY: Double,
        diameterByCanvasWidth: Double,
        rotationDeg: Double,
        zIndex: Int,
        style: StickerStyle? = nil,
        pinnedToPersonId: String? = nil
    ) throws {
        try ModelValidation.validateEntityId(id, path: "sticker.id")
        try ModelValidation.validateLocalRef(avatarRef, path: "sticker.avatarRef")
        self.centerX = try ModelValidation.quantized(
            ModelValidation.requireRange(centerX, path: "sticker.centerX", min: ProjectSchema.Bounds.centerMin, max: ProjectSchema.Bounds.centerMax),
            path: "sticker.centerX"
        )
        self.centerY = try ModelValidation.quantized(
            ModelValidation.requireRange(centerY, path: "sticker.centerY", min: ProjectSchema.Bounds.centerMin, max: ProjectSchema.Bounds.centerMax),
            path: "sticker.centerY"
        )
        self.diameterByCanvasWidth = try ModelValidation.quantized(
            ModelValidation.requireRange(
                diameterByCanvasWidth, path: "sticker.diameterByCanvasWidth",
                min: ProjectSchema.Bounds.lockedDiameterMin, max: ProjectSchema.Bounds.lockedDiameterMax
            ),
            path: "sticker.diameterByCanvasWidth"
        )
        self.rotationDeg = try ModelValidation.quantized(
            ModelValidation.requireRange(rotationDeg, path: "sticker.rotationDeg", min: ProjectSchema.Bounds.rotationMin, max: ProjectSchema.Bounds.rotationMax),
            path: "sticker.rotationDeg"
        )
        guard zIndex >= ProjectSchema.Bounds.zIndexMin, zIndex <= ProjectSchema.Bounds.zIndexMax else {
            throw ProjectCodingError.outOfRange(
                path: "sticker.zIndex", value: "\(zIndex)",
                min: Double(ProjectSchema.Bounds.zIndexMin), max: Double(ProjectSchema.Bounds.zIndexMax)
            )
        }
        if let pinnedToPersonId, pinnedToPersonId.count > ProjectSchema.Bounds.pinnedToPersonIdMaxLength {
            throw ProjectCodingError.limitExceeded(path: "sticker.pinnedToPersonId", limit: ProjectSchema.Bounds.pinnedToPersonIdMaxLength)
        }
        self.id = id
        self.avatarRef = avatarRef
        self.zIndex = zIndex
        self.style = style
        self.pinnedToPersonId = pinnedToPersonId
    }

    private static let keys: Set<String> = [
        "id", "avatarRef", "centerX", "centerY", "diameterByCanvasWidth", "rotationDeg", "zIndex", "style", "pinnedToPersonId",
    ]

    static func decode(_ value: JSONValue, path: String) throws -> Sticker {
        let fields = try JSONFields(value, path: path)
        try fields.rejectUnknownFields(declared: keys)
        var style: StickerStyle?
        if let styleFields = try fields.optionalObject("style") {
            style = try StickerStyle.decode(styleFields.rawValue, path: styleFields.path)
        }
        return try Sticker(
            id: fields.requireString("id"),
            avatarRef: fields.requireString("avatarRef"),
            centerX: fields.requireDouble("centerX", min: ProjectSchema.Bounds.centerMin, max: ProjectSchema.Bounds.centerMax),
            centerY: fields.requireDouble("centerY", min: ProjectSchema.Bounds.centerMin, max: ProjectSchema.Bounds.centerMax),
            diameterByCanvasWidth: fields.requireDouble(
                "diameterByCanvasWidth", min: ProjectSchema.Bounds.lockedDiameterMin, max: ProjectSchema.Bounds.lockedDiameterMax
            ),
            rotationDeg: fields.optionalDouble("rotationDeg", min: ProjectSchema.Bounds.rotationMin, max: ProjectSchema.Bounds.rotationMax) ?? 0,
            zIndex: Int(fields.requireInt("zIndex", min: Int64(ProjectSchema.Bounds.zIndexMin), max: Int64(ProjectSchema.Bounds.zIndexMax))),
            style: style,
            pinnedToPersonId: try fields.optionalString("pinnedToPersonId")
        )
    }

    func encode() -> JSONValue {
        var object: [String: JSONValue] = [
            "id": .string(id),
            "avatarRef": .string(avatarRef),
            "centerX": .number(centerX),
            "centerY": .number(centerY),
            "diameterByCanvasWidth": .number(diameterByCanvasWidth),
            "rotationDeg": .number(rotationDeg),
            "zIndex": .number(Double(zIndex)),
            // 契约里 pinnedToPersonId 是可选 oneOf(null|string)：与 Android 端一致显式写 null
            "pinnedToPersonId": pinnedToPersonId.map(JSONValue.string) ?? .null,
        ]
        if let style { object["style"] = style.encode() }
        return .object(object)
    }

    func with(
        centerX: Double? = nil,
        centerY: Double? = nil,
        diameterByCanvasWidth: Double? = nil,
        rotationDeg: Double? = nil
    ) -> Sticker {
        (try? Sticker(
            id: id, avatarRef: avatarRef,
            centerX: centerX ?? self.centerX,
            centerY: centerY ?? self.centerY,
            diameterByCanvasWidth: diameterByCanvasWidth ?? self.diameterByCanvasWidth,
            rotationDeg: rotationDeg ?? self.rotationDeg,
            zIndex: zIndex, style: style, pinnedToPersonId: pinnedToPersonId
        )) ?? self
    }
}
