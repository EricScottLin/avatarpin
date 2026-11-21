package app.avatarpin.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * `AvatarPinProject.json` v1 模型与契约的互操作测试。
 *
 * 三条硬约束：
 * 1. 契约示例（`contracts/examples` 下的示例文件）必须能读进来、再原样写回去（往返一致）；
 * 2. 写入端绝不产出契约禁止的字段（隐私：路径/相册标识/人脸特征）；
 * 3. 版本不兼容时**显式失败**，不做"尽力而为"的猜测。
 */
class AvatarPinProjectJsonTest {

    private val contractsDir: File by lazy {
        val root = System.getProperty("avatarpin.contracts.dir")
            ?.let(::File)
            ?: File("../contracts")
        require(root.isDirectory) { "contracts dir not found: ${root.absolutePath}" }
        root
    }

    private fun example(name: String): JSONObject =
        JSONObject(File(contractsDir, "examples/$name").readText())

    @Test
    fun `still photo example round trips through the model`() {
        val original = example("still-photo.AvatarPinProject.json")
        val project = AvatarPinProject.fromJson(original)
        assertEquals(3, project.people.size)
        assertEquals(1, project.stickers.size)
        assertEquals(2, project.people.count { it.status == SlotStatus.READY })

        val rewritten = project.toJson()
        assertEquals("round trip must preserve every field", canonicalText(original), canonicalText(rewritten))
    }

    @Test
    fun `motion photo example round trips through the model`() {
        val original = example("motion-photo.AvatarPinProject.json")
        val project = AvatarPinProject.fromJson(original)
        assertTrue("motion photo source must be flagged", project.source.isMotionPhoto)
        assertTrue("motion photo must have a duration", (project.source.durationMs ?: 0L) > 0)
        assertEquals(canonicalText(original), canonicalText(project.toJson()))
    }

    @Test
    fun `face track uncertain ranges survive serialization`() {
        val track = FaceTrack(
            interpolation = Interpolation.LINEAR,
            source = KeyframeSource.USER_CORRECTION,
            anchorTimestampMs = 0,
            keyframes = listOf(
                Keyframe(0, 0.3, 0.4, 0.1, 0.12, 0.9, KeyframeSource.AUTOMATIC),
                Keyframe(1000, 0.4, 0.42, 0.11, 0.13, 0.8, KeyframeSource.USER_CORRECTION),
            ),
            uncertainRangesMs = listOf(200L..400L, 900L..900L),
        )
        val back = FaceTrack.fromJson(track.toJson())
        assertEquals(track, back)
        // 契约要求 uncertainRangesMs 是 [startMs, endMs] 二元数组，而不是对象
        val range = track.toJson().getJSONArray("uncertainRangesMs").getJSONArray(0)
        assertEquals(200L, range.getLong(0))
        assertEquals(400L, range.getLong(1))
    }

