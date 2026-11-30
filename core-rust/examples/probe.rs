//! 命令行探测工具：`cargo run --example probe -- <file...>`
//!
//! 输出 JSON（便于与 Android 端 `MotionPhotoProbe` 做交叉对照测试）。
use std::process::ExitCode;

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.is_empty() {
        eprintln!("usage: probe <file> [file...]");
        return ExitCode::from(2);
    }
    let mut failed = false;
    for path in args {
        let data = match std::fs::read(&path) {
            Ok(d) => d,
            Err(e) => {
                eprintln!("{path}: read error: {e}");
                failed = true;
                continue;
            }
        };
        match avatarpin_probe::probe_motion_photo(&data) {
            Ok(None) => println!("{{\"file\":{},\"motionPhoto\":false}}", quote(&path)),
            Ok(Some(b)) => {
                println!(
                    "{{\"file\":{},\"motionPhoto\":true,\"family\":\"{}\",\"image\":\"{}\",\"primaryLength\":{},\"padding\":{},\"videoOffset\":{},\"videoLength\":{},\"videoContainer\":\"{}\",\"durationMs\":{},\"hasAudio\":{},\"coverMs\":{},\"presentationUs\":{},\"trailingUnclaimed\":{},\"vendorHints\":[{}]}}",
                    quote(&path),
                    b.family.as_str(),
                    b.image_container.as_str(),
                    b.primary.length,
                    b.padding.length,
                    b.video.range.offset,
                    b.video.range.length,
                    b.video.container.as_str(),
                    b.duration_ms().map(|d| d.to_string()).unwrap_or_else(|| "null".into()),
                    b.video.has_audio,
                    b.cover.cover_ms,
                    b.cover.presentation_us.map(|v| v.to_string()).unwrap_or_else(|| "null".into()),
                    b.trailing_unclaimed,
                    b.vendor_hints.iter().map(|h| quote(h)).collect::<Vec<_>>().join(","),
                );
            }
            Err(e) => {
                println!(
                    "{{\"file\":{},\"error\":{}}}",
                    quote(&path),
                    quote(&e.to_string())
                );
                failed = true;
            }
        }
    }
    if failed {
        ExitCode::FAILURE
    } else {
        ExitCode::SUCCESS
    }
}

fn quote(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 2);
    out.push('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out.push('"');
    out
}
