package app.avatarpin.face

import app.avatarpin.model.FaceRect
import app.avatarpin.model.FaceTrack
import app.avatarpin.model.Interpolation
import app.avatarpin.model.Keyframe
import app.avatarpin.model.KeyframeSource
import app.avatarpin.model.SlotStatus
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 动态照片的人脸轨迹：采样、关联（不跨人）、插值与关键帧修正。
 *
 * 产品红线（来自蓝图第 4 节）：
 * 1. **绝不串脸**：新检测框只能关联到“上一帧同一张脸”，代价超过阈值就新开一条轨迹，
 *    而不是硬塞给最近的人。串脸比漏检更糟 —— 用户会把别人的头像贴到这张脸上。
 * 2. **用户修正优先**：任何自动重算（重新检测、重新采样）都不得覆盖
 *    `source = userCorrection` 的关键帧。
 * 3. **不可靠要显式化**：轨迹中断、跳变过大、脸太小，必须写入 `uncertainRangesMs`
 *    并把槽位标成 `trackingUncertain`，让用户知道“这一段可能不准”。
 */
object FaceTrackBuilder {

    /** 单帧检测结果（归一化坐标，已应用方向）。 */
    data class Detection(val timestampMs: Long, val rect: FaceRect)

    /**
     * 关联阈值：代价函数 `dist(center)/faceSize + |Δsize|/size`。
     *
     * 取值权衡：太大 → 两人靠近时串脸（把别人的头像贴到这张脸上，最严重的错误）；
     * 太小 → 同一人被切成多段轨迹（用户看到"同一个人出现两次"，可恢复）。
     * 因此取偏保守的值，并配合 `MAX_JUMP_RATIO` 的硬上限。
     */
    const val ASSOCIATION_COST_LIMIT = 1.6

    /** 相邻两帧中心位移超过该值（相对脸宽）直接判定断裂，不受代价阈值影响。 */
    const val MAX_ASSOCIATION_JUMP_RATIO = 2.5

    /** 中断超过该时长即判定轨迹断裂（毫秒）。手机常见 30fps 采样，400ms ≈ 12 帧。 */
    const val GAP_TOLERANCE_MS = 400L

    /** 断裂后多久之内重新出现的人脸，视为"同一人被重新捕获"（毫秒）。 */
    const val MAX_REACQUIRE_MS = 2_000L

    /**
     * 重新捕获的代价阈值（比 [ASSOCIATION_COST_LIMIT] 宽）：
     * 代价 = 位移/脸尺寸 + 面积变化，2.8 约等于"人快速移动了 2.5 个脸宽"。
     * 再宽就有把别人认错的风险，宁可让轨迹断开（用户可修正）。
     */
    const val REACQUIRE_COST_LIMIT = 2.8

    /** 两次采样中心位移超过该值（相对脸宽）视为跳变。 */
    const val MAX_JUMP_RATIO = 1.5

    /** 小于该宽度（占画面宽度）的脸不自动跟踪，标 needsReview。 */
    const val MIN_TRACKABLE_FACE_WIDTH = 0.03

