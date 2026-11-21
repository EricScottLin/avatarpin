"""合成动态照片测试素材（JPEG + 尾部 MP4 + XMP Container Directory）。

测试素材必须“可合法分发、不含真实人脸/隐私”，因此仓库只提交生成脚本与匿名 manifest，
样本本身可随时重建（`python tools/fixtures/make_fixtures.py`）。

这里手工构造最小的、结构合法的：
* JPEG 主图（SOI + APP1 XMP + SOF0 + SOS + 扫描数据 + EOI）；
* MP4 视频（ftyp + moov(mvhd + trak(hdlr)) + mdat，含可选音频轨）；
* 标准 Motion Photo 1.0 的 XMP（Camera/Container/Item 命名空间）。

注意：这是“封装结构”样本，不是可拍照的像素内容；Android/iOS 真机相册识别仍必须用
真实拍摄设备跑（见 docs/DEVICE_TEST_CHECKLIST.md）。
"""

from __future__ import annotations

import struct


# ---------------------------------------------------------------- JPEG


def _seg(marker: int, payload: bytes) -> bytes:
    return b"\xff" + bytes([marker]) + struct.pack(">H", len(payload) + 2) + payload


def make_jpeg(xmp: bytes | None = None, width: int = 64, height: int = 48, grey: int = 0x80) -> bytes:
    out = bytearray(b"\xff\xd8")
    out += _seg(0xE0, b"JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00")
    if xmp is not None:
        out += _seg(0xE1, b"http://ns.adobe.com/xap/1.0/\x00" + xmp)
    # SOF0
    out += _seg(
        0xC0,
        bytes([8]) + struct.pack(">HH", height, width) + bytes([1, 0x01, 0x11, 0x00]),
    )
    # DHT（最小编码表，只为结构完整）
    out += _seg(0xC4, bytes([0x00]) + bytes([1] + [0] * 15) + bytes([0]))
    # SOS
    out += _seg(0xDA, bytes([1, 0x01, 0x00, 0x00, 0x3F, 0x00]))
    # 扫描数据：不能出现裸 0xFF（用 0xFF00 填充）
    out += bytes([grey & 0x7F]) * 16 + b"\xff\x00" + bytes([0x11]) * 16
    out += b"\xff\xd9"
    return bytes(out)


# ---------------------------------------------------------------- MP4


def _box(kind: bytes, payload: bytes) -> bytes:
    return struct.pack(">I", len(payload) + 8) + kind + payload


def make_mp4(duration_ms: int = 3000, audio: bool = True, video_codec: bytes = b"avc1") -> bytes:
    timescale = 1000
    duration = duration_ms
    mvhd = bytearray(100)  # version 0 + flags + times/dates/timescale/duration/rate/…
    struct.pack_into(">I", mvhd, 12, timescale)
    struct.pack_into(">I", mvhd, 16, duration)
    struct.pack_into(">I", mvhd, 20, 0x00010000)  # rate 1.0
    struct.pack_into(">H", mvhd, 24, 0x0100)  # volume 1.0
    moov_children = _box(b"mvhd", bytes(mvhd))
    handlers = [b"vide"] + ([b"soun"] if audio else [])
    for handler in handlers:
        stsd_entry = _box(video_codec if handler == b"vide" else b"mp4a", bytes(78))
        stsd = _box(b"stsd", struct.pack(">II", 0, 1) + stsd_entry)
        stbl = _box(b"stbl", stsd + _box(b"stts", b"\x00\x00\x00\x00\x00\x00\x00\x00") + _box(b"stsc", b"\x00\x00\x00\x00\x00\x00\x00\x00") + _box(b"stsz", b"\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00") + _box(b"stco", b"\x00\x00\x00\x00\x00\x00\x00\x00"))
        minf = _box(b"minf", stbl)
        hdlr = _box(b"hdlr", b"\x00\x00\x00\x00" + bytes(4) + handler + bytes(12) + b"\x00")
        mdhd = _box(b"mdhd", bytearray(24))
        mdia = _box(b"mdia", mdhd + hdlr + minf)
        tkhd = _box(b"tkhd", bytearray(84))
        trak = _box(b"trak", tkhd + mdia)
        moov_children += trak
    moov = _box(b"moov", moov_children)
    ftyp = _box(b"ftyp", b"mp42" + b"\x00\x00\x00\x00" + b"isom" + b"mp42" + b"avc1")
    mdat = _box(b"mdat", bytes([0xAA]) * 256)
    return ftyp + moov + mdat


