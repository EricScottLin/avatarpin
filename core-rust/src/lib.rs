//! 顶层工具 crate 的空库：真正的代码在各 `crates/*` 子 crate 里。
//!
//! 存在的目的只是给 `examples/`（`probe` 探测 CLI、`verify_fixtures` 门禁）一个归属，
//! 避免把 CLI 依赖混进能剪裁到移动端的格式核心。
#![forbid(unsafe_code)]
