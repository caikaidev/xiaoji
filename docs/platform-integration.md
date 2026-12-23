# 车机平台签名、首次授权与前台页面过滤

本次接入保持 `com.fuji.xiaoji` 的独立应用 UID，Manifest 不声明 `android.uid.system`，`targetSdk` 保持 34。Prod 包使用提供的车机平台证书；实际具备的系统管理权限以设备运行时检测为准，不按构建类型或证书名称假定可用。

## 1. 签名交付

仓库仅保存公开证书 SHA-256：`config/platform-signing.sha256`。

```text
2D370C21F5DFD553D2A796314B70925FB38ADEEF90864C920BBBBB12887D3522
```

私钥和口令不放入源码、APK 资源、日志或构建产物。CI 从以下 1Password 条目读取；该条目需要单独配置，修改工作流本身不会创建条目：

| 路径 | 内容 |
| --- | --- |
| `op://Android-Release-CI/platform-signing/keystore_base64` | 新 JKS 文件的 Base64 |
| `op://Android-Release-CI/platform-signing/store_password` | 新 JKS 的 store password |
| `op://Android-Release-CI/platform-signing/key_alias` | 新 JKS 的私钥别名 |
| `op://Android-Release-CI/platform-signing/key_password` | 新私钥的 key password |

CI 服务账号需要能读取此条目。原 `release-signing` 条目可保留用于历史版本维护，本工作流不再读取它。

本地构建继续使用 `SIGNING_KEYSTORE_PATH`、`SIGNING_KEYSTORE_PASSWORD`、`SIGNING_KEY_ALIAS`、`SIGNING_KEY_PASSWORD` 环境变量。不要把值直接写进命令历史或仓库。Gradle 的 `verifyProdPlatformSigning` 在 Prod 打包前检查 keystore 的证书；缺失或不匹配会终止构建。CI 还使用 `apksigner verify --verbose --print-certs` 验证实际 APK，并把验证后的证书指纹写入 `build-info.json` 的 `apk_signer_sha256`。

更换签名的首次迁移按已确认的卸载旧版本、安装新版本执行。后续使用同一新证书发布。独立 UID 保留了普通手机安装和 WebView 的正常路径，但手机不会因为使用车机证书而获得它自己的平台权限。

## 2. 首次使用权限

`XiaojiApp` 在业务初始化和启动门禁之前调用 `PlatformPermissionInitializer`。初始化只管理 Xiaoji 清单中列出的权限，并读取真实结果；缺少管理能力或接口不兼容时继续原有手动引导。

| 项目 | 自动处理的前提与行为 |
| --- | --- |
| 麦克风、相机、电话、联系人、定位及通知等运行时权限 | 持有 `GRANT_RUNTIME_PERMISSIONS` 时，为 Manifest 已声明且业务清单需要的危险权限尝试授权 |
| 读取通话记录 | Android 10 及以上先检查受限权限白名单；需要 `WHITELIST_RESTRICTED_PERMISSIONS`，再尝试授予运行时权限 |
| 悬浮窗、安装未知应用 | 持有 `MANAGE_APP_OPS_MODES` 时设置当前应用的 AppOps，并回读实际结果 |
| 忽略系统电池优化 | Android 12 及以上、持有 `DEVICE_POWER` 时加入当前应用的系统电源白名单，并回读 |
| 后台打开界面、后台启动服务 | 分别检测 `START_ACTIVITIES_FROM_BACKGROUND`、`START_FOREGROUND_SERVICES_FROM_BACKGROUND`，不把签名本身当成授权 |
| 厂商自启动、后台高耗电等私有开关 | 保留原有检测／手动确认；没有可验证的厂商接口时显示未知，不伪装为已开启 |

每个可管理项目只初始化一次，记录保存在当前应用用户的 `noBackupFilesDir`。已经由用户或策略明确决定的运行时权限不覆盖；用户后续撤回授权也不会在每次启动时被重新打开。初始化失败不阻断应用启动，仍由原权限清单提示未完成项。

因此，目标是减少首次使用时的手动步骤，不能仅凭平台签名承诺所有车机零操作。厂商私有自启动／后台高耗电、通知渠道等项目仍需在目标 ROM 核实。Android 15 及以上目标 ROM 还需按平台要求检查厂商的签名权限允许名单。

## 3. 前台应用与页面

通用能力位于 `foundation/foreground`，由 `XiaojiService` 管理监听生命周期。

