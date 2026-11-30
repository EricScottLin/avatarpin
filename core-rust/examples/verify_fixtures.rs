//! 用 fixtures/manifest.json 的 `expected` 校验 Rust 探测实现。
//!
//! 这是 **Rust ↔ fixtures 的门禁**：manifest 里描述的预期结论必须由实现复现，
//! 否则 CI 失败（`node --test` 与 `cargo test` 都要跑这套）。
//!
//! 用法：`cargo run --offline --example verify_fixtures -- ../fixtures/manifest.json`

use std::path::{Path, PathBuf};

use std::process::ExitCode;

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let manifest_path = args
        .first()
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("../fixtures/manifest.json"));
    match run(&manifest_path) {
        Ok(failures) if failures.is_empty() => {
            println!("fixtures OK: manifest 与 Rust 探测结论一致");
            ExitCode::SUCCESS
        }
        Ok(failures) => {
            for failure in failures {
                eprintln!("MISMATCH {failure}");
            }
            ExitCode::FAILURE
        }
        Err(error) => {
            eprintln!("error: {error}");
            ExitCode::FAILURE
        }
    }
}

fn run(manifest_path: &Path) -> Result<Vec<String>, String> {
    let text = std::fs::read_to_string(manifest_path).map_err(|e| format!("read manifest: {e}"))?;
    let manifest = Json::parse(&text)?;
    let fixtures_root = manifest_path
        .parent()
        .ok_or("manifest has no parent dir")?
        .to_path_buf();
    let samples = manifest
        .get("samples")
        .and_then(Json::as_array)
        .ok_or("manifest.samples missing")?;
    let mut failures = Vec::new();
    for sample in samples {
        let id = sample
            .get("id")
            .and_then(Json::as_str)
            .unwrap_or("<unnamed>")
            .to_string();
        let file = sample
            .get("file")
            .and_then(Json::as_str)
            .ok_or("sample.file missing")?;
        let expected = sample.get("expected").ok_or("sample.expected missing")?;
        let path = fixtures_root.join(file);
        let data = std::fs::read(&path).map_err(|e| format!("read {path:?}: {e}"))?;
        if let Some(bytes) = sample.get("bytes").and_then(Json::as_u64) {
            if bytes != data.len() as u64 {
                failures.push(format!(
                    "{id}: byte length {} != manifest {bytes}",
                    data.len()
                ));
            }
        }
        let expects_error = expected
            .get("motionPhoto")
            .map(|v| v.as_str() == Some("error"))
            .unwrap_or(false);
        match avatarpin_probe::probe_motion_photo(&data) {
            Ok(Some(bundle)) => {
                if expects_error {
                    failures.push(format!("{id}: expected error, got {:?}", bundle.family));
                    continue;
                }
                compare(&id, &bundle, expected, &mut failures);
            }
            Ok(None) => {
                let wants_motion = expected
                    .get("motionPhoto")
                    .and_then(Json::as_bool)
                    .unwrap_or(false);
                if wants_motion {
                    failures.push(format!("{id}: expected motion photo, got plain image"));
                }
            }
            Err(error) => {
                if !expects_error {
                    failures.push(format!("{id}: unexpected probe error: {error}"));
                }
            }
        }
    }
    Ok(failures)
}

