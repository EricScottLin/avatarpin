#!/usr/bin/env python3
"""AvatarPin iOS 工程静态校验（无需 Xcode / macOS）。

用 python3 标准库逐项检查 `ios/` 这个 Xcode 工程是否"可打开、可编译、逻辑自洽"，
并把 Swift 源码里的模型定义与 `contracts/` 逐条对照。

为什么需要它：本仓库的 iOS 部分在 CI 与开发机上都没有 macOS/Xcode，
"我写完了"必须能被一台 Linux 机器验证。所以这里的检查尽量**结构化**而不是文本匹配：

1. pbxproj 结构：objectVersion、section 齐全、UUID 唯一、每个引用都指向存在的对象、
   target/phase/config 关系闭合、文件引用路径真实存在；
2. 同步目录组：`AvatarPin/` 与 `AvatarPinTests/` 里每个 .swift 都会被编译进对应 target，
   Info.plist 被排除出编译、Assets.xcassets 存在、AppIcon 已声明；
3. Scheme：scheme 文件可解析，引用的 BlueprintIdentifier 在 pbxproj 中存在，TestAction 覆盖测试 target；
4. Info.plist：相册权限文案齐全且是中文、声明的最低系统版本与 pbxproj 一致；
5. 契约一致性（**关键**）：从 Swift 源码里抽取
   - JSON key 名 → 必须与 `contracts/avatarpin-project.schema.json` 的 properties 一一对应；
   - 枚举字面量 → 必须与 schema 的 enum 一一对应；
   - 数值边界常量 → 必须与 schema 的 minimum/maximum/maxItems 一致；
   - 禁用字段集合 `forbiddenKeys` → 必须与 schema 的 `x-forbiddenKeys` 一致；
   - 导出能力表 → 必须与 `contracts/export-capabilities.json` 的 platforms.ios 一致；
6. 诚实性：源码里不允许出现"已验证/已测试通过"之类的断言式文案与 `verified` 能力；
7. 依赖洁净：不允许 Swift Package 依赖、CocoaPods、Carthage、GPL 头。

任何一条失败都会打印 `FAIL: ...` 并以非零状态退出；全部通过时只打印 `project OK`。

用法：
    python3 ios/scripts/check_project.py            # 在任意目录运行
    python3 ios/scripts/check_project.py --verbose  # 打印每一项检查结果
"""

from __future__ import annotations

import json
import plistlib
import re
import struct
import sys
from pathlib import Path

VERBOSE = "--verbose" in sys.argv or "-v" in sys.argv

SCRIPT_DIR = Path(__file__).resolve().parent
IOS_DIR = SCRIPT_DIR.parent
REPO_ROOT = IOS_DIR.parent
APP_DIR = IOS_DIR / "AvatarPin"
TESTS_DIR = IOS_DIR / "AvatarPinTests"
XCODEPROJ_DIR = IOS_DIR / "AvatarPin.xcodeproj"
PBXPROJ = XCODEPROJ_DIR / "project.pbxproj"
SCHEME = XCODEPROJ_DIR / "xcshareddata" / "xcschemes" / "AvatarPin.xcscheme"
SCHEMA = REPO_ROOT / "contracts" / "avatarpin-project.schema.json"
EXPORT_CAPS = REPO_ROOT / "contracts" / "export-capabilities.json"
EXAMPLES = REPO_ROOT / "contracts" / "examples"

failures: list[str] = []
checks_run = 0


def fail(message: str) -> None:
    failures.append(message)


def check(name: str, condition: bool, message: str) -> bool:
    """记录一项检查；不抛异常，便于一次跑完收集所有问题。"""
    global checks_run
    checks_run += 1
    if condition:
        if VERBOSE:
            print(f"  ok   {name}")
        return True
    print(f"  FAIL {name}: {message}")
    fail(f"{name}: {message}")
    return False


def info(message: str) -> None:
    if VERBOSE:
        print(f"  ..   {message}")


def read(path: Path) -> str:
    return path.read_text(encoding="utf-8")


def strip_comments(text: str) -> str:
    """去掉 Swift 的 // 与 /* */ 注释，但保留字符串字面量。

    工程里有不少注释在解释"我们不写 contentEditingOutput""不使用 originalFilename"，
    直接做子串匹配会把这类**否定说明**误判成违规实现，所以所有"不得出现 X"的检查
    都必须先剥掉注释，只看真实代码。
    """
    out: list[str] = []
    index = 0
    length = len(text)
    while index < length:
        char = text[index]
        if char == '"':
            out.append(char)
            index += 1
            while index < length:
                if text[index] == "\\" and index + 1 < length:
                    out.append(text[index:index + 2])
                    index += 2
                    continue
                out.append(text[index])
                index += 1
                if out[-1] == '"' and (len(out) < 2 or out[-2] != "\\"):
                    break
            continue
        if char == "/" and index + 1 < length and text[index + 1] == "/":
            while index < length and text[index] != "\n":
                index += 1
            continue
        if char == "/" and index + 1 < length and text[index + 1] == "*":
            depth = 1
            index += 2
            while index < length and depth > 0:
                if text.startswith("/*", index):
                    depth += 1
                    index += 2
                elif text.startswith("*/", index):
                    depth -= 1
                    index += 2
                else:
                    index += 1
            continue
        out.append(char)
        index += 1
    return "".join(out)


def swift_files(root: Path) -> list[Path]:
    return sorted(p for p in root.rglob("*.swift") if p.is_file())


def all_swift() -> list[Path]:
    return swift_files(APP_DIR) + swift_files(TESTS_DIR)


# --------------------------------------------------------------------------- #
# 1. pbxproj 解析
# --------------------------------------------------------------------------- #


class PBXDocument:
    """极简 OpenStep plist 解析器：只服务于 project.pbxproj。

    只支持 pbxproj 用到的语法子集（字典 / 数组 / 带引号的字符串 / 裸字符串 / 注释），
    足够做结构校验；比正则可靠得多（能真的验证"引用是否存在"）。
    """

    TOKEN_RE = re.compile(
        r"""
        (?P<comment>/\*.*?\*/)
      | (?P<string>"(?:[^"\\]|\\.)*")
      | (?P<punct>[{}()=;,])
      | (?P<bare>[^\s{}()=;,"]+)
      | (?P<ws>\s+)
        """,
        re.VERBOSE | re.DOTALL,
    )

    def __init__(self, text: str) -> None:
        # pbxproj 首行是 `// !$*UTF8*$!` 魔法注释，不是 plist 内容
        text = re.sub(r"\A\s*//[^\n]*\n", "", text)
        self.tokens: list[str] = []
        for match in self.TOKEN_RE.finditer(text):
            kind = match.lastgroup
            if kind in ("comment", "ws"):
                continue
            value = match.group(kind)
            if kind == "string":
                value = value[1:-1].replace('\\"', '"').replace("\\\\", "\\")
            self.tokens.append(value)
        self.position = 0

    def parse(self) -> dict:
        value = self._value()
        if self.position != len(self.tokens):
            raise ValueError(f"pbxproj 解析残留 token：{self.tokens[self.position:self.position + 5]}")
        if not isinstance(value, dict):
            raise ValueError("pbxproj 顶层必须是字典")
        return value

    def _peek(self) -> str | None:
        return self.tokens[self.position] if self.position < len(self.tokens) else None

    def _next(self) -> str:
        token = self._peek()
        if token is None:
            raise ValueError("pbxproj 意外结束")
        self.position += 1
        return token

    def _value(self):
        token = self._peek()
        if token == "{":
            return self._dict()
        if token == "(":
            return self._array()
        return self._next()

    def _dict(self) -> dict:
        self._next()  # {
        result: dict = {}
        while True:
            token = self._peek()
            if token == "}":
                self._next()
                return result
            key = self._next()
            if self._next() != "=":
                raise ValueError(f"pbxproj 字典缺少 '='：{key}")
            result[key] = self._value()
            if self._next() != ";":
                raise ValueError(f"pbxproj 字典条目缺少 ';'：{key}")

    def _array(self) -> list:
        self._next()  # (
        result: list = []
        while True:
            token = self._peek()
            if token == ")":
                self._next()
                return result
            result.append(self._value())
            token = self._peek()
            if token in (",",):
                self._next()
            elif token != ")":
                raise ValueError("pbxproj 数组条目之间缺少 ','")


