//! 最小 XMP 解析器。
//!
//! 动画照片的封装信息主要来自 XMP（`http://ns.adobe.com/xap/1.0/` 里的 RDF 属性）：
//!
//! ```xml
//! <x:xmpmeta xmlns:x="adobe:ns:meta/">
//!   <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
//!     <rdf:Description rdf:about=""
//!         xmlns:Camera="http://ns.google.com/photos/1.0/camera/"
//!         xmlns:Container="http://ns.google.com/photos/1.0/container/"
//!         Camera:MotionPhoto="1" Camera:MotionPhotoPresentationTimestampUs="1776527">
//!       <Container:Directory>
//!         <rdf:Seq>
//!           <rdf:li rdf:parseType="Resource">
//!             <Container:Item Item:Mime="image/jpeg" Item:Length="0" Item:Semantic="Primary"/>
//!           </rdf:li>
//!           ...
//! ```
//!
//! 本 crate 只做“按需读取”的容错解析：不追求通用 XML 校验，而是提取命名空间声明、
//! 元素上的属性、以及 `Container:Directory` 里的条目。所有输入均为不可信数据，
//! 绝不 panic（除内部 bug），遇到畸形数据返回 `None` 或跳过。

#![forbid(unsafe_code)]

use std::collections::HashMap;

/// Google Motion Photo 命名空间（camera 属性）。
pub const NS_GOOGLE_CAMERA: &str = "http://ns.google.com/photos/1.0/camera/";
/// Google Motion Photo 命名空间（容器目录）。
pub const NS_GOOGLE_CONTAINER: &str = "http://ns.google.com/photos/1.0/container/";
/// Google Motion Photo 命名空间（条目）。
pub const NS_GOOGLE_ITEM: &str = "http://ns.google.com/photos/1.0/container/item/";
/// XMP 基础文档命名空间。
pub const NS_XMP_META: &str = "adobe:ns:meta/";
/// RDF 命名空间。
pub const NS_RDF: &str = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
/// 小米的传统动态照片命名空间。
pub const NS_XIAOMI_MICROVIDEO_PREFIX: &str = "GCamera";
/// vivo / OPPO 常见的厂商命名空间前缀（仅做识别用）。
pub const VENDOR_PREFIXES: &[&str] = &["vendor", "oppo", "vivo", "huawei", "honor", "xiaomi"];

/// Motion Photo 容器目录中的一个条目（对应 `rdf:li`）。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct ContainerItem {
    pub mime: Option<String>,
    pub semantic: Option<String>,
    pub length: Option<u64>,
    pub padding: Option<u64>,
}

impl ContainerItem {
    pub fn is_length_zero(&self) -> bool {
        matches!(self.length, Some(0))
    }

    /// 是否为封面（主图）。规范里是 `Primary`，部分实现也写 `Image` 或 `Still`。
    pub fn is_primary(&self) -> bool {
        matches!(
            self.semantic.as_deref(),
            Some("Primary") | Some("Image") | Some("Still")
        )
    }

    /// 是否为动态视频段。
    pub fn is_video(&self) -> bool {
        matches!(
            self.semantic.as_deref(),
            Some("MotionPhoto") | Some("Video")
        )
    }
}

