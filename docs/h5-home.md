# H5 启动首页

## 页面与状态

- `MainActivity` 保持 Launcher 身份，仅显示 `activity_main` 中的 WebView，没有额外原生导航栏。系统栏、刘海和输入法 insets 由原生容器统一处理，HTML 不再重复添加系统栏 padding。
- 默认入口：`https://appassets.androidplatform.net/assets/home/index.html`，由 `WebViewAssetLoader` 读取 APK 内的资源。
- 原首页布局和控制逻辑搬至 `SettingsActivity` / `activity_settings.xml`。服务开关、权限检查、语音状态、摄像头、更新检查及更新地址功能保留；设置 → 诊断 → 文本指令调试 / 配置摘要 / 日志导出的导航保持不变。
- 原启动服务、权限引导、更新检查及前台语音恢复方法集中到 `AppHostActivity`，只由首页调用首次启动流程。设置页不会执行首次启动流程；主动停止服务后，返回首页不会自动重启服务。设置页仍复用原权限申请与前台语音恢复逻辑。
- `XiaojiService` 和讯飞 SDK 实现不变；`VoiceController` 仅延长本地 H5 模式的回复等待窗口。`XiaojiApp` 接入应用级语音交付器，唤醒后恢复首页、H5 就绪后决策，远程无 Bridge 模式保留原生处理。WebView 的 pause/resume/destroy 不控制语音服务，也不调用全局 `pauseTimers()`。
- 打开设置使用普通 Activity 返回栈；关闭设置回到同一个 MainActivity 和 WebView。`onResume` 不 reload，Mock 计数保留。`saveState/restoreState` 用于系统重建后的历史恢复，不承诺进程死亡或旋转重建后保留任意 JS 堆内存；正式 H5 如需这类持久状态应自行存储。

## JSBridge 与信任边界

已升级为 [双向 Bridge v1](jsbridge.md)：Promise RPC、统一错误、请求 ID、页面会话、超时、去重、事件订阅及能力发现。`XiaojiNative.postMessage(JSON)` 为统一入口，旧 `openSettings()` 保留兼容。新增相机打开/切换/关闭/状态与语音 ready/handle/cancel/state 协议；Mock 可测试双向 RPC 和语音决策。

仅本地模式注入 Bridge；本地 WebView 禁止网络加载、file/content 访问和混合内容。导航只接受 Mock HTML；资源只接受四个固定的 assets 文件，未命中返回 403。CSP 限制 iframe、外部脚本和网络连接；异常导航移除 Bridge 并停止加载。通用 `WebActivity` 不获得 Bridge。

后台车况需求已确认，必须另接 Native 常驻通道，不能只用 H5 WebSocket；真实连接尚未接入，详见上述协议文档。

## 预留远程配置

默认均为空，使用本地 Mock。按现有构建配置优先级读取 Gradle 参数、local.properties、环境变量：

```properties
xiaoji.home.url=https://home.example.com/app
xiaoji.home.allowedHosts=home.example.com,cdn.example.com
```

对应环境变量：`XIAOJI_HOME_URL` / `XIAOJI_HOME_ALLOWEDHOSTS`。现有 CI 未自动绑定同名 GitHub Variables；接入正式 URL 时按需注入。

远程入口、导航和资源只接受 HTTPS、默认端口或 443、无 userinfo、精确域名匹配；不接受通配符或自动信任子域。无效入口回退到本地 Mock，并记录不含 URL 的警告日志。远程模式从不注入 Bridge；将来若要让远程 H5 打开设置，需要另行审核完整信任模型（包含 iframe、重定向、子资源和 CSP），不能只把远程 URL 当成本地页面。

## 验证记录

- 本地 XML / TOML 解析、资源引用及原首页功能迁移对照检查：通过。
- Bridge SDK 的 7 项 Node 测试通过，覆盖双向 RPC、20 次调用及异常边界；不等同于 Android Activity 往返验收。
- 新增 `HomePagePolicyTest`：覆盖本地资源边界、恶意 scheme、伪造域名、userinfo、端口、远程白名单及失败回退，随现有 CI 的 `./gradlew test` 执行。
- 本地尝试 `bash gradlew assembleDebug test --no-daemon`：Gradle 8.13 分发包下载失败（`Network is unreachable`），未能编译或执行 JVM 单测；本环境也没有 Android SDK / adb / 模拟器。
- Android 14 和 Android 16 真机基础验证、20 次 Activity 往返、实际讯飞唤醒/识别：**尚未执行**，不能以代码检查或 CI 代替。

## 设备验收清单（Android 14 / API 34 和 Android 16 / API 36 分别执行）

记录 APK HEAD SHA、系统版本、WebView 版本及日志。先验证全新安装权限引导，再验证已有权限的冷启动。

1. 冷启动显示 H5 Mock，无原生导航栏；竖屏/横屏、刘海、手势/三键导航不遮挡内容。首次启动仍显示原有必要权限引导。
2. 点击「打开设置」，检查原有服务开关、权限检查、摄像头、检查更新、更新地址、语音状态全部可用；进入诊断页验证配置摘要、文本指令及日志导出。
3. 系统返回和「返回首页」分别验证；连续打开/关闭设置 20 次，计数从 1 到 20 不重置，无重复设置页、崩溃或额外启动权限引导。
4. H5 前台切后台并恢复，页面和计数保留；设置/诊断返回 H5 后相同。进程被系统杀死的恢复另行记录，不要求 JS 内存计数保持。
5. 首页、设置页、其他 App、锁屏场景各触发语音唤醒 → 录音 → 识别；核对诊断日志，比较改造前基线，不出现额外 SDK 初始化或录音会话。
6. 设置页主动停止服务，返回首页确认服务仍停止；重新启动服务后重复唤醒。撤销/重新授权麦克风后验证原恢复路径。
7. release APK 验证混淆后 `openSettings()` 可用；设备 WebView 调试环境中尝试外部跳转、iframe、file/content/intent URL，确认无法从首页打开或获取额外权限。

| 项目 | Android 14 | Android 16 |
| --- | --- | --- |
| 冷启动、系统栏适配 | 待验证 | 待验证 |
| 设置与原首页全部功能 | 待验证 | 待验证 |
| 20 次往返 / H5 状态保留 | 待验证 | 待验证 |
| 切后台与恢复 | 待验证 | 待验证 |
| 唤醒、录音、识别 | 待验证 | 待验证 |
| release Bridge / 信任边界 | 待验证 | 待验证 |