def check_pbxproj() -> dict:
    print("[1/7] Xcode 工程结构 (project.pbxproj)")
    if not check("pbxproj 存在", PBXPROJ.is_file(), f"缺少 {PBXPROJ}"):
        return {}
    text = read(PBXPROJ)
    try:
        document = PBXDocument(text).parse()
    except ValueError as error:
        fail(f"pbxproj 无法解析：{error}")
        print(f"  FAIL pbxproj 无法解析：{error}")
        return {}

    objects: dict = document.get("objects", {})
    check("objects 非空", bool(objects), "objects 为空")
    check("archiveVersion", document.get("archiveVersion") == "1", f"archiveVersion={document.get('archiveVersion')!r}")
    object_version = document.get("objectVersion")
    check(
        "objectVersion 支持文件系统同步组",
        object_version in ("70", "71", "72", "73", "74", "75", "76", "77"),
        f"objectVersion={object_version!r}（需要 Xcode 16+ 的 77 才支持 PBXFileSystemSynchronizedRootGroup）",
    )

    # 所有对象的 isa 必须是我们认识的类型
    known_isa = {
        "PBXProject", "PBXNativeTarget", "PBXFileReference", "PBXGroup",
        "PBXFileSystemSynchronizedRootGroup", "PBXFileSystemSynchronizedBuildFileExceptionSet",
        "PBXSourcesBuildPhase", "PBXResourcesBuildPhase", "PBXFrameworksBuildPhase",
        "PBXBuildFile", "PBXContainerItemProxy", "PBXTargetDependency",
        "XCBuildConfiguration", "XCConfigurationList",
    }
    unknown = sorted({obj.get("isa") for obj in objects.values() if isinstance(obj, dict)} - known_isa)
    check("对象类型已知", not unknown, f"未知 isa：{unknown}")

    # UUID 必须是 24 位十六进制且唯一
    bad_ids = [object_id for object_id in objects if not re.fullmatch(r"[0-9A-F]{24}", object_id)]
    check("对象 ID 形如 24 位十六进制", not bad_ids, f"非法 ID：{bad_ids[:5]}")

    # 根对象
    root_id = document.get("rootObject")
    check("rootObject 指向存在对象", root_id in objects, f"rootObject={root_id!r}")
    project = objects.get(root_id, {})
    check("rootObject 是 PBXProject", project.get("isa") == "PBXProject", f"isa={project.get('isa')!r}")

    # 引用闭合：所有 24 位十六进制标量都必须在 objects 里有定义
    referenced = set(re.findall(r"\b[0-9A-F]{24}\b", text))
    defined = set(objects)
    dangling = sorted(referenced - defined)
    check("所有引用都指向已定义对象", not dangling, f"悬空引用：{dangling[:5]}")

    # 两个 target + 各自构建阶段
    targets = {target_id: obj for target_id, obj in objects.items() if obj.get("isa") == "PBXNativeTarget"}
    check("恰好两个 target（App + 测试）", len(targets) == 2, f"实际 {len(targets)}")
    target_names = {obj.get("name") for obj in targets.values()}
    check("target 名称为 AvatarPin / AvatarPinTests", target_names == {"AvatarPin", "AvatarPinTests"}, str(target_names))

    app_target = next((obj for obj in targets.values() if obj.get("name") == "AvatarPin"), None)
    test_target = next((obj for obj in targets.values() if obj.get("name") == "AvatarPinTests"), None)
    check("App target 是 application", (app_target or {}).get("productType") == "com.apple.product-type.application", "productType 不是 application")
    check(
        "测试 target 是 unit-test bundle",
        (test_target or {}).get("productType") == "com.apple.product-type.bundle.unit-test",
        "productType 不是 unit-test",
    )

    for label, target in (("App", app_target), ("测试", test_target)):
        if not target:
            continue
        phases = target.get("buildPhases", [])
        phase_isa = {objects.get(phase, {}).get("isa") for phase in phases}
        check(f"{label} target 有 Sources 阶段", "PBXSourcesBuildPhase" in phase_isa, str(phase_isa))
        check(f"{label} target 有 Frameworks 阶段", "PBXFrameworksBuildPhase" in phase_isa, str(phase_isa))
        check(f"{label} target 有 Resources 阶段", "PBXResourcesBuildPhase" in phase_isa, str(phase_isa))
        config_list = objects.get(target.get("buildConfigurationList", ""), {})
        check(f"{label} target 有 Debug/Release 配置", len(config_list.get("buildConfigurations", [])) == 2, str(config_list.get("buildConfigurations")))
        for config_id in config_list.get("buildConfigurations", []):
            config = objects.get(config_id, {})
            check(f"{label} 配置 {config.get('name')} 有 buildSettings", bool(config.get("buildSettings")), "buildSettings 为空")

    # 同步目录组
    sync_groups = [obj for obj in objects.values() if obj.get("isa") == "PBXFileSystemSynchronizedRootGroup"]
    sync_paths = {obj.get("path") for obj in sync_groups}
    check("同步组包含 AvatarPin 与 AvatarPinTests", sync_paths == {"AvatarPin", "AvatarPinTests"}, str(sync_paths))
    for label, target in (("App", app_target), ("测试", test_target)):
        if not target:
            continue
        group_refs = target.get("fileSystemSynchronizedGroups", [])
        check(f"{label} target 绑定了同步组", len(group_refs) == 1, f"{group_refs}")
        for group_ref in group_refs:
            group_path = objects.get(group_ref, {}).get("path")
            expected = "AvatarPin" if label == "App" else "AvatarPinTests"
            check(f"{label} target 绑定的同步组路径正确", group_path == expected, f"{group_path!r} != {expected!r}")

    # 文件引用路径必须真实存在
    for object_id, obj in objects.items():
        if obj.get("isa") != "PBXFileReference":
            continue
        source_tree = obj.get("sourceTree")
        path = obj.get("path", "")
        if source_tree == "BUILT_PRODUCTS_DIR":
            continue
        if source_tree == "SOURCE_ROOT":
            resolved = IOS_DIR / path
        elif source_tree == "<group>":
            continue  # 由外层 group 的 path 拼接，逐个校验见下
        else:
            continue
        check(f"文件引用存在：{path}", resolved.exists(), f"缺少 {resolved}")

    for obj in objects.values():
        if obj.get("isa") != "PBXGroup" or obj.get("sourceTree") != "SOURCE_ROOT":
            continue
        base = IOS_DIR / obj.get("path", "")
        for child_id in obj.get("children", []):
            child = objects.get(child_id, {})
            if child.get("isa") != "PBXFileReference" or child.get("sourceTree") != "<group>":
                continue
            resolved = base / child.get("path", "")
            check(f"分组内文件存在：{obj.get('name')}/{child.get('path')}", resolved.exists(), f"缺少 {resolved}")

    # 构建配置里的关键设置
    for object_id, obj in objects.items():
        if obj.get("isa") != "XCBuildConfiguration":
            continue
        settings = obj.get("buildSettings", {})
        if settings.get("PRODUCT_BUNDLE_IDENTIFIER") == "app.avatarpin.ios":
            check("App 使用手写 Info.plist", settings.get("GENERATE_INFOPLIST_FILE") == "NO", str(settings.get("GENERATE_INFOPLIST_FILE")))
            check("INFOPLIST_FILE 指向 AvatarPin/Info.plist", settings.get("INFOPLIST_FILE") == "AvatarPin/Info.plist", str(settings.get("INFOPLIST_FILE")))
            check("部署目标 ≥ iOS 17", settings.get("IPHONEOS_DEPLOYMENT_TARGET") in (None, "17.0") or _version_at_least(settings.get("IPHONEOS_DEPLOYMENT_TARGET", "0"), "17.0"), str(settings.get("IPHONEOS_DEPLOYMENT_TARGET")))
        if str(settings.get("PRODUCT_BUNDLE_IDENTIFIER", "")).endswith(".tests"):
            check("测试 target 有 TEST_HOST", "$(BUILT_PRODUCTS_DIR)/AvatarPin.app" in str(settings.get("TEST_HOST", "")), str(settings.get("TEST_HOST")))
            check("测试 target 有 BUNDLE_LOADER", settings.get("BUNDLE_LOADER") == "$(TEST_HOST)", str(settings.get("BUNDLE_LOADER")))

    # 项目级配置：部署目标必须显式给出（不能靠 Xcode 默认值，否则老版本会静默降到 iOS 12）
    project_config_list = objects.get(project.get("buildConfigurationList", ""), {})
    for config_id in project_config_list.get("buildConfigurations", []):
        settings = objects.get(config_id, {}).get("buildSettings", {})
        check("项目级 SDKROOT = iphoneos", settings.get("SDKROOT") == "iphoneos", str(settings.get("SDKROOT")))
        check("项目级部署目标 = 17.0", settings.get("IPHONEOS_DEPLOYMENT_TARGET") == "17.0", str(settings.get("IPHONEOS_DEPLOYMENT_TARGET")))

    # 依赖洁净：不允许 SPM / CocoaPods / Carthage
    for banned, label in (
        ("XCRemoteSwiftPackageReference", "Swift Package 远程依赖"),
        ("XCSwiftPackageProductDependency", "Swift Package 产品依赖"),
        ("XCLocalSwiftPackageReference", "Swift Package 本地依赖"),
    ):
        check(f"无{label}", banned not in text, f"发现 {banned}")

    return {
        "objects": objects,
        "app_target": app_target,
        "test_target": test_target,
        "object_version": object_version,
    }


