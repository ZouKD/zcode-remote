# ZCode Remote — Android / iOS / macOS 客户端

一个可直接安装的客户端：内嵌 WebView 打开电脑端 ZCode 的「远程访问」页面，
并支持管理多个实例 —— 家里电脑、公司电脑各一个，一键切换。

- **Android**：见下文「安装」「从源码构建」，APK 在 Release 页直接下载，装好后可在应用内更新；
- **iOS / iPadOS**：见文末「iOS 版」，应用内扫码 + 多实例，iPad 以桌面形态（PC 形式）加载；
- **macOS**：见文末「macOS 版」，在公司 Mac 上遥控家里电脑的 ZCode——纯 swiftc 构建，
  无需 Xcode，无需开发者账号，可在应用内更新。

**工作原理**：ZCode 桌面端（v3.14+）内置「远程访问」，会生成一个经 `zcode.z.ai` 云中继的
扫码网址（`https://zcode.z.ai/remote/v4?sid=…&hash=…&mid=…&name=…`）。手机打开该网址
即可在浏览器里操控那台电脑上的 ZCode。本客户端把这个「网址」变成一个可管理的**实例**：
安全存储、一键打开、随时切换，并补充了深链接接入、屏幕常亮、中文错误页等体验。

```
手机 App（WebView 壳） ──HTTPS──> zcode.z.ai 云中继 <──> 电脑端 ZCode 桌面应用
                                       ↑ 不需要 VPN / 端口转发 / 自签证书
```

## 安装

1. 把 `dist/ZCodeRemote-v1.11.0-release.apk` 传到手机（微信文件传输助手 / AirAndroid / 数据线均可）；
2. 点击安装（需允许「安装未知来源应用」）；
3. 打开 ZCode Remote，点右下角「＋」添加第一台电脑。

要求：Android 8.0（API 26）及以上。

**发给别人用？** 电脑端基本零配置（扫码即用）；可选的任务结束推送通道需要在那台电脑跑一条
安装命令，见 [docs/desktop-setup.md](docs/desktop-setup.md)。

## 添加实例（每台电脑做一次）

1. 在**电脑端 ZCode** 打开「远程访问」，屏幕上会出现绑定二维码；
2. 手机打开 ZCode Remote，点右上角「＋」，**对准电脑屏幕扫码**即可——
   App 会自动识别链接、按电脑名命名实例并保存、直接打开该电脑的远程页面；
   （同一链接重复扫描不会产生重复实例）
3. 没法扫码时，扫码页底部有「手动粘贴链接」兜底；也可以扫后在浏览器打开再
   「分享 → 添加到 ZCode Remote」，或系统弹出「打开方式」时直接选 ZCode Remote；
4. 只接受 `https://` 链接；网址内含凭证，粘贴前留意来源。

之后在列表里点击实例即可打开对应电脑；远程链接失效（电脑端重启/重新生成）时，
长按实例 → 编辑 → **扫码重新绑定**，扫电脑端新二维码即可换链接，
实例名称、任务提醒等设置原样保留（不会像重新添加那样另存一个实例）。

## 两台电脑的注意事项

- **家里电脑**：ZCode 桌面应用保持运行、远程访问开启即可；手机在任何网络下都能连
  （走云中继，不依赖同一 WiFi）。
- **公司电脑**：同上。若公司网络限制访问 `zcode.z.ai`，需确认电脑端能连上 ZCode 云服务；
  手机侧无特殊要求。
- 实例的网址内含访问凭证（`hash` 参数），只保存在手机 App 私有目录中，请勿把链接发给他人
  ——拿到链接的人可以操控你的 ZCode。

## 功能

- 多实例管理：列表展示（主机名 · 最近打开时间）、长按菜单编辑/删除/复制链接
- **页面状态保持 / 冷启动直达**：回前台回到退出前所在页面，网页不重新加载（切回应用仍停在
  原页面原位置）；冷启动（含后台被系统回收后再打开）直接进入上一次使用的电脑页面，不必再选
  一次主机。
  细节见 wayfinder/tickets/T12-page-state-restore.md 与 T16-android-no-reload-on-return.md
