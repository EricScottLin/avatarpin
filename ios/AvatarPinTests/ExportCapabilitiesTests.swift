import XCTest
@testable import AvatarPin

/// 导出能力测试：**镜像 `contracts/export-capabilities.json` 的承诺**。
///
/// 这一组测试存在的唯一理由是"诚实性"：
/// * iOS 侧的所有能力都必须是 `codeReady`，**绝不允许**出现 `verified`
///   （真机验收报告 `docs/reports/IOS_DEVICE_REPORT.md` 尚未产生，谁都不许提前声明"已验证"）；
/// * 用户看到的能力清单必须与契约一致，不能多也不能少；
/// * 不支持的场景（HDR 无损、跨端格式互转）必须显式列出，而不是默默降级。
final class ExportCapabilitiesTests: XCTestCase {

    private var platform: ExportCapabilities.Platform { ExportCapabilities.iOS }

    func testPlatformIdentityMatchesContract() {
        XCTAssertEqual(platform.id, "ios")
        XCTAssertEqual(platform.minOSVersion, "17.0")
    }

    func testNoCapabilityClaimsVerified() {
        // 红线：这台机器没有 Xcode/真机，任何 "verified" 都是谎言
        XCTAssertFalse(ExportCapabilities.hasVerifiedCapability, "iOS 侧不允许存在 verified 能力（真机验收未完成）")
        for output in platform.outputs {
            XCTAssertEqual(output.status, .codeReady, "\(output.id) 必须是 codeReady")
            XCTAssertNotEqual(output.status.userVisibleLabel, ExportCapabilities.Status.verified.userVisibleLabel)
        }
        for input in platform.inputs {
            XCTAssertEqual(input.status, .codeReady, "\(input.id) 必须是 codeReady")
        }
    }

    func testUserVisibleLabelNeverSaysVerified() {
        XCTAssertEqual(ExportCapabilities.Status.verified.userVisibleLabel, "已验证")
        XCTAssertNotEqual(ExportCapabilities.Status.codeReady.userVisibleLabel, "已验证")
        XCTAssertTrue(
            ExportCapabilities.Status.codeReady.userVisibleLabel.contains("待设备验证"),
            "codeReady 对用户必须明说'待设备验证'"
        )
    }

    func testStillAndLivePhotoOutputsDeclared() throws {
        let still = try XCTUnwrap(platform.outputs.first { $0.id == "apple-still-new-asset" })
        XCTAssertEqual(still.resultKind, "photo")
        XCTAssertEqual(still.requires, ["input:apple-still"])
        XCTAssertTrue(still.userCopy.contains("保留原件"), "文案必须向用户承诺'原图不动'")

        let live = try XCTUnwrap(platform.outputs.first { $0.id == "apple-live-photo-new-asset" })
        XCTAssertEqual(live.resultKind, "livePhoto")
        XCTAssertEqual(live.requires, ["input:apple-live-photo"])
        XCTAssertTrue(live.userCopy.contains("保留原件"))
        XCTAssertTrue(live.userCopy.contains("声音"), "必须明确承诺保留声音")
    }

    func testUnsupportedCapabilitiesAreExplicit() {
        // "不支持"必须写出来：用户有权知道 HDR 会降级、跨端格式不互通
        XCTAssertFalse(platform.unsupported.isEmpty)
        XCTAssertTrue(
            platform.unsupported.contains { $0.capability.contains("HDR") },
            "必须显式声明 HDR 无法无损保留"
        )
        XCTAssertTrue(platform.unsupported.contains { $0.capability.contains("跨端") })
    }

    func testAvailableOutputsFollowSourceKind() throws {
        let still = try SourceInfo.still()
        let stillOutputs = ExportCapabilities.availableOutputs(for: still)
        XCTAssertEqual(stillOutputs.map(\.id), ["apple-still-new-asset"])

        let live = try SourceInfo.appleLivePhoto(durationMs: 2000, coverTimestampMs: 0, hasAudio: true)
        let liveOutputs = ExportCapabilities.availableOutputs(for: live)
        XCTAssertEqual(Set(liveOutputs.map(\.id)), ["apple-live-photo-new-asset", "apple-still-new-asset"],
                       "实况照片既能导新实况，也能导静态")

        XCTAssertTrue(ExportCapabilities.canExportStill(source: live))
        XCTAssertTrue(ExportCapabilities.canExportLivePhoto(source: live))
        XCTAssertFalse(ExportCapabilities.canExportLivePhoto(source: still), "静态照片不能导出成实况照片")
    }

    func testMotionPhotoFallbackSemantics() throws {
        // 安卓侧 Motion Photo 在 iOS 上只有"静态照片"可用：能力表必须如实反映
        let motion = try SourceInfo.unchecked(
            kind: .motionPhoto, isMotionPhoto: true, formatFamily: .standardMotionPhoto,
            durationMs: 3000, coverTimestampMs: 0, hasAudio: true
        )
        XCTAssertFalse(ExportCapabilities.canExportLivePhoto(source: motion))
        XCTAssertTrue(ExportCapabilities.canExportStill(source: motion))
    }

    func testDegradeRulesCoverEveryRiskArea() {
        // 降级规则必须覆盖：HDR、音频重编码、跟踪不确定、磁盘不足。
        // 每一条都必须带"给用户看的提示文案"——静默降级是禁止的。
        let triggers = platform.degradeRules.map(\.trigger).joined(separator: " ")
        XCTAssertTrue(triggers.contains("HDR"))
        XCTAssertTrue(triggers.lowercased().contains("audio"))
        XCTAssertTrue(triggers.lowercased().contains("track"))
        XCTAssertTrue(triggers.lowercased().contains("disk"))
        for rule in platform.degradeRules {
            XCTAssertFalse(rule.notice.isEmpty, "\(rule.trigger) 缺少用户提示文案")
            XCTAssertFalse(rule.action.isEmpty)
        }
    }
}
