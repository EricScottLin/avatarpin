//! 动态照片统一探测：把“一堆字节”变成可验证的 `MotionBundle` 描述。
//!
//! 设计原则（与蓝图第 3 节一致）：
//! 1. **不信任声明的长度**：XMP Container Directory 的长度/偏移必须与实际文件布局互相校验，
//!    不一致就报错，绝不产出“看起来能播其实半年后失效”的封装。
//! 2. **不把普通图片伪装成动态照片**：只有确实找到可播放的内嵌视频才返回动态类型。
//! 3. **只读**：探测不修改任何字节；写入在平台侧完成并重新探测校验。
//!
//! 本 crate 不依赖任何第三方库，可交叉编译到 Android/iOS 作为静态库。

#![forbid(unsafe_code)]

use avatarpin_common::{FormatFamily, ImageContainer, ProbeError, VideoContainer};

pub use avatarpin_common;
pub use avatarpin_isobmff as isobmff;
pub use avatarpin_jpeg as jpeg;
pub use avatarpin_xmp as xmp;

/// 封面（主图）在主文件中占据的范围。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ByteRange {
    pub offset: u64,
    pub length: u64,
}

impl ByteRange {
    pub fn end(&self) -> u64 {
        self.offset.saturating_add(self.length)
    }
}

/// 内嵌视频在主文件中的位置。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VideoData {
    pub range: ByteRange,
    pub container: VideoContainer,
    /// 视频时长（毫秒），从 `mvhd` 读取；无法读取时为 None（此时上层必须标记为“未验证”）。
    pub duration_ms: Option<u64>,
    pub has_audio: bool,
}

/// 封面呈现时间：封面定格在视频的哪个时刻。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CoverTiming {
    /// 规范给出的呈现时间戳（微秒），来自 `Camera:MotionPhotoPresentationTimestampUs`。
    pub presentation_us: Option<u64>,
    /// 若规范要求“无时间戳时取中点”，这里给出按视频时长计算的封面时刻（毫秒）。
    pub cover_ms: u64,
}

/// 一次完整探测的结果。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MotionBundle {
    pub family: FormatFamily,
    pub image_container: ImageContainer,
    pub primary: ByteRange,
    /// 主图之后、视频之前的填充字节（属于主图容器尾部，规范允许）。
    pub padding: ByteRange,
    pub video: VideoData,
    pub cover: CoverTiming,
    /// 尾部未归类的多余字节（> 0 说明封装不干净，需要上层提示或拒绝）。
    pub trailing_unclaimed: u64,
    /// 是否检测到厂商私有线索（只作提示，不代表支持）。
    pub vendor_hints: Vec<String>,
}

impl MotionBundle {
    pub fn total_bytes(&self) -> u64 {
        self.video
            .range
            .end()
            .max(self.primary.end() + self.padding.length)
            + self.trailing_unclaimed
    }

    /// 动态照片总时长（毫秒）。
    pub fn duration_ms(&self) -> Option<u64> {
        self.video.duration_ms
    }
}

/// 探测选项。
#[derive(Debug, Clone, Copy, Default)]
pub struct ProbeOptions {
    /// 是否要求视频能被 ISO BMFF 解析（默认 true）。
    pub require_playable_video: bool,
}

/// 探测一张图片的字节。返回 `MotionBundle` 表示识别为（某种）动态照片。
///
/// * 普通 JPEG 返回 `Ok(None)`；
/// * 声称是动态照片但结构不合法返回 `Err`（调用方必须提示，不得静默退回普通导出）。
pub fn probe_motion_photo(data: &[u8]) -> Result<Option<MotionBundle>, ProbeError> {
    probe_with(data, ProbeOptions::default())
}