- **应用内扫码绑定**：点「＋」直接扫电脑端二维码，识别后自动保存并打开（zxing core 解码，
  相机权限仅用于扫码）；扫码页带手电筒与「手动粘贴链接」兜底
- **编辑实例支持扫码重新绑定**：链接失效时长按 → 编辑 → 扫码换新链接，
  名称、任务提醒设置保持不变（双端一致；扫到已绑定其他实例的链接会直接打开那个实例）
- 深链接接入：`zcode.z.ai/remote/*` 的链接可直接选择本应用打开；支持系统分享接收
- WebView：JavaScript/DOM 存储、缩放、返回键映射网页历史、外部链接（mailto/tel 等）交给系统
- 打开实例时可开启「保持屏幕常亮」（盯长时间任务时有用）
- **任务结束提醒（双通道 + 安卓原生后台观察）**：任务跑完或等待处理时，列表里对应实例点亮
  小红点，并发一条系统通知（桌面图标角标即来自通知）；打开该实例即消化。通道一「页面检测」
  零配置开箱即用；通道二「ntfy 推送」锁屏/进程被杀也能收到；安卓版另有「原生后台观察」，
  页面切后台后由 App 原生接管中继连接，按任务完成/失败/等待授权/等待回答/计划确认五类状态
  提醒，见下文「任务结束提醒」。
  失败/中断不静默：任务失败的推送带 ❌ 标记；执行中连接断开单独发「任务中断」提醒
- **账号额度**：多个 GLM Coding Plan 账号的 5 小时/每周额度、套餐等级、到期时间、重置卡
  余量一屏总览（参考 zcode-switch 的额度能力做了移动端版）；手机直连官方接口查询，
  不需要电脑在线。凭据用电脑端导出脚本生成的二维码扫码导入（也支持手动粘贴），
  见下文「账号额度」。
- 深色模式跟随系统；加载进度条；断网/证书异常时显示中文错误页并可一键重试

## 账号额度

手机上总览多个 ZCode/Coding Plan 账号的额度：每账号一张卡片（套餐徽章 Max/Pro/Lite、
「每 5 小时」「每周」额度条、用量/总量、重置时间、重置卡余量、套餐到期时间），
额度 ≥75% 变琥珀色、≥90% 变红色。查询走智谱官方接口（coding-plan API Key，
双域名自动回退 + JWT 兜底），**手机直连、不经过电脑**；点右上角 ↻ 全部刷新，
打开页面时未刷新过的账号会自动查一次。

**导入凭据（推荐扫码）**：在电脑端运行导出脚本（读取 `~/.zcode-switch/accounts/` 账号库，
没有则用当前登录的 `~/.zcode/v2/credentials.json` 兜底；自动解密 `enc:v1` 凭据、
自动带上 `quota-extra.json` 里的企业席位配置），生成二维码页面后用手机扫码：

```bash
python3 scripts/quota-qr.py        # 生成并打开二维码页面（依赖：pip3 install --user cryptography）
```

手机 App → 主页右上角「📊」→「＋」扫码导入。无法扫码时同一页面里有 JSON 文本可复制，
在扫码页「手动粘贴」；也可以在额度页直接手动填 Key。

安全：凭据（API Key/JWT）只保存在手机应用私有目录，与实例链接同一安全模型，请勿外传；
二维码页面用完即关。

## 任务结束提醒

### 通道一：页面检测（默认，零配置）

打开实例页面时，App 向远程页注入一段检测脚本（`WebActivity` / `WebScreen`），先**解析中继协议**
取任务状态：

- relay 消息是 UTF-8 JSON；其中 rpc-frame 帧的 base64 载荷拼装后是 IPC 帧，帧体为话题帧
  `conversation/<sessionId>`；
- 会话流里 `session.phase` 直接给出状态：`running`/`prewarming` 执行中、
  `completedSuccess`/`completedInterrupted` 完成、`error` 失败；
- `pendingInteraction(s)` 非空表示**等你确认授权**（permission）或**等你回答**（userInput）。

