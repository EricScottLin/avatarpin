# 头像贴 · iOS 端（AvatarPin iOS）

iOS 17+ / Xcode 16 原生客户端。**完全离线**：不联网、不注册、不上传；
原图只读，导出永远是相册里的**新照片/新实况照片**。

本目录是一个可以直接双击打开的 Xcode 工程。但因为开发环境通常没有 macOS，
所以本工程同时提供了**不依赖 Xcode 的静态校验**（见下文"没有 Xcode 时怎么验收"），
它会把工程结构、构建配置、Scheme、模型代码与 `contracts/` 逐条比对。

---

## 1. 打开与构建

```bash
cd ios
open AvatarPin.xcodeproj          # 或在 Xcode 里 File > Open… 选择该目录
```

- 工程：`AvatarPin.xcodeproj`（`objectVersion = 77`，需要 Xcode 16 及以上；更低版本请升级 Xcode）
- 共享 Scheme：`AvatarPin`（已提交到 `xcshareddata/xcschemes/`，无需手动创建）
- Target：
  - `AvatarPin`：App，iOS 17.0+，iPhone + iPad，`SWIFT_VERSION = 5.0`（可在 Xcode 里改 6.0 并用严格并发检查）
  - `AvatarPinTests`：XCTest 单元测试，`TEST_HOST` 指向 App
- 签名：`CODE_SIGN_STYLE = Automatic`，`DEVELOPMENT_TEAM` 留空 —— 首次构建时请在
  *Signing & Capabilities* 里选择你自己的 Team，否则会报没有签名证书。
- Bundle ID：`app.avatarpin.ios` / 测试 `app.avatarpin.ios.tests`（可自行修改）

构建与测试：

```bash
xcodebuild -project AvatarPin.xcodeproj -scheme AvatarPin \
  -destination 'platform=iOS Simulator,name=iPhone 15' build

xcodebuild -project AvatarPin.xcodeproj -scheme AvatarPin \
  -destination 'platform=iOS Simulator,name=iPhone 15' test
```

真机运行：`xcodebuild -destination 'generic/platform=iOS'` 或在 Xcode 里选设备直接 Run。
**实况照片导入/导出、Vision 检测精度只能在真机验证**（见第 5 节）。

---

## 2. 目录结构

```
ios/
├─ AvatarPin.xcodeproj/
│  ├─ project.pbxproj                     # 手写，使用 Xcode 16 的文件系统同步组
│  └─ xcshareddata/xcschemes/AvatarPin.xcscheme
├─ AvatarPin/
│  ├─ App/AvatarPinApp.swift              # @main，无网络/无账号/无统计的初始化
│  ├─ Models/                             # 契约的唯一实现（严格 JSON，未知字段直接失败）
│  │  ├─ StrictJSON.swift                 # 解析原语 + 边界常量 + 禁用字段清单
│  │  ├─ Canvas.swift                     # canvas / source
│  │  ├─ Placement.swift                  # auto / manual / style / 状态枚举
│  │  ├─ FaceTrack.swift                  # keyframe / faceTrack
│  │  ├─ PersonSlot.swift                 # personSlot / sticker
│  │  └─ AvatarPinProject.swift           # 顶层文档 + 编解码入口
│  ├─ Render/
│  │  ├─ AvatarGeometry.swift             # 直径公式、夹取、阅读顺序、手势几何、命中测试
│  │  ├─ AvatarCompositor.swift           # 图层、裁剪、合成（静态图 + 逐帧）
│  │  └─ OverlayRenderer.swift            # 预览/导出帧的 UIImage ↔ CGImage 桥
│  ├─ Faces/
│  │  ├─ FaceDetector.swift               # Vision 人脸检测（单人脸框）
│  │  └─ FaceTrack.swift                  # 跨帧关联：不跨脸、跳变拦截、不可靠区间
│  ├─ Media/
│  │  ├─ ImageLoader.swift                # 有向解码/降采样
│  │  ├─ PhotoLibraryService.swift        # 权限、探测、配对视频、写新资源
│  │  ├─ MotionFaceSampler.swift          # 实况照片抽帧检测
│  │  ├─ StickerRenderContext.swift       # 导出前的头像素材完整性闸门
│  │  ├─ LivePhotoExporter.swift          # 逐帧合成 → 新实况照片；静态图导出
│  │  └─ ExportCapabilities.swift         # 能力表镜像（status = codeReady）
│  ├─ Editor/
│  │  ├─ EditorCore.swift                 # 纯函数编辑逻辑（人物槽位、合并、关键帧）
│  │  ├─ UndoStack.swift                  # 快照撤销/重做
│  │  ├─ AvatarStore.swift                # 头像素材本地存储（无元数据 PNG）
│  │  ├─ EditorSession.swift              # 打开/导出流程编排
│  │  └─ EditorViewModel.swift            # @MainActor 状态与手势
│  ├─ UI/EditorView.swift                 # SwiftUI 主界面
│  ├─ Info.plist                          # 相册权限文案（中文）
│  └─ Resources/Assets.xcassets/          # AppIcon（1024 图由 tools/make_icon.py 生成）、AccentColor
├─ AvatarPinTests/                        # 6 个 XCTest 文件，86 个用例
│  ├─ ProjectSchemaTests.swift            # 直接读 contracts/examples 做往返
│  ├─ AvatarGeometryTests.swift
│  ├─ EditorCoreTests.swift
│  ├─ AvatarCompositorTests.swift
│  ├─ FaceTrackTests.swift
│  └─ ExportCapabilitiesTests.swift
├─ scripts/check_project.py               # 无 Xcode 的验收脚本（见第 3 节）
└─ README.md
```