fn compare(
    id: &str,
    bundle: &avatarpin_probe::MotionBundle,
    expected: &Json,
    failures: &mut Vec<String>,
) {
    let wants_motion = expected
        .get("motionPhoto")
        .and_then(Json::as_bool)
        .unwrap_or(true);
    if !wants_motion {
        failures.push(format!("{id}: expected plain image, got motion photo"));
        return;
    }
    if let Some(family) = expected.get("family").and_then(Json::as_str) {
        if bundle.family.as_str() != family {
            failures.push(format!(
                "{id}: family {} != {family}",
                bundle.family.as_str()
            ));
        }
    }
    if let Some(duration) = expected.get("durationMs").and_then(Json::as_u64) {
        match bundle.duration_ms() {
            Some(actual) if actual == duration => {}
            other => failures.push(format!("{id}: durationMs {other:?} != {duration}")),
        }
    }
    if let Some(audio) = expected.get("hasAudio").and_then(Json::as_bool) {
        if bundle.video.has_audio != audio {
            failures.push(format!(
                "{id}: hasAudio {} != {audio}",
                bundle.video.has_audio
            ));
        }
    }
    if let Some(cover) = expected.get("coverMs").and_then(Json::as_u64) {
        if bundle.cover.cover_ms != cover {
            failures.push(format!(
                "{id}: coverMs {} != {cover}",
                bundle.cover.cover_ms
            ));
        }
    }
    if let Some(us) = expected.get("presentationUs") {
        match (us.as_u64(), bundle.cover.presentation_us) {
            (Some(want), Some(got)) if want == got => {}
            (None, None) => {}
            (want, got) => failures.push(format!("{id}: presentationUs {got:?} != {want:?}")),
        }
    }
}

/// 极简只读 JSON 值（避免给格式核心加 serde 依赖；`cargo test --offline` 可从零跑通）。
#[derive(Debug, Clone, PartialEq)]
enum Json {
    Null,
    Bool(bool),
    Number(f64),
    Str(String),
    Array(Vec<Json>),
    Object(Vec<(String, Json)>),
}

impl Json {
    fn parse(text: &str) -> Result<Json, String> {
        let mut parser = Parser {
            bytes: text.as_bytes(),
            pos: 0,
        };
        let value = parser.value()?;
        parser.skip_ws();
        if parser.pos != parser.bytes.len() {
            return Err(format!("trailing data at {}", parser.pos));
        }
        Ok(value)
    }

    fn get(&self, key: &str) -> Option<&Json> {
        match self {
            Json::Object(entries) => entries.iter().find(|(k, _)| k == key).map(|(_, v)| v),
            _ => None,
        }
    }

    fn as_str(&self) -> Option<&str> {
        match self {
            Json::Str(s) => Some(s.as_str()),
            _ => None,
        }
    }

    fn as_bool(&self) -> Option<bool> {
        match self {
            Json::Bool(b) => Some(*b),
            _ => None,
        }
    }

    fn as_u64(&self) -> Option<u64> {
        match self {
            Json::Number(n) if *n >= 0.0 && n.fract() == 0.0 => Some(*n as u64),
            _ => None,
        }
    }

    fn as_array(&self) -> Option<&[Json]> {
        match self {
            Json::Array(items) => Some(items.as_slice()),
            _ => None,
        }
    }
}