据此区分**完成、失败、中断、等待授权、等待回答**，标题各不相同（任务完成 / 任务失败 /
任务中断 / 需要授权 / 等待回答）；正文用「实例名」· 会话标题，会话标题超过 24 字截断，
同时跑多个任务时能一眼看出是哪一个结束。判定口径与远程页自身的通知逻辑一致。只有当你不在
该页面（页面不可见）时才点亮红点并提醒，正在盯着看则不打扰。

协议里取不到会话标题时（改版、旧流量通道等），正文回退为通用说明文案。

协议解析不出时（远程页改版等）回落到流量判定：统计 WebSocket 收包字节，「持续高位 → 回落」
即判定任务结束。协议判定一旦生效，流量判定自动让位——等待确认时流量同样会安静，流量判定
会把「等确认」误报成「已完成」。

**任务中断**：任务执行中若与电脑的连接断开（3 秒内没有自动重连），且你不在页面上，
会单独发一条「任务中断」提醒——正常收尾不会有断连，执行中掉线即异常（电脑关机、
网络切换、中继重启等）；任务最终是成是败，打开页面确认。

边界：检测依赖 App 进程存活、页面 WebView 存活。iOS 上退到后台 WebView 会暂停脚本，
回前台后恢复检测。

### 通道三：安卓原生后台观察（默认，五类状态）

官方 Web 远控页在页面隐藏时会主动挂起 transport（停止心跳并撤销查看），后台期间页面收不到
事件。安卓版因此在页面切后台时做一次所有权交接：document-start 注入脚本先把 WebView 里
`oauth:browser_session` 的登录态同步到原生加密存储，确认页面已配对、已上报活跃工作区且登录态
可用后，暂停并关闭页面 WebSocket，再由 `NativeTerminalService`（`specialUse` 前台服务）用
Kotlin 连接官方 relay，订阅当前活跃工作区的 `sessions-index`。

- 只提示五类状态：等待授权（permission）、等待回答（普通 userInput）、计划确认
  （ExitPlanMode）、任务完成（`completedSuccess`）、任务失败（`error`）；
- 不提示 `autoResolution`、`workspaceHookReview`、ZBot 派发（`activeInputClientId` 前缀
  `zworker-dispatch-`）、`completedInterrupted`、子任务、初始/恢复快照；已通知的交互按
  interactionId 去重，同一实例的通知互相覆盖、不堆叠；
- 通知标题/正文采用本地五类文案，正文带「实例名」· 会话标题；点击通知打开对应实例的远程页面
  （不做工作区/会话精准定位）；
- 回前台时原生先断开观察，官方页面重载当前远控链接以重建 bridge（页面内存/滚动位置重置，
  草稿按现有 localStorage 恢复）；未满足交接条件时保持页面所有权、不建立原生连接；
- 需要通知权限；Android 12+ 允许在前台打开远控页时预启动前台服务壳，切后台时直接激活观察；
  不承诺绕过厂商省电/自启动策略，App 被强杀后后台无提醒。

同一时间只允许一个 terminal owner（页面或原生二选一），不产生双连接互踢。

### 通道二：ntfy 推送（可选，锁屏/进程被杀也能收到）

电脑端装一个 task-notify 插件（Stop hook，任务结束时推 ntfy.sh），手机端 App 内嵌订阅
（macOS 版为进程常驻订阅，同一机制）。
推送文案 =「电脑名 · 项目名」+ 任务内容摘要（任务收尾回复的首行，截 100 字）。
失败识别：摘要开头命中失败特征（「任务/构建/测试…失败」「无法完成」「Error:」等）时，
标签换 ❌、正文加 ❌ 前缀，兜底文案「任务执行失败」。识别是启发式的，宁漏勿误报；
安装后可用 `--test-fail` 预览失败样式推送。

