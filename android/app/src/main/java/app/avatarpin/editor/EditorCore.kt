package app.avatarpin.editor

import app.avatarpin.face.FaceTrackEvaluator
import app.avatarpin.model.AutoPlacement
import app.avatarpin.model.AvatarPinProject
import app.avatarpin.model.Canvas
import app.avatarpin.model.FaceRect
import app.avatarpin.model.KeyframeSource
import app.avatarpin.model.PersonSlot
import app.avatarpin.model.Placement
import app.avatarpin.model.SlotStatus
import app.avatarpin.model.SourceInfo
import app.avatarpin.model.Sticker
import app.avatarpin.model.StickerStyle
import app.avatarpin.render.AvatarGeometry
import app.avatarpin.render.InteractionGeometry
import java.util.UUID

/**
 * 编辑状态机（Android 端）：检测结果 ↔ `AvatarPinProject`，以及所有"改一步"的操作。
 *
 * 设计原则（来自蓝图第 4 节的交互红线）：
 * 1. **未分配的脸绝不覆盖**：`avatarRef == null` 的槽位在导出时被跳过；
 * 2. **人工修改优先**：任何自动重算（重新检测/重新跟踪）都不动 `placement.manual`
 *    与 `userCorrection` 关键帧；
 * 3. **不可靠显式化**：脸太小、置信度低 → `needsReview`，并展示给用户，而不是悄悄贴上去；
 * 4. 所有操作返回新状态（不可变），以便撤销栈保存快照。
 */
object EditorCore {

    /** 需要人工复核的人脸阈值（与 `docs/CONTRACTS.md`、Web 实现一致）。 */
    const val NEEDS_REVIEW_CONFIDENCE = 0.5
    const val NEEDS_REVIEW_FACE_WIDTH = 0.03

    fun newId(): String = UUID.randomUUID().toString()

    // ------------------------------------------------------------ 检测 → 人物

    /** 检测到的人脸 → 按阅读顺序的槽位列表（默认全部未分配）。 */
    fun peopleFromFaces(faces: List<FaceRect>): List<PersonSlot> =
        InteractionGeometry.readingOrder(faces).mapIndexed { index, face -> newSlot(face, index) }

    fun newSlot(face: FaceRect, displayOrder: Int): PersonSlot = PersonSlot(
        id = newId(),
        displayOrder = displayOrder,
        coverFace = face,
        avatarRef = null,
        placement = Placement(auto = AutoPlacement(), manual = null),
        status = if (faceNeedsReview(face)) SlotStatus.NEEDS_REVIEW else SlotStatus.UNASSIGNED,
        track = null,
    )

    fun faceNeedsReview(face: FaceRect): Boolean =
        face.confidence < NEEDS_REVIEW_CONFIDENCE || face.width < NEEDS_REVIEW_FACE_WIDTH

    /**
     * 分配头像。已有人工修正/跟踪结果不会被清空；小脸或低置信度 → needsReview。
     * 若该槽位已有轨迹，状态沿用轨迹评估结果（避免把 trackingUncertain 洗成 ready）。
     */
    fun assignAvatar(person: PersonSlot, avatarRef: String): PersonSlot {
        val currentStatus = person.status
        val status = when {
            faceNeedsReview(person.coverFace) && currentStatus != SlotStatus.TRACKING_UNCERTAIN ->
                SlotStatus.NEEDS_REVIEW
            currentStatus == SlotStatus.TRACKING_UNCERTAIN -> SlotStatus.TRACKING_UNCERTAIN
            else -> SlotStatus.READY
        }
        return person.copy(
            avatarRef = avatarRef,
            status = status,
            style = person.style ?: StickerStyle(),
        )
    }

    fun unassignAvatar(person: PersonSlot): PersonSlot = person.copy(
        avatarRef = null,
        status = SlotStatus.UNASSIGNED,
        style = null,
        // 取消分配意味着"这张脸不贴了"，人工修正随之失效
        placement = person.placement.copy(manual = null),
    )

