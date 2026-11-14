# 手机本机蜂窝来电：免唤醒语音接听验收

## 权限

- `READ_PHONE_STATE`：运行时申请，允许订阅蜂窝通话状态。
- `ANSWER_PHONE_CALLS`：运行时申请，允许代用户执行接听。仅在明确听到接听指令时调用。
- `RECORD_AUDIO` / `FOREGROUND_SERVICE_MICROPHONE`：沿用现有语音服务。
- 不申请 `READ_CALL_LOG`、`MODIFY_PHONE_STATE` 或默认拨号器角色；无来电号码读取需求。
- 进入「设置 → 权限检查」完成两项可选电话权限。未授权不会阻断其他功能。
- 权限引导页面会重启服务；返回首页后确认通知栏「语音已就绪」。

## 工作原理

1. `XiaojiService` 注册本机蜂窝电话状态监听（API 31+ TelephonyCallback，API 26–30 PhoneStateListener）。
2. `RINGING` 时取消普通语音会话、停止 KWS，不播报「在呢」，直接启动讯飞 IAT；保持系统铃声原样。
3. 同一 AudioRecord 的 PCM 送给 IAT，最多监听 8 秒，最终结果最多等 4 秒。
4. 只接受本地白名单「接听」「接听电话」「接电话」等**完整短口令**，不做模糊包含匹配。
5. 调用 `TelecomManager.acceptRingingCall()`。此调用已废弃，且“未抛异常”不代表已接通，必须等 `OFFHOOK` 验证。
6. `OFFHOOK` 时释放录音资源（避免抢占电话音频）；`IDLE` 时重新启动录音和 KWS。
7. 未识别、权限不足、设备无蜂窝通话功能或识别超时均不接听，用户继续使用系统原生接听 UI。

## 实机验收步骤

```bash
adb shell pm list features | grep telephony
adb shell dumpsys package com.fuji.xiaoji | grep -E 'READ_PHONE_STATE|ANSWER_PHONE_CALLS|RECORD_AUDIO'
adb logcat -s XiaojiService VoiceController CellularCallMonitor AudioCapture
```

1. 授予两项电话权限后启动小集并确认「麦克风已就绪」。
2. 从另一部手机拨打该手机的 SIM 电话；小集无需唤醒词，不显示普通语音浮层、不播放「在呢」。
3. 在手机原始铃声仍响时说「接听」，确认手机 UI 变为接通且日志有 `OFFHOOK`。
4. 响铃时说「不接听」「拒绝」或保持安静，应保持响铃，8 秒内无有效指令不会自动接听。
5. 通话期间确认小集录音停止；挂断后确认 KWS 可再次唤醒。
6. 测试拒绝接听权限、断网（IAT 依赖网络）、来电后很快挂断、连续来电、后台/锁屏、响铃音量高中低。
7. 留意 `Voice microphone silenced by audio policy`、`Cellular IAT completed`、`Cellular answer dispatched` 和 `Cellular call state changed` 日志。

注意：此方案仅覆盖**手机本机蜂窝电话**，不保证第三方 VoIP 或车机蓝牙 HFP 来电可用。Android 14 后台不能按需新建 microphone FGS；应在来电之前保持语音服务工作。实际铃声与麦克风是否争用由设备音频策略决定，必须实机验证。
