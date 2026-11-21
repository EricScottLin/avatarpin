import Foundation

/// 编辑状态机：检测结果 ↔ `AvatarPinProject`，以及所有"改一步"的操作。
///
/// 设计原则（来自 `docs/attachments/02` 第 4 节的交互红线）：
/// 1. **未分配的脸绝不覆盖**：`avatarRef == nil` 的槽位在导出时被跳过；
/// 2. **人工修改优先**：任何自动重算（重新检测 / 重新跟踪）都不动 `placement.manual`
///    与 `source = userCorrection` 的关键帧；
/// 3. **不可靠显式化**：脸太小、置信度低 → `needsReview` 并展示给用户，而不是悄悄贴上去；
/// 4. 所有操作返回新值（不可变），以便撤销栈保存快照。
///
/// 本文件是**纯逻辑**（不 import UIKit/PhotoKit），因此可以在 XCTest 里逐条断言，
/// 也不受模拟器/真机差异影响。与 Android `EditorCore.kt` 的方法一一对应。
enum EditorCore {

    /// 需要人工复核的阈值（与 Android `EditorCore`、`docs/CONTRACTS.md` 一致）。
    static let needsReviewConfidence = 0.5
    static let needsReviewFaceWidth = 0.03

    static func newId() -> String {
        UUID().uuidString.lowercased()
    }

    // MARK: 检测 → 人物

    /// 检测到的人脸 → 按阅读顺序的槽位列表（默认全部未分配）。
    static func people(from faces: [FaceRect]) -> [PersonSlot] {
        InteractionGeometry.readingOrder(faces).enumerated().compactMap { index, face in
            newSlot(face: face, displayOrder: index)
        }
    }

    /// 新建槽位。脸太小或置信度太低 → 直接标 `needsReview`，等用户确认。
    static func newSlot(face: FaceRect, displayOrder: Int) -> PersonSlot? {
        try? PersonSlot(
            id: newId(),
            displayOrder: displayOrder,
            coverFace: face,
            avatarRef: nil,
            placement: Placement(),
            track: nil,
            status: faceNeedsReview(face) ? .needsReview : .unassigned,
            style: nil
        )
    }

    static func faceNeedsReview(_ face: FaceRect) -> Bool {
        face.confidence < needsReviewConfidence || face.width < needsReviewFaceWidth
    }

    /// 给某个人分配头像。
    ///
    /// 已有人工修正 / 跟踪结果不会被清空；小脸或低置信度 → `needsReview`。
    /// 若该槽位已有轨迹且轨迹不可靠，状态沿用 `trackingUncertain`（避免把警告洗成 ready）。
    static func assignAvatar(_ person: PersonSlot, avatarRef: String) -> PersonSlot {
        let status: SlotStatus
        if person.status == .trackingUncertain {
            // 轨迹不可靠是"已确认"的事实，不能被一次分配动作洗成 ready
            status = .trackingUncertain
        } else if faceNeedsReview(person.coverFace) {
            // 脸太小/置信度低：即使贴上了也要继续提醒用户确认
            status = .needsReview
        } else {
            status = .ready
        }
        return person.with(
            avatarRef: .some(avatarRef),
            status: status,
            // 首次分配时给默认样式（白描边细圈），之后保留用户改过的样式
            style: person.style == nil ? .some(try? StickerStyle()) : nil
        )
    }

    /// 取消分配：头像、样式、人工修正一起清掉（"这张脸不贴了"，用户放的偏移也随之失效）。
    static func unassignAvatar(_ person: PersonSlot) -> PersonSlot {
        person.with(
            avatarRef: .some(nil),
            status: .unassigned,
            style: .some(nil),
            placement: Placement(auto: person.placement.auto, manual: nil)
        )
    }

