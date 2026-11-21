# ADR-0006：能力状态四档制，没有真机证据不写"支持"

* 状态：已采纳
* 相关：`contracts/export-capabilities.json`、`docs/ACCEPTANCE.md`

## 背景

动态照片这类能力的"支持"只有在真机上跑过才能确认（相册是否识别、长按是否播放、声音是否同步、能否被再次编辑）。在 Linux CI 上"编译通过 + 单测通过"和"用户拿到手机上真的能用"之间差着很远。项目文档一旦把两者混为一谈，后面所有"兼容性结论"都会失真。

## 决定

能力状态只允许四个离散值：

| 状态 | 含义 | 允许出现在文档里的措辞 |
| --- | --- | --- |
| `verified` | 有**具体机型 + 系统版本 + 相册版本 + 日期**的真机记录 | "已验证（设备）" |
| `codeReady` | 代码完成、自动化测试覆盖结构层 | "代码完成，待真机验收" |
| `experimental` | 有已知限制/降级路径 | "可用但会降级，原因：…" |
| `blocked` | 已知不可用 | "不支持，原因：…" |

规则：

1. 能力矩阵 `contracts/export-capabilities.json` 里的任何一项，**没有真机记录就不能是 `verified`**，并且由 Android 单测 `ExportCapabilitiesTest` 自动守着这条。
2. 每一份真机记录必须写到 `docs/reports/*_DEVICE_REPORT.md`，注明机型/系统/相册版本/日期/输入输出格式。
3. 降级不允许静默：从底层到 UI 一路用字符串传递，最终显示给用户。

## 现状（会被时间打脸的部分，所以要写在这里）

截至最后一次全量验证，`contracts/export-capabilities.json` 里**没有任何一项是 `verified`**，包括：

* Android `standard-motion-photo-1.0-out` / `android-still-out`（`codeReady`）：MediaMuxer/MediaStore 的输出只在 JVM 单测层面被验证（含音轨自检），相册可见性、长按播放、音画同步都没在真机上看过；
* iOS `apple-live-photo-new-asset`（`codeReady`）：本机无 macOS，**代码从未编译过**，连编译这一关都要等 mac；
* `vendor-paired-files`（`experimental`）：厂商格式只做探测与安全降级，不宣称原生回封装；
* `xiaomi-native-out` / `vivo-native-out`（`blocked`）：明确不支持的格式也必须显式声明，UI 不提供入口。

另外，**逐帧轨迹跟随**尚未进入能力矩阵：Android 端导出目前用封面帧的位置合成整段，
轨迹模型（`MotionFaceTracker`）已就绪但未接入逐帧；iOS 端 `frameProcessor` 已按时间插值。
接入后要新增一条能力项，并按本 ADR 的规则先给 `codeReady`。

## 代价

- 文档读起来"没那么漂亮"：大量 🟡。这正是目的。
- 每次声称某能力可用，都要附带证据路径。

## 如何验证

`grep -c '"verified"' contracts/export-capabilities.json` 应为 0（当前如此）；`gradle :app:testDebugUnitTest --tests 'app.avatarpin.export.ExportCapabilitiesTest'`。
