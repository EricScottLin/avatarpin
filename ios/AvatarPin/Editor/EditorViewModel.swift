import CoreGraphics
import Foundation
import Photos
import SwiftUI

/// 编辑器界面状态（不可变快照；撤销栈保存它的拷贝）。
///
/// 刻意把"要显示什么"与"编辑状态机"分开：所有编辑动作都走 `EditorCore`，
/// ViewModel 只负责"记录历史 + 切换选择 + 触发异步任务"，这样 UI 层不会藏业务规则
/// （与 Android `EditorUiState` 的分层一致）。
struct EditorUiState {
    enum Stage: Equatable {
        case empty
        case loading(String)
        case editing
        case exporting(String)
    }

    var stage: Stage = .empty
    /// 预览底图（已按方向摆正，长边 ≤ `EditorSession.previewMaxSide`）。
    var background: UIImage?
    var project: AvatarPinProject?
    /// 头像素材引用 → 图片（头像栏与画布都从这里取）。
    var avatars: [String: UIImage] = [:]
    /// 头像栏顺序（最近使用的在左）。
    var avatarOrder: [String] = []
    var selectedPersonId: String?
    /// 动态照片预览：播放中 / 播放头（毫秒）。
    var playing = false
    var playheadMs: Int64 = 0
    var warnings: [String] = []
    var toast: String?
    var errorMessage: String?
    var exportProgress: Double = 0
    /// 相册写权限是否已获取（导出前才请求，避免启动即弹窗）。
    var canWriteLibrary = false
    /// 最近一次导出的结果（给"在相册中查看"用）。
    var lastExport: ExportRecord?

    struct ExportRecord: Equatable {
        let label: String
        let note: String
    }

    var canUndo: Bool = false
    var canRedo: Bool = false

    var isBusy: Bool {
        switch stage {
        case .loading, .exporting: return true
        default: return false
        }
    }

    /// 当前选中的人（画布高亮与"取消这个人的头像"按钮用）。
    var selectedPerson: PersonSlot? {
        guard let project, let selectedPersonId else { return nil }
        return project.people.first { $0.id == selectedPersonId }
    }

    /// 选中人的头像圆（手势起点与命中检测用）。
    var selectedCircle: AvatarGeometry.AvatarCircle? {
        selectedPerson.map { AvatarGeometry.avatarForPerson($0) }
    }

    var canExport: Bool {
        guard let project else { return false }
        return project.hasAnythingToDraw && !isBusy
    }
}

/// 编辑器 ViewModel：持有当前照片、编辑状态与撤销栈。
///
/// 线程模型：所有重活（解码、Vision 检测、跟踪、导出）在后台任务里；UI 只拿不可变快照。
/// 使用 `@MainActor` 保证所有状态变更都发生在主线程（Swift 6 并发模型下的默认安全写法）。
@MainActor
final class EditorViewModel: ObservableObject {

    @Published private(set) var state = EditorUiState()

    private let session: EditorSession
    private var opened: EditorSession.Opened?
    private var undo = UndoStack(limit: 40)
    private var playTask: Task<Void, Never>?
    /// 一次手势的起始圆：拖动/缩放/旋转都相对它计算，避免累积误差（原型 P1 缺陷）。
    private var gestureStartCircle: AvatarGeometry.AvatarCircle?

    init(session: EditorSession = EditorSession()) {
        self.session = session
    }

    // MARK: 导入

    /// 从 PhotosPicker 选择的条目导入。
    func open(itemIdentifier: String?) {
        state.stage = .loading("读取照片…")
        state.errorMessage = nil
        state.warnings = []
        playTask?.cancel()
        Task {
            do {
                guard let asset = await PhotoLibraryService.asset(fromItemIdentifier: itemIdentifier) else {
                    throw MediaError.assetUnavailable
                }
                let opened = try await session.open(asset: asset, networkAccessAllowed: false) { [weak self] message in
                    Task { @MainActor [weak self] in self?.state.stage = .loading(message) }
                }
                await apply(opened: opened)
            } catch {
                state.stage = .empty
                state.errorMessage = friendly(message: error)
            }
        }
    }

