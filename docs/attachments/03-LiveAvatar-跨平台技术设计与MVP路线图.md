# 头像贴：跨平台技术设计与 MVP 路线图

日期：2026-11-21  
目标：在照片或动态照片的静态封面和每个视频画面上，以固定画面坐标叠加一个或多个圆形头像，并另存为新的照片资产。

## 结论

不要把“全平台”理解为一个文件能在所有厂商相册中原生识别。应把它拆成两项可验证的能力：

1. **读取**：识别来源格式，解出封面、视频、音频、封面对应的时间点和必要元数据。
2. **输出**：对每个明确受测的目标格式重新封装，并在目标设备的原生相册中验证“显示、长按播放、声音、再次编辑”。

首版采用**原生双端 UI + 分层的共享格式核心**：Android 用 Kotlin/Jetpack Compose 与 MediaCodec/MediaMuxer；iOS 用 SwiftUI、PhotoKit 与 Core Image/AVFoundation。格式探测、XMP/EXIF/ISOBMFF 解析和贴图工程描述在 Rust 中逐步共享；视频渲染和相册写入保留原生实现。这样不会因跨端 UI 框架而削弱两套相册和媒体 API 的能力。

贴头像会改变视频像素，视频画面必然需要重编码；因此“字节级无损”不可能适用于编辑后的视觉轨。MVP 的质量目标是：原始音频优先流拷贝、时长与帧率不变、封面与播放画面贴图一致、方向正确、必要的配对/定位元数据正确。不能满足这些条件时，导出必须明确失败或降级，不能静默产出普通视频。

## 已审阅的 iOS MVP

审阅对象：`LiveAvatar-iOS-MVP.zip`（7 个 Swift 文件，非完整 Xcode 工程）。

### 可保留的部分

* `AvatarSticker` 已用归一化中心点和相对宽度保存布局，适合作为跨平台工程格式的雏形。
* `PHLivePhotoEditingContext.frameProcessor` 会同时处理 Live Photo 的视频帧与静态内容，固定头像叠加的技术方向正确。
* 先用 `PHAssetCreationRequest` 复制 `.photo` 与 `.pairedVideo`，再编辑副本，能够保证原资产不被覆盖；这符合“另存为新的实况照片”。
* 圆形头像预生成一次、逐帧只做缩放和合成，基本的性能方向正确。

### 必须先修复/验证的项目

| 优先级 | 发现 | 影响 | 处理方式 |
| --- | --- | --- | --- |
| P0 | 写出照片时固定命名为 `source.heic`，即使源资源实际是 JPEG。 | 资源类型可被错误推断，导入新资产可能失败或丢失兼容性。 | 使用 `PHAssetResource.originalFilename` 的真实扩展名；为创建资源设置正确的内容类型/原始文件名。 |
| P0 | 当前画布预览从 `requestImage` 取得的可能是“当前编辑版”，导出却复制 `.photo` / `.pairedVideo` 原始资源。 | 预览和导出像素可能不一致。 | 明确“编辑原始版”或“编辑当前渲染版”的产品规则；后者优先使用全尺寸当前资源或统一通过内容编辑输入渲染。 |
| P0 | 未在真机验证“复制资源 → 新 Live Photo → 再次编辑”链路。 | 代码能编译不等于 Photos 会识别为 Live Photo。 | 建立 iPhone 真机冒烟测试：新资源是否为 `.photoLive`、长按是否播放、音频是否存在、封面是否带头像、能否再次编辑。 |
| P1 | 导出失败会留下已创建的中间副本；没有进度、取消和清理。 | 相册会出现残留文件，长视频体验差。 | 为副本记录 local identifier；失败/取消后删除它；在渲染与保存之间报告状态。 |
| P1 | 拖动公式只在头像初始位于画面中心时稳定；也没有双指缩放。 | 放到其他位置后再次拖动会跳动。 | 保存一次手势起点和贴图中心，按 `translation` 更新；用 `MagnifyGesture` 修改直径。 |
| P1 | 只有静态预览，未处理图片方向、裁切、颜色空间和 HDR。 | 所见与导出可能不同；HDR 源风险最高。 | 先限定 MVP 为 SDR/JPEG 或 HEIC 的实机白名单；统一“已烘焙方向”的渲染坐标，再逐步加入 HDR 保留策略。 |
| P2 | `adjustmentData` 只有固定字符串。 | 无法可靠恢复、重新编辑或迁移编辑状态。 | 保存版本化 JSON（素材基准、贴图 UUID、归一化坐标、直径、描边、头像散列）。 |

