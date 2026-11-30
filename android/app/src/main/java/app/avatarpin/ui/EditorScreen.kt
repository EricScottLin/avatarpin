package app.avatarpin.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.avatarpin.model.AvatarPinProject
import app.avatarpin.model.PersonSlot
import app.avatarpin.model.SlotStatus
import app.avatarpin.render.AvatarCompositor
import app.avatarpin.render.AvatarGeometry
import app.avatarpin.render.InteractionGeometry

/**
 * 编辑器主界面。
 *
 * 布局（与设计稿/Web 演示一致）：
 * ```
 * ┌─────────────── 顶部工具条：返回 / 撤销 / 导出 ───────────────┐
 * │                     照片 + 贴纸预览                          │
 * │                  （点选 / 拖动 / 双指缩放旋转）               │
 * ├──────────────────────────────────────────────────────────────┤
 * │ 人物列表（横向卡片）：第 1 个人 · 已贴 / 待选 / 待复核         │
 * │ 头像栏：从人脸裁 / 从相册选 / 生成占位                        │
 * └──────────────────────────────────────────────────────────────┘
 * ```
 *
 * 隐私提示与降级警告都直接显示在界面上（不藏进二级菜单）：
 * 用户必须能看到"原图含位置信息""跟踪不可靠""导出发生了降级"。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(
    state: EditorUiState,
    vm: EditorViewModel,
    onPickPhoto: () -> Unit,
    onPickAvatar: () -> Unit,
) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopBar(state = state, vm = vm, onPickPhoto = onPickPhoto)
            Box(modifier = Modifier.weight(1f)) {
                when (state.stage) {
                    EditorUiState.Stage.Empty -> EmptyState(
                        onPickPhoto = onPickPhoto,
                        canRestore = state.canRestore,
                        onRestore = vm::restoreLastSession,
                    )
                    EditorUiState.Stage.Loading -> LoadingOverlay(state.progress ?: "处理中…")
                    else -> Stage(state = state, vm = vm)
                }
            }
            if (state.stage == EditorUiState.Stage.Editing || state.stage == EditorUiState.Stage.Exporting) {
                BottomPanel(state = state, vm = vm, onPickAvatar = onPickAvatar)
            }
        }
        state.toast?.let { message ->
            ToastBar(message = message, onDismiss = vm::dismissToast)
        }
        state.error?.let { message ->
            AlertDialog(
                onDismissRequest = vm::dismissError,
                title = { Text("打不开这张图片") },
                text = { Text(message) },
                confirmButton = { TextButton(onClick = vm::dismissError) { Text("知道了") } },
            )
        }
        if (state.stage == EditorUiState.Stage.Exporting) {
            AlertDialog(
                onDismissRequest = {},
                title = { Text("正在导出") },
                text = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        Text(state.progress ?: "正在生成…")
                    }
                },
                confirmButton = {},
            )
        }
    }
}

@Composable
private fun TopBar(state: EditorUiState, vm: EditorViewModel, onPickPhoto: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "头像贴",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 8.dp),
        )
        Spacer(Modifier.weight(1f))
        IconButton(onClick = onPickPhoto, modifier = Modifier.testTag("pick-photo")) {
            Icon(Icons.Filled.Image, contentDescription = "换一张照片")
        }
        IconButton(
            onClick = vm::undo,
            enabled = state.canUndo,
            modifier = Modifier.testTag("undo"),
        ) {
            Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "撤销")
        }
        ExportButton(state = state, vm = vm)
    }
}

@Composable
private fun ExportButton(state: EditorUiState, vm: EditorViewModel) {
    var expanded by remember { mutableStateOf(false) }
    val project = state.project
    val ready = project != null && app.avatarpin.editor.EditorCore.hasAnythingToDraw(project)
    Box {
        Button(
            onClick = { expanded = true },
            enabled = ready && state.stage == EditorUiState.Stage.Editing,
            modifier = Modifier.padding(end = 4.dp).testTag("export"),
        ) { Text("导出") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text("导出照片（JPG）") },
                onClick = {
                    expanded = false
                    vm.export(asMotion = false)
                },
            )
            if (vm.motionAvailable()) {
                DropdownMenuItem(
                    text = { Text("导出动态照片（保留声音）") },
                    onClick = {
                        expanded = false
                        vm.export(asMotion = true)
                    },
                )
            }
        }
    }
}

@Composable
private fun EmptyState(
    onPickPhoto: () -> Unit,
    canRestore: Boolean,
    onRestore: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(Icons.Filled.Face, contentDescription = null, modifier = Modifier.size(64.dp))
        Spacer(Modifier.height(16.dp))
        Text("选一张照片，给每个人贴个圆头像", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            "完全离线处理：照片不会上传，也不会修改原图。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = onPickPhoto, modifier = Modifier.testTag("pick-photo-empty")) {
            Icon(Icons.Filled.Add, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("选照片")
        }
        if (canRestore) {
            Spacer(Modifier.height(12.dp))
            // 只有确实存在完整存档时才出现：点了才发现"没有存档"是最差的交互
            OutlinedButton(onClick = onRestore, modifier = Modifier.testTag("restore-session")) {
                Icon(Icons.Filled.Refresh, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("继续上次编辑")
            }
        }
    }
}

@Composable
private fun LoadingOverlay(message: String) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator()
        Spacer(Modifier.height(16.dp))
        Text(message)
    }
}

/** 画布：照片 + 贴纸预览 + 手势。 */
@Composable
private fun Stage(state: EditorUiState, vm: EditorViewModel) {
    val project = state.project ?: return
    val sourceWidth = project.canvas.width
    val sourceHeight = project.canvas.height
    val aspect = (sourceWidth.toFloat() / sourceHeight.toFloat()).coerceIn(0.3f, 3f)

    val frameProject: AvatarPinProject? = if (project.source.isMotionPhoto && state.playing) {
        vm.frameProjectAt(state.playheadMs)
    } else {
        project
    }
    val selectedCircle = remember(state.selectedPersonId, state.project, state.playheadMs) {
        project.people.firstOrNull { it.id == state.selectedPersonId }?.let { AvatarGeometry.avatarForPerson(it) }
    }
    // 手势起点：每次手势开始时的圆形，拖动/缩放/旋转都相对它计算（避免累积误差）
    var gestureStart by remember { mutableStateOf<AvatarGeometry.AvatarCircle?>(null) }
    val selectionColor = MaterialTheme.colorScheme.primary
    val backgroundBitmap = remember(state.background) {
        state.background?.let { img ->
            android.graphics.Bitmap.createBitmap(img.width, img.height, android.graphics.Bitmap.Config.ARGB_8888).also {
                it.setPixels(img.data, 0, img.width, 0, 0, img.width, img.height)
            }.asImageBitmap()
        }
    }

    // Box 居中并让画布保持照片宽高比（不用 BoxWithConstraints：这里确实不需要测量结果）
    Box(
        modifier = Modifier.fillMaxSize().padding(8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(aspect)
                .clip(RoundedCornerShape(12.dp))
                .background(Color.Black)
                .pointerInput(state.selectedPersonId, state.project) {
                    val width = size.width.toDouble()
                    val height = size.height.toDouble()
                    detectTransformGestures { centroid, pan, zoom, rotation ->
                        if (state.selectedPersonId == null) {
                            // 没有选中人时：点一下命中哪个贴纸就选哪个人
                            val hit = InteractionGeometry.hitTest(
                                frameProject?.stickers.orEmpty(),
                                centroid.x.toDouble(),
                                centroid.y.toDouble(),
                                width.toInt(),
                                height.toInt(),
                            )
                            if (hit != null) vm.select(hit.pinnedToPersonId)
                            return@detectTransformGestures
                        }
                        val start = gestureStart ?: selectedCircle.also { gestureStart = it }
                        if (start == null) return@detectTransformGestures
                        when {
                            pan != Offset.Zero -> vm.dragSelected(start, pan.x / width, pan.y / height)
                            zoom != 1f -> vm.pinchSelected(start, zoom.toDouble())
                            rotation != 0f -> vm.rotateSelected(start, rotation.toDouble())
                        }
                    }
                }
                .testTag("stage"),
        ) {
            val width = size.width
            val height = size.height
            // 底图
            if (backgroundBitmap != null) {
                drawImage(
                    image = backgroundBitmap,
                    dstSize = androidx.compose.ui.unit.IntSize(width.toInt(), height.toInt()),
                )
            }
            // 贴纸（按 zIndex 从下往上）
            frameProject?.stickers?.sortedBy { it.zIndex }?.forEach { sticker ->
                val avatar = state.avatars[sticker.avatarRef] ?: return@forEach
                val image = avatar.asComposeBitmap()
                val cx = sticker.centerX.toFloat() * width
                val cy = sticker.centerY.toFloat() * height
                val d = sticker.diameterByCanvasWidth.toFloat() * width
                rotate(sticker.rotationDeg.toFloat(), pivot = Offset(cx, cy)) {
                    drawImage(
                        image = image,
                        dstOffset = androidx.compose.ui.unit.IntOffset((cx - d / 2).toInt(), (cy - d / 2).toInt()),
                        dstSize = androidx.compose.ui.unit.IntSize(d.toInt(), d.toInt()),
                    )
                }
            }
            // 选中指示环
            selectedCircle?.let { circle ->
                val cx = circle.centerX.toFloat() * width
                val cy = circle.centerY.toFloat() * height
                drawCircle(
                    color = selectionColor,
                    radius = circle.diameter.toFloat() * width / 2,
                    center = Offset(cx, cy),
                    style = Stroke(width = 3f),
                )
            }
        }
        // 换了一个人：重置手势起点，避免拿上一个人的圆形做增量
        LaunchedEffect(state.selectedPersonId) { gestureStart = null }
    }
}

