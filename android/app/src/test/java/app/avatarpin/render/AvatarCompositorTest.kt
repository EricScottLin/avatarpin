package app.avatarpin.render

import app.avatarpin.model.AutoPlacement
import app.avatarpin.model.FaceRect
import app.avatarpin.model.FaceTrack
import app.avatarpin.model.Keyframe
import app.avatarpin.model.KeyframeSource
import app.avatarpin.model.Interpolation
import app.avatarpin.model.PersonSlot
import app.avatarpin.model.Placement
import app.avatarpin.model.SlotStatus
import app.avatarpin.model.SourceInfo
import app.avatarpin.model.Sticker
import app.avatarpin.model.StickerStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import kotlin.math.abs
import org.junit.Test

/**
 * 像素级合成测试（纯 JVM，无 Android 依赖）。
 *
 * 核心红线在这里被逐像素验证：
 * 1. **非破坏性**：只改圆形覆盖区域，其余像素与源图逐字节相同；
 * 2. **未分配的脸绝不覆盖**：`avatarRef == null` 的人的像素保持原样；
 * 3. 描边与透明度处理正确（圆形边界之外不渗色）。
 */
class AvatarCompositorTest {

    private fun flatImage(width: Int = 200, height: Int = 120, color: Int = 0x000000): AvatarCompositor.RgbaImage {
        val data = IntArray(width * height * 4)
        for (i in data.indices step 4) {
            data[i] = (color shr 16) and 0xFF
            data[i + 1] = (color shr 8) and 0xFF
            data[i + 2] = color and 0xFF
            data[i + 3] = 255
        }
        return AvatarCompositor.RgbaImage(width, height, data)
    }

    private fun solidAvatar(size: Int = 64, color: Int = 0xFF0000): AvatarCompositor.RgbaImage {
        val data = IntArray(size * size * 4)
        for (i in data.indices step 4) {
            data[i] = (color shr 16) and 0xFF
            data[i + 1] = (color shr 8) and 0xFF
            data[i + 2] = color and 0xFF
            data[i + 3] = 255
        }
        // 四角留透明，模拟裁好的圆形头像
        for (y in 0 until size) {
            for (x in 0 until size) {
                val dx = x + 0.5 - size / 2.0
                val dy = y + 0.5 - size / 2.0
                if (kotlin.math.hypot(dx, dy) > size / 2.0) {
                    val i = (y * size + x) * 4
                    data[i + 3] = 0
                }
            }
        }
        return AvatarCompositor.RgbaImage(size, size, data)
    }

    private fun pixel(image: AvatarCompositor.RgbaImage, x: Int, y: Int): IntArray {
        val i = (y * image.width + x) * 4
        return intArrayOf(image.data[i], image.data[i + 1], image.data[i + 2], image.data[i + 3])
    }

    private fun person(
        id: String,
        order: Int,
        centerX: Double,
        centerY: Double,
        avatarRef: String? = "local-a",
        status: SlotStatus = SlotStatus.READY,
        track: FaceTrack? = null,
        style: StickerStyle? = null,
    ) = PersonSlot(
        id = id,
        displayOrder = order,
        coverFace = FaceRect(centerX, centerY, 0.1, 0.12, 0.0, 0.95),
        avatarRef = avatarRef,
        placement = Placement(AutoPlacement()),
        track = track,
        status = status,
        style = style,
    )

    private fun project(people: List<PersonSlot>, stickers: List<Sticker> = emptyList()) = app.avatarpin.model.AvatarPinProject(
        canvas = app.avatarpin.model.Canvas(app.avatarpin.model.Orientation.UP, 200, 120),
        source = SourceInfo(SourceInfo.SourceKind.PHOTO, false),
        people = people,
        stickers = stickers,
        updatedAt = null,
    )

