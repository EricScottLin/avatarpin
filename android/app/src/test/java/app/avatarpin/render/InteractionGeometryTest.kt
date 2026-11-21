package app.avatarpin.render

import app.avatarpin.model.FaceRect
import app.avatarpin.model.Sticker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 手势交互几何（拖动/捏合/旋转/点击命中/层级/绕开重叠）。
 *
 * 这些规则决定了"手感"：尤其是 [InteractionGeometry.dragTo] 采用"起点 + 位移"而不是
 * "圆心跟手"，否则手指一按下头像就会跳到指尖（原型里的 P1 缺陷）。
 * 与 `web/src/geometry.mjs` 对应函数保持同一公式。
 */
class InteractionGeometryTest {

    private val circle = AvatarGeometry.AvatarCircle(centerX = 0.5, centerY = 0.5, diameter = 0.2, rotationDeg = 0.0)

    private fun face(centerX: Double, centerY: Double, width: Double = 0.15, height: Double = 0.15) =
        FaceRect(centerX, centerY, width, height, 0.0, 0.95)

    private fun sticker(id: String, x: Double, y: Double, diameter: Double = 0.2, z: Int = 0) = Sticker(
        id = id,
        avatarRef = "local-$id",
        centerX = x,
        centerY = y,
        diameterByCanvasWidth = diameter,
        rotationDeg = 0.0,
        zIndex = z,
    )

    @Test
    fun `dragging applies the gesture delta instead of jumping to the finger`() {
        // 手指从 (0.3,0.3) 划到 (0.4,0.35)：头像位移 (+0.1,+0.05)，而不是圆心变成手指位置
        val moved = InteractionGeometry.dragTo(circle, 0.3, 0.3, 0.4, 0.35)
        assertEquals(0.6, moved.centerX, 1e-9)
        assertEquals(0.55, moved.centerY, 1e-9)
        assertEquals("拖动不能改变大小", circle.diameter, moved.diameter, 1e-9)
    }

    @Test
    fun `dragging out of bounds clamps the circle fully inside`() {
        val moved = InteractionGeometry.dragTo(circle, 0.5, 0.5, 0.5 + 5.0, 0.5 - 5.0)
        assertEquals(0.9, moved.centerX, AvatarGeometry.EPSILON)
        assertEquals(0.1, moved.centerY, AvatarGeometry.EPSILON)
    }

    @Test
    fun `pinch respects the diameter limits`() {
        val bigger = InteractionGeometry.pinchTo(circle, 10.0)
        assertEquals(AvatarGeometry.MAX_DIAMETER, bigger.diameter, 1e-9)
        val smaller = InteractionGeometry.pinchTo(circle, 0.01)
        assertEquals(AvatarGeometry.MIN_DIAMETER, smaller.diameter, 1e-9)
        // 缩小后圆心保持不动（0.5 距边缘 0.5，远大于新半径 0.03，无需夹取）
        assertEquals(0.5, smaller.centerX, 1e-9)
        assertEquals(0.5, smaller.centerY, 1e-9)
        // 贴住左边缘的圆再缩小：圆心必须始终 ≥ 新半径，否则圆会有一半在画面外
        val nearLeft = AvatarGeometry.clampCircle(0.05, 0.5, 0.2)
        assertEquals("预置圆应贴住左边缘", 0.1, nearLeft.centerX, AvatarGeometry.EPSILON)
        val edge = InteractionGeometry.pinchTo(nearLeft, 0.5)
        assertEquals(0.1, edge.diameter, 1e-9)
        assertTrue(
            "缩小后圆心必须仍被夹在半径内: cx=${edge.centerX}, r=${edge.diameter / 2}",
            edge.centerX >= edge.diameter / 2 - AvatarGeometry.EPSILON,
        )
        val minimum = InteractionGeometry.pinchTo(nearLeft, 0.01)
        assertEquals(AvatarGeometry.MIN_DIAMETER, minimum.diameter, 1e-9)
        assertTrue(minimum.centerX >= AvatarGeometry.MIN_DIAMETER / 2 - AvatarGeometry.EPSILON)
    }

    @Test
    fun `rotation wraps into a stable range`() {
        // 约定：归一到 (-180, 180]，即 190° → -170°
        assertEquals(-170.0, InteractionGeometry.normalizeDegrees(190.0), 1e-9)
        assertEquals(190.0 - 360.0, InteractionGeometry.normalizeDegrees(-170.0), 1e-9)
        assertEquals(180.0, InteractionGeometry.normalizeDegrees(180.0), 1e-9)
        assertEquals(0.0, InteractionGeometry.normalizeDegrees(360.0), 1e-9)
        val rotated = InteractionGeometry.rotateTo(circle.copy(rotationDeg = 170.0), 30.0)
        assertEquals("170°+30° 应归一为 -160°", -160.0, rotated.rotationDeg, 1e-9)
        assertEquals("旋转不改圆心", circle.centerX, rotated.centerX, 1e-9)
    }

    @Test
    fun `resize keeps the centre and clamps the diameter`() {
        val resized = InteractionGeometry.resizeTo(circle, 0.3)
        assertEquals(0.3, resized.diameter, 1e-9)
        assertEquals(circle.centerX, resized.centerX, 1e-9)
        assertEquals(AvatarGeometry.MAX_DIAMETER, InteractionGeometry.resizeTo(circle, 2.0).diameter, 1e-9)
    }

