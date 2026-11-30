#!/usr/bin/env python3
"""变异测试：证明 `check_project.py` 真的会失败，而不是永远打印 project OK。

## 为什么需要它

`ios/scripts/check_project.py` 是 Linux CI 上**唯一**的 iOS 闸门（没有 macOS 就跑不了
xcodebuild）。一个"恒真"的检查脚本比没有检查更危险：它会让团队以为工程是好的。

所以这里采用**变异测试**（mutation testing）：把 `ios/` 与 `contracts/` 复制到临时目录，
逐类注入真实缺陷，断言：

1. **基线**：未注入缺陷时必须 `project OK`、退出码 0（否则后面全部无意义）；
2. **每个变异**：必须非零退出，且输出里出现与缺陷对应的关键字（避免"因为别的原因碰巧失败"）；
3. 变异本身必须**真的改到了文件**（找不到目标文本就直接报错，防止源码重构后变异静默失效）。

最后一条尤其重要：如果某天源码改名，正则匹配不到，那么"变异生效失败"会让测试变成空转。
这里的做法是让"没匹配到"直接失败，逼着维护者同步更新变异清单。

## 用法

```bash
python3 ios/scripts/test_check_project.py            # 只打印汇总
python3 ios/scripts/test_check_project.py --verbose  # 每个变异打印注入内容与检出原因
```

退出码：0 = 全部变异被检出且基线通过；1 = 有变异漏检或基线就不通过。
"""

from __future__ import annotations

import argparse
import shutil
import subprocess
import sys
import tempfile
from dataclasses import dataclass
from pathlib import Path

HERE = Path(__file__).resolve().parent
IOS_DIR = HERE.parent
REPO_ROOT = IOS_DIR.parent
CHECK = IOS_DIR / "scripts" / "check_project.py"


@dataclass
class Mutation:
    """一类要注入的缺陷。"""

    name: str
    # 相对仓库根的文件路径
    target: str
    # 要被替换掉的原文（必须**恰好出现一次**，否则视为变异失效）
    old: str
    # 替换成的内容（表示"有缺陷"的版本）
    new: str
    # 脚本输出里必须出现的关键字（证明是被对应的检查抓到，而不是碰巧失败）
    expect: str
    # 该变异的做法是删除整个文件（old/new 仅用于确认删的是预期的那一个）
    delete_after_patch: bool = False
    # 删除时不需要核对内容（用于删除二进制文件，如 AppIcon PNG）
    delete_exact_file: bool = False


MUTATIONS: list[Mutation] = [
    Mutation(
        name="Swift 模型多声明一个 schema 没有的 JSON key",
        target="ios/AvatarPin/Models/Canvas.swift",
        old='private static let keys: Set<String> = ["orientation", "width", "height"]',
        new='private static let keys: Set<String> = ["orientation", "width", "height", "sneakyKey"]',
        expect="sneakyKey",
    ),
    Mutation(
        name="头像直径上限被放宽（0.45 → 0.5）",
        target="ios/AvatarPin/Models/StrictJSON.swift",
        old="static let lockedDiameterMax = 0.45",
        new="static let lockedDiameterMax = 0.5",
        expect="0.45",
    ),
    Mutation(
        name="朝向枚举少一个值（去掉 left）",
        target="ios/AvatarPin/Models/StrictJSON.swift",
        old='static let orientations = ["up", "right", "down", "left"]',
        new='static let orientations = ["up", "right", "down"]',
        expect="left",
    ),
    Mutation(
        name="禁用键清单漏项（移除 facePrint）",
        target="ios/AvatarPin/Models/StrictJSON.swift",
        old='"cloudId", "email", "phone", "facePrint", "biometricTemplate",',
        new='"cloudId", "email", "phone", "biometricTemplate",',
        expect="facePrint",
    ),
    Mutation(
        name="pbxproj 引用一个不存在的文件",
        target="ios/AvatarPin.xcodeproj/project.pbxproj",
        old='path = "still-photo.AvatarPinProject.json"',
        new='path = "deleted-example.json"',
        expect="deleted-example.json",
    ),
    Mutation(
        name="App 源码里出现联网调用",
        target="ios/AvatarPin/Media/PhotoLibraryService.swift",
        old="import Photos",
        new="import Photos\n// 变异测试注入\nlet mutatedUpload = URLSession.shared",
        expect="无网络请求",
    ),
    Mutation(
        name="把未验收的能力标成 verified",
        target="ios/AvatarPin/Media/ExportCapabilities.swift",
        old='''                displayName: "iPhone 实况照片",
                status: .codeReady,''',
        new='''                displayName: "iPhone 实况照片",
                status: .verified,''',
        expect="verified",
    ),
    Mutation(
        name="删掉一个测试文件",
        target="ios/AvatarPinTests/FaceTrackTests.swift",
        old="import XCTest",
        new="import XCTest\n// 变异测试：文件即将被删除，此内容不重要",
        expect="FaceTrackTests",
        delete_after_patch=True,
    ),
    Mutation(
        name="AppIcon 只有 Contents.json 声明、图片文件缺失",
        target="ios/AvatarPin/Resources/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png",
        old="",  # 该变异是删文件，old 不用
        new="",
        expect="AppIcon 文件存在",
        delete_after_patch=True,
        delete_exact_file=True,
    ),
    Mutation(
        name="去掉“缺头像素材必须拒绝导出”的闸门",
        target="ios/AvatarPin/Media/LivePhotoExporter.swift",
        old='''        // 0) 前置检查：缺头像素材时直接失败。绝不能把"灰色占位圆"写进成品。
        try request.project.validateForWrite()
        let missing = AvatarCompositor.missingAvatarRefs(in: request.project, provider: request.avatars)
        guard missing.isEmpty else { throw MediaError.missingAvatarImages(refs: missing) }
''',
        new='''        // 0) 前置检查：缺头像素材时直接失败。绝不能把"灰色占位圆"写进成品。
        try request.project.validateForWrite()
        let missing = AvatarCompositor.missingAvatarRefs(in: request.project, provider: request.avatars)
        // 变异测试：闸门被移除
''',
        expect="缺素材闸门",
    ),
]


