# 架构决策记录（ADR）

一处取舍一篇，写清楚**背景 / 决定 / 代价 / 如何验证**。新增决策请按 `NNNN-短横线标题.md` 命名并在此登记。

| 编号 | 标题 | 状态 |
| --- | --- | --- |
| [0001](0001-shared-json-project-protocol.md) | 用共享 JSON 工程协议（而不是各端私有格式）串联三端 | 已采纳 |
| [0002](0002-motion-photo-remux-not-reencode.md) | 动态照片采用"重封装 + 替换主图"，不重新编码视频 | 已采纳 |
| [0003](0003-live-photo-via-phlivephotoeditingcontext.md) | iOS Live Photo 走 `PHLivePhotoEditingContext`，不手工拼配对资源 | 已采纳 |
| [0004](0004-android-minsdk-and-mediastore.md) | `minSdk = 29` + MediaStore 只 INSERT 新行 | 已采纳 |
| [0005](0005-rust-format-core-shared.md) | 格式核心用 Rust 双端复用，测试与样本交叉校验 | 已采纳 |
| [0006](0006-honest-capability-status.md) | 能力状态分 `verified / codeReady / experimental / blocked`，没真机证据不写"支持" | 已采纳 |
| [0007](0007-android-session-restore.md) | Android「继续上次编辑」= 私有目录存源文件副本 + 工程 JSON（原子写入、读端严格） | 已采纳 |