@Composable
private fun BottomPanel(state: EditorUiState, vm: EditorViewModel, onPickAvatar: () -> Unit) {
    val project = state.project ?: return
    Column(modifier = Modifier.fillMaxWidth().padding(8.dp)) {
        state.warnings.forEach { warning ->
            WarningRow(text = warning)
        }
        if (project.source.isMotionPhoto) {
            MotionBar(state = state, vm = vm)
        }
        PeopleRow(state = state, vm = vm)
        if (state.selectedPersonId != null) {
            AvatarRow(state = state, vm = vm, onPickAvatar = onPickAvatar)
        } else {
            Text(
                "点一下照片里的人物，或从下面选一个人来贴头像",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                modifier = Modifier.padding(8.dp),
            )
        }
        state.exports.firstOrNull()?.let { record ->
            Text(
                record.note,
                style = MaterialTheme.typography.bodySmall,
                color = if (record.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun WarningRow(text: String) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        colors = androidx.compose.material3.CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.15f),
        ),
    ) {
        Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(8.dp))
    }
}

@Composable
private fun MotionBar(state: EditorUiState, vm: EditorViewModel) {
    val duration = state.project?.source?.durationMs ?: return
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        IconButton(onClick = vm::togglePlayback, modifier = Modifier.testTag("play")) {
            Icon(if (state.playing) Icons.Filled.Close else Icons.Filled.PlayArrow, contentDescription = "预览动态")
        }
        Slider(
            value = state.playheadMs.toFloat(),
            onValueChange = { vm.seek(it.toLong()) },
            valueRange = 0f..duration.toFloat().coerceAtLeast(1f),
            modifier = Modifier.weight(1f).testTag("playhead"),
        )
        Text(
            "${state.playheadMs / 1000.0}s / ${duration / 1000.0}s",
            style = MaterialTheme.typography.labelSmall,
        )
    }
    if (state.playing) {
        // 帧驱动：播放时按真实时间推进（30fps 足够预览）
        LaunchedEffect(state.playing) {
            var last = withFrameMillis { it }
            while (state.playing) {
                withFrameMillis { now ->
                    vm.advancePlayhead((now - last).coerceAtLeast(0))
                    last = now
                }
            }
        }
    }
}

