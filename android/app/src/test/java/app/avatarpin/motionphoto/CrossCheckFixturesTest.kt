package app.avatarpin.motionphoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **跨实现交叉校验**：同一批合成样本，Android 的 Kotlin 探测实现与
 * `fixtures/manifest.json` 里声明的预期结论必须完全一致。
 *
 * 这些样本由 `fixtures/tools/make_fixtures.py` 生成（纯 Python、无第三方库），
 * Rust 侧 `cargo run --example verify_fixtures` 跑的是同一份 manifest。
 * 三方（Python 生成器 / Kotlin / Rust）结论必须一致，否则任一实现漂移都会被这里抓住。
 */
class CrossCheckFixturesTest {

    private val fixturesRoot: File by lazy {
        // 顺序：显式系统属性 → 仓库布局（app 的上两级）→ 当前目录兜底
        val override = System.getProperty("avatarpin.fixtures.dir")
        when {
            override != null -> File(override)
            File("../fixtures").isDirectory -> File("../fixtures")
            File("fixtures").isDirectory -> File("fixtures")
            else -> error("找不到 fixtures 目录，可用 -Davatarpin.fixtures.dir 指定")
        }
    }

    private fun manifest(): Manifest = Manifest.parse(File(fixturesRoot, "manifest.json").readText())

    @Test
    fun `manifest exists and declares samples`() {
        val manifest = manifest()
        assertTrue("manifest should declare samples", manifest.samples.isNotEmpty())
        assertTrue(
            "all fixture files must exist",
            manifest.samples.all { File(fixturesRoot, it.file).isFile },
        )
    }

    @Test
    fun `every fixture matches its manifest expectation`() {
        val manifest = manifest()
        val failures = mutableListOf<String>()
        for (sample in manifest.samples) {
            val file = File(fixturesRoot, sample.file)
            val bytes = file.readBytes()
            val expectsError = sample.expected["motionPhoto"] == "error"
            val result = try {
                MotionPhotoProbe.probe(bytes)
            } catch (error: MotionPhotoProbe.ProbeError) {
                if (!expectsError) failures += "${sample.id}: unexpected error ${error.message}"
                continue
            }
            if (result == null) {
                if (sample.expected["motionPhoto"] == true) failures += "${sample.id}: expected motion photo, got plain"
                continue
            }
            if (expectsError) {
                failures += "${sample.id}: expected error, got ${result.family}"
                continue
            }
            sample.expected["family"]?.let { family ->
                if (result.family.wireName != family) failures += "${sample.id}: family ${result.family.wireName} != $family"
            }
            sample.expected["durationMs"]?.let { duration ->
                if (result.video.durationMs != (duration as Number).toLong()) {
                    failures += "${sample.id}: durationMs ${result.video.durationMs} != $duration"
                }
            }
            sample.expected["hasAudio"]?.let { audio ->
                if (result.video.hasAudio != audio) failures += "${sample.id}: hasAudio ${result.video.hasAudio} != $audio"
            }
            sample.expected["coverMs"]?.let { cover ->
                if (result.cover.coverMs != (cover as Number).toLong()) {
                    failures += "${sample.id}: coverMs ${result.cover.coverMs} != $cover"
                }
            }
            sample.expected["presentationUs"]?.let { us ->
                if (result.cover.presentationUs != (us as Number).toLong()) {
                    failures += "${sample.id}: presentationUs ${result.cover.presentationUs} != $us"
                }
            }
            if (sample.expected.containsKey("presentationUs") && sample.expected["presentationUs"] == null &&
                result.cover.presentationUs != null
            ) {
                failures += "${sample.id}: presentationUs should be absent but was ${result.cover.presentationUs}"
            }
        }
        assertEquals("fixtures cross-check failures:\n" + failures.joinToString("\n"), emptyList<String>(), failures)
    }

    @Test
    fun `probe reads from file handles the same way as from bytes`() {
        val manifest = manifest()
        for (sample in manifest.samples) {
            if (sample.expected["motionPhoto"] != true) continue
            val file = File(fixturesRoot, sample.file)
            val fromFile = MotionPhotoProbe.probe(file)
            val fromBytes = MotionPhotoProbe.probe(file.readBytes())
            assertNotNull("${sample.id}: file probe returned null", fromFile)
            assertNotNull("${sample.id}: byte probe returned null", fromBytes)
            assertEquals("${sample.id}: file/bytes disagree on family", fromBytes!!.family, fromFile!!.family)
            assertEquals("${sample.id}: file/bytes disagree on video length", fromBytes.video.range.length, fromFile.video.range.length)
            assertEquals("${sample.id}: file/bytes disagree on audio", fromBytes.video.hasAudio, fromFile.video.hasAudio)
        }
    }

