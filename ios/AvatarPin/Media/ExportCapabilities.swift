import Foundation

/// 导出能力矩阵（iOS 端）。
///
/// 唯一真相源：`contracts/export-capabilities.json` 的 `platforms.ios`。
/// 为什么不在代码里硬编码"支持实况照片"：能力取决于设备、系统版本与相册实现，
/// 只有真机验收过的组合才能声称 `verified`。
///
/// status 取值（与契约 `$comment` 一致）：
/// * `verified`：真机验收通过（`docs/reports/IOS_DEVICE_REPORT.md` 有记录）；
/// * `codeReady`：代码与自动化测试完成，**等待真机验收**；UI 显示为"可导出（待设备验证）"；
/// * `experimental`：只做探测与安全降级；
/// * `blocked`：明确不支持——UI 必须隐藏或置灰，**不允许静默降级**。
///
/// **当前 iOS 的两项导出能力都是 `codeReady`，没有任何一项是 `verified`。**
/// 任何 status 变更必须同时更新契约里的 `evidence` 与 docs/reports/ 下的记录。
enum ExportCapabilities {

    enum Status: String, CaseIterable {
        case verified
        case codeReady
        case experimental
        case blocked

        var isAvailable: Bool { self != .blocked }

        /// 给用户看的标签：`verified` 之外一律带"待验证"。
        var userVisibleLabel: String {
            switch self {
            case .verified: return "已验证（真机可用）"
            case .codeReady: return "可导出（待设备验证）"
            case .experimental: return "实验性"
            case .blocked: return "不可用"
            }
        }
    }

    struct InputFormat: Equatable {
        let id: String
        let family: SourceInfo.FormatFamily
        let displayName: String
        let status: Status
        let evidence: String
    }

    struct OutputFormat: Equatable {
        let id: String
        let displayName: String
        let resultKind: String
        let userCopy: String
        let requires: [String]
        let status: Status
        let evidence: String

        func isAvailable(for input: InputFormat) -> Bool {
            guard status.isAvailable else { return false }
            guard !requires.isEmpty else { return true }
            return requires.contains("input:\(input.id)") && input.status.isAvailable
        }
    }

    struct DegradeRule: Equatable {
        let trigger: String
        let action: String
        let notice: String
        let fallback: String?
    }

    struct UnsupportedCapability: Equatable {
        let capability: String
        let userCopy: String
        let status: Status
        /// 契约里该条目的"原因/说明"字段（用于镜像校验与展示）。
        var reason: String { capability }
    }

    struct Platform: Equatable {
        /// 平台标识（与契约 `platforms.<id>` 的 key 相同）。
        let id: String
        let displayName: String
        let minOSVersion: String
        let inputs: [InputFormat]
        let outputs: [OutputFormat]
        let unsupported: [UnsupportedCapability]
        let degradeRules: [DegradeRule]

        func input(forFamily family: SourceInfo.FormatFamily) -> InputFormat? {
            inputs.first { $0.family == family }
        }

        func outputs(for input: InputFormat) -> [OutputFormat] {
            outputs.filter { $0.isAvailable(for: input) }
        }

        /// 推荐输出：优先实况照片；输入不是实况照片时退回普通照片。
        func recommendedOutput(for input: InputFormat) -> OutputFormat? {
            let available = outputs(for: input)
            return available.first { $0.resultKind == "livePhoto" }
                ?? available.first { $0.id == "apple-still-new-asset" }
                ?? available.first
        }

        /// 为什么不能导出实况照片（给用户看的一句话）。nil 表示可以。
        func livePhotoBlockedReason(for input: InputFormat) -> String? {
            guard let output = outputs.first(where: { $0.resultKind == "livePhoto" }) else {
                return "当前版本不支持实况照片导出"
            }
            if output.status == .blocked { return "当前设备不支持实况照片导出" }
            if !output.requires.contains("input:\(input.id)") {
                return "当前输入格式（\(input.displayName)）不能导出为实况照片；可导出为普通照片"
            }
            return nil
        }
    }

