import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

/// 头像贴编辑器主界面。
///
/// 布局与交互规格与 Android `ui/EditorScreen.kt` 一致（同一产品，两端行为对齐）：
///
/// ```text
/// ┌──────────────────────────────────────┐
/// │ 头像贴      [换照片] [撤销] [导出 ▾]   │  顶栏
/// ├──────────────────────────────────────┤
/// │                                      │
/// │            照片 + 贴纸舞台             │  画布（拖动/双指缩放/旋转）
/// │         （选中的人显示黄色圆环）        │
/// │                                      │
/// ├──────────────────────────────────────┤
/// │ ▶ 播放  ━━━━━●━━━━  0:01  [加关键帧]   │  仅实况照片
/// ├──────────────────────────────────────┤
/// │ [人物 1] [人物 2] [人物 3]  ← 人物列表 │
/// ├──────────────────────────────────────┤
/// │ [+ 头像] [本地图] [占位]  ← 头像栏    │
/// └──────────────────────────────────────┘
/// ```
///
/// 所有编辑动作都委托给 `EditorViewModel` → `EditorCore`，这里**不写任何业务规则**。
///
/// 没有 `#Preview` 宏：photo stage 依赖真实相册资源与 Vision，
/// 假数据预览会让人误以为"已验证"，所以预览由 XCTest 覆盖（见 `AvatarPinTests`）。
struct EditorView: View {

    @ObservedObject var model: EditorViewModel
    @State private var photoItem: PhotosPickerItem?
    @State private var avatarItem: PhotosPickerItem?
    @State private var showImageImporter = false
    @State private var showExportMenu = false
    @State private var showJSONExport = false

