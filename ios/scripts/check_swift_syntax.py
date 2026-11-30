#!/usr/bin/env python3
"""用 Swift Linux 工具链对 iOS 源码做**语法解析**（`swiftc -parse`）。

## 为什么需要它

iOS 端的 CI 在 Linux 上跑（没有 macOS），`xcodebuild` 用不了。静态脚本
`check_project.py` 能验证工程结构与契约一致，但**看不出语法错误**——一个漏掉的括号、
写错的关键字、不完整的字符串插值，都要等到有人在 macOS 上打开 Xcode 才会暴露。

`swiftc -parse` 不做类型检查、不解析 import，因此不需要 UIKit/SwiftUI，可以在 Linux 上跑。
这**不能**替代 `xcodebuild`（类型错误、API 误用、可用性注解都检查不到），
但是它把"语法级错误"的发现时间从"等 mac"提前到每次 PR。

## 用法

```bash
# 需要 PATH 里有 swiftc（或设置 SWIFTC 环境变量）
python3 ios/scripts/check_swift_syntax.py            # 解析全部 Swift 源码
python3 ios/scripts/check_swift_syntax.py --verbose  # 打印每个文件
```

退出码：0 = 全部通过；1 = 有语法错误或找不到工具链（找不到工具链算失败，
避免"没装 Swift"被误读成"语法没问题"）。
"""

from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
IOS_DIR = HERE.parent


def find_swiftc() -> str | None:
    candidate = os.environ.get("SWIFTC")
    if candidate and Path(candidate).is_file():
        return candidate
    found = shutil.which("swiftc")
    if found:
        return found
    # 常见的解压位置（本地开发与 CI 都往这里找）
    for pattern in ("/opt/swift*/usr/bin/swiftc", "/tmp/swift*/usr/bin/swiftc", "/usr/share/swift/usr/bin/swiftc"):
        for path in sorted(Path("/").glob(pattern.lstrip("/"))):
            if path.is_file():
                return str(path)
    return None


def swift_sources() -> list[Path]:
    """App 与测试源码（都是会被 Swift 编译器解析的 .swift 文件）。"""
    files = sorted(IOS_DIR.glob("AvatarPin/**/*.swift")) + sorted(IOS_DIR.glob("AvatarPinTests/**/*.swift"))
    return files


def main() -> int:
    parser = argparse.ArgumentParser(description="Swift 语法解析检查（Linux 可跑）")
    parser.add_argument("--verbose", action="store_true", help="打印每个文件")
    args = parser.parse_args()

    swiftc = find_swiftc()
    if swiftc is None:
        print("FAIL: 找不到 swiftc。")
        print("  这不是“语法没问题”，而是“没有工具链可以检查”。")
        print("  Ubuntu 可安装 https://download.swift.org 的 Linux 工具链；")
        print("  或设置 SWIFTC=/path/to/swiftc。")
        return 1

    version = subprocess.run([swiftc, "--version"], capture_output=True, text=True)
    print(f"swiftc: {swiftc}")
    print(version.stdout.strip().splitlines()[0] if version.stdout else "(无法读取版本)")

    sources = swift_sources()
    if not sources:
        print("FAIL: 没找到任何 Swift 源码（路径是否变化？）")
        return 1
    print(f"待解析文件：{len(sources)}")

    for source in sources:
        if args.verbose:
            print(f"  解析 {source.relative_to(IOS_DIR)}")

    # 逐文件解析：仓库里有两个同名文件（`Faces/FaceTrack.swift` 与 `Models/FaceTrack.swift`），
    # 一次性传多个文件时 swiftc 会因为"filename used twice"直接报错。
    # 逐文件解析牺牲了跨文件的重复定义检查（那本来就属于类型检查，不在 -parse 范围内），
    # 换来的是精确到文件的错误定位。
    failures: list[tuple[Path, str]] = []
    for source in sources:
        result = subprocess.run(
            [swiftc, "-parse", "-swift-version", "5", str(source)],
            capture_output=True,
            text=True,
        )
        if result.returncode != 0:
            output = (result.stdout + result.stderr).strip()
            failures.append((source.relative_to(IOS_DIR), output))
            if args.verbose:
                print(f"  ✗ {source.relative_to(IOS_DIR)}")

    if not failures:
        print(f"PASS：{len(sources)} 个 Swift 文件语法解析通过")
        print("注意：`-parse` 只做语法解析，不能替代 macOS 上的 `xcodebuild`（类型检查/API 可用性不在覆盖范围内）。")
        return 0

    print(f"FAIL: {len(failures)} 个文件语法解析报错")
    for path, output in failures:
        print(f"\n===== {path} =====")
        print(output)
    return 1


if __name__ == "__main__":
    sys.exit(main())
