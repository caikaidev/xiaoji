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
| BSD 告警 | 首条回调打开海康，后续每条 BSD 回调按本机接收时间续期。最后一条之后静默 5 秒即结束本轮。若告警原本打断主屏全屏的小集、海康仍在前台、没有持续转向或倒车，则将小集原任务置前。 |
| 倒车（16） | 同样按包名打开海康应用；持续倒车只触发一次。 |
| 回正（0～15） | 重置档位去重状态，保持当前页面。 |
| 语音返回小集 | 后端沿用 `open_app`，传 `data.package = "com.fuji.xiaoji"`，客户端明确唤回小集主任务。 |

测试页的「模拟收到 BSD 告警」走同一外部启动入口。未安装或没有可用入口时记录失败，不启动小集相机。查 `gear_received` 或 `bsd_received` 后同一事件的 `external_launch_requested`、`external_already_foreground`、`preview_ignored`、`external_launch_failed`；请求成功提交给系统后，实际前台组件可对照 `ForegroundApp` 日志。海康 App 内部的取流和画面由海康管理。

## 现场日志怎么查

- 首次启动查 `PlatformPermissions`。逐项授权和回读之后，`event=startup_gate` 汇总能否进入业务、阻塞项及其状态、此次跳过的未知厂商项。结果变化时才写新行。
- 从 `gear_received` 或 `bsd_received` 找到 `CameraTrace id`，沿同一 ID 查处理结果。回正、重复档位分别记为 `neutral_keep_foreground`、`duplicate_gear`（每段只记一次原因）。BSD 连报记录 `gapMs`，过期或乱序回调标为 `stale_bsd`。模拟 BSD 标为 `origin=mock`，同样参与计时。查 `bsd_return_armed`、`bsd_quiet` 可核对原任务和恢复或跳过的原因；`bsd_return_observed` 记录请求恢复约一秒后实际采样的任务和页面。
- `external_open` 给出入口来源，可关联 WS 指令流水号或 H5 请求 ID。前台判断记录包名、完整 Activity、屏幕、规则数和采样来源；`external_already_foreground` 表示当前实现按目标包去重。`external_launch_failed` 表示提交启动时抛出异常。
- `external_launch_requested` 表示系统已接收启动请求。按同一个 `cameraTrace`（语音返回小集按同一 WS 流水号）查 `AppLaunch event=host_after_launch`：约一秒后的 `observed` 区分目标包、其他包和无法准确判断，`topActivity` 给出当时的页面。连续切页时以采样时刻为准，首帧及实际通道需要在海康画面核对。

## 现场验收

1. 在设置中点「打开海康预览」，确认系统前台包为 `com.hikauto.preview`。用 H5 和 WS 分别指定总览、后视和通道编号，验证均进入同一应用。
2. 在小集设置页触发 BSD，确认打开海康；第 4 秒再触发一次，应在第 9 秒左右回到原设置页。告警前在导航或海康、途中切走、超时时还在倒车或转向时，验证不会抢回小集。单独触发档位、手动打开或下发关闭指令仍按原流程。
3. 语音唤醒后由服务端下发 `open_app` 打开 `com.fuji.xiaoji`；确认返回小集。同一持续档位或连续告警不会重复拉起。新一轮信号仍可打开海康。
4. 在现场测试页点「导出诊断日志和历史快照」。小集能记录启动请求及失败原因；外部应用的首帧、截图和实际镜头需在车机核对。