    /** 记录一次人工修正（拖动/缩放/旋转结束时的提交）。 */
    fun applyManual(person: PersonSlot, circle: AvatarGeometry.AvatarCircle, auto: AutoPlacement = person.placement.auto): PersonSlot {
        val locked = auto.lockedDiameter
        return person.copy(
            placement = Placement(
                auto = auto,
                manual = app.avatarpin.model.ManualPlacement(
                    scale = if (locked != null) auto.scale else 1.0,
                    offsetX = circle.centerX - person.coverFace.centerX,
                    offsetY = circle.centerY - person.coverFace.centerY,
                    rotationDeg = circle.rotationDeg,
                ),
            ),
        )
    }

    /** 撤销人工修正（回到自动定位）。 */
    fun clearManual(person: PersonSlot): PersonSlot = person.copy(placement = person.placement.copy(manual = null))

    /**
     * 重新检测后合并：保留已有的人脸身份与头像分配。
     *
     * 匹配规则：同一下标（阅读顺序位置）视为同一人，但**人脸位置差异过大时不复用**
     * ——宁可让用户重新分配，也不能把张三的头像贴到李四脸上。
     */
    fun mergeDetection(existing: List<PersonSlot>, faces: List<FaceRect>): List<PersonSlot> {
        val ordered = InteractionGeometry.readingOrder(faces)
        return ordered.mapIndexed { index, face ->
            val previous = existing.firstOrNull { it.displayOrder == index }
            when {
                previous == null -> newSlot(face, index)
                previous.track != null && previous.avatarRef != null -> previous.copy(
                    displayOrder = index,
                    // 有人脸轨迹时以轨迹为准更新封面脸（轨迹已锁定身份）
                    coverFace = previous.coverFace.copy(
                        centerX = face.centerX,
                        centerY = face.centerY,
                        width = face.width,
                        height = face.height,
                        confidence = face.confidence,
                    ),
                )
                isProbablySamePerson(previous.coverFace, face) -> previous.copy(
                    displayOrder = index,
                    coverFace = previous.coverFace.copy(
                        centerX = face.centerX,
                        centerY = face.centerY,
                        width = face.width,
                        height = face.height,
                        confidence = face.confidence,
                    ),
                    status = when {
                        previous.avatarRef == null -> SlotStatus.UNASSIGNED
                        previous.status == SlotStatus.TRACKING_UNCERTAIN -> previous.status
                        faceNeedsReview(face) -> SlotStatus.NEEDS_REVIEW
                        else -> SlotStatus.READY
                    },
                )
                else -> newSlot(face, index).let { slot ->
                    // 身份不确认：保留原槽位的头像引用但状态置为待复核，由用户决定
                    if (previous.avatarRef != null) {
                        slot.copy(
                            id = previous.id,
                            avatarRef = previous.avatarRef,
                            status = SlotStatus.NEEDS_REVIEW,
                            style = previous.style,
                        )
                    } else {
                        slot
                    }
                }
            }
        }
    }

    private fun isProbablySamePerson(a: FaceRect, b: FaceRect): Boolean {
        val averageSize = (a.width + b.width) / 2
        if (averageSize <= 0.0) return false
        val dx = a.centerX - b.centerX
        val dy = a.centerY - b.centerY
        val distance = kotlin.math.hypot(dx, dy)
        val sizeChange = kotlin.math.abs(a.width - b.width) / averageSize
        return distance <= averageSize * 2.0 && sizeChange <= 0.5
    }

    // ------------------------------------------------------------ 槽位 → 贴纸

