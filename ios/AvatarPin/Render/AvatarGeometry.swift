import CoreGraphics
import Foundation

/// 头像贴几何内核（iOS 端）。
///
/// **与 `web/src/geometry.mjs`、`android/.../render/AvatarGeometry.kt` 同一套规则**：
/// 同一份工程文件在三端必须得到完全相同的贴纸位置，否则会出现"预览很好看、导出错位"。
/// 规则来源：`docs/attachments/02` 第 4 节 + `docs/CONTRACTS.md`。
///
/// 坐标约定：全部相对"已应用方向后的画面"归一化（0…1，原点左上）；
/// 直径以**画布宽度**为基准，因此在像素空间永远是正圆（不管画布是横还是竖）。
enum AvatarGeometry {

    /// 归一化量的最小有效精度：1e-4 ≈ 4K 画布下的 0.4px，肉眼不可见。
    ///
    /// 为什么要这个常数：浮点抖动（例如 0.1 × 0.1 = 0.010000000000000002 被夹到下限
    /// 后再参与运算）会让"夹取后仍越界"这类问题漏到运行时。所有比较前统一在这个精度上取整。
    static let epsilon = 0.0001

    /// 头像直径合法范围（画布宽度比例），与 schema 的 `diameterByCanvasWidth` 一致。
    static let minDiameter = 0.06
    static let maxDiameter = 0.45

    /// 默认头像直径 = 脸框宽度 × 该系数。
    static let defaultFaceScale = 1.15

    /// 侧脸时脸框很窄，用（脸高 × 该系数）兜底，保证头像小不到看不见。
    static let heightFallbackRatio = 0.72

    /// 归一化头像圆。
    struct AvatarCircle: Equatable {
        var centerX: Double
        var centerY: Double
        /// 直径（画布宽度比例）。
        var diameter: Double
        /// 顺时针角度；0 表示正立。
        var rotationDeg: Double

        init(centerX: Double, centerY: Double, diameter: Double, rotationDeg: Double = 0) {
            self.centerX = centerX
            self.centerY = centerY
            self.diameter = diameter
            self.rotationDeg = rotationDeg
        }
    }

    /// 有效放置参数：人工修正优先于自动结果。
    struct EffectivePlacement: Equatable {
        var scale: Double
        var offsetX: Double
        var offsetY: Double
        var lockedDiameter: Double?
        var rotationDeg: Double
        var isManual: Bool
    }

    static func clamp(_ value: Double, _ low: Double, _ high: Double) -> Double {
        // 防御 NaN：`min/max` 对 NaN 的行为依赖参数顺序，显式拦截更稳
        guard value.isFinite else { return low }
        return min(high, max(low, value))
    }

    /// 把头像圆收进画布内。
    ///
    /// 半径按 `epsilon` **向下**取整：宁可多缩 0.0001（肉眼不可见），也绝不让圆越过画面边界
    /// ——半截头像比小一点的头像难看得多，而且会被用户当成 bug。
    static func clampCircle(centerX: Double, centerY: Double, diameter: Double, rotationDeg: Double = 0) -> AvatarCircle {
        let clampedDiameter = clamp(diameter, minDiameter, maxDiameter)
        let radius = floor(clampedDiameter / 2 / epsilon) * epsilon
        return AvatarCircle(
            centerX: clamp(centerX, radius, 1 - radius),
            centerY: clamp(centerY, radius, 1 - radius),
            diameter: clampedDiameter,
            rotationDeg: rotationDeg
        )
    }

    static func clampCircle(_ circle: AvatarCircle) -> AvatarCircle {
        clampCircle(centerX: circle.centerX, centerY: circle.centerY, diameter: circle.diameter, rotationDeg: circle.rotationDeg)
    }

    /// 有效放置：`manual` 非 nil 时完全接管。
    ///
    /// 这是"用户手动改过就永不被自动重算覆盖"在几何层的体现：
    /// 只要 manual 存在，自动检测结果里怎么变都不会影响这个头像的位置。
    static func effectivePlacement(_ placement: Placement) -> EffectivePlacement {
        // 单一实现：委托给模型层的 `Placement.effective`（见 Placement.swift），
        // 避免两处各写一遍"手动优先"规则而慢慢走偏。
        let effective = placement.effective
        return EffectivePlacement(
            scale: effective.scale,
            offsetX: effective.offsetX,
            offsetY: effective.offsetY,
            lockedDiameter: effective.lockedDiameter,
            rotationDeg: effective.rotationDeg,
            isManual: effective.isManual
        )
    }

