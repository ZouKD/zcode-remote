# T20 安卓原生后台通知观察（decision + task）

## Question

官方 Web 远控页在 `hidden`/`pagehide` 时会调用 `transport.suspend()` 停止心跳，relay 随后进入
`waiting_terminal` 并断开手机连接，App 切后台后页面收不到事件；`DetectorJs` 注入检测同样依赖
WebView 存活和页面收包，后台通知尤其是等待授权/等待回答/计划确认几个状态不可靠。Zcode 官方
安卓壳在 2026-12-19 至 2026-12-21 用「方案 E」解决了该问题，需要把该方案移植到本应用。

## Resolution（2026-12-21，精简版）

- 移植 `dev.zcode.remote.terminal` 原生协议栈（relay V2、app payload、rpc-frame、VQL/ChannelClient、
  V4 握手、`RemoteControlSessionClient`、`SessionsIndexObserver`）与 `NotificationClassifier`；
- 采用 `TerminalOwnershipCoordinator` 做单一 terminal owner 前后台交接：切后台先确认页面
  WebSocket 全部关闭再由 `NativeTerminalService`（`specialUse` 前台服务）接管；回前台先停原生
  再重载当前远控链接以重建 bridge；不满足就绪条件时回滚保持页面所有权；
- 五类状态：等待授权、等待回答、计划确认（ExitPlanMode）、任务完成、任务失败；排除
  `autoResolution`、`workspaceHookReview`、`completedInterrupted`、ZBot 派发、子任务、初始/恢复
  快照；按 interactionId/终态键去重、resolved 清理；只观察当前活跃工作区（路径 S）；
- 登录态由 document-start 脚本从 WebView `oauth:browser_session` 同步到原生 Keystore 加密存储；
- 通知复用现有 `Notifier`（按实例 id 覆盖、点亮红点、点击打开对应实例的 `WebActivity`）；
  不做工作区/会话精准定位与 `mobile-view-state-update` 回传，不移植 `NotificationClickResolver`；
- 依赖新增 okhttp 4.12.0 与 kotlinx-coroutines-android 1.10.2（纯 JAR），`compileSdk` 升 35 以
  使用 `Service.onTimeout`；不使用 androidx.core（避开 T8 资源管线问题）。

## 验证

- JVM 单测：17 个测试类 234 项全部通过（协议向量、编解码、状态机、分类器、协调器、服务重启预算）；
- `./gradlew :app:assembleDebug` 构建成功；
- API 34 模拟器 smoke：注入脚本与协调函数存在、`__ZcodeNative.syncTerminalSession` 把登录态
  加密写入原生存储（移除登录态后清空）；模拟就绪后切后台会启动原生观察（假 JWT 在 token 请求
  失败后服务自动停止、无崩溃），回前台触发页面 `reload` 并重新预启动前台服务；
- 未验证：真实登录态下的 relay 配对、五类状态真机通知、通知点击定位、OEM 后台存活（需真机 +
  可用远控桌面，模拟器无登录态）。
