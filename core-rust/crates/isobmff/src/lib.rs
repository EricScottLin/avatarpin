//! ISO BMFF（MP4/MOV）顶层 box 遍历与少量关键字段读取。
//!
//! 用于：
//! * 判断内嵌视频是否为可播放的 MP4（`ftyp` + `moov` + `mdat`）；
//! * 读取 `moov/mvhd` 的时长与时间基；
//! * 识别 `moov/trak` 的处理器类型（视频/音频），用于核对“音频仍在”；
//! * 识别 HEIC/AVIF 的动态照片资源（顶层 `mpvd` box）。
//!
//! 这是只读、容错的解析：未知 box 直接跳过，尺寸非法即停止，不 panic。

#![forbid(unsafe_code)]

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BoxHeader {
    pub kind: [u8; 4],
    pub start: usize,
    pub header_size: usize,
    pub size: u64,
}

impl BoxHeader {
    /// 数据区（不含 box 头）在文件中的范围。
    pub fn data_range(&self) -> (usize, usize) {
        let start = self.start + self.header_size;
        let end = (self.start as u64 + self.size) as usize;
        (start, end)
    }

    pub fn kind_str(&self) -> String {
        String::from_utf8_lossy(&self.kind).to_string()
    }
}

/// 读取一个 box 头；`limit` 是父 box 的结束位置。
pub fn read_box_header(data: &[u8], offset: usize, limit: usize) -> Option<BoxHeader> {
    if offset + 8 > limit || limit > data.len() {
        return None;
    }
    let size32 = u32::from_be_bytes(data[offset..offset + 4].try_into().ok()?) as u64;
    let kind: [u8; 4] = data[offset + 4..offset + 8].try_into().ok()?;
    let (size, header_size) = match size32 {
        0 => ((limit - offset) as u64, 8), // 延伸到父容器末尾
        1 => {
            if offset + 16 > limit {
                return None;
            }
            let size64 = u64::from_be_bytes(data[offset + 8..offset + 16].try_into().ok()?);
            (size64, 16)
        }
        n => (n, 8),
    };
    if size < header_size as u64 {
        return None;
    }
    if offset as u64 + size > limit as u64 {
        return None;
    }
    Some(BoxHeader {
        kind,
        start: offset,
        header_size,
        size,
    })
}

/// 遍历某个范围内的顶层 box。
pub fn iterate(data: &[u8], start: usize, end: usize) -> Vec<BoxHeader> {
    let mut out = Vec::new();
    let limit = end.min(data.len());
    let mut offset = start;
    while offset + 8 <= limit {
        match read_box_header(data, offset, limit) {
            Some(header) => {
                offset = header.start + header.size as usize;
                out.push(header);
            }
            None => break,
        }
    }
    out
}

/// 顶层 box 列表。
pub fn top_level_boxes(data: &[u8]) -> Vec<BoxHeader> {
    iterate(data, 0, data.len())
}

/// 判断是否像 MP4/MOV：第一个 box 是 `ftyp` 或者存在 `moov`/`mdat`。
pub fn looks_like_isobmff(data: &[u8]) -> bool {
    let boxes = top_level_boxes(data);
    if boxes.is_empty() {
        return false;
    }
    let has_ftyp = boxes.iter().any(|b| &b.kind == b"ftyp");
    let has_moov = boxes.iter().any(|b| &b.kind == b"moov");
    let has_mdat = boxes.iter().any(|b| &b.kind == b"mdat");
    has_moov && (has_ftyp || has_mdat)
}

/// `ftyp` 主品牌（例如 `isom`、`mp42`、`qt  `）。
pub fn major_brand(data: &[u8]) -> Option<String> {
    let ftyp = top_level_boxes(data)
        .into_iter()
        .find(|b| &b.kind == b"ftyp")?;
    let (s, e) = ftyp.data_range();
    if e - s < 4 {
        return None;
    }
    Some(String::from_utf8_lossy(&data[s..s + 4]).to_string())
}

/// `mvhd` 信息：`(timescale, duration_units)`，以及换算后的时长（毫秒）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct MovieHeader {
    pub timescale: u32,
    /// version 0 是 32 位，version 1 是 64 位；这里统一为 u64。
    pub duration: u64,
}

impl MovieHeader {
    pub fn duration_ms(&self) -> Option<u64> {
        if self.timescale == 0 {
            return None;
        }
        Some(self.duration.saturating_mul(1000) / self.timescale as u64)
    }
}

