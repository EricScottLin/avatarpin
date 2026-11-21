# 头像贴双端开发蓝图

版本：MVP 1.0  
状态：可开工  
产品目标：先提供可靠的照片/动态照片手工贴纸编辑；再通过人脸识别列表让用户逐一分配头像，并把头像自动覆盖到对应人物脸上；另存为新的、在目标系统相册中仍可播放的照片资产。

---

## 1. 已确认的产品需求

| 项目 | MVP 决策 |
| --- | --- |
| 支持平台 | iOS + Android；媒体处理按平台原生实现。 |
| 网络与账户 | 离线优先、无账号、无云端处理；仅当用户选取的 iCloud 原片不在本机时，由系统下载该原片。 |
| 基础交互 | 手工添加任意图片贴纸；支持拖动、缩放、旋转、删除和调整层级。 |
| 核心特色 | 自动识别人脸并生成人物列表；用户为每人选头像；自动定位、覆盖与动态跟踪；可手动修正。 |
| 输入 | iOS Photos 中的 Live Photo；Android 标准 Motion Photo。小米、vivo 先做导入探测和兼容输出。 |
| 输出 | 新建资产/新文件，绝不覆盖原件。iOS 输出为 Photos 中的新 Live Photo；Android 输出为标准 Motion Photo。 |
| 必须保留 | 原视频时长、方向、封面与视频一致的贴图、原音频（能直拷则直拷）、拍摄基础元数据。 |
| 不在 MVP | 身份识别、云端人脸库、批量处理、云同步、模板商店、跨厂商原生格式互转、HDR/10-bit/Dolby Vision 保证。 |

### “支持”的定义

一项格式只有同时满足以下条件，才能在界面上标为“支持”：系统相册识别为动态照片、封面有头像、播放中头像持续覆盖对应人物且不跨人、音频存在、可再次打开/编辑、原文件未变。未验证的厂商格式只能显示“可尝试导入”或“导出为标准动态照片”。

---

## 2. 最终架构与技术栈

### 架构决策

采用**原生双端应用 + 共享工程协议 + 后置 Rust 格式核心**，而不是先做一个 Flutter 应用再迁移。

* 动态照片的核心难题是本机相册、视频编解码和厂商封装；它们必须调用 PhotoKit / AVFoundation 与 MediaCodec / MediaMuxer。
* iOS 和 Android 的 UI 各自很轻，原生界面反而更接近系统相册体验。
* 共享的不是整个 App，而是编辑工程数据、格式探测规则、XMP/EXIF/MP4 元数据逻辑和验收测试样本。

### 技术清单

| 层 | iOS | Android | 共享/约定 |
| --- | --- | --- | --- |
| UI | SwiftUI | Kotlin + Jetpack Compose | 页面状态、文案和交互规格一致。 |
| 相册选择/保存 | PhotosUI、PhotoKit | Android Photo Picker、MediaStore | 不自行扫描用户全盘相册。 |
| 动态照片处理 | `PHLivePhotoEditingContext`、Core Image、AVFoundation | MediaExtractor、MediaCodec、MediaMuxer | 统一输入/输出能力模型。 |
| 图像合成 | Core Image | OpenGL ES/Metal 后续；MVP 可用 MediaCodec Surface + 2D 图层 | 同一归一化坐标、圆形遮罩算法。 |
| 格式封装 | PhotoKit 优先；不手写 Apple 输出 | XMP、JPEG 段、MP4 box 处理 | Rust crate（第二阶段）负责探测和重写。 |
| 人脸/轨迹 | Vision 检测与对象跟踪 | ML Kit Face Detection（本地） | `PersonSlot`、轨迹置信度、手动关键帧。 |
| 数据 | Swift `Codable` | Kotlinx Serialization | versioned `AvatarPinProject.json`。 |
| 测试 | XCTest + 真机检查清单 | JUnit/Android instrumented tests + 真机 | 跨设备黄金样本库。 |
| CI | Xcode Cloud / GitHub Actions（任选） | GitHub Actions | lint、单元测试、样本元数据验证。 |

### 推荐仓库结构

