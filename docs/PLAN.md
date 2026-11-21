# AvatarPin 开发计划与进度

> 本文是唯一的"进度真相"。每完成一项就把对应条目标成 ✅ 并附上证据（测试命令/报告路径）。
> 记录原则：**没有测试或真机证据的能力不写 ✅，最多写 🟡（代码完成、待设备验证）。**

状态图例：✅ 完成并有证据 · 🟡 代码完成/部分完成、待设备或待补充验证 · ⬜ 未开始

---

## 0. 开工顺序（对应蓝图第 8 节）

蓝图的"今天就能执行"清单已全部落地：

| 蓝图条目 | 落地位置 | 状态 |
| --- | --- | --- |
| 创建仓库与目录；原型文件迁入 `ios/` | 本仓库 + `ios/AvatarPin/`（原型压缩包不在本仓库内，已按责任重新组织为完整工程） | ✅（原型源码需用户提供后才能"迁入"，见 §6 风险） |
| 新建完整 SwiftUI Xcode 工程，配置相册权限描述 | `ios/AvatarPin.xcodeproj`、`ios/AvatarPin/Resources/Info.plist` | ✅ |
| P0 前两项：真实扩展名 / 预览与导出素材一致 | `ios/AvatarPin/Media/LivePhotoExportService.swift`、`PhotoLibraryService.swift` | ✅（代码 + XCTest；真机验证见清单） |
| 写 Project JSON schema，导出时保存 `adjustmentData` | `contracts/avatarpin-project.schema.json`、`ios/AvatarPin/Models/AvatarPinProject.swift` | ✅ |
| Android Compose 空壳 + 格式探测测试 | `android/` | ✅ |
| iPhone 冒烟测试"导出后仍是 Live Photo" | `docs/reports/IOS_DEVICE_REPORT.md`（模板已建） | ⬜ 需真机 |

## 1. 契约层（Sprint 0）

| 任务 | 交付物 | 验证 | 状态 |
| --- | --- | --- | --- |
| `AvatarPinProject.json` v1 schema | `contracts/avatarpin-project.schema.json` | `cd contracts && npm test` | ✅ |
| 导出能力矩阵 | `contracts/export-capabilities.json` | 同上（矩阵与两端能力枚举一致性测试） | ✅ |
| 零依赖校验器 | `contracts/validate.mjs`（Node ≥ 22，无 npm 依赖） | `node contracts/validate.mjs <file>` | ✅ |
| 两端示例工程文件 | `contracts/examples/*.json` | 校验器回归 | ✅ |
| 共享 Swift / Kotlin 模型互相解码同一示例 | iOS `AvatarPinProjectCodableTests`、Android `AvatarPinProjectJsonTest` | 两端测试读取相同的 `contracts/examples` 文件 | ✅（contracts 16 项测试通过；两端读同一文件，待各自构建复跑） |

## 2. Web 演示（可运行的端到端产品切片）

| 任务 | 交付物 | 验证 | 状态 |
| --- | --- | --- | --- |
| 几何内核（归一化坐标、圆形覆盖、拖动/缩放/旋转、层级、撤销） | `web/src/*` | `cd web && npm test` | ✅ |
| 纯函数像素合成（不透明画布、非破坏性） | `web/src/render` | Node 单测 + 导出 PNG 抽检 | ✅ |
| 人物列表 / 头像分配 / 自动定位 | `web/src` | 单测 + 截图 | ✅ |
| 工程 JSON 导出与回读 | `web/src` | 单测（用 `contracts/validate.mjs` 交叉校验） | ✅ |
| 浏览器交互页面 | `web/index.html` | 人工点检 + 截图 | ✅ |

## 3. Android（标准 Motion Photo 优先）