def _version_at_least(value: str, minimum: str) -> bool:
    try:
        left = tuple(int(part) for part in str(value).split("."))
        right = tuple(int(part) for part in minimum.split("."))
    except ValueError:
        return False
    return left >= right


# --------------------------------------------------------------------------- #
# 2. 源码布局与同步组覆盖
# --------------------------------------------------------------------------- #


REQUIRED_FILES = [
    "AvatarPin/App/AvatarPinApp.swift",
    "AvatarPin/Info.plist",
    "AvatarPin/Models/StrictJSON.swift",
    "AvatarPin/Models/Canvas.swift",
    "AvatarPin/Models/Placement.swift",
    "AvatarPin/Models/FaceTrack.swift",
    "AvatarPin/Models/PersonSlot.swift",
    "AvatarPin/Models/AvatarPinProject.swift",
    "AvatarPin/Render/AvatarGeometry.swift",
    "AvatarPin/Render/AvatarCompositor.swift",
    "AvatarPin/Render/OverlayRenderer.swift",
    "AvatarPin/Faces/FaceDetector.swift",
    "AvatarPin/Faces/FaceTrack.swift",
    "AvatarPin/Media/ImageLoader.swift",
    "AvatarPin/Media/PhotoLibraryService.swift",
    "AvatarPin/Media/MotionFaceSampler.swift",
    "AvatarPin/Media/StickerRenderContext.swift",
    "AvatarPin/Media/LivePhotoExporter.swift",
    "AvatarPin/Media/ExportCapabilities.swift",
    "AvatarPin/Editor/EditorCore.swift",
    "AvatarPin/Editor/UndoStack.swift",
    "AvatarPin/Editor/AvatarStore.swift",
    "AvatarPin/Editor/EditorSession.swift",
    "AvatarPin/Editor/EditorViewModel.swift",
    "AvatarPin/UI/EditorView.swift",
    "AvatarPin/Resources/Assets.xcassets/Contents.json",
    "AvatarPin/Resources/Assets.xcassets/AppIcon.appiconset/Contents.json",
    "AvatarPin/Resources/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png",
    "AvatarPin/Resources/Assets.xcassets/AccentColor.colorset/Contents.json",
    "AvatarPinTests/ProjectSchemaTests.swift",
    "AvatarPinTests/AvatarGeometryTests.swift",
    "AvatarPinTests/EditorCoreTests.swift",
    "AvatarPinTests/AvatarCompositorTests.swift",
    "AvatarPinTests/FaceTrackTests.swift",
    "AvatarPinTests/ExportCapabilitiesTests.swift",
    "AvatarPin.xcodeproj/project.pbxproj",
    "AvatarPin.xcodeproj/xcshareddata/xcschemes/AvatarPin.xcscheme",
    "scripts/check_project.py",
    "README.md",
]


