# 参与贡献

感谢你对 AvatarPin 感兴趣。这个仓库按"正式项目"的方式运作：改动走分支 + PR，CI 绿灯才合并，
每个能力的状态都必须有证据支撑。

## 开始之前

1. 读 [README](README.md) 了解产品边界，读 [开发计划](docs/PLAN.md) 了解当前进度。
2. 读 [验收标准](docs/ACCEPTANCE.md)：它定义了什么叫"支持"。
3. 读 [ADR 目录](docs/decisions/README.md)：很多"看起来奇怪"的实现选择都有记录，不要凭直觉改。

## 三条不可谈判的约束

这三条与产品定位绑定，冲突的建议会被关闭：

| 约束 | 含义 |
| --- | --- |
| **完全离线** | 不引入网络请求、账号体系、广告/统计 SDK、远程配置、云端推理 |
| **原件只读** | 永不写回源文件；导出永远是相册里的新资源；取消/失败要清理临时文件 |
| **不做身份识别** | 只做人脸检测与同一媒体内的轨迹关联；不计算、不保存、不传输人脸向量/特征模板/姓名 |

## 环境

| 组件 | 版本 | 用途 |
| --- | --- | --- |
| Node.js | ≥ 22 | contracts / web / fixtures 的测试与校验 |
| Python | ≥ 3.10 | iOS 工程静态校验、测试样本生成 |
| JDK | 17 | Android 构建 |
| Android SDK | compileSdk 35 / minSdk 29 | Android 构建（`ANDROID_HOME`） |
| Rust | stable ≥ 1.75 | 格式核心 |
| Xcode | 16+、iOS 17 SDK | **仅 iOS 真机/模拟器验证需要**，Linux 上可用静态校验替代 |

## 闸门（与 CI 一致，提交前本地跑一遍）

```bash
# 1. 共享契约
cd contracts && node --test tests/*.test.mjs
node contracts/validate.mjs --capabilities
node contracts/validate.mjs contracts/examples/*.json

# 2. Web 演示
cd web && npm test

# 3. 测试样本
node fixtures/tools/verify_manifest.mjs fixtures/manifest.json

# 4. Rust 核心
cd core-rust && cargo test --workspace --locked && cargo fmt --check
cargo run --quiet --locked --example verify_fixtures -- ../fixtures/manifest.json

# 5. Android（无需设备）
cd android && ./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug

# 6. iOS 静态校验（Linux 可跑；不能替代 Xcode 编译）
python3 ios/scripts/check_project.py
python3 ios/scripts/test_check_project.py   # 变异测试：证明静态校验脚本真的会报错（10/10）
python3 ios/scripts/check_swift_syntax.py   # Swift 语法解析（需 swiftc；CI 上由 setup-swift 提供）
```

CI 的最终信号是 **`CI 通过`** 这个汇总 job；分支保护只要求它一个。

## 工作流

1. **先开 issue**（或认领已有 issue），说明要解决什么、怎么验证。避免"先写代码再找理由"。
2. 从 `main` 建分支：`feat/xxx`、`fix/xxx`、`docs/xxx`、`test/xxx`、`ci/xxx`。
3. 小步提交，提交信息用 [Conventional Commits](https://www.conventionalcommits.org/zh-hans/)：
   - `feat(android): 动态照片逐帧跟随`
   - `fix(contracts): 读端拒绝未知字段`
   - `docs(plan): 回填 CI 证据`
   - scope 取值：`contracts` `web` `android` `ios` `rust` `fixtures` `docs` `ci`
4. 开 PR，填完模板里的"验证证据"和"红线自查"。**没有证据的 PR 不会被合并。**
5. 等 `CI 通过` 变绿；需要时按 review 意见修改（push 新 commit，不要 force-push 覆盖讨论）。
6. 合并用 squash（保持 `main` 线性可读）；合并后删分支。

## 代码约定

- **注释写"为什么"，不写"是什么"**。尤其是那些为了某个约束而绕路的实现：把约束与后果写清楚。
- **测试要能说明"哪里坏了"**：断言消息写清期望与原因；避免 `assertTrue(result)` 这种没有信息量的断言。
- **契约优先**：几何、枚举、边界常量都不能在两端各写一份"差不多"的魔法数字，必须来自
  `contracts/avatarpin-project.schema.json`，并由测试比对。
- **文档与代码同一次提交**：改了行为就改对应文档，不要留到"以后补"。
- 语言：代码注释、文档、提交信息用中文；标识符与 API 名用英文。测试名可以用反引号写成一句话。

## 能力状态规则（最容易出错的一条）

`contracts/export-capabilities.json` 的 `status` 只有四档：`verified` / `codeReady` / `experimental` / `blocked`。

- **没有真机报告（机型 + 系统 + 相册版本 + 日期 + 输入输出格式）不得写 `verified`**。
- 真机报告模板见 [`.github/ISSUE_TEMPLATE/device_report.yml`](.github/ISSUE_TEMPLATE/device_report.yml)，
  完整记录写进 `docs/reports/`。
- Android 单测 `ExportCapabilitiesTest` 会直接让"虚假 verified"的提交变红——这是故意的。

## 隐私相关改动

涉及隐私边界（工程文件字段、权限、日志、导出元数据）的改动，PR 里必须说明：

- 新增/移除了哪些字段或权限；
- 会不会进入用户可分享的文件；
- 对应的测试在哪里（`AvatarPinProjectJsonTest`、`ManifestPrivacyTest`、`check_project.py` 等）。

## 报告安全问题

不要开公开 issue，见 [SECURITY.md](SECURITY.md)。