    /// 从内存图片打开（用于测试与"拖入文件"路径）。
    func open(imageData: Data, source: SourceInfo) {
        state.stage = .loading("读取照片…")
        Task {
            do {
                let opened = try await session.open(imageData: imageData, source: source)
                await apply(opened: opened)
            } catch {
                state.stage = .empty
                state.errorMessage = friendly(message: error)
            }
        }
    }

    private func apply(opened: EditorSession.Opened) async {
        self.opened = opened
        undo.reset()
        AvatarStoreSyncCache.shared.clear()
        var newState = EditorUiState()
        newState.stage = .editing
        newState.background = OverlayRenderer.uiImage(opened.previewImage)
        newState.project = opened.project
        newState.warnings = opened.warnings
        newState.canWriteLibrary = await PhotoLibraryService.accessState() == .addOnlyGranted
        // 头像栏里已有的素材（本机之前用过的头像仍然可用）
        for ref in await session.knownAvatarRefs() {
            if let image = await session.avatarImage(for: ref) {
                newState.avatars[ref] = OverlayRenderer.uiImage(image)
                newState.avatarOrder.append(ref)
            }
        }
        state = newState
        refreshUndoState()
    }

    // MARK: 头像

    /// 用当前选中的人脸区域裁头像并分配。
    func useFaceAsAvatar() {
        guard let opened, let person = state.selectedPerson else { return }
        Task {
            do {
                let ref = try await session.avatarFromFace(of: person, in: opened)
                // 用**当前**选中人（await 之后选中可能已变），而不是捕获的旧快照
                await registerAvatar(ref: ref, assignTo: state.selectedPersonId)
            } catch {
                state.toast = friendly(message: error)
            }
        }
    }

    /// 用一张独立图片（相册挑选）做头像。
    func useImageAsAvatar(data: Data) {
        Task {
            do {
                let ref = try await session.avatarFromImageData(data)
                if let personId = state.selectedPersonId {
                    await registerAvatar(ref: ref, assignTo: personId)
                } else {
                    await registerAvatar(ref: ref, assignTo: nil)
                    state.toast = "已加入头像栏，点选一个人把头像贴上"
                }
            } catch {
                state.toast = friendly(message: error)
            }
        }
    }

    /// 生成占位头像（先出图、之后再替换）。
    func usePlaceholderAvatar() {
        guard let person = state.selectedPerson else { return }
        Task {
            guard let ref = await session.placeholderAvatar(index: person.displayOrder) else { return }
            await registerAvatar(ref: ref, assignTo: state.selectedPersonId)
        }
    }

    /// 头像栏点选一个已有头像，分配给当前选中的人。
    func assignAvatar(ref: String) {
        guard let person = state.selectedPerson else {
            state.toast = "先在画面或列表里选一个人"
            return
        }
        let personId = person.id
        commit { project, _ in
            let people = project.people.map { $0.id == personId ? EditorCore.assignAvatar($0, avatarRef: ref) : $0 }
            return EditorCore.rebuild(project, people: people)
        }
        state.avatarOrder.removeAll { $0 == ref }
        state.avatarOrder.insert(ref, at: 0)
        state.toast = "已贴到「\(personLabel(person))」"
    }

    /// 素材入库 + （可选）分配给某个人。
    ///
    /// `@discardableResult` 的意义：只入库不分配也是合法用法（"先攒头像，再挑人贴"）。
    private func registerAvatar(ref: String, assignTo personId: String?) async {
        if let image = await session.avatarImage(for: ref) {
            state.avatars[ref] = OverlayRenderer.uiImage(image)
        }
        state.avatarOrder.removeAll { $0 == ref }
        state.avatarOrder.insert(ref, at: 0)
        if let personId {
            commit { project, _ in
                let people = project.people.map { $0.id == personId ? EditorCore.assignAvatar($0, avatarRef: ref) : $0 }
                return EditorCore.rebuild(project, people: people)
            }
            if let person = state.project?.people.first(where: { $0.id == personId }) {
                state.toast = "已贴到「\(personLabel(person))」"
            }
        }
    }