    /**
     * 由槽位生成导出用贴纸列表（导出与预览共用）。
     *
     * zIndex 规则：大脸在下、小脸在上（小脸更可能被挡，需要贴在最上面），
     * 同一 zIndex 内的叠加顺序稳定。
     */
    fun stickersFromPeople(people: List<PersonSlot>): List<Sticker> {
        // 先按"面积从大到小"定序，再把 zIndex 递增分配：先画的在下面，最后画的小脸在最上面。
        // （zIndex 必须是递增的，不能倒挂 —— 否则大脸会盖住小脸，小脸彻底看不见）
        val sorted = people.sortedByDescending { it.coverFace.width * it.coverFace.height }
        return sorted.mapIndexedNotNull { index, person ->
            InteractionGeometry.stickerFor(person, zIndex = index)
        }
    }

    /** 未分配/走丢的人脸数量（用于"还有 N 张脸没贴"的提示）。 */
    fun unassignedCount(project: AvatarPinProject): Int =
        project.people.count { it.status == SlotStatus.UNASSIGNED || it.avatarRef == null }

    /** 是否有任何素材会被写出去（全未分配时导出按钮必须禁用并说明原因）。 */
    fun hasAnythingToDraw(project: AvatarPinProject): Boolean =
        project.people.any { AvatarGeometry.draws(it) } || project.stickers.isNotEmpty()

    // ------------------------------------------------------------ 工程文件

    fun toProject(
        canvas: Canvas,
        source: SourceInfo,
        people: List<PersonSlot>,
        stickers: List<Sticker> = emptyList(),
        updatedAt: String? = null,
    ): AvatarPinProject = AvatarPinProject(
        canvas = canvas,
        source = source,
        people = people.sortedBy { it.displayOrder }.mapIndexed { index, person -> person.copy(displayOrder = index) },
        stickers = stickers,
        updatedAt = updatedAt,
    )

    /** 动态照片来源信息（导入探测结果 → 工程文件字段）。 */
    fun motionSource(
        family: String,
        durationMs: Long?,
        coverTimestampMs: Long?,
        hasAudio: Boolean,
        kind: SourceInfo.SourceKind = SourceInfo.SourceKind.LIVE_PHOTO,
    ): SourceInfo = SourceInfo(
        kind = kind,
        isMotionPhoto = true,
        formatFamily = family,
        durationMs = durationMs,
        coverTimestampMs = coverTimestampMs,
        hasAudio = hasAudio,
    )

    /**
     * 取 [timeMs] 时刻的工程快照：动态照片播放/导出某帧时，把每个人物槽位的
     * `placement.manual == null` 的人脸位置替换成该时刻轨迹插值结果。
     *
     * 规则（与 `docs/CONTRACTS.md` 的 faceTrack 语义一致）：
     * - 没有轨迹的槽位保持原位（静态照片行为）；
     * - 用户手动拖过（`manual != null`）的槽位**不跟随**轨迹，永远停在用户放的位置；
     * - 轨迹在该时刻不可靠 → 状态改为 `trackingUncertain`，UI 需显式提醒而不是假装准确。
     */
    fun atTimestamp(project: AvatarPinProject, timeMs: Long): AvatarPinProject {
        val people = project.people.map { person ->
            if (person.placement.manual != null) return@map person
            val track = person.track ?: return@map person
            val rect = FaceTrackEvaluator.rectAt(track, timeMs) ?: return@map person
            val uncertain = FaceTrackEvaluator.isUncertain(track, timeMs)
            val status = when {
                person.avatarRef == null -> SlotStatus.UNASSIGNED
                uncertain -> SlotStatus.TRACKING_UNCERTAIN
                else -> SlotStatus.READY
            }
            person.copy(coverFace = rect, status = status)
        }
        return project.copy(people = people)
    }

    fun confirmTrack(person: PersonSlot): PersonSlot {
        val track = person.track ?: return person
        return person.copy(
            track = track.copy(
                source = KeyframeSource.USER_CORRECTION,
                keyframes = track.keyframes.map { it.copy(source = KeyframeSource.USER_CORRECTION) },
                uncertainRangesMs = emptyList(),
            ),
            status = if (person.avatarRef == null) SlotStatus.UNASSIGNED else SlotStatus.READY,
        )
    }
}