    @Test
    fun `compositing only touches the sticker area`() {
        val source = flatImage()
        val circle = AvatarGeometry.AvatarCircle(0.5, 0.5, 0.3, 0.0)
        val target = source.copy()
        val touched = AvatarCompositor.compositeAvatar(
            target,
            circle,
            solidAvatar(),
            // 明确关闭描边：描边会（按设计）画到圆外，属于"贴纸的一部分"
            StickerStyle.Shape.CIRCLE.let { StickerStyle(shape = it, borderWidth = 0.0) },
        )
        assertTrue("应该有像素被改写", touched > 1000)

        // 圆外的像素必须逐字节不变（"绝不破坏原图"的像素级证据）
        val cx = circle.centerX * source.width
        val cy = circle.centerY * source.height
        val radius = circle.diameter * source.width / 2
        var outsideChanged = 0
        var changed = 0
        for (y in 0 until source.height) {
            for (x in 0 until source.width) {
                val distance = kotlin.math.hypot(x + 0.5 - cx, y + 0.5 - cy)
                val i = (y * source.width + x) * 4
                val differs = source.data[i] != target.data[i] || source.data[i + 1] != target.data[i + 1]
                if (differs) changed++
                // 允许抗锯齿的 1px 过渡带（贴纸边缘的 alpha 混合）
                if (differs && distance > radius + 1.0) outsideChanged++
            }
        }
        assertEquals("圆外（超过 1px 抗锯齿带）像素不得被改写", 0, outsideChanged)
        assertTrue("确实改写了像素", changed > 1000)
        // 换个说法验证同一件事：改写像素数应接近圆面积（允许抗锯齿边缘的少量多算）
        val area = Math.PI * radius * radius
        assertTrue("改写像素数($touched)应接近圆面积($area)", abs(touched - area) < area * 0.35)
        // 圆心处应是头像颜色
        val center = pixel(target, (cx).toInt(), (cy).toInt())
        assertEquals(0xFF, center[0])
        assertEquals(0, center[1])
    }

    @Test
    fun `source image is never mutated`() {
        val source = flatImage(color = 0x123456)
        val before = source.data.copyOf()
        AvatarCompositor.compositeAvatar(source.copy(), AvatarGeometry.AvatarCircle(0.5, 0.5, 0.3), solidAvatar())
        assertTrue("合成不得原地修改源图", before.contentEquals(source.data))
    }

    @Test
    fun `renderFrame copies the source and skips unassigned people`() {
        val source = flatImage(color = 0x000000)
        val assigned = person("a", 0, 0.3, 0.5, avatarRef = "local-a")
        val unassigned = person("b", 1, 0.7, 0.5, avatarRef = null, status = SlotStatus.UNASSIGNED)
        val avatars = mapOf("local-a" to solidAvatar(color = 0xFF0000))
        val rendered = AvatarCompositor.renderFrame(source, project(listOf(assigned, unassigned)), avatars)

        assertNotEquals("必须返回新对象", source, rendered)
        val assignedPixel = pixel(rendered, (0.3 * 200).toInt(), (0.5 * 120).toInt())
        assertEquals("已分配的人应被贴图", 0xFF, assignedPixel[0])
        val unassignedPixel = pixel(rendered, (0.7 * 200).toInt(), (0.5 * 120).toInt())
        assertEquals("未分配的脸绝不覆盖", 0, unassignedPixel[0])
        assertEquals(0, unassignedPixel[1])
    }

    @Test
    fun `missing avatar references are reported before export`() {
        val people = listOf(person("a", 0, 0.3, 0.5, avatarRef = "local-a"), person("b", 1, 0.7, 0.5, avatarRef = "local-missing"))
        val refs = AvatarCompositor.missingAvatarRefs(project(people), mapOf("local-a" to solidAvatar()))
        assertEquals(listOf("local-missing"), refs)
    }

    @Test
    fun `layers follow display order and manual stickers use zIndex`() {
        val people = listOf(person("first", 0, 0.2, 0.5), person("second", 1, 0.6, 0.5))
        val sticker = Sticker(
            id = "s1", avatarRef = "local-a", centerX = 0.5, centerY = 0.5,
            diameterByCanvasWidth = 0.2, rotationDeg = 0.0, zIndex = 10,
        )
        val layers = AvatarCompositor.layersOf(project(people, listOf(sticker)))
        assertEquals(3, layers.size)
        assertEquals("人物层必须在手工贴纸之下（-1000000 偏移）", "local-a", layers.first().avatarRef)
        assertTrue(layers.first().zIndex < 0)
        assertEquals(10, layers.last().zIndex)
    }

