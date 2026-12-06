# T15 macOS 实例页移除顶部导航栏

## Question

mac 实例页顶部那条原生导航栏（实例名 + 域名 + ⋯ 工具条）占地方又没什么用，
能不能像 ZCode 桌面端那样让网页铺满整窗？删掉后原本挂在工具条上的动作去哪？

## 背景

- mac 实例页顶部是 **SwiftUI 窗口标题栏 + 工具条**（`mac/Sources/Web/WebScreen.swift`
  的 `.navigationTitle` / `.navigationSubtitle` / `.toolbar`），不是网页里的元素：
  网页是电脑端 ZCode 经 `zcode.z.ai` 中继下发的 React SPA，页面自带一条会话栏，
  原生顶栏与它信息重复。
- 安卓版 v1.10.0（`80fd11b`）已删掉自绘顶栏、网页铺满状态栏以下，本次把同一取舍落到 mac。
- ZCode 桌面端（Electron）的做法：`titleBarStyle:"hidden"` + `trafficLightPosition:{x:10,y:10}`
  + `title:""` —— 没有标题栏带，红绿灯悬浮在页面上，页面顶栏是页内元素。

## 决策

1. **实例页不设原生顶栏**：窗口 `titlebarAppearsTransparent` + `titleVisibility = .hidden`
   + `.fullSizeContentView`，网页铺满整窗；离开实例页回列表时还原标题栏与工具条。
2. **红绿灯悬浮，网页左侧留 72pt**：标题栏隐藏后红绿灯落在 x=9..69，网页整体右移 72pt
   避让，网页自带的「← →」不被压住；留白区兼作窗口拖动区（`isMovableByWindowBackground`）。
   另需 `.ignoresSafeArea(.container, edges: .top)`——NavigationStack 给目的地视图预留了
   32pt 的标题栏高度上边距，隐藏标题栏后那条空白仍在，网页顶不到窗口上沿。
3. **动作迁到系统菜单栏「实例」**：添加新实例 ⌘⇧N / 刷新 ⌘R / 复制链接 ⌘⇧C /
   在 Safari 中打开 ⌘⇧O / 删除实例… / 返回实例列表 ⌘[。动作由 Web 模块的
   `InstanceActionsStore` 提供（实例页 onAppear 写入、onDisappear 清空），
   UI 模块的命令菜单消费。
4. **原生返回箭头隐藏**：SwiftUI 的返回按钮落在 x=4..40，正压红绿灯（19..79 区间），
   用 `.navigationBarBackButtonHidden(true)` 藏掉，回列表走 ⌘[ 或菜单。
5. **窗口形态由导航栈驱动**：UI 模块监听 `router.path`，栈空调 `WindowChrome.show()`、
   非空调 `WindowChrome.hide()`。**不**按实例页 onDisappear 还原——换实例是原地替换栈顶，
   按页面生命周期还原会把新页刚隐藏的标题栏又放回来。
6. iOS 版不动（用户只要求 mac）；不动远程页 DOM（页面不属本仓库，注入脚本要求三端逐字节一致）。

## 状态（2026-12-06）

- 构建通过：`bash mac/build-mac.sh`（swiftc 单目标，17 个源文件）。
- 实测（本机锁屏，用 AX + 剪贴板 + 临时 NSLog 验证）：
  - 菜单栏「实例」六项齐全；点「复制链接」后剪贴板拿到实例链接 ✔；
  - 点「返回实例列表」后再次点「复制链接」无动作（动作随页面卸载清空）✔；
  - 窗口形态实测：`hide` 后 `fullSize=1`、`titleVisibility=hidden`、`titlebarAppearsTransparent=1`、
    内容区 frame 与窗口 frame 同尺寸（网页铺满整窗）；`show` 后三者复原 ✔；
  - 红绿灯实测 x=9..69（隐藏标题栏后自动靠到 {x:10,y:10}，与桌面端一致）✔；
  - 工具条实测：实例页 `toolbar=nil`（原生返回按钮已隐藏，不压红绿灯）；
    回列表页工具条恢复为 2 项（额度 + ＋）✔；
  - 导航栈驱动生效：返回列表触发 `show`，换实例时栈非空不触发 `show`（代码路径已改，未实测）。
- **解锁后像素级核对**（computer-use 截图 + PIL 取色）：
  - 截图确认标题栏与工具条均无，网页从窗口最上沿开始，红绿灯浮在页面左上角；
  - 逐行取色发现顶部 32pt 是纯白（窗口空白）而非网页内容 → 定位为 NavigationStack
    的目的地安全区，加 `.ignoresSafeArea(.container, edges: .top)` 后，
    WebView 尺寸由 `(72, 0, 981, 838)` 变为 `(72, 0, 981, 870)`（与内容视图同高），
    顶部 32pt 由纯白变成 RGB(69,69,69)（网页自己的顶部条）；
  - 左侧 72pt 留白全高为白，红绿灯像素落在 x=12..68 / y=9..21，未压住网页内容。