1. 编辑实例 → 点「生成」得到私有 topic（ntfy 的安全模型：不知道 topic 名就收不到）；
2. 电脑端安装（二选一）：
   - **让电脑端 Agent 代劳（推荐）**：把下面的提示词发给那台电脑上的 ZCode——
     把 `<topic>` 换成上一步生成的主题（忘了换也没关系，agent 会向你要）：

     ```text
     请帮我在这台电脑上安装 ZCode 的「任务结束推送」插件 task-notify。装好后，我手机上的 ZCode Remote 应用能在任何时刻（包括锁屏）收到任务结束提醒。

     步骤：
     1. 获取安装脚本：git clone --depth 1 https://github.com/kylinzhao/zcode-remote /tmp/zcode-remote（目录已存在则 git -C /tmp/zcode-remote pull）；git 不可用时改为下载 https://raw.githubusercontent.com/kylinzhao/zcode-remote/main/desktop-hook/install.sh 保存为 /tmp/install.sh。
     2. 运行安装：bash /tmp/zcode-remote/desktop-hook/install.sh <topic>（用 /tmp/install.sh 时相应替换路径）。topic 在我手机的 ZCode Remote「编辑实例 → 任务结束提醒」里生成，格式为字母/数字/-/_ 组成；如果我没有提供，先向我要，不要自己编造。
     3. 验证：安装脚本会打印验证命令。运行 python3 ~/.zcode/cli/plugins/cache/dev-task-notify-local/task-notify/hooks/task_notify.py --test 发送测试推送，再用 curl -sS "https://ntfy.sh/<topic>/json?poll=1" 确认能查到这条消息（查不到就等 60 秒重试一次：hook 有 60 秒限流）。
     4. 完成后明确告诉我「重启 ZCode 桌面端后生效」。除本插件相关文件外，不要改动 ~/.zcode 下的任何其他文件。
     ```
   - **手动**：点「复制电脑端安装命令」，到**这台电脑**的终端粘贴运行（脚本幂等，重复运行无害）；
3. 重启电脑端 ZCode 桌面端，hook 即生效；
4. 收到推送即点亮红点并提醒。Android 出现常驻的「正在监听」通知（前台服务，耗电极低）；
   macOS 无前台服务概念——App 进程在（含关窗口、锁屏）即自动订阅，退出 App（⌘Q）才停。

推送经 `ntfy.sh` 公共服务中转（免费、无需注册），内容含主机名/项目名/任务收尾摘要——
介意对话内容过公网的话见 desktop-setup.md 隐私条目（可退回纯「任务执行完毕」文案）；
hook 默认 60s 限流，过滤交互式连续短回复。
插件源码在 `desktop-hook/`。电脑端的完整设置/卸载/常见问题见
[docs/desktop-setup.md](docs/desktop-setup.md)。iOS 未实现推送通道（APNs 需付费开发者账号），仅支持通道一；
macOS 版已支持通道二（App 进程常驻即订阅，关窗口/锁屏也能收到，见文末「macOS 版」）。

## 安全设计

- 仅接受 `https://` 实例；证书校验失败一律**阻止加载**（不提供「继续访问」）
- 禁用 WebView 文件访问；明文 HTTP 被拒绝
- 实例数据保存在应用私有 SharedPreferences，不进入日志；随 Android 系统自动备份

## 从源码构建

```bash
# 依赖：JDK 17、Android SDK（platform 35 + build-tools 35）
# local.properties 里已写 sdk.dir（按需修改）
./gradlew assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk
```

UI 全部基于 `android.*` 平台控件实现（不引入 AndroidX/Material 页面组件）；第三方依赖只有
zxing core、androidx.webkit（空资源 AAR）、okhttp 与 kotlinx-coroutines 纯 JAR 包。

签名密钥**不入库**：本机若存在 `keystore/release.keystore` 则用其正式签名；
新克隆的环境自动回退 debug 签名（同样可直接安装）。要发自己的正式版：

```bash
keytool -genkeypair -keystore keystore/release.keystore -alias zcode-remote \
  -keyalg RSA -keysize 2048 -validity 10950
# 并同步修改 app/build.gradle 中 signingConfigs.release 的口令与 alias
```

注意：换签名密钥后需卸载重装（Android 校验签名一致性）。

### 应用内更新

启动时后台检查新版本，发现后在主页显示「发现新版本 X.Y.Z」，点「更新」即下载并交给
系统安装器，在系统确认框点一下完成覆盖安装（数据保留）。首次更新需在系统设置里
允许本应用「安装未知应用」。检查或下载失败一律静默，不影响正常使用。

