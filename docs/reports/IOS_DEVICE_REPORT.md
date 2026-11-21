# iOS 真机测试报告

> 状态：**未执行**（模板）。本仓库开发环境为 Linux，无 macOS/Xcode 与 iPhone。
>
> 已完成的验证只有 **A5 静态校验**：`python3 ios/scripts/check_project.py` → `project OK`（395 项：
> pbxproj 真解析 / scheme / 文件存在 / 与 `contracts/` 逐条比对 / 无联网代码）。
> **iOS 代码从未被编译过**（A6 未执行），因此本报告第一件事是"能不能编过"，其次才是功能。
> 静态校验在 Linux 上跑，不需要在本表填结果——但请把 `git rev-parse HEAD` 与 `xcodebuild -version` 记下来。

## 基本信息

| 项 | 值 |
| --- | --- |
| 被测提交 | `（git rev-parse HEAD）` |
| 构建方式 | Xcode（记录 Xcode 版本、SDK 版本、签名 Team） |
| 机型 |  |
| 系统版本 |  |
| 测试日期 |  |
| 网络 | 飞行模式（必须） |

## 构建与测试

| 项 | 命令 | 结果 |
| --- | --- | --- |
| 编译（**首次 macOS 打开最可能出问题的一步**） | `xcodebuild -project AvatarPin.xcodeproj -scheme AvatarPin -destination 'platform=iOS Simulator,name=iPhone 15' build` | 未测 |
| 单元测试（86 个用例） | `xcodebuild test -destination 'platform=iOS Simulator,name=iPhone 15'` | 未测 |
| 静态校验（Linux 已跑） | `python3 ios/scripts/check_project.py` | ✅ `project OK`（395 项） |

> 若编译失败：把完整报错贴进"失败与缺陷"表即可——静态校验只能证明结构与契约一致，不能证明类型检查通过。

## 结果

| # | 项目 | 结果 | 证据 | 备注 |
| --- | --- | --- | --- | --- |
| I1 | 权限 | 未测 | | |
| I2 | Vision 检测 | 未测 | | |
| I3 | 自动定位与手势 | 未测 | | |
| I4 | 静态导出 | 未测 | | 必须确认不含位置信息 |
| I5 | **Live Photo 导出（核心）** | 未测 | | LIVE 角标 / 长按播放 / 声音 / 封面头像 / 逐帧不跨人 |
| I6 | 原件未变 | 未测 | | |
| I7 | 再次编辑 | 未测 | | |
| I8 | 非 Live Photo 源 | 未测 | | |
| I9 | 相册/iCloud 兼容 | 未测 | | |
| I10 | 性能 | 未测 | | 记录导出秒数 |

## 失败与缺陷

| 现象 | 复现步骤 | 日志 | 结论 |
| --- | --- | --- | --- |
| | | | |

## 结论

- 允许升级为 `verified` 的能力：
- 仍为 `codeReady` 的能力：
