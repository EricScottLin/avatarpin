# 验收标准与质量门槛

> 蓝图第 7 节的可执行版本。**本仓库区分两类验收**：
> * **自动化验收（A 类）**：Linux 上可直接跑，作为每次改动的回归闸门；
> * **真机验收（D 类）**：必须在实体设备 + 目标系统相册上人工执行，结果写入 `docs/reports/`。
>
> 没有 D 类记录的格式，界面只能显示"可尝试导入 / 导出为标准动态照片"，不得显示"原生支持"。

---

## 0. "支持"的定义（任一不满足 → 不得标为已支持）

1. 目标系统相册**识别为动态照片**（iOS：资产为 `.photoLive`；Android：Google Photos/系统相册长按可播放）；
2. 静态封面**有头像**，位置与编辑器预览一致；
3. 播放期间**每一帧**在相同位置有头像；已指定人物头像持续覆盖**对应人物**且**不跨人**；
4. 原始**音频存在且同步**；
5. 输出可**重新打开/再次编辑**，原件**字节/媒体资源未变**；
6. 失败与取消**不留**相册残留与临时文件。

---

## A 类：自动化验收闸门

| # | 检查 | 命令 | 通过条件 |
| --- | --- | --- | --- |
| A1 | 共享协议与能力矩阵 | `cd contracts && node --test tests/*.test.mjs` | ✅ 16 项通过：示例全部合法；`additionalProperties:false` 生效；能力矩阵枚举与两端一致 |
| A2 | Web 演示（几何/渲染/导出/工程 JSON） | `cd web && npm test` | ✅ 39 项通过；导出的 project JSON 通过 `contracts/validate.mjs` |
| A3 | Android JVM 单测 | `cd android && gradle :app:testDebugUnitTest --offline` | ✅ 135 项通过（探测/重封装、音轨透传与自检、轨迹、合成像素断言、编辑状态机、MediaStore 行字段） |
| A4 | Android 构建 + lint | `cd android && gradle :app:assembleDebug :app:lintDebug --offline` | ✅ `BUILD SUCCESSFUL`，产出 `app-debug.apk`；lint `abortOnError` 下零 error |
| A5 | iOS 工程静态校验 | `python3 ios/scripts/check_project.py` | ✅ `project OK`（395 项）：pbxproj 真解析、scheme 与 target 关系、源码文件存在、与 `contracts/` 逐条比对、无联网代码 |
| A6 | iOS 单元测试 | `xcodebuild -scheme AvatarPin test` | ⬜ 需 macOS：86 个 XCTest 用例已写，本机无法执行；**iOS 代码从未编译过**，以此命令为准 |
| A6b | iOS Swift 语法解析（Linux） | `python3 ios/scripts/check_swift_syntax.py` | ✅ 30 个文件通过（CI job `ios-swift-parse`）；只查语法，不查类型/API 可用性 |
| A7 | Rust 格式核心 | `cd core-rust && cargo test --workspace --offline` | ✅ 40 项通过 |
| A8 | Rust 交叉编译 | `cargo build --release --target aarch64-linux-android` | ⬜ 未执行：本机 Rust 只装了 host std（Android target 未安装）且 NDK 不在 SDK 内；此前“已验证 Android target”的说法已更正 |
| A9 | 交叉实现一致性 | `gradle :app:testDebugUnitTest --tests '*CrossCheckFixturesTest'` + `cargo run --example verify_fixtures -- ../fixtures/manifest.json` | ✅ 两侧对同一批合成样本的结论与 manifest 完全一致（`fixtures OK`） |
| A11 | Android 隐私闸门 | `aapt2 dump permissions android/app/build/outputs/apk/debug/app-debug.apk` + `gradle :app:testDebugUnitTest --tests '*ManifestPrivacyTest'` | ✅ 只声明 `ACCESS_MEDIA_LOCATION`；无 `INTERNET` / `ACCESS_NETWORK_STATE` / `AD_ID`（ML Kit 的 AAR 带进来的已用 `tools:node="remove"` 撤掉） |
| A10 | 样本 manifest | `node fixtures/tools/verify_manifest.mjs fixtures/manifest.json` | ✅ `manifest OK`：6 个合成样本，字段齐全、无隐私字段、sha256 匹配 |

## 现状（最后一次全量执行）

A1–A5、A7、A9–A11 全部通过；**A6（iOS 编译与测试）与 A8（Rust 交叉编译）本机不具备条件，标为未执行**；
D 类（真机）全部未执行。任何“动态照片真的能用”的结论都必须等 D 类记录。

## D 类：真机验收清单（摘要，完整版见 [DEVICE_TEST_CHECKLIST.md](DEVICE_TEST_CHECKLIST.md)）

| # | 检查 | 通过条件 |
| --- | --- | --- |
| D1 | 格式识别 | 正确识别来源与风险；普通图片**绝不**被伪装成动态照片 |
| D2 | 封面 | 相册静态封面有头像，坐标与编辑器一致（偏差 ≤ 画布宽度的 1%） |
| D3 | 视频 | 全程头像覆盖对应人物、不跨人；低置信段有提示或已被用户修正；方向正确 |
| D4 | 音频 | 原音频存在、音画同步；若必须转码，导出前已明确提示 |
| D5 | 元数据 | 方向、时长、帧率、拍摄时间符合预期；GPS 仅在用户明确同意时保留 |
| D6 | 相册兼容 | 目标系统相册识别、长按播放、可再次打开编辑 |
| D7 | 非破坏性 | 原资产字节/媒体资源未变；失败与取消不留半成品 |
| D8 | 性能 | 3 秒 1080p 素材在目标中端机上 30 秒内完成导出；内存峰值 ≤ 500 MB；临时空间有预检提示 |
| D9 | 隐私 | 飞行模式下除 iCloud 原片下载外全程可用；抓包无外发请求 |

## 性能基线（D8 解释）

| 场景 | 设备档位 | 目标 |
| --- | --- | --- |
| 静态 12MP 照片导出（1–4 个头像） | 中端机 | ≤ 3 秒 |
| 3 秒 1080p 动态照片导出 | 中端机 | ≤ 30 秒 |
| 人脸检测（12MP 静态） | 中端机 | ≤ 800 ms |
| 编辑器拖动帧率 | 中端机 | ≥ 50 fps |

## 回滚规则

* 任一 A 类失败：不得合并，不得发版。
* 任一 D 类关键项（D1–D7 任一）失败：该格式的"原生导出"选项必须隐藏，只能提供"标准格式"或"照片 + 视频"降级方案。
* 降级必须**显式**：界面写明"将导出为 SDR" / "音频将重新编码" / "将输出为照片 + 视频两个文件"，禁止静默降级。
