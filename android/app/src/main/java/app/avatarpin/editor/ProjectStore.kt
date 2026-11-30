package app.avatarpin.editor

import app.avatarpin.model.AvatarPinProject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.json.JSONObject

/**
 * 上次编辑会话的本地存档：**源文件副本 + 工程 JSON**。
 *
 * ## 为什么存档里要放源文件
 *
 * 工程文件只存归一化坐标与 `avatarRef`，没有像素。要"重开继续编辑"，还需要那张照片本身。
 * 但 Photo Picker 给的 URI 授权**不跨进程重启**（重启后 `openInputStream` 会失败），
 * 所以只能把用户选中的原始字节复制一份到应用私有目录。
 *
 * 取舍（见 [ADR-0007](../../../../../../docs/decisions/0007-android-session-restore.md)）：
 *
 * - 复制原件字节，而不是只存预览：恢复后导出仍是**全分辨率**，不会静默降级成 1440px；
 * - 代价是私有目录多占一份照片体积（动态照片可能十几 MB）——因此设 64 MB 上限，超过就**放弃存档**
 *   并在 UI 上说明，而不是存个残缺的会话；
 * - 存档只用于"继续上次编辑"，卸载应用即删除；不随导出、不上传、不含位置信息（工程 JSON 本身禁止）。
 *
 * ## 失败策略
 *
 * 存档是"锦上添花"：写失败不能让正在进行的编辑崩掉，但**也不能假装成功**——
 * [save] 返回明确结果，UI 决定是否提示。读失败（JSON 损坏、字段非法、字节缺失）一律返回 `null`，
 * 让调用方干净地回到"没有存档"的状态，而不是弹出难以理解的异常。
 */
class ProjectStore(private val directory: File) {

    data class Snapshot(
        val project: AvatarPinProject,
        val sourceBytes: ByteArray,
        val mimeType: String?,
        val savedAt: String?,
    )

    sealed class SaveResult {
        /** 存档成功。 */
        data object Saved : SaveResult()

        /** 源文件太大（超过 [MAX_SOURCE_BYTES]），放弃存档以免占用过多私有空间。 */
        data object SkippedTooLarge : SaveResult()

        /** 写入失败；[reason] 是给用户看的中文原因。 */
        data class Failed(val reason: String) : SaveResult()
    }

    /**
     * 保存（覆盖）当前会话。
     *
     * @param sourceBytes 用户选中的原始文件字节（动态照片即整份容器）
     * @param mimeType ContentResolver 给出的 MIME；可能为 null，恢复时由探测逻辑自行判断
     */
    fun save(
        project: AvatarPinProject,
        sourceBytes: ByteArray,
        mimeType: String?,
        savedAt: String = isoNow(),
    ): SaveResult {
        if (sourceBytes.size > MAX_SOURCE_BYTES) return SaveResult.SkippedTooLarge
        return try {
            ensureDirectory()
            // 先写源文件再写工程：反过来的话，中途失败会留下"工程指向不存在的源"的半成品。
            writeAtomically(sourceFile, sourceBytes)
            writeAtomically(projectFile, project.toJsonString().toByteArray(Charsets.UTF_8))
            writeAtomically(metaFile, metaJson(mimeType, savedAt).toByteArray(Charsets.UTF_8))
            SaveResult.Saved
        } catch (error: IOException) {
            // 半成品必须清掉，否则下次启动可能读到一个"能解析但没有源文件"的会话。
            clear()
            SaveResult.Failed(error.message ?: "无法写入本地存档")
        } catch (error: Exception) {
            clear()
            SaveResult.Failed(error.message ?: "无法写入本地存档")
        }
    }

    /** 读取存档；不存在或损坏时返回 `null`。 */
    fun load(): Snapshot? {
        if (!hasSession()) return null
        val project = try {
            // 用严格解析：未知字段/禁用键一律抛错。存档是自家写的，读到异常内容说明被改过或损坏，
            // 这种情况宁可当作"没有存档"，也不能把可疑数据带进编辑流程。
            AvatarPinProject.fromJsonString(projectFile.readText(Charsets.UTF_8))
        } catch (error: Exception) {
            return null
        }
        val bytes = try {
            sourceFile.readBytes()
        } catch (error: IOException) {
            return null
        }
        if (bytes.isEmpty()) return null
        val meta = try {
            if (metaFile.isFile) JSONObject(metaFile.readText(Charsets.UTF_8)) else null
        } catch (error: Exception) {
            null
        }
        val mime = meta?.optString("mimeType")?.takeIf { it.isNotEmpty() }
        val savedAt = meta?.optString("savedAt")?.takeIf { it.isNotEmpty() }
        return Snapshot(project = project, sourceBytes = bytes, mimeType = mime, savedAt = savedAt)
    }

    /** 是否存在一份**完整**存档（工程 + 源文件都在）。 */
    fun hasSession(): Boolean = projectFile.isFile && sourceFile.isFile && sourceFile.length() > 0

    /** 删除存档（用户在 UI 上"清除本地数据"时调用）。 */
    fun clear() {
        projectFile.delete()
        sourceFile.delete()
        metaFile.delete()
        tmpFiles().forEach { it.delete() }
    }

    private fun ensureDirectory() {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("无法创建存档目录：${directory.absolutePath}")
        }
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val temp = File(directory, target.name + ".tmp")
        temp.writeBytes(bytes)
        try {
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (unsupported: Exception) {
            if (!temp.renameTo(target)) throw IOException("无法写入存档：${target.absolutePath}")
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private fun tmpFiles(): List<File> = directory.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }

    private fun metaJson(mimeType: String?, savedAt: String): String = JSONObject()
        .put("mimeType", mimeType ?: "")
        .put("savedAt", savedAt)
        .toString(2)

    private val projectFile: File get() = File(directory, "project.json")
    private val sourceFile: File get() = File(directory, "source.bin")
    private val metaFile: File get() = File(directory, "meta.json")

    companion object {
        const val DIR_NAME = "session"

        /** 存档源文件上限：超过就放弃存档（宁可没有"继续编辑"，也不吞掉几百 MB 私有空间）。 */
        const val MAX_SOURCE_BYTES = 64 * 1024 * 1024

        fun inAppFilesDir(filesDir: File): ProjectStore = ProjectStore(File(filesDir, DIR_NAME))

        private fun isoNow(): String =
            java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()
    }
}
