package app.avatarpin.render

import app.avatarpin.model.AvatarPinProject
import app.avatarpin.model.StickerStyle
import app.avatarpin.render.AvatarGeometry.AvatarCircle
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 头像圆合成器（纯 Kotlin + IntArray，不依赖 Android 图形栈，因此可在 JVM 单测里逐像素验证）。
 *
 * 为什么自己写采样而不是直接用 Canvas.drawBitmap：导出时必须能精确控制"只改圆内像素"，
 * 且要与 Web 端 `web/src/render.mjs` 的合成规则逐像素一致（同一份工程文件，三端出同一张图）。
 * 规则：
 * * 只有圆（含描边环，可旋转）覆盖的像素会被改写，圆外一个字节都不动（非破坏性）；
 * * 圆内按"内容反向旋转"的正方形区域采样头像图，居中裁剪成圆形；
 * * 描边为纯色环，宽度以画布宽度为基准。
 */
object AvatarCompositor {

    /** 简单 RGBA 像素图（行优先，`data[(y*width + x)*4 + c]`，0…255）。 */
    class RgbaImage(val width: Int, val height: Int, val data: IntArray) {
        init {
            require(data.size == width * height * 4) { "data size ${data.size} != ${width * height * 4}" }
        }

        fun copy(): RgbaImage = RgbaImage(width, height, data.copyOf())
    }

    /** 合成计数：返回实际被改写的像素数（便于测试断言"非破坏性"）。 */
    fun compositeAvatar(
        target: RgbaImage,
        circle: AvatarCircle,
        avatar: RgbaImage?,
        style: StickerStyle? = null,
    ): Int {
        val w = target.width
        val h = target.height
        val cx = circle.centerX * w
        val cy = circle.centerY * h
        val radius = circle.diameter * w / 2.0
        val borderWidthPx = max(0.0, (style?.borderWidth ?: 0.0) * w)
        val outer = radius + borderWidthPx
        val angle = -Math.toRadians(circle.rotationDeg)
        val cosA = cos(angle)
        val sinA = sin(angle)
        val border = parseHex(style?.borderColor ?: "#FFFFFF")
        val avatarSize = avatar?.let { min(it.width, it.height) } ?: 0
        val avatarOffsetX = avatar?.let { (it.width - avatarSize) / 2 } ?: 0
        val avatarOffsetY = avatar?.let { (it.height - avatarSize) / 2 } ?: 0

        var touched = 0
        val x0 = max(0, Math.floor(cx - outer).toInt())
        val x1 = min(w - 1, Math.ceil(cx + outer).toInt())
        val y0 = max(0, Math.floor(cy - outer).toInt())
        val y1 = min(h - 1, Math.ceil(cy + outer).toInt())
        for (y in y0..y1) {
            for (x in x0..x1) {
                val dx = x + 0.5 - cx
                val dy = y + 0.5 - cy
                val dist = hypot(dx, dy)
                if (dist > outer + 0.5) continue
                val i = (y * w + x) * 4

                // 旋转到"贴纸自身坐标系"判断是否在描边环内
                val horiz = dx * cosA - dy * sinA
                val vert = dx * sinA + dy * cosA
                val horizDist = hypot(horiz, vert)
                if (horizDist > radius + 0.5) {
                    // 描边：决定"头像在画面上是否有清晰边界"，因此必须进导出结果
                    val coverage = min(1.0, outer + 0.5 - dist)
                    if (coverage <= 0.0) continue
                    target.data[i] = lerp(target.data[i], border[0], coverage)
                    target.data[i + 1] = lerp(target.data[i + 1], border[1], coverage)
                    target.data[i + 2] = lerp(target.data[i + 2], border[2], coverage)
                    target.data[i + 3] = 255
                    touched++
                    continue
                }
                val u = ((horiz / radius) * 0.5 + 0.5).coerceIn(0.0, 1.0)
                val v = ((vert / radius) * 0.5 + 0.5).coerceIn(0.0, 1.0)
                val sampled = if (avatar != null && avatarSize > 0) {
                    val ax = (avatarOffsetX + u * (avatarSize - 1)).toInt()
                    val ay = (avatarOffsetY + v * (avatarSize - 1)).toInt()
                    val ai = (ay * avatar.width + ax) * 4
                    intArrayOf(avatar.data[ai], avatar.data[ai + 1], avatar.data[ai + 2], avatar.data[ai + 3])
                } else {
                    intArrayOf(200, 200, 200, 255) // 占位灰：预览用，导出时不允许走这里
                }
                val alpha = (sampled[3] / 255.0) * min(1.0, radius + 0.5 - horizDist)
                if (alpha <= 0.0) continue
                target.data[i] = lerp(target.data[i], sampled[0], alpha)
                target.data[i + 1] = lerp(target.data[i + 1], sampled[1], alpha)
                target.data[i + 2] = lerp(target.data[i + 2], sampled[2], alpha)
                target.data[i + 3] = max(target.data[i + 3], sampled[3])
                touched++
            }
        }
        return touched
    }

