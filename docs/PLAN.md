# AvatarPin 开发计划与进度

> 本文是唯一的"进度真相"。每完成一项就把对应条目标成 ✅ 并附上证据（测试命令/报告路径）。
> 记录原则：**没有测试或真机证据的能力不写 ✅，最多写 🟡（代码完成、待设备验证）。**

状态图例：✅ 完成并有自动化证据 · 🟡 代码完成/部分完成、待设备或待补充验证 · ⬜ 未开始

最后一次全量验证（本机 Linux，无 iOS/Android 真机）：

| 闸门 | 命令 | 结果 |
| --- | --- | --- |
| 契约 | `cd contracts && node --test tests/*.test.mjs` | ✅ 16 项通过 |
| Web 演示 | `cd web && npm test` | ✅ 39 项通过 |
| 样本 manifest | `node fixtures/tools/verify_manifest.mjs fixtures/manifest.json` | ✅ manifest OK |
| Rust 格式核心 | `cd core-rust && cargo test --workspace --offline` | ✅ 40 项通过 |
| Rust ↔ 样本交叉校验 | `cargo run --offline --quiet --example verify_fixtures -- ../fixtures/manifest.json` | ✅ fixtures OK |
| Android 单元测试 | `cd android && gradle :app:testDebugUnitTest --offline` | ✅ 156 项通过 |
| Android 构建 + lint | `gradle :app:assembleDebug :app:lintDebug --offline` | ✅ BUILD SUCCESSFUL，`app-debug.apk` 已产出 |
| iOS 工程静态校验 | `python3 ios/scripts/check_project.py` | ✅ project OK（404 项检查；本机无 Xcode，见 §4） |
| iOS 校验脚本的变异测试 | `python3 ios/scripts/test_check_project.py` | ✅ 注入 10 类缺陷全部检出（脚本不是恒真闸门） |
| iOS Swift 语法解析（Linux） | `python3 ios/scripts/check_swift_syntax.py`（CI: `ios-swift-parse` job） | ✅ 30 个文件解析通过；已反向验证：注入语法错误会非零退出。**不替代 xcodebuild** |
| 契约严格性（读端） | `gradle :app:testDebugUnitTest --tests 'app.avatarpin.model.*'` | ✅ 未知字段报错、禁止键清单与 schema 逐条相同 |
| 动态照片逐帧跟随（像素级） | `gradle :app:testDebugUnitTest --tests '*MotionFrameRenderTest'` | ✅ 4 项：每帧头像贴在该帧人脸（误差 <2% 画宽）、手动位置不跟随、不可靠区间仍绘制并标记、静态照片不受时间影响 |
| Android 隐私闸门（权限） | `gradle :app:testDebugUnitTest --tests '*ManifestPrivacyTest'` + `aapt2 dump permissions app-debug.apk` | ✅ 合并产物与 APK 里均无 `INTERNET`/`ACCESS_NETWORK_STATE`/`AD_ID` |

---

## 0. 蓝图第 8 节"开工清单"的落地情况

| 蓝图条目 | 落地位置 | 状态 |
| --- | --- | --- |
| 创建仓库与目录 | 本仓库（`docs/ contracts/ web/ android/ ios/ core-rust/ fixtures/ screenshots/ tools/`） | ✅ |
| SwiftUI Xcode 工程 + 相册权限描述 | `ios/AvatarPin.xcodeproj/project.pbxproj`、`ios/AvatarPin/Info.plist` | 🟡 结构由 `ios/scripts/check_project.py` 校验；**首次在 mac 上打开需配置签名 Team**，本机无 Xcode 无法执行 `xcodebuild` |
| P0 前两项：真实扩展名 / 预览与导出素材一致 | `ios/AvatarPin/Media/`、`android/.../media/MediaStoreWriter.kt`、`android/.../editor/EditorSession.kt` | 🟡 代码 + 单测；真实判定需真机 |
| Project JSON schema + 工程文件随导出保存 | `contracts/avatarpin-project.schema.json` + 两端模型 | ✅（三端读同一份示例文件） |
| Android 编辑器 + 格式探测测试 | `android/app/src/main/java/app/avatarpin/` | ✅（156 项 JVM 单测） |
| iPhone 冒烟："导出后仍是 Live Photo" | `docs/reports/IOS_DEVICE_REPORT.md`（模板） | ⬜ 需真机 |