## 格式与支持策略

### iPhone Live Photo

结构是照片（JPEG/HEIC）与 MOV 配对，依赖共同的 Content Identifier。iOS 端不要自行重写该封装作为首选路径：从 Photos 资产读取，以 `PHLivePhotoEditingContext` 渲染，创建新的 Photos 资产并在真机验证。PhotoKit 的帧处理器会处理 Live Photo 的视觉帧；导出 API 生成完整质量的编辑结果。 

**MVP 承诺**：在受测 iPhone/iOS 版本上，Photos 相册中的 Live Photo → 带头像的新 Live Photo。  
**不承诺**：Android 端生成的“Apple 格式”在所有 iPhone 上可导入、播放和再编辑；该能力单列为互转实验项。

### Android Motion Photo 1.0（标准优先）

官方规范为单文件：JPEG、HEIC 或 AVIF 主图，视频附在文件中；XMP 的 Camera 元数据描述呈现语义，Container Directory 精确描述各段位置。HEIC/AVIF 的视频使用顶层 `mpvd` box。封面对应的视频时刻由 `Camera:MotionPhotoPresentationTimestampUs` 或规范的回退规则决定。

**MVP 承诺**：JPEG + H.264/AAC MP4 的标准 Motion Photo 1.0，读取、固定头像渲染、输出同为标准 Motion Photo，并在 Pixel/Google Photos 与目标厂商图库做验证。  
**延后**：HEIC/AVIF、Ultra HDR gain map、10-bit/HDR/Dolby Vision。这些应在保留颜色元数据的端到端实验通过后开放。

### 厂商格式（兼容插件，不是首版共同格式）

| 来源 | 已知封装线索 | MVP 策略 |
| --- | --- | --- |
| Xiaomi/Redmi | `MotionPhoto` + `MicroVideo` XMP，另有 EXIF `0x8897`。 | 先做探测与解包；默认导出为 Android 标准格式。只有小米真机回归通过后才开放“小米原生输出”。 |
| vivo/iQOO | JPG + MP4 双文件，或单文件尾部 JSON 关联 ID。 | 先导入双文件和单文件；提供成对文件导出作为兼容兜底，厂商原生回封装后置。 |
| OPPO/OnePlus | Google 布局叠加私有 XMP，`moov` 内有 `lpex` box。 | P2 适配；不可丢弃私有字段后仍宣称原生兼容。 |
| Honor | 附加 UUID box、尾部 LIVE_ID 等厂商数据。 | P2 适配；以实机回归决定发布。 |

上述厂商结构来自第三方开源项目的逆向总结，只能作为研究线索，不是厂商稳定合同。其仓库采用 GPL-3.0-or-later：商业闭源产品不得复制其实现；可独立实现并用自采测试样本验证。

## 架构

```text
SwiftUI / Compose 编辑器
        │  固定位置、圆形头像、实时预览
        ▼
共享 Project JSON（不含媒体字节）
        │
        ├── iOS Adapter：Photos / PhotoKit / Core Image / AVFoundation
        └── Android Adapter：Photo Picker / MediaStore / MediaCodec / MediaMuxer
                         │
                         ▼
             格式核心（Rust，逐步引入）
             Probe → Decode Plan → Metadata Rewriter → Package Validator
```

`Project JSON` 的坐标必须以**已应用方向后的显示画布**归一化：`centerX`、`centerY`、`diameterByCanvasWidth` 都在 0…1。它只保存编辑意图，不保存系统相册 URI、原始路径或厂商私有 ID。每次导出从来源重新建立一个不可变的 `MotionBundle`：

* `cover`: 封面图及其像素方向、色彩空间；
* `video`: 视频轨、音频轨、时长、帧率和封面呈现时间；
* `metadata`: EXIF、XMP、ISO BMFF/QuickTime 所需字段；
* `package`: source family、配对关系和可安全保留的厂商字段。

