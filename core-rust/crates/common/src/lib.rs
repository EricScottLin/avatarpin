//! AvatarPin 格式核心共享类型。
//!
//! 这里的枚举与 `contracts/export-capabilities.json` 中的 `family` / `capabilityStatus`
//! 一一对应，任何新增都必须同步 contracts 与两端模型（有测试保证）。

#![forbid(unsafe_code)]

/// 来源格式家族（与 contracts `source.formatFamily` 一致）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum FormatFamily {
    /// Apple Live Photo（JPEG/HEIC + MOV 配对，共享 content identifier）。
    AppleLivePhoto,
    /// Google Motion Photo 1.0（单文件 JPEG + 尾部视频 + XMP Container Directory）。
    StandardMotionPhoto,
    /// 传统 `MicroVideo`（小米早期等）：JPEG + 尾部视频，XMP `MicroVideoOffset`。
    LegacyMotionPhoto,
    /// 厂商双文件（JPG + MP4），如 vivo。
    PairedFiles,
    /// 识别出厂商私有线索但结构未验证。
    VendorUnknown,
    /// 普通静止图片。
    StillImage,
}

impl FormatFamily {
    /// contracts 中的字符串值。
    pub fn as_str(&self) -> &'static str {
        match self {
            FormatFamily::AppleLivePhoto => "appleLivePhoto",
            FormatFamily::StandardMotionPhoto => "standardMotionPhoto",
            FormatFamily::LegacyMotionPhoto => "legacyMotionPhoto",
            FormatFamily::PairedFiles => "pairedFiles",
            FormatFamily::VendorUnknown => "vendorUnknown",
            FormatFamily::StillImage => "stillImage",
        }
    }

    pub fn parse(value: &str) -> Option<Self> {
        Some(match value {
            "appleLivePhoto" => FormatFamily::AppleLivePhoto,
            "standardMotionPhoto" => FormatFamily::StandardMotionPhoto,
            "legacyMotionPhoto" => FormatFamily::LegacyMotionPhoto,
            "pairedFiles" => FormatFamily::PairedFiles,
            "vendorUnknown" => FormatFamily::VendorUnknown,
            "stillImage" => FormatFamily::StillImage,
            _ => return None,
        })
    }

    /// 是否为“单文件内嵌视频”的格式。
    pub fn is_motion_photo(&self) -> bool {
        matches!(
            self,
            FormatFamily::StandardMotionPhoto | FormatFamily::LegacyMotionPhoto
        )
    }
}

/// 能力状态（与 contracts `capabilityStatus` 一致）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CapabilityStatus {
    /// 真机验收通过（必须有 docs/reports/ 证据）。
    Verified,
    /// 代码与自动化测试完成，待真机。
    CodeReady,
    /// 仅探测与安全降级。
    Experimental,
    /// 明确不支持，UI 必须隐藏或禁用。
    Blocked,
}

impl CapabilityStatus {
    pub fn as_str(&self) -> &'static str {
        match self {
            CapabilityStatus::Verified => "verified",
            CapabilityStatus::CodeReady => "codeReady",
            CapabilityStatus::Experimental => "experimental",
            CapabilityStatus::Blocked => "blocked",
        }
    }

    /// UI 是否允许展示该能力。
    pub fn is_available(&self) -> bool {
        matches!(
            self,
            CapabilityStatus::Verified
                | CapabilityStatus::CodeReady
                | CapabilityStatus::Experimental
        )
    }
}

/// 主图/封面容器的类型。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ImageContainer {
    Jpeg,
    Heic,
    Avif,
    Png,
    Unknown,
}

impl ImageContainer {
    pub fn as_str(&self) -> &'static str {
        match self {
            ImageContainer::Jpeg => "jpeg",
            ImageContainer::Heic => "heic",
            ImageContainer::Avif => "avif",
            ImageContainer::Png => "png",
            ImageContainer::Unknown => "unknown",
        }
    }
}

/// 内嵌视频容器的类型。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VideoContainer {
    Mp4,
    QuickTime,
    Unknown,
}

impl VideoContainer {
    pub fn as_str(&self) -> &'static str {
        match self {
            VideoContainer::Mp4 => "mp4",
            VideoContainer::QuickTime => "quicktime",
            VideoContainer::Unknown => "unknown",
        }
    }
}

/// 探测错误。所有错误都应是“可解释、可提示用户”的，不得静默降级。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ProbeError {
    /// 文件太小或为空。
    Empty,
    /// 不是支持的图片容器。
    UnsupportedContainer(&'static str),
    /// XMP 声明了动态照片，但 Container Directory 缺失或非法。
    BadContainerDirectory,
    /// 声明长度与实际文件布局不一致。
    LengthMismatch { declared: u64, actual: u64 },
    /// 内嵌数据不是可解析的 MP4。
    BadVideo(&'static str),
    /// 没有找到视频数据。
    NoVideoData,
    /// 主图损坏（JPEG 结构无法解析）。
    BadPrimaryImage,
}

impl core::fmt::Display for ProbeError {
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        match self {
            ProbeError::Empty => write!(f, "empty file"),
            ProbeError::UnsupportedContainer(c) => write!(f, "unsupported container: {c}"),
            ProbeError::BadContainerDirectory => {
                write!(f, "malformed Motion Photo container directory")
            }
            ProbeError::LengthMismatch { declared, actual } => {
                write!(f, "declared length {declared} != actual {actual}")
            }
            ProbeError::BadVideo(r) => write!(f, "embedded video is not playable: {r}"),
            ProbeError::NoVideoData => write!(f, "no video data found"),
            ProbeError::BadPrimaryImage => write!(f, "primary image is malformed"),
        }
    }
}

impl std::error::Error for ProbeError {}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn family_strings_match_contracts_vocabulary() {
        for (family, name) in [
            (FormatFamily::AppleLivePhoto, "appleLivePhoto"),
            (FormatFamily::StandardMotionPhoto, "standardMotionPhoto"),
            (FormatFamily::LegacyMotionPhoto, "legacyMotionPhoto"),
            (FormatFamily::PairedFiles, "pairedFiles"),
            (FormatFamily::VendorUnknown, "vendorUnknown"),
            (FormatFamily::StillImage, "stillImage"),
        ] {
            assert_eq!(family.as_str(), name);
            assert_eq!(FormatFamily::parse(name), Some(family));
        }
        assert_eq!(FormatFamily::parse("unknown"), None);
    }

    #[test]
    fn content_vocabulary_matches_contracts() {
        // 与 contracts/export-capabilities.json 的 family 词表一致
        assert_eq!(FormatFamily::AppleLivePhoto.as_str(), "appleLivePhoto");
        assert!(FormatFamily::StandardMotionPhoto.is_motion_photo());
        assert!(FormatFamily::LegacyMotionPhoto.is_motion_photo());
        assert!(!FormatFamily::StillImage.is_motion_photo());
        assert!(
            !FormatFamily::PairedFiles.is_motion_photo(),
            "双文件不是单文件动态照片"
        );
    }

    #[test]
    fn blocked_capabilities_are_never_available() {
        assert!(CapabilityStatus::Verified.is_available());
        assert!(CapabilityStatus::CodeReady.is_available());
        assert!(!CapabilityStatus::Blocked.is_available());
        assert_eq!(CapabilityStatus::Blocked.as_str(), "blocked");
    }

    #[test]
    fn errors_are_user_explainable() {
        let e = ProbeError::LengthMismatch {
            declared: 10,
            actual: 20,
        };
        assert!(e.to_string().contains("10"));
        assert!(ProbeError::BadContainerDirectory
            .to_string()
            .contains("container"));
    }
}
