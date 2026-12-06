# T17 mac 系统菜单栏按功能重排（decision + task）

## Question

mac 版菜单栏里 File/Edit/View/Window/Help 是系统默认菜单，对本应用没有实际作用；
「实例」菜单把实例管理与当前网页的动作混在一起；系统菜单项是英文。

## 背景

菜单由 SwiftUI `.commands` 生成，WindowGroup 会自动附带一整套默认命令。应用实际只用到
原「实例」菜单里的 6 个动作（添加/删除/返回列表/刷新/复制链接/在 Safari 中打开）。

## Resolution（2026-12-06）

- 用 `.commandsRemoved()` 移除默认命令，菜单栏只留中文「实例」「页面」「编辑」「窗口」。
  - 「实例」：添加新实例 ⇧⌘N、删除实例…、返回实例列表 ⌘[。
  - 「页面」：刷新 ⌘R、复制链接 ⇧⌘C、在 Safari 中打开 ⇧⌘O。
  - 「编辑」：撤销/重做/剪切/拷贝/粘贴/全选。默认 Edit 菜单移除后文本快捷键失效，
    用 responder 动作（`NSApp.sendAction`）补回。
  - 「窗口」：关闭窗口 ⌘W、最小化 ⌘M、进入全屏幕 ⌃⌘F。原由 File/Window/View 承载，
    改为对目标窗口实例调用 `performClose`/`performMiniaturize`/`toggleFullScreen`
    （SwiftUI 窗口上走 responder 链的 `sendAction` 不生效）。
- 应用菜单补回关于/隐藏/退出；`mac/Info.plist` 声明 `CFBundleDevelopmentRegion=zh_CN`，
  系统提供的菜单项随之显示中文。
- 关闭系统窗口标签页（`NSWindow.allowsAutomaticWindowTabbing = false`），否则系统会把
  标签页命令塞进「显示」菜单；系统仍会自动补一个只含全屏项的「显示」菜单，由 AppDelegate
  在菜单加项时监听移除——关闭/重开窗口后 SwiftUI 会重建主菜单，一次性清理不够。

## 验证（本机，macOS 27.2）

- AX 读取菜单栏：只有 Apple / ZCode Remote / 实例 / 页面 / 编辑 / 窗口；关闭窗口再重开后
  无「显示」菜单回归。
- 菜单动作：复制链接写入剪贴板；输入框内 ⌘V/⌘A/⌘C 生效；⌘[ 返回实例列表；⌘Q 退出。
- 窗口快捷键：⌘M 最小化后可恢复；⌘W 关闭后可从 Dock/启动器重开；⌃⌘F 进入（窗口铺满
  1920×1080）与退出全屏均正常。

## 已知边界

- 未恢复默认菜单里的 New Window / Close All / 标签页等命令，本应用是单窗口形态。
- 移除默认菜单后 ⌘W/⌘M/⌃⌘F 由自定义「窗口」菜单承载；若以后新增窗口级命令，加在该菜单。