> 关于"原型源码迁入"：蓝图引用的 `LiveAvatar-iOS-MVP.zip` 未随设计文档提供，`ios/` 是按蓝图第 5 节的责任划分**独立重写**的（见 §6 风险 1）。

## 1. 契约层（Sprint 0）

| 任务 | 交付物 | 验证 | 状态 |
| --- | --- | --- | --- |
| `AvatarPinProject.json` v1 schema（`additionalProperties: false`） | `contracts/avatarpin-project.schema.json` | `node --test contracts/tests/*.test.mjs` | ✅ |
| 禁用键清单（不得出现路径/标识符/人脸向量/生物特征模板） | schema `x-forbiddenKeys` | 契约测试（`x-forbiddenKeys` 与 schema 自身一致）+ Android `AvatarPinProjectJsonTest`（22 个键逐条断言、7 种泄漏尝试被读端拒绝、代码清单与 schema 逐条相等）+ iOS `StrictJSON` 同清单 | ✅ |
| 导出能力矩阵 | `contracts/export-capabilities.json` | 契约测试 + Android `ExportCapabilitiesTest`（断言没有任何能力被标成 `verified`） | ✅ |
| 零依赖校验器 | `contracts/validate.mjs` | `node contracts/validate.mjs <file>` | ✅ |
| 两端示例工程文件 | `contracts/examples/{still-photo,motion-photo}.AvatarPinProject.json` | 校验器回归 + 两端解码测试 | ✅ |
| 三端读同一份示例 | Android 单测读 `contracts/examples/*.json`；iOS 由 `check_project.py` 交叉校验；Web 用 `validate.mjs` | `gradle :app:testDebugUnitTest` 等 | ✅ |

## 2. Web 演示（可运行的端到端产品切片）

| 任务 | 交付物 | 验证 | 状态 |
| --- | --- | --- | --- |
| 几何内核（归一化坐标、圆形覆盖、拖动/缩放/旋转、层级、撤销） | `web/src/geometry.mjs` | `cd web && npm test` | ✅ |
| 纯函数像素合成（不透明画布、非破坏性） | `web/src/render.mjs` | 单测 + 导出 PNG 抽检 | ✅ |
| 人物列表 / 头像分配 / 自动定位 | `web/src/project.mjs`、`web/src/app.mjs` | 单测 + 截图 `screenshots/web-0*.png` | ✅ |
| 工程 JSON 导出与回读 | `web/src/project.mjs` | 单测（与 `contracts/validate.mjs` 交叉校验） | ✅ |
| 浏览器交互页面 | `web/index.html` | 人工点检 + 截图 | ✅ |

## 3. Android（标准 Motion Photo 优先）

