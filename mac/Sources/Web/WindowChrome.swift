import AppKit

/// 窗口形态：实例页无标题栏（网页铺满整窗），列表页有标题栏。
/// 形态由导航栈是否停在实例页决定，不由页面生命周期决定——换实例时栈顶原地替换，
/// 按页面 onDisappear 还原会把新页刚隐藏的标题栏又放回来。
@MainActor
enum WindowChrome {
    private static weak var window: NSWindow?

    static func register(_ window: NSWindow?) {
        self.window = window
    }

    /// 隐藏标题栏：内容铺满整窗，红绿灯悬浮在页面之上
    static func hide() {
        guard let window else { return }
        window.titlebarAppearsTransparent = true
        window.titleVisibility = .hidden
        window.titlebarSeparatorStyle = .none
        if !window.styleMask.contains(.fullSizeContentView) {
            window.styleMask.insert(.fullSizeContentView)
        }
        // 标题栏没了，窗口要有个能拖的地方：网页左侧留白区
        window.isMovableByWindowBackground = true
    }

    /// 还原标题栏
    static func show() {
        guard let window else { return }
        if window.styleMask.contains(.fullSizeContentView) {
            window.styleMask.remove(.fullSizeContentView)
        }
        window.titlebarAppearsTransparent = false
        window.titleVisibility = .visible
        window.titlebarSeparatorStyle = .automatic
        window.isMovableByWindowBackground = false
    }
}