    /// 记录一次人工修正（拖动 / 缩放 / 旋转结束时的提交，一次手势 = 一次撤销粒度）。
    ///
    /// 关键换算：`manual.offsetX/Y` 是**相对人脸中心的位移**（归一化），
    /// 这样重新检测让脸移动时，"头像相对脸的偏移"保持不变——这才是用户的本意。
    static func applyManual(_ person: PersonSlot, circle: AvatarGeometry.AvatarCircle, auto: AutoPlacement? = nil) -> PersonSlot {
        let effectiveAuto = auto ?? person.placement.auto
        // 用户手动缩放（没有锁定直径）时，把"当前直径 / 脸基准尺寸"换算成 manual.scale，
        // 这样下次自动重算（脸变大变小）时头像按同一比例跟随，而不是跳回 1.15。
        //
        // 注意：`avatarForFace` 取的是 `clampCircle` **之前**的直径吗？不是——是之后的。
        // 因此若圆被画面边界夹小，反推出来的 scale 会偏小；这种偏差只在贴边时出现，
        // 且方向是"更保守"（更小），不会造成越界。真实编辑里用户通常先拖开再缩放。
        let base = max(person.coverFace.width, person.coverFace.height * AvatarGeometry.heightFallbackRatio)
        let manualScale: Double
        if effectiveAuto.lockedDiameter != nil {
            // 锁定直径时直径由 lockedDiameter 决定，manual.scale 不参与，取 1 表示"无额外缩放"
            manualScale = 1
        } else if base > 0 {
            manualScale = AvatarGeometry.clamp(
                circle.diameter / base, ProjectSchema.Bounds.scaleMin, ProjectSchema.Bounds.scaleMax
            )
        } else {
            manualScale = effectiveAuto.scale
        }
        guard let manual = try? ManualPlacement(
            scale: manualScale,
            offsetX: circle.centerX - person.coverFace.centerX,
            offsetY: circle.centerY - person.coverFace.centerY,
            rotationDeg: circle.rotationDeg
        ) else { return person }
        return person.with(placement: Placement(auto: effectiveAuto, manual: manual))
    }

    /// 撤销人工修正（回到自动定位）。
    static func clearManual(_ person: PersonSlot) -> PersonSlot {
        person.with(placement: Placement(auto: person.placement.auto, manual: nil))
    }

    /// 锁定 / 解锁直径（"我不想让头像跟着脸变大变小"）。
    static func lockDiameter(_ person: PersonSlot, diameter: Double?) -> PersonSlot {
        guard let auto = try? person.placement.auto.with(lockedDiameter: .some(diameter)) else { return person }
        return person.with(placement: Placement(auto: auto, manual: person.placement.manual))
    }

    /// 重新检测后合并：保留已有的人脸身份与头像分配。
    ///
    /// 匹配规则：同一下标（阅读顺序位置）视为同一人，但**人脸位置差异过大时不复用**
    /// ——宁可让用户重新分配，也不能把张三的头像贴到李四脸上。
    static func mergeDetection(existing: [PersonSlot], faces: [FaceRect]) -> [PersonSlot] {
        let ordered = InteractionGeometry.readingOrder(faces)
        return ordered.enumerated().compactMap { index, face -> PersonSlot? in
            let previous = existing.first { $0.displayOrder == index }
            guard let previous else { return newSlot(face: face, displayOrder: index) }
            let updatedFace = previous.coverFace.with(
                centerX: face.centerX, centerY: face.centerY, width: face.width, height: face.height,
                confidence: face.confidence, rotationDeg: face.rotationDeg
            )
            if previous.track != nil && previous.avatarRef != nil {
                // 有人脸轨迹时以轨迹为准更新封面脸（轨迹已锁定身份）
                return previous.with(displayOrder: index, coverFace: updatedFace)
            }
            if isProbablySamePerson(previous.coverFace, face) {
                let status: SlotStatus
                if previous.avatarRef == nil {
                    status = .unassigned
                } else if previous.status == .trackingUncertain {
                    status = .trackingUncertain
                } else if faceNeedsReview(face) {
                    status = .needsReview
                } else {
                    status = .ready
                }
                return previous.with(displayOrder: index, coverFace: updatedFace, status: status)
            }
            // 身份不确认：保留原槽位的头像引用但状态置为待复核，由用户决定
            guard let fresh = newSlot(face: face, displayOrder: index) else { return nil }
            if previous.avatarRef != nil {
                // 身份不确定：沿用同一个 id（选择状态、撤销栈都指向它），但状态降级为待复核
                return fresh.with(
                    id: previous.id,
                    avatarRef: .some(previous.avatarRef),
                    status: .needsReview,
                    style: .some(previous.style)
                )
            }
            return fresh
        }
    }

