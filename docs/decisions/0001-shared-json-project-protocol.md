# ADR-0001：用共享 JSON 工程协议串联三端

* 状态：已采纳
* 日期：项目初始化阶段
* 相关：[契约文档](../CONTRACTS.md)、`contracts/avatarpin-project.schema.json`

## 背景

同一个"合照贴头像"的编辑结果要在三个地方表现一致：Android 原生、iOS 原生、以及仓库内的 Web 演示（用来在没有设备时验证几何与像素合成）。如果每端各自发明数据结构，就会出现"预览位置和导出位置差几个像素""同一份工程文件 iOS 打不开"这类最难排查的问题。

## 决定

1. 工程文件 `AvatarPinProject.json` v1 是**唯一权威数据结构**，schema 放在 `contracts/`，`additionalProperties: false`（多写一个字段就是错误，避免"隐形扩展"）。
2. 几何参数全部用**归一化坐标**（0..1，相对画布），不与像素绑定；导出时按目标分辨率换算。
3. 三端都用同一份 `contracts/examples/*.json` 做解码/回读测试；Android 手写 JSON 映射（不引入 kotlinx.serialization），iOS 是手写的 `StrictJSON` 解码/编码层（不依赖 `JSONDecoder` 的宽松行为），保证"字段合不合法"完全由 schema 决定。
4. schema 里用 `x-forbiddenKeys` 显式列出**永不允许出现**的键（路径、相册 ID、经纬度、人脸向量、生物特征模板），并用测试守着。
5. **读端也严格**：`additionalProperties: false` 意味着未知字段必须报错而不是忽略（实现与三端行为见 [契约文档](../CONTRACTS.md#兼容与演进)）。Android 与 iOS 都会拒绝未知字段，并在**读取时**递归拒绝 `x-forbiddenKeys`——否则第三方生成的工程文件可以把人脸向量塞进 App 沙盒。

## 代价

- 手写 JSON 映射比注解/序列化库啰嗦，容易漏字段 → 用 round-trip 测试兜住。
- 归一化坐标带来浮点误差 → 统一 `EPSILON = 1e-4` 的 clamp 规则，并要求"圆的半径向下取整到 EPSILON 的整数倍"，宁可小一点点也不越界。

## 如何验证

`cd contracts && node --test tests/*.test.mjs`、`cd android && gradle :app:testDebugUnitTest`（内含 `AvatarPinProjectJsonTest`、`CrossCheckFixturesTest`）、`python3 ios/scripts/check_project.py`。