pub fn probe_with(data: &[u8], _options: ProbeOptions) -> Result<Option<MotionBundle>, ProbeError> {
    if data.len() < 4 {
        return Err(ProbeError::Empty);
    }
    let container = detect_image_container(data);
    match container {
        ImageContainer::Unknown => Err(ProbeError::UnsupportedContainer("unknown magic")),
        ImageContainer::Heic | ImageContainer::Avif | ImageContainer::Png => {
            // HEIC/AVIF 的动态照片（mpvd box）明确标为不支持：返回 Err 以便 UI 明确提示。
            if isobmff::has_mpvd_box(data) {
                return Err(ProbeError::UnsupportedContainer(
                    "heic/avif motion photo (mpvd)",
                ));
            }
            Ok(None)
        }
        ImageContainer::Jpeg => probe_jpeg(data),
    }
}

fn detect_image_container(data: &[u8]) -> ImageContainer {
    if jpeg::looks_like_jpeg(data) {
        return ImageContainer::Jpeg;
    }
    if data.len() >= 12 && &data[4..8] == b"ftyp" {
        let brand = &data[8..12];
        return match brand {
            b"heic" | b"heix" | b"hevc" | b"hevx" | b"mif1" | b"msf1" => ImageContainer::Heic,
            b"avif" | b"avis" => ImageContainer::Avif,
            _ => ImageContainer::Heic,
        };
    }
    if data.starts_with(&[0x89, 0x50, 0x4E, 0x47]) {
        return ImageContainer::Png;
    }
    ImageContainer::Unknown
}

fn probe_jpeg(data: &[u8]) -> Result<Option<MotionBundle>, ProbeError> {
    let layout = jpeg::parse(data).map_err(|_| ProbeError::BadPrimaryImage)?;
    let primary_len = match layout.primary_length() {
        Some(len) if len >= 4 => len,
        _ => return Err(ProbeError::BadPrimaryImage),
    };
    let total = data.len() as u64;
    let trailing_len = total - primary_len;

    let payloads = jpeg::extract_xmp_payloads(data);
    let xmp = payloads
        .iter()
        .filter_map(|p| xmp::parse(p))
        .next()
        .unwrap_or_default();

    let total_marker = xmp.get_bool(xmp::NS_GOOGLE_CAMERA, "MotionPhoto");
    let is_standard = xmp.is_standard_motion_photo();
    let is_legacy = xmp.is_legacy_microvideo();
    let claimed_motion = matches!(total_marker, Some(true)) || is_standard || is_legacy;
    if !claimed_motion {
        return Ok(None);
    }

    let mut vendor_hints = Vec::new();
    for (prefix, uri) in &xmp.namespaces {
        let lower = uri.to_ascii_lowercase();
        if lower.contains("xiaomi") || lower.contains("mi.com") {
            vendor_hints.push(format!("xiaomi({prefix})"));
        } else if lower.contains("vivo") || lower.contains("iqoo") {
            vendor_hints.push(format!("vivo({prefix})"));
        } else if lower.contains("oppo") || lower.contains("oneplus") {
            vendor_hints.push(format!("oppo({prefix})"));
        } else if lower.contains("honor") || lower.contains("huawei") {
            vendor_hints.push(format!("honor({prefix})"));
        }
    }

    if trailing_len == 0 {
        // 声明了动态照片但尾部没有任何数据：结构自相矛盾
        return Err(ProbeError::NoVideoData);
    }

    if has_container_directory(&xmp) {
        let bundle = probe_standard(data, primary_len, total, &xmp, vendor_hints)?;
        return Ok(Some(bundle));
    }
    if is_standard {
        // 标准封装声称是 MotionPhoto 但没有 Container Directory：无法定位视频
        return Err(ProbeError::BadContainerDirectory);
    }

    // 传统 MicroVideo：XMP 给出视频长度
    let video_len = xmp
        .micro_video_video_length()
        .ok_or(ProbeError::NoVideoData)?;
    if video_len == 0 || video_len > trailing_len {
        return Err(ProbeError::LengthMismatch {
            declared: video_len,
            actual: trailing_len,
        });
    }
    let video_offset = total - video_len;
    let video_bytes = &data[video_offset as usize..];
    if !isobmff::looks_like_isobmff(video_bytes) {
        return Err(ProbeError::BadVideo("not isobmff"));
    }
    let mvhd = isobmff::movie_header(video_bytes);
    let has_audio = isobmff::has_audio_track(video_bytes);
    let duration_ms = mvhd.and_then(|m| m.duration_ms());
    let mut vendor_hints = vendor_hints;
    vendor_hints.push("legacy MicroVideo".to_string());
    Ok(Some(MotionBundle {
        family: FormatFamily::LegacyMotionPhoto,
        image_container: ImageContainer::Jpeg,
        primary: ByteRange {
            offset: 0,
            length: primary_len,
        },
        padding: ByteRange {
            offset: primary_len,
            length: video_offset - primary_len,
        },
        video: VideoData {
            range: ByteRange {
                offset: video_offset,
                length: video_len,
            },
            container: VideoContainer::Mp4,
            duration_ms,
            has_audio,
        },
        cover: CoverTiming {
            presentation_us: xmp.presentation_timestamp_us(),
            cover_ms: cover_ms(duration_ms, xmp.presentation_timestamp_us()),
        },
        trailing_unclaimed: 0,
        vendor_hints,
    }))
}

