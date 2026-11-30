"""生成 iOS 应用图标（1024×1024，无 alpha，App Store 要求）。

为什么用脚本而不是直接提交一张图：图标是与 Android 自适应图标（`res/drawable/ic_launcher_foreground.xml`）
同一套视觉——深色底 `#101216` + 橙色圆环 `#FF7A45` + 人物剪影。脚本能让两端在改配色时同步，
也能让「图标为什么长这样」有据可查。

Android 侧是矢量 adaptive icon，无需位图；iOS 侧必须提供 1024×1024 PNG 且**不能有透明通道**
（App Store 会拒绝带 alpha 的图标，系统自己会做圆角裁切）。

用法：

    python3 tools/make_icon.py            # 重新生成（需要 Pillow）
    python3 tools/make_icon.py --check    # 只校验现有文件是否符合要求

依赖 Pillow 只在生成时需要；CI 的 `check_project.py` 用标准库读 PNG 头做校验，
不引入 Pillow 依赖（见 `ios/scripts/check_project.py` 的 AppIcon 检查）。
"""

from __future__ import annotations

import struct
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
IOS_ICON = ROOT / "ios/AvatarPin/Resources/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png"

SIZE = 1024

# 与 Android 保持一致（res/values/ic_launcher_background.xml 与 ic_launcher_foreground.xml）
BACKGROUND = (0x10, 0x12, 0x16)
ACCENT = (0xFF, 0x7A, 0x45)


def png_header(path: Path) -> tuple[int, int, int]:
    """返回 (width, height, color_type) —— 只读 PNG 头，不需要 Pillow。"""
    data = path.read_bytes()
    if not data.startswith(b"\x89PNG\r\n\x1a\n"):
        raise ValueError(f"{path} 不是 PNG")
    width, height = struct.unpack(">II", data[16:24])
    color_type = data[25]
    return width, height, color_type


def check() -> int:
    problems = []
    if not IOS_ICON.is_file():
        problems.append(f"缺少图标文件：{IOS_ICON.relative_to(ROOT)}")
    else:
        width, height, color_type = png_header(IOS_ICON)
        if (width, height) != (SIZE, SIZE):
            problems.append(f"尺寸必须是 {SIZE}×{SIZE}，实际 {width}×{height}")
        # 0=灰度, 2=RGB, 3=调色板, 4=灰度+alpha, 6=RGBA
        if color_type in (4, 6):
            problems.append(f"App Store 图标不能有透明通道（PNG color type={color_type}）")
    for item in problems:
        print(f"FAIL: {item}")
    if problems:
        return 1
    print(f"OK: {IOS_ICON.relative_to(ROOT)}（1024×1024，无 alpha）")
    return 0


def render() -> None:
    from PIL import Image, ImageDraw

    image = Image.new("RGB", (SIZE, SIZE), BACKGROUND)
    draw = ImageDraw.Draw(image)

    center = SIZE / 2
    # 圆环（与 Android 前景一致：外径 38/54，这里按 1024 等比放大）
    ring_outer = SIZE * (38 / 108)
    ring_width = SIZE * (8 / 108)
    draw.ellipse(
        [center - ring_outer, center - ring_outer, center + ring_outer, center + ring_outer],
        outline=ACCENT,
        width=int(ring_width),
    )

    # 人物剪影：头（圆）+ 肩（椭圆下半部），和 Android 的 path 几何接近
    head_r = SIZE * (10 / 108)
    head_cy = center - SIZE * (10 / 108)
    draw.ellipse([center - head_r, head_cy - head_r, center + head_r, head_cy + head_r], fill=ACCENT)

    shoulder_half = SIZE * (20 / 108)
    shoulder_top = center + SIZE * (6 / 108)
    shoulder_bottom = center + SIZE * (26 / 108)
    draw.ellipse(
        [center - shoulder_half, shoulder_top, center + shoulder_half, shoulder_bottom],
        fill=ACCENT,
    )
    # 把肩部上缘削平成"衣领"，避免看起来像第二个圆
    draw.rectangle(
        [center - shoulder_half, shoulder_top, center + shoulder_half, shoulder_top + SIZE * 0.02],
        fill=BACKGROUND,
    )

    IOS_ICON.parent.mkdir(parents=True, exist_ok=True)
    image.save(IOS_ICON, format="PNG", optimize=True)
    print(f"已生成 {IOS_ICON.relative_to(ROOT)}（{SIZE}×{SIZE}, RGB, 无 alpha）")


def main() -> int:
    if "--check" in sys.argv:
        return check()
    try:
        import PIL  # noqa: F401
    except ImportError:
        print("需要 Pillow 才能生成图标：pip install pillow")
        return 1
    render()
    return check()


if __name__ == "__main__":
    sys.exit(main())
