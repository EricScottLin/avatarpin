# 头像贴 / AvatarPin

[![CI](https://github.com/EricScottLin/avatarpin/actions/workflows/ci.yml/badge.svg)](https://github.com/EricScottLin/avatarpin/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/platform-Android%20%7C%20iOS%20%7C%20Web-2ea44f)](#平台能力现状)
[![Offline](https://img.shields.io/badge/network-none-critical)](docs/PRIVACY.md)
[![Status](https://img.shields.io/badge/status-0.1.0--pre--release-orange)](CHANGELOG.md)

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
avatarpin/
  .github/         # CI 工作流、issue/PR 模板、CODEOWNERS
  docs/            # 需求原文、格式研究、开发计划、验收标准、真机清单、ADR、报告模板
  contracts/       # 共享的 AvatarPinProject.json 协议 + 导出能力矩阵 + 零依赖校验器
  web/             # 浏览器端可运行演示（本地合成/预览/导出，端到端验证"位置与预览一致"）
  android/         # Kotlin + Jetpack Compose，Photo Picker / MediaStore / MediaCodec / MediaMuxer
  ios/             # SwiftUI + PhotoKit + Vision + PHLivePhotoEditingContext（Xcode 工程）
  core-rust/       # 格式核心：XMP / JPEG 段 / ISOBMFF 解析，双端复用（静态库接入待验证）
  fixtures/        # 合成测试素材及其匿名 manifest（真机样本永不入库）
  screenshots/     # 界面截图与导出结果
```

关键文件：`contracts/avatarpin-project.schema.json`（唯一权威协议）·
`docs/PLAN.md`（进度真相）· `docs/ACCEPTANCE.md`（什么叫"支持"）·
`CHANGELOG.md` · `CONTRIBUTING.md` · `SECURITY.md`

## 现在到哪一步了（一句话版）

Web 演示、Android 客户端的编辑器与导出链路、iOS 工程与全部业务代码、共享契约与 Rust 格式核心都写完了，
自动化闸门（Node / Kotlin JVM / Rust / Python 静态校验）全绿；**但没有任何一台真机跑过**，
iOS 代码也**从未编译过**（本机无 macOS）。所以"能编译"和"相册里真的能用"这两件事都还悬着，
详见 [开发计划与进度](docs/PLAN.md)。

## 平台能力现状

每项能力的"支持"定义见 [验收门槛](docs/ACCEPTANCE.md)：相册识别为动态照片、封面有头像、播放每帧头像不跨人、音频存在、可再次打开、原件未变。

图例：✅ 自动化测试覆盖 · 🟡 代码完成、必须真机/设备验证 · ⬜ 未实现（或本机无条件执行）

| 能力 | Web 演示 | Android | iOS |
| --- | --- | --- | --- |
| 贴纸 + 圆形裁切 + 拖动/缩放/旋转/层级 | ✅ 39 项单测 | ✅ Compose UI 已接入 | 🟡 SwiftUI（本机无 Xcode，静态校验） |
| 人脸检测 → 人物列表（阅读顺序） | ✅（演示素材 / 手工标注） | 🟡 ML Kit bundled（离线），检测质量待真机 | 🟡 Vision，待真机 |
| 逐人分配头像 → 自动定位（直径 = 脸宽 × 1.15） | ✅ | ✅ 几何/合成像素级单测 | 🟡 同公式，待 mac 上跑 XCTest |
| 用户修正优先、撤销、层级、避让人脸 | ✅ | ✅ 单测覆盖 | 🟡 |
| 静态照片全分辨率导出（不改原图） | ✅ PNG | ✅ 代码 + 146 项 JVM 单测 | 🟡 代码 + XCTest，未编译 |
| Motion Photo 1.0 探测 / 重封装 | — | ✅ 纯 Kotlin，含音轨透传与自检 | — |
| 动态照片导出到相册 | — | 🟡 代码完成，**相册可见性与长按播放必须真机验收** | — |
| Live Photo 渲染导出 | — | — | 🟡 `PHLivePhotoEditingContext`，**必须真机验收** |
| 视频逐帧人脸轨迹跟随 | — | 🟡 轨迹模型 + 插值 + 断档标注已测；导出目前用封面帧位置 | 🟡 同上 |
| 工程文件 `AvatarPinProject.json` 跨端一致 | ✅ | ✅ | 🟡 静态校验逐条比对 |

> 诚实说明：所有自动化测试都在 Linux 上跑（Node 55 项 / Kotlin JVM 146 项 / Rust 40 项 / Python 静态校验 395 项），**任何"相册识别、声音保留、长按播放、再次编辑"的结论都必须按 [真机验收清单](docs/DEVICE_TEST_CHECKLIST.md) 现场执行**，没有真机记录的能力一律不标"已验证"（Android 单测里有一条断言专门守着这条规矩）。
>
> 具体悬空项：① iOS 代码从未编译（`A6`）；② Rust 到 Android/iOS 的静态库交叉编译从未跑通（`A8`，本机缺 target 与 NDK）；
> ③ 全部 D 类真机验收未执行。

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
./gradlew :app:testDebugUnitTest   # 146 项 JVM 单测（无需设备）
./gradlew :app:assembleDebug       # 需要 Android SDK（ANDROID_HOME）；产出 debug APK
./gradlew :app:lintDebug           # lint 开启 abortOnError
```

需要 JDK 17 与 Android SDK（compileSdk 35 / minSdk 29）。仓库自带 Gradle wrapper 8.14.3，
首次运行会下载依赖。

### iOS

```bash
cd ios
python3 scripts/check_project.py      # Linux 上可跑：工程结构 + 与 contracts/ 逐条比对（395 项）
xcodebuild -project AvatarPin.xcodeproj -scheme AvatarPin -destination 'platform=iOS Simulator,name=iPhone 15' test
```

注意：`check_project.py` 通过**不代表能编过**——本机没有 Swift 工具链，类型检查只能在 macOS 上做。

真正验证"导出后仍是 Live Photo"必须在实体 iPhone 上按 [真机验收清单](docs/DEVICE_TEST_CHECKLIST.md) 执行，并填写 [iOS 真机测试报告](docs/reports/IOS_DEVICE_REPORT.md)。

### 契约校验（跨端工程文件）

```bash
cd contracts
npm test             # 校验 schema、能力矩阵与两端示例
node validate.mjs examples/still-photo.AvatarPinProject.json
```

契约是严格的：schema 为 `additionalProperties: false`，**三端读到未知字段一律报错**；
`x-forbiddenKeys` 里的路径/相册标识/经纬度/人脸向量键，在**读取**时也会被拒绝（见 [契约文档](docs/CONTRACTS.md)）。

### Rust 格式核心

```bash
cd core-rust
cargo test --workspace                               # 40 项：XMP / JPEG / ISOBMFF 解析与 Motion Photo 定位
cargo run --example verify_fixtures -- ../fixtures/manifest.json   # 与 Android 结论交叉验证
cargo build --release --target aarch64-linux-android # Android arm64 静态库（需 rustup target add；仓库内未验证）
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
* [变更日志](CHANGELOG.md)

## 开发流程

这是一个按正式项目管理仓库：改动走 **issue → 分支 → PR → CI → 合并**。

| 环节 | 约定 |
| --- | --- |
| Issue | 用模板开：bug / 功能建议 / **真机验收记录**（唯一的 `verified` 入口） |
| 分支 | `feat/` `fix/` `docs/` `test/` `ci/` 前缀，从 `main` 切出 |
| 提交 | [Conventional Commits](https://www.conventionalcommits.org/zh-hans/)，scope 用 `contracts`/`web`/`android`/`ios`/`rust`/`docs`/`ci` |
| PR | 必须填"验证证据"与"红线自查"；`CI 通过` 绿灯才合并（squash merge） |
| 能力状态 | 没有真机报告不得标 `verified`，由 `ExportCapabilitiesTest` 自动守着 |

CI 分六个独立 job（契约 / Web / 样本 / Rust / Android / iOS 静态校验），
最后汇总成单个 `CI 通过` 检查项作为分支保护条件。
已合并的 PR 与 issue 台账记录在 [开发计划 §7](docs/PLAN.md#7-仓库与协作流程github)。
**注意**：iOS job 只做静态校验——`check_project.py` 能证明工程结构与契约一致，
**不能**证明能过类型检查；真正的编译与 XCTest 必须在 macOS 上跑。

## 参与贡献

见 [CONTRIBUTING.md](CONTRIBUTING.md)（含本地跑全部闸门的命令）与 [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)。
安全问题请走 [SECURITY.md](SECURITY.md) 的私密通道，不要开公开 issue。

## 许可证

[MIT](LICENSE) © 2026 EricScottLin

> 设计与实现独立完成，未复用任何 GPL-3.0-or-later 项目的代码、资源或样本；
> 厂商私有格式只做公开线索的独立实现与合成样本验证。
