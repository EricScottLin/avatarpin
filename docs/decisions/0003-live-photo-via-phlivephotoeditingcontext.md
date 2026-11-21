# ADR-0003：iOS Live Photo 走 `PHLivePhotoEditingContext`，不手工拼配对资源

* 状态：已采纳
* 相关：`ios/AvatarPin/Media/`

## 背景

iOS Live Photo 在相册里是**一张照片 + 一段视频**的配对资源，二者通过不可见的 asset identifier 关联。常见做法有两类：

1. 自己生成一张 JPEG + 一段 MOV，然后 `PHAssetCreationRequest` 分别 `addResource(.photo)` 和 `addResource(.pairedVideo)`，希望系统把它们配成 Live Photo；
2. 用 `PHLivePhotoEditingContext`：加载原始 Live Photo 的编辑上下文，用 `frameProcessor` 逐帧处理视频帧、用 `PHContentEditingOutput` 输出新的照片与视频，最后 `PHPhotoLibrary.shared().performChanges { request.addResource(with: .photo, data: ..., options: ...) }`（iOS 17+ 的 `saveLivePhoto(to:options:)`）。

路径 1 在 iOS 上非常不可靠：配对需要正确的 `adjustmentRenderType` 与 metadata，且系统会拒绝"看起来像 Live Photo 但缺少配对元数据"的组合，常见结果是相册里出现一张静止照片。

## 决定

使用路径 2。关键约束写进代码：

- 只在**源是 Live Photo** 时才提供"导出 Live Photo"；源是普通照片时只提供静态导出（UI 层不显示无法工作的选项）。
- `frameProcessor` 里只做"在时间 t 画哪些贴纸"的纯函数调用，不持有相册对象；贴纸的圆心/直径使用归一化坐标，与 Android/Web 共用同一套几何公式。
- 输出必须以**新的 asset** 形式写回相册（`addResource` 到新的 `PHAssetCreationRequest`），沿用源 asset 的 `creationDate`/`location` 需要明确决定：本项目**不写入位置**（隐私），只保留时间。
- 任何一步失败都要给出具体原因，不允许"看起来成功但相册里是静止图"。

## 代价

- `frameProcessor` 逐帧执行，4K 长视频可能较慢；MVP 用系统给出的渲染尺寸，不做额外放大。
- 需要真机验证（模拟器没有相册配对行为），这是本仓库无设备环境下的已知盲区（见 [ADR-0006](0006-honest-capability-status.md)）。

## 如何验证

mac 上：`xcodebuild test`（模型层与几何层单测）。真机：按 [真机验收清单](../DEVICE_TEST_CHECKLIST.md) 的 iOS 段落执行，并把机型/系统版本/Live Photo 是否可长按播放写入 [iOS 真机报告](../reports/IOS_DEVICE_REPORT.md)。
