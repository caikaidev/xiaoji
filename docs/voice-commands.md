# 语音指令清单（草稿）

> 第一版，由开发起草，请产品增删。定稿后生成讯飞命令词语法文件，在 M4（2026-10-26 起）接入。

## 已确认的方案

| 项 | 结论 |
| --- | --- |
| 唤醒词 | 你好小集 |
| 唤醒 | 讯飞 AIKit 语音唤醒（ivw），自定义唤醒词，门限在设备上实测调整 |
| 识别 | 讯飞 AIKit **离线命令词识别**（能力 ID `e75f07b62`），只识别本清单里的句子 |
| 播报 | 讯飞 AIKit 轻量离线合成（aisound，能力 ID `ece9d3c90`），发音人 xiaoyan（女声） |
| 流程 | 唤醒 → 播报"我在" → 听一句话（说完自动结束，约 5 秒无声音超时）→ 执行 → 播报结果 → 回到待唤醒 |

离线命令词的限制：**只能识别预先写好的句子**，清单之外的话会识别失败或识别成最接近的一句。
所以内容不固定的部分（联系人、目的地、App 名称）只能从一个有限的列表里选，列表可以在运行时更新，见"可变部分"。

## SDK 与资源文件

| 文件 | 位置 | 大小 | 说明 |
| --- | --- | --- | --- |
| 讯飞 AIKit SDK 2.2.6 | `app/libs/AIKit.aar` | 17 MB | 含 arm64-v8a、armeabi-v7a 两种 so |
| 唤醒模型 | `app/src/main/assets/aikit_resources/ivw/` | 2.3 MB | `keyword.txt` 为唤醒词"你好小集"，门限在接入时用参数设置 |
| 合成资源 | `app/src/main/assets/aikit_resources/aisound/` | 20 MB | 公共前端资源 + 发音人 xiaoyan |
| 命令词识别模型 | `app/src/main/assets/aikit_resources/CNENESR/` | 33 MB | 仅中文（VAD、声学模型、WFST） |

- 未提交：英文识别模型、男声 xiaofeng、高品质合成 xtts、讯飞 Demo 自带的测试录音（存于项目共享文件夹，调试验收时使用）。
- 资源按讯飞文档放在 `assets/aikit_resources`，首次启动时拷贝到 App 私有目录作为 SDK 的 workDir。
- AppID、APIKey、APISecret 不进仓库，通过本地 `local.properties` 和 CI Secret 注入。

## 第一版：唤醒与听指令

第一版只做"说'你好小集'拉起 App → 提示音 → 听一句指令 → 在首页显示识别结果"，指令先不执行，播报暂用提示音代替。

代码在 `app/src/main/java/com/fuji/xiaoji/voice/`：

| 文件 | 作用 |
| --- | --- |
| `VoiceController` | 主流程，跑在常驻服务里，状态给首页展示 |
| `VoiceStateMachine` | 等待唤醒 / 听指令 的状态切换（有单测） |
| `AikitEngine` | 讯飞 SDK 封装：授权、加载唤醒词和命令词、唤醒与识别会话 |
| `AudioCapture` | 16k 单声道录音 |
| `AikitResources` | 首次启动把资源拷到私有目录，生成唤醒词文件和 GBK 编码的命令词 FSA |
| `VoiceCommands` / `VoiceText` | 指令清单、FSA 生成、识别结果解析与匹配（有单测） |

### 配置讯飞密钥

本地在 `local.properties` 加：

```properties
xiaoji.iflytek.appId=你的 AppID
xiaoji.iflytek.apiKey=你的 APIKey
xiaoji.iflytek.apiSecret=你的 APISecret
```

CI 在仓库 Settings → Secrets and variables → Actions 添加（Secrets 或 Variables 均可，优先 Secrets）：`XIAOJI_IFLYTEK_APPID`、`XIAOJI_IFLYTEK_APIKEY`、`XIAOJI_IFLYTEK_APISECRET`。
没有配置时 App 照常运行，首页显示"未配置讯飞密钥"。

可选项（同样写在 `local.properties`）：`xiaoji.voice.wakeThreshold`（唤醒门限，默认 900，误唤醒多就调大，叫不醒就调小）、
`xiaoji.iflytek.wakeAbility` / `xiaoji.iflytek.esrAbility`（能力 ID，默认 `e867a88f2` / `e75f07b62`）。

### 降噪与抗噪参数

讯飞唤醒和命令词文档里没有单独的降噪开关，抗噪靠两部分：

1. **录音前处理（Android 系统提供，厂商实现）**：音源用 `VOICE_RECOGNITION`，并挂上系统降噪 `NoiseSuppressor`、回声消除 `AcousticEchoCanceler`；
   自动增益 `AutomaticGainControl` 会把底噪一起放大，默认关闭。机型不支持时日志会打印 `Audio effect ... not available`，照常录音。
   开关：`xiaoji.voice.noiseSuppressor`（默认 true）、`xiaoji.voice.echoCanceler`（默认 true）、`xiaoji.voice.autoGain`（默认 false）。
2. **讯飞参数**：