@Composable
private fun PeopleRow(state: EditorUiState, vm: EditorViewModel) {
    val project = state.project ?: return
    LazyRow(
        modifier = Modifier.fillMaxWidth().testTag("people"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 4.dp, vertical = 6.dp),
    ) {
        items(project.people, key = { it.id }) { person ->
            PersonCard(
                person = person,
                selected = person.id == state.selectedPersonId,
                avatar = person.avatarRef?.let { state.avatars[it] },
                onClick = { vm.select(if (person.id == state.selectedPersonId) null else person.id) },
            )
        }
    }
}

@Composable
private fun PersonCard(
    person: PersonSlot,
    selected: Boolean,
    avatar: AvatarCompositor.RgbaImage?,
    onClick: () -> Unit,
) {
    val borderColor = when {
        selected -> MaterialTheme.colorScheme.primary
        person.status == SlotStatus.NEEDS_REVIEW -> MaterialTheme.colorScheme.error
        else -> Color.Transparent
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(76.dp)
            .clip(RoundedCornerShape(12.dp))
            .border(2.dp, borderColor, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(6.dp)
            .testTag("person-${person.displayOrder}"),
    ) {
        Box(
            modifier = Modifier.size(52.dp).clip(CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (avatar != null) {
                Image(avatar.asComposeBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            } else {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)))
                Icon(Icons.Filled.Face, contentDescription = null, modifier = Modifier.size(28.dp))
            }
        }
        Spacer(Modifier.height(4.dp))
        Text("第 ${person.displayOrder + 1} 个人", style = MaterialTheme.typography.labelSmall)
        Text(
            statusLabel(person),
            style = MaterialTheme.typography.labelSmall,
            color = if (person.status == SlotStatus.NEEDS_REVIEW) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
        )
    }
}