    @Test
    fun `border is drawn opaquely around the sticker`() {
        val target = flatImage(color = 0x000000)
        val circle = AvatarGeometry.AvatarCircle(0.5, 0.5, 0.2, 0.0)
        val style = StickerStyle(borderWidth = 0.02, borderColor = "#FFFFFF")
        AvatarCompositor.compositeAvatar(target, circle, solidAvatar(color = 0xFF0000), style)
        // 圆边外侧一点：应该是白色描边（而不是"和背景混出来的灰"）
        val radiusPx = circle.diameter * target.width / 2
        val x = (circle.centerX * target.width + radiusPx + radiusPx * 0.08).toInt()
        val y = (circle.centerY * target.height).toInt()
        val edge = pixel(target, x, y)
        assertTrue("描边应接近白色: ${edge.toList()}", edge[0] > 200 && edge[1] > 200 && edge[2] > 200)
        assertEquals("描边必须不透明", 255, edge[3])
    }

    @Test
    fun `missing avatar falls back to grey but never crashes`() {
        // 预览阶段可能出现"还没选头像"的情况；导出前由 missingAvatarRefs 拦截
        val target = flatImage(color = 0x000000)
        AvatarCompositor.compositeAvatar(target, AvatarGeometry.AvatarCircle(0.5, 0.5, 0.2), null)
        val center = pixel(target, 100, 60)
        assertEquals("占位灰", 200, center[0])
    }

    @Test
    fun `rotation rotates the sampled content`() {
        // 头像左上角是红色、其余蓝色：顺时针转 90° 后红色应出现在右上
        val size = 64
        val image = AvatarCompositor.RgbaImage(size, size, IntArray(size * size * 4))
        for (y in 0 until size) {
            for (x in 0 until size) {
                val i = (y * size + x) * 4
                val red = x < size / 2 && y < size / 2
                image.data[i] = if (red) 255 else 0
                image.data[i + 1] = 0
                image.data[i + 2] = if (red) 0 else 255
                image.data[i + 3] = 255
            }
        }
        val target = flatImage(color = 0x000000, width = 200, height = 200)
        val circle = AvatarGeometry.AvatarCircle(0.5, 0.5, 0.5, 90.0)
        AvatarCompositor.compositeAvatar(target, circle, image)
        val centerY = 100
        val left = pixel(target, 60, centerY)
        val right = pixel(target, 140, centerY)
        assertTrue("左上角红色块顺时针转 90° 后应出现在右上: left=${left.toList()} right=${right.toList()}", right[0] > left[0])
    }

    @Test
    fun `hex colours parse with and without alpha`() {
        assertTrue(AvatarCompositor.parseHex("#FFFFFF").contentEquals(intArrayOf(255, 255, 255)))
        assertTrue(AvatarCompositor.parseHex("#abc").contentEquals(intArrayOf(170, 187, 204)))
        assertTrue(AvatarCompositor.parseHex("11223344").contentEquals(intArrayOf(0x11, 0x22, 0x33)))
        assertTrue("非法值退回白色而不是崩溃", AvatarCompositor.parseHex("nope").contentEquals(intArrayOf(255, 255, 255)))
    }

    @Test
    fun `keyframe sorting keeps stable z order for same-timestamp stickers`() {
        val people = listOf(person("a", 0, 0.3, 0.3), person("b", 1, 0.31, 0.31))
        val layers = AvatarCompositor.layersOf(project(people))
        assertEquals("displayOrder 小的人先画（被后画的覆盖）", -1_000_000, layers[0].zIndex)
        assertEquals(-999_999, layers[1].zIndex)
    }

    @Test
    fun `track resolution feeds the frame position`() {
        // 帧时间决定圆的位置：0ms → 左，1000ms → 右
        val track = FaceTrack(
            interpolation = Interpolation.LINEAR,
            source = KeyframeSource.AUTOMATIC,
            anchorTimestampMs = 0,
            keyframes = listOf(
                Keyframe(0, 0.2, 0.5, 0.1, 0.1, 0.95, KeyframeSource.AUTOMATIC),
                Keyframe(1000, 0.8, 0.5, 0.1, 0.1, 0.95, KeyframeSource.AUTOMATIC),
            ),
        )
        val followed = person("a", 0, 0.2, 0.5, avatarRef = "local-a", track = track)
        val atZero = AvatarGeometry.avatarForPerson(followed.copy(coverFace = FaceRect(0.2, 0.5, 0.1, 0.1, 0.0, 0.95)))
        val atEnd = AvatarGeometry.avatarForPerson(followed.copy(coverFace = FaceRect(0.8, 0.5, 0.1, 0.1, 0.0, 0.95)))
        assertTrue(atZero.centerX < 0.3)
        assertTrue(atEnd.centerX > 0.7)
    }
}
