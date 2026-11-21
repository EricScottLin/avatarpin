package app.avatarpin.export

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 隐私闸门（构建产物级）：合并后的 manifest **不允许**出现联网/账户相关权限。
 *
 * 为什么需要这个测试：`com.google.mlkit:face-detection` 的 AAR 自己声明了
 * `INTERNET` 与 `ACCESS_NETWORK_STATE`（它的可选模型下载链路用），合并后就会出现在 APK 里。
 * 单测跑在 JVM 上、拿不到 APK，所以这里直接读 Gradle 的**合并产物**
 * `app/build/intermediates/packaged_manifests/.../AndroidManifest.xml`
 * ——它是 `assembleDebug` / `testDebugUnitTest` 的前置任务生成的，内容和最终 APK 一致。
 *
 * 失败时怎么办：不要在这里放宽断言，去 `app/src/main/AndroidManifest.xml`
 * 用 `tools:node="remove"` 撤掉对应权限。
 */
class ManifestPrivacyTest {

    private fun mergedManifest(): File {
        val candidates = listOf(
            File("build/intermediates/packaged_manifests/debug/processDebugManifestForPackage/AndroidManifest.xml"),
            File("app/build/intermediates/packaged_manifests/debug/processDebugManifestForPackage/AndroidManifest.xml"),
        )
        val found = candidates.firstOrNull { it.isFile }
        // 直接把路径写进断言消息：合并产物位置变了要让人一眼看到，而不是"文件找不到"的黑话
        assertTrue(
            "找不到合并后的 AndroidManifest.xml（找过：${candidates.joinToString { it.absolutePath }}）",
            found != null,
        )
        return found!!
    }

    @Test
    fun `merged manifest declares no network permissions`() {
        val text = mergedManifest().readText()
        listOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.ACCESS_WIFI_STATE",
            "android.permission.GET_ACCOUNTS",
            "com.google.android.gms.permission.AD_ID",
        ).forEach { permission ->
            // tools:node="remove" 之后，合并产物里连声明都不该有
            assertTrue("合并后的 manifest 不得声明 $permission", !text.contains("$permission\""))
        }
    }

    @Test
    fun `merged manifest keeps only the permissions the product needs`() {
        val text = mergedManifest().readText()
        val declared = Regex("""<uses-permission\b[^>]*android:name="([^"]+)"""")
            .findAll(text)
            .map { it.groupValues[1] }
            .toSet()
        // 允许清单要显式写出来：多一个权限就是一次隐私承诺的松动，必须有人审。
        val allowed = setOf(
            "android.permission.ACCESS_MEDIA_LOCATION", // 读取动态照片里视频所在位置所需（本地）
            "app.avatarpin.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION", // AndroidX 内部广播保护
        )
        val unexpected = declared - allowed
        assertTrue("出现未审阅的权限：$unexpected（当前全部：$declared）", unexpected.isEmpty())
    }

    @Test
    fun `app is marked as not backing up data`() {
        // 备份会把"本地"数据送到云端，与"不上传"承诺冲突
        val text = mergedManifest().readText()
        assertTrue("必须关闭 allowBackup", text.contains("android:allowBackup=\"false\""))
        assertTrue("必须设置 dataExtractionRules", text.contains("dataExtractionRules"))
    }
}