# ---------------------------------------------------------------- XMP


NS_X = "adobe:ns:meta/"
NS_RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"
NS_CAMERA = "http://ns.google.com/photos/1.0/camera/"
NS_CONTAINER = "http://ns.google.com/photos/1.0/container/"
NS_ITEM = "http://ns.google.com/photos/1.0/container/item/"


def make_standard_xmp(video_length: int, presentation_us: int | None, video_mime: str = "video/mp4") -> bytes:
    # 注意：XMP 里只能出现一处 MotionPhotoPresentationTimestampUs，
    # 否则扫描式解析器（Rust/Android）会取到先出现的那个值。
    ts_attr = "" if presentation_us is None else (
        f'\n    GCamera:MotionPhotoPresentationTimestampUs="{presentation_us}"'
    )
    xml = f"""<?xpacket begin="" id="W5M0MpCehiHzreSzNTczkc9d"?>
<x:xmpmeta xmlns:x="{NS_X}">
 <rdf:RDF xmlns:rdf="{NS_RDF}">
  <rdf:Description rdf:about=""
    xmlns:GCamera="{NS_CAMERA}"
    GCamera:MotionPhoto="1"
    GCamera:MotionPhotoVersion="1"{ts_attr}>
   <Container:Directory xmlns:Container="{NS_CONTAINER}">
    <rdf:Seq>
     <rdf:li rdf:parseType="Resource">
      <Container:Item xmlns:Item="{NS_ITEM}" Item:Mime="image/jpeg" Item:Length="0" Item:Semantic="Primary"/>
     </rdf:li>
     <rdf:li rdf:parseType="Resource">
      <Container:Item xmlns:Item="{NS_ITEM}" Item:Mime="{video_mime}" Item:Length="{video_length}" Item:Semantic="MotionPhoto"/>
     </rdf:li>
    </rdf:Seq>
   </Container:Directory>
  </rdf:Description>
 </rdf:RDF>
</x:xmpmeta>
<?xpacket end="w"?>"""
    return xml.encode("utf-8")


def make_microvideo_xmp(video_length: int) -> bytes:
    xml = f"""<x:xmpmeta xmlns:x="{NS_X}"><rdf:RDF xmlns:rdf="{NS_RDF}">
      <rdf:Description xmlns:GCamera="{NS_CAMERA}" GCamera:MicroVideo="1"
        GCamera:MicroVideoVersion="1" GCamera:MicroVideoOffset="{video_length}"
        GCamera:MicroVideoPresentationTimestampUs="900000"/>
    </rdf:RDF></x:xmpmeta>"""
    return xml.encode("utf-8")


def build_standard_motion_photo(
    *,
    width: int = 320,
    height: int = 240,
    duration_ms: int = 3000,
    audio: bool = True,
    presentation_us: int | None = 500_000,
    xmp_padding: int = 0,
) -> bytes:
    """标准 Motion Photo 1.0：JPEG（含 XMP）+ 视频。"""
    video = make_mp4(duration_ms=duration_ms, audio=audio)
    # XMP 里要写视频长度；视频长度已知，主图长度不依赖 XMP 长度 → 先构造一次求长度
    xml = make_standard_xmp(len(video), presentation_us)
    if xmp_padding:
        xml += b" " * xmp_padding
    jpeg = make_jpeg(xmp=xml, width=width, height=height)
    return jpeg + video


def build_microvideo() -> bytes:
    video = make_mp4(duration_ms=1500, audio=True)
    xml = make_microvideo_xmp(len(video))
    return make_jpeg(xmp=xml) + video


def build_plain_jpeg() -> bytes:
    return make_jpeg(xmp=None)
