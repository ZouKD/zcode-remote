import AppKit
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
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate
    @Environment(\.scenePhase) private var scenePhase

    init() {
        // 关掉系统窗口标签页：本应用单窗口，开着会让系统在菜单栏塞入无用的标签页命令
        NSWindow.allowsAutomaticWindowTabbing = false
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
        // 系统默认的文件/编辑/显示/窗口/帮助菜单对本应用无实际作用，整体移除后只留按功能分组的菜单
        .commandsRemoved()
        .commands {
            // 关于/隐藏/退出是应用菜单的必要项，默认项随整体移除后需补回
            CommandGroup(replacing: .appInfo) {
                Button("关于 ZCode Remote") { NSApp.orderFrontStandardAboutPanel(nil) }
                Button("检查更新…") { updaterController.checkForUpdates(nil) }
            }
            CommandGroup(replacing: .appVisibility) {
                Button("隐藏 ZCode Remote") { NSApp.hide(nil) }
                    .keyboardShortcut("h", modifiers: .command)
                Button("隐藏其他") { NSApp.hideOtherApplications(nil) }
                    .keyboardShortcut("h", modifiers: [.command, .option])
                Button("显示全部") { NSApp.unhideAllApplications(nil) }
            }
            CommandGroup(replacing: .appTermination) {
                Button("退出 ZCode Remote") { NSApp.terminate(nil) }
                    .keyboardShortcut("q", modifiers: .command)
            }
            InstanceCommands()
            PageCommands()
            EditCommands()
            WindowCommands()
        }
    }
}

/// 菜单栏收尾：系统会在自定义菜单之外补一个只含全屏命令的「显示」菜单，窗口重建时还会重新补上
final class AppDelegate: NSObject, NSApplicationDelegate {
    private var menuObserver: NSObjectProtocol?

    func applicationDidFinishLaunching(_ notification: Notification) {
        DispatchQueue.main.async { [weak self] in self?.removeSystemViewMenu() }
        // 关闭/重开窗口后 SwiftUI 会重建主菜单并再次补入该菜单，每次菜单加项后复查
        menuObserver = NotificationCenter.default.addObserver(
            forName: NSMenu.didAddItemNotification, object: nil, queue: .main
        ) { [weak self] _ in
            self?.removeSystemViewMenu()
        }
    }

    private func removeSystemViewMenu() {
        guard let mainMenu = NSApp.mainMenu,
              let index = mainMenu.items.firstIndex(where: { ["显示", "View"].contains($0.title) })
        else { return }
        mainMenu.removeItem(at: index)
    }
}

/// 系统菜单栏「实例」菜单：实例自身的增删与列表导航
/// 菜单项一律可用：动作在点击时读当前实例页，没开实例页时点了不做事
private struct InstanceCommands: Commands {
    private var actions: InstanceActions? { InstanceActionsStore.current }

    var body: some Commands {
        CommandMenu("实例") {
            Button("添加新实例") { actions?.addInstance() }
                .keyboardShortcut("n", modifiers: [.command, .shift])
            Button("删除实例…") { actions?.remove() }
            Divider()
            Button("返回实例列表") { actions?.backToList() }
                .keyboardShortcut("[", modifiers: .command)
        }
    }
}

/// 系统菜单栏「页面」菜单：当前实例网页的动作（mac 无下拉刷新，刷新从这里进）
private struct PageCommands: Commands {
    private var actions: InstanceActions? { InstanceActionsStore.current }

    var body: some Commands {
        CommandMenu("页面") {
            Button("刷新") { actions?.refresh() }
                .keyboardShortcut("r", modifiers: .command)
            Divider()
            Button("复制链接") { actions?.copyLink() }
                .keyboardShortcut("c", modifiers: [.command, .shift])
            Button("在 Safari 中打开") { actions?.openInSafari() }
                .keyboardShortcut("o", modifiers: [.command, .shift])
        }
    }
}

/// AppKit 标准撤销/重做动作：Swift 没给这两个 responder 动作公开声明，借协议引用它们的 selector
@objc private protocol TextUndoActions {
    func undo(_ sender: Any?)
    func redo(_ sender: Any?)
}

/// 系统菜单栏「窗口」菜单：关闭/最小化/全屏的快捷键原由默认文件、窗口、显示菜单承载，整体移除后补在这里
private struct WindowCommands: Commands {
    /// 动作目标：应用只有一个主窗口
    private var window: NSWindow? {
        NSApp.keyWindow ?? NSApp.windows.first { $0.isVisible && $0.canBecomeMain }
    }

    var body: some Commands {
        CommandMenu("窗口") {
            Button("关闭窗口") { window?.performClose(nil) }
                .keyboardShortcut("w", modifiers: .command)
            Button("最小化") { window?.performMiniaturize(nil) }
                .keyboardShortcut("m", modifiers: .command)
            Divider()
            Button("进入全屏幕") { window?.toggleFullScreen(nil) }
                .keyboardShortcut("f", modifiers: [.command, .control])
        }
    }
}

/// 系统菜单栏「编辑」菜单：默认 Edit 菜单随其余默认菜单一起移除，文本编辑快捷键要自己补回
private struct EditCommands: Commands {
    var body: some Commands {
        CommandMenu("编辑") {
            Button("撤销") { NSApp.sendAction(#selector(TextUndoActions.undo(_:)), to: nil, from: nil) }
                .keyboardShortcut("z", modifiers: .command)
            Button("重做") { NSApp.sendAction(#selector(TextUndoActions.redo(_:)), to: nil, from: nil) }
                .keyboardShortcut("z", modifiers: [.command, .shift])
            Divider()
            Button("剪切") { NSApp.sendAction(#selector(NSText.cut(_:)), to: nil, from: nil) }
                .keyboardShortcut("x", modifiers: .command)
            Button("拷贝") { NSApp.sendAction(#selector(NSText.copy(_:)), to: nil, from: nil) }
                .keyboardShortcut("c", modifiers: .command)
            Button("粘贴") { NSApp.sendAction(#selector(NSText.paste(_:)), to: nil, from: nil) }
                .keyboardShortcut("v", modifiers: .command)
            Button("全选") { NSApp.sendAction(#selector(NSText.selectAll(_:)), to: nil, from: nil) }
                .keyboardShortcut("a", modifiers: .command)
        }
    }
}
