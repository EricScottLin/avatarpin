package app.avatarpin.editor

import app.avatarpin.render.AvatarCompositor
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 头像素材的本地仓库：`avatarRef` ↔ 磁盘上的 PNG 文件。
 *
 * ## 为什么需要它
 *
 * 工程文件里只存 `avatarRef`（不透明引用），不存图片字节——这是契约的硬约束
 * （`x-forbiddenKeys` 连路径都不允许出现）。所以"工程的再编辑"必须先有地方
 * 把 `local-<hash>` 解析回一张图，否则用户切到后台、进程被回收后，
 * 之前挑的头像就全丢了。
 *
 * ## 设计取舍
 *
 * - **内容寻址**：ref 由 [AvatarStore.refFor] 按像素内容算出，同一张图反复保存
 *   只会有一份文件（幂等），也天然避免"同一头像被存 N 份"。
 * - **落盘一律重绘为 PNG**：`encodePng` 走 `Bitmap.compress(PNG)`，EXIF/GPS 不可能被带进来。
 * - **原子写入**：先写同目录临时文件再 rename，避免断电/被杀进程后留下半张图。
 * - **ref 白名单**：只接受本仓库自己产生的 `local-<16 位小写十六进制>`。
 *   `uuid:` / `asset:` 前缀属于"引用工程里已保存的头像"，不由本仓库管理；
 *   含 `/`、`..`、大小写混杂或超长的 ref 一律视为非法——这样即使工程文件被手工改过，
 *   也无法借 `avatarRef` 读到沙盒外的任何文件。
 */
class AvatarRepository(private val directory: File) {

    /**
     * 保存头像并返回它的引用（内容寻址，同一内容重复保存是幂等的）。
     *
     * @param image 已裁好的圆形头像（最长边 ≤ [AvatarStore.AVATAR_MAX_SIZE]）
     * @param ref 仅在"必须沿用既有 ref"时传入（例如从工程里读回来的引用）；
     *            正常情况留空，由内容哈希决定。
     * @throws IllegalArgumentException ref 非法，或图片无法编码
     * @throws IOException 磁盘写入失败
     */
    fun put(image: AvatarCompositor.RgbaImage, ref: String = AvatarStore.refFor(image)): String {
        require(isValidRef(ref)) { "非法的 avatarRef：$ref" }
        ensureDirectory()
        val bytes = AvatarCodec.encodePng(image)
        val target = fileFor(ref)
        val temp = File(directory, "$ref.png.tmp")
        try {
            temp.writeBytes(bytes)
            // 同目录 rename 是原子的：要么看到旧文件，要么看到完整的旧/新文件，
            // 不会出现"读到一个写了一半的 PNG"。
            moveAtomically(temp, target)
        } catch (error: IOException) {
            temp.delete()
            throw error
        } finally {
            if (temp.exists()) temp.delete()
        }
        return ref
    }

    /**
     * 按引用读取头像。
     *
     * 返回 `null` 表示"这张头像不在了"——调用方必须把它当成用户可见的异常处理
     * （提示重新选择），**不能**悄悄用一个灰色占位圆导出，那会产出半成品。
     */
    fun get(ref: String): AvatarCompositor.RgbaImage? {
        // 先校验再碰文件系统：非法 ref 连 exists() 都不该调用，
        // 否则 `../../` 这类输入会去探测沙盒外的路径是否存在（信息泄露）。
        if (!isValidRef(ref)) return null
        val file = fileFor(ref)
        if (!file.isFile) return null
        return try {
            val image = AvatarCodec.decodePng(file.readBytes())
            // 截断的 PNG 有时能"解码成功"但只剩 1×1 甚至 0 字节内容——
            // 这种素材贴上去就是一个小点，必须当作"不在了"。
            if (image.width < MIN_USABLE_SIDE || image.height < MIN_USABLE_SIDE) null else image
        } catch (error: Exception) {
            // 损坏/被截断/被替换成别的格式：当作"不在了"，而不是让编辑流程崩溃。
            null
        }
    }

    fun contains(ref: String): Boolean = isValidRef(ref) && fileFor(ref).isFile

    fun delete(ref: String): Boolean = isValidRef(ref) && fileFor(ref).delete()

    /** 清空本仓库（UI 上的"清除本地头像"）。返回删除数量。 */
    fun clear(): Int {
        if (!directory.isDirectory) return 0
        return directory.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".png") }
            ?.count { it.delete() }
            ?: 0
    }

    /** 当前仓库里的全部合法引用（按文件名排序，便于测试与调试）。 */
    fun refs(): List<String> {
        if (!directory.isDirectory) return emptyList()
        return directory.listFiles()
            .orEmpty()
            .filter { it.isFile && it.name.endsWith(".png") }
            .map { it.name.removeSuffix(".png") }
            .filter { isValidRef(it) }
            .sorted()
    }

    private fun ensureDirectory() {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("无法创建头像目录：${directory.absolutePath}")
        }
    }

    private fun fileFor(ref: String): File = File(directory, "$ref.png")

    private fun moveAtomically(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (unsupported: Exception) {
            // 某些文件系统（罕见）不支持 ATOMIC_MOVE，退化为普通 rename。
            if (!source.renameTo(target)) {
                throw IOException("无法写入头像文件：${target.absolutePath}")
            }
        }
    }

    companion object {
        const val DIR_NAME = "avatars"

        /** 小于这个边长的解码结果视为损坏（真人头像裁切最小也有几十像素）。 */
        const val MIN_USABLE_SIDE = 8

        /** 本仓库管理的 ref 形式；刻意比契约的 `local-*` 更窄，避免路径穿越。 */
        private val REF_PATTERN = Regex("^local-[0-9a-f]{16}$")

        fun isValidRef(ref: String): Boolean = REF_PATTERN.matches(ref)

        /** 应用私有目录下的默认仓库（`getApplication<Application>().filesDir/avatars`）。 */
        fun inAppFilesDir(filesDir: File): AvatarRepository =
            AvatarRepository(File(filesDir, DIR_NAME))
    }
}
