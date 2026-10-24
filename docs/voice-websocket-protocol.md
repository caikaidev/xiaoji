# 语音服务器协议 v1

## 路由与范围

讯飞离线唤醒 → 播放唤醒回应 → 讯飞在线听写 → 最终文本：

- WS 地址非空：由 Native 向配置的服务器发送文本，等待最终决策；H5 只展示既有 voice.state，不触发 voice.handle/Gemini。
- WS 地址为空：保持原有流程，本地 H5 可以处理摄像头或委托 Gemini；无本地 Bridge 时直接调用原有 Gemini。
- 有地址但用户关闭连接开关、服务未启动或连接异常：明确提示错误，不把同一句话再次发给 Gemini。清空地址才切回原流程。
- 首次设置地址时启用复选框默认选中；用户仍可以明确关闭连接。
- 当前传输的是讯飞最终识别文本，不是原始音频、PCM 或听写中间结果。不改变讯飞 SDK 的唤醒/录音/听写链路。
- 本阶段只接受与本轮请求匹配的最终响应。不接受无 requestId 的主动控制推送、流式增量回答、任意 URL/包名或脚本。

## 客户端请求

一条 UTF-8 JSON TextMessage：

```json
{
  "version": 1,
  "type": "voice.request",
  "requestId": "一次请求的 UUID",
  "timestamp": 1792800000000,
  "payload": {
    "text": "打开视频二",
    "inputType": "text",
    "source": "iflytek.iat",
    "locale": "zh-CN"
  }
}
```

requestId 每轮新建；服务端原样带回，不自行生成另一个 ID。timestamp 为客户端 Unix 毫秒时间，仅供追踪。
text 必须非空且不超过 4000 个 UTF-16 字符单位。服务端应尽快处理，并以 requestId 去重；客户端不会自动重发。

## 服务端成功响应

```json
{
  "version": 1,
  "type": "voice.response",
  "requestId": "与请求完全相同的 UUID",
  "result": {
    "action": "camera.open",
    "mode": "ch2",
    "say": "正在打开视频二"
  }
}
```

| action | 字段与行为 |
| --- | --- |
| reply | say 必须为非空字符串；只展示文字回复 |
| camera.open | mode 必须是 overview/ch1/ch2/ch3/ch4；不把“左/右/后”擅自映射到通道 |
| camera.close | 关闭预览 |
| launch_app | target 为 CommandCatalog 中的应用名称/别名，例如“微信”；不接收任意包名 |
| open_web | target 为 CommandCatalog 中的网页名称/别名，例如“天气”；不接收任意 URL |
| call | target 为联系人名称，或 number 为号码；沿用现有拨号权限和 2 秒取消窗口 |

say 最大 1000 字符；target 最大 100 字符；number 最大 32 字符，允许数字、开头 +、空格、括号和连字符，归一化后须有 3–20 位数字。明确拒绝 USSD 等特殊拨号串。
除 reply 外 say 可以省略，使用原生默认提示语。未知应用/网页名称由现有白名单逻辑降级为文字提示。
camera.open/close 仍要求首页或预览可见且未锁屏；本阶段不是后台车况推送通道。

例如纯文本回复：

```json
{"version":1,"type":"voice.response","requestId":"原请求ID","result":{"action":"reply","say":"你好，有什么可以帮你？"}}
```

错误响应：

```json
{"version":1,"type":"voice.response","requestId":"原请求ID","error":{"code":"BUSY","message":"服务暂忙"}}
```

result 与 error 二选一。服务端错误正文不直接展示或写日志，客户端显示统一失败提示。
响应上限 32 KiB；version 必须为整数 1。匹配请求的错误结构会结束本轮，未知消息类型或其他 requestId 会忽略。

## 等待、取消与执行

- 连接正在建立或短暂离线时最多等 5 秒；仍未就绪则提示失败，不进入离线队列。
- 发送采用 connectionId 原子校验，不能把旧连接的请求偷偷发到新连接。
- 进入发送队列后最多等 12 秒最终响应；排队成功不代表服务端业务已处理。
- 响应同时绑定 requestId、连接代次与配置版本。重复回包只接受第一次；断线、配置变更、停止服务后不补发。
- 关闭语音面板、新一轮唤醒、停止语音服务、面板超时会取消等待。已经返回的决策在展示和执行前再次校验有效性。
- 修改 WS 配置会取消当前语音轮次，防止切换后仍执行旧后端决策。断线或取消不能撤销服务端已经完成的工作，服务器不能把本协议请求作为不受控的远端副作用指令。
- reply/say 沿用现有 VoiceAnswer 展示流程，并未自动开启完整回答的 TTS 播报。
- WsVoiceDiag 只记录阶段和本地轮次，不包含识别文本、回复正文或地址；诊断 ZIP 已包含这些事件。

## 唤醒回应“在的”

默认 `xiaoji.voice.replyText=在的`，与 WS/Gemini 路由独立。
沿用 ReplyPlayer：首次成功调用讯飞在线 TTS，按音色+文本缓存 PCM，以后本地播放；首次失败时退回提示音。
更改文本/音色、清除应用数据或重新安装导致缓存不存在时，需要重新合成。在线 TTS 能力须已开通且有可用额度。
仍可通过构建参数将 replyText 显式设为空以关闭口头回应。未新增付费情感发音人或更换合成产品。

## 验收

1. 地址留空：验证既有 Gemini、H5 摄像头指令行为。
2. 配置服务端地址并启动服务：唤醒后说一句话，核对只收到一个 voice.request，requestId 原样回传可展示 say。
3. 返回 camera.open/ch2，验证前台预览；返回白名单应用/网页，验证原生动作；锁屏不执行摄像头操作。
4. 服务端连续返回同一 requestId 两次、返回旧 ID 或未知 action，确认不重复执行、不执行未知操作。
5. 发送后关闭面板、新一轮唤醒、断网、停服务或切换地址，然后延迟回包，确认旧动作不执行。
6. 有地址但禁用连接、服务端不可达或超过 12 秒不回复，确认明确失败且没有 Gemini 请求。
7. 首次有网唤醒时验证“在的”，后续离线唤醒仍可播放已缓存回应（在线听写仍需要网络）。

自动化覆盖：路由选择、连接等待/响应超时、取消清理、配置变化、请求/连接关联、重复响应、协议白名单、MockWebServer 与真实连接管理器联调。仍需 Android 14 车机及真实 Server 验证。
