# 语音助手

用到三项讯飞能力，都在同一个 AppID 下：

| 能力 | 方式 | 用途 |
| --- | --- | --- |
| 语音唤醒（`e867a88f2`） | 离线 AIKit | 听"你好小集"或"小集小集" |
| 在线语音合成（可选，默认不用） | WebSocket `tts-api.xfyun.cn/v2/tts` | 配置了回应语时，唤醒后说一句（合成一次后缓存在本地） |
| 语音听写（流式版） | WebSocket `iat-api.xfyun.cn/v2/iat` | 把唤醒后说的话转成文字 |

语音听写必须在讯飞控制台给这个应用单独开通，没开通时浮层会显示"听写鉴权失败"。默认不说回应语，所以暂时不需要开通语音合成；以后配置了 `replyText` 再开通，没开通时回应改为提示音。

流程：常驻服务里持续录音 → 听到"你好小集"或"小集小集" → 短震动 + 弹出浮层动画（配置了回应语时先说回应语）→ 开始听写，浮层实时显示文字 →
说完停顿 `iatVadEos` 毫秒结束；5 秒内没开口直接收起；单句最长 30 秒 → 显示识别结果 3 秒后关闭 → 回到等待唤醒。
识别出的文字交给 `VoiceQueryHandler`，由大模型解析成指令并执行，浮层标题显示回复（见 [assistant.md](assistant.md)）。
回应播放期间不听写，避免把自己的声音录进去。点浮层空白处或按返回键可取消。
首页"语音助手"显示当前状态、最近一次唤醒和最近一次识别结果。

## 代码

`app/src/main/java/com/fuji/xiaoji/voice/`：

| 文件 | 作用 |
| --- | --- |
| `VoiceController` | 主流程，跑在常驻服务里，状态给首页和浮层展示 |
| `VoiceStateMachine` | 等待唤醒 → 回应 → 听写 → 回到等待唤醒（有单测） |
| `XfAuth` | 讯飞 WebSocket 接口的 HMAC-SHA256 签名（有单测） |
| `XfIatClient` / `IatResult` | 流式听写，动态修正结果拼接（有单测） |
| `XfTtsClient` / `ReplyPlayer` | 合成回应语、缓存 PCM、播放；失败时提示音 |
| `VoiceQueryHandler` | 识别结果的出口，回复和动作交回浮层；实现见 `assistant/Assistant` |
| `ui/VoicePanelPresenter` | 远程模式后台唤醒时在当前应用上显示半透明语音卡片，会话结束后收起 |
| `ui/VoicePanelActivity` / `ui/VoicePanelBinder` / `ui/VoiceWaveView` | 唤醒浮层和随音量变化的动画 |
| `AikitEngine` | 讯飞 SDK 封装：授权、加载唤醒词、唤醒会话 |
| `AudioCapture` | 16k 单声道录音，挂系统降噪 / 回声消除 |
| `AikitResources` | 首次启动把 `assets/aikit_resources` 拷到私有目录，生成唤醒词文件 |
| `WakeText` | 唤醒词文件格式、唤醒结果解析（有单测） |
| `VoiceConfig` | 构建时注入的配置，以及诊断页“讯飞配置（调试）”的打码摘要 |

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
| `xiaoji.voice.keyword` | 你好小集,小集小集 | 多个唤醒词以逗号分隔，兼容单词配置；清理非字母/汉字字符并去重 |
| `xiaoji.voice.wakeThreshold` | 960 | 初始唤醒档位；仅支持 900 / 960 / 1050。调试设置保存后以本地选择为准 |
| `xiaoji.voice.noiseSuppressor` | true | 系统降噪 `NoiseSuppressor` |
| `xiaoji.voice.echoCanceler` | true | 回声消除 `AcousticEchoCanceler`，手机自己放声音时有用 |
| `xiaoji.voice.autoGain` | false | 自动增益 `AutomaticGainControl`，会放大底噪 |
| `xiaoji.voice.replyText` | （空） | 唤醒后的回应语，例如"在呢"；为空时只显示动画 |
| `xiaoji.voice.ttsVoice` | xiaoyan | 合成发音人，需在控制台已开通 |
| `xiaoji.voice.iatVadEos` | 1000 | 说完后停顿多少毫秒判定结束 |

讯飞唤醒文档里没有单独的降噪参数，抗噪靠录音前处理（厂商实现，部分机型不支持，日志会提示）和唤醒门限。

## 验收

