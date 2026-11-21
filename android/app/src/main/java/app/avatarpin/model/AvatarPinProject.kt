package app.avatarpin.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * `AvatarPinProject.json` v1 的 Kotlin 模型（Android 端）。
 *
 * 权威定义：`contracts/avatarpin-project.schema.json`；字段语义见 `docs/CONTRACTS.md`。
 * 全部手写 `toJson` / `fromJson`（不用反射、不用代码生成），因此两头（Swift Codable、
 * Kotlin 手写）可以读同一份 `contracts/examples` 下的示例文件做互操作测试。
 *
 * 隐私约束：工程文件只保存**编辑意图**（归一化几何 + 不透明本地引用），
 * 禁止出现路径、相册标识符、GPS、姓名、人脸向量。
 */

private fun Double.normalized(): Double = Math.round(this * 1e6) / 1e6

/** 归一化人脸框：以“已应用方向后的画面”为坐标系，0…1，原点左上。 */
data class FaceRect(
    val centerX: Double,
    val centerY: Double,
    val width: Double,
    val height: Double,
    val rotationDeg: Double = 0.0,
    val confidence: Double = 0.0,
) {
    init {
        require(centerX in 0.0..1.0 && centerY in 0.0..1.0) { "center out of range: $centerX,$centerY" }
        require(width in 0.001..1.0 && height in 0.001..1.0) { "size out of range: $width x $height" }
        require(confidence in 0.0..1.0) { "confidence out of range: $confidence" }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("centerX", centerX.normalized())
        .put("centerY", centerY.normalized())
        .put("width", width.normalized())
        .put("height", height.normalized())
        // rotationDeg 可选：0 表示正立，省略避免与契约示例/其他端漂移
        .apply { if (rotationDeg != 0.0) put("rotationDeg", rotationDeg.normalized()) }
        .put("confidence", confidence.normalized())

    companion object {
        fun fromJson(json: JSONObject): FaceRect = FaceRect(
            centerX = json.getDouble("centerX"),
            centerY = json.getDouble("centerY"),
            width = json.getDouble("width"),
            height = json.getDouble("height"),
            rotationDeg = json.optDouble("rotationDeg", 0.0),
            confidence = json.getDouble("confidence"),
        )
    }
}

/** 自动定位参数：头像直径 = 脸框宽度 × [scale]。 */
data class AutoPlacement(
    val scale: Double = DEFAULT_SCALE,
    val offsetX: Double = 0.0,
    val offsetY: Double = 0.0,
    /** 用户锁定过的直径（归一化）；null 表示跟随脸宽。 */
    val lockedDiameter: Double? = null,
) {
    init {
        require(scale in 0.5..3.0) { "scale out of range: $scale" }
        lockedDiameter?.let { require(it in 0.06..0.45) { "lockedDiameter out of range: $it" } }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("scale", scale.normalized())
        .put("offsetX", offsetX.normalized())
        .put("offsetY", offsetY.normalized())
        .apply {
            // 可选字段：语义为“未锁定”时省略，避免契约示例与实现互相漂移
            lockedDiameter?.let { put("lockedDiameter", it.normalized()) }
        }

    companion object {
        /** 蓝图约定：默认头像直径 = 脸宽 × 1.15。 */
        const val DEFAULT_SCALE = 1.15

        fun fromJson(json: JSONObject): AutoPlacement = AutoPlacement(
            scale = json.optDouble("scale", DEFAULT_SCALE),
            offsetX = json.optDouble("offsetX", 0.0),
            offsetY = json.optDouble("offsetY", 0.0),
            lockedDiameter = if (json.isNull("lockedDiameter")) null else json.getDouble("lockedDiameter"),
        )
    }
}

/** 用户手动修正；非 null 时重新检测**绝不覆盖**。 */
data class ManualPlacement(
    val scale: Double,
    val offsetX: Double,
    val offsetY: Double,
    val rotationDeg: Double = 0.0,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("scale", scale.normalized())
        .put("offsetX", offsetX.normalized())
        .put("offsetY", offsetY.normalized())
        .put("rotationDeg", rotationDeg.normalized())

    companion object {
        fun fromJson(json: JSONObject): ManualPlacement = ManualPlacement(
            scale = json.getDouble("scale"),
            offsetX = json.getDouble("offsetX"),
            offsetY = json.getDouble("offsetY"),
            rotationDeg = json.optDouble("rotationDeg", 0.0),
        )
    }
}

data class Placement(val auto: AutoPlacement = AutoPlacement(), val manual: ManualPlacement? = null) {
    val isManual: Boolean get() = manual != null

    fun toJson(): JSONObject = JSONObject()
        .put("auto", auto.toJson())
        .put("manual", manual?.toJson() ?: JSONObject.NULL)

    companion object {
        fun fromJson(json: JSONObject): Placement = Placement(
            auto = json.optJSONObject("auto")?.let(AutoPlacement::fromJson) ?: AutoPlacement(),
            manual = json.optJSONObject("manual")?.let(ManualPlacement::fromJson),
        )
    }
}

/** 头像容器的样式。 */
data class StickerStyle(
    val shape: Shape = Shape.CIRCLE,
    /** 描边宽度（相对画布宽度）。 */
    val borderWidth: Double = 0.004,
    val borderColor: String = "#FFFFFF",
) {
    enum class Shape(val wire: String) {
        CIRCLE("circle"),
        ORIGINAL("original"),
        ;

        companion object {
            fun fromWire(value: String): Shape? = entries.firstOrNull { it.wire == value }
        }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("shape", shape.wire)
        .put("borderWidth", borderWidth.normalized())
        .put("borderColor", borderColor)

    companion object {
        fun fromJson(json: JSONObject): StickerStyle = StickerStyle(
            shape = Shape.fromWire(json.optString("shape", "circle")) ?: Shape.CIRCLE,
            borderWidth = json.optDouble("borderWidth", 0.004),
            borderColor = json.optString("borderColor", "#FFFFFF"),
        )
    }
}

enum class SlotStatus(val wire: String) {
    /** 检测到但未分头像 —— 导出时**绝不覆盖**。 */
    UNASSIGNED("unassigned"),
    READY("ready"),
    NEEDS_REVIEW("needsReview"),
    TRACKING_UNCERTAIN("trackingUncertain"),
    ;

    /** 是否会真正画出贴纸。 */
    val isExportable: Boolean get() = this == READY || this == NEEDS_REVIEW

    companion object {
        fun fromWire(value: String): SlotStatus? = entries.firstOrNull { it.wire == value }
    }
}

enum class KeyframeSource(val wire: String) {
    AUTOMATIC("automatic"),

    /** 用户修正：优先级最高。 */
    USER_CORRECTION("userCorrection"),
    ;

    companion object {
        fun fromWire(value: String): KeyframeSource? = entries.firstOrNull { it.wire == value }
    }
}

enum class Interpolation(val wire: String) {
    LINEAR("linear"),
    HELD("held"),
    ;

    companion object {
        fun fromWire(value: String): Interpolation? = entries.firstOrNull { it.wire == value }
    }
}

data class Keyframe(
    val timestampMs: Long,
    val centerX: Double,
    val centerY: Double,
    val width: Double,
    val height: Double,
    val confidence: Double,
    val source: KeyframeSource,
    val rotationDeg: Double = 0.0,
) {
    fun toRect(): FaceRect = FaceRect(centerX, centerY, width, height, rotationDeg, confidence)

    fun toJson(): JSONObject = JSONObject()
        .put("timestampMs", timestampMs)
        .put("centerX", centerX.normalized())
        .put("centerY", centerY.normalized())
        .put("width", width.normalized())
        .put("height", height.normalized())
        // rotationDeg 是可选字段：0 表示"正立"，省略可减小文件体积、避免与示例漂移
        .apply { if (rotationDeg != 0.0) put("rotationDeg", rotationDeg.normalized()) }
        .put("confidence", confidence.normalized())
        .put("source", source.wire)

    companion object {
        fun fromJson(json: JSONObject): Keyframe = Keyframe(
            timestampMs = json.getLong("timestampMs"),
            centerX = json.getDouble("centerX"),
            centerY = json.getDouble("centerY"),
            width = json.getDouble("width"),
            height = json.getDouble("height"),
            confidence = json.getDouble("confidence"),
            source = KeyframeSource.fromWire(json.getString("source"))
                ?: throw IllegalArgumentException("unknown keyframe source"),
            rotationDeg = json.optDouble("rotationDeg", 0.0),
        )

        fun of(timestampMs: Long, rect: FaceRect, source: KeyframeSource): Keyframe = Keyframe(
            timestampMs = timestampMs,
            centerX = rect.centerX,
            centerY = rect.centerY,
            width = rect.width,
            height = rect.height,
            confidence = rect.confidence,
            source = source,
            rotationDeg = rect.rotationDeg,
        )
    }
}

/** 动态照片里的人脸轨迹。 */
data class FaceTrack(
    val interpolation: Interpolation,
    val source: KeyframeSource,
    val anchorTimestampMs: Long,
    val keyframes: List<Keyframe>,
    /** 不可靠区间，闭区间 `[startMs, endMs]`。 */
    val uncertainRangesMs: List<LongRange> = emptyList(),
) {
    init {
        require(keyframes.isNotEmpty()) { "track must have at least one keyframe" }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("interpolation", interpolation.wire)
        .put("source", source.wire)
        .put("anchorTimestampMs", anchorTimestampMs)
        .put("keyframes", JSONArray(keyframes.map { it.toJson() }))
        .put("uncertainRangesMs", JSONArray(uncertainRangesMs.map { r ->
            JSONArray().put(r.first).put(r.last)
        }))

    companion object {
        fun fromJson(json: JSONObject): FaceTrack {
            val keyframesJson = json.getJSONArray("keyframes")
            val rangesJson = json.optJSONArray("uncertainRangesMs") ?: JSONArray()
            return FaceTrack(
                interpolation = Interpolation.fromWire(json.optString("interpolation", "linear"))
                    ?: Interpolation.LINEAR,
                source = KeyframeSource.fromWire(json.optString("source", "automatic"))
                    ?: KeyframeSource.AUTOMATIC,
                anchorTimestampMs = json.optLong("anchorTimestampMs", 0),
                keyframes = (0 until keyframesJson.length()).map { Keyframe.fromJson(keyframesJson.getJSONObject(it)) },
                uncertainRangesMs = (0 until rangesJson.length()).map {
                    val pair = rangesJson.getJSONArray(it)
                    pair.getLong(0)..pair.getLong(1)
                },
            )
        }
    }
}

/** 一个人物槽位。 */
data class PersonSlot(
    val id: String,
    val displayOrder: Int,
    val coverFace: FaceRect,
    /** 不透明本地引用（`local-xxx` / `uuid:xxx` / `asset:123`），未分配为 null。 */
    val avatarRef: String?,
    val placement: Placement = Placement(),
    val track: FaceTrack? = null,
    val status: SlotStatus,
    val style: StickerStyle? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("displayOrder", displayOrder)
        .put("coverFace", coverFace.toJson())
        .put("avatarRef", avatarRef ?: JSONObject.NULL)
        .put("placement", placement.toJson())
        .put("track", track?.toJson() ?: JSONObject.NULL)
        .put("status", status.wire)
        .apply { style?.let { put("style", it.toJson()) } }

    companion object {
        fun fromJson(json: JSONObject): PersonSlot = PersonSlot(
            id = json.getString("id"),
            displayOrder = json.optInt("displayOrder", 0),
            coverFace = FaceRect.fromJson(json.getJSONObject("coverFace")),
            avatarRef = if (json.isNull("avatarRef")) null else json.getString("avatarRef"),
            placement = json.optJSONObject("placement")?.let(Placement::fromJson) ?: Placement(),
            track = json.optJSONObject("track")?.let(FaceTrack::fromJson),
            status = SlotStatus.fromWire(json.getString("status"))
                ?: throw IllegalArgumentException("unknown status: ${json.optString("status")}"),
            style = json.optJSONObject("style")?.let(StickerStyle::fromJson),
        )
    }
}

/** 手工贴纸（不跟随人脸）。 */
data class Sticker(
    val id: String,
    val avatarRef: String,
    val centerX: Double,
    val centerY: Double,
    val diameterByCanvasWidth: Double,
    val rotationDeg: Double,
    val zIndex: Int,
    val style: StickerStyle? = null,
    /** 非 null 表示该贴纸由人物槽位生成并跟随人脸；手工贴纸为 null。 */
    val pinnedToPersonId: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("avatarRef", avatarRef)
        .put("centerX", centerX.normalized())
        .put("centerY", centerY.normalized())
        .put("diameterByCanvasWidth", diameterByCanvasWidth.normalized())
        .put("rotationDeg", rotationDeg.normalized())
        .put("zIndex", zIndex)
        .apply { style?.let { put("style", it.toJson()) } }
        .put("pinnedToPersonId", pinnedToPersonId ?: JSONObject.NULL)

    companion object {
        fun fromJson(json: JSONObject): Sticker = Sticker(
            id = json.getString("id"),
            avatarRef = json.getString("avatarRef"),
            centerX = json.getDouble("centerX"),
            centerY = json.getDouble("centerY"),
            diameterByCanvasWidth = json.getDouble("diameterByCanvasWidth"),
            rotationDeg = json.optDouble("rotationDeg", 0.0),
            zIndex = json.optInt("zIndex", 0),
            style = json.optJSONObject("style")?.let(StickerStyle::fromJson),
            pinnedToPersonId = if (json.isNull("pinnedToPersonId")) null else json.optString("pinnedToPersonId"),
        )
    }
}

enum class Orientation(val wire: String) {
    UP("up"),
    RIGHT("right"),
    DOWN("down"),
    LEFT("left"),
    ;

    companion object {
        fun fromWire(value: String): Orientation? = entries.firstOrNull { it.wire == value }
    }
}

/** 画布：已应用方向后的像素尺寸。 */
data class Canvas(val orientation: Orientation, val width: Int, val height: Int) {
    fun toJson(): JSONObject = JSONObject()
        .put("orientation", orientation.wire)
        .put("width", width)
        .put("height", height)

    companion object {
        fun fromJson(json: JSONObject): Canvas = Canvas(
            orientation = Orientation.fromWire(json.getString("orientation"))
                ?: throw IllegalArgumentException("unknown orientation"),
            width = json.getInt("width"),
            height = json.getInt("height"),
        )
    }
}

/** 来源照片信息。 */
data class SourceInfo(
    val kind: SourceKind,
    val isMotionPhoto: Boolean,
    val formatFamily: String = "stillImage",
    val durationMs: Long? = null,
    val coverTimestampMs: Long? = null,
    val hasAudio: Boolean = false,
) {
    enum class SourceKind(val wire: String) {
        PHOTO("photo"),
        LIVE_PHOTO("livePhoto"),
        MOTION_PHOTO("motionPhoto"),
        ;

        companion object {
            fun fromWire(value: String): SourceKind? = entries.firstOrNull { it.wire == value }
        }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("kind", kind.wire)
        .put("isMotionPhoto", isMotionPhoto)
        .put("formatFamily", formatFamily)
        .apply {
            durationMs?.let { put("durationMs", it) }
            coverTimestampMs?.let { put("coverTimestampMs", it) }
            put("hasAudio", hasAudio)
        }

    companion object {
        fun fromJson(json: JSONObject): SourceInfo = SourceInfo(
            kind = SourceKind.fromWire(json.getString("kind"))
                ?: throw IllegalArgumentException("unknown source kind"),
            isMotionPhoto = json.getBoolean("isMotionPhoto"),
            formatFamily = json.optString("formatFamily", "stillImage"),
            durationMs = if (json.isNull("durationMs")) null else json.optLong("durationMs"),
            coverTimestampMs = if (json.isNull("coverTimestampMs")) null else json.optLong("coverTimestampMs"),
            hasAudio = json.optBoolean("hasAudio", false),
        )
    }
}

/** 完整工程文件。 */
data class AvatarPinProject(
    val canvas: Canvas,
    val source: SourceInfo,
    val people: List<PersonSlot>,
    val stickers: List<Sticker> = emptyList(),
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val updatedAt: String? = null,
) {
    init {
        require(schemaVersion == CURRENT_SCHEMA_VERSION) {
            "unsupported schemaVersion $schemaVersion"
        }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("schemaVersion", schemaVersion)
        .put("canvas", canvas.toJson())
        .put("source", source.toJson())
        .put("people", JSONArray(people.map { it.toJson() }))
        .put("stickers", JSONArray(stickers.map { it.toJson() }))
        .apply { updatedAt?.let { put("updatedAt", it) } }

    fun toJsonString(): String = toJson().toString(2)

    /** 画面像素尺寸（已应用方向）。 */
    val pixelWidth: Int get() = canvas.width
    val pixelHeight: Int get() = canvas.height

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1

        fun fromJsonString(text: String): AvatarPinProject =
            fromJson(JSONObject(if (text.startsWith("\uFEFF")) text.substring(1) else text))

        fun fromJson(json: JSONObject): AvatarPinProject {
            val version = json.getInt("schemaVersion")
            require(version == CURRENT_SCHEMA_VERSION) { "unsupported schemaVersion $version" }
            requireDeclaredKeys(json, PROJECT_KEYS)
            rejectForbiddenKeys(json, "project")
            val peopleJson = json.getJSONArray("people")
            val stickersJson = json.optJSONArray("stickers") ?: JSONArray()
            return AvatarPinProject(
                schemaVersion = version,
                canvas = Canvas.fromJson(json.getJSONObject("canvas")),
                source = SourceInfo.fromJson(json.getJSONObject("source")),
                people = (0 until peopleJson.length()).map { PersonSlot.fromJson(peopleJson.getJSONObject(it)) },
                stickers = (0 until stickersJson.length()).map { Sticker.fromJson(stickersJson.getJSONObject(it)) },
                updatedAt = if (json.isNull("updatedAt")) null else json.optString("updatedAt")?.ifEmpty { null },
            )
        }

        /** 工程文件顶层允许出现的键（与 schema `properties` + `required` 严格一致）。 */
        val PROJECT_KEYS = setOf("schemaVersion", "canvas", "source", "people", "stickers", "updatedAt")

        /**
         * schema 里声明的敏感键模式（与 `contracts/avatarpin-project.schema.json` 的
         * `x-forbiddenKeys` **逐条相同**，由单测双向比对守门）。
         *
         * 这些键一旦出现在工程文件的**任何层级**，都被视为隐私事故（路径、相册标识、
         * 经纬度、人脸向量/特征模板）。写端本来就不会产生它们；读端也必须拒绝，
         * 否则"第三方生成的工程文件"可以把人脸向量塞进 App 的落盘文件里。
         */
        val FORBIDDEN_KEY_PATTERNS = listOf(
            "path", "filePath", "uri", "url", "assetIdentifier", "localIdentifier", "phAssetId",
            "gps", "latitude", "longitude", "location", "name", "personName",
            "faceVector", "embedding", "faceEmbedding", "descriptor", "cloudId",
            "email", "phone", "facePrint", "biometricTemplate",
        )

        /**
         * 严格读：出现 schema 未声明的键 → 抛 [IllegalArgumentException]。
         *
         * 为什么不能"忽略未知字段"：schema 是 `additionalProperties: false`，
         * 未知键极可能是协议 bug 或旧版残留；静默忽略会让"贴纸丢了""手动位置没保存"
         * 这类问题无声发生，且无法在真机上复现排查。
         */
        fun requireDeclaredKeys(json: JSONObject, declared: Set<String>) {
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                require(key in declared) { "unknown field '$key' in ${json.optString("id", "object")}" }
            }
        }

        /** 递归拒绝 [FORBIDDEN_KEY_PATTERNS] 命中的任何键（大小写不敏感）。 */
        fun rejectForbiddenKeys(value: Any?, path: String = "") {
            when (value) {
                is JSONObject -> {
                    val keys = value.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        // 口径：去掉 _/- 后大小写不敏感地做子串匹配
                        // （`personName` 命中 `name`、`thumbnailPath` 命中 `path`、`phAssetLocalIdentifier` 命中 `localIdentifier`）
                        val normalized = key.replace("_", "").replace("-", "").lowercase()
                        val hit = FORBIDDEN_KEY_PATTERNS.firstOrNull { pattern ->
                            normalized.contains(pattern.replace("_", "").replace("-", "").lowercase())
                        }
                        require(hit == null) {
                            "forbidden field '$key' at $path: 工程文件不得包含路径、相册标识、位置或生物特征数据"
                        }
                        rejectForbiddenKeys(value.get(key), if (path.isEmpty()) key else "$path.$key")
                    }
                }
                is org.json.JSONArray -> for (index in 0 until value.length()) {
                    rejectForbiddenKeys(value.get(index), "$path[$index]")
                }
                else -> Unit
            }
        }
    }
}