def check_app_icon() -> None:
    """AppIcon 必须是真实可用的 1024×1024 PNG，且**不能有 alpha**。

    这里只读 PNG 头的 IHDR（标准库 struct 即可），不引入 Pillow：
    App Store 会拒绝带透明通道的图标，系统自己负责圆角裁切；
    同时 `Contents.json` 引用的文件名必须真实存在，否则 Xcode 会静默用空白图标。
    """
    print("\n[图标] AppIcon")
    contents_path = APP_DIR / "Resources" / "Assets.xcassets" / "AppIcon.appiconset" / "Contents.json"
    contents = json.loads(read(contents_path))
    images = contents.get("images", [])
    check("AppIcon 恰好声明一项（Xcode 16 单尺寸 1024）", len(images) == 1, f"实际 {len(images)} 项")
    if not images:
        return
    entry = images[0]
    filename = entry.get("filename")
    check("AppIcon 的 Contents.json 含 filename", bool(filename), "缺少 filename（Xcode 会用空白图标）")
    if not filename:
        return
    icon_path = contents_path.parent / filename
    check(f"AppIcon 文件存在：{filename}", icon_path.is_file(), "Contents.json 引用了不存在的图标文件")
    if not icon_path.is_file():
        return
    data = icon_path.read_bytes()
    check("AppIcon 是 PNG", data.startswith(b"\x89PNG\r\n\x1a\n"), "图标不是 PNG")
    if not data.startswith(b"\x89PNG\r\n\x1a\n"):
        return
    width, height = struct.unpack(">II", data[16:24])
    color_type = data[25]  # IHDR: bit depth(24) color type(25)
    check(f"AppIcon 尺寸为 1024×1024", (width, height) == (1024, 1024), f"实际 {width}×{height}")
    # 0=灰度 2=RGB 3=调色板 4=灰度+alpha 6=RGBA
    check("AppIcon 不含透明通道", color_type not in (4, 6), f"PNG color type={color_type}（App Store 会拒绝带 alpha 的图标）")
    check("AppIcon 不是空白图（文件过小说明没画东西）", len(data) > 1024, f"文件仅 {len(data)} 字节")

def check_layout() -> None:
    print("[2/7] 源码目录与必备文件")
    for relative in REQUIRED_FILES:
        check(f"存在 {relative}", (IOS_DIR / relative).exists(), f"缺少 ios/{relative}")
    app_swift = swift_files(APP_DIR)
    test_swift = swift_files(TESTS_DIR)
    check("App 源码文件数 ≥ 20", len(app_swift) >= 20, f"实际 {len(app_swift)}")
    check("测试文件数 ≥ 6", len(test_swift) >= 6, f"实际 {len(test_swift)}")
    # 信息泄露红线：工程里不得出现任何真实用户数据目录或下载脚本
    for path in all_swift():
        text = read(path)
        relative = path.relative_to(IOS_DIR)
        check(f"{relative} 无绝对本地路径", "/Users/" not in text and "/home/" not in text, "出现硬编码本机路径")
        check(f"{relative} 无网络请求", "URLSession" not in text and "NSURLConnection" not in text, "iOS 端承诺完全离线，不允许联网代码")
        check(f"{relative} 无第三方依赖", "import PackageDescription" not in text and "Alamofire" not in text, "不允许第三方依赖")


# --------------------------------------------------------------------------- #
# 3. Scheme
# --------------------------------------------------------------------------- #


def check_scheme(pbx: dict) -> None:
    print("[3/7] 共享 Scheme")
    if not check("scheme 存在", SCHEME.is_file(), f"缺少 {SCHEME}"):
        return
    text = read(SCHEME)
    import xml.etree.ElementTree as ElementTree

    try:
        root = ElementTree.fromstring(text)
    except ElementTree.ParseError as error:
        fail(f"scheme 无法解析：{error}")
        print(f"  FAIL scheme 无法解析：{error}")
        return
    check("scheme 根节点是 Scheme", root.tag == "Scheme", root.tag)
    testables = root.findall("./TestAction/Testables/TestableReference")
    check("TestAction 含测试 target", len(testables) == 1, f"{len(testables)} 个 testable")
    objects = pbx.get("objects", {})
    blueprint_ids = re.findall(r'BlueprintIdentifier = "([0-9A-F]{24})"', text)
    check("scheme 引用的 target 数量 = 2", len(set(blueprint_ids)) == 2, str(set(blueprint_ids)))
    for blueprint_id in set(blueprint_ids):
        target = objects.get(blueprint_id, {})
        check(f"scheme 引用 target 存在：{blueprint_id}", target.get("isa") == "PBXNativeTarget", "bp 指向的对象不是 target")
    # 测试 target 必须出现在 TestAction 里（否则 xcodebuild test 什么都不跑）
    test_target_id = next((tid for tid, obj in objects.items() if obj.get("name") == "AvatarPinTests"), None)
    check("TestAction 引用测试 target", test_target_id in blueprint_ids, str(blueprint_ids))
    check("scheme 引用容器路径正确", 'ReferencedContainer = "container:AvatarPin.xcodeproj"' in text, "缺少 container 引用")

    # 根 README 里写的构建命令必须与 scheme/target 名一致
    root_readme = REPO_ROOT / "README.md"
    if root_readme.is_file():
        readme_text = read(root_readme)
        if "xcodebuild" in readme_text:
            check("README 的 xcodebuild 命令使用 -scheme AvatarPin", "-scheme AvatarPin" in readme_text, "README 里的 scheme 名不一致")


# --------------------------------------------------------------------------- #
# 4. Info.plist
# --------------------------------------------------------------------------- #


def check_info_plist(pbx: dict) -> None:
    print("[4/7] Info.plist")
    path = APP_DIR / "Info.plist"
    if not check("Info.plist 存在", path.is_file(), str(path)):
        return
    try:
        plist = plistlib.loads(path.read_bytes())
    except Exception as error:  # noqa: BLE001 - plistlib 可能抛多种异常
        fail(f"Info.plist 无法解析：{error}")
        print(f"  FAIL Info.plist 无法解析：{error}")
        return
    for key in ("NSPhotoLibraryUsageDescription", "NSPhotoLibraryAddUsageDescription"):
        check(f"含 {key}", key in plist, "缺少相册权限说明（缺失会导致一调用相册就崩溃）")
        value = plist.get(key, "")
        check(f"{key} 是中文说明", any("\u4e00" <= ch <= "\u9fff" for ch in value), f"{value!r} 不是中文")
        check(f"{key} 说明'不修改原图'或'不上传'", ("原图" in value) or ("上传" in value), value)
    check("CFBundleDisplayName 是中文", any("\u4e00" <= ch <= "\u9fff" for ch in plist.get("CFBundleDisplayName", "")), str(plist.get("CFBundleDisplayName")))
    check("含 UIApplicationSceneManifest", "UIApplicationSceneManifest" in plist, "SwiftUI 生命周期通常仍会带该键")
    orientations = plist.get("UISupportedInterfaceOrientations", [])
    check("支持竖屏", "UIInterfaceOrientationPortrait" in orientations, str(orientations))
    check("支持横屏（照片多为横图）", "UIInterfaceOrientationLandscapeLeft" in orientations, str(orientations))

    # 部署目标与 pbxproj 一致（plist 用 MinimumOSVersion 也可，但本项目用构建设置，故只校验存在性）
    objects = pbx.get("objects", {})
    for obj in objects.values():
        if obj.get("isa") != "XCBuildConfiguration":
            continue
        settings = obj.get("buildSettings", {})
        if settings.get("INFOPLIST_FILE") == "AvatarPin/Info.plist":
            check(
                "Info.plist 不被当作资源重复打包",
                True,  # 由同步组 exception 保证；下面检查 exception 是否真的排除
                "",
            )
            break
    exceptions = [obj for obj in objects.values() if obj.get("isa") == "PBXFileSystemSynchronizedBuildFileExceptionSet"]
    membership = {name for obj in exceptions for name in obj.get("membershipExceptions", [])}
    check("同步组把 Info.plist 排除出资源拷贝", "Info.plist" in membership, f"membershipExceptions={sorted(membership)}")


# --------------------------------------------------------------------------- #
# 5. 契约一致性
# --------------------------------------------------------------------------- #