1. 安装后首次打开要联网（SDK 激活授权），按弹框依次授予后台权限和麦克风权限。
2. 设置页"语音助手"提示可说“你好小集”或“小集小集”，诊断页“讯飞配置（调试）”里的 AppID 等与控制台一致。
3. App 在前台时说"你好小集"：弹出浮层动画，显示"正在听…"。说一句话，文字实时出现，说完约 1 秒后显示"我听到了"，3 秒后浮层关闭，首页"最近一次识别"更新。
4. 配置远程首页 URL，在预览 App 前台唤醒并执行播报，确认预览上出现半透明卡片、可操作卡片外区域、会话结束后卡片消失。锁屏、无悬浮窗权限时后台执行。单独验证点击桌面图标、下发打开小集指令都能打开小集。
5. 唤醒后不说话：约 5 秒后显示"没听清"并关闭；中途点浮层空白处可取消。
6. 正常说话、看视频不应误唤醒。
7. 出错时首页显示错误码说明（摘自讯飞错误码表），日志里搜 `Voice` / `AIKit` / `Wake`，SDK 自身日志过滤 `AEE`。

## 已知限制

- Android 14 及以上，开机或被系统拉起时不允许后台打开麦克风，需要用户打开一次小集后语音才开始工作（首页会提示）。
- 讯飞唤醒资源 `IVW_KEYWORD_1` 原本自带一套 Demo 唤醒词（"你好小迪"，日志里 `iresid` 为 1、`ncmThresh` 为 1120），会和自定义唤醒词同时生效，导致自定义唤醒词常常只在加载后的第一个会话生效。2026-10-23 已换成讯飞技术支持提供的去掉默认唤醒词的 `IVW_KEYWORD_1`，App 也不再把非当前唤醒词的结果算作唤醒（日志 `Ignore wake by unexpected keyword`，诊断事件 `unexpected_keyword`）。唤醒词按文档 6.6 加载：`loadData(key_word, keyword.txt, 0)` 后 `specifyDataSet(key_word, [0])`，每次开会话前再指定一次。不要在会话之间卸载重载唤醒词：实测重载后启动会话一直返回 10005。双词配置时应以结果里的 `keyword` 核对命中的词、`ncmThresh` 核对门限，不再要求所有结果的 `iresid` 都为 0。
- 唤醒词缓存 `*.txt.bin` 由 SDK 运行时生成，每次启动会删掉旧的重新生成；不要把讯飞 Demo 包里的 `keyword1.txt.bin` 放进 assets，那是"你好小迪"的。
- 听写和合成需要联网；唤醒之后的语音会上传讯飞云端。

语音分阶段事件与导出入口见 [diagnostics.md](diagnostics.md)。


## 双唤醒词验收

默认同时加载「你好小集」和「小集小集」，两者默认门限均为 960。`xiaoji.voice.keyword` 仍可覆盖为一个词；旧测试分支的单词覆盖已移除。初始 assets 词表与默认配置一致，运行时仍以构建配置生成的词表为准。

同一个 `keyword.txt` 内每个词独占一行，文件索引仍为 0；`specifyDataSet(key_word, [0])` 选择的是文件，不需要改成 `[0, 1]`。会话门限按词序生成 `0 0:960|0 1:960`。词表生成、门限、匹配和界面提示共用同一份解析规则，非配置词仍被过滤。

依据：[讯飞 AIKit Android 文档 6.7.1](https://www.xfyun.cn/doc/asr/AIkit_awaken/Android-SDK.html)。

1. 覆盖安装本 PR 的新 APK 并手动打开 App；确认诊断配置和设置页、通知提示都包含两个词。
2. 日志 `Keyword file:` 应包含两行：`你好小集;nCM:960;`、`小集小集;nCM:960;`；`Wake thresholds:` 应为 `0 0:900|0 1:900`。
3. 交替说两个词各 5 次，每轮等听写完成或取消并恢复监听。核对 `Wake result` 中两个词均出现，门限均为 960，且都有 `WAKE event=matched`。
4. 后台、锁屏及重开 App 后分别重复；重启设备后按恢复提示手动启用语音再试。
5. 「你好小迪」不应被当成合法命中；检查 `unexpected_keyword` 日志。

2026-10-24 的旧单词测试日志已确认「小集小集」连续两轮命中；它不代表本次双词配置已通过真机验收。双词需使用本次新构建验证。

## 唤醒灵敏度（两端）

调试设置 → 语音与唤醒：灵敏 900、均衡 960（默认）、严格 1050。选择持久化；空闲时切换，正在会话、播报或通话时等恢复唤醒再切换。释放旧唤醒引擎后重写词表并清理编译缓存，再初始化和加载词表，用同一档位启动会话。普通会话之间不重载资源。界面区分已保存和已生效。

验收：两个 flavor 覆盖安装后确认默认 960，分别切换三个档位，检查 Keyword file、Wake thresholds、Wake sensitivity applied 及 Wake candidate 的 SDK 门限和分数。切换过程中不应结束本轮语音、抢占通话或播放；结束后应用最后选择。重启后保持选择，并分别测试正常唤醒、导航和环境人声。缺少词或分数、低于当前档位的回调不进入听写。SDK 返回的门限与当前值不一致时拒绝该回调并记录日志，避免切换前的迟到结果触发。严格档位仍可能误唤醒，需现场对照。