/// 读取 `moov/mvhd`。
pub fn movie_header(data: &[u8]) -> Option<MovieHeader> {
    let moov = top_level_boxes(data)
        .into_iter()
        .find(|b| &b.kind == b"moov")?;
    let (ms, me) = moov.data_range();
    let mvhd = iterate(data, ms, me)
        .into_iter()
        .find(|b| &b.kind == b"mvhd")?;
    let (s, e) = mvhd.data_range();
    if e - s < 20 {
        return None;
    }
    let version = data[s];
    match version {
        0 => {
            let timescale = u32::from_be_bytes(data[s + 12..s + 16].try_into().ok()?);
            let duration = u32::from_be_bytes(data[s + 16..s + 20].try_into().ok()?) as u64;
            Some(MovieHeader {
                timescale,
                duration,
            })
        }
        1 => {
            if e - s < 32 {
                return None;
            }
            let timescale = u32::from_be_bytes(data[s + 20..s + 24].try_into().ok()?);
            let duration = u64::from_be_bytes(data[s + 24..s + 32].try_into().ok()?);
            Some(MovieHeader {
                timescale,
                duration,
            })
        }
        _ => None,
    }
}

/// 轨道处理器类型（`hdlr` 的 handler_type）：`vide` / `soun` / `meta` …
pub fn track_handlers(data: &[u8]) -> Vec<String> {
    let Some(moov) = top_level_boxes(data)
        .into_iter()
        .find(|b| &b.kind == b"moov")
    else {
        return Vec::new();
    };
    let (ms, me) = moov.data_range();
    let mut out = Vec::new();
    for trak in iterate(data, ms, me)
        .into_iter()
        .filter(|b| &b.kind == b"trak")
    {
        let (ts, te) = trak.data_range();
        let Some(mdia) = iterate(data, ts, te)
            .into_iter()
            .find(|b| &b.kind == b"mdia")
        else {
            continue;
        };
        let (ds, de) = mdia.data_range();
        let Some(hdlr) = iterate(data, ds, de)
            .into_iter()
            .find(|b| &b.kind == b"hdlr")
        else {
            continue;
        };
        let (s, e) = hdlr.data_range();
        if e - s >= 12 {
            out.push(String::from_utf8_lossy(&data[s + 8..s + 12]).to_string());
        }
    }
    out
}

/// 是否含音频轨（“原始声音仍存在”的机器检查）。
pub fn has_audio_track(data: &[u8]) -> bool {
    track_handlers(data).iter().any(|h| h == "soun")
}

/// HEIC/AVIF 动态照片的 `mpvd` box（顶层）。
pub fn has_mpvd_box(data: &[u8]) -> bool {
    top_level_boxes(data).iter().any(|b| &b.kind == b"mpvd")
}

#[cfg(test)]
pub(crate) mod testutil {
    /// 构造 box：`size + kind + payload`。
    pub fn bx(kind: &[u8; 4], payload: &[u8]) -> Vec<u8> {
        let mut v = ((payload.len() + 8) as u32).to_be_bytes().to_vec();
        v.extend_from_slice(kind);
        v.extend_from_slice(payload);
        v
    }

    /// 构造一个最小可解析的 MP4（ftyp + moov(mvhd + trak(hdlr)) + mdat）。
    pub fn make_mp4(timescale: u32, duration: u32, handlers: &[&[u8; 4]]) -> Vec<u8> {
        let mut mvhd = vec![0u8; 100];
        // version 0, flags 0
        mvhd[12..16].copy_from_slice(&timescale.to_be_bytes());
        mvhd[16..20].copy_from_slice(&duration.to_be_bytes());
        let mut moov_payload = bx(b"mvhd", &mvhd);
        for h in handlers {
            let mut hdlr = vec![0u8; 4]; // version+flags
            hdlr.extend_from_slice(&[0, 0, 0, 0]); // pre_defined
            hdlr.extend_from_slice(*h);
            hdlr.extend_from_slice(&[0u8; 12]); // reserved
            hdlr.push(0); // empty name
            let trak = bx(b"trak", &bx(b"mdia", &bx(b"hdlr", &hdlr)));
            moov_payload.extend_from_slice(&trak);
        }
        let mut out = bx(
            b"ftyp",
            &[b'm', b'p', b'4', b'2', 0, 0, 0, 0, b'i', b's', b'o', b'm'],
        );
        out.extend_from_slice(&bx(b"moov", &moov_payload));
        out.extend_from_slice(&bx(b"mdat", &[0xAA; 64]));
        out
    }
}