工程使用 `PBXFileSystemSynchronizedRootGroup`（Xcode 16 的"同步文件夹"），
也就是说 `AvatarPin/` 与 `AvatarPinTests/` 下**新增 .swift 文件会自动加入编译**，
不需要手动改 `project.pbxproj`。`AvatarPin/Info.plist` 通过 exception set 排除在资源拷贝之外
（它由 `INFOPLIST_FILE` 引用，不能再当资源复制一次）。

---

## 3. 没有 Xcode 时怎么验收

```bash
python3 ios/scripts/check_project.py            # 通过时只打印一行 project OK
python3 ios/scripts/check_project.py --verbose  # 逐项打印
```

它只依赖 Python 3 标准库（含 `plistlib`、`struct`），会做 400+ 项检查，失败时以非零状态退出并列出问题：

1. **工程结构**：解析 `project.pbxproj`（自带的 OpenStep plist 解析器，不是正则），
   校验 `objectVersion`、section 齐备、UUID 唯一、**所有引用都指向存在的对象**、
   两个 target 各自的 Sources/Frameworks/Resources 阶段、Debug/Release 配置、同步组绑定、
   以及每个 `PBXFileReference` 指向的文件真实存在。
2. **源码布局**：必备文件逐个存在；所有 Swift 文件里不得出现本机绝对路径、
   不得出现 `URLSession` 等联网代码、不得出现第三方依赖。
3. **Scheme**：可被 XML 解析，`BlueprintIdentifier` 都能在 pbxproj 里找到对应 target，
   TestAction 确实包含测试 target（否则 `xcodebuild test` 什么也不跑）。
4. **Info.plist**：两条相册权限文案都在、是中文、且写明"不修改原图/不上传"；
   启动配置、屏幕方向齐备；`Info.plist` 确实被排除出资源拷贝。
5. **契约一致性（重点）**：从 Swift 源码里**抽取值**再与 `contracts/` 比对，不是比对注释：
   - JSON 字段名（来自各模型的解码白名单 `static let keys` 与编码字面量）⊆ schema，
     且 schema 里的关键字段都被实现；
   - 7 组枚举（orientation/kind/formatFamily/status/interpolation/source/shape）逐值相等；
   - 20 组数值边界（0.06/0.45、0.5/3、±180、0…1、1/20000、64/128/512 等）与 schema 的
     `minimum/maximum/maxItems/maxLength` 相等（**会展开 `$ref`**，否则这些检查会空转）；
   - `forbiddenKeys` 与 schema 的 `x-forbiddenKeys` 逐项相等，且禁用字段没有被当作 JSON key 写出；
   - `contracts/examples/*.AvatarPinProject.json` 里的每个 key 都在 schema 里、
     `schemaVersion == 1`、不含身份信息、`avatarRef` 都是不透明本地引用；
   - `ExportCapabilities` 与 `contracts/export-capabilities.json` 的 `platforms.ios` 一致
     （能力 id、status、userCopy、requires、不支持项）。