最新版本记在 `app/latest.json`（`version` + `url`）。**发布安卓版时同步更新它**，
单元测试会校验它与 `versionName` 一致，漏改则测试失败。更新包必须与已安装版本同一签名：
装过上游官方包的设备要先卸载重装，之后才能用应用内更新。

## 工程结构

```
app/src/main/java/dev/zcode/remote/
  MainActivity.kt          实例列表 + 深链接/分享接入
  InstanceEditActivity.kt  添加/编辑实例
  WebActivity.kt           WebView 壳（错误页/常亮）
  Instances.kt             实例模型与本地存储、URL 清洗
wayfinder/                 决策地图（技术选型与验证记录）
```

## iOS 版（iPhone / iPad）

SwiftUI 原生实现，功能与 Android 版对齐：

- **应用内扫码绑定**：点「＋」用系统数据扫描器（VisionKit DataScanner）扫电脑端二维码，
  自动按电脑名保存实例并打开；粘贴兜底始终可用；
- **多实例管理**：列表按最近打开排序，长按编辑/复制/删除，按链接去重；
- **账号额度**：与 Android 版对齐——主页工具条「📊」进额度页，扫码/粘贴/手动导入账号，
  下拉或点 ↻ 刷新，额度条配色阈值一致；
- **页面状态保持 / 冷启动直达**：与 Android 版对齐——回前台回到退出前所在页面
  （进程未杀由系统保留导航栈），冷启动直接进入上一次使用的电脑页面；
- **iPad 桌面形态**：iPad 默认以 **PC 形式**加载远程页（macOS Safari UA + desktop content
  mode，页面自动呈现桌面布局），并支持多窗口并排访问两台电脑；
  该能力同时做成每实例开关（"以桌面版网页加载"），iPhone 需要时也可打开；
- **安全**：仅 https；WKWebView 不提供证书绕过；实例数据存 App 沙盒 JSON；
  屏幕常亮开关；断连中文错误页 + 重试。

### 构建（需要一台装有 Xcode 的 Mac）

```bash
brew install xcodegen
cd ios && xcodegen
open ZCodeRemote.xcodeproj
# 在 Signing & Capabilities 里选择你的 Apple ID Team（免费个人账号即可）
# 连接 iPhone/iPad，选中设备后 Run
```

免费签名 7 天有效，到期重跑一次；持续使用建议加入 99 美元/年的开发者计划。
仓库 CI（`ios-build` workflow）会在每次 iOS 代码变更时自动构建并生成模拟器截图（Artifacts）。

每次发版会在 GitHub Release 附带**未签名 IPA**（`ZCodeRemote-vX.Y.Z-ios-unsigned.ipa`）。
iOS 必须用 Apple 证书签名才能安装，不能像 APK 那样直接点开：用 AltStore / Sideloadly
等工具以你的 Apple ID 重签后安装（免费账号 7 天有效），或按上面的步骤用 Xcode 直接运行源码。

> 已在 CI 实测：iPhone 以移动 UA 加载；iPad 以 macOS Safari UA（PC 形式）加载，
> `httpbin.org/user-agent` 回显截图见最近一次 `ios-build` 运行的 Artifacts。

> **行为提示**：只绑定了一个电脑时，打开 App 会直接进入该页面；页面右上角菜单第一项
> 即「添加新实例」，添加后自动切换过去；左上返回随时回到实例列表。

## macOS 版（在公司 Mac 上遥控家里电脑的 ZCode）

公司发的电脑是 Mac、又想在大屏上盯家里电脑跑的任务时，在公司 Mac 上装 ZCode Remote，
直接遥控家里电脑的 ZCode。与 iOS 版功能对齐：多实例管理、冷启动直达上次实例、
任务结束提醒（含任务中断，双通道——通道二为 mac 独有优势，无需 APNs）、账号额度；
并针对桌面形态做了适配。

### 实例页界面（没有标题文字，只留红绿灯那条窄栏）

实例页**不显示标题与工具条**，但**保留红绿灯那一栏**：网页内容从它下方开始，
两者永不重叠。那条栏的底色取网页顶栏颜色，看上去与页面连成一片——
做法与 ZCode 桌面端一致。

原来顶栏工具条里的动作迁到**系统菜单栏**，按功能分成「实例」「页面」两个菜单
（菜单栏只保留应用菜单与「实例」「页面」「编辑」「窗口」，系统默认的文件/显示/窗口/帮助菜单已移除）：