```text
live-avatar/
  docs/                         # 本文档、交互稿、格式研究、验收报告
  contracts/
    live-avatar-project.schema.json
    export-capabilities.json
  fixtures/                     # 仅存获授权的最小测试样本及其 metadata manifest
  ios/
    LiveAvatar.xcodeproj
    LiveAvatar/
      App/ Feature/ Editor/ Media/ Photos/ Models/ Tests/
  android/
    app/src/main/java/.../
      ui/ editor/ media/ motionphoto/ storage/ model/
    app/src/test/
    app/src/androidTest/
  core-rust/                    # 第 2 阶段创建；格式探测与容器重写
    crates/probe/ crates/xmp/ crates/isobmff/
```

### 工程数据协议（首日就确定）

```json
{
  "schemaVersion": 1,
  "canvas": { "orientation": "up", "width": 1, "height": 1 },
  "stickers": [
    {
      "id": "uuid",
      "assetRef": "local-avatar-id",
      "centerX": 0.50,
      "centerY": 0.42,
      "diameterByCanvasWidth": 0.18,
      "zIndex": 0,
      "style": { "shape": "circle", "borderWidth": 0.004, "borderColor": "#FFFFFF" }
    }
  ]
}
```

坐标永远基于“已应用图片方向后的画布”，范围为 0…1；该 JSON 不保存相册 URI、文件路径、照片内容或 GPS。

---

## 3. MVP 的平台能力边界

### iOS MVP（第一优先级：把现有原型变为可信实现）

输入：用户从 Photos 选择 Live Photo。  
编辑：自动人脸检测、人物列表、逐人分配头像、自动定位；支持手动修正、双指缩放、层级和撤销。  
预览：`PHLivePhotoView` 动态播放；追踪图层与导出使用同一套人脸轨迹。  
导出：复制为新资产后渲染，写入 Photos；原始资产绝不设置 `contentEditingOutput`。  
兼容目标：iOS 17+；先验证 JPEG/HEIC、带/不带音频两类样本。

### Android MVP（第二优先级：标准格式优先）

输入：Android Photo Picker 中选择标准 JPEG Motion Photo。  
编辑：与 iOS 相同。  
预览：封面图 + 视频预览；播放中头像根据人脸轨迹由 GPU/Surface 叠加。  
导出：JPEG + H.264/AAC MP4，按 Motion Photo 1.0 XMP Container Directory 重建单文件。  
兼容目标：先 Pixel / Google Photos，再加入小米、vivo、OPPO/OnePlus、三星实机回归。

### 小米与 vivo 的发布策略

| 阶段 | Xiaomi/Redmi | vivo/iQOO |
| --- | --- | --- |
| MVP | 识别 `MotionPhoto`/`MicroVideo` 与相关 EXIF；可解包。 | 识别 JPG+MP4 与单文件尾部关联；可解包。 |
| MVP 输出 | 标准 Motion Photo；若图库不接受则输出清晰标注的照片+视频。 | 标准 Motion Photo 或照片+视频配对文件。 |
| P2 | 在指定 HyperOS 版本实机回归通过后，开放小米原生回封装。 | 在指定 OriginOS 版本实机回归通过后，开放 vivo 原生回封装。 |

不要承诺“所有小米/vivo 都能原生识别”。品牌、系统版本、相册版本均是测试维度。

---

## 4. 用户界面与交互设计

### 导航

```text
首页/导入 → 人脸识别 → 编辑器 → 导出设置 → 导出进度 → 成功页
                          ├→ 人物列表 / 选择头像
                          └→ 手动修正 / 关键帧
```

### 页面 1：导入首页

目的：让用户知道该选什么，且不把普通图片误当动态照片。

* 首屏主按钮：`选择照片`。
* 副文案：`自动找到照片中的人物，为他们贴上头像。支持动态照片。原文件不会被修改。`
* 选中后先进入“正在识别人物”状态；不支持时显示格式、原因和安全替代方案。
* 不申请全相册权限；优先系统选择器。仅在需要保存时申请“添加到相册”权限。

### 页面 2：编辑器（核心界面）

```text
┌──────────────────────────────────────┐
│  取消              编辑照片            导出 │
│                                      │
│         ┌─动态预览画布───────────┐    │
│         │                        │    │
│         │      ◯ 头像            │    │
│         │                        │    │
│         └────────────────────────┘    │
│  ◀  播放/暂停 ━━━━━━━●━━━━━━ 0:02  ▶  │
│                                      │
│  [人物 2] [添加头像] [修正] [撤销]      │
└──────────────────────────────────────┘
```

画布交互：

