# 语音唤醒

当前只开通了讯飞 AIKit **语音唤醒**能力（能力 ID `e867a88f2`），命令词识别已移除。

流程：常驻服务里持续录音 → 听到"你好小集" → 提示音 + 把小集拉到前台 → 回到等待唤醒。
首页"语音助手"显示当前状态、最近一次唤醒的时间和得分，以及本次运行的唤醒次数。

## 代码

`app/src/main/java/com/fuji/xiaoji/voice/`：

| 文件 | 作用 |
| --- | --- |
| `VoiceController` | 主流程，跑在常驻服务里，状态给首页展示 |
| `VoiceStateMachine` | 等待唤醒 / 唤醒后反馈的状态切换（有单测） |
| `AikitEngine` | 讯飞 SDK 封装：授权、加载唤醒词、唤醒会话 |
| `AudioCapture` | 16k 单声道录音，挂系统降噪 / 回声消除 |
| `AikitResources` | 首次启动把 `assets/aikit_resources` 拷到私有目录，生成唤醒词文件 |
| `WakeText` | 唤醒词文件格式、唤醒结果解析（有单测） |
| `VoiceConfig` | 构建时注入的配置，以及首页"讯飞配置（调试）"的打码摘要 |

SDK 在 `app/libs/AIKit.aar`（只含唤醒引擎；离线 SDK 与 AppID 绑定，换应用需在对应应用下重新下载），唤醒资源在 `app/src/main/assets/aikit_resources/ivw/`。

## 配置

本地写在项目根目录的 `local.properties`（不提交进仓库）：

```properties
xiaoji.iflytek.appId=你的 AppID
xiaoji.iflytek.apiKey=你的 APIKey
xiaoji.iflytek.apiSecret=你的 APISecret
```

CI 在仓库 Settings → Secrets and variables → Actions 添加（Secrets 或 Variables 均可，优先 Secrets）：
`XIAOJI_IFLYTEK_APPID`、`XIAOJI_IFLYTEK_APIKEY`、`XIAOJI_IFLYTEK_APISECRET`。没有配置时 App 照常运行，首页显示"未配置讯飞密钥"。

读取优先级：`-P` 命令行参数 > `local.properties` > 环境变量。

| 配置 key | 默认 | 说明 |
| --- | --- | --- |
| `xiaoji.iflytek.wakeAbility` | `e867a88f2` | 唤醒能力 ID |
| `xiaoji.voice.keyword` | 你好小集 | 唤醒词，不能含数字 |
| `xiaoji.voice.wakeThreshold` | 900 | 唤醒门限（唤醒词文件 `nCM` + 会话参数 `wdec_param_nCmThreshold`）。误唤醒多就调大，叫不醒就调小，可参考首页显示的唤醒得分 |
| `xiaoji.voice.noiseSuppressor` | true | 系统降噪 `NoiseSuppressor` |
| `xiaoji.voice.echoCanceler` | true | 回声消除 `AcousticEchoCanceler`，手机自己放声音时有用 |
| `xiaoji.voice.autoGain` | false | 自动增益 `AutomaticGainControl`，会放大底噪 |

讯飞唤醒文档里没有单独的降噪参数，抗噪靠录音前处理（厂商实现，部分机型不支持，日志会提示）和唤醒门限。

## 验收

1. 安装后首次打开要联网（SDK 激活授权），按弹框依次授予后台权限和麦克风权限。
2. 首页"语音助手"显示"请说'你好小集'"，"讯飞配置（调试）"里的 AppID 等与控制台一致。
3. 把 App 切到后台或锁屏，说"你好小集"：听到提示音，小集回到前台，"最近一次唤醒"更新时间和得分。
4. 连续说几次，唤醒次数递增；正常说话、看视频不应误唤醒。
5. 出错时首页显示错误码说明（摘自讯飞错误码表），日志里搜 `Voice` / `AIKit` / `Wake`，SDK 自身日志过滤 `AEE`。

## 已知限制

- Android 14 及以上，开机或被系统拉起时不允许后台打开麦克风，需要用户打开一次小集后语音才开始工作（首页会提示）。
- 后台拉起页面依赖"后台弹出页面"权限，未授予时只有提示音、不会回到前台。
