package app.avatarpin.render

import app.avatarpin.model.AutoPlacement
import app.avatarpin.model.FaceRect
import app.avatarpin.model.ManualPlacement
import app.avatarpin.model.PersonSlot
import app.avatarpin.model.Placement
import app.avatarpin.model.SlotStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 头像几何规则（圆形贴纸的位置/大小/夹取）。
 *
 * 这些数值是产品的"视觉宪法"：默认直径 = 脸宽 × 1.15，直径范围 6%–45% 画布宽。
 * 与共享 Web 内核（`web/src/geometry.mjs`）逐条对应，两端必须给出完全相同的结果，
 * 否则同一个工程在两端导出的大小会不一致。
 */
class AvatarGeometryTest {

    private fun face(
        centerX: Double = 0.5,
        centerY: Double = 0.5,
        width: Double = 0.2,
        height: Double = 0.25,
        confidence: Double = 0.95,
    ) = FaceRect(centerX, centerY, width, height, 0.0, confidence)

    private fun slot(
        face: FaceRect = face(),
        avatarRef: String? = "local-abc",
        auto: AutoPlacement = AutoPlacement(),
        manual: ManualPlacement? = null,
        order: Int = 0,
    ) = PersonSlot(
        id = "p$order",
        displayOrder = order,
        coverFace = face,
        avatarRef = avatarRef,
        placement = Placement(auto = auto, manual = manual),
        status = if (avatarRef == null) SlotStatus.UNASSIGNED else SlotStatus.READY,
        track = null,
        style = null,
    )

    @Test
    fun `default diameter is face width times 1_15`() {
        val circle = AvatarGeometry.avatarForFace(face(width = 0.2), AvatarGeometry.effectivePlacement(Placement(AutoPlacement())))
        assertEquals(0.2 * AvatarGeometry.DEFAULT_FACE_SCALE, circle.diameter, 1e-9)
        assertEquals(1.15, AvatarGeometry.DEFAULT_FACE_SCALE, 1e-9)
    }

    @Test
    fun `narrow profiles fall back to face height`() {
        // 侧脸：宽度很窄但高度正常 → 取 max(宽, 高 × 0.72)，避免头像小到看不见
        val narrow = face(width = 0.05, height = 0.2)
        val circle = AvatarGeometry.avatarForFace(narrow, AvatarGeometry.effectivePlacement(Placement(AutoPlacement())))
        assertEquals(0.2 * AvatarGeometry.HEIGHT_FALLBACK_RATIO * 1.15, circle.diameter, 1e-9)
        // 矮胖的脸（宽 0.2 / 高 0.1）：高度回退值更小，仍以宽度为准
        val squat = AvatarGeometry.avatarForFace(
            face(width = 0.2, height = 0.1),
            AvatarGeometry.effectivePlacement(Placement(AutoPlacement())),
        )
        assertEquals(0.2 * 1.15, squat.diameter, 1e-9)
    }

    @Test
    fun `manual scale always wins over automatic scale`() {
        val manual = ManualPlacement(scale = 0.6, offsetX = 0.1, offsetY = -0.1, rotationDeg = 15.0)
        val circle = AvatarGeometry.avatarForPerson(slot(manual = manual))
        val auto = AvatarGeometry.avatarForFace(face(), AvatarGeometry.effectivePlacement(Placement(AutoPlacement())))
        // 手动 scale 与自动同口径（默认脸 0.2×0.25 → base = max(0.2, 0.25×0.72) = 0.2）
        assertEquals("手动缩放是相对脸框的倍数", 0.2 * 0.6, circle.diameter, 1e-9)
        // 同一份 placement 用自动 scale 时应得到默认 1.15 倍的直径
        assertEquals(0.2 * 1.15, auto.diameter, 1e-9)
        assertEquals(face().centerX + 0.1, circle.centerX, 1e-9)
        assertEquals(face().centerY - 0.1, circle.centerY, 1e-9)
        assertEquals(15.0, circle.rotationDeg, 1e-9)
    }

    @Test
    fun `locked diameter pins the size regardless of face size`() {
        val locked = AutoPlacement(scale = 3.0, lockedDiameter = 0.3)
        val circle = AvatarGeometry.avatarForFace(face(width = 0.05), AvatarGeometry.effectivePlacement(Placement(locked)))
        assertEquals(0.3, circle.diameter, 1e-9)
    }

