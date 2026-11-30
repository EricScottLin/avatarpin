package app.avatarpin.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import android.net.Uri
import app.avatarpin.editor.AvatarRepository
import app.avatarpin.editor.AvatarStore
import app.avatarpin.editor.EditorCore
import app.avatarpin.editor.EditorSession
import app.avatarpin.editor.ProjectStore
import app.avatarpin.media.MediaStoreWriter
import app.avatarpin.motionphoto.MotionPhotoExporter
import app.avatarpin.motionphoto.MotionPhotoProbe
import app.avatarpin.render.AvatarCompositor
import app.avatarpin.render.AvatarGeometry
import app.avatarpin.render.InteractionGeometry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 编辑器界面状态（不可变快照；撤销栈保存它的拷贝）。
 *
 * 刻意把"要显示什么"和"编辑状态机"分开：所有编辑动作都走 [EditorCore]，
 * ViewModel 只负责"记录历史 + 切换选择 + 触发异步任务"，这样 UI 层不会藏业务规则。
 */
data class EditorUiState(
    val stage: Stage = Stage.Empty,
    /** 预览底图（已按 EXIF 摆正，长边 ≤ [PREVIEW_MAX_SIDE]）。 */
    val background: AvatarCompositor.RgbaImage? = null,
    val project: app.avatarpin.model.AvatarPinProject? = null,
    val avatars: Map<String, AvatarCompositor.RgbaImage> = emptyMap(),
    val avatarOrder: List<String> = emptyList(),
    val selectedPersonId: String? = null,
    val playing: Boolean = false,
    val playheadMs: Long = 0,
    val progress: String? = null,
    val warnings: List<String> = emptyList(),
    val toast: String? = null,
    val error: String? = null,
    val exports: List<ExportRecord> = emptyList(),
    val canUndo: Boolean = false,
    /** 本地是否存在可恢复的上次编辑会话（决定空态是否显示「继续上次编辑」）。 */
    val canRestore: Boolean = false,
) {
    enum class Stage { Empty, Loading, Editing, Exporting }

    companion object {
        /** 预览底图长边上限：1440 足够看清人脸，又不至于把大图整张塞进内存。 */
        const val PREVIEW_MAX_SIDE = 1440
    }

    data class ExportRecord(val label: String, val path: String, val note: String, val ok: Boolean)
}

/**
 * 编辑器 ViewModel：持有当前照片、编辑状态与撤销栈。
 *
 * 线程模型：所有重活（解码、检测、跟踪、导出）都在 [Dispatchers.IO]；
 * UI 只拿到不可变快照。[EditorSession] 是同步阻塞 API，所以直接 `withContext` 包住。
 */
class EditorViewModel(application: Application) : AndroidViewModel(application) {

    /**
     * 头像素材的本地仓库（应用私有目录 `files/avatars`）。
     *
     * 落盘的意义：`avatarRef` 是内容寻址的不透明引用，只有图片还在磁盘上，
     * 「重新打开工程」才可能把引用解析回同一张图。写失败不能当成无事发生——
     * 用户会以为头像保存住了，重启后却发现没了。
     */
    private val avatarRepository: AvatarRepository by lazy {
        AvatarRepository.inAppFilesDir(getApplication<Application>().filesDir)
    }

    /** 上次编辑会话的本地存档（源文件副本 + 工程 JSON），见 `ProjectStore` 与 ADR-0007。 */
    private val projectStore: ProjectStore by lazy {
        ProjectStore.inAppFilesDir(getApplication<Application>().filesDir)
    }

    init {
        // 只做一次"有没有存档"的探测；真正的读取在用户点「继续上次编辑」时发生，
        // 避免启动就解码一张大图、把冷启动拖慢。
        viewModelScope.launch {
            val available = withContext(Dispatchers.IO) { projectStore.hasSession() }
            _state.update { it.copy(canRestore = available) }
        }
    }

    private val session = EditorSession(application)
    private val _state = MutableStateFlow(EditorUiState())
    val state: StateFlow<EditorUiState> = _state.asStateFlow()

    private var opened: EditorSession.Opened? = null
    private val undoStack = ArrayDeque<app.avatarpin.model.AvatarPinProject>()
    private val redoStack = ArrayDeque<app.avatarpin.model.AvatarPinProject>()
    private val undoLimit = 40

