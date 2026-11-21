# 格式研究报告：Live Photo / Motion Photo / 厂商格式

> 本文件记录**格式层面的事实与取舍**，以及本项目实际实现了什么、放弃了什么。
> 结论一律来自公开格式约定 + 本项目 `fixtures/` 合成样本的字节级验证；**没有任何一条结论来自真机拍照样本**（本环境无设备），因此凡涉及"某款相册能否播放"的判断都标注为待真机。

## 1. 一句话结论

| 平台 | 输入端 | 输出端 | 实现路径 | 状态 |
| --- | --- | --- | --- | --- |
| Android | 标准 Motion Photo 1.0（JPEG 主图 + MP4） | 动态照片（JPEG 主图替换 + 视频/音频透传重封装） | 纯 Kotlin 解析 + `MediaExtractor`/`MediaMuxer` | `codeReady`（结构层有单测，真机待验） |
| Android | 传统 `MicroVideo`（旧版 Google Camera/CameraX 写法） | 同上 | 同上（XMP 字段不同） | `codeReady` |
| Android | 厂商格式（小米/vivo/OPPO/三星/Honor 私有） | **不输出动态照片**，安全降级为静态照片并提示 | 仅探测 | `experimental` |
| iOS | iPhone 实况照片（Live Photo，照片 + MOV 配对资源） | 新的 Live Photo（新 asset） | `PHLivePhotoEditingContext` + `PHContentEditingOutput` | `codeReady`（必须真机） |
| iOS | 普通照片 | 普通照片 | `PHContentEditingOutput` / `PHAssetCreationRequest` | `codeReady` |

## 2. Android Motion Photo 1.0

### 2.1 容器布局

标准写法是**一张完整 JPEG，视频追加在 JPEG 的 EOI（`FF D9`）之后**：

```text
┌──────────────────────────────── JPEG ────────────────────────────────┐
│ SOI FF D8 │ APP0 │ APP1 (XMP) │ DQT │ SOF0 │ DHT │ SOS │ 扫描数据 │ EOI FF D9 │
└──────────────────────────────────────────────────────────────────────┘
                                                                        │
                                          ┌──────────── MP4 ───────────┴───┐
                                          │ ftyp │ moov │ mdat │（可能还有别的 box）│
                                          └────────────────────────────────┘
```

关键点：

1. **不能用 JPEG 文件长度判断主图边界**。必须用 SOI→EOI 的状态机扫段（`SOS` 之后是熵编码数据，直到遇到 `FF D9`），本项目在 `JpegSegments.kt` / `crates/jpeg` 里实现，且处理了 `FF 00` 填充与 restart marker。
2. XMP 里由 `Container:Directory` 声明每个 item 的长度与 MIME，或由 `GCamera:MicroVideo*` 三件套（`MicroVideoOffset` / `MicroVideoPresentationTimestampUs` / `MicroVideoVersion`）声明"从文件末尾倒数 N 字节是视频"。
3. **两种声明方式可能同时存在**，也可能只有一种；二者冲突时应报错而不是猜。本项目优先级：Container Directory > MicroVideo 旧字段。

### 2.2 本项目解析器关心的字段

| 来源 | 字段 | 用途 |
| --- | --- | --- |
| `Container:Directory` / `Item:Mime` | `image/jpeg`, `video/mp4` | 判定主图/视频顺序与长度 |
| `rdf:Seq` 中的 `Item:Length` | 字节长度 | 定位视频起点（`fileSize - videoLength` 或按主图长度递推） |
| `GCamera:MicroVideoOffset` | 从文件末尾倒数的偏移 | 旧格式定位 |
| `GCamera:MicroVideoPresentationTimestampUs` | 微秒 | 封面帧在视频中的时间点（决定"哪一帧是照片"） |
| `mvhd` timescale/duration + `trak` handler | `vide` / `soun` | 判定时长与是否含音轨 |

时长与音频的判定**直接读新视频的 `moov`**，而不是相信 XMP——这样即使写入方撒谎也能被发现（`MotionPhotoExporter` 的自检就是这么做的）。

### 2.3 写入策略（见 [ADR-0002](decisions/0002-motion-photo-remux-not-reencode.md)）

- 新 JPEG 主图必须与旧主图**像素尺寸和方向一致**（否则相册缩略图与视频首帧会错位）。
- 视频轨按包透传（不解码），`presentationTimestampUs` 保持原值，若原来没有该字段就**不写**（不要凭空造一个）。
- Container Directory 的 `Length` 必须按新文件实际字节数重算；本项目在打包后用独立解析器回读校验，长度/偏移/条目数与写入值不一致即失败。
- `MediaExtractor.SAMPLE_FLAG_SYNC` ≠ `MediaCodec.BUFFER_FLAG_KEY_FRAME`（数值不同，`0x1` vs `0x1` 虽看似相等，但其它 flag 数值不同），透传时必须显式翻译，否则关键帧标记错位会导致部分播放器首帧黑屏。