| 任务 | 交付物 | 验证 | 状态 |
| --- | --- | --- | --- |
| Compose 工程与启动入口 | `android/`、`MainActivity.kt`、`ui/` | `gradle :app:assembleDebug` 产出 APK + `lintDebug` 通过 | ✅ |
| Motion Photo 1.0 探测（XMP / Container Directory / 传统 `MicroVideo`） | `motionphoto/MotionPhotoProbe.kt` | JVM 单测（含畸形样本） | ✅ |
| 重封装（重建 Container Directory、长度与偏移） | `motionphoto/MotionPhotoPackager.kt` | JVM 单测 + 独立解析器回读校验 | ✅ |
| 音轨无损透传（MediaExtractor → MediaMuxer，不重编码） | `motionphoto/MotionPhotoExporter.kt` | JVM 单测（自检：音轨数量与时长）+ 🟡 真机播放 | 🟡 |
| JPEG / ISO BMFF 解析（与 Rust 核心互为对照） | `motionphoto/{JpegSegments,IsoBmff}.kt` | JVM 单测 + `fixtures/` 交叉样本 | ✅ |
| 工程 JSON 手写映射（与 schema 严格一致） | `model/AvatarPinProject.kt` | JVM 单测（round-trip、禁用键、可选字段省略） | ✅ |
| 几何内核（直径=脸宽×1.15、clamp、层级、命中、避让） | `render/AvatarGeometry.kt`、`render/InteractionGeometry.kt` | 22 项 JVM 单测 | ✅ |
| 像素合成（圆形头像 + 描边，非破坏性） | `render/AvatarCompositor.kt` | 11 项 JVM 单测（像素级断言） | ✅ |
| 人脸检测（bundled ML Kit，离线） | `face/FaceDetectorService.kt` | 🟡 置信度/精度需真机回归 | 🟡 |
| 人脸轨迹模型（关键帧、插值、不跨人、用户修正优先、断档标注） | `face/FaceTrack.kt` | JVM 单测（含"单帧漏检不切人""重新捕获""不确定区间"） | ✅ |
| 视频逐帧采样 + 轨迹构建 | `media/MotionFaceTracker.kt` | 🟡 MediaCodec 解码需真机 | 🟡 |
| 编辑状态机（检测→槽位→分配→手动优先→撤销粒度） | `editor/EditorCore.kt` | 15 项 JVM 单测 | ✅ |
| 头像本地持久化（内容寻址 ref / 原子写入 / ref 白名单） | `editor/AvatarRepository.kt` | 11 项 Robolectric 单测（往返、幂等、重启、损坏、路径穿越、临时文件残留） | ✅ |
| 「继续上次编辑」会话存档（源文件副本 + 工程 JSON，原子写入、读端严格） | `editor/ProjectStore.kt` | 10 项单测（往返/覆盖/无 .tmp 残留/损坏 JSON/禁用键/缺源/超限/清空/无 meta） | ✅ |
| 头像裁切 / 占位头像 / 内容寻址 ref | `editor/AvatarStore.kt` | 8 项像素级 JVM 单测（裁切跟随人脸、占位图确定性、ref 内容寻址、贴纸外像素逐字节不变） | ✅ |
| 编辑器 UI（舞台 + 手势 + 人物列表 + 头像栏 + 动态预览 + 导出菜单） | `ui/EditorScreen.kt`、`ui/EditorViewModel.kt` | 编译 + lint；🟡 人眼检查需真机/模拟器 | 🟡 |
| 导出到相册（只 INSERT 新行、失败回滚、不覆盖原图） | `media/MediaStoreWriter.kt` | 字段/文件名安全/集合的 JVM 单测 + 🟡 真机相册可见性 | 🟡 |
| 静态照片全分辨率导出 | `editor/EditorSession.kt`（render → JPEG 95） | JVM 单测 | ✅ |
| 动态照片导出全链路 | `editor/EditorSession.exportMotion` + `motionphoto/MotionPhotoExporter.kt` | 🟡 需真机（Pixel/Google Photos 播放） | 🟡 |

## 4. iOS

| 任务 | 交付物 | 验证 | 状态 |
| --- | --- | --- | --- |
| 完整 Xcode 工程（App / Models / Render / Faces / Media / Editor / UI / Tests，24 个源文件 ~6200 行） | `ios/AvatarPin.xcodeproj`、`ios/AvatarPin/` | `python3 ios/scripts/check_project.py` → 395 项（pbxproj 真解析、scheme、文件存在、契约比对）；**本机无 Xcode，代码从未编译过** | 🟡 |
| 工程 JSON 编解码与 schema 严格一致 | `ios/AvatarPin/Models/StrictJSON.swift` | 脚本交叉校验（字段/枚举/边界/禁用键）+ 86 个 XCTest（mac 上执行） | 🟡 |
| 几何内核（与 Android/Web 同公式） | `ios/AvatarPin/Render/AvatarGeometry.swift` | 脚本逐条比对常量 + XCTest | 🟡 |
| Vision 人脸检测 + 阅读顺序 | `ios/AvatarPin/Faces/FaceDetector.swift` | 🟡 真机精度待验 | 🟡 |
| 轨迹模型与用户修正 | `ios/AvatarPin/Faces/FaceTrack.swift` | 脚本检查关键断言存在；XCTest 待 mac | 🟡 |
| Live Photo 渲染导出（`PHLivePhotoEditingContext` + 逐帧 `frameProcessor`） | `ios/AvatarPin/Media/LivePhotoExporter.swift` | 🟡 必须真机验收（D1–D9） | 🟡 |
| SwiftUI 编辑器界面 | `ios/AvatarPin/UI/EditorView.swift` | 🟡 需 Xcode 预览 | 🟡 |
| 应用图标（两端同一套视觉） | `tools/make_icon.py`、iOS `AppIcon-1024.png`、Android 矢量 adaptive icon | 静态校验（1024×1024 / 无 alpha / 文件存在）+ 变异测试 | ✅ |