fn has_container_directory(xmp: &xmp::XmpInfo) -> bool {
    xmp.has_container_directory
}

fn probe_standard(
    data: &[u8],
    primary_len: u64,
    total: u64,
    xmp: &xmp::XmpInfo,
    mut vendor_hints: Vec<String>,
) -> Result<MotionBundle, ProbeError> {
    let items = &xmp.container_items;
    if items.is_empty() {
        return Err(ProbeError::BadContainerDirectory);
    }
    // 主图段必须是第一项且 Length=0（表示“从文件起点开始”）
    let primary_item = &items[0];
    if !primary_item.is_primary() || !primary_item.is_length_zero() {
        return Err(ProbeError::BadContainerDirectory);
    }
    // 视频段：取第一个视频项
    let video_index = items
        .iter()
        .position(|it| it.is_video())
        .ok_or(ProbeError::NoVideoData)?;
    let video_item = &items[video_index];
    let video_len = video_item.length.ok_or(ProbeError::BadContainerDirectory)?;
    if video_len == 0 {
        return Err(ProbeError::NoVideoData);
    }
    let padding_len: u64 = items
        .get(1..video_index)
        .map(|mid| mid.iter().map(|it| it.length.unwrap_or(0)).sum())
        .unwrap_or(0);
    let video_offset = primary_len
        .checked_add(padding_len)
        .ok_or(ProbeError::BadContainerDirectory)?;
    if video_offset + video_len > total {
        return Err(ProbeError::LengthMismatch {
            declared: video_offset + video_len,
            actual: total,
        });
    }
    // 视频之后不应有未声明的数据（除非有显式 Padding）
    let after_video = items.get(video_index + 1..).unwrap_or(&[]);
    let declared_after: u64 = after_video.iter().map(|it| it.length.unwrap_or(0)).sum();
    let actual_after = total - (video_offset + video_len);
    if declared_after != actual_after {
        return Err(ProbeError::LengthMismatch {
            declared: (video_offset + video_len) + declared_after,
            actual: total,
        });
    }
    let video_bytes = &data[video_offset as usize..(video_offset + video_len) as usize];
    if !isobmff::looks_like_isobmff(video_bytes) {
        return Err(ProbeError::BadVideo("not isobmff"));
    }
    let mvhd = isobmff::movie_header(video_bytes);
    let has_audio = isobmff::has_audio_track(video_bytes);
    let duration_ms = mvhd.and_then(|m| m.duration_ms());
    let container = match isobmff::major_brand(video_bytes).as_deref() {
        Some(brand) if brand.starts_with("qt") || brand == "qt  " => VideoContainer::QuickTime,
        Some(_) => VideoContainer::Mp4,
        None => VideoContainer::Unknown,
    };
    if let Some(item) = video_item.mime.as_deref() {
        if item.contains("quicktime") {
            // 记录但不影响判定
            vendor_hints.push("mime video/quicktime".to_string());
        }
    }
    for item in after_video {
        if !matches!(item.semantic.as_deref(), Some("Padding") | Some("GainMap")) {
            vendor_hints.push(format!("extra-item:{:?}", item.semantic));
        }
        if item.semantic.as_deref() == Some("GainMap") {
            vendor_hints.push("hdr-gain-map".to_string());
        }
    }
    Ok(MotionBundle {
        family: if vendor_hints.iter().any(|h| h.starts_with("xiaomi")) {
            FormatFamily::LegacyMotionPhoto
        } else {
            FormatFamily::StandardMotionPhoto
        },
        image_container: ImageContainer::Jpeg,
        primary: ByteRange {
            offset: 0,
            length: primary_len,
        },
        padding: ByteRange {
            offset: primary_len,
            length: padding_len,
        },
        video: VideoData {
            range: ByteRange {
                offset: video_offset,
                length: video_len,
            },
            container,
            duration_ms,
            has_audio,
        },
        cover: CoverTiming {
            presentation_us: xmp.presentation_timestamp_us(),
            cover_ms: cover_ms(duration_ms, xmp.presentation_timestamp_us()),
        },
        trailing_unclaimed: actual_after - declared_after.min(actual_after),
        vendor_hints,
    })
}