    // ------------------------------------------------------------ 导入

    fun open(uri: Uri) {
        _state.update { it.copy(stage = EditorUiState.Stage.Loading, progress = "读取图片…", error = null, warnings = emptyList()) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    session.open(uri) { message -> _state.update { it.copy(progress = message) } }
                }
            }
            val background = if (result.isSuccess) {
                // 预览底图单独解码成小图：大图（例如 5000×4000）直接给 Compose 会 OOM
                runCatching {
                    withContext(Dispatchers.IO) {
                        app.avatarpin.media.ImageCodec.decode(result.getOrThrow().sourceBytes, EditorUiState.PREVIEW_MAX_SIDE)
                    }
                }.getOrNull()
            } else {
                null
            }
            result.onSuccess { openedSession ->
                opened = openedSession
                undoStack.clear()
                redoStack.clear()
                val warnings = ArrayList(openedSession.trackWarnings)
                if (openedSession.hasGps) {
                    warnings += "原图含位置信息：本应用不会读取或保存经纬度，导出文件也不含位置"
                }
                if (openedSession.faceCount == 0) {
                    warnings += "没有检测到人脸：可以直接拖入贴纸，或换一张照片"
                }
                _state.value = EditorUiState(
                    stage = EditorUiState.Stage.Editing,
                    background = background,
                    project = openedSession.project,
                    avatars = emptyMap(),
                    avatarOrder = emptyList(),
                    warnings = warnings,
                )
                persistSession()
            }.onFailure { error ->
                _state.update {
                    it.copy(
                        stage = EditorUiState.Stage.Empty,
                        progress = null,
                        error = friendlyError(error),
                    )
                }
            }
        }
    }

    // ------------------------------------------------------------ 会话存档

    /**
     * 把当前会话（源文件副本 + 工程 JSON）写到应用私有目录。
     *
     * 存档失败不能打断编辑，但也不能假装成功：失败/超限都会转成界面上的 warning。
     */
    private fun persistSession() {
        val current = opened ?: return
        val project = _state.value.project ?: return
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                projectStore.save(project, current.sourceBytes, current.mimeType)
            }
            val message = when (result) {
                ProjectStore.SaveResult.Saved -> {
                    _state.update { it.copy(canRestore = true) }
                    return@launch
                }
                ProjectStore.SaveResult.SkippedTooLarge ->
                    "照片超过 64 MB，未保存“继续上次编辑”的存档（不影响本次导出）"
                is ProjectStore.SaveResult.Failed ->
                    "无法保存本地存档：${result.reason}（不影响本次导出）"
            }
            _state.update { state ->
                if (state.warnings.contains(message)) state
                else state.copy(warnings = state.warnings + message)
            }
        }
    }

    /**
     * 恢复上次编辑会话。
     *
     * 恢复的是**源文件的副本**，因此导出仍是全分辨率；头像从本地仓库按 `avatarRef` 取回，
     * 取不到的会在界面上明确提示（绝不静默用灰色占位圆导出）。
     */
    fun restoreLastSession() {
        if (_state.value.stage == EditorUiState.Stage.Loading) return
        _state.update {
            it.copy(stage = EditorUiState.Stage.Loading, progress = "恢复上次编辑…", error = null)
        }
        viewModelScope.launch {
            val snapshot = withContext(Dispatchers.IO) { projectStore.load() }
            if (snapshot == null) {
                _state.update {
                    it.copy(
                        stage = EditorUiState.Stage.Empty,
                        progress = null,
                        canRestore = false,
                        error = "上次编辑的存档已损坏，无法恢复。请重新选一张照片。",
                    )
                }
                return@launch
            }
            val background = withContext(Dispatchers.IO) {
                runCatching {
                    app.avatarpin.media.ImageCodec.decode(snapshot.sourceBytes, EditorUiState.PREVIEW_MAX_SIDE)
                }.getOrNull()
            }
            val avatars = withContext(Dispatchers.IO) {
                snapshot.project.people.mapNotNull { person ->
                    person.avatarRef?.let { ref -> avatarRepository.get(ref)?.let { ref to it } }
                }.toMap()
            }
            opened = EditorSession.Opened(
                uri = Uri.parse("avatarpin://restored-session"),
                sourceBytes = snapshot.sourceBytes,
                canvas = snapshot.project.canvas,
                people = snapshot.project.people,
                project = snapshot.project,
                hasGps = false,
                isMotionPhoto = snapshot.project.source.isMotionPhoto,
                trackWarnings = emptyList(),
                faceCount = snapshot.project.people.size,
                mimeType = snapshot.mimeType,
            )
            undoStack.clear()
            redoStack.clear()
            val warnings = ArrayList<String>()
            warnings += if (snapshot.savedAt != null) {
                "已恢复上次编辑（存档时间 ${snapshot.savedAt}）"
            } else {
                "已恢复上次编辑"
            }
            val assigned = snapshot.project.people.count { it.avatarRef != null }
            val missing = assigned - avatars.size
            if (missing > 0) {
                warnings += "有 $missing 个头像素材已丢失，请重新选择（缺失时无法导出）"
            }
            if (snapshot.project.source.isMotionPhoto) {
                warnings += "动态照片的逐帧跟随尚未接入，导出时头像固定在封面位置"
            }
            _state.value = EditorUiState(
                stage = EditorUiState.Stage.Editing,
                background = background,
                project = snapshot.project,
                avatars = avatars,
                avatarOrder = avatars.keys.toList(),
                warnings = warnings,
            )
        }
    }

    // ------------------------------------------------------------ 头像

    /** 用照片里第 [faceIndex] 张脸所在的区域裁一个圆形头像，并分配给当前选中的人。 */
    fun useFaceAsAvatar(faceIndex: Int) {
        val current = opened ?: return
        val person = selectedPerson() ?: return
        viewModelScope.launch {
            val avatar = withContext(Dispatchers.IO) {
                val photo = app.avatarpin.media.ImageCodec.decode(current.sourceBytes, 2048)
                AvatarStore.cropAvatar(photo, person.coverFace)
            }
            addAvatarAndAssign(avatar)
        }
    }

    /** 用一张单独的头像图片（相册选择）给当前选中的人。 */
    fun useImageAsAvatar(uri: Uri) {
        viewModelScope.launch {
            val avatar = runCatching {
                withContext(Dispatchers.IO) {
                    val bytes = getApplication<Application>().contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("无法读取头像图片")
                    val photo = app.avatarpin.media.ImageCodec.decode(bytes, 1024)
                    AvatarStore.cropAvatar(
                        photo,
                        app.avatarpin.model.FaceRect(0.5, 0.5, 1.0, 1.0, 0.0, 1.0),
                        paddingRatio = 0.0,
                    )
                }
            }.getOrElse { error ->
                _state.update { it.copy(toast = "头像读取失败：" + friendlyError(error)) }
                return@launch
            }
            addAvatarAndAssign(avatar)
        }
    }

    /** 生成一个占位头像（先出图、之后再替换）。 */
    fun usePlaceholderAvatar() {
        val person = selectedPerson() ?: return
        addAvatarAndAssign(AvatarStore.placeholder(person.displayOrder))
    }

    private fun addAvatarAndAssign(avatar: AvatarCompositor.RgbaImage) {
        val person = selectedPerson() ?: return
        val ref = AvatarStore.refFor(avatar)
        commit { project ->
            project.copy(
                people = project.people.map { if (it.id == person.id) EditorCore.assignAvatar(it, ref) else it },
                stickers = EditorCore.stickersFromPeople(
                    project.people.map { if (it.id == person.id) EditorCore.assignAvatar(it, ref) else it },
                ),
            )
        }
        // 先落盘再更新 UI：写不进去要让用户知道，而不是"看起来贴上了、重启就没了"。
        val persisted = runCatching { avatarRepository.put(avatar, ref) }
        _state.update { it.copy(avatars = it.avatars + (ref to avatar), avatarOrder = it.avatarOrder + ref) }
        persistSession()
        _state.update { current ->
            if (persisted.isSuccess) {
                current.copy(toast = "已贴到「" + personLabel(person) + "」")
            } else {
                current.copy(
                    toast = "已贴到「" + personLabel(person) + "」，但头像没能保存到本地",
                    warnings = current.warnings + "头像素材无法写入本地存储：重启应用后需要重新选择头像",
                )
            }
        }
    }

    /** 给选中的人套用已有头像（头像栏点选）。 */
    fun assignAvatarToSelection(ref: String) {
        val person = selectedPerson() ?: return
        commit { project ->
            val updated = project.people.map { if (it.id == person.id) EditorCore.assignAvatar(it, ref) else it }
            project.copy(people = updated, stickers = EditorCore.stickersFromPeople(updated))
        }
    }

    fun unassignSelection() {
        val person = selectedPerson() ?: return
        commit { project ->
            val updated = project.people.map { if (it.id == person.id) EditorCore.unassignAvatar(it) else it }
            project.copy(people = updated, stickers = EditorCore.stickersFromPeople(updated))
        }
    }

    // ------------------------------------------------------------ 选择与手势

    fun select(personId: String?) = _state.update { it.copy(selectedPersonId = personId) }

    fun selectedPerson(): app.avatarpin.model.PersonSlot? {
        val id = _state.value.selectedPersonId ?: return null
        return _state.value.project?.people?.firstOrNull { it.id == id }
    }

    /** 拖动：以手势起点 + 位移更新手动放置（结束时提交一次，撤销粒度=一次手势）。 */
    fun dragSelected(startCircle: AvatarGeometry.AvatarCircle, dx: Double, dy: Double) {
        val person = selectedPerson() ?: return
        val moved = AvatarGeometry.clampCircle(
            startCircle.centerX + dx,
            startCircle.centerY + dy,
            startCircle.diameter,
            startCircle.rotationDeg,
        )
        updateManual(person, moved)
    }

    fun pinchSelected(startCircle: AvatarGeometry.AvatarCircle, factor: Double) {
        val person = selectedPerson() ?: return
        updateManual(person, InteractionGeometry.pinchTo(startCircle, factor))
    }

    fun rotateSelected(startCircle: AvatarGeometry.AvatarCircle, deltaDeg: Double) {
        val person = selectedPerson() ?: return
        updateManual(person, InteractionGeometry.rotateTo(startCircle, deltaDeg))
    }

    private fun updateManual(person: app.avatarpin.model.PersonSlot, circle: AvatarGeometry.AvatarCircle) {
        commit { project ->
            val updated = project.people.map { if (it.id == person.id) EditorCore.applyManual(it, circle) else it }
            project.copy(people = updated, stickers = EditorCore.stickersFromPeople(updated))
        }
    }

    fun resetPlacement() {
        val person = selectedPerson() ?: return
        commit { project ->
            val updated = project.people.map { if (it.id == person.id) EditorCore.clearManual(it) else it }
            project.copy(people = updated, stickers = EditorCore.stickersFromPeople(updated))
        }
    }

    fun confirmTrack() {
        val person = selectedPerson() ?: return
        commit { project ->
            project.copy(people = project.people.map { if (it.id == person.id) EditorCore.confirmTrack(it) else it })
        }
        _state.update { it.copy(toast = "已确认这一段的跟踪结果") }
    }

    // ------------------------------------------------------------ 播放

    fun togglePlayback() {
        val project = _state.value.project ?: return
        val duration = project.source.durationMs ?: return
        _state.update { it.copy(playing = !it.playing, playheadMs = if (it.playing) 0 else it.playheadMs.coerceAtMost(duration)) }
    }

    /** 播放推进（由 UI 的帧循环调用）。 */
    fun advancePlayhead(deltaMs: Long) {
        val project = _state.value.project ?: return
        val duration = project.source.durationMs ?: return
        val next = (_state.value.playheadMs + deltaMs) % duration.coerceAtLeast(1)
        _state.update { it.copy(playheadMs = next) }
    }

    fun seek(timestampMs: Long) = _state.update { it.copy(playheadMs = timestampMs.coerceIn(0, it.project?.source?.durationMs ?: 0)) }

    // ------------------------------------------------------------ 撤销

    fun undo() {
        val project = _state.value.project ?: return
        val previous = undoStack.removeLastOrNull() ?: return
        redoStack.addLast(project)
        _state.update { it.copy(project = previous, canUndo = undoStack.isNotEmpty()) }
    }

    fun redo() {
        val project = _state.value.project ?: return
        val next = redoStack.removeLastOrNull() ?: return
        undoStack.addLast(project)
        _state.update { it.copy(project = next, canUndo = undoStack.isNotEmpty()) }
    }

    private fun commit(transform: (app.avatarpin.model.AvatarPinProject) -> app.avatarpin.model.AvatarPinProject) {
        val current = _state.value.project ?: return
        val next = transform(current)
        if (next == current) return
        undoStack.addLast(current)
        while (undoStack.size > undoLimit) undoStack.removeFirst()
        redoStack.clear()
        _state.update { it.copy(project = next, canUndo = true) }
    }

    // ------------------------------------------------------------ 导出

    /**
     * 导出。成功才写相册（`DCIM/AvatarPin`），失败不产生任何文件。
     *
     * @param asMotion 是否导出动态照片（源必须是动态照片）
     */
    fun export(asMotion: Boolean) {
        val current = opened ?: return
        val project = _state.value.project ?: return
        val avatars = _state.value.avatars
        if (!EditorCore.hasAnythingToDraw(project)) {
            _state.update { it.copy(toast = "还没有贴任何头像：先给人物选头像再导出") }
            return
        }
        val missing = AvatarCompositor.missingAvatarRefs(project, avatars)
        if (missing.isNotEmpty()) {
            _state.update { it.copy(toast = "有 " + missing.size + " 个头像素材缺失，请重新选择") }
            return
        }
        _state.update { it.copy(stage = EditorUiState.Stage.Exporting, progress = "生成成品…") }
        viewModelScope.launch {
            val record = runCatching {
                withContext(Dispatchers.IO) {
                    val context = getApplication<Application>()
                    val outDir = File(context.cacheDir, "out").apply { mkdirs() }
                    val name = "AvatarPin-" + System.currentTimeMillis()
                    if (asMotion) {
                        val raw = File(outDir, name + ".jpg")
                        val result = session.exportMotion(current, project, avatars, raw)
                        val saved = MediaStoreWriter.saveMotionPhoto(context, raw, "AvatarPin-" + result.durationMs + "ms")
                        val note = if (result.isLossless) {
                            "动态照片已保存（" + result.durationMs + "ms，含声音）→ " + saved
                        } else {
                            "动态照片已保存 → " + saved + "；降级：" + result.degradations.joinToString("、")
                        }
                        EditorUiState.ExportRecord("动态照片", saved, note, true)
                    } else {
                        val jpeg = session.exportStill(current, project, avatars)
                        val saved = MediaStoreWriter.saveStill(context, jpeg, name)
                        EditorUiState.ExportRecord("静态照片", saved, "已保存到相册 DCIM/AvatarPin", true)
                    }
                }
            }.getOrElse { error ->
                EditorUiState.ExportRecord("导出", "", "失败：" + friendlyError(error), false)
            }
            _state.update {
                it.copy(
                    stage = EditorUiState.Stage.Editing,
                    progress = null,
                    exports = listOf(record) + it.exports.take(4),
                    toast = if (record.ok) "已保存" else record.note,
                )
            }
        }
    }

    fun dismissToast() = _state.update { it.copy(toast = null) }

    fun dismissError() = _state.update { it.copy(error = null) }

    /** 动态照片是否可导出（源不是动态照片时，UI 不应显示"导出动态照片"）。 */
    fun motionAvailable(): Boolean {
        val current = opened ?: return false
        if (!current.isMotionPhoto) return false
        return runCatching { MotionPhotoProbe.probe(current.sourceBytes) != null }.getOrDefault(false)
    }

    fun currentCanvas() = opened?.canvas

    fun frameProjectAt(timestampMs: Long): app.avatarpin.model.AvatarPinProject? {
        val project = _state.value.project ?: return null
        return if (project.source.isMotionPhoto) EditorCore.atTimestamp(project, timestampMs) else project
    }

    private fun personLabel(person: app.avatarpin.model.PersonSlot): String =
        "第 " + (person.displayOrder + 1) + " 个人"

    private fun friendlyError(error: Throwable): String = when (error) {
        is MotionPhotoExporter.ExportError.InputNotMotionPhoto -> "这不是动态照片，只能导出静态照片"
        is MotionPhotoExporter.ExportError.AudioLost -> "原始声音无法保留，已取消导出（不输出无声版本）"
        is MotionPhotoProbe.ProbeError -> error.message ?: "文件格式无法识别"
        else -> error.message ?: error.javaClass.simpleName
    }
}