struct Parser<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl Parser<'_> {
    fn skip_ws(&mut self) {
        while let Some(&b) = self.bytes.get(self.pos) {
            if b == b' ' || b == b'\n' || b == b'\r' || b == b'\t' {
                self.pos += 1;
            } else {
                break;
            }
        }
    }

    fn value(&mut self) -> Result<Json, String> {
        self.skip_ws();
        match self.bytes.get(self.pos).copied() {
            Some(b'{') => self.object(),
            Some(b'[') => self.array(),
            Some(b'"') => self.string().map(Json::Str),
            Some(b't') => self.literal("true", Json::Bool(true)),
            Some(b'f') => self.literal("false", Json::Bool(false)),
            Some(b'n') => self.literal("null", Json::Null),
            Some(c) if c == b'-' || c.is_ascii_digit() => self.number(),
            other => Err(format!("unexpected byte {other:?} at {}", self.pos)),
        }
    }

    fn literal(&mut self, word: &str, value: Json) -> Result<Json, String> {
        if self.bytes[self.pos..].starts_with(word.as_bytes()) {
            self.pos += word.len();
            Ok(value)
        } else {
            Err(format!("bad literal at {}", self.pos))
        }
    }

    fn number(&mut self) -> Result<Json, String> {
        let start = self.pos;
        while let Some(&b) = self.bytes.get(self.pos) {
            if b.is_ascii_digit() || b == b'-' || b == b'+' || b == b'.' || b == b'e' || b == b'E' {
                self.pos += 1;
            } else {
                break;
            }
        }
        let text = std::str::from_utf8(&self.bytes[start..self.pos]).map_err(|e| e.to_string())?;
        text.parse::<f64>()
            .map(Json::Number)
            .map_err(|e| format!("bad number {text}: {e}"))
    }

    fn string(&mut self) -> Result<String, String> {
        if self.bytes.get(self.pos) != Some(&b'"') {
            return Err(format!("expected string at {}", self.pos));
        }
        self.pos += 1;
        let mut out = String::new();
        loop {
            let Some(&b) = self.bytes.get(self.pos) else {
                return Err("unterminated string".into());
            };
            match b {
                b'"' => {
                    self.pos += 1;
                    return Ok(out);
                }
                b'\\' => {
                    self.pos += 1;
                    let esc = *self.bytes.get(self.pos).ok_or("unterminated escape")?;
                    self.pos += 1;
                    match esc {
                        b'"' => out.push('"'),
                        b'\\' => out.push('\\'),
                        b'/' => out.push('/'),
                        b'b' => out.push('\u{8}'),
                        b'f' => out.push('\u{c}'),
                        b'n' => out.push('\n'),
                        b'r' => out.push('\r'),
                        b't' => out.push('\t'),
                        b'u' => {
                            let hex = self
                                .bytes
                                .get(self.pos..self.pos + 4)
                                .ok_or("bad \\u escape")?;
                            let code =
                                u32::from_str_radix(std::str::from_utf8(hex).unwrap_or(""), 16)
                                    .map_err(|e| e.to_string())?;
                            self.pos += 4;
                            out.push(char::from_u32(code).unwrap_or('\u{FFFD}'));
                        }
                        other => return Err(format!("bad escape {other:?}")),
                    }
                }
                _ => {
                    // UTF-8 多字节：直接按原字节推进到下一个 ASCII 分隔符
                    let start = self.pos;
                    while let Some(&c) = self.bytes.get(self.pos) {
                        if c == b'"' || c == b'\\' {
                            break;
                        }
                        self.pos += 1;
                    }
                    out.push_str(
                        std::str::from_utf8(&self.bytes[start..self.pos])
                            .map_err(|e| e.to_string())?,
                    );
                }
            }
        }
    }

    fn array(&mut self) -> Result<Json, String> {
        self.pos += 1; // [
        let mut items = Vec::new();
        self.skip_ws();
        if self.bytes.get(self.pos) == Some(&b']') {
            self.pos += 1;
            return Ok(Json::Array(items));
        }
        loop {
            items.push(self.value()?);
            self.skip_ws();
            match self.bytes.get(self.pos) {
                Some(b',') => self.pos += 1,
                Some(b']') => {
                    self.pos += 1;
                    return Ok(Json::Array(items));
                }
                other => return Err(format!("bad array at {} ({other:?})", self.pos)),
            }
        }
    }

    fn object(&mut self) -> Result<Json, String> {
        self.pos += 1; // {
        let mut entries = Vec::new();
        self.skip_ws();
        if self.bytes.get(self.pos) == Some(&b'}') {
            self.pos += 1;
            return Ok(Json::Object(entries));
        }
        loop {
            self.skip_ws();
            let key = self.string()?;
            self.skip_ws();
            if self.bytes.get(self.pos) != Some(&b':') {
                return Err(format!("expected ':' at {}", self.pos));
            }
            self.pos += 1;
            let value = self.value()?;
            entries.push((key, value));
            self.skip_ws();
            match self.bytes.get(self.pos) {
                Some(b',') => self.pos += 1,
                Some(b'}') => {
                    self.pos += 1;
                    return Ok(Json::Object(entries));
                }
                other => return Err(format!("bad object at {} ({other:?})", self.pos)),
            }
        }
    }
}
