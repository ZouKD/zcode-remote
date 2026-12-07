import SwiftUI
import WebKit
import AppKit

/// 实例的远程页。mac 恒以桌面形态加载（CONTRACT ⑤）：无条件桌面 UA，不读 desktopMode。
struct WebScreen: View {
    let instanceID: UUID

    @ObservedObject private var store = InstanceStore.shared
    @EnvironmentObject private var router: Router
    @Environment(\.dismiss) private var dismiss
    @State private var editing = false
    @State private var confirmingDelete = false
    @State private var showingAdd = false

    private var instance: Instance? { store.instance(instanceID) }

    var body: some View {
        Group {
            if let instance {
                WebViewContainer(instance: instance, confirmingDelete: $confirmingDelete, showingAdd: $showingAdd)
                    // 原生返回箭头会压在红绿灯上（箭头 x=4..40，红绿灯 x=9..69），藏掉：回列表走菜单栏 ⌘[
                    .navigationBarBackButtonHidden(true)
            } else {
                // 实例已被删除
                Color.clear.onAppear { dismiss() }
            }
        }
        .sheet(isPresented: $editing) {
            if let instance {
                InstanceEditView(existing: instance)
            }
        }
        .confirmationDialog("删除实例", isPresented: $confirmingDelete, titleVisibility: .visible) {
            Button("删除「\(instance?.name ?? "")」", role: .destructive) {
                store.remove(instanceID)
                dismiss()
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("仅删除本机入口，不影响电脑端。")
        }
        .sheet(isPresented: $showingAdd) {
            AddInstanceSheet { instanceID in
                // 契约 §①：先显式关 sheet 再路由。iOS 靠「栈替换连带关 sheet」的连带效果，
                // mac NavigationStack 上未验证，必须显式关闭。
                showingAdd = false
                router.replaceTop(with: instanceID)
            }
        }
    }
}

/// 承载 WebView（刷新/添加新实例/删除等动作改由系统菜单栏承载）。mac 无下拉刷新（UIRefreshControl 无对应物）。
private struct WebViewContainer: View {
    let instance: Instance
    @Binding var confirmingDelete: Bool
    @Binding var showingAdd: Bool
    @ObservedObject private var store = InstanceStore.shared
    @EnvironmentObject private var router: Router
    @Environment(\.dismiss) private var dismiss

    @State private var progress: Double = 0
    @State private var loading = false
    @State private var errorText: String?
    @State private var reloadToken = 0
    @State private var window: NSWindow?
    @State private var pageColor: NSColor?

    var body: some View {
        VStack(spacing: 0) {
            if loading {
                ProgressView(value: progress)
                    .progressViewStyle(.linear)
                    .tint(.indigo)
            }
            ZStack(alignment: .top) {
                WebView(instance: instance,
                        reloadToken: reloadToken,
                        onProgress: { p in
                            progress = p
                            loading = p < 1.0
                        },
                        onError: { message in
                            errorText = message
                            loading = false
                        },
                        onPageColor: { color in
                            pageColor = color
                            WindowChrome.setTitlebarColor(color)
                        })
                if let errorText {
                    errorView(errorText)
                }
                // 透明标题栏下系统不画分隔线，这里补一条：标题栏与网页同为页面色时，
                // 没有它两者会连成一片、看不出边界
                if let pageColor {
                    Rectangle()
                        .fill(Color(nsColor: WindowChrome.separatorColor(for: pageColor)))
                        .frame(height: 1)
                }
            }
        }
        .background(WindowChromeView(window: $window))
        .onAppear {
            store.markOpened(instance.id)
            // 用户正在看这台电脑：标记可见并消化已有的红点与提醒（mac 无屏幕常亮开关，keepScreenOn 忽略）
            TaskDone.pageVisible = true
            TaskDone.visibleInstanceID = instance.id
            TaskDone.clear(for: instance.id)
            // 页面动作改由系统菜单栏的「实例」「页面」菜单承载（mac 实例页没有原生顶栏）
            InstanceActionsStore.current = actions
        }
        .onDisappear {
            TaskDone.pageVisible = false
            TaskDone.visibleInstanceID = nil
            // 换实例时新页的 onAppear 可能先来：只清掉还属于自己的那一份
            if InstanceActionsStore.current?.instanceID == instance.id {
                InstanceActionsStore.current = nil
            }
        }
    }

    /// 菜单栏「实例」「页面」菜单的动作
    private var actions: InstanceActions {
        InstanceActions(
            instanceID: instance.id,
            addInstance: { showingAdd = true },
            refresh: { reloadToken += 1; errorText = nil },
            copyLink: { copyLink() },
            openInSafari: { openInSafari() },
            remove: { confirmingDelete = true },
            backToList: { dismiss() }
        )
    }