    /// 手动 scale 与自动 scale 同口径（都是相对脸框基准尺寸的倍数）。
    static func avatarForFace(_ face: FaceRect, placement: Placement) -> AvatarCircle {
        avatarForFace(face, placement: effectivePlacement(placement))
    }

    /// 同上，但直接给已算好的有效参数（导出/预览在热路径上会先算一次复用）。
    static func avatarForFace(_ face: FaceRect, placement: EffectivePlacement) -> AvatarCircle {
        let base = max(face.width, face.height * heightFallbackRatio)
        let diameter = placement.lockedDiameter ?? (base * placement.scale)
        return clampCircle(
            centerX: face.centerX + placement.offsetX,
            centerY: face.centerY + placement.offsetY,
            diameter: diameter,
            rotationDeg: placement.rotationDeg
        )
    }

    /// 人物槽位 → 头像圆（自动定位 + 人工修正）。
    static func avatarForPerson(_ person: PersonSlot) -> AvatarCircle {
        avatarForFace(person.coverFace, placement: effectivePlacement(person.placement))
    }

    /// 是否真的会画出贴纸：**没分配头像的脸绝不覆盖**（哪怕检测置信度再高）。
    static func draws(_ person: PersonSlot) -> Bool {
        person.avatarRef != nil && person.status.isExportable
    }

    /// 像素尺寸下的头像（直径按宽度换算，保持正圆）。
    struct PixelCircle: Equatable {
        var centerXPx: Double
        var centerYPx: Double
        var diameterPx: Double
        var rotationDeg: Double

        var radiusPx: Double { diameterPx / 2 }
    }

    static func toPixels(_ circle: AvatarCircle, canvasWidth: Int, canvasHeight: Int) -> PixelCircle {
        toPixels(circle, canvasWidth: Double(canvasWidth), canvasHeight: Double(canvasHeight))
    }

    static func toPixels(_ circle: AvatarCircle, canvasWidth: Double, canvasHeight: Double) -> PixelCircle {
        PixelCircle(
            centerXPx: circle.centerX * canvasWidth,
            centerYPx: circle.centerY * canvasHeight,
            diameterPx: circle.diameter * canvasWidth,
            rotationDeg: circle.rotationDeg
        )
    }

    /// 命中检测：点是否落在圆内。
    ///
    /// 先在像素空间把 y 也换算成"宽度单位"再算距离——直接比较归一化半径在
    /// 非正方形画布上会得到一个椭圆，用户点圆角处会误判。
    static func contains(_ circle: AvatarCircle, x: Double, y: Double, canvasWidth: Int, canvasHeight: Int) -> Bool {
        let pixels = toPixels(circle, canvasWidth: canvasWidth, canvasHeight: canvasHeight)
        let dx = x * Double(canvasWidth) - pixels.centerXPx
        let dy = y * Double(canvasHeight) - pixels.centerYPx
        return dx * dx + dy * dy <= pixels.radiusPx * pixels.radiusPx
    }

    /// 阅读顺序（人物列表的默认顺序）：见 `InteractionGeometry.readingOrder`。
    static func orderFaces(_ faces: [FaceRect]) -> [FaceRect] {
        InteractionGeometry.readingOrder(faces)
    }

    /// 按"视觉大小 + 位置"给人物排序：大脸优先，靠左/靠上者更靠前。
    static func orderPeople(_ people: [PersonSlot]) -> [PersonSlot] {
        people.sorted { left, right in
            let leftArea = left.coverFace.area
            let rightArea = right.coverFace.area
            if leftArea != rightArea { return leftArea > rightArea }
            if left.coverFace.centerY != right.coverFace.centerY { return left.coverFace.centerY < right.coverFace.centerY }
            return left.coverFace.centerX < right.coverFace.centerX
        }
    }
}

/// 交互几何：拖动 / 双指缩放 / 旋转 / 层级 / 阅读顺序。
///
/// 与 `web/src/geometry.mjs`、Android `InteractionGeometry.kt` 一一对应。
/// 这些函数都是**纯函数**：接收手势起始状态与增量、返回新的圆，因此可以直接单测，
/// 也可以被撤销栈当成"一次手势 = 一个快照"的原子操作。
enum InteractionGeometry {

    /// 拖动：基于"手势起点 + 位移"计算，而不是累加每一帧的 delta。
    ///
    /// 累加 delta 会在用户快速拖动时因丢帧而漂移（原型里的 P1 缺陷就是这样修的）。
    static func dragTo(start: AvatarGeometry.AvatarCircle, startX: Double, startY: Double, currentX: Double, currentY: Double) -> AvatarGeometry.AvatarCircle {
        AvatarGeometry.clampCircle(
            centerX: start.centerX + (currentX - startX),
            centerY: start.centerY + (currentY - startY),
            diameter: start.diameter,
            rotationDeg: start.rotationDeg
        )
    }

