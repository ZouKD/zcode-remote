import AppKit

/// 窗口形态：实例页保留标准标题栏，红绿灯那一栏始终独占，网页内容从它下方开始——
/// 两者永不重叠。标题栏只隐藏文字，底色与分隔线都交给系统：深色外观下自动跟随，
/// 也不依赖网页取色，避免页面重排或系统切换外观后色带与内容脱节。
///
/// 形态由导航栈是否停在实例页决定，不由页面生命周期决定：换实例时栈顶原地替换，
/// 按页面 onDisappear 还原会把新页刚隐藏的标题栏又放回来。
@MainActor
enum WindowChrome {
    private static weak var window: NSWindow?

    static func register(_ window: NSWindow?) {
        self.window = window
    }

    /// 实例页：标题栏保留（红绿灯独占一条，网页内容在其下方），只隐藏标题文字
    static func hide() {
        guard let window else { return }
        window.titleVisibility = .hidden
        window.titlebarAppearsTransparent = false
        window.titlebarSeparatorStyle = .automatic
    }

    /// 列表页：还原常规标题栏
    static func show() {
        guard let window else { return }
        window.titlebarAppearsTransparent = false
        window.titleVisibility = .visible
        window.titlebarSeparatorStyle = .automatic
        window.backgroundColor = .windowBackgroundColor
    }
}
