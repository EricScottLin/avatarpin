import Foundation

/// 撤销 / 重做栈。
///
/// 只保存 `AvatarPinProject` 的**不可变快照**：每个快照本身就是完整的工程数据，
/// 因此撤销不需要反向操作（不需要为每个操作写一个 undo 实现），也就不会出现
/// "撤销了 A 却没有撤销 A 引起的副作用"。代价是内存（每份工程几 KB 到几十 KB），
/// 所以设了上限 `limit`，超出时丢最旧的一份。
///
/// 与 Android `EditorViewModel` 的 `undoStack/redoStack` 行为一致：
/// * 新操作会清空 redo 栈（标准编辑器语义）；
/// * 快照与当前值相同则不记录（避免"点了没变化也算一步"，用户会以为撤销坏了）。
struct UndoStack {
    private(set) var undoSnapshots: [AvatarPinProject] = []
    private(set) var redoSnapshots: [AvatarPinProject] = []
    let limit: Int
    /// 当前值是否已经保存。连续手势只在**开始**时保存一次。
    private(set) var isCurrentSaved = false

    init(limit: Int = 40) {
        self.limit = max(1, limit)
    }

    var canUndo: Bool { !undoSnapshots.isEmpty }
    var canRedo: Bool { !redoSnapshots.isEmpty }
    var depth: Int { undoSnapshots.count }

    /// 记录一个"即将被替换"的状态（操作前调用）。
    mutating func record(_ current: AvatarPinProject) {
        guard undoSnapshots.last != current else { return }
        undoSnapshots.append(current)
        if undoSnapshots.count > limit { undoSnapshots.removeFirst(undoSnapshots.count - limit) }
        redoSnapshots.removeAll()
        isCurrentSaved = true
    }

    /// 撤销：返回上一份快照，当前值进入 redo 栈。
    mutating func undo(current: AvatarPinProject) -> AvatarPinProject? {
        guard let previous = undoSnapshots.popLast() else { return nil }
        redoSnapshots.append(current)
        isCurrentSaved = false
        return previous
    }

    /// 重做。
    mutating func redo(current: AvatarPinProject) -> AvatarPinProject? {
        guard let next = redoSnapshots.popLast() else { return nil }
        undoSnapshots.append(current)
        if undoSnapshots.count > limit { undoSnapshots.removeFirst(undoSnapshots.count - limit) }
        isCurrentSaved = false
        return next
    }

    /// 清空（换一张照片时调用：不同照片之间撤销没有任何意义）。
    mutating func reset() {
        undoSnapshots.removeAll()
        redoSnapshots.removeAll()
        isCurrentSaved = false
    }
}
