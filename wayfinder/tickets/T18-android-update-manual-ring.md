# T18 安卓更新入口改手动检查 + 环形下载进度（decision + task）

## Question

应用内更新原先在冷启动时后台自动检查，失败一律静默；首页没有手动检查入口，下载时只有
按钮文字显示百分比。

## Resolution（2026-12-06）

- 去掉 `MainActivity.onCreate` 里的自动检查与 `AppUpdater.onChecked` 回调。
- 首页顶部栏加「检查更新」按钮，点击手动检查；检查期间按钮置灰，结束后恢复。
- 检查结果三态：发现新版本 → 显示更新栏；已是最新 / 检查失败 → Toast 提示。
- `AppUpdater.check` 改为带结果的回调（`UpdateCheck.Found/UpToDate/Failed`），不再维护
  「进程内只检查一次」的静态标记。
- 新增 `RingProgressView`：下载中在更新按钮内画白色环形进度，按钮文字右移并保留百分比；
  下载结束复位。更新栏高度 68dp → 54dp。

## 验证

随 v1.13.0 发布。代码路径：检查 → 三态回调；下载 → `onProgress` 同时更新环形与百分比。
