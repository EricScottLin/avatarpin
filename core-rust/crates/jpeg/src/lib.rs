//! JPEG 结构遍历：段解析、APP1 XMP 提取、EOI 定位、尾部内嵌视频边界。
//!
//! 动态照片（Motion Photo）是“标准 JPEG + 尾部 MP4”的单文件，必须精确定位：
//!
//! * 主图 P（JPEG 段，从 SOI 到 EOI）；
//! * 视频 V（EOI 之后）；
//! * 可选填充 PAD。
//!
//! 规范要求 Container Directory 的长度/偏移与真实布局一致；写入方如果沿用旧的长度
//! 或在 EOI 后追加数据而不更新 XMP，图库就会拒绝识别。本 crate 只负责*读取与测量*，
//! 写入由平台侧（Android `MotionPhotoPackager`）完成，二者用同一套边界定义。

#![forbid(unsafe_code)]

/// XMP 的 APP1 标识头（含结尾 NUL）。
pub const XMP_APP1_ID: &[u8] = b"http://ns.adobe.com/xap/1.0/\0";

/// JPEG 中的一段。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Segment {
    /// 段标识（0xE0 = APP0，0xE1 = APP1，0xDA = SOS …）。
    pub marker: u8,
    /// 段数据（不含长度字段本身）。
    pub data_offset: usize,
    pub data_length: usize,
    /// 段在文件中的完整范围（含 marker 与长度字段）。
    pub start: usize,
    pub end: usize,
}

/// JPEG 布局：主图范围、SOI/EOI 位置、所有段。
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct JpegLayout {
    pub segments: Vec<Segment>,
    /// SOI 位置（0）。
    pub soi: usize,
    /// EOI（0xFFD9）的起始位置；找不到时为 None（截断/损坏）。
    pub eoi: Option<usize>,
    /// 是否有 SOS（扫描数据开始）。
    pub has_sos: bool,
}

impl JpegLayout {
    /// 主图（SOI…EOI 含）的字节长度。
    pub fn primary_length(&self) -> Option<u64> {
        self.eoi.map(|e| (e + 2) as u64)
    }
}

fn is_soi(data: &[u8], i: usize) -> bool {
    data.get(i) == Some(&0xFF) && data.get(i + 1) == Some(&0xD8)
}

fn is_eoi(data: &[u8], i: usize) -> bool {
    data.get(i) == Some(&0xFF) && data.get(i + 1) == Some(&0xD9)
}

/// 是否为 JPEG（SOI 开头且后面有段或 SOS）。
pub fn looks_like_jpeg(data: &[u8]) -> bool {
    is_soi(data, 0) && data.len() > 4
}