    @Test
    fun `hit test picks the topmost sticker`() {
        val bottom = sticker("bottom", 0.5, 0.5, z = 1)
        val top = sticker("top", 0.5, 0.5, z = 7)
        val hit = InteractionGeometry.hitTest(listOf(bottom, top), 0.5, 0.5, 1000, 1000)
        assertEquals("重叠时命中层级最高者", "top", hit?.id)
        assertNull(InteractionGeometry.hitTest(listOf(bottom, top), 0.05, 0.05, 1000, 1000))
    }

    @Test
    fun `new stickers go on top`() {
        assertEquals(0, InteractionGeometry.nextTopZ(emptyList()))
        assertEquals(8, InteractionGeometry.nextTopZ(listOf(sticker("a", 0.2, 0.2, z = 7))))
    }

    @Test
    fun `sticker generated from a person tracks that person`() {
        val person = app.avatarpin.model.PersonSlot(
            id = "p1",
            displayOrder = 0,
            coverFace = face(0.4, 0.4),
            avatarRef = "local-x",
            status = app.avatarpin.model.SlotStatus.READY,
        )
        val sticker = InteractionGeometry.stickerFor(person, zIndex = 3)
        assertNotNull(sticker)
        assertEquals("非空贴纸必须指回人物槽位（否则拖动后无法跟随人脸）", "p1", sticker!!.pinnedToPersonId)
        assertEquals(3, sticker.zIndex)
        val unassigned = person.copy(avatarRef = null, status = app.avatarpin.model.SlotStatus.UNASSIGNED)
        assertNull("未分配的人不产生贴纸", InteractionGeometry.stickerFor(unassigned))
    }

    @Test
    fun `reading order groups faces into rows using median height`() {
        val left = face(0.2, 0.30, width = 0.12, height = 0.12)
        val right = face(0.7, 0.33, width = 0.12, height = 0.12)
        val lower = face(0.45, 0.66, width = 0.12, height = 0.12)
        val ordered = InteractionGeometry.readingOrder(listOf(right, lower, left))
        assertEquals(listOf(left, right, lower), ordered)
    }

    @Test
    fun `overlap ratio is symmetric and bounded`() {
        val a = AvatarGeometry.AvatarCircle(0.5, 0.5, 0.2, 0.0)
        val b = AvatarGeometry.AvatarCircle(0.5, 0.5, 0.2, 0.0)
        assertEquals(1.0, InteractionGeometry.overlapRatio(a, b), 1e-9)
        assertEquals(InteractionGeometry.overlapRatio(a, b), InteractionGeometry.overlapRatio(b, a), 1e-9)
        val far = AvatarGeometry.AvatarCircle(0.9, 0.9, 0.2, 0.0)
        assertEquals(0.0, InteractionGeometry.overlapRatio(a, far), 1e-9)
        // 小的圆完全落在大的圆内 → 100% 被覆盖
        val small = AvatarGeometry.AvatarCircle(0.5, 0.5, 0.08, 0.0)
        assertEquals(1.0, InteractionGeometry.overlapRatio(small, a), 1e-9)
    }

    @Test
    fun `nudge apart only moves when the smaller circle is mostly covered`() {
        val large = AvatarGeometry.AvatarCircle(0.5, 0.5, 0.3, 0.0)
        val small = AvatarGeometry.AvatarCircle(0.5, 0.5, 0.08, 0.0)
        val (movedLarge, movedSmall) = InteractionGeometry.nudgeApart(large, small)
        // 诊断：确认输入本身是"几乎完全覆盖"的状态
        assertTrue(
            "输入应为完全同心：overlap=${InteractionGeometry.overlapRatio(small, large)}",
            InteractionGeometry.overlapRatio(small, large) > 0.6,
        )
        assertEquals("大圆不移", large, movedLarge)
        assertTrue("小圆必须被挪开", movedSmall.centerX != small.centerX || movedSmall.centerY != small.centerY)
        assertEquals("小圆大小不变", small.diameter, movedSmall.diameter, 1e-9)
        // 默认 maxShift=0.06 是"挪开一点，不改变构图"：小圆（直径 0.08）被推 0.06 后
        // 圆心距 0.06 < 半径和 0.19，所以重叠比例仍是 1.0 —— 这里只断言"确实动了、方向朝上"
        assertEquals("同心时默认向上错开", small.centerY - 0.06, movedSmall.centerY, 1e-6)
        assertEquals(small.centerX, movedSmall.centerX, 1e-9)
        val (_, budgeted) = InteractionGeometry.nudgeApart(large, small, maxShift = 0.5)
        assertTrue("给足移动预算时应分得更开", budgeted.centerY < movedSmall.centerY)
        assertTrue(
            "给足预算后重叠应显著下降: ${InteractionGeometry.overlapRatio(budgeted, large)}",
            InteractionGeometry.overlapRatio(budgeted, large) < 1.0,
        )

        val far = AvatarGeometry.AvatarCircle(0.95, 0.95, 0.08, 0.0)
        val (a2, b2) = InteractionGeometry.nudgeApart(large, far)
        assertEquals("本来就不重叠的不动", large, a2)
        assertEquals(far, b2)
    }
}
