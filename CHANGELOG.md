# 变更日志

本文件记录所有值得用户注意的变更。
格式基于 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

> **关于"完成"的口径**：本项目的 `0.1.x` 是**预发布**。Android 与 Web 的自动化测试全部通过；
> iOS 在本仓库的 CI 上只做静态校验，**代码尚未在 macOS 上编译过**；所有真机验收项均未执行。
> 任何"支持某格式"的说法都以 [验收标准](docs/ACCEPTANCE.md) 为准。

## [未发布]

### 新增

- 建立 GitHub 仓库与正式项目流程（CI、issue/PR 模板、行为准则、安全策略）。
- iOS Swift 语法解析门禁：`ios/scripts/check_swift_syntax.py` 用 Swift Linux 工具链跑
  `swiftc -parse`，新增 CI job `ios-swift-parse`——在没有 macOS 的情况下也能在 PR 阶段发现语法错误
  （明确不替代 `xcodebuild`）。
- `ci.yml`：契约 / Web / 样本 / Rust / Android / iOS 静态校验六个独立 job + `CI 通过` 汇总门禁。
- Gradle wrapper（8.14.3），使 Android 构建在任意机器与 CI 上可复现。
- 应用图标：iOS 补上真实的 1024×1024 无 alpha 图标，与 Android 自适应图标同一套视觉
  （深色底 + 橙色圆环 + 人物剪影）；`tools/make_icon.py` 可重新生成。
- Android「继续上次编辑」：`ProjectStore` 把源文件副本 + 工程 JSON 存到 `files/session/`
  （原子写入、读端严格拒绝未知字段/禁用键、64 MB 上限、只保留最近一次）；空态新增入口，
  头像缺失会明确提示而不是静默用占位圆。取舍见 [ADR-0007](docs/decisions/0007-android-session-restore.md)。
- Android 头像本地持久化：`AvatarRepository` 把头像以 `files/avatars/<local-ref>.png` 落到应用私有目录
  （内容寻址、原子写入、只接受自己产生的 ref，防路径穿越）；写入失败会在界面上提示而不是静默丢头像。

### 变更

- 统一 Rust 代码格式（`cargo fmt`），并把 `cargo fmt --check` 纳入 CI。

### 修复

- iOS 静态校验脚本的盲点：原本只检查"文件里出现过 `missingAvatarImages`"，删掉实况导出的
  缺素材闸门后仍会通过。现在分别统计实况导出与静态导出两道闸门。
- iOS 静态校验新增 AppIcon 检查（尺寸 1024×1024、无透明通道、Contents.json 引用的文件必须存在），
  变异测试同步补一项（删掉图标文件必须被检出）。
- CI 的 Android job 不再使用 `android-actions/setup-android`（它在 runner 上覆盖 cmdline-tools
  后卡在许可证交互，退出码 1），改为断言 runner 自带 SDK；相关 action 升到 v5。

## [0.1.0] - 2026-11-21

首个可运行的完整切片：三端模型层 + Android 客户端 + Web 演示 + Rust 格式核心 + 全部文档。

### 新增

**共享契约**

- `AvatarPinProject.json` v1 schema（`additionalProperties: false`，22 条 `x-forbiddenKeys`）。
- 导出能力矩阵 `export-capabilities.json`：四档状态，当前**没有任何能力是 `verified`**。
- 零依赖校验器 `validate.mjs` 与两个示例工程文件。
- 契约严格性：三端读取时**拒绝未知字段**，并递归拒绝路径/相册标识/经纬度/人脸向量等禁用键。

**Android（Kotlin + Compose，minSdk 29）**

- 编辑器：贴纸拖动/双指缩放/旋转/层级/撤销、人物列表、逐人分配头像、自动定位（直径 = 脸宽 × 1.15）。
- 人脸：ML Kit bundled（离线，无联网权限）、跨帧轨迹关联、断档与不可靠区间标记。
- 动态照片：标准 Motion Photo 1.0 探测 / 解包 / 重封装（不转码），音轨透传并自检。
- 导出：MediaStore 新建资源（`DCIM/AvatarPin`，`IS_PENDING` 先占位后发布），失败只删自己那一行。
- 隐私：APK 不声明 `INTERNET` / `ACCESS_NETWORK_STATE`（ML Kit 的 AAR 带进来后用 `tools:node="remove"` 撤掉）。
- 135 项 JVM 单测（含像素级断言），lint `abortOnError` 通过，debug APK 可构建。

**iOS（SwiftUI + PhotoKit + Vision，iOS 17+）**

- 完整 Xcode 工程（同步组、共享 scheme、App + 测试两个 target）与 24 个源文件。
- 模型层 `StrictJSON`：严格解码/编码，与 schema 逐条对齐。
- `PHLivePhotoEditingContext` + 逐帧 `frameProcessor` 的实况照片导出；`PHAssetCreationRequest` 新建资源。
- 86 个 XCTest 用例、`check_project.py` 静态校验（395 项）。

**Web 演示**

- 浏览器内可运行的端到端切片：人物列表、头像分配、拖动缩放旋转、导出 PNG + 工程 JSON。
- 39 项 Node 单测。

**Rust 格式核心**

- XMP / JPEG 段 / ISOBMFF 解析与 Motion Photo 统一探测；40 项测试；`verify_fixtures` 与 Android 结论交叉校验。

**文档**

- 开发计划、契约规范、隐私边界、验收标准、真机验收清单、格式研究、6 篇 ADR、
  真机报告模板、Web/Android/iOS/Rust 各自 README。

### 已知限制

见 [README 的能力现状表](README.md#平台能力现状) 与 [SECURITY.md 的取舍说明](SECURITY.md#已知的设计取舍不算漏洞但欢迎讨论)。