#[cfg(test)]
mod tests {
    use super::testutil::*;
    use super::*;

    #[test]
    fn recognizes_mp4_and_reads_movie_header() {
        let mp4 = make_mp4(90000, 270000, &[b"vide", b"soun"]);
        assert!(looks_like_isobmff(&mp4));
        assert_eq!(major_brand(&mp4).as_deref(), Some("mp42"));
        let mvhd = movie_header(&mp4).unwrap();
        assert_eq!(mvhd.timescale, 90000);
        assert_eq!(mvhd.duration_ms(), Some(3000));
    }

    #[test]
    fn detects_audio_track() {
        assert!(has_audio_track(&make_mp4(1000, 1000, &[b"vide", b"soun"])));
        assert!(!has_audio_track(&make_mp4(1000, 1000, &[b"vide"])));
        assert_eq!(
            track_handlers(&make_mp4(1000, 1000, &[b"vide", b"soun"])),
            vec!["vide", "soun"]
        );
    }

    #[test]
    fn supports_64bit_box_sizes() {
        // 构造一个 size=1、largesize 指定的 mdat
        let payload = [0u8; 32];
        let mut mdat = 1u32.to_be_bytes().to_vec();
        mdat.extend_from_slice(b"mdat");
        mdat.extend_from_slice(&((payload.len() + 16) as u64).to_be_bytes());
        mdat.extend_from_slice(&payload);
        let boxes = top_level_boxes(&mdat);
        assert_eq!(boxes.len(), 1);
        assert_eq!(boxes[0].header_size, 16);
        assert_eq!(boxes[0].size as usize, mdat.len());
    }

    #[test]
    fn size_zero_extends_to_end() {
        let mut data = 0u32.to_be_bytes().to_vec();
        data.extend_from_slice(b"mdat");
        data.extend_from_slice(&[1, 2, 3, 4]);
        let boxes = top_level_boxes(&data);
        assert_eq!(boxes.len(), 1);
        assert_eq!(boxes[0].size as usize, data.len());
    }

    #[test]
    fn rejects_bogus_sizes_without_panic() {
        let mut bad = 4u32.to_be_bytes().to_vec(); // size 4 < header
        bad.extend_from_slice(b"moov");
        assert!(top_level_boxes(&bad).is_empty());
        let mut huge = u32::MAX.to_be_bytes().to_vec();
        huge.extend_from_slice(b"moov");
        assert!(top_level_boxes(&huge).is_empty());
        assert!(!looks_like_isobmff(&huge));
        assert!(movie_header(&huge).is_none());
        assert!(track_handlers(&huge).is_empty());
    }

    #[test]
    fn detects_mpvd_for_heic_motion_photo() {
        let mut data = bx(
            b"ftyp",
            &[b'h', b'e', b'i', b'c', 0, 0, 0, 0, b'm', b'i', b'f', b'1'],
        );
        data.extend_from_slice(&bx(b"meta", &[]));
        data.extend_from_slice(&bx(b"mpvd", &[0u8; 16]));
        assert!(has_mpvd_box(&data));
        assert!(
            looks_like_isobmff(&data) == false,
            "没有 moov 时不算可播放视频"
        );
    }

    #[test]
    fn version1_mvhd_is_supported() {
        let mut mvhd = vec![1u8];
        mvhd.extend_from_slice(&[0, 0, 0]); // flags
        mvhd.extend_from_slice(&[0u8; 16]); // creation/modification
        mvhd.extend_from_slice(&600u32.to_be_bytes()); // timescale at offset 20
        mvhd.extend_from_slice(&1_200_000u64.to_be_bytes()); // duration at offset 24
        mvhd.resize(112, 0);
        let moov = bx(b"moov", &bx(b"mvhd", &mvhd));
        let mut out = bx(b"ftyp", &[b'q', b't', b' ', b' ', 0, 0, 0, 0]);
        out.extend_from_slice(&moov);
        let h = movie_header(&out).unwrap();
        assert_eq!(h.timescale, 600);
        assert_eq!(
            h.duration_ms(),
            Some(2_000_000),
            "1200000/600 s = 2000 s = 2000000 ms"
        );
    }
}
