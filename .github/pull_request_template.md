<!--
PR 标题请用 Conventional Commits 前缀，例如：
  feat(android): 动态照片逐帧跟随
  fix(contracts): 读端拒绝未知字段
  docs(plan): 回填 CI 证据
-->

## 这个 PR 做了什么

<!-- 一两句话说明动机与结果。不要复述 diff。 -->

关闭 #

## 改动类型

- [ ] `feat` 新功能
- [ ] `fix` 缺陷修复
- [ ] `docs` 文档
- [ ] `test` 测试
- [ ] `refactor` 重构（行为不变）
- [ ] `perf` 性能
- [ ] `build` / `ci` 构建与流水线
- [ ] `chore` 杂项

## 影响面

- [ ] 共享契约 `contracts/`（**会同时影响 Android / iOS / Web，必须三端同步**）
- [ ] Android
- [ ] iOS
- [ ] Web 演示
- [ ] Rust 核心
- [ ] 文档 / CI

## 验证证据

<!-- 贴出实际跑过的命令与结果，不要只写“已测试”。没有跑的部分要写清楚。 -->

```text
# 例：
$ cd contracts && node --test tests/*.test.mjs
# tests 16 / pass 16 / fail 0

$ cd android && ./gradlew :app:testDebugUnitTest
# 135 tests, 0 failures
```

未执行的闸门及原因：

## 红线自查（不满足任一条都不得合并）

- [ ] **不修改用户原件**：导出只新建文件/相册资源，绝不写回源文件
- [ ] **完全离线**：没有引入网络请求、账号、统计 SDK；APK 权限没有新增联网权限
- [ ] **不碰生物特征**：没有计算/保存/传输人脸向量、特征模板、身份识别结果
- [ ] **不泄露隐私**：工程文件、日志、错误信息都不含路径、相册标识符、经纬度
- [ ] **不静默降级**：任何降级（转码、丢声道、格式退化）都在 UI 上明确告知
- [ ] **不虚标能力**：没有把未经真机验收的能力标成 `verified` / "已验证"

## 检查清单

- [ ] 本地跑过受影响平台的闸门（见 `CONTRIBUTING.md`）
- [ ] 新增/修改的行为有测试覆盖；测试失败时能说明"哪里坏了"，而不是只报数字
- [ ] 改了 `contracts/` 的话，三端实现与示例都已同步，且 `node contracts/validate.mjs` 通过
- [ ] 改了能力矩阵的话，`status` 有真机报告支撑（否则保持 `codeReady`）
- [ ] 文档与实现一致（尤其 `docs/PLAN.md` 的进度表与 `README.md` 的能力表）
- [ ] 提交历史清晰，无临时调试代码（`println` / `DBG` / 注释掉的代码）