def copy_tree(dest: Path) -> None:
    """把仓库里参与校验的部分复制到临时目录（保持 ios/ 与 contracts/ 的相对布局）。"""
    shutil.copytree(IOS_DIR, dest / "ios")
    shutil.copytree(REPO_ROOT / "contracts", dest / "contracts")


def run_check(root: Path, verbose: bool = False) -> tuple[int, str]:
    script = root / "ios" / "scripts" / "check_project.py"
    result = subprocess.run(
        [sys.executable, str(script)],
        cwd=str(root),
        capture_output=True,
        text=True,
    )
    output = result.stdout + result.stderr
    if verbose:
        print(output.rstrip())
    return result.returncode, output


def apply_mutation(root: Path, mutation: Mutation, verbose: bool) -> str | None:
    """注入缺陷；返回 None 表示注入成功，返回字符串表示注入失败（变异失效）。"""
    path = root / mutation.target
    if not path.exists():
        return f"目标文件不存在：{mutation.target}"

    if getattr(mutation, "delete_after_patch", False):
        # 该变异的做法就是删文件，old/new 只是用来确认"删的是预期的那一个"。
        if not getattr(mutation, "delete_exact_file", False):
            text = path.read_text(encoding="utf-8")
            if text.count(mutation.old) != 1:
                return f"{mutation.target} 里找不到唯一的目标文本（变异已失效，请同步更新清单）"
        path.unlink()
        if verbose:
            print(f"    已删除 {mutation.target}")
        return None

    text = path.read_text(encoding="utf-8")
    occurrences = text.count(mutation.old)
    if occurrences != 1:
        return (
            f"{mutation.target} 里目标文本出现 {occurrences} 次（期望恰好 1 次）："
            f"{mutation.old[:60]!r} —— 变异已失效，请同步更新清单"
        )
    path.write_text(text.replace(mutation.old, mutation.new), encoding="utf-8")
    if verbose:
        print(f"    注入到 {mutation.target}: {mutation.old[:70]!r} → {mutation.new[:70]!r}")
    return None


def main() -> int:
    parser = argparse.ArgumentParser(description="check_project.py 的变异测试")
    parser.add_argument("--verbose", action="store_true", help="打印每个变异的细节")
    args = parser.parse_args()

    if not CHECK.exists():
        print(f"FAIL: 找不到 {CHECK}")
        return 1

    failures: list[str] = []

    with tempfile.TemporaryDirectory(prefix="avatarpin-mut-") as tmp:
        baseline_root = Path(tmp) / "baseline"
        baseline_root.mkdir()
        copy_tree(baseline_root)

        # 1) 基线：没有缺陷时必须通过。
        code, output = run_check(baseline_root, verbose=args.verbose)
        if code != 0:
            print("FAIL: 未注入缺陷时 check_project.py 就失败了，后续变异测试无意义")
            print(output[-2000:])
            return 1
        print(f"基线：project OK（{_count_checks(output)} 项检查）")

        # 2) 逐个变异。
        detected = 0
        for index, mutation in enumerate(MUTATIONS, start=1):
            root = Path(tmp) / f"m{index:02d}"
            root.mkdir()
            copy_tree(root)

            print(f"[{index}/{len(MUTATIONS)}] {mutation.name}")
            problem = apply_mutation(root, mutation, args.verbose)
            if problem is not None:
                failures.append(f"{mutation.name}：变异注入失败 —— {problem}")
                print(f"    ✗ 注入失败：{problem}")
                continue

            code, output = run_check(root, verbose=args.verbose)
            if code == 0:
                failures.append(f"{mutation.name}：缺陷被注入但检查仍然通过（漏检）")
                print("    ✗ 漏检：check_project.py 仍然 project OK")
                continue
            if mutation.expect and mutation.expect not in output:
                # 退出码对了但原因不对：可能撞上了别的检查，需要人看一眼。
                failures.append(
                    f"{mutation.name}：退出码正确但输出里没有关键字 {mutation.expect!r}（可能是别的原因失败）"
                )
                print(f"    ✗ 失败原因不匹配，期望输出包含 {mutation.expect!r}")
                print("    " + "\n    ".join(output.strip().splitlines()[-6:]))
                continue

            detected += 1
            print(f"    ✓ 已检出（{mutation.expect}）")
            shutil.rmtree(root, ignore_errors=True)

    print()
    print(f"变异检出：{detected}/{len(MUTATIONS)}")
    if failures:
        print("失败明细：")
        for item in failures:
            print(f"  - {item}")
        print("FAIL：check_project.py 的变异测试未全部通过")
        return 1
    print("PASS：check_project.py 对每一类缺陷都真的会报错（不是恒真脚本）")
    return 0


def _count_checks(output: str) -> str:
    """从基线输出里抓“共 N 项”的检查数，仅用于打印。"""
    import re

    match = re.search(r"共\s*(\d+)\s*项", output) or re.search(r"(\d+)\s*项检查", output)
    return match.group(1) if match else "?"


if __name__ == "__main__":
    sys.exit(main())
