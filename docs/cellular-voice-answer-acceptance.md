# 本机蜂窝来电：联系人播报 + 讯飞接听

## 产品交互

1. 手机 SIM 来电进入 RINGING，小集暂停正常讯飞唤醒并释放原来的录音。
2. 尝试读取来电号码，在本机通过 ContactsContract.PhoneLookup 查询联系人姓名。
3. 讯飞在线 TTS 播报“张三来电，是否要接听？”；无号码时播报“有电话打进来了，是否要接听？”，有号码但未匹配联系人时播报“陌生号码来电，是否要接听？”。
4. 播报结束约 220ms 后自动开启 8 秒讯飞 IAT，直接听用户说“接听”，不需要喊“小集”。
5. 只在讯飞**最终识别结果**完整匹配“接听”“接听电话”“接电话”时，本地直接调用 TelecomManager.acceptRingingCall()。执行前重新确认仍在 RINGING 和 ANSWER_PHONE_CALLS 已授权。
6. 仅请求一次；确认 OFFHOOK 后释放来电录音。电话挂断恢复原来的小集唤醒能力。
7. 没听到有效口令、播报失败、网络故障、权限不足均**不自动接听**，保留系统原生来电界面供人工接听。

## 权限和边界

- 需要 READ_PHONE_STATE、ANSWER_PHONE_CALLS、RECORD_AUDIO；读取来电号码和姓名还需要 READ_CALL_LOG、READ_CONTACTS。拒绝非核心电话权限不影响其他功能。
- Android 对 READ_CALL_LOG 有敏感权限/安装器限制；没有号码时降级通用来电播报。当前优先支持已经实测的 vivo 本机 SIM 来电。
- 姓名只在本机匹配，业务 HTTP/WS 不再参与接听流程；讯飞在线 TTS 合成语音时会接收播报文本（其中可能包含联系人姓名），讯飞在线 IAT 接收音频。
- TTS 和 IAT 串行，不主动调整铃声和通话音频路由。免提功能不在本版本。
- 移除电话悬浮调试框、免提实验、CallScreeningService、服务器 call_answer 指令及用于它们的独立模块。
- 诊断页保留单个“来电播报并语音接听”开关和简单来电状态，诊断 ZIP 额外包含不带个人信息的 call-diagnostics.txt。

## 实机验证

- 授予权限，常驻服务已正确启动并取得 microphone 前台服务类型。
- 保存的联系人来电：姓名播报正确；未保存号码、隐藏号码均有合理降级。
- 播报后直接说“接听”，自动接听并进入 OFFHOOK；不说话、说“不要接听”或“好的”不得接听。
- 反复来电、来电中途挂断、TTS 超时、在线听写异常时不误接或影响下一通电话。
- 结束通话后“小集小集”可以正常唤醒。关闭诊断页的自动接听开关时，小集只暂停原录音并让系统电话正常处理。

## 调试

```bash
adb logcat -s XiaojiService CellularCallDiag VoiceController
```

设置 → 诊断 → 导出日志：`call-diagnostics.txt` 和结构化 `CellularCallDiag` 事件，均不包含号码、姓名、语音文本。