    /// 双指缩放：圆心不动，直径乘以两指间距比。
    static func pinchTo(start: AvatarGeometry.AvatarCircle, factor: Double) -> AvatarGeometry.AvatarCircle {
        AvatarGeometry.clampCircle(
            centerX: start.centerX, centerY: start.centerY,
            diameter: start.diameter * factor, rotationDeg: start.rotationDeg
        )
    }

    /// 旋转：角度归一到 (-180, 180]，保持圆心与直径。
    static func rotateTo(start: AvatarGeometry.AvatarCircle, deltaDeg: Double) -> AvatarGeometry.AvatarCircle {
        AvatarGeometry.AvatarCircle(
            centerX: start.centerX, centerY: start.centerY,
            diameter: start.diameter, rotationDeg: normalizeDegrees(start.rotationDeg + deltaDeg)
        )
    }

    /// 直接设置直径（滑块/滚轮）。
    static func resizeTo(start: AvatarGeometry.AvatarCircle, diameter: Double) -> AvatarGeometry.AvatarCircle {
        AvatarGeometry.clampCircle(centerX: start.centerX, centerY: start.centerY, diameter: diameter, rotationDeg: start.rotationDeg)
    }

    /// 归一化角度到 (-180, 180]。
    static func normalizeDegrees(_ deg: Double) -> Double {
        guard deg.isFinite else { return 0 }
        let wrapped = (deg + 180).truncatingRemainder(dividingBy: 360)
        let shifted = (wrapped < 0 ? wrapped + 360 : wrapped) - 180
        return shifted <= -180 ? 180 : shifted
    }

    /// 稳定排序：zIndex 小的在下；相同 zIndex 保持数组顺序（先出现的在下）。
    /// 用 `enumerated()` 而不是 `sorted(by:)` 的不稳定实现，保证三端渲染顺序一致。
    static func sortedByZ<T>(_ items: [T], zIndex: (T) -> Int) -> [T] {
        items.enumerated()
            .sorted { left, right in
                let lz = zIndex(left.element)
                let rz = zIndex(right.element)
                if lz != rz { return lz < rz }
                return left.offset < right.offset
            }
            .map(\.element)
    }

    /// 下一个置顶 zIndex。
    static func nextTopZ(_ stickers: [Sticker]) -> Int {
        (stickers.map(\.zIndex).max() ?? -1) + 1
    }

    /// 命中检测：从最上层开始找第一个命中的贴纸。
    static func hitTest(_ stickers: [Sticker], x: Double, y: Double, canvasWidth: Int, canvasHeight: Int) -> Sticker? {
        sortedByZ(stickers, zIndex: { $0.zIndex }).reversed().first { sticker in
            AvatarGeometry.contains(
                AvatarGeometry.AvatarCircle(
                    centerX: sticker.centerX, centerY: sticker.centerY,
                    diameter: sticker.diameterByCanvasWidth, rotationDeg: sticker.rotationDeg
                ),
                x: x, y: y, canvasWidth: canvasWidth, canvasHeight: canvasHeight
            )
        }
    }

    /// 人物槽位 → 贴纸几何（导出与预览共用；未分配的人物不产生贴纸）。
    ///
    /// `pinnedToPersonId` 必须填：动态照片导出时要靠它把"这张贴纸跟着哪条轨迹"对应起来。
    static func stickerFor(person: PersonSlot, zIndex: Int = 0) -> Sticker? {
        guard AvatarGeometry.draws(person), let avatarRef = person.avatarRef else { return nil }
        let circle = AvatarGeometry.avatarForPerson(person)
        return try? Sticker(
            id: StickerId.forPerson(person.id),
            avatarRef: avatarRef,
            centerX: circle.centerX,
            centerY: circle.centerY,
            diameterByCanvasWidth: circle.diameter,
            rotationDeg: circle.rotationDeg,
            zIndex: zIndex,
            style: person.style,
            pinnedToPersonId: person.id
        )
    }