## 5. Rust 格式核心

| 任务 | 交付物 | 验证 | 状态 |
| --- | --- | --- | --- |
| crate 布局（probe / xmp / jpeg / isobmff / common） | `core-rust/` | `cargo test --workspace --offline`（40 项） | ✅ |
| XMP 属性解析（含 XML 实体、命名空间前缀） | `core-rust/crates/xmp` | 单测 | ✅ |
| JPEG 段遍历（APP1 XMP、EOI 定位） | `core-rust/crates/jpeg` | 单测 | ✅ |
| ISOBMFF 顶层 box 与 `moov/mvhd|trak` 基本读取 | `core-rust/crates/isobmff` | 单测 | ✅ |
| Motion Photo 统一探测（standard / microvideo / paired） | `core-rust/crates/probe` | 单测 + `verify_fixtures` 与 `fixtures/manifest.json` 交叉校验 | ✅ |
| 与 Android 实现对照 | `fixtures/` 双端交叉测试 | Android `CrossCheckFixturesTest` + Rust `verify_fixtures` | ✅ |
| iOS/Android 静态库接入 | `core-rust/README.md` | ⬜ 未验证：本机 Rust 未安装 `aarch64-linux-android` target、SDK 内也无 NDK，交叉编译从未跑通；iOS 需 mac | 🟡 |

## 6. 已知风险与阻塞（如实记录）

1. **原型源码缺失**：蓝图引用的 `LiveAvatar-iOS-MVP.zip` 未随设计文档提供。`ios/` 是按蓝图第 5 节的责任划分独立重写的完整实现；拿到原压缩包后应做一次逐文件 diff。
2. **无 Apple 真机、无 macOS/Xcode**：iOS 侧只能做静态校验与（在 mac 上）XCTest 执行。所有"导出后仍是 Live Photo / 长按能播放 / 声音保留"的结论必须现场跑 [真机验收清单](DEVICE_TEST_CHECKLIST.md)。
3. **无 Android 真机**：ML Kit 检测质量、MediaMuxer 输出在各大相册的可见性、动态照片长按播放、音频同步都未验证；`ExportCapabilitiesTest` 强制没有任何能力被标成 `verified`。
4. **`minSdk = 29`（Android 10）**：不再向下兼容更早系统。原因：`MediaStore.IS_PENDING` 的"先占位后发布"写法、scoped storage 下的写相册、以及动态照片在相册中的可见性都要求 API 29+；支持更早系统需要额外一套 `WRITE_EXTERNAL_STORAGE` 分支，收益低于维护成本。这一取舍记录在 [ADR-0004](decisions/0004-android-minsdk-and-mediastore.md)。
5. **厂商格式（小米/vivo/OPPO/三星/Honor）**：只做探测与安全降级导出（导出为静态照片并明确提示），不宣称原生回封装。
6. **HDR / 10-bit / Dolby Vision**：在真机端到端验证前一律标注"不支持或将降级"；导出走 8-bit SDR 路径。
7. **APK 体积**：bundled ML Kit 让 debug APK 约 98 MB；release 会开启 R8 收缩，但仍需按 ABI 拆分 App Bundle 才能瘦身（未做，属发布阶段事项）。

## 7. 仓库与协作流程（GitHub）

仓库：<https://github.com/EricScottLin/avatarpin>（Public，MIT）。中文文档 + 英文标识符。

| 环节 | 落地 |
| --- | --- |
| 分支保护 | `main` 必须走 PR、必须 `CI 通过`、要求线性历史、禁 force push / 删除分支 |
| 合并方式 | 仅 squash（PR 合并后自动删分支），`main` 历史保持一条线 |
| CI | 7 个独立 job（契约 / Web / 样本 / Rust / Android / iOS 静态校验 / iOS Swift 语法解析）+ `CI 通过` 汇总 |
| Issue | bug / 功能建议 / **真机验收记录** 三个模板；标签分 `type/` `area/` `status/` `priority/` |
| PR | 模板要求「验证证据」+「六条红线自查」；没有证据不合并 |
| 安全 | 私密漏洞通道、漏洞告警与自动安全更新已开；只声明 `ACCESS_MEDIA_LOCATION` 权限 |