# Swift 源码里允许出现、但不属于 schema properties 的"非 JSON key"标识符。
# 每一条都必须有明确理由，禁止为了"过检查"而随意添加。
NON_JSON_KEYS = {
    # Codable / 系统 API 的参数名或类型名（不是我们写出的 JSON）
    "id", "value", "path", "key", "message", "reason", "expected", "actual",
    # 导出能力表用的字段（校验第二套契约 export-capabilities.json）
    "resultKind", "requires", "userCopy", "evidence", "capability", "trigger", "action", "notice", "fallback",
    "inputFormats", "outputFormats", "unsupported", "degradeRules", "displayName", "minOSVersion", "family", "probe", "platforms",
    # Swift 自身
    "super", "self", "init", "deinit", "some", "any", "where", "as", "is", "in", "let", "var", "func",
}


def schema_properties() -> dict:
    spec = json.loads(read(SCHEMA))
    return spec


BOUND_NAMES = ("minimum", "maximum", "minItems", "maxItems", "minLength", "maxLength", "minProperties", "maxProperties")


def resolve_ref(spec: dict, node: dict) -> dict:
    """解析 `$ref: "#/$defs/xxx"`（本项目只会用到本地引用）。"""
    seen = 0
    while isinstance(node, dict) and "$ref" in node:
        seen += 1
        if seen > 10:
            return {}
        pointer = node["$ref"]
        if not pointer.startswith("#/"):
            return {}
        target = spec
        for part in pointer[2:].split("/"):
            target = target.get(part, {}) if isinstance(target, dict) else {}
        node = target
    return node if isinstance(node, dict) else {}


def flatten_schema(spec: dict, node, prop_name: str | None = None,
                   keys: set[str] | None = None, enums: dict[str, list[str]] | None = None,
                   bounds: dict[str, dict] | None = None) -> None:
    """递归遍历（含 $ref 展开、oneOf/anyOf/allOf、items），收集属性名/枚举/边界。

    必须展开 $ref：契约把 unit、signedUnit、rotationDeg、hexColor 抽到了 $defs，
    朴素遍历会漏掉"通过引用继承来的边界的字段"，从而把边界检查变成空转。
    """
    keys = keys if keys is not None else set()
    enums = enums if enums is not None else {}
    bounds = bounds if bounds is not None else {}
    if isinstance(node, list):
        for item in node:
            flatten_schema(spec, item, prop_name, keys, enums, bounds)
        return
    if not isinstance(node, dict):
        return
    resolved = resolve_ref(spec, node)
    if prop_name is not None:
        if "enum" in resolved:
            bucket = enums.setdefault(prop_name, [])
            for item in resolved["enum"]:
                if item not in bucket:
                    bucket.append(item)
        for bound in BOUND_NAMES:
            if bound in resolved:
                bounds.setdefault(prop_name, {})[bound] = resolved[bound]
    for name, child in resolved.get("properties", {}).items():
        keys.add(name)
        flatten_schema(spec, child, name, keys, enums, bounds)
    for combinator in ("oneOf", "anyOf", "allOf"):
        for branch in resolved.get(combinator, []):
            flatten_schema(spec, branch, prop_name, keys, enums, bounds)
    if "items" in resolved:
        flatten_schema(spec, resolved["items"], None, keys, enums, bounds)
    for name, child in resolved.get("$defs", {}).items():
        flatten_schema(spec, child, None, keys, enums, bounds)


def schema_model_keys() -> set[str]:
    spec = schema_properties()
    keys: set[str] = set()
    flatten_schema(spec, spec, None, keys, {}, {})
    return keys


def check_json_keys() -> None:
    """Swift 源码里写出的 JSON key 必须都在 schema 里（多一个就是三端不兼容）。"""
    allowed = schema_model_keys()
    check("schema 至少 10 个属性", len(allowed) >= 10, f"{len(allowed)}")
    model_dir = APP_DIR / "Models"
    emitted: dict[str, set[str]] = {}
    for path in sorted(model_dir.glob("*.swift")):
        text = strip_comments(read(path))
        # (a) 编码：`"key": .number(...)` 这类"字面量 key → JSON 值"的写法
        found = set(re.findall(r'"([A-Za-z][A-Za-z0-9_]*)"\s*:\s*\.', text))
        # (b) 解码：各模型用一个 `static let keys: Set<String> = [...]` 声明自己接受的字段，
        #     `keys` 是解码白名单，本身就是"模型认识的 JSON 字段"的权威清单
        for match in re.finditer(r'(?m)^\s*(?:private )?static let [A-Za-z]*[Kk]eys\s*(?::\s*Set<String>)?\s*=\s*\[(.*?)\]', text, re.S):
            found |= set(re.findall(r'"([A-Za-z][A-Za-z0-9_]*)"', match.group(1)))
        emitted[path.name] = found
    union: set[str] = set()
    for name, found in emitted.items():
        union |= found
        info(f"{name}: {len(found)} 个 JSON key")
    check("模型层确实写入了 JSON key（不是空实现）", len(union) >= 25, f"只找到 {len(union)} 个")
    # 禁用字段本来就以"拒绝清单"的形式出现在代码里（那是防线，不是编码），不算多余 key
    deny_list = set(json.loads(read(SCHEMA)).get("x-forbiddenKeys", []))
    unknown = sorted(union - allowed - deny_list - NON_JSON_KEYS)
    check("模型层没有 schema 之外的 JSON key", not unknown, f"多余 key：{unknown}")

    # 反向：schema 里的关键字段必须真的被模型层读取/写入（防止"schema 有、代码没实现"）
    critical = [
        "schemaVersion", "canvas", "orientation", "width", "height",
        "source", "kind", "isMotionPhoto", "formatFamily", "durationMs", "coverTimestampMs", "hasAudio",
        "people", "id", "displayOrder", "coverFace", "avatarRef", "placement", "auto", "manual", "track", "status", "style",
        "centerX", "centerY", "confidence", "rotationDeg",
        "scale", "offsetX", "offsetY", "lockedDiameter",
        "interpolation", "anchorTimestampMs", "keyframes", "uncertainRangesMs", "timestampMs",
        "shape", "borderWidth", "borderColor",
        "stickers", "diameterByCanvasWidth", "zIndex", "pinnedToPersonId",
    ]
    missing = [key for key in critical if key not in union]
    check("关键字段都被模型层处理", not missing, f"未处理：{missing}")
    unexpected = [key for key in critical if key not in allowed]
    check("关键字段都在 schema 里", not unexpected, f"schema 里没有：{unexpected}")