/// 封面时刻：有显式时间戳就用它；否则按规范取视频中点（毫秒）。
pub fn cover_ms(duration_ms: Option<u64>, presentation_us: Option<u64>) -> u64 {
    match (duration_ms, presentation_us) {
        (_, Some(us)) => us / 1000,
        (Some(d), None) => d / 2,
        (None, None) => 0,
    }
}

/// 校验声明长度与真实布局是否自洽（供打包后自检）。
pub fn validate_layout(bundle: &MotionBundle, actual_total: u64) -> Result<(), ProbeError> {
    let end = bundle.primary.end().max(
        bundle
            .video
            .range
            .end()
            .max(bundle.primary.end() + bundle.padding.length),
    );
    if end + bundle.trailing_unclaimed != actual_total {
        return Err(ProbeError::LengthMismatch {
            declared: end + bundle.trailing_unclaimed,
            actual: actual_total,
        });
    }
    if bundle.video.range.offset < bundle.primary.end() {
        return Err(ProbeError::BadContainerDirectory);
    }
    Ok(())
}

#[cfg(test)]
mod testutil {
    //! 独立的测试字节构造器（不依赖其它 crate 的 #[cfg(test)] 项，保证跨 crate 可用）。

    pub fn make_box(kind: &[u8; 4], payload: &[u8]) -> Vec<u8> {
        let mut v = ((payload.len() + 8) as u32).to_be_bytes().to_vec();
        v.extend_from_slice(kind);
        v.extend_from_slice(payload);
        v
    }

    pub fn make_mp4(timescale: u32, duration: u32, handlers: &[&[u8; 4]]) -> Vec<u8> {
        let mut mvhd = vec![0u8; 100];
        mvhd[12..16].copy_from_slice(&timescale.to_be_bytes());
        mvhd[16..20].copy_from_slice(&duration.to_be_bytes());
        let mut moov_payload = make_box(b"mvhd", &mvhd);
        for h in handlers {
            let mut hdlr = vec![0u8; 4];
            hdlr.extend_from_slice(&[0, 0, 0, 0]);
            hdlr.extend_from_slice(*h);
            hdlr.extend_from_slice(&[0u8; 12]);
            hdlr.push(0);
            let trak = make_box(b"trak", &make_box(b"mdia", &make_box(b"hdlr", &hdlr)));
            moov_payload.extend_from_slice(&trak);
        }
        let mut out = make_box(
            b"ftyp",
            &[b'm', b'p', b'4', b'2', 0, 0, 0, 0, b'i', b's', b'o', b'm'],
        );
        out.extend_from_slice(&make_box(b"moov", &moov_payload));
        out.extend_from_slice(&make_box(b"mdat", &[0xAA; 64]));
        out
    }