| 配置 key | 讯飞参数 | 默认 | 说明 |
| --- | --- | --- | --- |
| `xiaoji.voice.wakeThreshold` | 唤醒词文件 `nCM` + 会话参数 `wdec_param_nCmThreshold` | 900 | 嘈杂环境误唤醒多就调大 |
| `xiaoji.esr.vadEndGap` | `vadEndGap` | 60 | 断句间隔（0–100），中文建议 60 |
| `xiaoji.esr.vadSpeechEnd` | `vadSpeechEnd` | 80 | VAD 后端点，调大可避免说话停顿被提前截断 |
| `xiaoji.esr.vadResponseTime` | `vadResponsetime` | 1000 | VAD 前端点 |
| `xiaoji.esr.beamThreshold` | `beamThreshold` | 20 | 解码 beam 门限（0–100），中文建议 20 |
| `xiaoji.esr.hisGramThreshold` | `hisGramThreshold` | 3000 | 语法门限（1–10000），建议 3000 |

默认值都取自讯飞文档的建议值，需要在实际使用场景（车内、户外）实测后调整。

### 验收步骤

1. 安装后首次打开要联网（SDK 激活授权），按弹框依次授予后台权限和麦克风权限。
2. 首页"语音助手"显示"请说'你好小集'"。
3. 把 App 切到后台或锁屏，说"你好小集"：听到提示音，小集回到前台，状态变成"正在听"。
4. 说"打开微信"：首页显示"最近一次指令：打开微信 / 识别为：打开 微信"，然后回到等待唤醒。
5. 唤醒后 8 秒不说话：自动回到等待唤醒。
6. 出错时首页显示错误码说明，日志里搜 `Voice` / `AIKit` / `ESR` / `Wake`。

### 已知限制

- Android 14 及以上，开机或被系统拉起时不允许后台打开麦克风，需要用户打开一次小集后语音才开始工作（首页会提示）。
- 后台拉起页面依赖"后台弹出页面"权限，未授予时只有提示音、不会回到前台。

## 指令清单

`{联系人}`、`{应用}` 这类是可变部分，列表来源见下一节。同一行的多种说法都能识别成同一个指令。

### 电话

| 指令 | 说法 | 执行 |
| --- | --- | --- |
| 呼叫联系人 | 打电话给{联系人} / 给{联系人}打电话 / 呼叫{联系人} | 直接呼叫；没有电话权限时打开拨号盘并填好号码 |
| 回拨 | 回拨电话 / 回拨刚才的电话 | 呼叫最近一通来电 |
| 打开拨号盘 | 打开拨号盘 | 打开系统拨号盘 |

### 导航

| 指令 | 说法 | 执行 |
| --- | --- | --- |
| 回家 | 导航回家 / 我要回家 | 用地图 App 导航到预设的"家" |
| 去公司 | 导航去公司 / 我要去公司 | 导航到预设的"公司" |
| 常用地点 | 导航到{常用地点} / 去{常用地点} | 导航到预设地点 |
| 打开地图 | 打开地图 | 打开地图 App |

**任意目的地说不了**（如"导航到人民广场"）。如果需要，可以在 M4 之后补充在线听写作为兜底。

### 打开 App

| 指令 | 说法 | 执行 |
| --- | --- | --- |
| 打开应用 | 打开{应用} / 启动{应用} | 后台拉起对应 App；未安装时播报"没有安装 xx" |
| 回到小集 | 回到小集 / 返回首页 | 回到小集主页 |

### 视频（海康）

| 指令 | 说法 | 执行 |
| --- | --- | --- |
| 查看视频 | 打开视频 / 查看监控 | 打开车载视频页 |
| 切换画面 | 切换到{摄像头} | 切换通道，如前方、后方、车厢 |
| 关闭视频 | 关闭视频 / 关闭监控 | 关闭视频页 |

### H5 页面

| 指令 | 说法 | 执行 |
| --- | --- | --- |
| 打开页面 | 打开{页面} | 在 App 内打开对应 H5，页面名称和地址由产品提供 |

### 播报与通用

| 指令 | 说法 | 执行 |
| --- | --- | --- |
| 报时 | 现在几点 / 几点了 | 播报当前时间 |
| 日期 | 今天几号 / 今天星期几 | 播报日期 |
| 音量 | 声音大一点 / 声音小一点 | 调节媒体音量 |
| 取消 | 取消 / 算了 / 没事了 | 结束本次对话，回到待唤醒 |

## 可变部分

| 槽位 | 来源 | 更新时机 |
| --- | --- | --- |
| {联系人} | 手机通讯录（需要通讯录权限）或服务端下发的联系人列表 | App 启动时、通讯录变化时重新生成语法 |
| {常用地点} | 服务端下发或 App 内设置，含名称和坐标 | 下发后重新加载 |
| {应用} | 预设清单（名称、包名），例如 微信、高德地图、百度地图、抖音、QQ音乐 | 随版本或服务端下发 |
| {摄像头} | 海康设备通道配置 | 视频接入后确定 |
| {页面} | 产品提供的 H5 列表 | 随版本或服务端下发 |

语法文件支持运行时重新加载，所以以上列表都能动态更新，不需要重新发版。
联系人名字要转成汉字（讯飞要求不能有阿拉伯数字），重名或同音的联系人在执行前播报确认。

## 语法文件草稿

`docs/voice/xiaoji_fsa.txt` 按讯飞示例格式写的第一版（UTF-8 便于评审，接入时转为 GBK）。
多槽位拼接的写法以 M4 在 SDK 上实测为准。

## 待产品确认

1. 以上指令是否有增删，尤其是"打开 App"的应用清单、常用地点、H5 页面列表。
2. 联系人来源：读手机通讯录，还是服务端下发？
3. 任意目的地导航、任意内容搜索这类说不全的需求是否需要？需要的话要加在线听写。
4. 唤醒后的应答语（"我在"）和执行成功、失败时的播报话术。