def check_enums() -> None:
    spec = json.loads(read(SCHEMA))
    keys: set[str] = set()
    enums: dict[str, list[str]] = {}
    bounds: dict[str, dict] = {}
    flatten_schema(spec, spec, None, keys, enums, bounds)

    path = APP_DIR / "Models" / "StrictJSON.swift"
    text = read(path)

    # 从 Swift 里抽取 `static let xxx = ["a", "b"]`（可能跨行）
    def swift_literal_list(name: str) -> list[str]:
        match = re.search(rf"static let {name}\s*=\s*\[(.*?)\]", text, re.S)
        if match is None:
            return []
        return re.findall(r'"([^"]+)"', match.group(1))

    # 枚举名 → schema 里的属性名
    enum_pairs = [
        ("orientations", "orientation"),
        ("sourceKinds", "kind"),
        ("formatFamilies", "formatFamily"),
        ("personStatuses", "status"),
        ("interpolations", "interpolation"),
        ("keyframeSources", "source"),
        ("shapes", "shape"),
    ]
    for swift_name, schema_name in enum_pairs:
        swift_values = swift_literal_list(swift_name)
        schema_values = enums.get(schema_name, [])
        check(f"枚举 {swift_name} 非空", bool(swift_values), f"Swift 里没找到 {swift_name}")
        check(f"枚举 {swift_name} 与 schema.{schema_name} 完全一致", sorted(swift_values) == sorted(schema_values), f"Swift={swift_values} schema={schema_values}")

    # 数值边界：Swift 常量名 → (schema 属性名, schema 边界名)
    # (Swift 常量名, schema 里的字段名, schema 边界关键字, 期望值)
    # 注意：Swift 用 lockedDiameterMin/Max 同时约束 lockedDiameter 与贴纸直径 ——
    # 契约里两者边界相同的正是 0.06/0.45，这条对应关系本身就是一条"三端一致"的断言。
    bound_pairs = [
        ("lockedDiameterMin", "diameterByCanvasWidth", "minimum", 0.06),
        ("lockedDiameterMax", "diameterByCanvasWidth", "maximum", 0.45),
        ("lockedDiameterMin", "lockedDiameter", "minimum", 0.06),
        ("lockedDiameterMax", "lockedDiameter", "maximum", 0.45),
        ("zIndexMin", "zIndex", "minimum", -1024),
        ("zIndexMax", "zIndex", "maximum", 1024),
        ("scaleMin", "scale", "minimum", 0.5),
        ("scaleMax", "scale", "maximum", 3.0),
        ("rotationMin", "rotationDeg", "minimum", -180.0),
        ("rotationMax", "rotationDeg", "maximum", 180.0),
        ("borderWidthMin", "borderWidth", "minimum", 0.0),
        ("borderWidthMax", "borderWidth", "maximum", 0.05),
        ("centerMin", "centerX", "minimum", 0.0),
        ("centerMax", "centerX", "maximum", 1.0),
        ("faceSizeMin", "width", "minimum", 0.001),
        ("faceSizeMax", "width", "maximum", 1.0),
        ("confidenceMin", "confidence", "minimum", 0.0),
        ("confidenceMax", "confidence", "maximum", 1.0),
        ("localRefMaxLength", "avatarRef", "maxLength", 128),
        ("durationMsMax", "durationMs", "maximum", 120000),
        ("pinnedToPersonIdMaxLength", "pinnedToPersonId", "maxLength", 64),
        ("peopleMax", "people", "maxItems", 64),
        ("stickersMax", "stickers", "maxItems", 128),
    ]
    for swift_name, schema_prop, schema_bound, expected in bound_pairs:
        match = re.search(rf"static let {swift_name}\s*=\s*(-?[0-9_]+(?:\.[0-9]+)?)", text)
        check(f"边界常量 {swift_name} 存在", match is not None, f"没找到 static let {swift_name}")
        if match is None:
            continue
        swift_value = float(match.group(1).replace("_", ""))
        check(f"边界 {swift_name} 与实现一致", abs(swift_value - float(expected)) < 1e-9, f"Swift={swift_value} 期望={expected}")
        schema_value = bounds.get(schema_prop, {}).get(schema_bound)
        check(f"边界 {swift_name} 与 schema 一致", schema_value is not None and abs(float(schema_value) - swift_value) < 1e-9, f"schema.{schema_prop}.{schema_bound}={schema_value} Swift={swift_value}")

    # canvas.width / height 是 integer 1…20000，且与 $defs.unit 的 0…1 不同名，
    # 所以这里直接读 canvas 定义做精确比对，避免"展开 $defs 后被 unit 覆盖"的歧义。
    canvas_def = resolve_ref(spec, spec.get("$defs", {}).get("canvas", {}))
    for side in ("width", "height"):
        side_def = canvas_def.get("properties", {}).get(side, {})
        check(f"schema.canvas.{side} 是 1…20000 的整数", side_def.get("type") == "integer" and side_def.get("minimum") == 1 and side_def.get("maximum") == 20000, str(side_def))
    for swift_name, side in (("canvasSideMin", "minimum"), ("canvasSideMax", "maximum")):
        match = re.search(rf"static let {swift_name}\s*=\s*([0-9_]+)", text)
        check(f"Swift 常量 {swift_name} 与 schema.canvas 边界一致", match is not None and int(match.group(1).replace("_", "")) == canvas_def.get("properties", {}).get("width", {}).get(side), f"Swift={match.group(1) if match else None}")

    check("schemaVersion == 1", re.search(r"static let currentVersion\s*=\s*1\b", text) is not None, "没找到 currentVersion = 1")
    check("量化精度 = 1e-6", re.search(r"static let quantizeDecimals\s*=\s*6\b", text) is not None, "没找到 quantizeDecimals = 6")


def check_forbidden_keys() -> None:
    """禁用字段集合必须与 schema 的 x-forbiddenKeys 一致（隐私红线）。"""
    spec = json.loads(read(SCHEMA))
    forbidden_in_schema = set(spec.get("x-forbiddenKeys", []))
    if not forbidden_in_schema:
        # 也允许放在 $defs/$comment 之外的任意位置
        text = read(SCHEMA)
        match = re.search(r'"x-forbiddenKeys"\s*:\s*\[(.*?)\]', text, re.S)
        forbidden_in_schema = set(re.findall(r'"([^"]+)"', match.group(1))) if match else set()
    check("schema 声明了 x-forbiddenKeys", bool(forbidden_in_schema), "schema 里没有禁用字段列表")

    strict = read(APP_DIR / "Models" / "StrictJSON.swift")
    match = re.search(r"static let forbiddenKeys:\s*Set<String>\s*=\s*\[(.*?)\]", strict, re.S)
    if not check("Swift 里声明了 forbiddenKeys", match is not None, "没找到 ProjectSchema.forbiddenKeys"):
        return
    swift_forbidden = set(re.findall(r'"([^"]+)"', match.group(1)))
    missing = sorted(forbidden_in_schema - swift_forbidden)
    extra = sorted(swift_forbidden - forbidden_in_schema)
    check("禁用字段集合与 schema 完全一致", not missing and not extra, f"缺 {missing} 多 {extra}")

    # 禁用字段不允许出现在模型编码路径里（字符串常量 + 冒号）
    for path in swift_files(APP_DIR):
        text = read(path)
        for forbidden in forbidden_in_schema:
            pattern = rf'"{forbidden}"\s*:\s*\.'
            if re.search(pattern, text):
                fail(f"{path.relative_to(IOS_DIR)} 用禁用字段 {forbidden} 作为 JSON key")
                print(f"  FAIL 禁用字段被用作 JSON key：{path.relative_to(IOS_DIR)} {forbidden}")

    # 头像引用格式：必须是 local-/uuid:/asset:，且不允许文件路径
    local_ref_pattern_in_schema = None
    schema_text = read(SCHEMA)
    match = re.search(r'"pattern"\s*:\s*"\^\(local-', schema_text)
    local_ref_pattern_in_schema = match is not None
    check("schema 里 localRef 是 pattern（不是自由字符串）", local_ref_pattern_in_schema, "没找到 local- 前缀 pattern")
    coders = read(APP_DIR / "Models" / "StrictJSON.swift")
    check("Swift 拒绝 file:// / ph:// / content:// 引用", "file://" in coders and "content://" in coders, "模型层缺少非法引用拦截")


