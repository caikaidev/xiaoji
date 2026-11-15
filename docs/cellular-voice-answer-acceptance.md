# vivo 来电联系人播报 + 服务端 WS 接听（PR #33）

## 当前验证基础
- 手机本机 SIM 来电弹框可见，人工接听成功。
- 响铃期间讯飞识别过“接听。”（3195ms）；PCM 74 帧、13 非静音帧、峰值 RMS 0.0431，系统静音为否。

## 权限申请与限制
在“小集 → 设置 → 权限检查”中申请 **读取电话状态 READ_PHONE_STATE**、**接听电话 ANSWER_PHONE_CALLS**、**读取联系人 READ_CONTACTS**、**读取来电号码 READ_CALL_LOG**。其中 READ_CALL_LOG 是 hard-restricted 权限，某些安装器/ROM 不允许授予，不能认为弹框出现就已获取号码。权限均不会阻止普通小集功能。
在“小集 → 设置 → 诊断 → 申请来电识别角色（读取号码）”可以尝试 Android 10+ 的 ROLE_CALL_SCREENING；用户需要主动同意改变系统当前来电识别应用。CallScreeningService **只做号码识别，始终允许系统响铃，不拦截或静音电话**。
无法读取号码时播报“有电话打进来了，是否接听？”；获取号码但匹配不到通讯录则播报“陌生号码来电，是否接听？”。
姓名通过本机 ContactsContract.PhoneLookup 查询，原始号码不进入业务 HTTP/WS，也不写诊断日志。
注意讯飞在线 TTS 的合成文本含来电人姓名，会向讯飞服务提交该短句；未在本地持久保存联系人资料或来电语音文件。

## 交互链路
1. RINGING：创建 UUID callSessionId；暂停 KWS，释放 AudioRecord；稍等约 650ms，尝试获取 Caller ID 并匹配本机联系人。
2. 播报“联系人名来电，是否接听？”；TTS 有 6 秒超时，失败时跳过播报，直接进入 ASR。播报不主动改变铃声音量，也不请求系统铃声音频焦点。
3. 等待播报完成及约 220ms 尾音后自动开启 8 秒 ASR。讯飞最终文本通过 HTTP POST /app-api/app/stt 上报：
```json
{
  "type": "app",
  "equipCode": "<device-id>",
  "timestamp": 1790000000000,
  "version": "0.0.1",
  "content": "接听",
  "requestId": "<voice-request-uuid>",
  "scene": "incoming_call",
  "callSessionId": "<call-session-uuid>"
}
```
4. 服务端应识别 scene=incoming_call 和用户回答，再通过现有 WS 通道向**同一设备**下发：
```json
{
  "code": 0,
  "data": {
    "type": "app",
    "cmdType": "call_answer",
    "equipCode": "<device-id>",
    "messageId": "<command-uuid>",
    "requestId": "<voice-request-uuid>",
    "callSessionId": "<call-session-uuid>",
    "timestamp": 1790000000000
  }
}
```
5. App 必须验证：当前仍在 RINGING、READ/ANSWER 权限、同一 callSessionId/requestId、未过期未执行、用户本轮明确说过“接听/好的/可以”等肯定短口令。只有这些条件全满足才调用 Telecom.acceptRingingCall()；随后等 OFFHOOK 来确认实际接通。
6. 手动接听仍有效；人工接听、接通、挂断或服务退出将撤销所有未完成的 TTS/ASR/HTTP/WS 请求，并恢复普通语音。

**重要：服务端必须同步实现新的 scene=incoming_call 和 WS call_answer，下行协议当前只在 App 侧实现，服务器不下发就不会自动接听。** 不做免提切换。

## 调试验收
- 在“设置 → 诊断”确认权限、来电识别角色、最近一次来电匹配状态和 WS 状态。
- 第一轮来电：检查联系人播报是否清晰，然后说“接听”，确认服务器下发 call_answer 后进入 OFFHOOK。
- 第二轮：说“不接听”“不要接听”/静默，必须保留系统来电，不得误接听。
- 第三轮：关闭自动语音开关，确保人工接听仍正常。
- 多轮连续、对方提前挂断、WS 离线或迟到指令：均不得误接听下一轮电话。
- 免提音频路由属于下一阶段，不在本 PR 验证。