6. **关键系统 API 用法**：`PHLivePhotoEditingContext(photoURL:videoURL:)`、
   `saveLivePhoto(to:options:)`、配对视频原样使用、`PHAssetCreationRequest` 新建资源、
   Vision 请求、`PhotosPicker`、`MagnifyGesture`、界面隐私文案等。
7. **测试覆盖**：用例数量、禁止 `XCTSkip` 掩盖缺失，并核对"契约往返/禁用字段/直径公式/
   跨人不串/缺素材拦截/能力表无 verified/只改圆内像素"等关键断言真的存在。

这个脚本**不能替代编译**：它能证明"工程结构正确、模型与契约一致、关键 API 用法正确"，
不能证明"能过类型检查"。第一次在 macOS 上打开时仍可能遇到编译错误——请以 `xcodebuild` 为准。

### 校验脚本自己也有测试

一个恒真的检查脚本比没有检查更危险。所以 `ios/scripts/test_check_project.py` 会对它做
**变异测试**：把 `ios/` 与 `contracts/` 复制到临时目录，逐类注入真实缺陷，断言脚本必须报错：

```bash
python3 ios/scripts/test_check_project.py            # 期望：变异检出 10/10，PASS
```

当前覆盖 10 类缺陷：模型多声明 schema 没有的 key、直径上限被放宽、枚举缺值、
`forbiddenKeys` 漏项、pbxproj 悬空引用、源码出现 `URLSession`、能力被标成 `verified`、
测试文件被删、AppIcon 图片缺失、缺素材闸门被移除。

### 语法解析（Linux 可跑，非编译）

```bash
python3 ios/scripts/check_swift_syntax.py --verbose     # 需要 PATH 里有 swiftc，或设置 SWIFTC=...
```

Swift 官方提供 Linux 工具链；`swiftc -parse` 不做类型检查、不解析 `import`，因此不需要
UIKit/SwiftUI，能在 Linux 上抓出**语法级**错误（漏括号、错关键字、坏的字符串插值等）。
CI 的 `ios-swift-parse` job 会在每个 PR 上跑它。

**边界必须说清**：它不能替代 `xcodebuild`——类型错误、API 误用、`@available` 可用性、
协议一致性都检查不到。iOS 是否"能编译"仍只有 macOS 能回答（issue #5）。

逐文件解析而不是一次传全部：仓库里存在两个同名文件（`Faces/FaceTrack.swift` 与
`Models/FaceTrack.swift`），一次传多个会让 swiftc 以 "filename used twice" 报错。

这个测试抓到过一个真实盲点：脚本原本只检查"文件里出现过 `missingAvatarImages`"，
删掉实况导出的那道闸门后仍会通过（静态导出的同名字符串还在）。现在改成分别统计两道闸门。
另外，如果将来有人把某项检查改松（例如 `guard_count >= 2` 改成 `>= 0`），这个测试会立刻变红。

---

## 4. 隐私与安全设计（不可回退）

| 约束 | 实现位置 | 说明 |
| --- | --- | --- |
| 不修改原图 | `LivePhotoExporter` / `PhotoLibraryService` | 只 `PHAssetCreationRequest` 新建资源；从不设置 `contentEditingOutput` |
| 不保存相册标识符 | `Models/StrictJSON.swift` | `assetIdentifier`/`path`/`gps`/`name` 等 23 个键在 `forbiddenKeys` 里，编码末尾再递归扫一遍 |
| 头像引用不可反查 | `validateLocalRef` | 只允许 `local-*`/`uuid:*`/`asset:<数字>`，显式拒绝 `file://`、`ph://`、`/` |
| 头像文件无元数据 | `AvatarStore.persist` | 重新绘制成 PNG 再落盘，剥离 EXIF/GPS |
| 完全离线 | `check_project.py` | 源码里出现 `URLSession` 直接判失败 |
| 不显示姓名 | `EditorViewModel.personLabel` | 只显示"第 N 个人"，不做人脸身份识别 |

编辑器里的照片只通过 `PhotosPicker` 取（不需要整库读取权限），写入相册才请求
`NSPhotoLibraryAddUsageDescription`。

---

## 5. 能力状态与真机验收清单

`contracts/export-capabilities.json` 规定 iOS 端所有能力状态为 `codeReady`
（代码就绪、**未经真机验证**），`ExportCapabilities.hasVerifiedCapability` 恒为 `false`，
`check_project.py` 会在出现任何 `verified` 时失败。因此：

- 可以**宣传**："本地处理、不修改原图、可导出静态图/实况照片"
- **不能**宣传："已验证""已测试通过"

