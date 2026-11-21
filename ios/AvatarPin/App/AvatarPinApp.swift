import SwiftUI

/// 应用入口。
///
/// 这里刻意做得非常薄：**没有任何网络初始化、没有账号、没有分析 SDK**。
/// "完全离线"不是靠开关关掉的，而是工程里根本没有联网代码——
/// 唯一可能的网络行为是 iOS 系统在你授权后从 iCloud 下载你自己的原片。
@main
struct AvatarPinApp: App {
    @StateObject private var model = EditorViewModel()

    /// 外观跟随系统（不做强制深色/浅色，避免用户照片显示被"调色"）。
    var body: some Scene {
        WindowGroup {
            EditorView(model: model)
                .tint(.accentColor)
        }
    }
}
