# 隐私与数据最小化

AvatarPin 是**离线、本地、无账号**的应用。本文件给出可审计的边界。

## 承诺

| 项目 | 规则 |
| --- | --- |
| 照片 / 视频 / 头像 | 只在设备本地读取、合成、导出；不上传。 |
| 人脸 | 只做**检测与同一媒体内的轨迹关联**；不做身份识别、不猜姓名、不建跨照片人脸库。 |
| 人脸向量 / embedding | 不计算、不保存、不传输。 |
| 相册标识符 / 文件路径 | 不写入工程文件、不写入日志。 |
| GPS / 拍摄地点 | 不读取、不写入工程文件；默认不写入导出。 |
| 账户 / 广告 / 分析 SDK | 不接入。 |
| 远程配置 / 云端推理 | 不接入。 |
| 网络请求 | 应用自身不发起。唯一例外：用户选取的 iCloud 原片未下载到本机时，由 iOS 系统负责下载。 |
| 声明的权限 | Android 最终 APK 只声明 `ACCESS_MEDIA_LOCATION`（读取动态照片内嵌视频位置，纯本地）与 AndroidX 内部的接收器保护权限；`INTERNET` / `ACCESS_NETWORK_STATE` 虽然被 ML Kit 的 AAR 带进来，已用 `tools:node="remove"` 移除，并有单测守着。iOS 只有 `NSPhotoLibraryAddUsageDescription`（+ 选择器本身不需要整库权限）。 |
| 原件 | 永不覆盖、永不设置 `contentEditingOutput`；只新建资产。取消或失败时清理临时文件与半成品资产。 |

## 工程文件（AvatarPinProject.json）允许字段

见 `contracts/avatarpin-project.schema.json`。设计上只允许：

* `schemaVersion`
* `canvas`（已应用方向后的宽高、朝向）
* `source`（媒体种类、是否为动态照片、时长、封面时间等**可公开的结构性信息**）
* `people[]`：`id`、`displayOrder`、`coverFace`（归一化几何）、`placement`（自动缩放/偏移 + 用户修正）、`track`（关键帧时间戳与几何）、`status`
* `stickers[]`：`id`、`avatarRef`（本地头像引用）、归一化几何、`zIndex`、`style`

校验器（`contracts/validate.mjs`）会**拒绝**包含路径、URI、GPS、姓名、向量等字段的工程文件（`additionalProperties: false`），
并在 `forbiddenKeys` 中显式列出禁用键名，作为回归防线。

三端的**读端同样严格**（不只是校验器）：

* 未知字段 → 报错，不静默忽略（`additionalProperties: false` 的语义）；
* `x-forbiddenKeys` 命中的键在**读取时**递归拒绝（Android `AvatarPinProject.rejectForbiddenKeys`、iOS `StrictJSON.assertNoForbiddenKeys`）。

为什么要管读端：工程文件会被分享、备份、跨端打开。如果只有写端过滤，别人构造的一份带 `faceVector` /
`latitude` / `phAssetId` 的工程文件就能让这些数据进入我们的沙盒（甚至随后被我们"顺手"写进导出的文件）。
Android 有单测逐条尝试 7 种泄漏键，全部必须抛错。

## 头像引用

`avatarRef` 只是应用沙盒内的本地不透明 ID（例如 `local-avatar-7f3a`），不对应任何相册标识符或文件路径；
头像原图保存在应用沙盒，随工程删除而删除。

`avatarRef` 的取值受 schema 模式约束（`$defs/localRef.pattern`）：只允许 `local-…`、`uuid:…`、`asset:<数字>`；
`file://`、`ph://`、`content://`、绝对路径一律拒绝。也就是说，即使有人手工改工程文件，也无法通过
`avatarRef` 让它去读取用户沙盒之外的任何文件。

## 各端的落点（可审计）

| 端 | 头像存储 | 导出 | 代码位置 |
| --- | --- | --- | --- |
| Android | 应用私有目录 `files/avatars/<local-ref>.png`（重绘为无元数据 PNG；原子写入；ref 白名单防路径穿越） | MediaStore 新建行（`DCIM/AvatarPin`，`IS_PENDING` 先占位后发布） | `editor/AvatarStore.kt`、`media/MediaStoreWriter.kt` |
| Android「继续上次编辑」 | `files/session/`：`source.bin`（用户选中文件的原始字节副本，≤64 MB）+ `project.json` + `meta.json`；原子写入，读端严格拒绝未知字段/禁用键；只保留最近一次会话 | 同上 | `editor/ProjectStore.kt`、[ADR-0007](decisions/0007-android-session-restore.md) |
| iOS | 应用沙盒 `Application Support/Avatars`，重绘为无元数据 PNG | `PHAssetCreationRequest` 新建资源 | `Editor/AvatarStore.swift`、`Media/PhotoLibraryService.swift` |
| Web 演示 | 只在内存/IndexedDB 内，不上传 | 浏览器下载 PNG | `web/src/` |

Android 的头像仓库（`editor/AvatarRepository.kt`）只接受自己产生的
`local-<16 位小写十六进制>` 引用：含 `/`、`..`、绝对路径的 ref 一律拒绝，
因此即使工程文件被手工改过，也无法借 `avatarRef` 读到沙盒外的文件。

两端都只在**导入时**使用照片的 EXIF 方向信息（用于得到"已应用方向"的画布尺寸），
不读取、不保留 GPS；导出不写回 GPS 字段。

## 会话存档（Android）

为了让「继续上次编辑」在进程被杀后仍可用，Android 会把**用户选中文件的原始字节复制一份**到
`files/session/source.bin`（Photo Picker 的 URI 授权不跨进程重启，只能复制；见
[ADR-0007](decisions/0007-android-session-restore.md)）。要点：

- 存在应用私有目录，其他应用不可读，卸载即删除；
- 只保留**最近一次**会话（覆盖写），超过 64 MB 则放弃存档并在界面提示；
- 不读取其中的 GPS：导出只写回合成后的像素，工程 JSON 本身禁止位置字段；
- 用户可在界面清空本地数据（`ProjectStore.clear()`）。

## 日志与崩溃

* 日志只记录状态与错误码（如 `export_failed:disk_full`），不含文件名、坐标以外的素材信息。
* 不集成第三方崩溃上报；本地调试日志默认关闭。