```bash
adb logcat -s XiaojiService CellularCallMonitor IncomingCallAnnouncer CallerScreeningService WsCommand VoiceController
```


## 第三阶段：vivo 免提音频路由 POC（独立于 HTTP/WS）

### 来电号码时序修复
- 手机一旦收到来电号码广播或 CallScreeningService 消息，在 RINGING 且 TTS 尚未启动的阶段立即触发 PhoneLookup；若号码未出现，则等待最多 1800ms 再播报“有电话打进来了”。
- 异步联系人查询按 lookup 代次丢弃迟到结果，避免旧查询覆盖新号码、跨来电混淆。
- 仍有边界：TTS 已开始后到达的号码不会打断播报；这属于有界等待的预期行为。

### 免提测试流程
- 新声明普通权限 MODIFY_AUDIO_SETTINGS，安装自动授予，无需单独的运行时对话框。
- 无论通过系统拨号器、人工按钮还是未来 WS 自动接听，手机进入 OFFHOOK 后，小集显示“通话免提验证”悬浮窗。
- 点“测试开启免提”：Android 12+ 从 availableCommunicationDevices 中寻找 TYPE_BUILTIN_SPEAKER，并调用 setCommunicationDevice()；旧设备回退 setSpeakerphoneOn(true)。
- 观察 API 是否接受、getCommunicationDevice() 返回何种类型，以及 350ms/1500ms 之后的通信路由；**必须同时观察 vivo 通话界面的免提状态，并实际听通话声音**。
- 点“恢复系统默认路由”执行 clearCommunicationDevice()。通话挂断、服务停止/销毁时自动清理小集自己的路由请求。
- 不修改 AudioManager.mode，不申请 MODIFY_PHONE_STATE，不修改默认拨号器角色；不发送任何 WS/HTTP 请求。接听本身仍走原有人工按钮。
- 普通第三方 App 的路由优先级低于系统拨号器；即使 API 返回 true，也可能不改变真正的蜂窝通话路由。失败时不要盲目循环抢路由。

### vivo 验收
1. 运行小集常驻服务，另一手机来电，在 vivo 系统界面或小集悬浮窗中人工接听（不依赖 WS）。
2. 进入 OFFHOOK 后，点击新弹框“测试开启免提”，记录返回的通信设备及 1.5 秒后的状态，并观察 vivo 通话界面的免提按钮。
3. 实际听声音是否经外放；点击“恢复系统默认路由”，观察是否恢复为系统拨号器选择。
4. 挂断后再次拨号验证音频恢复，避免路由配置残留；分别在有线/蓝牙耳机连接时对照。
5. 如果仅通信设备报告为扬声器，而手机通话声音没有变化，则只能说明普通 AudioManager 录音/通信路由接口被接受，无法证明蜂窝通话免提已生效。下一阶段应考虑默认拨号器 + InCallService，不能声称已实现。


## 免提诊断 ZIP 导出修复

之前的诊断 ZIP 只保留 VoiceDiag/WsDiag/WsVoiceDiag，意外过滤了 `CellularSpeakerRouteProbe` 的输出。因此仅从旧 ZIP 无法确定 `setCommunicationDevice()` 是否成功或真实音频设备是什么。

现在：
- 导出 ZIP 增加 `speaker-diagnostics.txt`，分别展示最近一次免提测试与当前清理/恢复路由状态；
- 最近一次测试结果不会因为挂断时 `clearCommunicationDevice()` 清理而被覆盖；
- `persisted-*.txt` 允许 `CellularSpeakerDiag` 标签，并兼容早期 `CellularSpeakerRouteProbe` 自动标签；
- 不增加联系人、原始来电号码或语音识别原文，且仍仅查看最近三个日志文件各尾部 1 MiB。

实测需在通话中点击“测试开启免提”，挂断后到“设置 → 诊断 → 导出日志”。观察 `speaker-diagnostics.txt` 里的 API 返回和 350ms/1500ms 设备变化；同时以 vivo 系统拨号器的免提 UI 状态和实际听感判断真正的蜂窝通话是否切换。
