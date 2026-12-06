# Antigravity Mobile (`D:\antigravity_app`) 自动化研发与自动推送更新规范

## 核心铁律：修改即全自动推送更新（免手动下载）
每当对本仓库（`D:\antigravity_app`）进行任何功能修改、修复或优化时，Agent **必须在同一任务闭环内自动完成全链路更新推送**，严禁只改代码让用户自己去手动编译或找包：

1. **保持 100% 登录态兼容**：
   - 严禁修改 `applicationId = "com.google.antigravity.mobile"`。
   - 严禁更换签名证书（始终使用本机 `C:\Users\张生\.android\debug.keystore`，`SHA-256: 1df99bd5...`）。
   - 每次发版必须递增 `versionCode` 与 `versionName`。
2. **保持 100% 原版界面与无感切流**：
   - WebView 始终加载 `https://antigravity.google.com` 原版界面，底层通过 `LocalChannelMultiplexer` + 电脑端 `pc_bridge/antigravity_local_bridge.py` (`0.0.0.0:8765`) 实现有线 (`127.0.0.1:8765`) / 无线 (`wlan0` 物理网卡直连 `:8765`) / 云端零刷新自动切换。
3. **一键全渠道自动推送（`publish_update.ps1`）**：
   - 完成代码修改后，直接运行 `.\publish_update.ps1`（或等效流水线）一次性自动完成：
     1) `GRADLE_USER_HOME=D:\.gradle` 编译 `assembleDebug` 并跑通 `testDebugUnitTest`；
     2) 自动更新 `app/build/outputs/apk/debug/app-debug.apk`（本机常驻的 `8765` 桥接服务会**零延迟实时感知新包**，已装 `v1.6.0+` 的手机在同 Wi-Fi / USB 下会在 30 秒内或切回前台瞬间自动从电脑端 `0.3s` 拉取新包弹出覆盖安装，无需访问外网）；
     3) 若手机正通过 USB 或无线 ADB（`:5555`）在线，自动执行 `adb install -r` 静默无损覆盖升级；
     4) 自动 `git commit` + `git push origin main` 并创建对应 `gh release create vX.Y.Z` 供外网环境兜底自动更新。
