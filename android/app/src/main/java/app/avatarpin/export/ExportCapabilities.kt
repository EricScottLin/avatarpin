package app.avatarpin.export

import org.json.JSONObject

/**
 * 导出能力矩阵（Android 端）。
 *
 * 唯一真相源：`contracts/export-capabilities.json`（构建时被打包进 assets，见
 * `app/build.gradle.kts` 的 `copyContractsAssets` 任务）。
 *
 * 为什么不在代码里硬编码“支持动态照片”：能力取决于设备、系统版本、相机写入格式，
 * 只有真机验收过的组合才能声称 verified。矩阵的 status 取值：
 * - `verified`：真机验收通过（`docs/reports/ANDROID_DEVICE_REPORT.md` 有记录）；
 * - `codeReady`：代码与自动化测试完成，待真机；
 * - `experimental`：只做探测与安全降级；
 * - `blocked`：明确不支持 —— UI 必须隐藏或置灰，**不允许静默降级**。
 */
object ExportCapabilities {

    enum class Status(val wire: String) {
        VERIFIED("verified"),
        CODE_READY("codeReady"),
        EXPERIMENTAL("experimental"),
        BLOCKED("blocked"),
        ;

        val isAvailable: Boolean get() = this != BLOCKED

        companion object {
            fun fromWire(value: String): Status? = entries.firstOrNull { it.wire == value }
        }
    }

    /** 输入格式声明。 */
    data class InputFormat(
        val id: String,
        val family: String,
        val displayName: String,
        val status: Status,
        val evidence: String? = null,
    )

    /** 输出格式声明。 */
    data class OutputFormat(
        val id: String,
        val displayName: String,
        val resultKind: String,
        val userCopy: String? = null,
        val status: Status,
        val requires: List<String> = emptyList(),
        val evidence: String? = null,
    ) {
        /** 输入格式 id → 是否可用（按 requires 列表逐项判断）。 */
        fun isAvailableFor(input: InputFormat, formatById: Map<String, InputFormat?>): Boolean {
            if (status == Status.BLOCKED) return false
            if (requires.isEmpty()) return true
            val key = "input:${input.id}"
            if (key !in requires) return false
            val requirement = formatById[input.id] ?: return false
            return requirement.status.isAvailable
        }
    }

    /** 一条降级规则：触发条件 → 动作 → 给用户看的话。 */
    data class DegradeRule(
        val trigger: String,
        val action: String,
        val notice: String,
        val fallback: String? = null,
    )

    data class UnsupportedCapability(val capability: String, val userCopy: String, val status: Status)

    data class PlatformCapabilities(
        val platform: String,
        val displayName: String,
        val inputs: Map<String, InputFormat>,
        val outputs: Map<String, OutputFormat>,
        val unsupported: List<UnsupportedCapability>,
        /** 降级规则（顺序敏感，UI 文案直接引用）。 */
        val degradeRules: List<DegradeRule>,
    ) {
        /** 按格式家族找输入声明。 */
        fun inputByFamily(family: String): InputFormat? = inputs.values.firstOrNull { it.family == family }

        fun outputsFor(input: InputFormat): List<OutputFormat> = outputs.values.filter { output ->
            output.isAvailableFor(input, inputs)
        }

        /** 推荐输出：优先“标准动态照片”，否则“普通照片”。 */
        fun recommendedOutput(input: InputFormat): OutputFormat? {
            val available = outputsFor(input)
            return available.firstOrNull { it.resultKind == "motionPhoto" }
                ?: available.firstOrNull { it.id == "android-still-out" }
                ?: available.firstOrNull()
        }

        /** 用户可读的“为什么不能导出动态照片”。 */
        fun dynamicPhotoBlockedReason(input: InputFormat): String? {
            val motion = outputs.values.firstOrNull { it.resultKind == "motionPhoto" && it.id != "xiaomi-native-out" }
                ?: return "当前版本不支持动态照片导出"
            if (motion.status == Status.BLOCKED) return "当前设备不支持动态照片导出"
            if (!motion.requires.contains("input:${input.id}")) {
                return "当前输入格式（${input.displayName}）不能导出为动态照片；可导出为照片 + 视频"
            }
            return null
        }
    }

    /** 解析能力矩阵 JSON。空/畸形时抛异常（宁可启动失败，也不要静默降级成错误能力）。 */
    fun parse(json: JSONObject): Map<String, PlatformCapabilities> {
        val platforms = json.optJSONObject("platforms")
            ?: throw IllegalArgumentException("capabilities json missing 'platforms'")
        val degradeRules = ArrayList<DegradeRule>()
        json.optJSONArray("degradeRules")?.let { array ->
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                degradeRules += DegradeRule(
                    trigger = item.getString("trigger"),
                    action = item.optString("action", "explicitNotice"),
                    notice = item.getString("notice"),
                    fallback = item.optString("fallback").takeIf { it.isNotEmpty() },
                )
            }
        }
        val result = LinkedHashMap<String, PlatformCapabilities>()
        for (platformName in platforms.keys()) {
            val platformJson = platforms.getJSONObject(platformName)
            val inputs = LinkedHashMap<String, InputFormat>()
            platformJson.optJSONArray("inputFormats")?.let { array ->
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    val status = Status.fromWire(item.optString("status"))
                        ?: throw IllegalArgumentException("input ${item.optString("id")} has no status")
                    inputs[item.getString("id")] = InputFormat(
                        id = item.getString("id"),
                        family = item.getString("family"),
                        displayName = item.optString("displayName", item.getString("id")),
                        status = status,
                        evidence = item.optString("evidence").takeIf { it.isNotEmpty() },
                    )
                }
            }
            val outputs = LinkedHashMap<String, OutputFormat>()
            platformJson.optJSONArray("outputFormats")?.let { array ->
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    val status = Status.fromWire(item.optString("status"))
                        ?: throw IllegalArgumentException("output ${item.optString("id")} has no status")
                    val requires = ArrayList<String>()
                    item.optJSONArray("requires")?.let { req ->
                        for (k in 0 until req.length()) requires += req.getString(k)
                    }
                    outputs[item.getString("id")] = OutputFormat(
                        id = item.getString("id"),
                        displayName = item.optString("displayName", item.getString("id")),
                        resultKind = item.optString("resultKind", "photo"),
                        userCopy = item.optString("userCopy").takeIf { it.isNotEmpty() },
                        status = status,
                        requires = requires,
                        evidence = item.optString("evidence").takeIf { it.isNotEmpty() },
                    )
                }
            }
            val unsupported = ArrayList<UnsupportedCapability>()
            platformJson.optJSONArray("unsupported")?.let { array ->
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    unsupported += UnsupportedCapability(
                        capability = item.getString("capability"),
                        userCopy = item.optString("userCopy", item.getString("capability")),
                        status = Status.fromWire(item.optString("status", "blocked")) ?: Status.BLOCKED,
                    )
                }
            }
            result[platformName] = PlatformCapabilities(
                platform = platformName,
                displayName = platformJson.optString("displayName", platformName),
                inputs = inputs,
                outputs = outputs,
                unsupported = unsupported,
                degradeRules = degradeRules,
            )
        }
        return result
    }

    /** 本平台（Android）。 */
    fun android(capabilities: Map<String, PlatformCapabilities>): PlatformCapabilities =
        capabilities["android"] ?: throw IllegalStateException("capabilities json has no 'android' platform")
}