- 持有 `REAL_GET_TASKS` 时查询当前显示屏内可见且获得焦点的任务；持有 `MANAGE_ACTIVITY_TASKS` 时尝试注册系统任务变化监听，并在需要时使用焦点任务查询。
- 系统监听不可用时使用轮询；任何真正开页、延迟开页或自动置前之前重新查询，不能仅使用旧监听缓存。
- 锁屏、息屏、没有唯一焦点、查询异常、字段缺失或显示屏不匹配时返回未知，按原逻辑继续处理指令。
- 普通手机经用户开启“使用情况访问权限”后，可用 UsageEvents 观察包名和 Activity。该来源只用于测试与日志，不能提供准确的系统焦点证明，因此不触发正式预览过滤。
- 组件变化写入 `ForegroundApp` 日志，包括 `package`、`activity`、`display`、`source`、`exact` 和 `error`。车机调试时打开目标页面，从日志核对真实完整组件名。

本次业务默认以主显示屏为准；从 Activity 发起时读取该 Activity 的显示屏。分屏没有唯一焦点或多子任务无法判断时不猜测。共享 Activity 内的 Fragment、WebView 路由不在本次匹配范围内。

## 4. 配置预览忽略规则

文件：`app/src/main/assets/preview_ignore_rules.json`。配置随 APK 打包并在进程内缓存，修改后需要重新打包安装；本次不增加远程配置或页面编辑入口。

默认是空数组 `[]`，保持已有预览行为。实际交付前必须填入目标车机上核实过的组件。以下为格式示例，**不是真实海康包名或 Activity**：

```json
[
  {
    "packageName": "com.example.camera",
    "activity": "com.example.camera.VideoPreviewActivity"
  }
]
```

同一条规则的 `packageName` 和 `activity` 必须同时精确匹配，区分大小写；`activity` 使用完整类名。不支持相对类名、仅包名、通配符、正则或前缀匹配。多条规则之间是“任意一条匹配”。非法 JSON、缺失字段、额外字段或非法组件名会拒绝整个配置，记录错误并继续原有行为，避免部分误解析导致漏预览。

| 入口 | 命中规则后 |
| --- | --- |
| 左右转车辆信号 | 丢弃本次启动海康 App 的请求 |
| BSD 告警回调 | 丢弃本次启动海康 App 的请求，保持当前页面 |
| WS／H5 打开预览指令 | 正常返回“已忽略”；WS 不等待首帧超时，H5 返回 `ignored: true`、`reason: "foreground_page_match"` |
| 手动预览、真实倒车信号 | 不受此规则影响 |
| 回正、关闭与页面清理 | 回正重置档位去重；关闭指令返回已忽略，当前前台应用继续显示 |

忽略是对本次请求的永久丢弃，离开目标页面后不会补开。丢弃 TURN／BSD／MESSAGE 请求不能误取消独立的倒车或手动请求；新的车辆状态仍正常替换已经过时的车辆请求。

过滤日志使用 `preview_ignored`；无法取得可靠前台状态时使用 `preview_foreground_unknown`，并明确 `action=continue`。故障时继续现有业务，不把“不知道当前页面”当成命中。

## 5. 验收

PR 的 `Validate Android Changes` 工作流编译小集与司机端的 Prod 源码、打司机端 Debug 包，并运行应用／基础库单元测试、H5 Bridge 测试和签名发布门禁测试。此阶段只做编译测试，不依赖平台私钥。合并后的正式 APK/AAB 继续由 `android-prod.yml` 构建。

1. **新签名与独立 UID**：CI 两级证书校验通过，`build-info.json` 的签名指纹与上述值一致；目标车机实际获授任务与权限管理能力，未使用 system UID。
2. **全新车机安装**：记录初始化前后授权状态；可自动处理的项目不再弹框。仍未核实的厂商项保持原有提示；完成后验证后台语音、重启、自启动与海康取流。
3. **普通手机**：同一 Prod APK 可安装；无平台管理权限时走原手动授权，首页、WebView、语音与手动预览保持可用。可测试规则解析与业务响应，但完整双字段过滤需目标车机验证。
4. **双字段匹配**：目标包与 Activity 都匹配时，左右转、BSD、WS 不打开 Xiaoji 预览；只匹配一个字段或切换到其他 Activity 时正常处理。
5. **延迟与竞态**：指令先到、目标页面后到，真正开页前能重新判定；已丢弃的延迟请求在离开目标页面后不补开。
6. **倒车与旧告警清理**：匹配页面下的真实倒车仍可打开；左右转和倒车回正后保留当前页面。BSD 打断全屏小集时，最后一条回调后静默 5 秒，若海康仍在前台且无持续转向、倒车，恢复小集原任务；确认导航或海康原本在前台时不会拉起小集。语音下发打开小集自己的包名应返回小集，同一次持续转向或告警不再抢回前台。
7. **异常与回正**：任务权限缺失、接口异常、锁屏或查询未知时保留原处理；回正和关闭均保留外部预览。
8. **撤回权限**：用户手动撤回已授权限后重启应用，不重复自动开启，仍进入原权限清单。

相关说明：[海康预览](hik-camera.md)、[启动权限清单](startup-permissions.md)。