    /// 人脸阅读顺序：从上到下分组（行高阈值 = 中位脸高 × 0.6），组内从左到右。
    ///
    /// 为什么需要：多人合影的"人物列表"顺序必须符合直觉（先上排后下排、每排从左到右），
    /// 而不是检测器输出的顺序。三端必须一致，否则用户在两处看到的人物编号不同。
    static func readingOrder(_ faces: [FaceRect]) -> [FaceRect] {
        guard !faces.isEmpty else { return [] }
        let heights = faces.map(\.height).sorted()
        // 中位数：偶数个时取上中位（与 Android 的 `heights[size / 2]` 相同）
        let median = heights[heights.count / 2]
        let rowThreshold = median * 0.6
        let byTop = faces.enumerated()
            .sorted { left, right in
                if left.element.centerY != right.element.centerY { return left.element.centerY < right.element.centerY }
                return left.element.centerX < right.element.centerX
            }
            .map(\.element)

        var rows: [(anchorY: Double, items: [FaceRect])] = []
        for face in byTop {
            if var last = rows.last, abs(face.centerY - last.anchorY) <= rowThreshold {
                last.items.append(face)
                rows[rows.count - 1] = last
            } else {
                rows.append((anchorY: face.centerY, items: [face]))
            }
        }
        return rows.flatMap { row in
            row.items.enumerated()
                .sorted { left, right in
                    if left.element.centerX != right.element.centerX { return left.element.centerX < right.element.centerX }
                    return left.offset < right.offset
                }
                .map(\.element)
        }
    }

    /// 两个圆的视觉重叠比例（"头像互相压住"的提示依据）。
    static func overlapRatio(_ a: AvatarGeometry.AvatarCircle, _ b: AvatarGeometry.AvatarCircle) -> Double {
        let ra = a.diameter / 2
        let rb = b.diameter / 2
        let distance = hypot(a.centerX - b.centerX, a.centerY - b.centerY)
        let sum = ra + rb
        guard distance < sum else { return 0 }
        let smaller = min(ra, rb)
        let overlap = sum - distance
        return AvatarGeometry.clamp(overlap / (smaller * 2), 0, 1)
    }

    /// 自动错开：两个人像几乎完全重叠（前后排站位导致投影重合）时，把较小的一方推开，
    /// 避免"只看到一个头像"。返回新的圆（不修改输入）。
    static func nudgeApart(
        _ a: AvatarGeometry.AvatarCircle,
        _ b: AvatarGeometry.AvatarCircle,
        maxShift: Double = 0.06
    ) -> (AvatarGeometry.AvatarCircle, AvatarGeometry.AvatarCircle) {
        let small = a.diameter <= b.diameter ? a : b
        let large = a.diameter <= b.diameter ? b : a
        guard overlapRatio(small, large) >= 0.6 else { return (a, b) }
        let dx = small.centerX - large.centerX
        let dy = small.centerY - large.centerY
        let length = hypot(dx, dy)
        // 完全同心时没有连线方向：默认向上错开（人像的脸通常在上方，向上更不挡人）
        let (ux, uy) = length < 1e-6 ? (0.0, -1.0) : (dx / length, dy / length)
        let shift = min(maxShift, (large.diameter + small.diameter) / 2)
        let moved = AvatarGeometry.clampCircle(
            centerX: small.centerX + ux * shift,
            centerY: small.centerY + uy * shift,
            diameter: small.diameter,
            rotationDeg: small.rotationDeg
        )
        return a.diameter <= b.diameter ? (moved, b) : (a, moved)
    }
}

/// 由人物槽位派生的贴纸 id。
///
/// 契约要求贴纸 `id` 是 UUID 形式，但"跟人走的贴纸"每次重算都会变一次，
/// 随机 UUID 会让 JSON diff 全是噪音。这里用**确定性 UUID v5 风格**的哈希：
/// 同样的 personId 永远得到同样的贴纸 id，且仍然是合法 UUID 文本。
enum StickerId {
    static func forPerson(_ personId: String) -> String {
        let normalized = personId.lowercased().replacingOccurrences(of: "uuid:", with: "")
        if normalized.count == 36, normalized.range(of: ProjectSchema.entityIdPattern, options: .regularExpression) != nil {
            return normalized
        }
        // 非 UUID 文本（理论上不会出现，PersonSlot 已校验）：用 FNV-1a 生成稳定 128 位
        var hash: UInt64 = 0xcbf2_9ce4_8422_2325
        for byte in personId.utf8 {
            hash = (hash ^ UInt64(byte)) &* 0x0000_0100_0000_01b3
        }
        var second: UInt64 = hash &* 0x9E37_79B9_7F4A_7C15
        second ^= second >> 29
        let hex = String(format: "%016llx%016llx", hash, second)
        let chars = Array(hex)
        func slice(_ range: Range<Int>) -> String { String(chars[range]) }
        return "\(slice(0..<8))-\(slice(8..<12))-\(slice(12..<16))-\(slice(16..<20))-\(slice(20..<32))"
    }
}