### 2.4 已实现的降级路径

| 情况 | 行为 |
| --- | --- |
| 不是动态照片 | 只允许导出静态照片 |
| 视频里没有视频轨 | 报错，不出成品 |
| 源有音轨、输出无音轨 | **报错并取消导出**（绝不静默输出无声版） |
| 厂商私有格式（探测到但无法安全重封装） | 导出静态照片 + 明确提示"这台机型不保证动态照片" |
| HDR/10-bit 源 | 导出为 8-bit SDR，提示"色彩可能略有变化" |

## 3. iOS Live Photo

Live Photo 不是"一个文件里塞两段内容"，而是相册里**照片资源 + 配对视频资源**的组合，由系统维护关联。判定一个 `PHAsset` 是不是 Live Photo：`asset.mediaSubtypes.contains(.photoLive)`。

实现约束（写在 [ADR-0003](decisions/0003-live-photo-via-phlivephotoeditingcontext.md)）：

- 必须走 `PHLivePhotoEditingContext`：`frameProcessor` 让我们逐帧拿到视频帧，`PHContentEditingOutput` 负责把"新照片 + 新视频"交回系统，系统自己保证配对合法。
- 手工拼 `addResource(.photo)` + `addResource(.pairedVideo)` 在 iOS 17 上极易得到一个"静止照片"，本项目不使用。
- `frameProcessor` 里的绘制必须与静态导出用**同一份几何**（归一化坐标 + 同一 clamp 规则），否则会出现"预览和导出差几像素"。

## 4. 厂商格式（探测 + 安全降级）

已知存在与标准不同的实现（部分小米、vivo、OPPO、三星、Honor 机型）：
- 视频不是追加在 EOI 之后，而是放在别的 APP 段或使用私有 box；
- 或主图是 HEIC，视频在 `HEIF` 的 item 中；
- 或使用私有 XMP 命名空间声明偏移。

本项目的策略：

1. **探测**：优先识别标准写法与旧 `MicroVideo` 写法；其它私有写法不猜，直接判为"不支持动态照片"。
2. **降级**：导出为静态照片，并在 UI 上显示具体原因（不允许静默）。
3. **不宣称兼容**：在 `contracts/export-capabilities.json` 里标 `experimental`，并在 [真机验收清单](DEVICE_TEST_CHECKLIST.md) 里列出待测机型。

> 明确不做：私有格式的写回（风险是不可逆的图片损坏）。

## 5. 编码与画质

| 项目 | 决定 | 理由 |
| --- | --- | --- |
| 静态导出 | JPEG，质量 95，全分辨率 | 与源图同尺寸，避免用户抱怨"变糊" |
| 动态照片主图 | 同一张 JPEG（产物）嵌入 | 相册缩略图就是它 |
| 视频 | 原样透传，不重编码 | 保画质、保音频、秒级完成 |
| 头像素材 | 裁成正方形后缩放到 ≤ 512px 的 RGBA | 内存与边缘质量平衡；圆形遮罩 + 1px 白色描边 |
| 颜色 | 8-bit sRGB | HDR/10-bit 支持需要真机端到端验证，MVP 不做 |

## 6. 测试与证据

| 证据类型 | 位置 |
| --- | --- |
| 合成样本（6 个，含畸形样本） | `fixtures/media/`、`fixtures/manifest.json` |
| 构造器（可重建样本） | `fixtures/tools/motioneer.py`、`make_fixtures.py` |
| Rust 独立探测实现 | `core-rust/crates/probe`、`examples/probe.rs` |
| Kotlin 独立探测实现 | `android/.../motionphoto/MotionPhotoProbe.kt` |
| 双端交叉门禁 | `fixtures/tools/verify_manifest.mjs`、`cargo run --example verify_fixtures`、Android `CrossCheckFixturesTest` |
| 重封装回读自检 | `android/.../motionphoto/MotionPhotoPackager.kt` + `MotionPhotoPackagerTest` |
| 真机 | 待填：`docs/reports/ANDROID_DEVICE_REPORT.md`、`docs/reports/IOS_DEVICE_REPORT.md` |

## 7. 参考的公开约定

- Android Motion Photo 的 XMP 命名空间：`http://ns.google.com/photos/1.0/container/`、`http://ns.google.com/photos/1.0/camera/`
- ISO/IEC 14496-12（ISOBMFF）box 结构、`moov/mvhd`、`trak/mdia/hdlr`
- ITU-T T.81（JPEG）标记段与熵编码终止
- Apple `PhotoKit` 官方文档：`PHLivePhotoEditingContext`、`PHContentEditingOutput`、`PHAssetCreationRequest`

> 未参考、未复用任何 GPL-3.0-or-later 项目的代码或资源（见蓝图第 9 节）。