    /// iOS 平台的能力声明。**这是代码里的镜像**，`ios/scripts/check_project.py`
    /// 会把它与 `contracts/export-capabilities.json` 逐条比对（id/status/resultKind/requires）。
    ///
    /// 刻意不在这里写任何 `verified`：真机报告为空时，代码里也不允许出现"已验证"。
    static let iOS = Platform(
        id: "ios",
        displayName: "iOS",
        minOSVersion: "17.0",
        inputs: [
            InputFormat(
                id: "apple-live-photo",
                family: .appleLivePhoto,
                displayName: "iPhone 实况照片",
                status: .codeReady,
                evidence: "docs/reports/IOS_DEVICE_REPORT.md（待填）"
            ),
            InputFormat(
                id: "apple-still",
                family: .stillImage,
                displayName: "普通照片（JPEG/HEIC）",
                status: .codeReady,
                evidence: "自动化：ios/AvatarPinTests"
            ),
        ],
        outputs: [
            OutputFormat(
                id: "apple-live-photo-new-asset",
                displayName: "保存为新的实况照片",
                resultKind: "livePhoto",
                userCopy: "另存为新的实况照片，保留原件与声音",
                requires: ["input:apple-live-photo"],
                status: .codeReady,
                evidence: "需真机：复制资源 → frameProcessor/saveLivePhoto → 相册识别 .photoLive"
            ),
            OutputFormat(
                id: "apple-still-new-asset",
                displayName: "保存为新的照片",
                resultKind: "photo",
                userCopy: "另存为新的照片，保留原件",
                requires: ["input:apple-still"],
                status: .codeReady,
                evidence: "自动化：ios/AvatarPinTests"
            ),
        ],
        unsupported: [
            UnsupportedCapability(
                capability: "HDR/10-bit/Dolby Vision 无损保留",
                userCopy: "此素材为 HDR，当前版本会转为 SDR",
                status: .blocked
            ),
            UnsupportedCapability(
                capability: "Apple 格式跨端互转（Android 生成 Apple Live Photo）",
                userCopy: "不在 MVP 范围",
                status: .blocked
            ),
        ],
        // 降级规则来自契约的全局 `degradeRules`；iOS 端只关心与自己相关的几条。
        degradeRules: [
            DegradeRule(
                trigger: "input HDR / 10-bit / Dolby Vision",
                action: "explicitNotice",
                notice: "此素材为 HDR，当前版本会转为 SDR",
                fallback: nil
            ),
            DegradeRule(
                trigger: "audio codec not directly copyable",
                action: "explicitNotice",
                notice: "音频将重新编码",
                fallback: nil
            ),
            DegradeRule(
                trigger: "face track low confidence",
                action: "userPrompt",
                notice: "跟踪不确定：请检查或添加关键帧修正",
                fallback: nil
            ),
            DegradeRule(
                trigger: "insufficient free disk space",
                action: "block",
                notice: "临时空间不足，无法开始导出",
                fallback: nil
            ),
        ]
    )

    /// 按输入来源（探测结果）给出可用的导出项。
    static func availableOutputs(for source: SourceInfo) -> [OutputFormat] {
        guard let input = iOS.input(forFamily: source.formatFamily) else { return [] }
        return iOS.outputs(for: input)
    }

    /// 是否可以把这份工程导出成实况照片。UI 的导出菜单只根据这个开关显示条目。
    static func canExportLivePhoto(source: SourceInfo) -> Bool {
        guard source.kind == .livePhoto, source.isMotionPhoto else { return false }
        return availableOutputs(for: source).contains { $0.resultKind == "livePhoto" }
    }

    /// 是否可以把这份工程导出成普通照片。
    static func canExportStill(source: SourceInfo) -> Bool {
        _ = source
        return iOS.outputs.contains { $0.id == "apple-still-new-asset" && $0.status.isAvailable }
    }

    /// 当前没有任何 `verified` 能力——真机报告未填时恒为 false。
    /// 这个函数存在的意义是：任何想"悄悄标成已验证"的改动都会先撞上它。
    static var hasVerifiedCapability: Bool {
        iOS.inputs.contains { $0.status == .verified } || iOS.outputs.contains { $0.status == .verified }
    }
}