    /** 贴纸层级：槽位按 displayOrder、手工贴纸按 zIndex，统一从小到大绘制。 */
    data class Layer(val circle: AvatarCircle, val avatarRef: String, val style: StickerStyle?, val zIndex: Int)

    fun layersOf(project: AvatarPinProject): List<Layer> {
        val layers = ArrayList<Layer>()
        for (person in project.people) {
            if (!AvatarGeometry.draws(person)) continue // 未分配的脸绝不覆盖
            val avatarRef = person.avatarRef ?: continue
            layers += Layer(
                circle = AvatarGeometry.avatarForPerson(person),
                avatarRef = avatarRef,
                style = person.style,
                zIndex = -1_000_000 + person.displayOrder,
            )
        }
        for (sticker in project.stickers) {
            layers += Layer(
                circle = AvatarCircle(
                    centerX = sticker.centerX,
                    centerY = sticker.centerY,
                    diameter = sticker.diameterByCanvasWidth,
                    rotationDeg = sticker.rotationDeg,
                ),
                avatarRef = sticker.avatarRef,
                style = sticker.style,
                zIndex = sticker.zIndex,
            )
        }
        return InteractionGeometry.sortedByZ(layers) { it.zIndex }
    }

    /**
     * 渲染整帧：**复制**源图再合成（绝不原地修改源图）。
     *
     * @param avatars avatarRef → 头像图；缺失时按"不可用"处理（导出前置检查应拦截）
     */
    fun renderFrame(
        source: RgbaImage,
        project: AvatarPinProject,
        avatars: Map<String, RgbaImage>,
    ): RgbaImage {
        val out = source.copy()
        for (layer in layersOf(project)) {
            compositeAvatar(out, layer.circle, avatars[layer.avatarRef], layer.style)
        }
        return out
    }

    /** 缺失头像图的引用（导出前必须为空，否则会出现灰色占位圆写进成品）。 */
    fun missingAvatarRefs(project: AvatarPinProject, avatars: Map<String, RgbaImage>): List<String> =
        layersOf(project).map { it.avatarRef }.filter { it !in avatars }.distinct()

    fun parseHex(hex: String?): IntArray {
        val cleaned = (hex ?: "#FFFFFF").trim().trimStart('#')
        val normalized = when (cleaned.length) {
            6 -> cleaned
            3 -> cleaned.map { "$it$it" }.joinToString("")
            8 -> cleaned.substring(0, 6)
            else -> "FFFFFF"
        }
        val value = normalized.toIntOrNull(16) ?: 0xFFFFFF
        return intArrayOf((value shr 16) and 0xFF, (value shr 8) and 0xFF, value and 0xFF)
    }

    private fun lerp(from: Int, to: Int, alpha: Double): Int = Math.round(from + (to - from) * alpha).toInt().coerceIn(0, 255)
}
