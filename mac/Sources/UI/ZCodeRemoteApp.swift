import Sparkle
import SwiftUI

@main
struct ZCodeRemoteApp: App {
    /// CI/调试入口：`-ZCODE_AUTOPEN_URL <url>` 启动参数可自动添加并打开一个实例。
    @State private var autoOpenURL: String? = {
        let args = ProcessInfo.processInfo.arguments
        guard let idx = args.firstIndex(of: "-ZCODE_AUTOPEN_URL"), idx + 1 < args.count else { return nil }
        return args[idx + 1]
    }()
    /// 应用内更新：启动即开始按周期自动检查，「检查更新…」菜单用于手动触发
    private let updaterController: SPUStandardUpdaterController
    @Environment(\.scenePhase) private var scenePhase

    init() {
        updaterController = SPUStandardUpdaterController(
            startingUpdater: true, updaterDelegate: nil, userDriverDelegate: nil)
    }

    var body: some Scene {
        WindowGroup {
            RootView(autoOpenURL: autoOpenURL)
                // iOS 用的单参 onChange 在 macOS 14 已弃用，这里换等价双参版（行为一致）
                .onChange(of: scenePhase) { _, phase in
                    TaskDone.appActive = phase == .active
                    if phase == .active {
                        // 回前台时按未读实例数刷新角标
                        TaskDone.syncBadge()
                    }
                }
                .task {
                    TaskDone.requestAuthorization()
                    // 通道二（ntfy 推送）：进程常驻即订阅，此后跟随实例表自动增删连接
                    PushListener.shared.start()
                }
        }
        .commands {
            CommandGroup(after: .appInfo) {
                Button("检查更新…") { updaterController.checkForUpdates(nil) }
            }
        }
    }
}