渲染步骤：预生成圆形 RGBA 贴图 → 用同一归一化变换合成封面和每一视频帧 → 优先复制音频轨 → 重新封装目标格式 → 重建偏移量、长度、Presentation Timestamp 与配对 ID → 用独立解析器重新读取并验证。任何旧的文件偏移量、容器目录长度、资产 UUID 都不能盲目沿用。

## MVP 范围与验收

### 首个可发布 MVP（建议 6–8 周）

* iOS：从系统相册选取 Live Photo、多个固定圆形头像、动态预览、另存为新的 Live Photo。
* Android：选取标准 JPEG Motion Photo，多个固定圆形头像、带声音预览、另存为标准 JPEG Motion Photo。
* Xiaomi / vivo：至少完成真实样本的导入探测和“标准 Motion Photo 或图片+视频配对文件”的安全导出；不把未验证的厂商回封装写入发布承诺。
* 不提供人脸追踪、批处理、跨厂商原生互转、HDR 承诺或静默降级为 MP4/JPG。

每一种“已支持”组合都必须在来源设备和目标设备上通过：

1. 相册显示为动态照片，而非两个独立文件；
2. 静态封面含头像；长按/播放的每帧含同位置头像；
3. 原始音频存在且与视频同步；
4. 时长、画幅、方向、拍摄时间与 GPS（用户允许时）符合预期；
5. 重新打开和再次编辑不损坏；
6. 原始资产和原始文件未改变。

## 实施顺序

### 第 0 周：把 iOS 原型变成可信基线

1. 修复真实扩展名、当前/原始资源一致性、失败清理和拖拽手势。
2. 接入 `PHLivePhotoView` 预览，建立统一的坐标转换测试。
3. 用 3 台 iPhone、JPEG 与 HEIC、带声音与无声音样本跑完整验收。
4. 将每次导出的 input/output 元数据、设备、iOS 版本和结果写入测试报告。

### 第 1–2 周：Android 标准管线

1. 实现 JPEG Marker/XMP/MP4 box 只读探测器，以及标准 Motion Photo 1.0 解包。
2. 实现 `MotionBundle`、Project JSON 和固定头像合成器。
3. 以 MediaCodec 解码/编码画面，以 MediaMuxer 重建轨道；音频满足编码兼容条件时直拷，否则明确提示转码。
4. 以 XMP Container Directory 重建输出，导出后由独立解析器校验偏移量、视频可解码性和封面时刻。

### 第 3–4 周：端侧体验和设备验证

1. 完成 Android Compose 和 iOS SwiftUI 的一致编辑体验。
2. 加入预览、取消、后台任务、磁盘空间预检和崩溃恢复。
3. 建立设备矩阵：至少一台 Pixel、小米、vivo、OPPO/OnePlus、三星及 iPhone。

### 第 5–8 周：厂商适配和质量闸门

1. 先小米，再 vivo；每个适配器分为 `probe`、`unpack`、`package`、`validate` 四个独立模块。
2. 对每个模块建立原始样本、黄金元数据、相册播放和再次编辑的回归测试。
3. 仅当对应厂商/系统版本测试通过后，界面才显示“导出为该厂商动态照片”。否则显示“标准 Motion Photo”或“照片 + 视频”安全选项。

## 风险控制

* 不导入或复制 GPL 项目的代码、资源或测试文件；只参考公开格式线索，保持独立实现记录。
* 首版将 HDR/10-bit/Dolby Vision 标记为“不支持”，直到在目标设备验证颜色映射与元数据处理。
* 不承诺第三方社交软件转发后仍保留动态照片；这取决于分享目标。
* 样本库应得到拍摄者许可；导出日志不得上传头像、照片、GPS 或原始视频。

## 主要资料

* Android Motion Photo 1.0：<https://developer.android.com/media/platform/motion-photo-format>
* Apple `PHLivePhotoEditingContext.frameProcessor`：<https://developer.apple.com/documentation/photos/phlivephotoeditingcontext/frameprocessor>
* Apple `saveLivePhoto`：<https://developer.apple.com/documentation/photos/phlivephotoeditingcontext/savelivephoto(to:options:completionhandler:)>
* Apple `PHAssetCreationRequest`：<https://developer.apple.com/documentation/photos/phassetcreationrequest>
* ZLC 格式研究（GPL-3.0-or-later，仅作研究线索）：<https://github.com/zsz-of/ZLC>
