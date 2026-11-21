package app.avatarpin.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.json.JSONObject
import java.io.File

/**
 * 能力矩阵读取与"只展示真实能力"的测试。
 *
 * 产品风险点：能力矩阵如果被代码硬编码或乐观断言，就会出现"界面上写着支持、实际导出成普通照片"
 * 的事故。这里把三条规则锁进测试：
 * 1. 一切能力必须来自 `contracts/export-capabilities.json`，代码里没有第二份真相；
 * 2. `blocked` 的能力永远不出现在可选输出里；
 * 3. 没有真机证据（evidence）的能力，状态**不许**是 verified。
 */
class ExportCapabilitiesTest {

    private val contractsDir: File by lazy {
        val root = System.getProperty("avatarpin.contracts.dir")?.let(::File) ?: File("../contracts")
        require(root.isDirectory) { "contracts dir not found: ${root.absolutePath}" }
        root
    }

    private fun load(): ExportCapabilities.PlatformCapabilities {
        val text = File(contractsDir, "export-capabilities.json").readText()
        return ExportCapabilities.android(ExportCapabilities.parse(JSONObject(text)))
    }

    @Test
    fun `parses android section of the shared contract`() {
        val android = load()
        assertEquals("android", android.platform)
        assertEquals("Android", android.displayName)
        assertTrue(android.inputs.isNotEmpty())
        assertTrue(android.outputs.isNotEmpty())
        assertTrue(android.degradeRules.isNotEmpty())
    }

    @Test
    fun `all statuses come from the known vocabulary`() {
        val android = load()
        for (input in android.inputs.values) {
            assertTrue("input ${input.id} has unknown status", ExportCapabilities.Status.entries.any { it == input.status })
        }
        for (output in android.outputs.values) {
            assertTrue("output ${output.id} has unknown status", ExportCapabilities.Status.entries.any { it == output.status })
        }
    }

    @Test
    fun `verified requires device evidence`() {
        val android = load()
        val unbacked = (android.inputs.values.map { it.id to it.status } + android.outputs.values.map { it.id to it.status })
            .filter { (_, status) -> status == ExportCapabilities.Status.VERIFIED }
        // 目前没有任何真机报告，所以本测试等于"禁止无证据的 verified"
        assertTrue(
            "no device reports exist yet, so no capability may claim verified: $unbacked",
            unbacked.isEmpty(),
        )
    }

    @Test
    fun `blocked capabilities are never offered`() {
        val android = load()
        val standard = android.inputByFamily("standardMotionPhoto")
        assertNotNull("contract must declare the standard motion photo input", standard)
        val available = android.outputsFor(standard!!).map { it.id }
        assertTrue("blocked output must not be offered: $available", "xiaomi-native-out" !in available)
        assertTrue("standard output should be offered for standard input: $available", "standard-motion-photo-1.0-out" in available)
        assertTrue("still output must NOT be offered for motion input: $available", "android-still-out" !in available)
        val stillInput = android.inputByFamily("stillImage")!!
        val stillAvailable = android.outputsFor(stillInput).map { it.id }
        assertTrue("still photo input must be exportable as a photo: $stillAvailable", "android-still-out" in stillAvailable)
    }

    @Test
    fun `recommended output prefers motion photo then still`() {
        val android = load()
        val motionInput = android.inputByFamily("standardMotionPhoto")!!
        assertEquals("standard-motion-photo-1.0-out", android.recommendedOutput(motionInput)!!.id)
        val stillInput = android.inputByFamily("stillImage")!!
        assertEquals("android-still-out", android.recommendedOutput(stillInput)!!.id)
        // 普通照片不可能导出成动态照片，必须有明确的用户提示
        assertNotNull(android.dynamicPhotoBlockedReason(stillInput))
        assertNull(android.dynamicPhotoBlockedReason(motionInput))
    }

    @Test
    fun `degrade rules are explicit and user facing`() {
        val android = load()
        val triggers = android.degradeRules.map { it.trigger }.toSet()
        assertTrue("HDR degradation must be announced", triggers.any { it.contains("HDR") })
        assertTrue("audio re-encode must be announced", triggers.any { it.contains("audio") })
        for (rule in android.degradeRules) {
            assertTrue("rule '${rule.trigger}' must explain to the user", rule.notice.isNotBlank())
        }
    }

    @Test
    fun `malformed contract fails loudly instead of degrading`() {
        try {
            ExportCapabilities.parse(JSONObject("{}"))
            fail("contract without platforms must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.isNotBlank())
        }
        try {
            ExportCapabilities.android(emptyMap())
            fail("missing android platform must be rejected")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("android"))
        }
    }
}