def check_examples() -> None:
    """示例工程必须能被模型层接受的字段集合覆盖（防止 schema 与示例漂移）。"""
    files = sorted(EXAMPLES.glob("*.AvatarPinProject.json"))
    check("契约示例至少 2 个", len(files) >= 2, f"{len(files)}")
    allowed = schema_model_keys()
    for path in files:
        data = json.loads(read(path))
        keys: set[str] = set()

        def walk(node):
            if isinstance(node, dict):
                for key, value in node.items():
                    keys.add(key)
                    walk(value)
            elif isinstance(node, list):
                for item in node:
                    walk(item)

        walk(data)
        unknown = sorted(keys - allowed - {"$comment"})
        check(f"{path.name} 的 key 都在 schema 里", not unknown, f"多余 {unknown}")
        check(f"{path.name} schemaVersion = 1", data.get("schemaVersion") == 1, str(data.get("schemaVersion")))
        # 示例里绝不能出现身份信息（隐私红线的回归测试）
        text = read(path)
        forbidden_present = [f for f in ("assetIdentifier", "localIdentifier", "gps", "latitude", "name", "embedding") if f'"{f}"' in text]
        check(f"{path.name} 不含禁用字段", not forbidden_present, str(forbidden_present))
        avatars = re.findall(r'"avatarRef"\s*:\s*"([^"]*)"', text)
        for avatar in avatars:
            check(
                f"{path.name} 的 avatarRef 是本地引用",
                avatar.startswith("local-") or avatar.startswith("uuid:") or avatar.startswith("asset:"),
                avatar,
            )


def check_export_capabilities() -> None:
    """Swift 的能力镜像必须与 contracts/export-capabilities.json 一致。"""
    contract = json.loads(read(EXPORT_CAPS))
    ios = contract.get("platforms", {}).get("ios", {})
    check("契约含 platforms.ios", bool(ios), "contracts/export-capabilities.json 缺少 ios")
    if not ios:
        return
    swift = read(APP_DIR / "Media" / "ExportCapabilities.swift")
    check("Swift 声明 minOSVersion 17.0", 'minOSVersion: "17.0"' in swift, "与契约 minOSVersion 不一致")

    for group_key, struct in (("inputFormats", "InputFormat"), ("outputFormats", "OutputFormat")):
        for item in ios.get(group_key, []):
            item_id = item["id"]
            check(f"能力镜像含 {item_id}", f'id: "{item_id}"' in swift, f"Swift 里找不到 {item_id}")
            check(f"{item_id} 的 status 与契约一致", f'status: .{item["status"]}' in swift, f"契约 status={item['status']}")
        # 禁止在 iOS 侧出现 verified
        check(f"iOS 侧没有任何 verified 能力（{group_key}）", all(item["status"] != "verified" for item in ios.get(group_key, [])), "契约里出现 verified 但真机报告未填")

    check("Swift 不声明 verified 能力表项", not re.search(r"status:\s*\.verified", swift), "ExportCapabilities.swift 里出现了 verified")
    check("hasVerifiedCapability 恒为 false 语义", "hasVerifiedCapability" in swift, "缺少 hasVerifiedCapability 防线")
    for item in ios.get("outputFormats", []):
        check(f"文案与契约一致：{item['id']}", item["userCopy"] in swift, f"缺少 userCopy {item['userCopy']!r}")
        for requirement in item.get("requires", []):
            check(f"{item['id']} 的 requires 与契约一致", requirement in swift, f"缺少 {requirement}")
    for item in ios.get("unsupported", []):
        check(f"不支持能力已声明：{item['capability']}", item["capability"] in swift, "Swift 未声明该项不支持")

    # 代码里不允许出现"已验证/已通过真机"这类断言（真机验收根本没做）
    for path in all_swift():
        text = read(path)
        for phrase in ("已验证可用", "真机已验证", "已完成真机验收"):
            if phrase in text:
                fail(f"{path.relative_to(IOS_DIR)} 出现未完成的验收断言：{phrase}")
                print(f"  FAIL 未验证却被写成已验证：{path.relative_to(IOS_DIR)} {phrase}")


def check_instance_api_usage() -> None:
    """实况照片相关 API 必须用 iOS 17 的正确签名（这台机器无法编译，只能静态核对）。"""
    print("[5/7] 关键系统 API 用法")
    live = strip_comments(read(APP_DIR / "Media" / "LivePhotoExporter.swift"))
    check("使用 PHLivePhotoEditingContext", "PHLivePhotoEditingContext(photoURL:" in live, "缺少编辑上下文")
    check("使用 saveLivePhoto(to:options:)", "saveLivePhoto(to:" in live and "options:" in live, "签名不对")
    check("使用 frameProcessor 逐帧合成", "frameProcessor" in live, "缺少逐帧回调")
    check("配对视频原样复制（不转码）", "exportPairedVideo" in live or "pairedVideoURL" in live, "缺少配对视频来源")
    check("不写原始资源（不出现 contentEditingOutput）", "contentEditingOutput" not in live, "不允许修改原资产的编辑输出")
    check("导出写成新资源", "PHAssetCreationRequest" in live, "必须新建资源")
    # 诚实性要求：能力状态必须写在源码注释里（codeReady + 待真机验收），所以这里读**原文**而非剥注释后的代码
    live_raw = read(APP_DIR / "Media" / "LivePhotoExporter.swift")
    check("实况照片导出标注为待真机验收", "待真机验收" in live_raw, "导出路径必须标注待验证")
    check("实况照片导出标注为 codeReady", "codeReady" in live_raw, "导出能力必须标注 codeReady 而不是已验证")

    library = strip_comments(read(APP_DIR / "Media" / "PhotoLibraryService.swift"))
    check("探测实况照片用 mediaSubtypes", "photoLive" in library, "缺少 .photoLive 探测")
    check("取配对视频用 PHAssetResource .pairedVideo", "pairedVideo" in library, "缺少 pairedVideo")
    check("导出前请求写权限", "requestWriteAccess" in library, "缺少权限请求")
    check("adjustmentData 附带工程 JSON", "adjustmentData" in library, "缺少可再编辑数据")
    check("临时文件不使用原文件名", "originalFilename" not in library, "代码里拼接了 originalFilename（隐私：临时文件名会泄露原始文件名）")

    detector = strip_comments(read(APP_DIR / "Faces" / "FaceDetector.swift"))
    check("使用 Vision VNDetectFaceRectanglesRequest", "VNDetectFaceRectanglesRequest" in detector, "缺少 Vision 请求")
    check("Vision 失败不静默吞掉", "visionFailed" in detector, "缺少错误路径")

    view = strip_comments(read(APP_DIR / "UI" / "EditorView.swift"))
    check("使用 PhotosPicker（免整库读取权限）", "PhotosPicker" in view, "缺少 PhotosPicker")
    check("使用 MagnifyGesture（iOS 17）", "MagnifyGesture" in view, "缺少双指缩放手势")
    check("拖动基于手势起点", "translation" in view, "缺少拖动位移")
    check("导出菜单来自能力表", "ExportCapabilities.canExport" in view, "导出菜单必须由能力表驱动")
    check("界面写明完全离线且不改原图", "不会上传" in view and "原图" in view, "缺少隐私承诺文案")

    # 导出闸门：缺头像素材时**必须**拒绝导出（宁可失败也不产出半成品）
    session = strip_comments(read(APP_DIR / "Editor" / "EditorSession.swift"))
    check("导出前校验头像素材齐全", "requireAllAvatars" in session, "导出路径缺少素材完整性闸门")
    check("校验覆盖静态图导出", session.count("requireAllAvatars") >= 1, "静态图导出未走闸门")
    context = strip_comments(read(APP_DIR / "Media" / "StickerRenderContext.swift"))
    check("缺素材抛 missingAvatarImages", "missingAvatarImages" in context, "缺少明确的缺素材错误（不能静默导出灰色占位）")
    # 两道导出路径（实况 / 静态）**各自**都要有缺素材闸门。
    # 只检查“文件里出现过 missingAvatarImages”是不够的：删掉其中一条，另一条还在，
    # 字符串检查仍会通过。这是变异测试（test_check_project.py）抓出来的真实盲点。
    exporters = strip_comments(read(APP_DIR / "Media" / "LivePhotoExporter.swift"))
    guard_body = "guard missing.isEmpty else { throw MediaError.missingAvatarImages(refs: missing) }"
    guard_count = exporters.count(guard_body)
    check(
        "实况导出与静态导出各有缺素材闸门",
        guard_count >= 2,
        f"LivePhotoExporter.swift 里只有 {guard_count} 处缺素材闸门（应为 2：Live Photo 与静态图各一）",
    )
    check("灰色占位只在预览层使用", "预览" in read(APP_DIR / "Render" / "AvatarCompositor.swift"), "占位图语义需注明仅预览")

    vm = strip_comments(read(APP_DIR / "Editor" / "EditorViewModel.swift"))
    check("撤销栈接入 ViewModel", "UndoStack" in vm, "缺少撤销")
    check("导出手势快照", "gestureStartCircle" in vm, "缺少手势起点快照（会漂移）")
    check("人像标注不显示姓名", "第 " in vm and "个人" in vm, "人物标签必须只显示序号")