    /**
     * 把逐帧检测流组装为轨迹。
     *
     * @param frames 以时间为序的逐帧结果（每帧可能检测到 0..n 张脸）
     * @param interp 插值方式；`held` 用于“脸出画时冻结贴纸”的场景
     */
    fun build(
        frames: List<List<Detection>>,
        interp: Interpolation = Interpolation.LINEAR,
        anchorTimestampMs: Long = frames.firstOrNull()?.firstOrNull()?.timestampMs ?: 0,
    ): List<FaceTrack> {
        val open = ArrayList<MutableTrack>()
        val done = ArrayList<MutableTrack>()
        var serial = 0L

        for (frame in frames) {
            val frameTime = frame.firstOrNull()?.timestampMs
                ?: continue
            // 贪心关联：先处理代价最小的配对，避免“先到先得”抢占
            val pairs = ArrayList<Triple<MutableTrack, Detection, Double>>()
            for (track in open) {
                val last = track.last() ?: continue
                for (det in frame) {
                    val cost = associationCost(last, det.rect)
                    val jump = hypot(det.rect.centerX - last.centerX, det.rect.centerY - last.centerY) /
                        max(1e-6, last.width)
                    if (cost <= ASSOCIATION_COST_LIMIT && jump <= MAX_ASSOCIATION_JUMP_RATIO) {
                        pairs += Triple(track, det, cost)
                    }
                }
            }
            pairs.sortBy { it.third }
            val matched = LinkedHashMap<MutableTrack, Detection>()
            val usedDets = HashSet<Detection>()
            for ((track, det, _) in pairs) {
                if (matched.containsKey(track) || det in usedDets) continue
                matched[track] = det
                usedDets += det
            }
            for ((track, det) in matched) {
                track.add(det)
            }
            // 未匹配上的轨迹：**先不丢弃**。本帧漏检（侧脸、遮挡、单帧抖动）非常常见，
            // 立刻切段会把同一个人拆成两条轨迹（用户看到两张"同一人"的卡片，还会重复贴头像）。
            // 这里只做"超时收尾"：隔了超过容差仍未匹配上才算断档，并把断档起点记为不可靠时段的开始。
            // 收尾时机用断档起点而不是当前帧时间，否则会把整段有效画面也标成不可靠。
            for (track in ArrayList(open)) {
                if (matched.containsKey(track)) continue
                val last = track.last() ?: continue
                // >= 而不是 >：采样时间戳常有毫秒级抖动，正好等于容差时也必须收尾
                if (frameTime - last.timestampMs >= GAP_TOLERANCE_MS) {
                    track.markUncertain(last.timestampMs + GAP_TOLERANCE_MS + 1)
                    done += track
                    open.remove(track)
                }
            }
            // 新出现的脸：开新轨迹（小到不适合自动跟踪的也要建，但标 needsReview 由调用方决定）。
            // 注意：同一段"本来是同一个人的视频"里，上一帧已有关闭的轨迹、本帧又出现人脸，
            // 说明中间出现了断档（快速位移/MaxJump 断开）。这属于"同一个人被切成两段"，
            // 而不是画面里凭空多出一个人 —— 因此接续到最近关闭的轨迹上，并由 add() 标出不可靠时段，
            // 避免 UI 里同一张脸出现两个人像卡片。
            val continueable = done.filter { it.keyframes.last().timestampMs in (frameTime - MAX_REACQUIRE_MS) until frameTime }
                .sortedByDescending { it.keyframes.last().timestampMs }
            for (det in frame) {
                if (det in usedDets) continue
                val reusable = continueable.firstOrNull { candidate ->
                    // 重新捕获放宽一倍：人在这段时间里位移可以更大（代价约等于"位移 3 倍脸宽"）
                    candidate !in open && associationCost(candidate.keyframes.last(), det.rect) <= REACQUIRE_COST_LIMIT
                }
                if (reusable != null) {
                    // 接续：add() 会因间隔过大而把这一段标成不可靠（这正是我们要的诚实标注）
                    reusable.add(Detection(frameTime, det.rect))
                    done.remove(reusable)
                    open += reusable
                    continue
                }
                val track = MutableTrack(serial++)
                track.add(Detection(frameTime, det.rect))
                open += track
            }
        }
        done += open

        return done
            .filter { it.keyframes.isNotEmpty() }
            .sortedWith(
                compareByDescending<MutableTrack> { it.keyframes.maxOf { kf -> kf.width } }
                    .thenBy { it.keyframes.first().timestampMs }
                    .thenBy { it.serial },
            )
            .map { it.toFaceTrack(interp, anchorTimestampMs) }
    }

    /** 关联代价：中心距离 / 脸尺寸 + 尺寸变化率。 */
    fun associationCost(a: Keyframe, b: FaceRect): Double {
        val faceSize = max(1e-6, (a.width + a.height + b.width + b.height) / 4.0)
        val dist = hypot(a.centerX - b.centerX, a.centerY - b.centerY)
        val sizeDelta = abs((a.width * a.height) - (b.width * b.height)) / max(1e-9, a.width * a.height)
        return dist / faceSize + sizeDelta
    }

    private class MutableTrack(val serial: Long = 0) {
        val keyframes = ArrayList<Keyframe>()
        val uncertain = ArrayList<LongRange>()

        fun last(): Keyframe? = keyframes.lastOrNull()

        fun add(det: Detection) {
            val prev = keyframes.lastOrNull()
            if (prev != null) {
                // 断档：同一轨迹两帧之间隔太久，这段时间没有观测，必须显式标"不可靠"
                // （只能在真正的同一轨迹内判断；跨轨迹的"再现"是另一个人/另一次出现）
                val gap = det.timestampMs - prev.timestampMs
                if (gap > GAP_TOLERANCE_MS) {
                    markUncertain(prev.timestampMs + GAP_TOLERANCE_MS + 1)
                }
                val jump = hypot(det.rect.centerX - prev.centerX, det.rect.centerY - prev.centerY) /
                    max(1e-6, prev.width)
                if (jump > MAX_JUMP_RATIO) markUncertain(prev.timestampMs)
            }
            keyframes += Keyframe.of(det.timestampMs, det.rect, KeyframeSource.AUTOMATIC)
        }

