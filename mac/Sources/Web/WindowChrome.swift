import AppKit

/// 窗口形态：实例页保留标准标题栏，红绿灯那一栏始终独占，网页内容从它下方开始——
/// 两者永不重叠。标题栏文字隐藏、底色取网页顶栏颜色，并自绘一条分隔线：
/// 远程页的深浅色由页面自身主题决定（与系统外观无关），只有跟着页面走才能保证
/// 那一栏与内容协调。
///
/// 形态由导航栈是否停在实例页决定，不由页面生命周期决定：换实例时栈顶原地替换，
/// 按页面 onDisappear 还原会把新页刚隐藏的标题栏又放回来。
@MainActor
enum WindowChrome {
    private static weak var window: NSWindow?

    static func register(_ window: NSWindow?) {
        self.window = window
    }

    /// 实例页：标题栏保留（红绿灯独占一条，网页内容在其下方），文字隐藏、底色跟网页
    static func hide() {
        guard let window else { return }
        window.titlebarAppearsTransparent = true
        window.titleVisibility = .hidden
        // 分隔线由内容顶部自绘：透明标题栏下系统不画线
        window.titlebarSeparatorStyle = .none
    }

    /// 列表页：还原常规标题栏
    static func show() {
        guard let window else { return }
        window.titlebarAppearsTransparent = false
        window.titleVisibility = .visible
        window.titlebarSeparatorStyle = .automatic
        window.backgroundColor = .windowBackgroundColor
    }

    /// 标题栏底色跟随网页顶栏，避免出现一条异色带
    static func setTitlebarColor(_ color: NSColor) {
        window?.backgroundColor = color
    }

    /// 分隔线颜色：按页面深浅叠加对比色，浅色页面压深、深色页面压浅
    static func separatorColor(for pageColor: NSColor) -> NSColor {
        guard let c = pageColor.usingColorSpace(.sRGB) else { return .separatorColor }
        let luminance = 0.2126 * c.redComponent + 0.7152 * c.greenComponent + 0.0722 * c.blueComponent
        return (luminance < 0.5 ? NSColor.white : NSColor.black).withAlphaComponent(0.14)
    }
}
