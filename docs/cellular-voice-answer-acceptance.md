# vivo 本机蜂窝来电：人工弹框验证

> 本次 PR #33 的最新版本为**人工验证模式**，来电时暂时停止讯飞录音，不启动 ASR，不调用 LLM/WS，也不影响系统原始来电铃声。

## 授权
在小集的权限引导页先授权 READ_PHONE_STATE（读取电话状态）和 ANSWER_PHONE_CALLS（接听电话），此外需要已有的“显示在其他应用上层”（SYSTEM_ALERT_WINDOW）权限。拒绝接听权限不妨碍观察来电事件；点击接听时才检查此权限。

## 步骤
1. 打开小集「设置 → 诊断」，点击“测试来电弹框（不接听）”。此时只显示模拟悬浮窗，**不会拨号或接听**。成功后关闭。
2. 确认小集常驻服务已运行（更新 APK 后若权限刚刚授权，请返回首页并重新启动服务）。
3. 使用另一部手机拨打 vivo 本机 SIM 号码；系统响铃时应出现小集悬浮窗口。
4. 点击“接听电话”，记录显示状态和手机系统的接通结果。关闭提示按钮只会关闭小集提示，**不会拒接**。
5. 挂断后尝试说“小集小集”，确认正常唤醒恢复。

## 故障分界线
在诊断页查看：
- 监听状态（未注册 / 已注册 / 注册失败）
- 最新电话状态（IDLE / RINGING / OFFHOOK）
- 悬浮窗状态（缺权限 / addView 成功 / 失败）
- 接听 API 请求结果。

- **监听没注册**：检查 READ_PHONE_STATE；授权后重启小集常驻服务。
- **已注册但始终不出现 RINGING**：问题在系统电话事件链路，不是麦克风。
- **出现 RINGING 但弹框没出现**：检查悬浮窗权限与 vivo 系统的来电界面防遮挡策略。
- **弹框出现但接听失败**：检查 ANSWER_PHONE_CALLS 与 Telecom 接听接口是否被设备支持。
- **接听 API 没异常但不进入 OFFHOOK**：接听未被系统证实成功，需要检查 Telecom 日志。

ADB：
```bash
adb logcat -s XiaojiService CellularCallMonitor CellularCallOverlay VoiceController
adb shell dumpsys telecom
```

> Android TYPE_APPLICATION_OVERLAY 低于重要系统窗口，厂商可能禁止来电时显示，addView 成功也不保证肉眼可见。此 POC 只覆盖本机蜂窝电话，不覆盖蓝牙 HFP 或微信电话。