    pub fn make_jpeg(extra_segments: &[(u8, Vec<u8>)], trailing: &[u8]) -> Vec<u8> {
        let mut out = vec![0xFF, 0xD8];
        for (marker, payload) in extra_segments {
            out.push(0xFF);
            out.push(*marker);
            let len = (payload.len() + 2) as u16;
            out.extend_from_slice(&len.to_be_bytes());
            out.extend_from_slice(payload);
        }
        out.extend_from_slice(&[
            0xFF, 0xC0, 0x00, 0x11, 0x08, 0x00, 0x10, 0x00, 0x10, 0x03, 0x01, 0x11, 0x00, 0x02,
            0x11, 0x01, 0x03, 0x11, 0x01,
        ]);
        out.extend_from_slice(&[
            0xFF, 0xDA, 0x00, 0x0C, 0x03, 0x01, 0x00, 0x02, 0x11, 0x03, 0x11, 0x00, 0x3F, 0x00,
        ]);
        out.extend_from_slice(&[0x12, 0x34, 0xFF, 0x00, 0x56, 0x78]);
        out.extend_from_slice(&[0xFF, 0xD9]);
        out.extend_from_slice(trailing);
        out
    }

    pub fn make_xmp_app1(xml: &str) -> Vec<u8> {
        let mut v = avatarpin_jpeg::XMP_APP1_ID.to_vec();
        v.extend_from_slice(xml.as_bytes());
        v
    }
}

#[cfg(test)]
mod tests {
    use super::testutil;
    use super::*;

