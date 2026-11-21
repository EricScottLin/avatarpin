# 共享工程协议 AvatarPinProject.json

> 权威定义：`contracts/avatarpin-project.schema.json`（JSON Schema draft 2020-12）。
> 校验器：`contracts/validate.mjs`（零依赖，Node ≥ 22）。示例：`contracts/examples/`。

## 设计原则

1. **坐标系永远归一化**：所有几何量都相对于"**已应用 EXIF/视频旋转后的显示画布**"，取值 `0…1`。
   `centerX/centerY` 为圆心相对画布左上角的位置；`diameterByCanvasWidth` 为直径 / 画布宽度。
2. **只存编辑意图**：不存媒体字节、不存相册 URI、不存文件路径、不存 GPS、不存人脸向量。
3. **版本化**：首行字段 `schemaVersion` 必须为 `1`。破坏性变更才升级主版本；新增可选字段在同一版本内向后兼容。
4. **三端同构**：Android 手写 JSON 映射、iOS `Codable` + `StrictJSON`、Web 用 `contracts/validate.mjs`。三端读到**未声明字段一律报错**（schema 是 `additionalProperties: false`），写出时只写声明过的字段（保证不泄露）。详见 [兼容与演进](#兼容与演进)。

## 顶层字段

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `schemaVersion` | `1` | 协议主版本 |
| `canvas` | object | `orientation`（`up/right/down/left`）、`width`、`height`（已应用方向后的像素尺寸，用于把归一化量还原为像素） |
| `source` | object | `kind`：`photo` / `livePhoto` / `motionPhoto`；`isMotionPhoto`；`durationMs`、`coverTimestampMs`（动态照片必填） |
| `people` | array | 检测到的人物（阅读顺序），见下 |
| `stickers` | array | 手工贴纸，见下 |
| `updatedAt` | string | ISO-8601 时间，仅用于本地调试排序 |

## PersonSlot

```json
{
  "id": "5c1f2f1e-0d3a-4f5c-9d6e-2a7b3c4d5e6f",
  "displayOrder": 0,
  "coverFace": { "centerX": 0.42, "centerY": 0.38, "width": 0.12, "height": 0.16, "rotationDeg": 3.5, "confidence": 0.97 },
  "avatarRef": "local-avatar-1a2b",
  "placement": {
    "auto":   { "scale": 1.15, "offsetX": 0, "offsetY": 0, "lockedDiameter": null },
    "manual": { "scale": 1.32, "offsetX": 0.02, "offsetY": -0.01 }
  },
  "track": { /* FaceTrack，可为 null */ },
  "status": "ready"
}
```

* **默认头像直径 = 脸框宽度 × 1.15**（`placement.auto.scale = 1.15`）。
* `manual` 为 `null` 表示用户没有修正；**只要 `manual` 非空，重新检测绝不覆盖它**。
* `payload.status`：
  * `unassigned`：没有分配头像 —— **导出时这种人绝不被自动遮盖**。
  * `ready`：有头像、有可用定位（静态照片或封面清晰）。
  * `needsReview`：人脸框过小/低置信度/被裁切，需要用户确认。
  * `trackingUncertain`：动态照片某段轨迹低置信，已提示用户。
* `confidence` 只是**检测质量**，不是身份识别。

## FaceTrack

```json
{
  "interpolation": "linear",
  "source": "automatic",
  "anchorTimestampMs": 480,
  "keyframes": [
    { "timestampMs": 0,   "centerX": 0.42, "centerY": 0.38, "width": 0.12, "height": 0.16, "confidence": 0.96, "source": "automatic" },
    { "timestampMs": 900, "centerX": 0.44, "centerY": 0.37, "width": 0.13, "height": 0.17, "confidence": 0.31, "source": "userCorrection" }
  ],
  "uncertainRangesMs": [[1200, 1800]]
}
```

* 关键帧按 `timestampMs` 升序、唯一。
* `interpolation = linear`：两关键帧之间线性插值；`held`：保持前一帧（保护优先模式）。
* `uncertainRangesMs` 内的区段**不得**用于"跳到另一张脸"的自动判断，界面必须提示。
* `source = userCorrection` 的关键帧是强制点，前后自动轨迹不得穿透。

### 插值规则（两端必须一致，已由两端单测锁定）

1. `t ≤ k0.t` → 取 `k0`。
2. `t ≥ kn.t` → 取 `kn`。
3. 相邻关键帧 `a(t_a)`、`b(t_b)` 之间，令 `u = (t - t_a) / (t_b - t_a)`：
   * `linear`：`v = a + (b - a) * u`（四个几何量分别插值）
   * `held`：`v = a`
4. 采样时刻落在 `uncertainRangesMs` 内时，渲染仍使用插值结果，但状态标记为 `trackingUncertain`。

## Sticker

```json
{
  "id": "uuid",
  "avatarRef": "local-avatar-9z8y",
  "centerX": 0.72,
  "centerY": 0.61,
  "diameterByCanvasWidth": 0.18,
  "rotationDeg": -12,
  "zIndex": 0,
  "style": { "shape": "circle", "borderWidth": 0.004, "borderColor": "#FFFFFF" }
}
```

* `shape`：`circle`（MVP）或 `original`（保留头像原图矩形，可选）。
* `zIndex` 相同的顺序按 `stickers` 数组顺序，后出现的在上层。
* 动态照片中的普通贴纸**固定在画面坐标**；只有通过人物列表分配的头像才跟随。

## 旋转与顺序

* `rotationDeg` 为顺时针角度，`-180…180`。
* 人物顺序：检测框中心按 **从上到下分组（行高阈值 = 中位脸高的 0.6）→ 组内从左到右**，两端实现相同（见两端单测）。

## 兼容与演进

* **读取方遇到未声明的字段必须报错**（schema 是 `additionalProperties: false`，未知字段极可能是协议 bug 或旧版字段，静默忽略会让"贴纸丢了"这类问题无声发生）。三端实现一致：Android `AvatarPinProject.fromJson` 抛 `IllegalArgumentException`，iOS `StrictJSON` 抛 `unknownField`，Web 用 `contracts/validate.mjs` 校验时同样报错。
* 写出方只写 schema 中声明的字段；可选字段为 `null`/`0` 时**直接不写**，不写 `null` 占位。
* 前向兼容靠 `schemaVersion`：读到自己不认识的 `schemaVersion` 必须拒绝，而不是尽力解析。
* 头像二进制不进 JSON：`avatarRef` 指向应用沙盒内的本地文件。
* 若未来引入 Rust 核心作为唯一解析实现，JSON 不变，只替换解析器。
