# 格式核心（Rust）

动态照片的**封装解析与重建**逻辑的跨平台实现，供 iOS / Android 通过静态库复用（MVP 阶段
两端各有 Kotlin/Swift 实现，本 crate 是"单一真相源"与交叉验证基准）。

## 结构

```text
core-rust/
  Cargo.toml              # workspace + 顶层工具 crate（examples 的宿主）
  crates/
    common/               # FormatFamily / CapabilityStatus 等共享枚举（与 contracts 词表一致）
    xmp/                  # 最小 XMP 解析：命名空间、属性、Container Directory
    jpeg/                 # JPEG 段遍历：APP1 XMP 提取、EOI 定位、主图/尾部边界
    isobmff/              # MP4/MOV 顶层 box、moov/mvhd、轨道 handler（音频是否还在）
    probe/                # 统一探测：standard / legacy MicroVideo / 错误分类
  examples/
    probe.rs              # 探测 CLI，输出 JSON（与 Android 实现交叉对照）
    verify_fixtures.rs    # 用 fixtures/manifest.json 的 expected 做门禁
```

## 约定

* **零第三方依赖**：只用 `std`，`cargo test --offline` 可在完全离线环境跑通；也便于剪裁
  到移动端静态库（`panic = "abort"`、`opt-level = "s"`）。
* **不信任输入**：所有解析器都接受任意字节，畸形数据返回 `Err`，绝不 panic
  （有截断/翻转字节的模糊测试用例）。
* **不猜测**：声明长度与真实布局不一致时直接报错，不"尽力而为"地产出半成品封装。

## 命令

```bash
cd core-rust
cargo test --workspace --offline                       # 40 项单元测试
cargo run --offline --example probe -- ../fixtures/media/*.jpg
cargo run --offline --example verify_fixtures -- ../fixtures/manifest.json
```

## 与两端实现的关系

| 能力 | Rust | Android (Kotlin) | iOS (Swift) |
| --- | --- | --- | --- |
| Motion Photo 探测 | `crates/probe` | `MotionPhotoProbe.kt` | `Media/MotionPhotoProbe.swift` |
| 重封装写入 | —（MVP 不写） | `MotionPhotoPackager.kt` | —（Live Photo 走系统 API） |
| 交叉验证样本 | 同一批 `fixtures/media/*` | 同左 | 同左 |

Android 单元测试会给每个 fixture 断言与 `fixtures/manifest.json` 完全一致的结论；
Rust 侧由 `verify_fixtures` 门禁做同样的事。两边结论不一致即失败。

## 移动端静态库（可选，后续）

`crates/*` 均可设置 `crate-type = ["lib", "staticlib"]` 交叉编译；`.cargo/config.toml` 已配置
Android NDK 链接器。iOS 需在 macOS 上用 `xcodebuild` 或 `cargo-lipo` 生成
`aarch64-apple-ios` / `aarch64-apple-ios-sim` 双架构库。**本仓库未在 CI 中构建这两端静态库**，
因此能力矩阵里标 🟡（代码就绪、待设备/待工具链）。
