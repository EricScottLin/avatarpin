# 真机测试报告

本目录存放**唯一可以证明"动态照片真的能用"的证据**。

| 文件 | 平台 | 状态 |
| --- | --- | --- |
| [ANDROID_DEVICE_REPORT.md](ANDROID_DEVICE_REPORT.md) | Android | ⬜ 模板，待真机填写 |
| [IOS_DEVICE_REPORT.md](IOS_DEVICE_REPORT.md) | iOS | ⬜ 模板，待真机填写 |

填写规则：

1. 每份报告必须写明**被测提交号**（`git rev-parse HEAD`）、机型、系统版本、相册/图库应用版本、测试日期。
2. 每一项结论都要有证据（截图路径/录屏/日志片段），不接受"看起来没问题"。
3. 只有报告里明确通过的项，才允许把 `contracts/export-capabilities.json` 中对应能力的 `status` 改成 `verified`（见 [ADR-0006](../decisions/0006-honest-capability-status.md)）。
4. 失败项不要删：记录现象、复现步骤、日志，作为后续修复的输入。