        /**
         * 记录"从 startMs 起没有可靠观测"。
         *
         * 注意是**左闭右开**语义的起点区间：如果之后真的出现了断档，[toFaceTrack] 会把它
         * 延伸成 `startMs until 下一关键帧`；没有断档就退化为单点区间（老测试与兼容逻辑依赖这一点）。
         */
        fun markUncertain(startMs: Long) {
            val lastRange = uncertain.lastOrNull()
            if (lastRange != null && startMs <= lastRange.start + GAP_TOLERANCE_MS) {
                uncertain[uncertain.size - 1] = lastRange.start..max(lastRange.endInclusive, startMs)
            } else {
                uncertain += startMs..startMs
            }
        }

        fun toFaceTrack(interp: Interpolation, anchor: Long): FaceTrack {
            // 起点区间 → 真正的不可靠时段：延伸到下一个关键帧之前（那一段确实没有观测）
            val sorted = keyframes.sortedBy { it.timestampMs }
            val ranges = ArrayList<LongRange>()
            for (marker in uncertain) {
                val next = sorted.firstOrNull { it.timestampMs > marker.start }
                ranges += if (next == null) {
                    marker.start..marker.start
                } else {
                    marker.start..max(marker.start, next.timestampMs - 1)
                }
            }
            return FaceTrack(
                interpolation = interp,
                source = KeyframeSource.AUTOMATIC,
                anchorTimestampMs = anchor,
                keyframes = keyframes,
                uncertainRangesMs = mergeRanges(ranges),
            )
        }
    }
}

/** 合并重叠/相邻的不可靠区间（按起点排序）。 */
internal fun mergeRanges(ranges: List<LongRange>): List<LongRange> =
    ranges.filter { it.first <= it.last }
        .sortedBy { it.first }
        .fold(ArrayList<LongRange>()) { acc, range ->
            val prev = acc.lastOrNull()
            if (prev != null && range.first <= prev.last + 1) {
                acc[acc.size - 1] = prev.first..max(prev.last, range.last)
            } else {
                acc += range
            }
            acc
        }

/**
 * 轨迹查询与修正。
 *
 * 插值规则（与 iOS `FaceTrack.swift`、Web `web/src/geometry.mjs` 保持一致，两端单测锁定）：
 * * 区间外：返回最近端点的值（不外推）。
 * * `linear`：中心线性插值；宽高线性插值。
 * * `held`：取左侧关键帧（冻结），用于“脸出画/遮挡”时不乱跑。
 * * 存在 `userCorrection` 关键帧时，该时刻**精确**返回修正值。
 */
object FaceTrackEvaluator {

    fun rectAt(track: FaceTrack, timeMs: Long): FaceRect? {
        // 同一时间戳既有关键帧又有修正时，修正优先（用户最后的话算数）
        val frames = track.keyframes
            .sortedWith(compareBy<Keyframe> { it.timestampMs }.thenBy { if (it.source == KeyframeSource.USER_CORRECTION) 1 else 0 })
        if (frames.isEmpty()) return null
        val first = frames.first()
        if (timeMs <= first.timestampMs) return first.toRect()
        val last = frames.last()
        if (timeMs >= last.timestampMs) return last.toRect()

        var left = first
        var right = last
        for (i in 0 until frames.size - 1) {
            if (frames[i].timestampMs <= timeMs && timeMs <= frames[i + 1].timestampMs) {
                left = frames[i]
                right = frames[i + 1]
                break
            }
        }
        // 关键帧时刻必须精确返回该帧（修正值不能被插值"洗掉"）
        if (timeMs == right.timestampMs) return right.toRect()
        if (timeMs == left.timestampMs) return left.toRect()
        if (right.timestampMs == left.timestampMs) return left.toRect()
        if (track.interpolation == Interpolation.HELD) return left.toRect()
        val t = (timeMs - left.timestampMs).toDouble() / (right.timestampMs - left.timestampMs)
        return FaceRect(
            centerX = lerp(left.centerX, right.centerX, t),
            centerY = lerp(left.centerY, right.centerY, t),
            width = lerp(left.width, right.width, t),
            height = lerp(left.height, right.height, t),
            rotationDeg = lerp(left.rotationDeg, right.rotationDeg, t),
            // 取较低置信度：插值出来的值不该比两端更有把握
            confidence = min(left.confidence, right.confidence),
        )
    }

    /** 该时刻轨迹是否处于“不可靠”区间。 */
    fun isUncertain(track: FaceTrack, timeMs: Long): Boolean =
        track.uncertainRangesMs.any { timeMs in it.first..it.last }