* 先显示检测到的人物列表；用户为每一项选择头像，未分配头像的人保持原样。
* 点击人物项或头像选中，显示白色描边和删除按钮；空白处取消选中。
* 单指拖动，保持头像中心在画面内；基于手势起点与 `translation` 更新，避免跳动；该修正优先于自动结果。
* 双指缩放，限制直径为画布宽度的 6%–45%。
* 长按打开图层操作：置顶、下移、替换、删除。
* 时间条用于检查跟踪效果；低置信度片段须提示并允许用户添加关键帧修正，绝不自动跳到另一张脸。
* 导出前若在播放，自动暂停；可以返回编辑，不丢失状态。

### 页面 3：导出设置

默认不让用户处理复杂技术选项：

* iOS：`保存为新的 Live Photo`，显示“保留原件”。
* Android：`标准动态照片（推荐）`；若已验证该设备格式，另显示“适配当前品牌”。
* 仅在发生兼容风险时展示高级信息：`此素材为 HDR，当前版本会转为 SDR`、`音频将重新编码`。
* 导出前预检临时空间（建议：源视频大小 × 2 + 500 MB）；空间不足不能开始。

### 页面 4：进度和结果

进度分为“准备素材 / 合成画面 / 封装动态照片 / 验证 / 保存到相册”。支持取消；取消后清理临时文件和半成品资产。成功页提供“在相册中查看”和“继续编辑另一张”。

---

## 5. 当前 iOS MVP 的文件整理

现有压缩包是原型源文件，应该迁入完整工程，并按以下责任重新组织：

| 现有文件 | 处理 | 新位置/职责 |
| --- | --- | --- |
| `LiveAvatarApp.swift` | 保留。 | `App/LiveAvatarApp.swift` |
| `Models.swift` | 拆分。 | `Models/PersonSlot.swift`、`Models/FaceTrack.swift`、`Editor/EditorViewModel.swift`、`Models/AvatarPinProject.swift` |
| `ContentView.swift` | 改为路由首页。 | `Feature/Import/ImportView.swift`；新增 `EditorView.swift`、`ExportView.swift` |
| `StickerCanvas.swift` | 保留画布逻辑、改为人脸锚定与可修正手势。 | `Feature/Editor/StickerCanvas.swift`、`Feature/Editor/PeopleList.swift` |
| `AvatarImagePicker.swift` | 保留，补头像裁切与权限错误。 | `Feature/Avatar/AvatarPicker.swift` |
| `LivePhotoExporter.swift` | P0 重构。 | `Media/LivePhotoExportService.swift`、`Photos/PhotoLibraryService.swift`、`Media/OverlayRenderer.swift` |
| `README.md` | 改为构建与真机验收说明。 | 仓库根目录 `README.md` |

### iOS P0 修改清单

1. 不要固定写 `source.heic`；使用 `PHAssetResource.originalFilename` 的真实文件名和内容类型。
2. 明确编辑的是“原始版”还是“当前编辑版”；预览资源与导出资源必须一致。
3. 复制到新资产后再渲染，导出失败/取消时删除该副本。
4. 加入本地 Vision 人脸检测、`PHLivePhotoView` 预览、`MagnifyGesture`、拖动手势起点和撤销。
5. 把 `adjustmentData` 改为带版本号的 `AvatarPinProject.json`，保存人物列表、头像分配与手动修正。
6. 确保渲染坐标在照片方向、裁切和 CI 坐标系转换后仍正确。
7. 创建物理 iPhone 测试报告，不以模拟器或“编译成功”作为通过标准。

---

## 6. 开发里程碑

### Sprint 0：工程与样本（2–3 天）

* 建立单仓库、目录、分支规范、Issue 模板和 `AvatarPinProject.json` schema。
* 收集有明确授权的最小样本：iPhone JPEG/HEIC × 有/无声音；Pixel 标准 Motion Photo；小米与 vivo 各 2 台系统版本。
* 为每份样本生成不含隐私内容的 manifest：文件类型、大小、时长、编码、帧率、封面时间、设备/系统。

**完成标准**：任何开发者可以打开 iOS 与 Android 工程；样本和预期结果可被定位。

### Sprint 1：iOS 可信 MVP（1–2 周）

* 完成 iOS P0 项目、人脸检测人物列表、静态自动覆盖和真实动态预览。
* 在至少 3 台 iPhone 上验证所有 iOS MVP 验收项。
* 记录已验证的 iOS 版本、机型、输入格式、输出结果。