    /// 取消当前选中人的头像。
    func unassignSelection() {
        guard let person = state.selectedPerson else { return }
        let personId = person.id
        commit { project, _ in
            let people = project.people.map { $0.id == personId ? EditorCore.unassignAvatar($0) : $0 }
            return EditorCore.rebuild(project, people: people)
        }
    }

    func select(personId: String?) {
        state.selectedPersonId = personId
        stopPlayback()
        state.playheadMs = 0
    }

    /// 画布上的点选中了哪个贴纸对应的人（没有贴纸命中则取消选择）。
    func selectPerson(atX x: Double, y: Double, in size: CGSize) {
        guard let project = state.project, !state.isBusy else { return }
        let hit = InteractionGeometry.hitTest(
            project.stickers, x: x, y: y,
            // 命中检测只需要宽高比：这里用预览的像素尺寸，与画布归一化坐标的换算无关
            canvasWidth: max(Int(size.width), 1), canvasHeight: max(Int(size.height), 1)
        )
        state.selectedPersonId = hit?.pinnedToPersonId
    }

    // MARK: 手势

    func beginGesture() {
        guard gestureStartCircle == nil else { return }
        gestureStartCircle = state.selectedCircle
    }

    /// 拖动：位移是**相对手势起点**的归一化增量（不是逐帧累加，避免漂移）。
    func dragSelected(dx: Double, dy: Double) {
        guard let person = state.selectedPerson, let start = gestureStartCircle ?? state.selectedCircle else { return }
        let moved = InteractionGeometry.dragTo(
            start: start, startX: 0, startY: 0, currentX: dx, currentY: dy
        )
        guard moved != start else { return }
        updateManual(person: person, circle: moved)
    }

    /// 双指缩放：`factor` 是相对手势开始时的放大倍数。
    func pinchSelected(factor: Double) {
        guard let person = state.selectedPerson, let start = gestureStartCircle ?? state.selectedCircle else { return }
        let scaled = InteractionGeometry.pinchTo(start: start, factor: factor)
        guard scaled != start else { return }
        updateManual(person: person, circle: scaled)
    }

    /// 旋转（两指旋转手势的度数增量）。
    func rotateSelected(deltaDeg: Double) {
        guard let person = state.selectedPerson, let start = gestureStartCircle ?? state.selectedCircle else { return }
        let rotated = InteractionGeometry.rotateTo(start: start, deltaDeg: deltaDeg)
        guard rotated != start else { return }
        updateManual(person: person, circle: rotated)
    }

    /// 手势结束：提交一次（一次手势 = 一次撤销粒度），并重置手势起点。
    func endGesture() {
        guard gestureStartCircle != nil else { return }
        gestureStartCircle = nil
        // 手势过程中已经写入 project（实时预览），此处只负责结束态与撤销栈的一致性
        state.canUndo = undo.canUndo
    }

    /// 把手势结果写进 `placement.manual`（自动重算永远不会覆盖它）。
    private func updateManual(person: PersonSlot, circle: AvatarGeometry.AvatarCircle) {
        // 一次手势 = 一次撤销粒度：手势中第一次真正改动状态时才记录快照
        if !undo.isCurrentSaved, let current = state.project {
            undo.record(current)
        }
        let updated = EditorCore.applyManual(person, circle: circle)
        guard let project = state.project else { return }
        let people = project.people.map { $0.id == person.id ? updated : $0 }
        state.project = EditorCore.rebuild(project, people: people)
        refreshUndoState()
    }