    @Test
    fun `diameter is clamped to the design range`() {
        // 模型层会拒绝越界的 scale/lockedDiameter，越界的直径只可能来自人脸框本身或手动缩放
        val huge = AvatarGeometry.avatarForFace(
            face(width = 0.9),
            AvatarGeometry.effectivePlacement(Placement(AutoPlacement())),
        )
        assertEquals(AvatarGeometry.MAX_DIAMETER, huge.diameter, 1e-9)
        val small = AvatarGeometry.avatarForFace(
            face(width = 0.02, height = 0.02),
            AvatarGeometry.effectivePlacement(Placement(AutoPlacement(scale = 0.5))),
        )
        // 0.02 × 1.15 × 0.5 = 0.0115 < 0.06 下限
        assertEquals(AvatarGeometry.MIN_DIAMETER, small.diameter, 1e-9)
        // 直接给越界直径也必须被夹取（防御性：任何调用方都不应能把头像贴成一条缝）
        assertEquals(AvatarGeometry.MIN_DIAMETER, AvatarGeometry.clampCircle(0.5, 0.5, 0.001).diameter, 1e-9)
        assertEquals(0.06, AvatarGeometry.MIN_DIAMETER, 1e-9)
        assertEquals(0.45, AvatarGeometry.MAX_DIAMETER, 1e-9)
    }

    @Test
    fun `circles near the border are pushed fully inside`() {
        // 脸贴左上角：圆心必须被夹到半径处，保证整个圆都在画面内（不出现半截头像）
        val corner = AvatarGeometry.clampCircle(0.0, 0.0, 0.2)
        val radius = corner.diameter / 2
        // 半径按 EPSILON 向下取整，因此圆心可能比理论半径小不到 1e-4
        assertEquals(radius, corner.centerX, AvatarGeometry.EPSILON + 1e-9)
        assertEquals(radius, corner.centerY, AvatarGeometry.EPSILON + 1e-9)

        val clamped = AvatarGeometry.clampCircle(1.2, -0.3, 0.2)
        assertEquals("右上边缘：圆心夹到 1 - 半径", 1 - clamped.diameter / 2, clamped.centerX, AvatarGeometry.EPSILON)
        assertEquals(0.1, clamped.centerY, AvatarGeometry.EPSILON)
    }

    @Test
    fun `circle larger than the canvas is centred instead of going negative`() {
        // 直径先被夹到 0.45（上限），再据此夹取圆心，保证整圆可见
        val oversized = AvatarGeometry.clampCircle(0.1, 0.9, 1.4)
        assertEquals(AvatarGeometry.MAX_DIAMETER, oversized.diameter, 1e-9)
        assertEquals(0.225, oversized.centerX, AvatarGeometry.EPSILON)
        assertEquals(0.775, oversized.centerY, AvatarGeometry.EPSILON)
    }

    @Test
    fun `unassigned people are never drawn`() {
        assertFalse("未分配头像的人绝不能覆盖原图", AvatarGeometry.draws(slot(avatarRef = null)))
        assertTrue(AvatarGeometry.draws(slot(avatarRef = "local-abc")))
    }

    @Test
    fun `toPixels maps normalised geometry onto the canvas`() {
        val circle = AvatarGeometry.AvatarCircle(centerX = 0.25, centerY = 0.75, diameter = 0.2, rotationDeg = 0.0)
        val pixels = AvatarGeometry.toPixels(circle, width = 1000, height = 2000)
        assertEquals(250.0, pixels.centerXPx, 1e-9)
        assertEquals(1500.0, pixels.centerYPx, 1e-9)
        assertEquals("直径按画布宽度归一", 200.0, pixels.diameterPx, 1e-9)
    }

    @Test
    fun `hit testing follows the circular shape`() {
        val circle = AvatarGeometry.AvatarCircle(centerX = 0.5, centerY = 0.5, diameter = 0.2, rotationDeg = 0.0)
        assertTrue(AvatarGeometry.contains(circle, 0.5, 0.5, 1000, 2000))
        assertTrue("圆心右侧半径内应命中", AvatarGeometry.contains(circle, 0.59, 0.5, 1000, 2000))
        assertFalse("方形外角不应命中（圆形贴纸的点击区域必须真的是圆）", AvatarGeometry.contains(circle, 0.64, 0.64, 1000, 2000))
    }

    @Test
    fun `faces are ordered top to bottom then left to right`() {
        val topRight = face(centerX = 0.8, centerY = 0.2)
        val topLeft = face(centerX = 0.2, centerY = 0.21)
        val bottom = face(centerX = 0.5, centerY = 0.8)
        assertEquals(listOf(topLeft, topRight, bottom), AvatarGeometry.orderFaces(listOf(topRight, bottom, topLeft)))
    }
}