/// 解析 JPEG 主图结构。遇到扫描数据后按比例扫描 EOI（不支持渐进式里的嵌套 SOI 之外的花样）。
pub fn parse(data: &[u8]) -> Result<JpegLayout, &'static str> {
    if !looks_like_jpeg(data) {
        return Err("not a jpeg");
    }
    let mut layout = JpegLayout {
        soi: 0,
        ..Default::default()
    };
    let mut i = 2usize;
    while i + 1 < data.len() {
        if data[i] != 0xFF {
            // 段之间理论上不应出现非 0xFF 字节；容忍后向前找下一个 marker
            i += 1;
            continue;
        }
        let mut marker = data[i + 1];
        // 填充 0xFF
        let mut j = i;
        while data.get(j) == Some(&0xFF) {
            j += 1;
        }
        let Some(&m) = data.get(j) else { break };
        marker = m;
        let seg_start = j - 1;
        if marker == 0xD8 {
            // 内嵌另一张 JPEG（MPO 第二图或缩略图）：跳过到其 EOI 之后
            // 主图 EOI 由 SOS 扫描后定位，这里简单跳过
            i = j + 1;
            continue;
        }
        if marker == 0xD9 {
            layout.eoi = Some(seg_start);
            return Ok(layout);
        }
        if (0xD0..=0xD7).contains(&marker) || marker == 0x01 {
            // 独立标记，无长度
            i = j + 1;
            continue;
        }
        if j + 2 >= data.len() {
            break;
        }
        let len = u16::from_be_bytes([data[j + 1], data[j + 2]]) as usize;
        if len < 2 {
            return Err("invalid segment length");
        }
        let seg_end = j + 1 + len;
        if seg_end > data.len() {
            return Err("truncated segment");
        }
        layout.segments.push(Segment {
            marker,
            data_offset: j + 3,
            data_length: len - 2,
            start: seg_start,
            end: seg_end,
        });
        if marker == 0xDA {
            // SOS：扫描到 EOI（跳过 0xFF00 填充和 RST 标记）
            layout.has_sos = true;
            let mut k = seg_end;
            while k + 1 < data.len() {
                if data[k] == 0xFF {
                    let next = data[k + 1];
                    if next == 0xD9 {
                        layout.eoi = Some(k);
                        return Ok(layout);
                    }
                    if next == 0x00 || (0xD0..=0xD7).contains(&next) {
                        k += 2;
                        continue;
                    }
                    // 遇到新的段（部分编码器在扫描后还有 APPn）：继续按段解析
                    if (0xC0..=0xFE).contains(&next) {
                        i = k;
                        layout.segments.push(Segment {
                            marker: 0,
                            data_offset: 0,
                            data_length: 0,
                            start: k,
                            end: k,
                        });
                        break;
                    }
                }
                k += 1;
            }
            if layout.eoi.is_some() {
                layout.segments.retain(|s| s.marker != 0);
                return Ok(layout);
            }
            // 没找到 EOI（截断）
            return Ok(layout);
        }
        i = seg_end;
    }
    Ok(layout)
}

/// 提取所有 APP1 段中的 XMP 数据包。
pub fn extract_xmp_payloads(data: &[u8]) -> Vec<&[u8]> {
    let Ok(layout) = parse(data) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    // 只使用主图范围内的段（EOI 之后的数据不是主图的一部分）
    let limit = layout.eoi.unwrap_or(data.len());
    for seg in &layout.segments {
        if seg.marker != 0xE1 || seg.data_offset + seg.data_length > limit {
            continue;
        }
        let payload = &data[seg.data_offset..seg.data_offset + seg.data_length];
        if let Some(rest) = payload.strip_prefix(XMP_APP1_ID) {
            out.push(rest);
        }
    }
    out
}

/// 主图与尾部数据的边界：`(primary_len, trailing_len)`。
pub fn primary_and_trailing(data: &[u8]) -> Option<(u64, u64)> {
    let layout = parse(data).ok()?;
    let primary = layout.primary_length()?;
    let total = data.len() as u64;
    if primary > total {
        return None;
    }
    Some((primary, total - primary))
}

/// 尾部数据的切片（视频 + 填充）。
pub fn trailing(data: &[u8]) -> Option<&[u8]> {
    let (primary, _) = primary_and_trailing(data)?;
    Some(&data[primary as usize..])
}

#[cfg(test)]
pub(crate) mod testutil {
    /// 造一个最小 JPEG（SOI + 若干段 + 一个极小的 SOS + EOI）。
    pub fn make_jpeg(extra_segments: &[(u8, Vec<u8>)], trailing: &[u8]) -> Vec<u8> {
        let mut out = vec![0xFF, 0xD8];
        for (marker, payload) in extra_segments {
            out.push(0xFF);
            out.push(*marker);
            let len = (payload.len() + 2) as u16;
            out.extend_from_slice(&len.to_be_bytes());
            out.extend_from_slice(payload);
        }
        // 一个尺寸极小的 SOF0、SOS，然后扫描数据
        out.extend_from_slice(&[0xFF, 0xC0, 0x00, 0x11, 0x08, 0x00, 0x10, 0x00, 0x10, 0x03,
            0x01, 0x11, 0x00, 0x02, 0x11, 0x01, 0x03, 0x11, 0x01]);
        out.extend_from_slice(&[0xFF, 0xDA, 0x00, 0x0C, 0x03, 0x01, 0x00, 0x02, 0x11, 0x03, 0x11, 0x00, 0x3F, 0x00]);
        // 扫描数据：包含 0xFF00 填充，确保定位逻辑正确
        out.extend_from_slice(&[0x12, 0x34, 0xFF, 0x00, 0x56, 0x78]);
        out.extend_from_slice(&[0xFF, 0xD9]);
        out.extend_from_slice(trailing);
        out
    }

