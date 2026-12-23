# 小集（Xiaoji）

Android App，包名 `com.fuji.xiaoji`，minSdk 26 / targetSdk 36。
基础能力参考 [DuShan](https://github.com/caikaidev/DuShan) 迁移，并抽成独立的 `:foundation` Library，便于后续在其他 App 中复用。

## 首页

启动首页为本地 H5 Mock，通过双向 JSBridge 打开原生设置及相机预览，接收原生状态；语音唤醒后恢复首页，Native 通过 WS 请求服务器决策，H5 只展示状态。原首页功能及诊断入口保留在设置页，详见 [H5 首页实现与设备验收](docs/h5-home.md) 和 [双向 Bridge v1](docs/jsbridge.md)。

## 模块

| 模块 | 说明 |
| --- | --- |
| `:app` | 小集 App 本体（`com.fuji.xiaoji`） |
| `:foundation` | 通用基础能力库（`com.fuji.foundation`），不依赖任何业务代码 |

## foundation 能力

### 1. 前台常驻 Service（`service/`）
- `KeepAliveService`：前台服务基类，负责 startForeground、通知渠道、WakeLock / WifiLock、`START_STICKY`。
  子类只实现 `onKeepAliveStart(source)`（需幂等）和可选的 `onKeepAliveStop()`。
- `KeepAlive.start / stop`：启停并记录"活跃会话"。活跃期间 WorkManager(15 分钟) + 闹钟(5 分钟) 双通道巡检，服务被杀后自动拉起。
- `BootReceiver`：开机 / 应用升级后，若上次未主动停止则自动恢复（`KeepAlive.setRestoreOnBootEnabled` 可关闭）。
- 小集的 `XiaojiService` 使用 `specialUse` 类型：`dataSync` 在 Android 15 有每日 6 小时上限，且不能由开机广播拉起。

### 2. 后台运行权限检查（`permission/`）

小集使用[可配置的强制启动清单](docs/startup-permissions.md)。相机、拨打电话等必需项完成后才进入首页。通用 RecyclerView 引导在 `permission/checklist/`，宿主清单集中在 `StartupPermissions.requirements`。下面的 `PermissionGuide` 为保留的旧版可跳过弹窗接口，不再用于小集启动。

启动后由 `PermissionGuide(activity).start()` 逐项检查并弹窗引导：

| 项 | 检测方式 | 跳转 |
| --- | --- | --- |
| 通知 | `POST_NOTIFICATIONS` + `areNotificationsEnabled` | Android 13+ 先运行时申请，永久拒绝后跳设置 |
| 后台运行（电池优化） | `isIgnoringBatteryOptimizations` | 申请忽略电池优化，失败退回列表页 |
| 自启动 | 小米 AppOps 10008、vivo 权限管家；其余 ROM 无接口 | 各 ROM 自启动管理页 |
| 后台弹出页面（新增） | 小米 AppOps 10021、vivo 权限管家；其余 ROM 用 `canDrawOverlays` | 小米/vivo 权限编辑页，其余为悬浮窗设置 |
| 悬浮窗（新增） | `canDrawOverlays` | 系统"显示在其他应用上层"设置页 |
| 锁屏显示（新增） | 小米 AppOps 10020、vivo 权限管家；其余 ROM 无此项，视为已开启 | 小米/vivo 权限编辑页 |

无法检测的项（`UNKNOWN`）引导后询问用户"已开启"，确认后不再提醒；`PermissionGuide.resetConfirmations` 可重置。
所有跳转最终兜底到应用详情页。

### 3. 检查更新（`update/`）
- 检测地址完全由宿主注入，foundation 不内置任何地址。生效优先级：App 内手动修改（`allowUrlOverride = true`）> `UpdateConfig.urlProvider` > `UpdateConfig.defaultUrl`。
  - 小集统一使用 `HTTP_URL + /app-api/app/version`，POST JSON `{type:"app", equipCode, timestamp, version, versionCode}`，时间戳为毫秒；从 `{code:0,data:{...}}` 读取版本信息，`data:null` 表示暂无升级。`equipCode` 使用 ANDROID_ID。
  - 小集设置 `allowUrlOverride = false`，不提供独立更新地址配置，历史手动覆盖值不再生效。
  - 运行时注入：`UpdateConfig(urlProvider = { ctx -> ... })` 动态计算；或随时调用 `UpdateManager.configure(newConfig)` 替换整份配置、`UpdateManager.setUpdateUrl(ctx, url)` 持久化覆盖地址（传空串恢复注入值）、`UpdateManager.currentUrl(ctx)` 查看当前地址。
  - `UpdateManager.showUrlSettingsDialog` 提供现成的修改对话框，留空恢复注入值。
- `UpdateManager.checkAndPrompt(activity, silent)`：检测 → 弹窗 → DownloadManager 下载 → 安装（Android 8+ 自动引导"安装未知应用"授权）。
- 首页每次恢复前台静默检查（保留开机自动恢复不弹确认的行为）；检查中、已有升级弹窗或 APK 排队/下载/暂停时跳过重复提示。下载任务号持久化，进程重建后仍查询系统下载状态；失败或完成后可再次检查。
- `UpdateConfig.infoProvider` 可由宿主注入获取协议；未注入时 foundation 沿用 GET 静态 JSON。小集兼容正常 `deviceList` 和接口示例中拆分的数组字符串。
- 白名单：`update.json` 的 `deviceList`，与 `UpdateConfig.deviceIdProvider`（默认 ANDROID_ID）匹配；为空表示全量，支持 `TEST-*` 前缀规则。
- `minSupport`：当前版本低于它时强制升级，弹窗不可取消。
- 可选 `alertSoundRes`：发现新版本时循环播放提示音（DuShan 行为）。

`update.json` 示例：

```json
{
  "versionCode": 2,
  "versionName": "1.0.1",
  "content": "1.修复xx#2.优化xx",
  "minSupport": 1,
  "url": "https://example.com/xiaoji.apk",
  "deviceList": ["DEVICE-001", "TEST-*"]
}
```

### 4. 文件日志（`log/`）
基于 Timber，业务代码统一用 `Timber.d / i / w / e` 打日志。

- Logcat：`FoundationConfig.logcat` 为 true 时输出，默认跟随 `debug`（即仅 debug 包输出），release 需要时显式传 `logcat = true`。
- 日志文件：`FoundationConfig.logFilePrefix` 非空时启用按天滚动的文件日志：`externalFilesDir/logs/daily/<prefix>-yyyy-MM-dd.log`（外部存储不可用时退回 `filesDir`）。
  - 最多保留 `logRetainDays` 天（默认 3 天，含今天）；启动时和跨天切换文件时都会清理，常驻进程不会堆积旧日志。
  - `logFileMinPriority` 控制写入文件的最低级别，默认全部写入。
  - 写入在独立线程中进行，不阻塞调用方。
- 崩溃：`logCrash`（默认开启）会在进程崩溃前把未捕获异常写入 Logcat / 文件，再交给系统原有处理。
- 获取日志文件（上传 / 分享）：`Foundation.fileLogger?.logFiles()`（从新到旧）、`Foundation.fileLogger?.todayLogFile()`。

## 海康摄像头

首页「打开摄像头画面」进入海康车载终端摄像头预览（总览 / 视频1~4），带日志面板和一键导出，详见 [docs/hik-camera.md](docs/hik-camera.md)。

## 接入示例

```kotlin
class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Foundation.init(this, FoundationConfig(
            debug = BuildConfig.DEBUG,
            logFilePrefix = "myapp",
            update = UpdateConfig(defaultUrl = "https://example.com/myapp/update.json"),
        ))
    }
}

// 启动页
KeepAlive.start(this, MyService::class.java)
PermissionGuide(this) { UpdateManager.checkAndPrompt(this) }.start()
```

宿主 Manifest 需声明自己的 Service 及其 `foregroundServiceType` 对应权限，其余权限、Receiver、FileProvider 由 foundation 合并进来。

## 构建
- 工程按 `app` 维度分为两个 flavor：`xiaoji`（小集，包名 `com.fuji.xiaoji`）和 `driver`（小集司机端，包名 `com.fuji.xiaoji.driver`），两者可同机安装。司机端专属代码、资源和 Manifest 覆盖放在 `app/src/driver/`。
- 本地调试用 `./gradlew :app:assembleXiaojiDebug` 或 `./gradlew :app:assembleDriverDebug`；交付用 `./gradlew :app:assembleXiaojiProd`（司机端为 `assembleDriverProd`）。`assembleProd` 会同时打两个 flavor。
- `./gradlew test`，或按变体运行 `:app:testXiaojiProdUnitTest`、`:app:testDriverProdUnitTest`
- 升级接口统一使用业务 HTTP 地址（`xiaoji.http.url`）下的 `/app-api/app/version`。
- 两个 flavor 的 Prod 都使用车机平台签名，打包前都经过 `verifyProdPlatformSigning` 检查。本地构建时设置 `SIGNING_KEYSTORE_PATH`、`SIGNING_KEYSTORE_PASSWORD`、`SIGNING_KEY_ALIAS` 和 `SIGNING_KEY_PASSWORD`。
- 本地 Prod APK 命名为 `xiaoji-v{versionName}-{yyyyMMdd-HHmmss}-prod.apk`（输出到 `app/build/outputs/apk/xiaoji/prod/`）；司机端为 `xiaoji-driver-v…-prod.apk`（`apk/driver/prod/`）。CI 上传前会在 `-prod` 后追加提交短 SHA、run ID 和 attempt。

## 发布（GitHub Actions + 1Password）
- 每个 PR 合入 `main` 后在自托管 macOS runner 上一次构建小集车机端（`xiaoji`）与司机端（`driver`）两个 Prod 包，两 flavor 均经过平台签名门禁，产出以 `xiaoji-v…` / `xiaoji-driver-v…` 区分的正式签名 APK、AAB 及 `build-info-{flavor}-…` 溯源元数据。Prod 的调试设置可通过密码解锁。
- 合入前需要测试时，在 Actions 选择 `Build and Sign Android Prod`，点击 `Run workflow` 并选择当前分支。构建成功后可在该次运行的 Artifacts 中下载车机与司机两个 `.apk`。
- 前置：仓库 Secret `OP_SERVICE_ACCOUNT_TOKEN`（1Password 服务账号 Token，`ops_...`）；1Password Vault `Android-Release-CI` 下的 Item `release-signing`，字段 `keystore_base64`、`store_password`、`key_alias`、`key_password`。


