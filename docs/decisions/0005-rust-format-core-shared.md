# ADR-0005：格式核心用 Rust 双端复用 + 样本交叉校验

* 状态：已采纳
* 相关：`core-rust/`、`fixtures/`

## 背景

"这是不是动态照片、视频从哪个偏移开始、多长、封面时间是多少"这类字节级判断，两端都要做，且最容易出错（差一个字节就整段解不出来）。如果 Swift 与 Kotlin 各写一份，两份实现会用同样的方式错。

## 决定

1. 用 Rust 写一个**无依赖、纯解析**的格式核心（`xmp` / `jpeg` / `isobmff` / `probe` 四个 crate），只做"读"，不做重封装。
2. Android 端另有一份独立的纯 Kotlin 实现（`motionphoto/`）：Java/Kotlin 侧无法零成本接入 Rust（需要 JNI + NDK 构建），而探测逻辑本身只有几百行。**两份实现互为对照**：用同一批 `fixtures/media/*` 交叉验证，任何一边行为不同都会被测出来。
3. 样本全部是**合成**出来的（`fixtures/tools/make_fixtures.py` + `motioneer.py`），`fixtures/manifest.json` 记录每个样本的期望探测结果，Rust 与 Android 都读它。
4. Rust 核心定位为"命令行工具 + 未来的 iOS/Android 共享静态库"；MVP 阶段不强行上 JNI。

## 代价

- 存在两份探测实现（Kotlin/Rust）需要同步维护；交叉测试是唯一保障。
- Rust 交叉编译到 iOS 需要 mac，目前只验证了 Android target。

## 如何验证

`cd core-rust && cargo test --workspace --offline`、`cargo run --offline --quiet --example verify_fixtures -- ../fixtures/manifest.json`、`node fixtures/tools/verify_manifest.mjs fixtures/manifest.json`、Android `CrossCheckFixturesTest`。