    /**
     * 写入用户修正关键帧。自动关键帧保持不动；同时间戳的自动关键帧被替换。
     * 这是唯一可以覆盖轨迹的入口（重新检测不经过这里）。
     */
    fun withCorrection(track: FaceTrack, timeMs: Long, rect: FaceRect): FaceTrack {
        val corrected = Keyframe.of(timeMs, rect, KeyframeSource.USER_CORRECTION)
        val frames = track.keyframes
            .filterNot { it.timestampMs == timeMs }
            .toMutableList()
        frames += corrected
        val sorted = frames.sortedBy { it.timestampMs }
        // 用户修正之后，之前标记的“不可靠区间”若被覆盖则收窄
        val ranges = track.uncertainRangesMs.mapNotNull { range ->
            when {
                timeMs < range.first || timeMs > range.last -> range
                range.first == range.last -> null
                else -> range
            }
        }
        return track.copy(
            keyframes = sorted,
            source = KeyframeSource.USER_CORRECTION,
            uncertainRangesMs = ranges,
        )
    }

    /**
     * 撤回某时刻的用户修正（恢复为自动值）。
     *
     * 关键点：删除修正帧会留下时间空洞（轨迹会"停在"上一关键帧，直到下一帧）。因此这里先用
     * **未修正的关键帧**插值算出该时刻的自动值，再以 `automatic` 关键帧补回，时间轴保持连续。
     */
    fun withoutCorrection(track: FaceTrack, timeMs: Long): FaceTrack {
        val hasCorrection = track.keyframes.any {
            it.timestampMs == timeMs && it.source == KeyframeSource.USER_CORRECTION
        }
        if (!hasCorrection) return track
        val automaticOnly = track.copy(
            keyframes = track.keyframes.filter { it.timestampMs != timeMs || it.source != KeyframeSource.USER_CORRECTION },
        )
        val interpolated = rectAt(automaticOnly, timeMs)
        val kept = automaticOnly.keyframes.toMutableList()
        if (interpolated != null) {
            kept += Keyframe.of(timeMs, interpolated, KeyframeSource.AUTOMATIC)
        }
        if (kept.isEmpty()) return track.copy(keyframes = emptyList(), source = KeyframeSource.AUTOMATIC)
        val sorted = kept.sortedBy { it.timestampMs }
        // 修正被撤回后，原先因修正而收窄的"不可靠区间"不能凭空恢复 —— 这里保守地不恢复任何区间。
        return track.copy(
            keyframes = sorted,
            source = if (sorted.any { it.source == KeyframeSource.USER_CORRECTION }) {
                KeyframeSource.USER_CORRECTION
            } else {
                KeyframeSource.AUTOMATIC
            },
        )
    }

    /** 需要提示用户的时段（轨迹断裂、跳变、脸过小）。 */
    fun uncertaintyRanges(
        track: FaceTrack,
        minFaceWidth: Double = FaceTrackBuilder.MIN_TRACKABLE_FACE_WIDTH,
        durationMs: Long = Long.MAX_VALUE,
    ): List<LongRange> {
        val ranges = ArrayList(track.uncertainRangesMs)
        val sorted = track.keyframes.sortedBy { it.timestampMs }
        for (i in 1 until sorted.size) {
            val gap = sorted[i].timestampMs - sorted[i - 1].timestampMs
            if (gap > FaceTrackBuilder.GAP_TOLERANCE_MS) {
                ranges += (sorted[i - 1].timestampMs + 1)..(sorted[i].timestampMs - 1)
            }
        }
        for (kf in sorted) {
            if (kf.width < minFaceWidth) ranges += kf.timestampMs..kf.timestampMs
        }
        return ranges
            .filter { it.first <= it.last && it.first <= durationMs }
            .sortedBy { it.first }
            .fold(ArrayList<LongRange>()) { acc, r ->
                val prev = acc.lastOrNull()
                if (prev != null && r.first <= prev.last + 1) {
                    acc[acc.size - 1] = prev.first..max(prev.last, r.last)
                } else {
                    acc += r
                }
                acc
            }
    }

    /** 根据轨迹质量给出槽位状态。 */
    fun statusFor(track: FaceTrack, durationMs: Long, hasAvatar: Boolean): SlotStatus {
        if (!hasAvatar) return SlotStatus.UNASSIGNED
        val sorted = track.keyframes.sortedBy { it.timestampMs }
        val largestFace = sorted.maxOf { it.width }
        if (largestFace < FaceTrackBuilder.MIN_TRACKABLE_FACE_WIDTH) return SlotStatus.NEEDS_REVIEW
        if (sorted.any { it.confidence < 0.5 }) return SlotStatus.NEEDS_REVIEW
        if (uncertaintyRanges(track, durationMs = durationMs).sumOf { it.last - it.first + 1 } >
            durationMs / 4
        ) {
            return SlotStatus.TRACKING_UNCERTAIN
        }
        return SlotStatus.READY
    }

    private fun lerp(a: Double, b: Double, t: Double): Double = a + (b - a) * t
}