下面这些点全部处于 **待真机验收** 状态，必须在真机上逐条确认：（对应 `docs/ACCEPTANCE.md` D 类，报告写到 `docs/reports/IOS_DEVICE_REPORT.md`）：

| # | 待验证点 | 关注什么 |
| --- | --- | --- |
| D1 | iPhone 实况照片导入 | `PHAssetResource.pairedVideo` 能否取到、`probe` 是否识别为 `appleLivePhoto` |
| D2 | 实况照片导出（新资源） | 相册里是**新**实况照片、能长按播放、原资产不变、有声音 |
| D3 | 逐帧合成一致性 | 播放时头像是否跟脸、有没有抖动/闪烁、首帧与封面是否一致 |
| D4 | 色彩与方向 | 导出图颜色是否偏移（P3/sRGB）、旋转 90° 的照片方向是否正确 |
| D5 | HEIC 源 | HEIC 封面的实况照片能否正常保存为新资源 |
| D6 | 大图与内存 | 4000px+ 或 48MP 照片在旧机型上会不会 OOM（`previewMaxSide = 1440`） |
| D7 | Vision 精度 | 侧脸/遮挡/小脸是否漏检，`needsReview` 是否按预期出现 |
| D8 | 权限被拒 | 拒绝相册权限时不崩溃、给出中文提示、仍可编辑 |
| D9 | 中断与返回 | 导出中切后台/杀进程后，临时文件是否清理、相册里有没有半成品 |

原型/模拟器上能验证的部分：编译、单元测试、`PhotosPicker` 交互、静态图导出到模拟器相册、
手势（拖动/双指缩放/旋转/撤销）、工程 JSON 导出与再导入。

---

## 6. 单元测试

```bash
xcodebuild -project AvatarPin.xcodeproj -scheme AvatarPin \
  -destination 'platform=iOS Simulator,name=iPhone 15' test
```

`ProjectSchemaTests` 直接读取仓库里的 `contracts/examples/*.AvatarPinProject.json`
（在工程里以 `Test Resources` 分组引用），所以**契约一改，测试立刻会红**。
如果测试文件被移动导致找不到夹具，测试会明确 **fail（而不是 skip）**，
并提示期望路径 —— 这样契约漂移不会被悄悄忽略。

测试重点（不是行覆盖率，而是"错了一定会红"）：
直径公式与夹取、手动优先于自动、小脸/低置信度 → `needsReview`、
跨帧不串人（人脸跳变必须留痕或断开）、缺头像素材时**拒绝导出**（不能导出半成品）、
圆外像素一个都不动、能力表里没有 `verified`。

---

## 7. 已知限制

- 只做**单人脸框**检测，不做人脸识别/身份聚类；"是不是同一个人"用几何启发式
  （`EditorCore.isProbablySamePerson`：距离 ≤ 2×平均脸宽且面积变化 ≤ 50%），
  因此重排/转身场景需要用户手动纠正。
- `AvatarGeometry` 固定支持 `shape = circle`（`original` 已在契约里预留，UI 暂未开放）。
- 标准 Motion Photo（Android 侧）在 iOS 上只按静态图处理，导出为静态 JPEG；
  跨端工程互转被明确列为 `blocked`，UI 不提供入口。
- AppIcon 由 `tools/make_icon.py` 生成（1024×1024、RGB 无 alpha，与 Android 自适应图标同一套视觉）；改配色时两端要一起改。
- 没有 UI 测试 target（`UITests`），交互回归靠人工。
- 界面文案目前是中文硬编码，未做 `Localizable.strings` / String Catalog。

---

## 8. 契约口径（已统一）

`contracts/avatarpin-project.schema.json` 是 `additionalProperties: false`，因此三端的读取行为一致：
**未知字段一律报错**，不是忽略。本工程实现为 `ProjectCodingError.unknownField`；
Android 端对应 `AvatarPinProject.requireDeclaredKeys`；[`docs/CONTRACTS.md`](../docs/CONTRACTS.md)
的"兼容与演进"一节已改为同样口径，并说明可选字段为 `null`/`0` 时直接不写。

禁用键（`x-forbiddenKeys`，22 条）也在**读取**时递归检查，而不只是在写出时过滤：
第三方或旧版本产生的工程文件如果夹带 `faceVector` / `latitude` / `phAssetId`，会被直接拒绝，
不会落进 App 沙盒。