    @Test
    fun `fixture paths are not absolute and do not leak privacy data`() {
        val manifest = manifest()
        for (sample in manifest.samples) {
            assertTrue("${sample.id} path must be relative", !sample.file.startsWith("/"))
            assertTrue("${sample.id} must stay under media/", sample.file.startsWith("media/"))
        }
        val raw = File(fixturesRoot, "manifest.json").readText()
        for (forbidden in listOf("/home/", "/Users/", "/data/", "C:\\\\", "hash:", "sha256:")) {
            assertTrue("manifest must not contain '$forbidden'", !raw.contains(forbidden))
        }
    }
}

/** 只解析 manifest 用得到的字段（保持测试无第三方依赖）。 */
internal class Manifest(val samples: List<Sample>) {

    class Sample(
        val id: String,
        val file: String,
        val expected: Map<String, Any?>,
    )

    companion object {
        fun parse(text: String): Manifest {
            val root = MiniJson.parse(text) as Map<*, *>
            val samples = (root["samples"] as List<*>).map { raw ->
                val map = raw as Map<*, *>
                @Suppress("UNCHECKED_CAST")
                Sample(
                    id = map["id"] as String,
                    file = map["file"] as String,
                    expected = map["expected"] as Map<String, Any?>,
                )
            }
            return Manifest(samples)
        }
    }
}

/** 极简 JSON 读取器（仅供测试使用，比引入 org.json 更贴近契约文件的真实解析路径）。 */
internal object MiniJson {

    fun parse(text: String): Any? {
        val cursor = intArrayOf(0)
        val value = value(text, cursor)
        skipWhitespace(text, cursor)
        require(cursor[0] == text.length) { "trailing data at ${cursor[0]}" }
        return value
    }

    private fun skipWhitespace(text: String, cursor: IntArray) {
        while (cursor[0] < text.length && text[cursor[0]].isWhitespace()) cursor[0]++
    }

    private fun value(text: String, cursor: IntArray): Any? {
        skipWhitespace(text, cursor)
        return when (val c = text[cursor[0]]) {
            '{' -> obj(text, cursor)
            '[' -> array(text, cursor)
            '"' -> string(text, cursor)
            't' -> literal(text, cursor, "true", true)
            'f' -> literal(text, cursor, "false", false)
            'n' -> literal(text, cursor, "null", null)
            else -> {
                require(c == '-' || c.isDigit()) { "unexpected char '$c' at ${cursor[0]}" }
                number(text, cursor)
            }
        }
    }

    private fun literal(text: String, cursor: IntArray, word: String, result: Any?): Any? {
        require(text.startsWith(word, cursor[0])) { "bad literal at ${cursor[0]}" }
        cursor[0] += word.length
        return result
    }

    private fun number(text: String, cursor: IntArray): Any {
        val start = cursor[0]
        while (cursor[0] < text.length && (text[cursor[0]].isDigit() || text[cursor[0]] in "-+.eE")) cursor[0]++
        return text.substring(start, cursor[0]).toDouble()
    }

    private fun string(text: String, cursor: IntArray): String {
        require(text[cursor[0]] == '"')
        cursor[0]++
        val out = StringBuilder()
        while (true) {
            when (val c = text[cursor[0]++]) {
                '"' -> return out.toString()
                '\\' -> when (val esc = text[cursor[0]++]) {
                    '"' -> out.append('"')
                    '\\' -> out.append('\\')
                    '/' -> out.append('/')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000C')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    'u' -> {
                        out.append(text.substring(cursor[0], cursor[0] + 4).toInt(16).toChar())
                        cursor[0] += 4
                    }
                    else -> error("bad escape \\$esc")
                }
                else -> out.append(c)
            }
        }
    }

    private fun array(text: String, cursor: IntArray): List<Any?> {
        cursor[0]++ // [
        val out = mutableListOf<Any?>()
        skipWhitespace(text, cursor)
        if (text[cursor[0]] == ']') {
            cursor[0]++
            return out
        }
        while (true) {
            out += value(text, cursor)
            skipWhitespace(text, cursor)
            when (text[cursor[0]++]) {
                ',' -> continue
                ']' -> return out
                else -> error("bad array at ${cursor[0]}")
            }
        }
    }

    private fun obj(text: String, cursor: IntArray): Map<String, Any?> {
        cursor[0]++ // {
        val out = LinkedHashMap<String, Any?>()
        skipWhitespace(text, cursor)
        if (text[cursor[0]] == '}') {
            cursor[0]++
            return out
        }
        while (true) {
            skipWhitespace(text, cursor)
            val key = string(text, cursor)
            skipWhitespace(text, cursor)
            require(text[cursor[0]++] == ':')
            out[key] = value(text, cursor)
            skipWhitespace(text, cursor)
            when (text[cursor[0]++]) {
                ',' -> continue
                '}' -> return out
                else -> error("bad object at ${cursor[0]}")
            }
        }
    }
}