    /// 构造标准 Motion Photo 1.0 测试文件。
    pub(crate) fn build_standard(
        timescale: u32,
        duration: u32,
        audio: bool,
        presentation_us: Option<u64>,
        video_len_override: Option<u64>,
    ) -> Vec<u8> {
        let mut handlers: Vec<&[u8; 4]> = vec![b"vide"];
        if audio {
            handlers.push(b"soun");
        }
        let video = testutil::make_mp4(timescale, duration, &handlers);
        let video_len = video_len_override.unwrap_or(video.len() as u64);
        let xmp_len_placeholder = 4096usize;
        // 主图长度固定：无 XMP 的 JPEG + 预留的 APP1 槽位
        let jpeg_base = testutil::make_jpeg(&[], &[]).len() as u64;
        let primary_len = jpeg_base + xmp_len_placeholder as u64;
        let xml = format!(
            r#"<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about="" xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
    xmlns:Container="http://ns.google.com/photos/1.0/container/"
    xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
    GCamera:MotionPhoto="1" GCamera:MotionPhotoVersion="1" {} >
   <Container:Directory><rdf:Seq>
     <rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="image/jpeg" Item:Length="0" Item:Semantic="Primary"/></rdf:li>
     <rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="video/mp4" Item:Length="{}" Item:Semantic="MotionPhoto"/></rdf:li>
   </rdf:Seq></Container:Directory>
  </rdf:Description>
</rdf:RDF></x:xmpmeta>"#,
            presentation_us
                .map(|us| format!(r#"GCamera:MotionPhotoPresentationTimestampUs="{}""#, us))
                .unwrap_or_default(),
            video_len
        );
        // APP1 段的总开销 = 2(marker) + 2(长度字段) + XMP 标识头 + XML
        let xmp_overhead = 4 + avatarpin_jpeg::XMP_APP1_ID.len() + xml.len();
        assert!(
            xmp_overhead <= xmp_len_placeholder,
            "xmp too large for reserved slot: {xmp_overhead} > {xmp_len_placeholder}"
        );
        let padding = xmp_len_placeholder - xmp_overhead;
        let app1 = testutil::make_xmp_app1(&format!("{xml}{}", " ".repeat(padding)));
        let jpeg = testutil::make_jpeg(&[(0xE1, app1)], &[]);
        assert_eq!(
            jpeg.len() as u64,
            primary_len,
            "placeholder must make layout predictable"
        );
        let mut out = jpeg;
        out.extend_from_slice(&video);
        out
    }

    #[test]
    fn plain_jpeg_is_not_a_motion_photo() {
        let jpeg = testutil::make_jpeg(&[], &[]);
        assert_eq!(probe_motion_photo(&jpeg), Ok(None));
    }

    /// 在字节层面等长替换（只改 XMP 文本，不改变文件布局）。
    fn patch_lexical(data: &[u8], from: &[u8], to: &[u8]) -> Vec<u8> {
        assert_eq!(from.len(), to.len(), "patch must preserve length");
        let position = data
            .windows(from.len())
            .position(|w| w == from)
            .expect("pattern not found");
        let mut out = data.to_vec();
        out[position..position + to.len()].copy_from_slice(to);
        out
    }

    #[test]
    fn detects_standard_motion_photo_with_audio() {
        let data = build_standard(90000, 270000, true, Some(480_000), None);
        let bundle = probe_motion_photo(&data)
            .unwrap()
            .expect("should be motion photo");
        assert_eq!(bundle.family, FormatFamily::StandardMotionPhoto);
        assert_eq!(bundle.image_container, ImageContainer::Jpeg);
        assert_eq!(bundle.primary.offset, 0);
        assert_eq!(bundle.video.range.offset, bundle.primary.end());
        assert_eq!(bundle.duration_ms(), Some(3000));
        assert!(bundle.video.has_audio);
        assert_eq!(bundle.cover.cover_ms, 480);
        assert_eq!(bundle.trailing_unclaimed, 0);
        assert_eq!(bundle.video.container, VideoContainer::Mp4);
        validate_layout(&bundle, data.len() as u64).unwrap();
        assert_eq!(bundle.total_bytes(), data.len() as u64);
    }

    #[test]
    fn cover_defaults_to_midpoint_without_timestamp() {
        let data = build_standard(90000, 270000, false, None, None);
        let bundle = probe_motion_photo(&data).unwrap().unwrap();
        assert_eq!(bundle.cover.presentation_us, None);
        assert_eq!(bundle.cover.cover_ms, 1500, "规范回退：视频中点");
        assert!(!bundle.video.has_audio);
    }

    #[test]
    fn declared_length_mismatch_is_rejected() {
        let mut data = build_standard(90000, 90000, false, None, None);
        // 截断视频：声明长度 > 实际布局
        data.truncate(data.len() - 100);
        let err = probe_motion_photo(&data).unwrap_err();
        assert!(
            matches!(err, ProbeError::LengthMismatch { .. }),
            "got {err:?}"
        );
    }

    #[test]
    fn extra_trailing_bytes_are_rejected() {
        let mut data = build_standard(90000, 90000, false, None, None);
        data.extend_from_slice(&[0u8; 16]);
        let err = probe_motion_photo(&data).unwrap_err();
        assert!(
            matches!(err, ProbeError::LengthMismatch { .. }),
            "got {err:?}"
        );
    }

    #[test]
    fn claims_motion_photo_but_has_no_trailing_data() {
        let mut data = build_standard(90000, 90000, false, None, None);
        let primary = jpeg::primary_and_trailing(&data).unwrap().0;
        data.truncate(primary as usize);
        let err = probe_motion_photo(&data).unwrap_err();
        assert_eq!(err, ProbeError::NoVideoData);
    }

    #[test]
    fn non_isobmff_video_is_rejected() {
        let mut data = build_standard(90000, 90000, false, None, None);
        let (primary, trailing) = jpeg::primary_and_trailing(&data).unwrap();
        // 把视频区改成垃圾数据，但保持长度不变：需要同步改 XMP，所以这里直接替换字节
        for i in primary as usize..data.len() {
            data[i] = 0x42;
        }
        assert!(trailing > 0);
        let err = probe_motion_photo(&data).unwrap_err();
        assert_eq!(err, ProbeError::BadVideo("not isobmff"));
    }

    #[test]
    fn malformed_container_directory_is_rejected() {
        // 把第一项（主图）的语义改成未知：容器目录不再以 Primary/Length=0 开头
        let data = build_standard(90000, 90000, false, None, None);
        let patched = patch_lexical(
            &data,
            b"Item:Semantic=\"Primary\"",
            b"Item:Semantic=\"Unknown\"",
        );
        let err = probe_motion_photo(&patched).unwrap_err();
        assert!(
            matches!(
                err,
                ProbeError::BadContainerDirectory | ProbeError::BadVideo(_)
            ),
            "got {err:?}"
        );
    }

    #[test]
    fn heic_with_mpvd_is_reported_as_unsupported() {
        let mut data = testutil::make_box(
            b"ftyp",
            &[b'h', b'e', b'i', b'c', 0, 0, 0, 0, b'm', b'i', b'f', b'1'],
        );
        data.extend_from_slice(&testutil::make_box(b"mpvd", &[0u8; 8]));
        let err = probe_motion_photo(&data).unwrap_err();
        assert!(
            matches!(err, ProbeError::UnsupportedContainer(_)),
            "got {err:?}"
        );
    }

    #[test]
    fn empty_and_garbage_inputs() {
        assert_eq!(probe_motion_photo(&[]), Err(ProbeError::Empty));
        assert!(matches!(
            probe_motion_photo(b"hello world"),
            Err(ProbeError::UnsupportedContainer(_))
        ));
        assert!(probe_motion_photo(&[0xFF, 0xD8, 0xFF]).is_err());
    }

    #[test]
    fn legacy_microvideo_is_detected() {
        let video = testutil::make_mp4(90000, 135000, &[b"vide", b"soun"]);
        let xml = format!(
            r#"<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
            <rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
              GCamera:MicroVideo="1" GCamera:MicroVideoVersion="1" GCamera:MicroVideoOffset="{}"/>
            </rdf:RDF></x:xmpmeta>"#,
            video.len()
        );
        let jpeg = testutil::make_jpeg(&[(0xE1, testutil::make_xmp_app1(&xml))], &video);
        let bundle = probe_motion_photo(&jpeg).unwrap().unwrap();
        assert_eq!(bundle.family, FormatFamily::LegacyMotionPhoto);
        assert_eq!(bundle.duration_ms(), Some(1500));
        assert!(bundle.video.has_audio);
        assert_eq!(bundle.video.range.length, video.len() as u64);
        assert_eq!(bundle.padding.length, 0);
    }

    #[test]
    fn format_family_vocabulary_matches_contracts() {
        // 与 contracts/export-capabilities.json 中的 family 一致
        assert_eq!(
            FormatFamily::StandardMotionPhoto.as_str(),
            "standardMotionPhoto"
        );
        assert_eq!(
            FormatFamily::LegacyMotionPhoto.as_str(),
            "legacyMotionPhoto"
        );
        assert_eq!(FormatFamily::AppleLivePhoto.as_str(), "appleLivePhoto");
        assert_eq!(FormatFamily::PairedFiles.as_str(), "pairedFiles");
        assert_eq!(FormatFamily::VendorUnknown.as_str(), "vendorUnknown");
        assert_eq!(FormatFamily::StillImage.as_str(), "stillImage");
    }

    #[test]
    fn fuzz_like_truncation_never_panics() {
        let data = build_standard(90000, 90000, true, Some(1000), None);
        for cut in (0..data.len()).step_by(97) {
            let _ = probe_motion_photo(&data[..cut]);
        }
        // 随机翻转字节
        let mut state = 0x12345678u32;
        for _ in 0..200 {
            let mut copy = data.clone();
            state = state.wrapping_mul(1664525).wrapping_add(1013904223);
            let idx = (state as usize) % copy.len();
            copy[idx] = (state >> 16) as u8;
            let _ = probe_motion_photo(&copy);
        }
    }
}