    /// "恢复自动位置"：清掉 manual，重新跟随人脸。
    func resetPlacementToAuto() {
        guard let person = state.selectedPerson else { return }
        let personId = person.id
        commit { project, _ in
            let people = project.people.map { $0.id == personId ? EditorCore.clearManual($0) : $0 }
            return EditorCore.rebuild(project, people: people)
        }
        state.toast = "已恢复自动位置"
    }

    /// 锁定 / 解锁头像直径。
    func lockDiameter(_ locked: Bool) {
        guard let person = state.selectedPerson else { return }
        let diameter = locked ? AvatarGeometry.avatarForPerson(person).diameter : nil
        let personId = person.id
        commit { project, _ in
            let people = project.people.map { $0.id == personId ? EditorCore.lockDiameter($0, diameter: diameter) : $0 }
            return EditorCore.rebuild(project, people: people)
        }
    }

    // MARK: 撤销 / 重做

    func undoLast() {
        guard let current = state.project, let previous = undo.undo(current: current) else { return }
        state.project = previous
        refreshUndoState()
    }

    func redoLast() {
        guard let current = state.project, let next = undo.redo(current: current) else { return }
        state.project = next
        refreshUndoState()
    }

    /// 统一的"改一步"入口：记录快照 → 应用变更 → 刷新撤销可用性。
    ///
    /// 变换闭包第二个参数是**当前选中的人的 id**：UI 列表里的闭包捕获的是渲染时的
    /// 旧快照，用它去比对人会拿到过期数据，所以这里把"选中人"作为唯一可信来源传进去。
    private func commit(_ transform: (AvatarPinProject, String?) -> AvatarPinProject) {
        guard let current = state.project else { return }
        undo.record(current)
        state.project = transform(current, state.selectedPersonId)
        refreshUndoState()
    }

    private func refreshUndoState() {
        state.canUndo = undo.canUndo
        state.canRedo = undo.canRedo
    }

    // MARK: 动态照片预览

    var isMotionAvailable: Bool {
        guard let project = state.project else { return false }
        return project.source.isMotionPhoto && project.source.kind == .livePhoto
    }

    var motionDurationMs: Int64 {
        state.project?.source.durationMs ?? 0
    }

    /// 当前播放头对应的"帧工程"：每个人物的位置按轨迹插值。
    var frameProject: AvatarPinProject? {
        guard let project = state.project else { return nil }
        guard project.source.isMotionPhoto, state.playing || state.playheadMs > 0 else { return project }
        return EditorCore.atTimestamp(project, timeMs: state.playheadMs)
    }

    func togglePlayback() {
        guard isMotionAvailable else { return }
        if state.playing {
            stopPlayback()
            return
        }
        state.playing = true
        let duration = max(motionDurationMs, 1)
        playTask?.cancel()
        playTask = Task { [weak self] in
            let started = Date()
            while !Task.isCancelled {
                guard let self else { return }
                let elapsed = Int64(Date().timeIntervalSince(started) * 1000)
                let position = elapsed % duration
                self.state.playheadMs = position
                self.state.warnings = self.state.warnings.filter { !$0.hasPrefix("当前时刻跟踪不确定") }
                if let person = self.state.selectedPerson,
                   let track = person.track,
                   FaceTrackEvaluator.isUncertain(at: position, track: track) {
                    self.state.warnings.append("当前时刻跟踪不确定，可在此处添加关键帧修正")
                }
                try? await Task.sleep(nanoseconds: 33_000_000)
            }
        }
    }

    func stopPlayback() {
        playTask?.cancel()
        playTask = nil
        state.playing = false
    }

    func seek(toMs: Int64) {
        state.playheadMs = max(0, min(toMs, motionDurationMs))
        stopPlayback()
    }