    /// 两张脸是否"大概率是同一个人"：中心距离 ≤ 2 倍平均脸宽，且尺寸变化 ≤ 50%。
    static func isProbablySamePerson(_ a: FaceRect, _ b: FaceRect) -> Bool {
        let averageSize = (a.width + b.width) / 2
        guard averageSize > 0 else { return false }
        let distance = hypot(a.centerX - b.centerX, a.centerY - b.centerY)
        let sizeChange = abs(a.width - b.width) / averageSize
        return distance <= averageSize * 2 && sizeChange <= 0.5
    }

    // MARK: 槽位 → 贴纸

    /// 由槽位生成导出用贴纸列表（导出与预览共用）。
    ///
    /// zIndex 规则：**大脸在下、小脸在上**（小脸更可能被挡，需要贴在最上面）。
    /// zIndex 必须是从 0 开始的连续整数，且**未分配的槽位不占号**——
    /// 否则"取消分配一个人"会让剩下的贴纸 zIndex 跳号，两端渲染顺序不再可比。
    static func stickers(from people: [PersonSlot]) -> [Sticker] {
        let sorted = people.sorted { $0.coverFace.area > $1.coverFace.area }
        var result: [Sticker] = []
        for person in sorted {
            guard let sticker = InteractionGeometry.stickerFor(person: person, zIndex: result.count) else { continue }
            result.append(sticker)
        }
        return result
    }

    /// 未分配/走丢的人脸数量（"还有 N 张脸没贴"提示）。
    static func unassignedCount(_ project: AvatarPinProject) -> Int {
        project.people.filter { $0.status == .unassigned || $0.avatarRef == nil }.count
    }

    /// 是否有任何素材会被写出去（全未分配时导出按钮必须禁用并说明原因）。
    static func hasAnythingToDraw(_ project: AvatarPinProject) -> Bool {
        project.hasAnythingToDraw
    }

    // MARK: 工程文件

    /// 组装工程：`displayOrder` 按数组顺序归一（写盘前重排，保证契约要求 0…n-1）。
    static func makeProject(
        canvas: Canvas,
        source: SourceInfo,
        people: [PersonSlot],
        stickers: [Sticker] = [],
        updatedAt: String? = nil
    ) throws -> AvatarPinProject {
        let normalized = people.sorted { $0.displayOrder < $1.displayOrder }.enumerated().map { index, person in
            person.with(displayOrder: index)
        }
        return try AvatarPinProject(
            canvas: canvas, source: source, people: normalized, stickers: stickers, updatedAt: updatedAt
        )
    }

    /// 生成"人物槽位 + 自动贴纸"一致的工程（大多数 UI 操作都走这里）。
    static func rebuild(_ project: AvatarPinProject, people: [PersonSlot], updatedAt: String? = nil) -> AvatarPinProject {
        let normalized = people.sorted { $0.displayOrder < $1.displayOrder }.enumerated().map { index, person in
            person.with(displayOrder: index)
        }
        let derived = stickers(from: normalized)
        return (try? AvatarPinProject(
            canvas: project.canvas,
            source: project.source,
            people: normalized,
            // 手工贴纸（pinnedToPersonId == nil）保留；由人物派生的贴纸整体重建
            stickers: project.stickers.filter { $0.pinnedToPersonId == nil } + derived,
            updatedAt: updatedAt ?? project.updatedAt
        )) ?? project
    }

    /// 取 `timeMs` 时刻的工程快照：动态照片播放/导出某帧时，
    /// 把每个人物槽位中 `placement.manual == nil` 的人脸位置替换成该时刻的轨迹插值。
    ///
    /// 规则（与 `docs/CONTRACTS.md` 的 faceTrack 语义一致）：
    /// * 没有轨迹的槽位保持原位（静态照片行为）；
    /// * 用户手动拖过的槽位**不跟随**轨迹，永远停在用户放的位置；
    /// * 轨迹在该时刻不可靠 → 状态改为 `trackingUncertain`，UI 必须显式提醒而不是假装准确。
    static func atTimestamp(_ project: AvatarPinProject, timeMs: Int64) -> AvatarPinProject {
        let people = project.people.map { person -> PersonSlot in
            guard person.placement.manual == nil else { return person }
            guard let track = person.track else { return person }
            guard let rect = FaceTrackEvaluator.rect(at: timeMs, track: track) else { return person }
            let uncertain = FaceTrackEvaluator.isUncertain(at: timeMs, track: track)
            let status: SlotStatus
            if person.avatarRef == nil {
                status = .unassigned
            } else if uncertain {
                status = .trackingUncertain
            } else {
                status = .ready
            }
            return person.with(coverFace: rect, status: status)
        }
        return (try? AvatarPinProject(
            canvas: project.canvas,
            source: project.source,
            people: people,
            stickers: project.stickers,
            updatedAt: project.updatedAt
        )) ?? project
    }