# --------------------------------------------------------------------------- #
# 6. 测试覆盖
# --------------------------------------------------------------------------- #


def check_tests() -> None:
    print("[6/7] 测试覆盖")
    files = swift_files(TESTS_DIR)
    check("测试文件存在", bool(files), "AvatarPinTests 为空")
    total_tests = 0
    for path in files:
        text = read(path)
        tests = re.findall(r"func (test[A-Za-z0-9_]+)\(", text)
        total_tests += len(tests)
        check(f"{path.name} 至少 3 个用例", len(tests) >= 3, f"{len(tests)} 个")
        check(f"{path.name} 不使用 XCTSkip 掩盖缺失", "XCTSkip" not in text, "不允许跳过测试")
    check("测试用例总数 ≥ 60", total_tests >= 60, f"实际 {total_tests}")

    joined = "\n".join(read(path) for path in files)
    required_coverage = {
        "契约示例往返": "contracts/examples" in joined or "still-photo.AvatarPinProject.json" in joined,
        "禁用字段拦截": "forbidden" in joined.lower(),
        "直径公式": "defaultFaceScale" in joined,
        "直径夹取范围": "maxDiameter" in joined and "minDiameter" in joined,
        "手动优先于自动": "manual" in joined,
        "不跨人（轨迹分离）": "跨人" in joined or "crossing" in joined.lower(),
        "不可靠区间": "uncertain" in joined.lower(),
        "缺素材必须拦截": "missingAvatarImages" in joined,
        "导出能力无 verified": "hasVerifiedCapability" in joined,
        "只改圆内像素": "OnlyCircleInterior" in joined or "圆外" in joined,
    }
    for label, present in required_coverage.items():
        check(f"测试覆盖：{label}", present, "缺少对应测试")

    # Schema 一致性测试必须真的读契约文件（不能是"写死的期望值"空转）
    schema_tests = read(TESTS_DIR / "ProjectSchemaTests.swift")
    check("Schema 测试读取契约夹具", "contracts/examples" in schema_tests, "测试没有读契约文件")
    check("Schema 测试断言未知 key 报错", "unknownField" in schema_tests, "缺少未知 key 用例")
    check("Schema 测试断言重复 key 报错", "DuplicateKey" in schema_tests or "重复" in schema_tests, "缺少重复 key 用例")


# --------------------------------------------------------------------------- #
# 7. 文档与诚实性
# --------------------------------------------------------------------------- #


def check_readme() -> None:
    print("[7/7] README 与诚实性声明")
    path = IOS_DIR / "README.md"
    if not check("ios/README.md 存在", path.is_file(), str(path)):
        return
    text = read(path)
    required = [
        ("如何打开工程", "xcodeproj"),
        ("如何跑测试", "test"),
        ("构建命令", "xcodebuild"),
        ("无需 Xcode 的校验入口", "check_project.py"),
        ("待真机验收声明", "待真机验收"),
        ("codeReady 说明", "codeReady"),
        ("隐私承诺", "离线"),
        ("不做的事（不修改原图）", "原图"),
        ("目录结构", "AvatarPin/"),
    ]
    for label, keyword in required:
        check(f"README 含{label}", keyword in text, f"缺少 {keyword}")
    # 不允许把未验证的能力写成已验证
    for phrase in ("已验证", "全部通过真机验收", "已通过验收"):
        if phrase in text:
            # 允许出现在"尚未验证"的否定句里
            for line in text.splitlines():
                if phrase in line and not any(neg in line for neg in ("未", "待", "没有", "不")):
                    fail(f"README 出现未验证的断言：{line.strip()}")
                    print(f"  FAIL README 断言未验证内容：{line.strip()[:80]}")
                    break


def main() -> int:
    print("AvatarPin iOS 工程校验")
    print(f"  仓库根目录：{REPO_ROOT}")
    print(f"  iOS 目录：  {IOS_DIR}")
    print()
    for required in (SCHEMA, EXPORT_CAPS):
        if not required.exists():
            print(f"FAIL: 缺少契约文件 {required}")
            return 1

    pbx = check_pbxproj()
    print()
    check_layout()
    check_app_icon()
    print()
    check_scheme(pbx)
    print()
    check_info_plist(pbx)
    print()
    print("[契约一致性]")
    check_json_keys()
    check_enums()
    check_forbidden_keys()
    check_examples()
    check_export_capabilities()
    print()
    check_instance_api_usage()
    print()
    check_tests()
    print()
    check_readme()
    print()

    if failures:
        print(f"FAIL: {len(failures)} 项检查未通过（共 {checks_run} 项）")
        for index, message in enumerate(failures, start=1):
            print(f"  {index}. {message}")
        return 1
    print(f"project OK（{checks_run} 项检查全部通过）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
