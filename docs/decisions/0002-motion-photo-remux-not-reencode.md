# ADR-0002：动态照片采用"重封装 + 替换主图"，不重新编码视频

* 状态：已采纳
* 相关：`android/app/src/main/java/app/avatarpin/motionphoto/`

## 背景

Android Motion Photo 本质是"一张 JPEG 主图 + 内嵌一段 MP4（或 HEIC 主图 + MP4）"，通过 XMP `GCamera:MicroVideo*` 或 Container Directory 声明视频的偏移与长度。用户要求"导出后仍是动态照片，并且**声音要保留**"。

可选路径：

1. **重新编码**：解码视频 → 逐帧合成头像 → 重新编码。灵活（可以做逐帧跟随），但会：损失画质、丢掉 HDR/元数据、音频必须重新编码（同步风险）、在手机上耗时数十秒。
2. **重封装**：把视频轨（含音频轨）按音视频包原样透传复制进新的 MP4 容器，只替换 JPEG 主图，重算 Container Directory/XMP。不损失画质、音频逐字节不变、耗时 < 1 秒。

## 决定

MVP 走路径 2（重封装）。实现要点：

- 用 `MediaExtractor` 读原 MP4 的每个 sample，用 `MediaMuxer` 写入新容器（`addTrack` 复制 `MediaFormat`，`writeSampleData` 逐包透传）。
- 注意 `MediaExtractor.SAMPLE_FLAG_*` 与 `MediaCodec.BUFFER_FLAG_*` **数值不同**，必须显式翻译成 `BUFFER_FLAG_KEY_FRAME`，否则关键帧标记错位、部分播放器首帧黑屏（这个 bug 是被 lint 的 `WrongConstant` 抓到的）。
- 封装后**自检**：重新解析输出，确认音轨仍在、时长一致、若源有音轨而输出缺失则**直接报错并取消导出**，绝不静默输出无声版本。
- 所有降级（例如源音频编码不被支持）必须作为字符串一路传到 UI 显示，不允许吞掉。

## 代价

- 头像只能在**一帧**（封面的那一帧）上正确跟随；逐帧跟随需要路径 1，留作后续。
  为了让这个"后续"不至于变成一个没人知道的欠账，[`MotionFrameRenderTest`](../../android/app/src/test/java/app/avatarpin/editor/MotionFrameRenderTest.kt)
  已经把"逐帧跟随"该有的行为（跟随、手动优先、不可靠区间、静态照片不受时间影响）用合成帧钉住了；
  接入时只差"解码每一帧 → 换成 `EditorCore.atTimestamp` 的工程快照"这一步。
- 厂商私有格式（部分小米/vivo/OPPO 机型）的主图与视频耦合方式不同，只做探测 + 安全降级。

## 如何验证

JVM 单测覆盖：探测、Container Directory 重建偏移与长度、音轨透传后数量与时长、自检失败路径、以及"输入不是动态照片"的明确报错。真机部分见 [真机验收清单](../DEVICE_TEST_CHECKLIST.md)。