    /// 用户确认整段轨迹：清空不可靠区间，关键帧全部标记为 `userCorrection`。
    static func confirmTrack(_ person: PersonSlot) -> PersonSlot {
        guard let track = person.track, let confirmed = try? FaceTrackEvaluator.confirming(track) else { return person }
        return person.with(track: .some(confirmed), status: person.avatarRef == nil ? .unassigned : .ready)
    }

    /// 在当前时刻写入一个用户修正关键帧（"这一段贴歪了，我把脸拖回这里"）。
    static func addKeyframeCorrection(_ person: PersonSlot, timeMs: Int64, rect: FaceRect) -> PersonSlot {
        guard let track = person.track, let corrected = try? FaceTrackEvaluator.withCorrection(track, timeMs: timeMs, rect: rect) else {
            return person
        }
        let uncertain = FaceTrackEvaluator.isUncertain(at: timeMs, track: corrected)
        let status: SlotStatus = person.avatarRef == nil ? .unassigned : (uncertain ? .trackingUncertain : .ready)
        return person.with(track: .some(corrected), status: status)
    }

    /// 把轨迹挂到槽位上：状态按轨迹质量给出。
    static func attach(track: FaceTrack, to person: PersonSlot, durationMs: Int64) -> PersonSlot {
        let status = FaceTrackEvaluator.status(for: track, durationMs: durationMs, hasAvatar: person.avatarRef != nil)
        // 封面帧几何必须与轨迹锚点一致，否则用户看到"列表缩略图"和"画布上的头像"差一截
        let anchored = FaceTrackEvaluator.rect(at: track.anchorTimestampMs, track: track) ?? person.coverFace
        return person.with(track: .some(track), coverFace: anchored, status: status)
    }

    // MARK: 手工贴纸

    /// 新建一个手工贴纸（固定在画面坐标，不跟随人脸）。
    static func makeSticker(
        avatarRef: String,
        centerX: Double,
        centerY: Double,
        diameter: Double,
        rotationDeg: Double = 0,
        zIndex: Int? = nil,
        style: StickerStyle? = nil,
        existing: [Sticker] = []
    ) -> Sticker? {
        let circle = AvatarGeometry.clampCircle(centerX: centerX, centerY: centerY, diameter: diameter, rotationDeg: rotationDeg)
        return try? Sticker(
            id: newId(),
            avatarRef: avatarRef,
            centerX: circle.centerX,
            centerY: circle.centerY,
            diameterByCanvasWidth: circle.diameter,
            rotationDeg: circle.rotationDeg,
            zIndex: zIndex ?? InteractionGeometry.nextTopZ(existing),
            // 风格为可选的"可选"：不想改风格时传 nil，想清空时传 .some(nil)
            style: style.map { .some($0) } ?? .some(try? StickerStyle()),
            pinnedToPersonId: nil
        )
    }

    /// 更新手工贴纸的几何（拖动/缩放结束的一次提交）。
    static func moveSticker(_ sticker: Sticker, to circle: AvatarGeometry.AvatarCircle, in project: AvatarPinProject) -> AvatarPinProject {
        guard sticker.pinnedToPersonId == nil else { return project }
        let moved = sticker.with(
            centerX: circle.centerX, centerY: circle.centerY,
            diameterByCanvasWidth: circle.diameter, rotationDeg: circle.rotationDeg
        )
        let stickers = project.stickers.map { $0.id == sticker.id ? moved : $0 }
        return (try? AvatarPinProject(
            canvas: project.canvas, source: project.source, people: project.people,
            stickers: stickers, updatedAt: project.updatedAt
        )) ?? project
    }

    /// 删除手工贴纸。
    static func removeSticker(_ stickerId: String, from project: AvatarPinProject) -> AvatarPinProject {
        let stickers = project.stickers.filter { $0.id != stickerId || $0.pinnedToPersonId != nil }
        return (try? AvatarPinProject(
            canvas: project.canvas, source: project.source, people: project.people,
            stickers: stickers, updatedAt: project.updatedAt
        )) ?? project
    }
}
