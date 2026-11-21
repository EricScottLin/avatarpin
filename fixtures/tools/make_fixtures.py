#!/usr/bin/env python3
"""重建全部合成测试样本，并输出匿名 manifest。

用法：
    python3 fixtures/tools/make_fixtures.py [--out fixtures/media]
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import struct
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import motioneer as mp  # noqa: E402

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def sha256(blob: bytes) -> str:
    return hashlib.sha256(blob).hexdigest()


def jpeg_dimensions(blob: bytes) -> tuple[int, int]:
    i = 2
    while i + 9 < len(blob):
        if blob[i] != 0xFF:
            i += 1
            continue
        marker = blob[i + 1]
        if marker in (0xC0, 0xC1, 0xC2):
            h, w = struct.unpack(">HH", blob[i + 5 : i + 9])
            return w, h
        if marker == 0xD8 or marker == 0xD9 or 0xD0 <= marker <= 0xD7:
            i += 2
            continue
        (length,) = struct.unpack(">H", blob[i + 2 : i + 4])
        i += 2 + length
    raise ValueError("no SOF found")


def corrupt_length(blob: bytes) -> bytes:
    """把 XMP 里声明的视频长度改小 100 字节，模拟“偏移量过期”的畸形封装。"""
    # 定位到「视频项」的 Length：它在 Item:Semantic="MotionPhoto" 之前，
    # 且整份 XMP 里 Item:Length 出现两次（主图为 0）
    idx = blob.find(b'Item:Semantic="MotionPhoto"')
    assert idx > 0
    start = blob.rfind(b'Item:Length="', 0, idx)
    assert start > 0
    start += len(b'Item:Length="')
    end = blob.find(b'"', start)
    original = blob[start:end].decode()
    patched = str(int(original) - 100)
    # 必须等长替换，否则 XMP 包会错位
    assert len(patched) == len(original), (original, patched)
    return blob[:start] + patched.encode() + blob[end:]


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", default=os.path.join(ROOT, "media"))
    args = parser.parse_args()
    os.makedirs(args.out, exist_ok=True)

    standard = mp.build_standard_motion_photo(duration_ms=3000, audio=True, presentation_us=500_000)
    silent = mp.build_standard_motion_photo(duration_ms=3000, audio=False, presentation_us=500_000)
    no_ts = mp.build_standard_motion_photo(duration_ms=2000, audio=True, presentation_us=None)
    legacy = mp.build_microvideo()
    plain = mp.build_plain_jpeg()
    bad = corrupt_length(standard)

    cases = [
        ("standard-3s-audio.jpg", standard, {
            "motionPhoto": True,
            "family": "standardMotionPhoto",
            "durationMs": 3000,
            "hasAudio": True,
            "presentationUs": 500_000,
            "coverMs": 500,
        }),
        ("standard-3s-silent.jpg", silent, {
            "motionPhoto": True,
            "family": "standardMotionPhoto",
            "durationMs": 3000,
            "hasAudio": False,
            "presentationUs": 500_000,
            "coverMs": 500,
        }),
        ("standard-no-timestamp.jpg", no_ts, {
            "motionPhoto": True,
            "family": "standardMotionPhoto",
            "durationMs": 2000,
            "hasAudio": True,
            "presentationUs": None,
            "coverMs": 1000,
        }),
        ("legacy-microvideo.jpg", legacy, {
            "motionPhoto": True,
            "family": "legacyMotionPhoto",
            "durationMs": 1500,
            "hasAudio": True,
            "presentationUs": 900_000,
            "coverMs": 900,
        }),
        ("plain-photo.jpg", plain, {"motionPhoto": False}),
        ("corrupt-length.jpg", bad, {"motionPhoto": "error", "expectedError": "length mismatch"}),
    ]

    samples = []
    for name, blob, expected in cases:
        path = os.path.join(args.out, name)
        with open(path, "wb") as fh:
            fh.write(blob)
        width, height = jpeg_dimensions(blob)
        digest = sha256(blob)
        samples.append({
            "id": os.path.splitext(name)[0],
            "file": f"media/{name}",
            "bytes": len(blob),
            "sha256": digest,
            "mime": "image/jpeg",
            "width": width,
            "height": height,
            "privacy": "synthetic",
            "generator": "fixtures/tools/make_fixtures.py",
            "expected": expected,
        })
        print(f"wrote {name}: {len(blob)} bytes sha256={digest[:16]}…")

    manifest_path = os.path.join(ROOT, "manifest.json")
    existing = {}
    if os.path.exists(manifest_path):
        with open(manifest_path, encoding="utf-8") as fh:
            existing = json.load(fh)
    data = {
        "schemaVersion": 1,
        "generatedBy": "fixtures/tools/make_fixtures.py",
        "note": "合成样本不含真实人脸/隐私；真机样本仅在 deviceSamples 中匿名登记，媒体不进仓库。",
        "samples": samples,
        "deviceSamples": existing.get("deviceSamples", []),
    }
    with open(manifest_path, "w", encoding="utf-8") as fh:
        json.dump(data, fh, ensure_ascii=False, indent=2)
        fh.write("\n")
    print(f"manifest: {manifest_path} ({len(samples)} synthetic samples)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
