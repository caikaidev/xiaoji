# 本机蜂窝来电：自动语音接听联调（vivo / PR #33）

## 已验证基础
- vivo 手机真实来电时，小集悬浮窗人工点击“接听电话”成功。
- 来电响铃中手动点击 ASR 测试成功：讯飞最终“接听。”（3195ms）；PCM 74 帧、非静音帧 13、峰值 RMS 0.0431、系统静音否。

## 本版本验证目标
- 收到 RINGING 后，先让 VoiceController 停止 KWS、释放 AudioRecord，再启动自动 8 秒讯飞 IAT；不要求点击测试按钮。
- 仅识别最终**完整匹配**“接听”“接听电话”等白名单口令才触发 Telecom.acceptRingingCall()；不使用中间结果、不经 LLM/WS；同一来电只尝试一次自动接听。
- 原人工接听按钮保持有效，点击时先停止录音；接通（OFFHOOK）或来电结束（IDLE）也会停止 ASR 并丢弃迟到的识别回调。
- 在「设置 → 诊断」可关闭“来电自动监听并语音接听”（默认开启），无需重新安装。弹框中的“重新测试语音识别”仅重新采集文字，不自动接听。
- 无明确口令、权限不够、识别超时均不自动接听；铃声完全由系统控制。

## 建议测试
1. 授予 READ_PHONE_STATE、ANSWER_PHONE_CALLS、RECORD_AUDIO 和悬浮窗权限，确保小集常驻 FGS 的麦克风已就绪。
2. 使用另一手机拨打 vivo SIM；**不点击任何按钮**，直接说“接听”。
3. 观察弹框是否立即更新 PCM / RMS / 讯飞文字；确认成功进入 OFFHOOK，且停止小集录音。
4. 挂断，再次拨入但不说话；不得自动接听。再试“不接听”“拒绝接听”，不得误触发。
5. 人工接听仍应可用；挂断后再次使用“小集小集”验证原有唤醒恢复。
6. 如果出现麦克风抢占，导出诊断日志并查看语音停止和 IAT 开始的时间顺序。

```bash
adb logcat -s XiaojiService CellularCallOverlay AudioCapture VoiceController CellularCallAudioProbe
```