private fun statusLabel(person: PersonSlot): String = when (person.status) {
    SlotStatus.READY -> "已贴"
    SlotStatus.UNASSIGNED -> "待选头像"
    SlotStatus.NEEDS_REVIEW -> "待复核"
    SlotStatus.TRACKING_UNCERTAIN -> "跟踪不稳"
}

@Composable
private fun AvatarRow(state: EditorUiState, vm: EditorViewModel, onPickAvatar: () -> Unit) {
    val person = state.project?.people?.firstOrNull { it.id == state.selectedPersonId } ?: return
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            AssistChip(onClick = { vm.useFaceAsAvatar(person.displayOrder) }, label = { Text("用这张脸") })
            Spacer(Modifier.width(6.dp))
            AssistChip(onClick = onPickAvatar, label = { Text("从相册选") })
            Spacer(Modifier.width(6.dp))
            AssistChip(onClick = vm::usePlaceholderAvatar, label = { Text("占位") })
            if (person.placement.manual != null) {
                Spacer(Modifier.width(6.dp))
                AssistChip(
                    onClick = vm::resetPlacement,
                    label = { Text("恢复自动位置") },
                    leadingIcon = { Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp)) },
                )
            }
            if (person.track?.uncertainRangesMs?.isNotEmpty() == true) {
                IconButton(onClick = vm::confirmTrack) {
                    Icon(Icons.Filled.Check, contentDescription = "确认跟踪")
                }
            }
        }
        if (state.avatarOrder.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.avatarOrder.distinct(), key = { it }) { ref ->
                    val avatar = state.avatars[ref] ?: return@items
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .border(
                                width = if (person.avatarRef == ref) 2.dp else 1.dp,
                                color = if (person.avatarRef == ref) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.3f),
                                shape = CircleShape,
                            )
                            .clickable { vm.assignAvatarToSelection(ref) },
                    ) {
                        Image(avatar.asComposeBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    }
                }
            }
        }
        if (person.avatarRef != null) {
            TextButton(onClick = vm::unassignSelection) {
                Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("取消这个人的头像")
            }
        }
    }
}

@Composable
private fun ToastBar(message: String, onDismiss: () -> Unit) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Card(
            modifier = Modifier.padding(24.dp).clickable(onClick = onDismiss).testTag("toast"),
            colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Text(message, modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp), style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** RGBA 图像 → Compose Bitmap（预览用；导出走原生 `Bitmap` 通道）。 */
private fun AvatarCompositor.RgbaImage.asComposeBitmap(): androidx.compose.ui.graphics.ImageBitmap {
    val bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
    bitmap.setPixels(data, 0, width, 0, 0, width, height)
    return bitmap.asImageBitmap()
}