/// 解析结果：只保留动态照片封装需要的信息。
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct XmpInfo {
    /// 前缀 → 命名空间 URI（文档内所有 xmlns 声明）。
    pub namespaces: HashMap<String, String>,
    /// 所有元素的属性：`(namespace_uri, local_name) -> value`。
    pub properties: Vec<Property>,
    /// `Container:Directory` 的条目（按文档顺序）。
    pub container_items: Vec<ContainerItem>,
    /// 是否出现了 `Container:Directory`（Google Motion Photo 1.0 的容器目录）。
    pub has_container_directory: bool,
    /// 是否出现过 `rdf:Description`（用于区分“有 XMP 但没相关属性”）。
    pub has_rdf_description: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Property {
    /// 声明的前缀（可能为空）。
    pub prefix: String,
    /// 解析后的命名空间 URI（未声明则为空字符串）。
    pub namespace: String,
    /// 局部名（冒号后的部分，或整个属性名）。
    pub local_name: String,
    /// 原始值（已解 XML 实体）。
    pub value: String,
}

impl XmpInfo {
    /// 按命名空间 + 局部名取值（例如 `(NS_GOOGLE_CAMERA, "MotionPhoto")`）。
    pub fn get(&self, namespace: &str, local_name: &str) -> Option<&str> {
        self.properties
            .iter()
            .find(|p| p.namespace == namespace && p.local_name == local_name)
            .map(|p| p.value.as_str())
    }

    /// 按“前缀:局部名”取值，前缀按命名空间反查（容错：不同厂商前缀不同）。
    pub fn get_by_uri(&self, uri: &str, local_name: &str) -> Option<&str> {
        self.get(uri, local_name)
    }

    /// 解析后的布尔属性：`1`/`True`/`true`。
    pub fn get_bool(&self, namespace: &str, local_name: &str) -> Option<bool> {
        self.get(namespace, local_name)
            .map(|v| v.trim() == "1" || v.eq_ignore_ascii_case("true"))
    }

    /// 解析后的整数属性。
    pub fn get_u64(&self, namespace: &str, local_name: &str) -> Option<u64> {
        self.get(namespace, local_name)
            .and_then(|v| v.trim().parse::<u64>().ok())
    }

    /// 是否声明了 `Camera:MotionPhoto=1`（标准 Motion Photo 1.0）。
    pub fn is_standard_motion_photo(&self) -> bool {
        self.get_bool(NS_GOOGLE_CAMERA, "MotionPhoto") == Some(true)
    }

    /// 是否声明了传统 `GCamera:MicroVideo=1`（小米早期实现）。
    pub fn is_legacy_microvideo(&self) -> bool {
        (self.get_bool(NS_GOOGLE_CAMERA, "MicroVideo") == Some(true))
            // 部分厂商使用不同命名空间但同名属性
            || self
                .properties
                .iter()
                .any(|p| p.local_name == "MicroVideo" && (p.value == "1" || p.value.eq_ignore_ascii_case("true")))
    }

    /// 呈现时间戳（微秒）。
    pub fn presentation_timestamp_us(&self) -> Option<u64> {
        self.get_u64(NS_GOOGLE_CAMERA, "MotionPhotoPresentationTimestampUs")
            .or_else(|| self.get_u64(NS_GOOGLE_CAMERA, "MicroVideoPresentationTimestampUs"))
    }

    /// 封面在视频中的偏移（微秒）。规范默认是视频中点，这里只在显式声明时返回。
    ///
    /// 注意：传统封装的 `MicroVideoPresentationTimestampUs` 与封面时刻不是同一概念
    /// （它是视频起始时间戳），不要混用。
    pub fn cover_offset_us(&self) -> Option<u64> {
        self.get_u64(NS_GOOGLE_CAMERA, "MotionPhotoCoverOffsetUs")
    }

    /// 传统 MicroVideo 的视频长度（字节，XMP 中声明）。
    pub fn micro_video_video_length(&self) -> Option<u64> {
        self.get_u64(NS_GOOGLE_CAMERA, "MicroVideoOffset")
    }
}

/// 解析一段 XMP 数据包。输入可以是完整的 `<x:xmpmeta>` 文档，也可以是裸 RDF。
pub fn parse(bytes: &[u8]) -> Option<XmpInfo> {
    let text = std::str::from_utf8(bytes).ok()?;
    // 极端防御：明显不是 XMP 的内容直接拒绝
    if !text.contains("xmpmeta") && !text.contains("rdf:RDF") && !text.contains("rdf:Description") {
        return None;
    }
    Some(parse_str(text))
}

/// 解析 XML 文本中的 XMP 信息。
pub fn parse_str(text: &str) -> XmpInfo {
    let mut info = XmpInfo::default();
    let mut stack: Vec<HashMap<String, String>> = Vec::new(); // 每层元素自己的 xmlns
    let bytes = text.as_bytes();
    let mut i = 0usize;
    let mut in_directory = 0usize;
    let mut item_depth: Option<usize> = None;
    let mut current_item: Option<ContainerItem> = None;

    while i < bytes.len() {
        match bytes[i] {
            b'<' => {
                if text[i..].starts_with("<!--") {
                    if let Some(end) = text[i..].find("-->") {
                        i += end + 3;
                        continue;
                    }
                    break;
                }
                if text[i..].starts_with("<![CDATA[") {
                    if let Some(end) = text[i..].find("]]>") {
                        i += end + 3;
                        continue;
                    }
                    break;
                }
                if text[i..].starts_with("<?") || text[i..].starts_with("<!") {
                    if let Some(end) = text[i..].find('>') {
                        i += end + 1;
                        continue;
                    }
                    break;
                }
                if text[i..].starts_with("</") {
                    // 结束标签
                    if let Some(end) = text[i..].find('>') {
                        let name = text[i + 2..i + end].trim();
                        if name.starts_with("rdf:li") || name.starts_with("li") {
                            if in_directory > 0 {
                                if let Some(item) = current_item.take() {
                                    info.container_items.push(item);
                                }
                            }
                        }
                        if in_directory > 0 && (name.contains(":Directory") || name == "Directory")
                        {
                            in_directory -= 1;
                        }
                        if item_depth.is_some() {
                            if let Some(item) = current_item.take() {
                                info.container_items.push(item);
                                item_depth = None;
                            }
                        }
                        stack.pop();
                        i += end + 1;
                        continue;
                    }
                    break;
                }
                // 开始标签：手工扫描到匹配的 '>'
                let (tag, next) = match scan_tag(bytes, i + 1) {
                    Some(v) => v,
                    None => break,
                };
                let self_closing = tag.trim_end().ends_with('/');
                let (name, attrs_text) = split_name(tag);
                let mut scope = stack.last().cloned().unwrap_or_default();
                let mut attrs: Vec<(String, String)> = Vec::new();
                for (raw_name, raw_value) in parse_attributes(attrs_text) {
                    if let Some(prefix) = raw_name.strip_prefix("xmlns:") {
                        scope.insert(prefix.to_string(), raw_value.clone());
                    } else if raw_name == "xmlns" {
                        scope.insert(String::new(), raw_value.clone());
                    } else {
                        attrs.push((raw_name, raw_value));
                    }
                }
                // 记录命名空间
                for (k, v) in &scope {
                    info.namespaces
                        .entry(k.clone())
                        .or_insert_with(|| v.clone());
                }
                let el_name = name.as_str();
                if el_name == "rdf:Description"
                    || el_name.ends_with(":Description")
                    || el_name == "Description"
                {
                    info.has_rdf_description = true;
                }
                let in_item = item_depth.is_some();
                for (raw_name, value) in attrs {
                    let (prefix, local) = match raw_name.split_once(':') {
                        Some((p, l)) => (p.to_string(), l.to_string()),
                        None => (String::new(), raw_name.clone()),
                    };
                    let namespace = scope.get(&prefix).cloned().unwrap_or_default();
                    let prop = Property {
                        prefix: prefix.clone(),
                        namespace: namespace.clone(),
                        local_name: local.clone(),
                        value: value.clone(),
                    };
                    if in_item {
                        apply_item_attr(&mut current_item, &namespace, &local, &value);
                    }
                    info.properties.push(prop);
                }
                // 目录 / 条目状态机
                if !in_item
                    && (el_name.contains("Directory") && !el_name.contains("Container:Item"))
                {
                    info.has_container_directory = true;
                    if !self_closing {
                        in_directory += 1;
                    }
                } else if in_directory > 0
                    && (el_name == "rdf:li" || el_name == "li")
                    && !self_closing
                {
                    item_depth = Some(stack.len());
                    current_item = Some(ContainerItem::default());
                }
                if !self_closing {
                    stack.push(scope);
                } else if item_depth.is_some() && current_item.is_some() && el_name == "rdf:li" {
                    // 罕见的自闭合 li
                    if let Some(item) = current_item.take() {
                        info.container_items.push(item);
                        item_depth = None;
                    }
                }
                i = next;
            }
            _ => i += 1,
        }
    }
    if let Some(item) = current_item.take() {
        info.container_items.push(item);
    }
    // 过滤掉空条目（不是 Directory 里的 li）
    info.container_items.retain(|it| {
        it.mime.is_some() || it.semantic.is_some() || it.length.is_some() || it.padding.is_some()
    });
    info
}

fn apply_item_attr(item: &mut Option<ContainerItem>, namespace: &str, local: &str, value: &str) {
    let target = match item {
        Some(t) => t,
        None => return,
    };
    match local {
        "Mime" => target.mime = Some(value.to_string()),
        "Semantic" => target.semantic = Some(value.to_string()),
        "Length" => target.length = value.trim().parse::<u64>().ok(),
        "Padding" => target.padding = value.trim().parse::<u64>().ok(),
        _ => {
            let _ = namespace;
        }
    }
}

/// 扫描一个标签直到未引用的 `>`，返回 `(tag_inner, next_index)`。
fn scan_tag(bytes: &[u8], start: usize) -> Option<(&str, usize)> {
    let mut i = start;
    let mut quote: Option<u8> = None;
    while i < bytes.len() {
        let b = bytes[i];
        match quote {
            Some(q) => {
                if b == q {
                    quote = None;
                }
            }
            None => {
                if b == b'"' || b == b'\'' {
                    quote = Some(b);
                } else if b == b'>' {
                    let s = std::str::from_utf8(&bytes[start..i]).ok()?;
                    return Some((s, i + 1));
                }
            }
        }
        i += 1;
    }
    None
}

fn split_name(tag: &str) -> (String, &str) {
    let trimmed = tag.trim_start();
    let end = trimmed
        .find(|c: char| c.is_whitespace())
        .unwrap_or(trimmed.len());
    (trimmed[..end].to_string(), &trimmed[end..])
}

fn parse_attributes(text: &str) -> Vec<(String, String)> {
    let mut out = Vec::new();
    let bytes = text.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() {
        while i < bytes.len() && bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        if i >= bytes.len() {
            break;
        }
        let name_start = i;
        while i < bytes.len() && bytes[i] != b'=' && !bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        let name = text[name_start..i].trim().to_string();
        while i < bytes.len() && bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        if i >= bytes.len() || bytes[i] != b'=' {
            // 属性名后没有 '='（畸形），跳到下一个空白
            continue;
        }
        i += 1;
        while i < bytes.len() && bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        if i >= bytes.len() {
            break;
        }
        let quote = bytes[i];
        if quote != b'"' && quote != b'\'' {
            // 未加引号：一直读到空白
            let vstart = i;
            while i < bytes.len() && !bytes[i].is_ascii_whitespace() {
                i += 1;
            }
            if !name.is_empty() {
                out.push((name, decode_entities(&text[vstart..i])));
            }
            continue;
        }
        i += 1;
        let vstart = i;
        while i < bytes.len() && bytes[i] != quote {
            i += 1;
        }
        if i > bytes.len() {
            break;
        }
        if !name.is_empty() {
            out.push((name, decode_entities(&text[vstart..i])));
        }
        i += 1;
    }
    out
}

/// 解码 XML 实体（`&amp;` `&lt;` `&gt;` `&quot;` `&apos;` 与数字实体）。
pub fn decode_entities(input: &str) -> String {
    if !input.contains('&') {
        return input.to_string();
    }
    let mut out = String::with_capacity(input.len());
    let bytes = input.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'&' {
            if let Some(semi) = input[i..].find(';') {
                let entity = &input[i + 1..i + semi];
                let decoded = match entity {
                    "amp" => Some('&'),
                    "lt" => Some('<'),
                    "gt" => Some('>'),
                    "quot" => Some('"'),
                    "apos" => Some('\''),
                    _ => {
                        if let Some(hex) = entity
                            .strip_prefix("#x")
                            .or_else(|| entity.strip_prefix("#X"))
                        {
                            u32::from_str_radix(hex, 16).ok().and_then(char::from_u32)
                        } else if let Some(dec) = entity.strip_prefix('#') {
                            dec.parse::<u32>().ok().and_then(char::from_u32)
                        } else {
                            None
                        }
                    }
                };
                if let Some(c) = decoded {
                    out.push(c);
                    i += semi + 1;
                    continue;
                }
            }
        }
        // 非 ASCII 安全推进：按字符复制
        let ch = input[i..].chars().next().unwrap_or('&');
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    const STANDARD_XMP: &str = r#"<?xpacket begin="" id="W5M0MpCehiHzreSzNTczkc9d"?>
<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="Adobe XMP Core 5.1.0-jc003">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about=""
    xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
    xmlns:Container="http://ns.google.com/photos/1.0/container/"
    xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
    GCamera:MotionPhoto="1"
    GCamera:MotionPhotoVersion="1"
    GCamera:MotionPhotoPresentationTimestampUs="1776527">
   <Container:Directory>
    <rdf:Seq>
     <rdf:li rdf:parseType="Resource">
      <Container:Item Item:Mime="image/jpeg" Item:Length="0" Item:Semantic="Primary"/>
     </rdf:li>
     <rdf:li rdf:parseType="Resource">
      <Container:Item Item:Mime="video/mp4" Item:Length="800000" Item:Semantic="MotionPhoto"/>
     </rdf:li>
    </rdf:Seq>
   </Container:Directory>
  </rdf:Description>
 </rdf:RDF>
</x:xmpmeta>
<?xpacket end="w"?>"#;

    fn standard() -> XmpInfo {
        parse(STANDARD_XMP.as_bytes()).unwrap()
    }

    #[test]
    fn parses_standard_motion_photo_flags() {
        let x = standard();
        assert!(x.is_standard_motion_photo());
        assert!(!x.is_legacy_microvideo());
        assert_eq!(x.presentation_timestamp_us(), Some(1_776_527));
        assert_eq!(x.get_u64(NS_GOOGLE_CAMERA, "MotionPhotoVersion"), Some(1));
        assert!(x.has_rdf_description);
    }

    #[test]
    fn parses_container_directory_in_document_order() {
        let x = standard();
        assert_eq!(x.container_items.len(), 2, "items: {:?}", x.container_items);
        assert!(x.container_items[0].is_primary());
        assert_eq!(x.container_items[0].length, Some(0));
        assert!(x.container_items[0].is_length_zero());
        assert!(x.container_items[1].is_video());
        assert_eq!(x.container_items[1].mime.as_deref(), Some("video/mp4"));
        assert_eq!(x.container_items[1].length, Some(800_000));
    }

    #[test]
    fn parses_legacy_microvideo_in_different_namespace() {
        // 小米传统格式：属性可能以 `GCamera:MicroVideoOffset` 出现却没有标准命名空间，
        // 或者使用不同前缀。解析必须按局部名与命名空间兼容。
        let xmp = r#"<x:xmpmeta xmlns:x="adobe:ns:meta/">
  <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
    <rdf:Description rdf:about="" xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
      GCamera:MicroVideo="1" GCamera:MicroVideoOffset="1024000"
      GCamera:MicroVideoVersion="1"/>
  </rdf:RDF>
</x:xmpmeta>"#;
        let x = parse(xmp.as_bytes()).unwrap();
        assert!(x.is_legacy_microvideo());
        assert!(!x.is_standard_motion_photo());
        assert_eq!(x.micro_video_video_length(), Some(1_024_000));
    }

    #[test]
    fn namespace_mapping_survives_prefix_renames() {
        // 同一份语义用不同前缀书写，按 URI 取值必须一致
        let xmp = r#"<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
        <rdf:Description xmlns:zzz="http://ns.google.com/photos/1.0/camera/" zzz:MotionPhoto="1" zzz:MotionPhotoPresentationTimestampUs="0"/>
        </rdf:RDF></x:xmpmeta>"#;
        let x = parse(xmp.as_bytes()).unwrap();
        assert!(x.is_standard_motion_photo());
        assert_eq!(x.presentation_timestamp_us(), Some(0));
        assert_eq!(
            x.namespaces.get("zzz").map(String::as_str),
            Some(NS_GOOGLE_CAMERA)
        );
    }

    #[test]
    fn decodes_xml_entities_and_quotes() {
        assert_eq!(
            decode_entities("a &amp; b &lt;c&gt; &quot;d&quot; &apos;e&apos;"),
            "a & b <c> \"d\" 'e'"
        );
        assert_eq!(decode_entities("&#x4F60;&#22909;"), "你好");
        let xmp = r#"<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
        <rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/" GCamera:MotionPhoto='1' GCamera:Note="x &amp; y"/>
        </rdf:RDF></x:xmpmeta>"#;
        let x = parse(xmp.as_bytes()).unwrap();
        assert_eq!(x.get(NS_GOOGLE_CAMERA, "Note"), Some("x & y"));
        assert!(x.is_standard_motion_photo());
    }

    #[test]
    fn comments_and_cdata_do_not_break_parsing() {
        let xmp = r#"<x:xmpmeta xmlns:x="adobe:ns:meta/"><!-- <rdf:Description GCamera:MotionPhoto="0"/> --><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
        <rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/" GCamera:MotionPhoto="1"><![CDATA[ <not a tag> ]]></rdf:Description>
        </rdf:RDF></x:xmpmeta>"#;
        let x = parse(xmp.as_bytes()).unwrap();
        assert!(x.is_standard_motion_photo());
    }

    #[test]
    fn rejects_non_xmp_payloads() {
        assert!(parse(b"not xml at all").is_none());
        assert!(parse(&[0xff, 0xd8, 0xff, 0xe0]).is_none());
        assert!(parse("".as_bytes()).is_none());
    }

    #[test]
    fn malformed_xmp_never_panics() {
        let cases: Vec<&[u8]> = vec![
            b"<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" rdf:RDF",
            b"<rdf:Description xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\" GCamera:MotionPhoto=",
            b"<x:xmpmeta><rdf:RDF><rdf:Description><Container:Directory><rdf:Seq><rdf:li",
            b"<x:xmpmeta><rdf:RDF><rdf:Description a='\"' b=\"'\"/>",
            "\u{0}\u{1}\u{2}xmpmeta".as_bytes(),
        ];
        for c in cases {
            let _ = parse(c);
        }
    }

    #[test]
    fn numeric_entities_with_invalid_codepoint_are_kept_as_text() {
        assert_eq!(decode_entities("&#x110000;"), "&#x110000;");
    }
}