    var body: some View {
        VStack(spacing: 0) {
            topBar
            Divider()
            content
            if case .editing = model.state.stage {
                bottomPanel
            } else if case .exporting = model.state.stage {
                exportProgress
            }
        }
        .overlay(alignment: .bottom) { toastBar }
        .alert("打不开这张照片", isPresented: binding(for: \.errorMessage)) {
            Button("知道了") { model.dismissError() }
        } message: {
            Text(model.state.errorMessage ?? "")
        }
        .sheet(isPresented: $showJSONExport) {
            NavigationStack {
                VStack(alignment: .leading, spacing: 12) {
                    Text("工程文件（AvatarPinProject.json）")
                        .font(.headline)
                    Text("只包含编辑意图（归一化几何 + 本地头像引用），不含路径、相册标识、GPS、姓名或人脸特征。可以发送到 Android 端继续编辑。")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                    if let url = try? model.exportProjectJSON() {
                        ShareLink(item: url) { Label("分享工程文件", systemImage: "square.and.arrow.up") }
                    }
                    Spacer()
                }
                .padding()
                .toolbar {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button("完成") { showJSONExport = false }
                    }
                }
            }
            .presentationDetents([.medium])
        }
        .fileImporter(isPresented: $showImageImporter, allowedContentTypes: [.image]) { result in
            switch result {
            case .success(let url):
                // 安全作用域资源（用户从"文件"App 选的图）需要显式开始访问
                let accessed = url.startAccessingSecurityScopedResource()
                defer { if accessed { url.stopAccessingSecurityScopedResource() } }
                if let data = try? Data(contentsOf: url) {
                    model.useImageAsAvatar(data: data)
                }
            case .failure:
                model.dismissError()
            }
        }
        // PhotosPicker 不需要相册读取权限：用户选了什么就只能访问什么（见 PhotoLibraryService）
        .onChange(of: photoItem) { _, newItem in
            guard let newItem else { return }
            Task {
                if let identifier = newItem.itemIdentifier {
                    model.open(itemIdentifier: identifier)
                }
            }
        }
        .onChange(of: avatarItem) { _, newItem in
            guard let newItem else { return }
            Task {
                if let data = try? await newItem.loadTransferable(type: Data.self) {
                    model.useImageAsAvatar(data: data)
                }
            }
        }
    }

    // MARK: 顶栏

    private var topBar: some View {
        HStack(spacing: 12) {
            Text("头像贴").font(.headline)
            Spacer()
            PhotosPicker(selection: $photoItem, matching: .images, photoLibrary: .shared()) {
                Image(systemName: "photo.on.rectangle").accessibilityLabel("换一张照片")
            }
            Button {
                model.undoLast()
            } label: {
                Image(systemName: "arrow.uturn.backward").accessibilityLabel("撤销")
            }
            .disabled(!model.state.canUndo)
            Button {
                model.redoLast()
            } label: {
                Image(systemName: "arrow.uturn.forward").accessibilityLabel("重做")
            }
            .disabled(!model.state.canRedo)
            exportMenu
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
    }

    /// 导出菜单：条目**完全来自 `ExportCapabilities`**（契约镜像），
    /// 不做"支持实况照片"的硬编码，也不会出现契约里没有的能力。
    private var exportMenu: some View {
        Menu {
            if ExportCapabilities.canExportStill(source: model.state.project?.source ?? stillPlaceholder) {
                Button {
                    model.exportStill()
                } label: {
                    Label("保存为新的照片", systemImage: "photo")
                }
            }
            if model.isMotionAvailable, let source = model.state.project?.source,
               ExportCapabilities.canExportLivePhoto(source: source) {
                Button {
                    model.exportLivePhoto()
                } label: {
                    Label("保存为新的实况照片", systemImage: "livephoto")
                }
            }
            Divider()
            Button {
                showJSONExport = true
            } label: {
                Label("导出工程文件", systemImage: "doc.text")
            }
        } label: {
            Text("导出")
                .fontWeight(.semibold)
        }
        .disabled(!model.state.canExport)
        .accessibilityIdentifier("export")
    }

    /// 没有工程时用于菜单可用性判断的占位来源（静态照片）。
    private var stillPlaceholder: SourceInfo {
        (try? SourceInfo.still()) ?? SourceInfo.unchecked(
            kind: .photo, isMotionPhoto: false, formatFamily: .stillImage, durationMs: nil,
            coverTimestampMs: nil, hasAudio: false
        )
    }

    // MARK: 主内容

    @ViewBuilder
    private var content: some View {
        switch model.state.stage {
        case .empty:
            emptyState
        case .loading(let message):
            VStack(spacing: 16) {
                ProgressView()
                Text(message).foregroundStyle(.secondary)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        case .editing, .exporting:
            stage
        }
    }

    private var emptyState: some View {
        VStack(spacing: 16) {
            Image(systemName: "face.smiling").font(.system(size: 56)).foregroundStyle(.secondary)
            Text("选一张照片，给每个人贴个圆头像").font(.headline)
            Text("完全离线处理：照片不会上传，也不会修改原图。")
                .font(.footnote)
                .foregroundStyle(.secondary)
            PhotosPicker(selection: $photoItem, matching: .images, photoLibrary: .shared()) {
                Label("选照片", systemImage: "plus")
            }
            .buttonStyle(.borderedProminent)
            .accessibilityIdentifier("pick-photo-empty")
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .padding(32)
    }

    /// 画布舞台：照片 + 贴纸 + 手势。
    private var stage: some View {
        GeometryReader { proxy in
            let canvasAspect = model.state.project.map { CGFloat($0.canvas.aspectRatio) } ?? 1
            let fitted = fitSize(container: proxy.size, aspect: canvasAspect)
            ZStack {
                Color.black
                if let background = model.state.background {
                    Image(uiImage: background)
                        .resizable()
                        .scaledToFit()
                }
                if let project = model.frameProject {
                    stickerLayer(project: project, size: fitted)
                    selectionRing(project: project, size: fitted)
                }
                if let project = model.state.project, project.people.isEmpty {
                    VStack(spacing: 8) {
                        Text("这张照片里没有检测到人脸").font(.subheadline)
                        Text("可以从「头像栏」添加贴纸").font(.caption).foregroundStyle(.secondary)
                    }
                    .padding(12)
                    .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 12))
                }
            }
            .contentShape(Rectangle())
            .gesture(canvasGesture(size: fitted))
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    /// 贴纸绘制：与导出**同一套**归一化几何（`AvatarCompositor.layers` 的顺序）。
    private func stickerLayer(project: AvatarPinProject, size: CGSize) -> some View {
        ZStack {
            ForEach(Array(AvatarCompositor.layers(of: project).enumerated()), id: \.offset) { _, layer in
                if let image = model.state.avatars[layer.avatarRef] {
                    let diameter = CGFloat(layer.circle.diameter) * size.width
                    let center = CGPoint(
                        x: CGFloat(layer.circle.centerX) * size.width,
                        y: CGFloat(layer.circle.centerY) * size.height
                    )
                    Image(uiImage: image)
                        .resizable()
                        .scaledToFill()
                        .frame(width: diameter, height: diameter)
                        .clipShape(Circle())
                        .overlay(
                            Circle().strokeBorder(
                                Color(hex: layer.style?.borderColor ?? StickerStyle.defaultBorderColor),
                                lineWidth: max(1, CGFloat(layer.style?.borderWidth ?? StickerStyle.defaultBorderWidth) * size.width)
                            )
                        )
                        .rotationEffect(.degrees(layer.circle.rotationDeg))
                        .position(center)
                }
            }
        }
        .frame(width: size.width, height: size.height)
    }

    /// 选中人的高亮环（只提示"你正在拖谁"，不进入导出结果）。
    @ViewBuilder
    private func selectionRing(project: AvatarPinProject, size: CGSize) -> some View {
        if let person = model.state.selectedPerson, AvatarGeometry.draws(person) {
            let circle = AvatarGeometry.avatarForPerson(person)
            let diameter = CGFloat(circle.diameter) * size.width
            Circle()
                .strokeBorder(Color.yellow, style: StrokeStyle(lineWidth: 2, dash: [6, 4]))
                .frame(width: diameter + 10, height: diameter + 10)
                .position(x: CGFloat(circle.centerX) * size.width, y: CGFloat(circle.centerY) * size.height)
                .allowsHitTesting(false)
        }
    }

    /// 画布手势：点选、拖动、双指缩放（`MagnifyGesture`，iOS 17）。
    ///
    /// 关键细节（原型 P1 缺陷）：
    /// * 拖动基于"手势起点 + 位移"，而不是逐帧累加 delta（累加会漂移）；
    /// * 手势开始时记录一次撤销快照，手势结束才结束这一次"编辑事务"；
    /// * 未选中任何人时，点一下就是"点选"——命中第一个被点到的贴纸。
    private func canvasGesture(size: CGSize) -> some Gesture {
        let drag = DragGesture(minimumDistance: 2)
            .onChanged { value in
                model.beginGesture()
                model.dragSelected(
                    dx: Double(value.translation.width) / Double(max(size.width, 1)),
                    dy: Double(value.translation.height) / Double(max(size.height, 1))
                )
            }
            .simultaneously(with: MagnifyGesture()
                .onChanged { value in
                    model.beginGesture()
                    model.pinchSelected(factor: value.magnification)
                })
            .onEnded { _ in
                model.endGesture()
            }
        let tap = SpatialTapGesture()
            .onEnded { value in
                guard size.width > 0, size.height > 0 else { return }
                model.selectPerson(
                    atX: Double(value.location.x / size.width),
                    y: Double(value.location.y / size.height),
                    in: size
                )
            }
        return tap.simultaneously(with: drag)
    }

    // MARK: 底部面板

    private var bottomPanel: some View {
        VStack(spacing: 8) {
            if !model.state.warnings.isEmpty {
                warningRow
            }
            if model.isMotionAvailable {
                motionBar
            }
            peopleList
            avatarBar
        }
        .padding(.vertical, 8)
        .background(.bar)
    }

    private var warningRow: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(Array(model.state.warnings.enumerated()), id: \.offset) { _, warning in
                    Label(warning, systemImage: "exclamationmark.triangle")
                        .font(.caption)
                        .foregroundStyle(.orange)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                        .background(Color.orange.opacity(0.12), in: Capsule())
                }
            }
            .padding(.horizontal, 12)
        }
    }

    /// 实况照片的时间线：播放/暂停 + 播放头 + "在此处加关键帧"。
    private var motionBar: some View {
        HStack(spacing: 12) {
            Button {
                model.togglePlayback()
            } label: {
                Image(systemName: model.state.playing ? "pause.fill" : "play.fill")
                    .accessibilityLabel(model.state.playing ? "暂停" : "播放")
            }
            Slider(
                value: Binding(
                    get: { Double(model.state.playheadMs) },
                    set: { model.seek(toMs: Int64($0)) }
                ),
                in: 0...Double(max(model.motionDurationMs, 1))
            )
            Text(timeLabel(model.state.playheadMs))
                .font(.caption.monospacedDigit())
                .foregroundStyle(.secondary)
            Button("加关键帧") { model.addKeyframeAtPlayhead() }
                .font(.caption)
                .disabled(model.state.selectedPerson?.track == nil)
        }
        .padding(.horizontal, 12)
    }

    /// 人物列表：横向卡片，显示状态与"是否已贴"。
    private var peopleList: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(model.state.project?.people ?? [], id: \.id) { person in
                    Button {
                        model.select(personId: person.id)
                    } label: {
                        personCard(person)
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 12)
        }
    }

    private func personCard(_ person: PersonSlot) -> some View {
        VStack(spacing: 2) {
            ZStack {
                Circle()
                    .fill(person.avatarRef == nil ? Color.secondary.opacity(0.2) : Color.accentColor.opacity(0.25))
                if let ref = person.avatarRef, let image = model.state.avatars[ref] {
                    Image(uiImage: image).resizable().scaledToFill().clipShape(Circle())
                } else {
                    Image(systemName: "person.fill").foregroundStyle(.secondary)
                }
            }
            .frame(width: 36, height: 36)
            Text("人物 \(person.displayOrder + 1)").font(.caption2).lineLimit(1)
            Text(model.statusLabel(person))
                .font(.system(size: 9))
                .foregroundStyle(person.status == .ready ? Color.green : Color.orange)
                .lineLimit(1)
        }
        .padding(6)
        .background(
            RoundedRectangle(cornerRadius: 10)
                .fill(model.state.selectedPersonId == person.id ? Color.accentColor.opacity(0.18) : Color.secondary.opacity(0.08))
        )
        .overlay(alignment: .topTrailing) {
            if person.status == .trackingUncertain || person.status == .needsReview {
                Image(systemName: "exclamationmark.circle.fill")
                    .font(.system(size: 10))
                    .foregroundStyle(.orange)
                    .padding(2)
            }
        }
    }

    /// 头像栏：本地图片 / 占位 / 已有素材 + 取消分配 / 恢复自动。
    private var avatarBar: some View {
        HStack(spacing: 10) {
            PhotosPicker(selection: $avatarItem, matching: .images, photoLibrary: .shared()) {
                avatarAction(icon: "plus", title: "选头像")
            }
            .accessibilityIdentifier("pick-avatar")
            Button { showImageImporter = true } label: {
                avatarAction(icon: "folder", title: "本地图")
            }
            Button { model.usePlaceholderAvatar() } label: {
                avatarAction(icon: "circle.dashed", title: "占位")
            }
            Button { model.useFaceAsAvatar() } label: {
                avatarAction(icon: "face.smiling", title: "用这张脸")
            }
            .disabled(model.state.selectedPerson == nil)
            Divider().frame(height: 36)
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(model.state.avatarOrder, id: \.self) { ref in
                        if let image = model.state.avatars[ref] {
                            Button { model.assignAvatar(ref: ref) } label: {
                                Image(uiImage: image)
                                    .resizable()
                                    .scaledToFill()
                                    .frame(width: 36, height: 36)
                                    .clipShape(Circle())
                                    .overlay(Circle().strokeBorder(Color.primary.opacity(0.15), lineWidth: 1))
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }
            }
            Spacer(minLength: 0)
            if model.state.selectedPerson?.avatarRef != nil {
                Button(role: .destructive) { model.unassignSelection() } label: {
                    Image(systemName: "trash").accessibilityLabel("取消这个人的头像")
                }
                Button { model.resetPlacementToAuto() } label: {
                    Image(systemName: "arrow.counterclockwise").accessibilityLabel("恢复自动位置")
                }
            }
        }
        .padding(.horizontal, 12)
    }

    private func avatarAction(icon: String, title: String) -> some View {
        VStack(spacing: 2) {
            Image(systemName: icon).font(.system(size: 16))
            Text(title).font(.system(size: 9))
        }
        .frame(width: 44)
    }

    private var exportProgress: some View {
        VStack(spacing: 8) {
            if case .exporting(let message) = model.state.stage {
                Text(message).font(.subheadline)
            }
            ProgressView(value: model.state.exportProgress)
        }
        .padding()
        .background(.bar)
    }

    @ViewBuilder
    private var toastBar: some View {
        if let toast = model.state.toast {
            Text(toast)
                .font(.footnote)
                .padding(.horizontal, 14)
                .padding(.vertical, 8)
                .background(.thinMaterial, in: Capsule())
                .padding(.bottom, 86)
                .onTapGesture { model.dismissToast() }
                .transition(.opacity)
        }
    }

    // MARK: 几何 / 辅助

    /// 在容器里按画布宽高比摆放（`scaledToFit` 的实际像素框）。
    private func fitSize(container: CGSize, aspect canvasAspect: CGFloat) -> CGSize {
        guard canvasAspect > 0, container.width > 0, container.height > 0 else { return container }
        let containerAspect = container.width / container.height
        if containerAspect > canvasAspect {
            return CGSize(width: container.height * canvasAspect, height: container.height)
        }
        return CGSize(width: container.width, height: container.width / canvasAspect)
    }

    private func timeLabel(_ ms: Int64) -> String {
        let seconds = Double(ms) / 1000
        return String(format: "%.1f s", seconds)
    }

    /// 给 `Binding<Bool>` 用的辅助：把可选错误消息映射成 alert 的开关。
    private func binding(for keyPath: KeyPath<EditorUiState, String?>) -> Binding<Bool> {
        Binding(
            get: { (model.state[keyPath: keyPath]?.isEmpty == false) },
            set: { newValue in if !newValue { model.dismissError() } }
        )
    }
}

// MARK: - 小工具

extension Color {
    /// `#RRGGBB` → Color（解析失败退回白色，与模型层的默认描边一致）。
    init(hex: String) {
        let cleaned = hex.hasPrefix("#") ? String(hex.dropFirst()) : hex
        guard cleaned.count == 6, let value = UInt32(cleaned, radix: 16) else {
            self = .white
            return
        }
        self = Color(
            red: Double((value >> 16) & 0xFF) / 255,
            green: Double((value >> 8) & 0xFF) / 255,
            blue: Double(value & 0xFF) / 255
        )
    }
}