    /// 在当前播放头处为用户修正的轨迹加一个强制关键帧。
    func addKeyframeAtPlayhead() {
        guard let person = state.selectedPerson else { return }
        guard let track = person.track else {
            state.toast = "这个人没有轨迹（静态照片不需要关键帧）"
            return
        }
        let playhead = state.playheadMs
        guard let rect = FaceTrackEvaluator.rect(at: playhead, track: track) else { return }
        let personId = person.id
        commit { project, _ in
            let people = project.people.map { $0.id == personId ? EditorCore.addKeyframeCorrection($0, timeMs: playhead, rect: rect) : $0 }
            return EditorCore.rebuild(project, people: people)
        }
        state.toast = "已在 \(Double(playhead) / 1000) 秒添加关键帧"
    }

    /// 用户确认整段轨迹（"我看过了，这一段没问题"）。
    func confirmTrackForSelection() {
        guard let person = state.selectedPerson else { return }
        let personId = person.id
        commit { project, _ in
            let people = project.people.map { $0.id == personId ? EditorCore.confirmTrack($0) : $0 }
            return EditorCore.rebuild(project, people: people)
        }
    }

    // MARK: 导出

    /// 当前可用的导出项（只来自 `ExportCapabilities`，不在这里硬编码"支持实况照片"）。
    var availableExports: [ExportCapabilities.OutputFormat] {
        guard let project = state.project else { return [] }
        return ExportCapabilities.availableOutputs(for: project.source)
    }

    func exportLivePhoto() {
        guard let opened, let project = state.project else { return }
        state.stage = .exporting("正在合成实况照片…")
        state.exportProgress = 0
        Task {
            do {
                let result = try await session.exportLivePhoto(opened: opened, project: project) { progress in
                    Task { @MainActor [weak self] in self?.state.exportProgress = progress }
                }
                state.stage = .editing
                state.lastExport = EditorUiState.ExportRecord(
                    label: "新的实况照片",
                    note: result.hasAudio ? "已保存，保留原始声音（待真机验证）" : "已保存（源素材无音轨）"
                )
                state.toast = "已保存为新的实况照片（待真机验证）"
            } catch {
                state.stage = .editing
                state.errorMessage = friendly(message: error)
            }
        }
    }

    func exportStill() {
        guard let opened, let project = state.project else { return }
        state.stage = .exporting("正在生成照片…")
        Task {
            do {
                let result = try await session.exportStill(opened: opened, project: project)
                state.stage = .editing
                state.lastExport = EditorUiState.ExportRecord(
                    label: "新的照片",
                    note: "已保存 \(result.canvasWidth)×\(result.canvasHeight) JPG（\(result.jpegBytes / 1024) KB）"
                )
                state.toast = "已保存为新的照片"
            } catch {
                state.stage = .editing
                state.errorMessage = friendly(message: error)
            }
        }
    }

    /// 把工程 JSON 写到临时文件（"导出工程文件"，供其他端继续编辑）。
    func exportProjectJSON() throws -> URL {
        guard let project = state.project else { throw MediaError.notEnoughContent }
        let data = try session.projectJSON(project)
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("AvatarPinProject.json")
        try data.write(to: url, options: .atomic)
        return url
    }

    // MARK: UI 辅助

    /// 人物标签：**不显示姓名，只显示序号**（遵守"不保存/不展示身份"的隐私承诺）。
    func personLabel(_ person: PersonSlot) -> String {
        "第 \(person.displayOrder + 1) 个人"
    }

    func statusLabel(_ person: PersonSlot) -> String {
        switch person.status {
        case .unassigned: return person.avatarRef == nil ? "未分配" : "待确认"
        case .ready: return "已贴好"
        case .needsReview: return "建议确认"
        case .trackingUncertain: return "跟踪不确定"
        }
    }

    func dismissToast() { state.toast = nil }

    func dismissError() { state.errorMessage = nil }

    private func friendly(message error: Error) -> String {
        if let media = error as? MediaError { return media.description }
        if let coding = error as? ProjectCodingError { return coding.description }
        return (error as NSError).localizedDescription
    }
}
