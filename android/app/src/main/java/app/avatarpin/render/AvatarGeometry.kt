package app.avatarpin.render

import app.avatarpin.model.FaceRect
import app.avatarpin.model.PersonSlot
import app.avatarpin.model.Placement
import app.avatarpin.model.SlotStatus
import kotlin.math.max
import kotlin.math.min

/**
 * 头像贴几何内核（Android 端）。
 *
 * **与 `web/src/geometry.mjs` 同一套规则**（三端共用）：同一份工程文件在 Web 预览、
 * Android、iOS 上的贴纸位置必须完全一致，否则"预览很好看、导出错位"。
 * 规则来源：`LiveAvatar-双端开发蓝图` 第 4 节 + `docs/CONTRACTS.md`。
 *
 * 坐标约定：全部相对"已应用方向后的画面"归一化（0…1，原点左上）；
 * 直径以**画布宽度**为基准，因此圆在像素空间始终是正圆。
 */
object AvatarGeometry {

    /** 头像直径合法范围（画布宽度比例），与 schema 一致。 */
    /** 归一化量的最小有效精度：1e-4 ≈ 4K 画布下的 0.4px，肉眼不可见。
     *  浮点抖动（如 0.1 × 0.1 = 0.010000000000000002 被夹到 0.03 后又乘回去）会让
     *  "夹取后仍越界"这类问题漏到运行时，因此在比较前统一按这个精度取整。 */
    const val EPSILON = 1e-4

    const val MIN_DIAMETER = 0.06
    const val MAX_DIAMETER = 0.45

    /** 默认头像直径 = 脸框宽度 × 该系数。 */
    const val DEFAULT_FACE_SCALE = 1.15

    /** 侧脸时脸框很窄，用高度 × 该系数兜底，保证头像可见。 */
    const val HEIGHT_FALLBACK_RATIO = 0.72

    /** 归一化头像圆。 */
    data class AvatarCircle(
        val centerX: Double,
        val centerY: Double,
        /** 直径（画布宽度比例）。 */
        val diameter: Double,
        val rotationDeg: Double = 0.0,
    )

    /** 有效放置参数：人工修正优先于自动结果。 */
    data class EffectivePlacement(
        val scale: Double,
        val offsetX: Double,
        val offsetY: Double,
        val lockedDiameter: Double?,
        val rotationDeg: Double,
        val isManual: Boolean,
    )

    fun clamp(value: Double, lo: Double, hi: Double): Double = min(hi, max(lo, value))

    /** 把头像圆收进画布内（按比例回缩直径，**不改变圆心意义**：圆心也被夹住）。 */
    fun clampCircle(centerX: Double, centerY: Double, diameter: Double, rotationDeg: Double = 0.0): AvatarCircle {
        val d = clamp(diameter, MIN_DIAMETER, MAX_DIAMETER)
        // 半径按 EPSILON 向下取整：宁可多缩一点，也绝不让圆越过画面边界（浮点抖动不得漏到运行时）
        val r = Math.floor(d / 2 / EPSILON) * EPSILON
        return AvatarCircle(
            centerX = clamp(centerX, r, 1 - r),
            centerY = clamp(centerY, r, 1 - r),
            diameter = d,
            rotationDeg = rotationDeg,
        )
    }

    /** 有效放置：manual 非 null 时完全接管（这是"手动修改永不被重新检测覆盖"的几何体现）。 */
    fun effectivePlacement(placement: Placement): EffectivePlacement {
        val auto = placement.auto
        val manual = placement.manual
        if (manual != null) {
            return EffectivePlacement(
                scale = manual.scale,
                offsetX = manual.offsetX,
                offsetY = manual.offsetY,
                lockedDiameter = auto.lockedDiameter,
                rotationDeg = manual.rotationDeg,
                isManual = true,
            )
        }
        return EffectivePlacement(
            scale = auto.scale,
            offsetX = auto.offsetX,
            offsetY = auto.offsetY,
            lockedDiameter = auto.lockedDiameter,
            rotationDeg = 0.0,
            isManual = false,
        )
    }

    /**
     * 由封面人脸框 + 放置参数计算头像圆。
     *
     * 直径规则（与 `web/src/geometry.mjs` 的 `avatarRectForFace` 逐字一致）：
     * `max(脸宽, 脸高 × 0.72) × scale`，默认 scale = 1.15（即"头像直径 = 脸宽 × 1.15"）；
     * `lockedDiameter` 优先（"锁定直径"是显式用户意图）；手动 scale 与自动 scale 同口径。
     */
    fun avatarForFace(face: FaceRect, placement: EffectivePlacement): AvatarCircle {
        val base = max(face.width, face.height * HEIGHT_FALLBACK_RATIO)
        val diameter = placement.lockedDiameter ?: (base * placement.scale)
        return clampCircle(
            centerX = face.centerX + placement.offsetX,
            centerY = face.centerY + placement.offsetY,
            diameter = diameter,
            rotationDeg = placement.rotationDeg,
        )
    }

    /** 人物槽位 → 头像圆（自动定位 + 人工修正）。 */
    fun avatarForPerson(person: PersonSlot): AvatarCircle =
        avatarForFace(person.coverFace, effectivePlacement(person.placement))

    /** 是否真的会画出贴纸：未分配的脸绝不覆盖。 */
    fun draws(person: PersonSlot): Boolean =
        person.avatarRef != null && person.status != SlotStatus.UNASSIGNED

    /** 像素尺寸下的头像（直径按宽度换算，保持正圆）。 */
    data class PixelCircle(
        val centerXPx: Double,
        val centerYPx: Double,
        val diameterPx: Double,
        val rotationDeg: Double,
    ) {
        val radiusPx: Double get() = diameterPx / 2
    }

    fun toPixels(circle: AvatarCircle, width: Int, height: Int): PixelCircle = toPixels(circle, width.toLong(), height.toLong())

    fun toPixels(circle: AvatarCircle, canvasWidth: Long, canvasHeight: Long): PixelCircle {
        val diameterPx = circle.diameter * canvasWidth
        return PixelCircle(
            centerXPx = circle.centerX * canvasWidth,
            centerYPx = circle.centerY * canvasHeight,
            diameterPx = diameterPx,
            rotationDeg = circle.rotationDeg,
        )
    }

    /** 命中检测（点是否落在圆内，坐标归一化）。 */
    fun contains(circle: AvatarCircle, x: Double, y: Double, canvasWidth: Int, canvasHeight: Int): Boolean {
        val p = toPixels(circle, canvasWidth, canvasHeight)
        val dx = x * canvasWidth - p.centerXPx
        val dy = y * canvasHeight - p.centerYPx
        return dx * dx + dy * dy <= p.radiusPx * p.radiusPx
    }

    /** 按"从左到右、从上到下"的阅读顺序排序人脸（人物列表的默认顺序）。 */
    fun orderFaces(faces: List<FaceRect>): List<FaceRect> = InteractionGeometry.readingOrder(faces)

    /** 按"视觉大小 + 位置"给人物排序：大脸优先，靠左/靠上者更靠前（displayOrder 的生成规则）。 */
    fun orderPeople(people: List<PersonSlot>): List<PersonSlot> = people.sortedWith(
        compareByDescending<PersonSlot> { it.coverFace.width * it.coverFace.height }
            .thenBy { it.coverFace.centerY }
            .thenBy { it.coverFace.centerX },
    )
}