    pub fn make_xmp_app1(xml: &str) -> Vec<u8> {
        let mut v = super::XMP_APP1_ID.to_vec();
        v.extend_from_slice(xml.as_bytes());
        v
    }
}

#[cfg(test)]
mod tests {
    use super::testutil::*;
    use super::*;

    const XMP: &str = r#"<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"><rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/" GCamera:MotionPhoto="1"/></rdf:RDF></x:xmpmeta>"#;

    #[test]
    fn detects_jpeg_signature() {
        assert!(looks_like_jpeg(&make_jpeg(&[], &[])));
        assert!(!looks_like_jpeg(b"\x89PNG\r\n\x1a\n"));
        assert!(!looks_like_jpeg(&[]));
    }

    #[test]
    fn locates_eoi_and_measures_primary_and_trailing() {
        let video = vec![0xAB; 1000];
        let jpeg = make_jpeg(&[], &video);
        let (primary, trailing_len) = primary_and_trailing(&jpeg).unwrap();
        assert_eq!(trailing_len, 1000);
        assert_eq!(&jpeg[primary as usize..], &video[..]);
        assert!(is_eoi(&jpeg, primary as usize - 2));
    }

    #[test]
    fn eoi_scan_ignores_ff00_stuffing_and_restart_markers() {
        let mut jpeg = make_jpeg(&[], &[]);
        // 去掉尾部 EOI，再构造带 RST 的扫描数据
        jpeg.truncate(jpeg.len() - 2);
        jpeg.extend_from_slice(&[0xFF, 0xD0, 0xFF, 0x00, 0xFF, 0xD9]);
        let layout = parse(&jpeg).unwrap();
        assert_eq!(layout.eoi, Some(jpeg.len() - 2));
    }

    #[test]
    fn extracts_xmp_from_app1_only() {
        let jpeg = make_jpeg(&[(0xE0, b"JFIF\0".to_vec()), (0xE1, make_xmp_app1(XMP))], &[]);
        let payloads = extract_xmp_payloads(&jpeg);
        assert_eq!(payloads.len(), 1);
        assert!(std::str::from_utf8(payloads[0]).unwrap().contains("MotionPhoto"));
    }

    #[test]
    fn ignores_app1_xmp_appended_after_eoi() {
        // 恶意/畸形：XMP 段出现在 EOI 之后（属于尾部数据），不得当作主图元数据
        let mut jpeg = make_jpeg(&[], &[]);
        jpeg.extend_from_slice(&[0xFF, 0xE1]);
        let xmp = make_xmp_app1(XMP);
        jpeg.extend_from_slice(&((xmp.len() + 2) as u16).to_be_bytes());
        jpeg.extend_from_slice(&xmp);
        assert!(extract_xmp_payloads(&jpeg).is_empty());
    }

    #[test]
    fn truncated_and_garbage_inputs_do_not_panic() {
        let full = make_jpeg(&[(0xE1, make_xmp_app1(XMP))], &vec![0u8; 100]);
        for cut in [3usize, 10, 25, 60, full.len() - 1] {
            if cut <= full.len() {
                let _ = parse(&full[..cut]);
                let _ = extract_xmp_payloads(&full[..cut]);
                let _ = primary_and_trailing(&full[..cut]);
            }
        }
        let _ = parse(&[0xFF, 0xD8, 0xFF, 0xFF, 0xFF]);
        let _ = parse(&[0xFF, 0xD8, 0xFF, 0xE1, 0x00, 0x01]);
    }

    #[test]
    fn multiple_app1_segments_keep_order() {
        let jpeg = make_jpeg(
            &[(0xE1, make_xmp_app1(XMP)), (0xE1, make_xmp_app1("<x:xmpmeta xmlns:x='adobe:ns:meta/'/>"))],
            &[],
        );
        let payloads = extract_xmp_payloads(&jpeg);
        assert_eq!(payloads.len(), 2);
        assert!(std::str::from_utf8(payloads[0]).unwrap().contains("MotionPhoto"));
    }
}
