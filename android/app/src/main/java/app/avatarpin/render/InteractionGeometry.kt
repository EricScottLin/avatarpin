package app.avatarpin.render

import app.avatarpin.model.FaceRect
import app.avatarpin.model.PersonSlot
import app.avatarpin.model.Sticker
import app.avatarpin.render.AvatarGeometry.AvatarCircle
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 交互几何：拖动 / 双指缩放 / 旋转 / 层级 / 阅读顺序。
 *
 * 与 `web/src/geometry.mjs` 一一对应（同一输入必须得到同一输出，三端单测分别锁定）。
 * 这些函数都**纯**：接收起始状态与手势增量，返回新的圆，便于单元测试与撤销栈复用。
 */
object InteractionGeometry {

    /** 拖动：基于"手势起点 + 位移"，避免拖动时跳动（原型里的 P1 缺陷就是这样修的）。 */
    fun dragTo(start: AvatarCircle, startX: Double, startY: Double, currentX: Double, currentY: Double): AvatarCircle =
        AvatarGeometry.clampCircle(
            centerX = start.centerX + (currentX - startX),
            centerY = start.centerY + (currentY - startY),
            diameter = start.diameter,
            rotationDeg = start.rotationDeg,
        )

    /** 双指缩放：圆心不动，直径乘以手指间距比。 */
    fun pinchTo(start: AvatarCircle, factor: Double): AvatarCircle =
        AvatarGeometry.clampCircle(start.centerX, start.centerY, start.diameter * factor, start.rotationDeg)

    /** 旋转：角度归一到 (-180, 180]，保持圆心与直径。 */
    fun rotateTo(start: AvatarCircle, deltaDeg: Double): AvatarCircle =
        start.copy(rotationDeg = normalizeDegrees(start.rotationDeg + deltaDeg))

    /** 直接设置直径（滑块/滚轮）。 */
    fun resizeTo(start: AvatarCircle, diameter: Double): AvatarCircle =
        AvatarGeometry.clampCircle(start.centerX, start.centerY, diameter, start.rotationDeg)

    /** 归一化角度到 (-180, 180]。 */
    fun normalizeDegrees(deg: Double): Double {
        val wrapped = ((deg + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
        return if (wrapped <= -180.0) 180.0 else wrapped
    }

    /** 稳定排序：zIndex 小的在下；相同 zIndex 保持数据顺序（先出现的在下）。 */
    fun <T> sortedByZ(items: List<T>, zIndex: (T) -> Int): List<T> =
        items.mapIndexed { index, item -> item to index }
            .sortedWith(compareBy<Pair<T, Int>> { zIndex(it.first) }.thenBy { it.second })
            .map { it.first }

    /** 下一个置顶 zIndex。 */
    fun nextTopZ(stickers: List<Sticker>): Int = stickers.maxOfOrNull { it.zIndex }?.plus(1) ?: 0

    /** 命中检测：从最上层开始找第一个命中的贴纸。 */
    fun hitTest(
        stickers: List<Sticker>,
        x: Double,
        y: Double,
        canvasWidth: Int,
        canvasHeight: Int,
    ): Sticker? = sortedByZ(stickers) { it.zIndex }.asReversed().firstOrNull { sticker ->
        AvatarGeometry.contains(
            AvatarCircle(sticker.centerX, sticker.centerY, sticker.diameterByCanvasWidth, sticker.rotationDeg),
            x,
            y,
            canvasWidth,
            canvasHeight,
        )
    }

    /** 人物槽位 → 贴纸几何（导出与预览共用；未分配的人物不产生贴纸）。 */
    fun stickerFor(person: PersonSlot, zIndex: Int = 0): Sticker? {
        if (!AvatarGeometry.draws(person)) return null
        val avatar = AvatarGeometry.avatarForPerson(person)
        return Sticker(
            id = "slot-${person.id}",
            avatarRef = person.avatarRef ?: return null,
            centerX = avatar.centerX,
            centerY = avatar.centerY,
            diameterByCanvasWidth = avatar.diameter,
            rotationDeg = avatar.rotationDeg,
            zIndex = zIndex,
            style = person.style,
            pinnedToPersonId = person.id,
        )
    }

    /**
     * 人脸阅读顺序：从上到下分组（行高阈值 = 中位脸高 × 0.6），组内从左到右。
     *
     * 为什么需要：多人合影的"人物列表"顺序必须直觉（先上排后下排、每排从左到右），
     * 而不是检测器输出的顺序。三端实现必须一致，否则用户在两处看到的人物编号不同。
     */
    fun readingOrder(faces: List<FaceRect>): List<FaceRect> {
        if (faces.isEmpty()) return emptyList()
        val heights = faces.map { it.height }.sorted()
        val median = heights[heights.size / 2]
        val rowThreshold = median * 0.6
        val byTop = faces.mapIndexed { index, face -> IndexedFace(face, index) }
            .sortedWith(compareBy<IndexedFace> { it.face.centerY }.thenBy { it.face.centerX })

        val rows = mutableListOf<Row>()
        for (entry in byTop) {
            val row = rows.lastOrNull()
            if (row != null && abs(entry.face.centerY - row.anchorY) <= rowThreshold) {
                row.items += entry
            } else {
                rows += Row(entry.face.centerY).also { it.items += entry }
            }
        }
        return rows.flatMap { row -> row.items.sortedBy { it.face.centerX }.map { it.face } }
    }

    private data class IndexedFace(val face: FaceRect, val index: Int)

    private data class Row(val anchorY: Double, val items: MutableList<IndexedFace> = mutableListOf())

    /** 两个圆的视觉重叠比例（用于"头像互相压住"的提示与自动错开）。 */
    fun overlapRatio(a: AvatarCircle, b: AvatarCircle): Double {
        val ra = a.diameter / 2
        val rb = b.diameter / 2
        val dx = a.centerX - b.centerX
        val dy = a.centerY - b.centerY
        val distance = kotlin.math.hypot(dx, dy)
        val sum = ra + rb
        if (distance >= sum) return 0.0
        val smaller = min(ra, rb)
        val overlap = sum - distance
        return (overlap / (smaller * 2)).coerceIn(0.0, 1.0)
    }

    /**
     * 自动错开：当两个人像几乎完全重叠（例如前后排站位导致投影重合）时，
     * 把较小的一方沿两者连线推开，避免"只看到一个头像"。返回新的圆（不修改输入）。
     */
    fun nudgeApart(a: AvatarCircle, b: AvatarCircle, maxShift: Double = 0.06): Pair<AvatarCircle, AvatarCircle> {
        val small = if (a.diameter <= b.diameter) a else b
        val large = if (a.diameter <= b.diameter) b else a
        if (overlapRatio(small, large) < 0.6) return a to b
        val dx = small.centerX - large.centerX
        val dy = small.centerY - large.centerY
        val length = kotlin.math.hypot(dx, dy)
        // 完全同心时没有可用的连线方向：默认向上错开（人像通常脸在上方，向上更不挡人）
        val (ux, uy) = if (length < 1e-6) 0.0 to -1.0 else dx / length to dy / length
        // 推开距离要够：至少让两者的重叠降到阈值以下（同心时约为 0.4×大圆直径）
        val shift = min(maxShift, (large.diameter + small.diameter) / 2)
        val moved = AvatarGeometry.clampCircle(
            small.centerX + ux * shift,
            small.centerY + uy * shift,
            small.diameter,
            small.rotationDeg,
        )
        return if (a.diameter <= b.diameter) moved to b else a to moved
    }
}
