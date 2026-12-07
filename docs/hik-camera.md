# 海康车载摄像头

车辆事件、语音／WS 的 `operate_camera open`、H5 的 `camera.open`、设置和现场测试均按包名打开车机自带的 `com.hikauto.preview`。小集提交启动请求，具体画面由海康应用决定。

WS 保留 `camera` 字段，支持 all、overview、ch1～ch4、front、behind、left、right；H5 沿用 `mode`。这些值无需本机标定，均打开同一个应用。WS 示例：

```json
{"code":0,"data":{"type":"app","equipCode":"设备码","cmdType":"operate_camera","operateType":"open","camera":"behind"}}
```

WS 和 H5 的关闭指令均返回已忽略，保留当前前台应用。H5 返回值见 [JSBridge](jsbridge.md)。

## 指定前台页面忽略自动预览

配置文件为 `app/src/main/assets/preview_ignore_rules.json`，随 APK 一起交付，默认内容为 `[]`。拿到车机上真实的包名和 Activity 完整类名后再填写并重新打包；默认空数组保留现有行为，不预设海康页面名称，也不提供设置页编辑或设备文件覆写。

每条规则仅有 `packageName` 和 `activity` 两个字段，二者必须同时、区分大小写地完全相等。下面是格式示例，**不是海康的真实组件，不能直接作为现场配置使用**：

```json
[
  {
    "packageName": "com.example.camera",
    "activity": "com.example.camera.PreviewActivity"
  }
]
```

不支持整应用匹配、通配符、Activity 短类名或额外字段。共享 Activity 内的不同页面不作区分。格式或字段不合法时整份规则不生效，日志记录 `PreviewIgnoreRules invalid`，继续沿用原预览行为。

左右转、BSD 和 WS/H5 打开预览均检查已配置的前台组件。外部启动另检查目标包是否已经在主屏前台，避免重复拉起海康。真实倒车和手动预览直接打开海康应用。

## 车辆信号和语音返回

小集订阅录像服务 `com.hikauto.record` 的 `onGearChange` 和 `onBSDAlarm`。档位支持单条 JSON 数组（例如 `[{"gear":17}]`）和数字字符串，启动及重连时可用 `queryGearState` 恢复。

| 信号 | 小集行为 |
| --- | --- |
| 左转（17）、右转（18） | 按包名启动 `com.hikauto.preview` 的系统入口，画面和通道由海康应用决定。同一方向持续上报仅处理一次，回正后再转或改变方向可触发新请求。 |
| BSD 告警 | 首条回调请求打开同一外部应用。连续回调按接收时间去重，安静至少 5 秒后再来报视为新告警。告警停止后保留当前前台应用。 |
| 倒车（16） | 同样按包名打开海康应用；持续倒车只触发一次。 |
| 回正（0～15） | 重置档位去重状态，保持当前页面。 |
| 语音返回小集 | 后端沿用 `open_app`，传 `data.package = "com.fuji.xiaoji"`，客户端明确唤回小集主任务。 |

测试页的「模拟收到 BSD 告警」走同一外部启动入口。未安装或没有可用入口时记录失败，不启动小集相机。查 `gear_received` 或 `bsd_received` 后同一事件的 `external_launch_requested`、`external_already_foreground`、`preview_ignored`、`external_launch_failed`；请求成功提交给系统后，实际前台组件可对照 `ForegroundApp` 日志。海康 App 内部的取流和画面由海康管理。

## 现场验收

1. 在设置中点「打开海康预览」，确认系统前台包为 `com.hikauto.preview`。用 H5 和 WS 分别指定总览、后视和通道编号，验证均进入同一应用。
2. 分别触发左转、右转、倒车和 BSD。回正、告警静默超过 5 秒、或下发关闭指令时，海康应用继续显示。
3. 语音唤醒后由服务端下发 `open_app` 打开 `com.fuji.xiaoji`；确认返回小集。同一持续档位或连续告警不会重复拉起。新一轮信号仍可打开海康。
4. 在现场测试页点「导出诊断日志和历史快照」。小集能记录启动请求及失败原因；外部应用的首帧、截图和实际镜头需在车机核对。
