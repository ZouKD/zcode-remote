# T16 切回应用不重新加载网页（decision + task）

## Question

安卓版：应用不在前台时切回应用，网页会重新加载（显示「正在连接…」），打开着的页面状态丢失。

## 根因

`MainActivity` 声明 `launchMode="singleTask"`。启动器再次点图标发的是
`ACTION_MAIN + CATEGORY_LAUNCHER` 意图，命中 singleTask 根 → 系统按 singleTask 的
「清掉栈顶」语义销毁 `MainActivity` 之上的 `WebActivity`，再把意图送到
`MainActivity.onNewIntent`。于是：

1. `WebActivity` 被销毁重建 → `onCreate` 里 `web.loadUrl(url)` → 网页重新加载（用户看到的「正在连接…」）
2. `MainActivity.onNewIntent` 的热恢复分支按 `LastPage` 标记重开实例 → 再建一个
   `WebActivity`，又加载一次

页面与滚动位置全部丢失。T12 里记的「部分 ROM 启动器以启动 Intent 直达 singleTask 根」
就是这条路径；原生 Pixel 启动器同样如此（`am start -a MAIN -c LAUNCHER` 可复现）。

从最近任务（recents）切回不产生新意图，页面本来就保得住——所以现象只在「点图标回来」时出现。

## Resolution（2026-12-06，API 34 模拟器实测）

- `MainActivity` 改 `launchMode="singleTop"`：不再有 singleTask 的清栈语义，
  `WebActivity` 及其 WebView 得以保留，页面不重建、不重载。
- singleTop 在「列表页不在栈顶」时会新建一个列表页实例（网页页在栈顶时点图标就是这个情况）。
  该实例是多余的：`MainActivity.onCreate` 用进程内登记的存活实例（`LiveActivities`：弱引用 +
  taskId 比对）认出同一任务里已有的列表页实例后，把自己标记 `redundant`——透明窗口 +
  `finish()` 直接退出，把底下没被销毁的网页页原样露出来；深链接/分享（action 非 MAIN）
  则把意图转交已有实例处理。
- `redundant` 实例不参与 `onResume`/`onPause` 的状态记录，否则会把 `LastPage` 误写成
  「列表」，破坏 ROM 清栈场景下热恢复的兜底。
- T12 的 `LastPage` 机制与冷启动直达全部保留，作为「ROM 真的清了栈」时的兜底。

## 验证（API 34 模拟器，无头）

判据要能区分「页面保住了」与「页面重载了」：断网后切回应用——重载必然触发主框架加载失败，
本应用会显示网络错误页；保住则仍是原页面。

- 修复前：断网 + 点图标回来 → 变成「无法打开页面 / 网络连接失败」（即重载了）
- 修复后：断网 + 点图标回来 → 仍是远程页原内容，ActivityRecord 不变
- 其余回归：列表页点图标不新建实例（意图直送栈顶实例）；深链接/分享仍弹「添加实例」编辑页，
  取消后回到保留的页面；force-stop 冷启动仍直达上次实例；返回栈仍是 列表 → 页面

## 已知边界

- 进程被系统回收后再打开，页面仍要重新加载（WebView 状态已随进程丢失）。
- 少数 ROM 启动器发 `CLEAR_TOP` 意图时仍会清栈，此时退回 T12 的热恢复（页面重开一次）。
- iOS（SwiftUI NavigationStack 内存态）与 macOS（原生窗口）无此问题，本次不动。