### 已合并的 PR（流程证据）

| PR | 内容 | CI |
| --- | --- | --- |
| [#2](https://github.com/EricScottLin/avatarpin/pull/2) | 修 Android CI：`setup-android` 卡许可证交互 → 改用 runner 预装 SDK；action 升 v5 | 全绿后合并 |
| [#12](https://github.com/EricScottLin/avatarpin/pull/12) | iOS 静态校验脚本的变异测试（9 类缺陷），并修掉脚本漏检的一处闸门 | 全绿后合并 |
| [#13](https://github.com/EricScottLin/avatarpin/pull/13) | Android 头像本地持久化（内容寻址 / 原子写入 / ref 白名单）+ 11 项单测 | 全绿后合并 |
| [#15](https://github.com/EricScottLin/avatarpin/pull/15) | iOS 真实应用图标 + 图标静态校验（含第 10 类变异） | 全绿后合并 |
| [#16](https://github.com/EricScottLin/avatarpin/pull/16) | `docs/PLAN.md` 记录 GitHub 流程与 PR 台账 | 全绿后合并 |
| [#17](https://github.com/EricScottLin/avatarpin/pull/17) | Android「继续上次编辑」（源文件副本 + 工程 JSON 存档，10 项单测） | 全绿后合并 |
| [#18](https://github.com/EricScottLin/avatarpin/pull/18) | PR 台账同步（#16/#17、关闭 #14） | 全绿后合并 |
| [#19](https://github.com/EricScottLin/avatarpin/pull/19) | Swift Linux 语法解析门禁（`swiftc -parse`，新增独立 CI job） | 全绿后合并 |

### Issue 台账（当前）

| # | 主题 | 状态 |
| --- | --- | --- |
| [#4](https://github.com/EricScottLin/avatarpin/issues/4) | 动态照片导出只按封面帧位置，逐帧跟随未接入 | 待做（需先定 ADR） |
| [#5](https://github.com/EricScottLin/avatarpin/issues/5) | iOS 首次在 macOS 编译并跑通 XCTest | 阻塞：需 macOS |
| [#7](https://github.com/EricScottLin/avatarpin/issues/7) | Rust 交叉编译到 Android/iOS 静态库未验证 | 待做 |
| [#9](https://github.com/EricScottLin/avatarpin/issues/9) | clippy 目前非阻断 | 待做 |
| [#10](https://github.com/EricScottLin/avatarpin/issues/10) | 真机验收跟踪（0 个 verified） | 阻塞：需实机 |

> 已关闭：#1（CI 失败）、#3（头像内存态）、#6（脚本变异测试）、#8（AppIcon 缺失）、#11（Swift 语法检查）、
> #14（工程文件读写）——都在对应 PR 合并后关闭。
>
> **当前总体状态**：自动化闸门全绿（契约 16 / Web 39 / Rust 40 / Android 156 / iOS 静态 404 项 +
> 变异 10/10 + Swift 语法 30 文件）；**真机验收 0 项、iOS 未编译、Rust 交叉编译未验证**——
> 这三件事分别卡在 issue #10、#5、#7，任何"能用"的结论都要等它们关掉。

## 8. 下一步（按优先级）

1. 拿到真机后执行 [真机验收清单](DEVICE_TEST_CHECKLIST.md)，填写 `docs/reports/{IOS,ANDROID}_DEVICE_REPORT.md`。
2. 在 mac 上执行 `xcodebuild test`，把 iOS 从静态校验推进到真实构建测试。
3. Android：动态照片逐帧轨迹驱动（`MotionFaceTracker` → 导出时按关键帧合成每一帧），目前导出使用封面帧位置。
4. 发布准备：ABI 拆分、R8 规则核对、隐私政策文本定稿。
5. 协作流程：随代码增长补齐 issue 模板里的复现样本约定、release 流程（tag + 变更日志 + APK/TestFlight 产物），
   以及把 macOS runner 上的 iOS 编译接进 CI（依赖 issue #5）。