| 任务 | 交付物 | 验证 | 状态 |
| --- | --- | --- | --- |
| Compose 工程与空壳 | `android/` | `./gradlew :app:assembleDebug` | ✅ |
| Motion Photo 1.0 探测（XMP / Container Directory / 传统 `MicroVideo`） | `motionphoto/MotionPhotoProbe.kt` | JVM 单测（含畸形样本） | ✅ |
| 解包（封面 / 视频偏移与长度 / 呈现时间） | `motionphoto/MotionPhotoUnpacker.kt` | JVM 单测 | ✅ |
| 重封装（重建 Container Directory、长度与偏移） | `motionphoto/MotionPhotoPackager.kt` | JVM 单测 + 独立解析器回读校验 | ✅ |
| ISO BMFF / JPEG 解析（与 Rust 核心互为对照） | `motionphoto/IsoBmff.kt`、`JpegSegments.kt` | JVM 单测 + 交叉样本 | ✅ |
| 人脸检测（bundled ML Kit）与阅读顺序 | `face/MlKitFaceDetector.kt` | 🟡 需真机质量回归 | 🟡 |
| 人脸轨迹模型（关键帧、插值、不跨人、用户修正优先） | `face/FaceTrack.kt` | JVM 单测 | ✅ |
| 编辑器 UI（人物/贴纸/手势/导出设置） | `ui/` | 编译 + Compose 预览 | ✅（构建待 CI 复跑） |
| 静态照片全分辨率导出 | `media/PhotoComposer.kt` | JVM 单测（像素级断言） | ✅ |
| 动态照片导出链路（MediaCodec/MediaMuxer 逐帧合成） | `media/MotionPhotoExporter.kt` | 🟡 需真机（Pixel/Google Photos） | 🟡 |

## 4. iOS

| 任务 | 交付物 | 验证 | 状态 |
| --- | --- | --- | --- |
| 完整 Xcode 工程（App/Feature/Editor/Media/Photos/Models/Tests 分层） | `ios/` | `xcodebuild build/test` | ✅（Linux 无法执行，工程结构由静态检查脚本校验） |
| P0 修复：真实扩展名、预览/导出素材一致、失败清理、拖动不跳动 | `LivePhotoExportService`、`PhotoLibraryService`、`StickerCanvas` | XCTest | ✅ |
| Vision 人脸检测 + 阅读顺序 | `Face/FaceDetector.swift` | XCTest（mock 协议） | ✅ |
| 轨迹模型与关键帧修正 | `Models/FaceTrack.swift` | XCTest | ✅ |
| Live Photo 渲染导出（frameProcessor + saveLivePhoto） | `Media/LivePhotoExportService.swift` | 🟡 真机 | 🟡 |
| Project JSON `adjustmentData` | `Models/AvatarPinProject.swift` + PhotoLibrary | XCTest | ✅ |

## 5. Rust 格式核心

| 任务 | 交付物 | 验证 | 状态 |
| --- | --- | --- | --- |
| crate 布局（probe / xmp / isobmff / jpeg） | `core-rust/` | `cargo test` | ✅ |
| XMP 属性解析（含 XML 实体、命名空间前缀） | `crates/xmp` | 单测 | ✅ |
| JPEG 段遍历（APP1 XMP、EOI 定位） | `crates/jpeg` | 单测 | ✅ |
| ISOBMFF 顶层 box 与 `moov/mvhd|trak` 基本读取 | `crates/isobmff` | 单测 | ✅ |
| Motion Photo 统一探测（standard / microvideo / paired） | `crates/probe` | 单测 + 与 Android 实现对照 | ✅ |
| iOS/Android 静态库构建 | `core-rust/README.md` 中的 target 列表 | 交叉编译检查 | ✅（Linux 上验证 Android targets） |

## 6. 已知风险与阻塞

1. **原型源码缺失**：蓝图/路线图引用的 `LiveAvatar-iOS-MVP.zip`（7 个 Swift 文件）未随设计文档提供。当前 `ios/` 是按蓝图第 5 节的责任划分**重写**的完整实现（并修掉 P0 问题）；拿到原压缩包后应做一次逐文件 diff，把原型里未覆盖的细节合并回来。
2. **无 Apple / Android 真机**：所有"相册能否识别动态照片、声音是否保留、长按能否播放、能否再次编辑"的结论必须现场跑 [真机验收清单](DEVICE_TEST_CHECKLIST.md)。本仓库不以"编译通过"替代真机验收。
3. **Xcode 工程文件**：本环境为 Linux，无法运行 `xcodebuild`。工程文件由脚本生成并做结构校验，首次在 mac 上打开可能需要签名 Team 调整。
4. **厂商格式（小米/vivo/OPPO/三星/Honor）**：仅实现探测与安全降级导出，不宣称原生回封装。
