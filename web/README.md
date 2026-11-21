# Web 演示（AvatarPin Demo）

浏览器端可运行的端到端切片：**在人脸处贴圆形头像 → 拖动/缩放/旋转/层级 → 导出 PNG + 工程 JSON**。
它不是最终产品（最终产品是原生双端），但它是目前唯一能在本机直接"看到效果"的实现，且与两端共享同一套几何规则与
[`contracts/avatarpin-project.schema.json`](../contracts/avatarpin-project.schema.json)。

## 运行

```bash
cd web
npm test        # Node 内置测试运行器（无第三方依赖）
npm run serve   # http://127.0.0.1:5173
```

也可以用任意静态服务器托管 `web/` 目录；`index.html` 使用 ES module，必须走 http(s)，不能直接 `file://` 打开。

## 目录

```text
web/
  index.html            # 演示页面（无依赖，手写 DOM + Canvas）
  src/geometry.mjs      # 归一化坐标、头像覆盖圆、拖动/缩放/旋转、层级、命中检测
  src/project.mjs       # 内存编辑状态 ↔ AvatarPinProject.json（含脏数据防护）
  src/render.mjs        # 纯函数像素合成：圆形 Alpha 裁切、描边、旋转、分层
  src/demoAssets.mjs    # 生成的初始演示素材（含合成人像检测结果，无需联网、无隐私数据）
  src/app.mjs           # 页面交互编排
  tests/                # node:test 单测
  scripts/render-screenshots.mjs  # 用同一套渲染内核生成截图（Node 侧复用浏览器内核代码）
```

## 设计要点

1. **同一套坐标规则**：所有几何量都是"已应用方向后的画布"归一化到 0…1；Web、iOS、Android 三端用同一公式。
2. **自动定位**：头像直径 = 脸框宽度 × `placement.auto.scale`（默认 1.15），圆心 = 脸框中心 + 偏移。
3. **人工修正优先**：拖动/缩放/旋转写入 `placement.manual`，重新检测不会覆盖。
4. **不跨人**：每个人物的头像只锚定自己的槽位；未分配头像的人绝不被自动遮盖。
5. **导出非破坏性**：合成写到新的 `ImageData`，不修改源图。
6. **纯函数渲染内核**：`renderFrame(source, project, avatarImages)` 直接可在 Node 中跑测试与出图，页面与测试共用。

## 与原生端的差异

| 能力 | Web 演示 | 原生端 |
| --- | --- | --- |
| 人脸检测 | 演示素材内置检测结果；上传图片时使用"手工框选脸"作为占位 | Vision / ML Kit 端侧检测 |
| 动态照片 | 不支持（按能力矩阵 blocked） | Live Photo / Motion Photo |
| 头像裁切 | 居中圆形裁切 | 相同规则 + 系统图片选择器 |

## 测试覆盖

* 归一化 ↔ 像素坐标、圆与画布边界钳制、最小/最大直径；
* 拖动使用"手势起点 + 位移"（不跳动）、双指缩放不改变圆心、旋转；
* 层级排序稳定性、命中检测（上层优先）；
* 渲染：圆形裁切（圆外像素完全不变）、描边颜色、旋转角点、背景 alpha 保持；
* 工程 JSON：往返一致、未分配头像的人不渲染、脏 JSON 防护、通过 `contracts/validate.mjs` 校验。
