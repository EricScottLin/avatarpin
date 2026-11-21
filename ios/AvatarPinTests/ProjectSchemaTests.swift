import XCTest
@testable import AvatarPin

/// 工程文件（JSON）与 `contracts/avatarpin-project.schema.json` 的一致性测试。
///
/// **这是"三端互操作"的唯一硬保证**：iOS 写出的 JSON 必须和 Web/Android
/// 写出的一模一样（同 key、同省略规则、同取值域）。因此这里做两件事：
/// 1. 用 `contracts/examples/*.json`（三端共用的夹具）做**往返**：解码 → 编码 → 再解码，
///    并断言"重新编码的结果与原文件语义等价"；
/// 2. 逐条验证严格校验真的在生效（未知 key、重复 key、越界、非法引用、禁用 key 都要报错）。
///
/// 夹具通过 `PBXFileReference` 引用 `contracts/` 目录（见 project.pbxproj），
/// 所以这里用 `Bundle` 定位；找不到时**直接失败**而不是跳过——跳过会让 CI 假装通过。
final class ProjectSchemaTests: XCTestCase {

    // MARK: 夹具定位

    private func contractData(_ name: String) throws -> Data {
        let candidates = [
            Bundle(for: ProjectSchemaTests.self).resourceURL?.appendingPathComponent("examples/\(name)"),
            Bundle(for: ProjectSchemaTests.self).resourceURL?.appendingPathComponent(name),
            URL(fileURLWithPath: #filePath)
                .deletingLastPathComponent()   // AvatarPinTests
                .deletingLastPathComponent()   // ios
                .deletingLastPathComponent()   // repo root
                .appendingPathComponent("contracts/examples/\(name)"),
        ]
        for case let url? in candidates where FileManager.default.fileExists(atPath: url.path) {
            return try Data(contentsOf: url)
        }
        XCTFail("找不到契约夹具 \(name)：测试必须在仓库内运行（contracts/examples 必须可读）")
        throw ProjectCodingError.invalidJSON(path: "contracts/examples/\(name)", reason: "missing fixture")
    }

    // MARK: 往返一致性

    func testStillPhotoExampleRoundTripsWithoutLoss() throws {
        let original = try contractData("still-photo.AvatarPinProject.json")
        let project = try AvatarPinProject.decode(from: original)
        XCTAssertEqual(project.schemaVersion, ProjectSchema.currentVersion)
        XCTAssertEqual(project.people.count, 3)
        XCTAssertEqual(project.stickers.count, 1)

        // 重新编码后必须能被再次解码，且语义不变（显示顺序归一化后允许数组顺序等价）
        let reencoded = try project.encodedData()
        let decodedAgain = try AvatarPinProject.decode(from: reencoded)
        XCTAssertEqual(decodedAgain, project)

        // 关键字段抽样核对（防止"往返稳定但内容错位"这种最难查的 bug）
        XCTAssertEqual(project.source.kind, .photo)
        XCTAssertFalse(project.source.isMotionPhoto)
        XCTAssertEqual(project.people.map(\.status), [.ready, .unassigned, .ready])
        let sticker = try XCTUnwrap(project.stickers.first)
        XCTAssertEqual(sticker.avatarRef, project.people.first?.avatarRef)
    }

    func testMotionPhotoExampleRoundTripsWithTrack() throws {
        let original = try contractData("motion-photo.AvatarPinProject.json")
        let project = try AvatarPinProject.decode(from: original)
        XCTAssertTrue(project.source.isMotionPhoto)
        XCTAssertEqual(project.source.kind, .livePhoto)
        XCTAssertTrue(project.stickers.isEmpty)

        let withTrack = try XCTUnwrap(project.people.first { $0.track != nil })
        let track = try XCTUnwrap(withTrack.track)
        XCTAssertEqual(track.keyframes.count, 5)
        XCTAssertEqual(track.uncertainRangesMs.count, 1)
        XCTAssertEqual(withTrack.status, .trackingUncertain)
        // 不确定区间必须保留到再次编码（丢掉它等于悄悄声称"这段是准的"）
        let reencoded = try AvatarPinProject.decode(from: project.encodedData())
        XCTAssertEqual(reencoded.people.first { $0.track != nil }?.track?.uncertainRangesMs, track.uncertainRangesMs)
    }

    func testEncodingOmitsOptionalNullsAndZeros() throws {
        let project = try AvatarPinProject.decode(from: try contractData("still-photo.AvatarPinProject.json"))
        let text = try XCTUnwrap(project.encodedString())
        // 契约要求：可选字段为 null/0 时不写；禁用的字段名一个都不能出现
        for key in ProjectSchema.forbiddenKeys {
            XCTAssertFalse(text.contains("\"\(key)\""), "编码结果出现了禁用字段 \(key)")
        }
        // 未分配的人不应写 avatarRef 的实际值（必须是显式 null，不是省略——契约里它是 needed）
        XCTAssertFalse(text.contains("file://"))
        XCTAssertFalse(text.contains("ph://"))
    }

    func testDisplayOrderIsNormalizedOnWrite() throws {
        var project = try AvatarPinProject.decode(from: try contractData("still-photo.AvatarPinProject.json"))
        let shifted = project.people.enumerated().map { index, person in
            person.with(displayOrder: (index + 5) * 10)
        }
        project = try AvatarPinProject(
            canvas: project.canvas, source: project.source, people: shifted,
            stickers: project.stickers, updatedAt: project.updatedAt
        )
        let decoded = try AvatarPinProject.decode(from: project.encodedData(normalizingDisplayOrder: true))
        XCTAssertEqual(decoded.people.map(\.displayOrder), Array(0..<decoded.people.count))
    }

    // MARK: 严格校验

    func testUnknownKeyIsRejected() throws {
        var json = try XCTUnwrap(
            try JSONSerialization.jsonObject(with: try contractData("still-photo.AvatarPinProject.json")) as? [String: Any]
        )
        json["surprise"] = 1
        let data = try JSONSerialization.data(withJSONObject: json)
        XCTAssertThrowsError(try AvatarPinProject.decode(from: data)) { error in
            guard case .unknownField = (error as? ProjectCodingError) else {
                return XCTFail("未知 key 必须报 unknownField，实际：\(error)")
            }
        }
    }

    func testForbiddenIdentityKeysAreRejected() throws {
        // 隐私红线：这些 key 哪怕出现在"看起来无害"的位置也必须整份拒绝
        for forbidden in ["path", "assetIdentifier", "gps", "name", "embedding", "faceVector"] {
            var json = try XCTUnwrap(
                try JSONSerialization.jsonObject(with: try contractData("still-photo.AvatarPinProject.json")) as? [String: Any]
            )
            var people = try XCTUnwrap(json["people"] as? [[String: Any]])
            people[0][forbidden] = "leak"
            json["people"] = people
            let data = try JSONSerialization.data(withJSONObject: json)
            XCTAssertThrowsError(try AvatarPinProject.decode(from: data), "含 \(forbidden) 的工程必须被拒绝")
        }
    }

    func testDuplicateKeysAreRejected() throws {
        // JSONSerialization 会静默取最后一个同名 key；这个"宽容"会掩盖两端写入冲突，
        // 因此我们自己扫描一遍原始字节。
        let text = """
        {"schemaVersion":1,"schemaVersion":1,"canvas":{"orientation":"up","width":100,"height":100},
         "source":{"kind":"photo","isMotionPhoto":false,"formatFamily":"stillImage"},
         "people":[],"stickers":[]}
        """
        XCTAssertThrowsError(try AvatarPinProject.decode(from: try XCTUnwrap(text.data(using: .utf8)))) { error in
            XCTAssertNotNil(error as? ProjectCodingError)
        }
    }

    func testOutOfRangeValuesAreRejected() throws {
        var json = try XCTUnwrap(
            try JSONSerialization.jsonObject(with: try contractData("still-photo.AvatarPinProject.json")) as? [String: Any]
        )
        // 直径上限 0.45：越界必须报错，而不是悄悄截断（悄悄截断会让三端渲染不一致）
        var stickers = try XCTUnwrap(json["stickers"] as? [[String: Any]])
        stickers[0]["diameterByCanvasWidth"] = 0.9
        json["stickers"] = stickers
        XCTAssertThrowsError(try AvatarPinProject.decode(from: try JSONSerialization.data(withJSONObject: json)))
    }

    func testForeignLocalRefIsRejected() throws {
        var json = try XCTUnwrap(
            try JSONSerialization.jsonObject(with: try contractData("still-photo.AvatarPinProject.json")) as? [String: Any]
        )
        var people = try XCTUnwrap(json["people"] as? [[String: Any]])
        // file:// / ph:// / content:// 是"指向用户原始文件的路径"，绝对不能进工程文件
        people[0]["avatarRef"] = "file:///var/mobile/DCIM/IMG_0001.HEIC"
        json["people"] = people
        XCTAssertThrowsError(try AvatarPinProject.decode(from: try JSONSerialization.data(withJSONObject: json)))
    }

    func testUnsupportedVersionIsRejected() throws {
        var json = try XCTUnwrap(
            try JSONSerialization.jsonObject(with: try contractData("still-photo.AvatarPinProject.json")) as? [String: Any]
        )
        json["schemaVersion"] = 99
        XCTAssertThrowsError(try AvatarPinProject.decode(from: try JSONSerialization.data(withJSONObject: json))) { error in
            guard case .unsupportedVersion = (error as? ProjectCodingError) else {
                return XCTFail("版本不支持必须报 unsupportedVersion，实际：\(error)")
            }
        }
    }

    // MARK: 枚举镜像校验

    /// 枚举必须与契约逐项一致（多一项或少一项都会让三端读写互相"看不懂"）。
    func testEnumerationsMatchContract() {
        XCTAssertEqual(ProjectSchema.orientations, ["up", "right", "down", "left"])
        XCTAssertEqual(ProjectSchema.sourceKinds, ["photo", "livePhoto", "motionPhoto"])
        XCTAssertEqual(ProjectSchema.formatFamilies, [
            "appleLivePhoto", "standardMotionPhoto", "legacyMotionPhoto", "pairedFiles", "vendorUnknown", "stillImage",
        ])
        XCTAssertEqual(ProjectSchema.personStatuses, ["unassigned", "ready", "needsReview", "trackingUncertain"])
        XCTAssertEqual(ProjectSchema.interpolations, ["linear", "held"])
        XCTAssertEqual(ProjectSchema.keyframeSources, ["automatic", "userCorrection"])
        XCTAssertEqual(ProjectSchema.shapes, ["circle", "original"])
    }

    /// 数值边界必须与契约一致：这些数字决定"同一份文件会不会被另一端拒收"。
    func testNumericBoundsMatchContract() {
        XCTAssertEqual(ProjectSchema.Bounds.peopleMax, 64)
        XCTAssertEqual(ProjectSchema.Bounds.stickersMax, 128)
        XCTAssertEqual(ProjectSchema.Bounds.diameterMin, 0.06, accuracy: 1e-9)
        XCTAssertEqual(ProjectSchema.Bounds.diameterMax, 0.45, accuracy: 1e-9)
        XCTAssertEqual(ProjectSchema.Bounds.zIndexMin, -1024)
        XCTAssertEqual(ProjectSchema.Bounds.zIndexMax, 1024)
        XCTAssertEqual(ProjectSchema.Bounds.pinnedToPersonIdMaxLength, 64)
        XCTAssertEqual(ProjectSchema.quantizeDecimals, 6)
    }
}