| 菜单 | 菜单项 | 快捷键 | 说明 |
| --- | --- | --- | --- |
| 实例 | 添加新实例 | ⌘⇧N | 新增实例并切到它 |
| 实例 | 删除实例… | — | 确认后删除本机入口（不影响电脑端） |
| 实例 | 返回实例列表 | ⌘[ | 回到实例列表 |
| 页面 | 刷新 | ⌘R | 重新加载当前页面（mac 无下拉刷新） |
| 页面 | 复制链接 | ⌘⇧C | 复制这台电脑的远程链接 |
| 页面 | 在 Safari 中打开 | ⌘⇧O | 用浏览器打开远程链接 |

「编辑」菜单保留撤销/重做/剪切/拷贝/粘贴/全选，网页输入框与表单里的文本快捷键照常可用；
「窗口」菜单保留关闭窗口 ⌘W、最小化 ⌘M、进入全屏幕 ⌃⌘F。

原生返回箭头与红绿灯位置冲突已被隐藏，回列表请用 ⌘[ 或该菜单。

### 构建（无需 Xcode，有 Command Line Tools 即可）

```bash
bash mac/build-mac.sh        # 编译 mac/Sources/ 全部 .swift → 组装 .app → ad-hoc 签名
# 产物：mac/build/ZCodeRemote.app
open mac/build/ZCodeRemote.app
```

- 最低系统 macOS 14.0；依赖仅 Command Line Tools（`swiftc` / `codesign`），
  不需要完整 Xcode，也没有 .xcodeproj / xcodegen——所有源码编译为单一目标。
  首次构建会联网下载 Sparkle 更新框架（官方预编译发行包，按固定 SHA-256 校验后
  缓存在 `mac/build/sparkle/`）；
- **ad-hoc 签名本地分发**：不申请 Developer ID、不做公证。本机构建本机 `open` 直跑；
  把 `.app` 拷给别的 Mac 时若被 Gatekeeper 拦下，到「系统设置 → 隐私与安全性」
  点「仍要打开」放行；
- 仓库 CI（`mac-build` workflow）在 `mac/` 代码变更时自动构建，并把
  `ZCodeRemote.app` 打成 zip 上传（Artifacts），下载解压即可用。

### 应用内更新

内置 Sparkle 更新框架：启动后按天自动检查更新，应用菜单里也有「检查更新…」。
更新清单是仓库里的 `mac/appcast.xml`，更新包用 EdDSA 私钥签名，公钥写在
`mac/Info.plist` 的 `SUPublicEDKey`。ad-hoc 签名的应用可以更新：Sparkle 只要求
「新包自身签名有效」且「EdDSA 签名通过」，不要求新旧包的代码签名一致。

首次启用（一次性）——生成密钥对，**私钥存入登录钥匙串**，终端打印公钥：

```bash
mac/build/sparkle/Sparkle-*/bin/generate_keys          # 把打印的公钥填进 mac/Info.plist
mac/build/sparkle/Sparkle-*/bin/generate_keys -x 备份文件   # 导出私钥备份，务必备份
```

私钥丢失后，已装出的旧版本无法验证新版本的签名，只能手动下载覆盖安装。

发布 macOS 版（打完 dmg 之后）：

```bash
mac/build/sparkle/Sparkle-*/bin/sign_update dist/ZCodeRemote-vX.Y.Z-mac.dmg
# 输出 sparkle:edSignature="…" length="…"，把这两个属性原样填进下面 <enclosure>
```

在 `mac/appcast.xml` 最上面加一个条目，随发布提交一起推送，再创建 Release 上传 dmg：

```xml
<item>
    <title>版本 X.Y.Z</title>
    <pubDate>Sat, 05 Dec 2026 23:00:00 +0800</pubDate>
    <sparkle:version>构建号，即 CFBundleVersion</sparkle:version>
    <sparkle:shortVersionString>X.Y.Z</sparkle:shortVersionString>
    <description><![CDATA[<p>这次的更新说明。</p>]]></description>
    <enclosure url="https://github.com/ZouKD/zcode-remote/releases/download/vX.Y.Z/ZCodeRemote-vX.Y.Z-mac.dmg"
        length="字节数" type="application/octet-stream" sparkle:edSignature="签名" />
    <sparkle:minimumSystemVersion>14.0</sparkle:minimumSystemVersion>
</item>
```

### 添加实例（无相机扫码，粘贴 / 二维码截图导入）

1. 在**电脑端 ZCode** 打开「远程访问」，屏幕上出现绑定二维码；
2. Mac 上打开 ZCode Remote，点右上角「＋」，两种导入方式：
   - **粘贴链接**：把远程链接 `https://zcode.z.ai/remote/…`（电脑端复制，或手机扫过
     再转发给自己）粘进输入框；
   - **识别二维码截图**：对着电脑屏幕拍不了照没关系——把二维码截图
     （`⇧⌘4` 框选存文件，或 `⇧⌃⌘4` 直接截进剪贴板），在「或识别二维码截图」区
     **⌘V 粘贴 / 拖入图片 / 选择图片…**，App 用 CoreImage 解出链接后自动保存；
3. 识别成功后自动按电脑名命名实例并打开；同一链接重复导入不会产生重复实例；
4. 链接失效（电脑端重启/重新生成）时：右键实例 → 编辑 → **换链接**
   （同样支持粘贴链接与二维码截图），名称、提醒设置原样保留。

### 任务结束推送（通道二，可选）

公司 Mac 想在**不开着 App 窗口**时也知道家里任务跑完了，配置一次 ntfy 推送：

1. 右键实例 → **编辑** → 「任务结束推送（ntfy）」区 → 点「**生成**」得到私有主题；
2. 点「**复制电脑端安装命令**」，把命令发到家里电脑（远程会话/聊天工具均可），
   在那台电脑的终端粘贴运行一次（脚本幂等），随后**重启家里电脑的 ZCode 桌面端**；
3. 此后家里任务结束，推送经 ntfy.sh 中转到本机：实例红点 + 系统通知 + Dock 角标，
   失败带 ❌、中断有专属文案（推送规则与手机版完全一致，见上文「通道二」）。

行为边界：**App 进程在就一直在收**——关掉窗口、锁屏、切到别的应用都不影响（mac 无需
Android 的前台服务，也绕开了 iOS 的 APNs 付费门槛）；⌘Q 退出 App 后停收，重新打开即恢复。
正盯着某实例页面时不对该实例重复弹提醒。隐私与手机版同模型：推送经 ntfy.sh 公共服务中转。

### 与 iOS 版的功能差异

| 能力 | iOS | macOS |
| --- | --- | --- |
| 添加实例 / 换链接 | 相机扫码（VisionKit）+ 粘贴兜底 | **无相机扫码**：粘贴链接 + 二维码截图解码（CoreImage） |
| 网页形态 | 每实例「以桌面版网页加载」开关，iPad 默认桌面 | **恒桌面形态**（无条件桌面 UA，无开关） |
| 任务结束提醒 | 通道一 + 系统通知 / 桌面角标 | 通道一 + 系统通知 / **Dock 角标**（未读实例数） |
| ntfy 推送（通道二） | 未实现（APNs 需付费开发者账号） | ✅ 进程常驻订阅：关窗口/锁屏可收，退出 App 停 |
| 屏幕常亮开关 | 有（打开实例时可开启） | 无（Mac 通常接电源，休眠交给系统设置） |
| 下拉刷新 | 有（UIRefreshControl + 防误触） | 无（菜单栏「页面」→「刷新」⌘R） |
| 构建 / 分发 | 需 Xcode + xcodegen，免费签名 7 天有效 | **纯 swiftc + ad-hoc 签名**，CLT 即可，本地分发 |

其余与 iOS 版一致：仅接受 `https://`、证书校验失败一律阻止加载；实例与账号数据存本机
`~/Library/Application Support/ZCodeRemote/` 下 JSON；账号额度页（主页工具栏「📊」）
支持相机扫码（有摄像头时）、粘贴 JSON、二维码截图导入与手动填 Key，
查询同样由本机直连智谱官方接口、不需要家里电脑在线。