    @Test
    fun `unknown schema version is rejected loudly`() {
        val json = example("still-photo.AvatarPinProject.json").put("schemaVersion", 2)
        try {
            AvatarPinProject.fromJson(json)
            fail("future schemaVersion must not be silently accepted")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("schemaVersion"))
        }
    }

    @Test
    fun `serializer never writes forbidden privacy keys`() {
        val project = AvatarPinProject.fromJson(example("motion-photo.AvatarPinProject.json"))
        val text = project.toJsonString()
        for (forbidden in FORBIDDEN_KEYS) {
            assertTrue("writer must not emit '$forbidden'", !text.contains("\"$forbidden\"", ignoreCase = true))
        }
        for (forbidden in listOf("/storage/", "/Users/", "/home/", "file://", "content://", "ph://")) {
            assertTrue("writer must not emit path-like value '$forbidden'", !text.contains(forbidden))
        }
    }

    @Test
    fun `contract lists the same forbidden keys as the writer guard`() {
        val schema = JSONObject(File(contractsDir, "avatarpin-project.schema.json").readText())
        val forbidden = schema.getJSONArray("x-forbiddenKeys")
        val fromSchema = (0 until forbidden.length()).map { forbidden.getString(it) }.toSet()
        // schema 里存的是通配模式（`*path*`、`gps*`、`*name*` …）。这里做双向覆盖检查：
        // 1) 每条模式必须能被写入端守卫的某个“敏感词”命中；
        // 2) 守卫列表里的每个词也必须被至少一条模式覆盖 —— 防止契约删了、代码还留着。
        val sensitiveWords = FORBIDDEN_KEYS
        val uncoveredPatterns = fromSchema.filter { pattern ->
            // 比较口径：去掉通配符、分隔符、大小写后做双向子串匹配
            // （`name` ↔ `personName`、`uri` ↔ `thumbnailPath` 这类命名差异也能对上）
            val bare = pattern.replace("*", "").replace("_", "").replace("-", "").lowercase()
            sensitiveWords.none { word ->
                val w = word.replace("_", "").replace("-", "").lowercase()
                w == bare || w.contains(bare) || bare.contains(w)
            }
        }
        assertTrue("schema patterns not guarded by writer: $uncoveredPatterns", uncoveredPatterns.isEmpty())
        val unpatternedWords = sensitiveWords.filter { word ->
            fromSchema.none { pattern -> word.lowercase().replace("_", "").contains(pattern.trim('*').lowercase()) }
        }
        assertEquals("writer guards words the contract does not forbid", emptyList<String>(), unpatternedWords)
    }

    @Test
    fun `defaults match the design contract`() {
        val auto = AutoPlacement()
        assertEquals("default avatar diameter = face width x 1.15", 1.15, auto.scale, 1e-9)
        val placement = Placement()
        assertNull("manual placement starts empty: manual edits always win once set", placement.manual)
        assertEquals(SlotStatus.UNASSIGNED, SlotStatus.fromWire("unassigned"))
        assertEquals(SlotStatus.TRACKING_UNCERTAIN, SlotStatus.fromWire("trackingUncertain"))
        assertEquals(false, SlotStatus.UNASSIGNED.isExportable)
        assertEquals(true, SlotStatus.READY.isExportable)
    }

    @Test
    fun `unknown fields are rejected instead of silently dropped`() {
        // schema 是 additionalProperties:false：未知字段要么是协议 bug，要么是旧版残留。
        // 静默忽略会让"贴纸丢了""手动位置没保存"这类问题无声发生，所以必须报错。
        val json = example("still-photo.AvatarPinProject.json").put("sneakyField", 1)
        try {
            AvatarPinProject.fromJson(json)
            fail("unknown top-level field must not be accepted")
        } catch (expected: IllegalArgumentException) {
            assertTrue("错误信息要指出字段名：${expected.message}", expected.message!!.contains("sneakyField"))
        }
    }

    @Test
    fun `project files carrying biometric or location data are rejected on read`() {
        // 写端不会产生这些键；但第三方/旧版工程文件可能带着，读端必须拒绝，
        // 否则人脸特征模板会顺理成章地落进 App 的沙盒文件里。
        val base = example("still-photo.AvatarPinProject.json")
        for (leak in listOf("faceVector", "facePrint", "biometricTemplate", "latitude", "gpsLatitude", "phAssetId", "localPath")) {
            val people = base.getJSONArray("people")
            val first = people.getJSONObject(0)
            val patched = JSONObject(first.toString()).put(leak, "leaked")
            val withLeak = JSONObject(base.toString())
            withLeak.put("people", org.json.JSONArray().put(patched))
            try {
                AvatarPinProject.fromJson(withLeak)
                fail("read must reject forbidden field '$leak'")
            } catch (expected: IllegalArgumentException) {
                assertTrue("错误信息要说明原因：${expected.message}", expected.message!!.contains("forbidden"))
            }
        }
    }

    @Test
    fun `forbidden key patterns are identical to the schema`() {
        val schema = JSONObject(File(contractsDir, "avatarpin-project.schema.json").readText())
        val fromSchema = (0 until schema.getJSONArray("x-forbiddenKeys").length())
            .map { schema.getJSONArray("x-forbiddenKeys").getString(it) }
            .toSet()
        assertEquals("代码里的禁止键必须与 schema 逐条相同", fromSchema, AvatarPinProject.FORBIDDEN_KEY_PATTERNS.toSet())
    }

    @Test
    fun `minimal project serializes required fields only`() {
        val project = AvatarPinProject(
            canvas = Canvas(Orientation.UP, 100, 200),
            source = SourceInfo(SourceInfo.SourceKind.PHOTO, isMotionPhoto = false),
            people = emptyList(),
        )
        val json = project.toJson()
        assertTrue(json.has("schemaVersion"))
        assertTrue(json.has("canvas"))
        assertTrue(json.has("source"))
        assertTrue(json.has("people"))
        assertTrue(json.has("stickers"))
        assertTrue("updatedAt is optional and must not be written as null", !json.has("updatedAt"))
        assertNotNull(AvatarPinProject.fromJson(json))
    }

    @Test
    fun `orientation and canvas survive orientation change`() {
        val rotated = Canvas(Orientation.RIGHT, 3024, 4032)
        val back = Canvas.fromJson(rotated.toJson())
        assertEquals(Orientation.RIGHT, back.orientation)
        assertEquals(3024, back.width)
        assertEquals(4032, back.height)
        assertEquals(Orientation.LEFT, Orientation.fromWire("left"))
        assertNull(Orientation.fromWire("sideways"))
    }

    // ---------------------------------------------------------------- helpers

    private companion object {
        /** 契约 `x-forbiddenKeys` 的子集：任何一项出现在输出里都是隐私事故。 */
        val FORBIDDEN_KEYS = listOf(
            // 路径类
            "path", "filePath", "localPath", "cachePath", "thumbnailPath", "uri", "url",
            // 相册/云端标识
            "assetIdentifier", "localIdentifier", "phAssetLocalIdentifier", "phAssetId", "cloudId",
            // 人脸特征（生物识别模板，属于最敏感的隐私数据）
            "faceEmbedding", "faceVector", "embedding", "descriptor", "facePrint", "biometricTemplate",
            // 位置
            "gps", "gpsLatitude", "exifGps", "latitude", "longitude", "location",
            // 身份信息
            "name", "personName", "email", "phone",
        )

        /** 规范化文本：递归排序键、并省略契约里可省略的 null（如 `lockedDiameter: null`）。 */
        fun canonicalText(json: JSONObject): String = canonical(json).toString()

        private val OPTIONAL_NULLS = setOf("lockedDiameter", "updatedAt", "durationMs", "coverTimestampMs")

        /** 这些字段的"零值"等价于缺省（可选字段），比较时视为相同。 */
        private val OPTIONAL_ZERO = mapOf("rotationDeg" to 0.0)

        private fun prune(value: Any?): Any? = when (value) {
            is JSONObject -> JSONObject().also { out ->
                for (key in value.keys()) {
                    val item = value.get(key)
                    if (item == JSONObject.NULL && key in OPTIONAL_NULLS) continue
                    if (key in OPTIONAL_ZERO && item is Number && item.toDouble() == OPTIONAL_ZERO[key]) continue
                    out.put(key, prune(item))
                }
            }
            is org.json.JSONArray -> org.json.JSONArray().also { out ->
                for (i in 0 until value.length()) out.put(prune(value.get(i)))
            }
            else -> value
        }

        /** 递归按键名排序，消除字段顺序差异（比较语义而不是文本）。 */
        fun canonical(raw: Any?): Any? = when (val value = prune(raw)) {
            is JSONObject -> {
                val keys = value.keys().asSequence().toList().sorted()
                JSONObject().also { out ->
                    for (key in keys) out.put(key, canonical(value.get(key)))
                }
            }
            is org.json.JSONArray -> {
                val out = org.json.JSONArray()
                for (i in 0 until value.length()) out.put(canonical(value.get(i)))
                out
            }
            else -> value
        }
    }
}
