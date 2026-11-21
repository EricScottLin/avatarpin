"""极简 PNG 读写（纯标准库）：生成测试素材、校验导出结果。

为什么不用 Pillow：CI 与开发机不应依赖第三方 Python 包；仓库里的合成样本只需要
RGBA/RGB 的读写和基础绘制能力，标准库的 zlib + struct 足够。

约定：内部图像一律表示为 (width, height, bytearray RGBA)。
"""

from __future__ import annotations

import struct
import zlib


class Image:
    __slots__ = ("width", "height", "data")

    def __init__(self, width: int, height: int, color=(0, 0, 0, 255)) -> None:
        self.width = width
        self.height = height
        self.data = bytearray(bytes(color) * (width * height))

    # ---- 基本访问 ----
    def get(self, x: int, y: int):
        i = (y * self.width + x) * 4
        return tuple(self.data[i : i + 4])

    def put(self, x: int, y: int, color) -> None:
        if 0 <= x < self.width and 0 <= y < self.height:
            i = (y * self.width + x) * 4
            self.data[i : i + 4] = bytes(color)

    def blend(self, x: int, y: int, color, alpha: float = 1.0) -> None:
        if not (0 <= x < self.width and 0 <= y < self.height) or alpha <= 0:
            return
        i = (y * self.width + x) * 4
        inv = 1.0 - alpha
        for k in range(3):
            self.data[i + k] = int(self.data[i + k] * inv + color[k] * alpha)
        self.data[i + 3] = 255

    # ---- 绘制 ----
    def ellipse(self, cx: float, cy: float, rx: float, ry: float, color, soft: bool = False) -> None:
        x0, x1 = max(0, int(cx - rx)), min(self.width - 1, int(cx + rx) + 1)
        y0, y1 = max(0, int(cy - ry)), min(self.height - 1, int(cy + ry) + 1)
        for y in range(y0, y1 + 1):
            for x in range(x0, x1 + 1):
                dx = (x + 0.5 - cx) / rx
                dy = (y + 0.5 - cy) / ry
                d = dx * dx + dy * dy
                if d > 1:
                    continue
                alpha = min(1.0, (1 - d) * 6) if soft else min(1.0, (1 - d) * 200 + 0.6)
                self.blend(x, y, color, alpha)

    def fill_rect(self, x0: int, y0: int, w: int, h: int, color) -> None:
        for y in range(max(0, y0), min(self.height, y0 + h)):
            base = (y * self.width + max(0, x0)) * 4
            row = bytes(color) * max(0, min(self.width, x0 + w) - max(0, x0))
            self.data[base : base + len(row)] = row

    def gradient(self, top, bottom) -> None:
        for y in range(self.height):
            t = y / max(1, self.height - 1)
            color = [int(top[k] * (1 - t) + bottom[k] * t) for k in range(3)] + [255]
            base = y * self.width * 4
            self.data[base : base + self.width * 4] = bytes(color) * self.width

    # ---- 编解码 ----
    def to_png(self) -> bytes:
        raw = bytearray()
        stride = self.width * 4
        for y in range(self.height):
            raw.append(0)
            raw.extend(self.data[y * stride : (y + 1) * stride])
        return encode_png(self.width, self.height, bytes(raw))


def _chunk(kind: bytes, payload: bytes) -> bytes:
    return (
        struct.pack(">I", len(payload))
        + kind
        + payload
        + struct.pack(">I", zlib.crc32(kind + payload) & 0xFFFFFFFF)
    )


def encode_png(width: int, height: int, raw_rows: bytes) -> bytes:
    header = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
    return (
        b"\x89PNG\r\n\x1a\n"
        + _chunk(b"IHDR", header)
        + _chunk(b"IDAT", zlib.compress(bytes(raw_rows), 9))
        + _chunk(b"IEND", b"")
    )


def decode_png(blob: bytes) -> Image:
    assert blob[:8] == b"\x89PNG\r\n\x1a\n", "not a PNG"
    i = 8
    width = height = None
    color_type = None
    idat = bytearray()
    while i < len(blob):
        (length,) = struct.unpack(">I", blob[i : i + 4])
        kind = blob[i + 4 : i + 8]
        payload = blob[i + 8 : i + 8 + length]
        i += 12 + length
        if kind == b"IHDR":
            width, height, _depth, color_type = struct.unpack(">IIBB", payload[:10])
        elif kind == b"IDAT":
            idat.extend(payload)
        elif kind == b"IEND":
            break
    assert width and height, "missing IHDR"
    channels = {6: 4, 2: 3}[color_type]
    raw = zlib.decompress(bytes(idat))
    stride = width * channels
    img = Image(width, height)
    prev = bytearray(stride)
    pos = 0
    for y in range(height):
        filt = raw[pos]
        pos += 1
        line = bytearray(raw[pos : pos + stride])
        pos += stride
        if filt == 1:
            for k in range(channels, stride):
                line[k] = (line[k] + line[k - channels]) & 0xFF
        elif filt == 2:
            for k in range(stride):
                line[k] = (line[k] + prev[k]) & 0xFF
        elif filt == 3:
            for k in range(stride):
                left = line[k - channels] if k >= channels else 0
                line[k] = (line[k] + ((left + prev[k]) >> 1)) & 0xFF
        elif filt == 4:
            for k in range(stride):
                a = line[k - channels] if k >= channels else 0
                b = prev[k]
                c = prev[k - channels] if k >= channels else 0
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                pred = a if pa <= pb and pa <= pc else (b if pb <= pc else c)
                line[k] = (line[k] + pred) & 0xFF
        for x in range(width):
            src = x * channels
            dst = (y * width + x) * 4
            img.data[dst : dst + 3] = line[src : src + 3]
            img.data[dst + 3] = line[src + 3] if channels == 4 else 255
        prev = line
    return img