**完成标准**：从 Photos 选一张受测照片，自动显示人物列表；为 1–3 人分配头像，静态导出位置与预览一致。动态轨迹在下一 Sprint 按受测样本接入。

### Sprint 2：动态照片自动跟随与 Android 标准 Motion Photo（2–3 周）

* iOS 为已分配头像建立人脸轨迹、置信度和关键帧修正，验证封面与视频一致。
* Android 探测 JPEG、XMP、视频边界、封面时间和人脸列表。
* 实现解包、视频人脸跟随合成、音频轨复制、XMP Container Directory 重建和输出再解析。
* 在 Pixel/Google Photos 通过完整验收。

**完成标准**：标准 Android Motion Photo 的导出文件在 Pixel/Google Photos 中显示、播放、带声音；已指定头像在受测轻微移动场景中不跨人。

### Sprint 3：两端体验与稳定性（1 周）

* 完成一致的编辑手势、进度、取消、错误提示、空间预检和受限相册授权流程。
* 增加单元测试、导出前后 metadata diff、崩溃恢复。

**完成标准**：编辑流程可连续使用；取消和失败不留相册垃圾或临时文件。

### Sprint 4：小米/vivo 兼容输入（1–2 周）

* 分别实现 `probe` → `unpack` → `validate` 适配器。
* 首先提供标准导出/照片+视频兜底；建立厂商实机回归矩阵。

**完成标准**：能清楚说明每台受测设备上哪个输出选项可用，不误报“原生兼容”。

### Sprint 5：厂商原生输出与 Rust 核心（按验证结果排期）

* 仅将已重复通过的厂商封装加入 `package` 适配器。
* 将稳定的格式探测、XMP、JPEG 段和 MP4 box 逻辑抽入 Rust；保持 iOS/Android 媒体 API 原生。

---

## 7. 验收与质量门槛

每一次新增格式都要过下表；任一关键项失败即不发布该格式的“原生导出”选项。

| 检查 | 通过条件 |
| --- | --- |
| 格式识别 | 识别出来源与风险，不能把普通图片伪装成动态照片。 |
| 封面 | 相册静态封面有头像，坐标与编辑器一致。 |
| 视频 | 从开始到结束，已指定头像持续覆盖对应人物且不跨人；低置信度片段已提示或经用户修正；画面方向正确。 |
| 音频 | 原音频存在且音画同步；若无法直拷，界面提前说明。 |
| 元数据 | 方向、时长、帧率、拍摄时间；用户同意时 GPS，均符合预期。 |
| 相册兼容 | 目标系统相册识别、长按播放，且可重新打开。 |
| 非破坏性 | 原资产字节/媒体资源未改变；失败与取消不留下半成品。 |
| 性能 | 3 秒 1080p 素材在目标中端机可完成；内存和临时空间有上限与提示。 |

---

## 8. 开工顺序（今天就能执行）

1. 创建 `live-avatar` Git 仓库和上面的目录；将现有 iOS 文件导入 `ios/`，不要直接在 ZIP 中开发。
2. 新建完整 SwiftUI Xcode 项目，设置相册使用与添加权限描述；先让现有界面在真机运行。
3. 完成 iOS P0 修改清单中的前两项：真实文件扩展名和预览/导出素材一致性。
4. 写出 Project JSON schema，并让 iOS 导出时保存 `adjustmentData`。
5. 选择一台 iPhone，跑第一份“导出后仍是 Live Photo”的冒烟测试；记录结果再开始 Android 媒体管线。
6. 同时创建 Android Compose 空壳和格式探测测试模块；不要先做完整 UI。

---

## 9. 开发约束

* 不直接复用 GPL-3.0-or-later 项目的代码或资源到闭源 App；可独立实现并用自有样本验证。
* 人脸检测、轨迹、裁切、合成和导出必须完全在本地执行；Android 使用 bundled 人脸模型，禁止首次使用依赖网络下载。
* 不使用账户、广告 SDK、行为分析、远程配置或云端媒体服务；不在日志、崩溃报告或分析服务中上传头像、原图、视频、GPS、人脸数据或相册标识符。
* HDR、10-bit、Dolby Vision 在端到端设备测试通过前均显示为“不支持或将降级”，绝不静默改变色彩。
* 每一条“兼容”结论都要附带机型、系统、相册版本、输入/输出格式和测试日期。
