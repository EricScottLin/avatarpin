# 头像贴 / AvatarPin

> 给合照补上熟悉的头像。

**头像贴（AvatarPin）**是一款离线、无账号的本地照片贴纸编辑器：用户可以把任意图片贴到照片上，自由拖动、缩放、旋转和分层；核心特色是**识别人物 → 逐一分配头像 → 自动定位覆盖**，并把结果另存为新的照片或动态照片（iPhone Live Photo / Android Motion Photo），原件永不修改。

设计文档统一放在 [`docs/attachments/`](docs/attachments/)：

| 文档 | 内容 |
| --- | --- |
| [01-README-头像贴](docs/attachments/01-README-头像贴.md) | 产品定位、MVP 会做/暂不做、隐私承诺 |
| [02-LiveAvatar-双端开发蓝图](docs/attachments/02-LiveAvatar-双端开发蓝图.md) | 双端架构、界面交互、里程碑、验收门槛 |
| [03-LiveAvatar-跨平台技术设计与MVP路线图](docs/attachments/03-LiveAvatar-跨平台技术设计与MVP路线图.md) | 格式研究、渲染与封装策略、实施顺序 |
| [04-AvatarPin-人脸识别与自动头像覆盖方案](docs/attachments/04-AvatarPin-人脸识别与自动头像覆盖方案.md) | PersonSlot/FaceTrack 模型、检测与轨迹算法、置信度规则 |

## 仓库结构

```text
avatar-pin/
  README.md
  docs/            # 需求原文、格式研究、开发计划、验收报告、真机测试清单、契约文档
  contracts/       # 共享的 AvatarPinProject.json 协议 + 导出能力矩阵 + 校验工具
  web/             # 浏览器端可运行演示（本地合成/预览/导出，端到端验证"位置与预览一致"）
  android/         # Kotlin + Jetpack Compose，Photo Picker / MediaStore / MediaCodec / MediaMuxer
  ios/             # SwiftUI + PhotoKit + Vision + PHLivePhotoEditingContext（Xcode 工程）
  core-rust/       # 格式核心：XMP / JPEG 段 / ISOBMFF 解析，双端复用（iOS/Android 通过静态库接入）
  fixtures/        # 获授权的测试素材及其匿名 manifest（仓库内只放合成样本）
  screenshots/     # 界面截图与导出结果
```

## 平台能力现状

每项能力的"支持"定义见 [验收门槛](docs/ACCEPTANCE.md)：相册识别为动态照片、封面有头像、播放每帧头像不跨人、音频存在、可再次打开、原件未变。

| 能力 | Web 演示 | Android | iOS | 状态 |
| --- | --- | --- | --- | --- |
| 手工贴纸 + 圆形裁切 + 拖动/缩放/旋转/层级 | ✅ | ✅（Compose） | ✅（SwiftUI） | 已实现 |
| 人脸检测 → 人物列表（阅读顺序） | ✅（内置演示素材/手工标注） | ✅（ML Kit bundled，设计质量回归待真机） | ✅（Vision） | 已实现 |
| 逐人分配头像 → 自动定位（直径 = 脸宽 × 1.15） | ✅ | ✅ | ✅ | 已实现 |
| 用户修正优先、撤销、层级 | ✅ | ✅ | ✅ | 已实现 |
| 静态照片全分辨率导出 | ✅ | ✅（代码 + 单元测试） | ✅（代码 + XCTest） | 已实现 |
| Motion Photo 1.0 探测/解包/重封装 | — | ✅（纯 Kotlin，单元可测） | — | 已实现 |
| Live Photo 渲染导出 | — | — | ✅（PHLivePhotoEditingContext，真机冒烟待跑） | 代码完成，待真机 |
| 视频逐帧人脸轨迹跟随 | — | 轨迹模型 + 插值已实现；逐帧驱动待接入 | 轨迹模型 + 插值已实现；逐帧驱动待接入 | 部分 |

> 诚实说明：本仓库的所有自动化测试都在 Linux CI 上跑（Node / Kotlin JVM / Rust），**iOS 真机与 Android 真机的"相册识别、声音、长按播放、再次编辑"必须按 [真机验收清单](docs/DEVICE_TEST_CHECKLIST.md) 现场执行**，没有真机记录的能力一律不标"已验证"。

## 快速开始

### Web 演示（最快看到产品效果）

```bash
cd web
npm test          # Node 内置测试运行器，覆盖几何/渲染/项目 JSON/导出
npm run serve     # http://127.0.0.1:5173  浏览器打开，选择演示素材或上传自己的照片
```

演示包含：人物列表（脸部缩略图 + 编号）、为每人选头像、自动定位覆盖、拖动/双指缩放/旋转/层级/撤销、导出 PNG 并下载对应的 `AvatarPinProject.json`。

### Android

```bash
cd android
./gradlew :app:testDebugUnitTest    # JVM 单元测试（无需设备）
./gradlew :app:assembleDebug        # 需要 Android SDK（ANDROID_HOME）
```

### iOS

```bash
cd ios
xcodebuild -project AvatarPin.xcodeproj -scheme AvatarPin -destination 'platform=iOS Simulator,name=iPhone 15' test
```

真正验证"导出后仍是 Live Photo"必须在实体 iPhone 上按 [真机验收清单](docs/DEVICE_TEST_CHECKLIST.md) 执行，并填写 [iOS 真机测试报告](docs/reports/IOS_DEVICE_REPORT.md)。

### 契约校验（跨端工程文件）

```bash
cd contracts
npm test             # 校验 schema、能力矩阵与两端示例
node validate.mjs ios/examples/sample.AvatarPinProject.json
```

### Rust 格式核心

```bash
cd core-rust
cargo test           # XMP / JPEG / ISOBMFF 解析与 Motion Photo 定位
cargo build --release --target aarch64-linux-android   # Android arm64 静态库
cargo build --release --target aarch64-apple-darwin    # iOS arm64 静态库
```

## 开发约束（摘录，详见蓝图第 9 节）

* 人脸检测、跟踪、裁切、合成、导出全部在设备本地完成；Android 使用**安装包内置**模型，不依赖首次联网下载。
* 不接入账户、广告 SDK、行为分析、云端媒体服务；日志与工程文件不含人脸向量、姓名、相册路径、GPS。
* 不直接复用 GPL-3.0-or-later 项目的代码、资源或样本；厂商格式只参考公开线索、独立实现、用自有样本验证。
* HDR / 10-bit / Dolby Vision 在端到端真机验证前一律标注"不支持或将降级"。
* 每一条"兼容"结论必须附带机型、系统、相册版本、输入/输出格式、测试日期。

## 文档索引

* [开发计划与进度](docs/PLAN.md)
* [共享工程协议 AvatarPinProject.json](docs/CONTRACTS.md)
* [格式研究报告（Live Photo / Motion Photo / 厂商格式）](docs/FORMAT_RESEARCH.md)
* [验收标准与门槛](docs/ACCEPTANCE.md)
* [真机验收清单](docs/DEVICE_TEST_CHECKLIST.md)
* [测试样本与 manifest 规范](fixtures/README.md)
* [隐私与数据最小化](docs/PRIVACY.md)
* [Web 演示说明](web/README.md)
* [Android 说明](android/README.md)
* [iOS 说明](ios/README.md)
* [Rust 核心说明](core-rust/README.md)
