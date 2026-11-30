# ADR-0007：Android「继续上次编辑」= 私有目录存源文件副本 + 工程 JSON

* 状态：已采纳
* 日期：2026-11-30
* 相关代码：`android/app/src/main/java/app/avatarpin/editor/ProjectStore.kt`、
  `android/app/src/main/java/app/avatarpin/editor/AvatarRepository.kt`、
  issue [#14](https://github.com/EricScottLin/avatarpin/issues/14)

## 背景

工程文件（`AvatarPinProject.json`）只存归一化坐标与 `avatarRef`，**不存像素**——这是契约的硬约束
（`x-forbiddenKeys` 连字段名带 `path` 的都是禁止的）。

Android 端此前把工程只放在内存里：进程被杀/切后台回收后，用户挑的头像和摆放位置全部丢失。
"工程可再编辑"因此无从谈起。

要让"重开继续编辑"成立，除了工程 JSON 与头像素材（`AvatarRepository` 已落盘），还缺**照片本身**。
麻烦在于：

- Photo Picker（`PickVisualMedia`）给的 URI 授权**不跨进程重启**，重启后 `openInputStream` 会失败；
- 用 `ACTION_OPEN_DOCUMENT` + 持久化授权能避免复制，但会改变选图交互（多一次授权、更重的系统 UI），
  而且对"选中即编辑"的产品定位是倒退。

## 决定

在应用私有目录保存一份"上次编辑会话"：

```text
files/session/
  source.bin     # 用户选中文件的原始字节（动态照片 = 整份容器，含内嵌视频）
  project.json   # 严格 JSON（schema v1，写读都走 strict 解析）
  meta.json      # mimeType + savedAt，仅辅助信息
```

- **复制原件字节，而不是只存预览图**：恢复后导出仍是**全分辨率**，不会静默降级成预览尺寸。
  如果只存 1440px 预览，恢复后的导出会悄悄变小，这违反"预览与导出位置/质量一致"的产品红线。
- **64 MB 上限**：超过上限就放弃存档（`SaveResult.SkippedTooLarge`）并在界面提示，
  而不是存个残缺会话或在用户不知情时占掉几百 MB 私有空间。
- **原子写入**：先写 `source.bin` 再写 `project.json`（顺序不能反，否则可能留下"工程指向不存在源"的半成品），
  每个文件都走同目录 `.tmp` + `ATOMIC_MOVE`；任何一步失败就整体 `clear()`。
- **读端严格**：恢复用 `AvatarPinProject.fromJsonString`（未知字段/禁用键一律抛错）。
  存档是自家写的；读到异常内容说明被改过或损坏，宁可当作"没有存档"，也不能把可疑数据带进编辑流程。
- **头像缺失显式提示**：`avatarRef` 解析不到时列出缺了几个并说明"缺失时无法导出"，
  绝不静默用灰色占位圆导出半成品。
- **不自动恢复**：只在空态显示「继续上次编辑」按钮（`canRestore` 由文件存在性探测决定），
  避免冷启动时突然进入一张用户没有预期的照片。

## 代价

- 私有目录多占一份照片体积（典型 3–10 MB，动态照片可能十几 MB）；上限 64 MB。
- 只保留**最近一次**会话（覆盖写）。多工程管理需要 Room/索引，属后续工作。
- 源文件副本属于"用户数据的本地副本"：卸载即删除，不上传、不进导出、不含位置信息
  （工程 JSON 本身禁止位置字段，源文件副本不解析 EXIF GPS，只原样保存字节用于再导出）。

## 隐私影响（必须写清楚）

| 项目 | 结论 |
| --- | --- |
| 存在哪 | 应用私有目录 `files/session/`，其他应用不可读 |
| 什么时候写 | 打开照片成功后、每次分配头像后 |
| 什么时候删 | 用户清除本地数据 / 卸载应用；被下一次会话覆盖 |
| 会不会上传 | 不会。应用没有任何网络能力（APK 不声明 `INTERNET`） |
| 会不会进导出 | 不会。导出只写相册新资源 |
| GPS | 源字节可能仍带原始 EXIF，但我们**不读取**其位置字段；导出路径不写回 GPS |

## 如何验证

- `ProjectStoreTest`（10 项）：往返、覆盖、无 `.tmp` 残留、损坏 JSON、禁用键、缺源文件、
  超限跳过、`clear`、空存档、缺 `meta.json` 仍可恢复；
- `AvatarRepositoryTest`（11 项）：头像侧的内容寻址、原子写入、路径穿越；
- 端到端（需真机/模拟器）：编辑 → 杀进程 → 重开 → 「继续上次编辑」→ 导出，
  确认导出尺寸与原图一致（这是"存原件而不是预览"的关键证据）。