    private func copyLink() {
        // NSPasteboard 是增量模型，不 clearContents 会追加历史（CONTRACT ③）
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(instance.url, forType: .string)
    }

    private func openInSafari() {
        if let url = URL(string: instance.url) {
            NSWorkspace.shared.open(url)
        }
    }

    @ViewBuilder
    private func errorView(_ message: String) -> some View {
        VStack(spacing: 12) {
            Image(systemName: "exclamationmark.circle")
                .font(.system(size: 44))
                .foregroundStyle(.secondary)
            Text("无法打开页面").font(.headline)
            Text(message)
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 32)
            Button("重试") {
                errorText = nil
                reloadToken += 1
            }
            .buttonStyle(.borderedProminent)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Color(nsColor: .controlBackgroundColor))
    }
}

// MARK: - WKWebView 封装

private struct WebView: NSViewRepresentable {
    let instance: Instance
    let reloadToken: Int
    let onProgress: (Double) -> Void
    let onError: (String) -> Void
    let onPageColor: (NSColor) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(parent: self)
    }

    func makeNSView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        // 每实例独立存储区：不同电脑可各登各的智谱账号，互不顶会话
        config.websiteDataStore = WKWebsiteDataStore(forIdentifier: instance.id)
        // 任务结束检测：页面脚本执行前注入，通过 message handler 回传 native。
        // 脚本含下拉刷新探测段，mac 无消费者但保持与 iOS/Android 副本逐字节一致（CONTRACT ①）。
        config.userContentController.addUserScript(
            WKUserScript(source: TaskDetector.source, injectionTime: .atDocumentStart, forMainFrameOnly: true)
        )
        config.userContentController.add(context.coordinator, name: TaskDetector.messageHandlerName)
        config.userContentController.add(context.coordinator, name: TaskDetector.pullGateHandlerName)
        // 协议帧采样（调试用，仅 -ZCODE_FRAME_SAMPLE 启动参数开启）：必须在 TaskDetector 之后注入，
        // 它要叠加包装 WebSocket 才能看到页面收到的 relay 消息
        if FrameSampler.isEnabled {
            config.userContentController.addUserScript(
                WKUserScript(source: FrameSampler.source, injectionTime: .atDocumentStart, forMainFrameOnly: true)
            )
            config.userContentController.add(context.coordinator, name: FrameSampler.handlerName)
        }
        // 注入检测端到端验证器（调试用，仅 -ZCODE_TASK_TEST 开启）：依赖 TaskDetector 暴露的 __zcTaskProto
        if TaskTestHarness.isEnabled {
            config.userContentController.addUserScript(
                WKUserScript(source: TaskTestHarness.source, injectionTime: .atDocumentStart, forMainFrameOnly: true)
            )
            config.userContentController.add(context.coordinator, name: TaskTestHarness.handlerName)
        }
        // 只读探针：取网页顶栏底色，用来把标题栏染成同色（不改动页面任何样式）
        config.userContentController.addUserScript(
            WKUserScript(source: PageBackgroundProbe.source, injectionTime: .atDocumentEnd, forMainFrameOnly: true)
        )
        config.userContentController.add(context.coordinator, name: PageBackgroundProbe.handlerName)
        let view = WKWebView(frame: .zero, configuration: config)
        // mac 恒桌面形态（CONTRACT ⑤）：无条件桌面 UA，不读 instance.desktopMode，
        // 也不设置 iOS-only 的 preferredContentMode
        view.customUserAgent = Urls.desktopUserAgent
        view.allowsBackForwardNavigationGestures = true
        view.navigationDelegate = context.coordinator
        view.uiDelegate = context.coordinator
        context.coordinator.progressObservation = view.observe(\.estimatedProgress, options: [.new]) { obj, _ in
            let p = obj.estimatedProgress
            DispatchQueue.main.async { self.onProgress(p) }
        }
        if let url = URL(string: instance.url) {
            view.load(URLRequest(url: url))
        }
        return view
    }

    func updateNSView(_ nsView: WKWebView, context: Context) {
        context.coordinator.parent = self
        // reloadToken 变化 → 重新加载
        if context.coordinator.lastReloadToken != reloadToken {
            context.coordinator.lastReloadToken = reloadToken
            nsView.reload()
        }
    }

    static func dismantleNSView(_ nsView: WKWebView, coordinator: Coordinator) {
        // 打断 message handler 对 coordinator 的强引用
        nsView.configuration.userContentController.removeAllScriptMessageHandlers()
    }

    @MainActor
    final class Coordinator: NSObject, WKNavigationDelegate, WKUIDelegate, WKScriptMessageHandler {
        var parent: WebView
        var progressObservation: NSKeyValueObservation?
        var lastReloadToken = 0

        init(parent: WebView) {
            self.parent = parent
        }

        /// 检测脚本上报
        func userContentController(_ userContentController: WKUserContentController,
                                   didReceive message: WKScriptMessage) {
            switch message.name {
            case TaskDetector.messageHandlerName:
                // payload: {outcome:"completed"|"failed"|"interrupted"|"needsPermission"|"needsInput", title?:"会话标题"}
                // 为协议判定结果；旧版流量通道为 {"watchedMs":N} / {"interrupted":true}
                var interrupted = false
                var outcome: String?
                var sessionTitle: String?
                if let data = (message.body as? String)?.data(using: .utf8),
                   let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
                    interrupted = obj["interrupted"] as? Bool ?? false
                    if let o = obj["outcome"] as? String, !o.isEmpty { outcome = o }
                    if let t = obj["title"] as? String, !t.isEmpty { sessionTitle = t }
                }
                TaskDone.handleFinished(instanceID: parent.instance.id, interrupted: interrupted, outcome: outcome, sessionTitle: sessionTitle)
            case TaskDetector.pullGateHandlerName:
                // 下拉刷新探测上报：mac 无 refreshControl 可摘，收到即丢弃。
                // handler 本身保留——脚本探测段按契约逐字节不动，桥协议保持完整。
                break
            case FrameSampler.handlerName:
                if let batch = message.body as? String {
                    FrameSampler.append(batch)
                }
            case TaskTestHarness.handlerName:
                if let line = message.body as? String {
                    TaskTestHarness.append(file: "task-test.jsonl", line: line)
                }
            case PageBackgroundProbe.handlerName:
                // 网页顶栏底色上报：把标题栏染成同色，红绿灯那条带与页面连成一片
                if let payload = message.body as? [String: Any],
                   let r = payload["r"] as? Double,
                   let g = payload["g"] as? Double,
                   let b = payload["b"] as? Double {
                    let alpha = payload["a"] as? Double ?? 1
                    parent.onPageColor(NSColor(srgbRed: r / 255, green: g / 255, blue: b / 255, alpha: alpha))
                }
            default:
                break
            }
        }

        /// 网页 input[type=file]：macOS 的 WKWebView 默认禁用文件上传，必须在这里弹出系统选择面板
        func webView(_ webView: WKWebView,
                     runOpenPanelWith parameters: WKOpenPanelParameters,
                     initiatedByFrame frame: WKFrameInfo,
                     completionHandler: @escaping ([URL]?) -> Void) {
            let panel = NSOpenPanel()
            panel.allowsMultipleSelection = parameters.allowsMultipleSelection
            panel.canChooseDirectories = parameters.allowsDirectories
            panel.canChooseFiles = true
            guard let window = webView.window else {
                completionHandler(nil)
                return
            }
            panel.beginSheetModal(for: window) { response in
                completionHandler(response == .OK ? panel.urls : nil)
            }
        }

        func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                     decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
            guard let url = navigationAction.request.url else {
                decisionHandler(.cancel)
                return
            }
            switch url.scheme?.lowercased() {
            case "https":
                decisionHandler(.allow)
            case "http":
                parent.onError("明文 http 链接已被阻止（安全策略）。")
                decisionHandler(.cancel)
            case "mailto", "tel", "sms", "geo", "intent":
                NSWorkspace.shared.open(url)
                decisionHandler(.cancel)
            default:
                decisionHandler(.cancel)
            }
        }

        func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation?,
                     withError error: Error) {
            parent.onError(Self.friendly(error))
        }

        func webView(_ webView: WKWebView, didFail navigation: WKNavigation?, withError error: Error) {
            parent.onError(Self.friendly(error))
        }

        private static func friendly(_ error: Error) -> String {
            let ns = error as NSError
            if ns.domain == NSURLErrorDomain {
                switch ns.code {
                case NSURLErrorNotConnectedToInternet:
                    return "网络连接失败。请检查手机网络，并确认电脑端 ZCode 正在运行、远程访问已开启。"
                case NSURLErrorTimedOut:
                    return "连接超时。请确认电脑端 ZCode 正在运行。"
                default:
                    break
                }
            }
            return "加载失败：\(ns.localizedDescription)"
        }
    }
}

// MARK: - 窗口形态

/// 实例页把窗口改成「无标题栏」形态：网页铺满整窗，红绿灯悬浮在内容之上（照 ZCode 桌面端做法）
private struct WindowChromeView: NSViewRepresentable {
    @Binding var window: NSWindow?

    func makeNSView(context: Context) -> NSView {
        let view = NSView(frame: .zero)
        // 视图入窗后才有 window，异步一拍再设置
        DispatchQueue.main.async {
            window = view.window
            WindowChrome.register(view.window)
            WindowChrome.hide()
        }
        return view
    }

    func updateNSView(_ nsView: NSView, context: Context) {
        if window == nil {
            window = nsView.window
        }
        WindowChrome.register(nsView.window)
    }
}
