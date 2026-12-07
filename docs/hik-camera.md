# 海康车载摄像头

联调包「设置 → 海康摄像头」进入现场测试页，业务指令经 `CameraPreviewController` 打开 `HikCameraActivity`，参考 uniapp 版 `hik-video-player` 的实测结论用原生重写。

交付 APK 前按 [海康摄像头现场测试流程](hik-camera-test-plan.md) 执行，记录通道查询、真实画面、位置映射和生命周期恢复结果。

## 业务预览与指令

目标车机提供 Camera2 设备 100，输出 2×2 合成画面。小集把 TextureView 的 Surface 直接交给相机，通过矩阵切换象限。打开和切换均等到预览可见、当前模式收到新的纹理更新后，业务 WS 才报告画面已就绪。

| WS 的 camera 或 H5 的 mode | 默认画面 | 硬件叠字 |
| --- | --- | --- |
| all / overview | 完整合成帧 | 四宫格 |
| front / ch1 | 左上 | 前视 CH5 |
| behind / ch2 | 右上 | 后视 CH6 |
| left / ch3 | 左下 | 左视 CH7 |
| ch4 | 右下 | CH3 |
| right | 右下（可重新标定） | 右下镜头的物理方向尚待确认 |

现场标定优先于方向默认值。直接指定 ch1～ch4 始终选择固定象限。业务 WS 明文示例（按连接配置编码后发送，把 equipCode 换为真机设备码）：

```json
{"code":0,"data":{"type":"app","equipCode":"设备码","cmdType":"operate_camera","operateType":"open","camera":"behind"}}
```

在同一页面再发送 open/left 即切换到左下，发送 operateType=close 即关闭预览。H5 调用示例见 [JSBridge](jsbridge.md)。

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

左右转、BSD 和 WS/H5 打开预览均检查已配置的前台组件。外部启动另检查目标包是否已经在主屏前台，避免重复拉起海康。真实倒车和手动预览沿用小集本地入口。

## 车辆信号和语音返回

小集订阅录像服务 `com.hikauto.record` 的 `onGearChange` 和 `onBSDAlarm`。档位支持单条 JSON 数组（例如 `[{"gear":17}]`）和数字字符串，启动及重连时可用 `queryGearState` 恢复。

| 信号 | 小集行为 |
| --- | --- |
| 左转（17）、右转（18） | 按包名启动 `com.hikauto.preview` 的系统入口，画面和通道由海康应用决定。同一方向持续上报仅处理一次，回正后再转或改变方向可触发新请求。 |
| BSD 告警 | 首条回调请求打开同一外部应用。连续回调按接收时间去重，安静至少 5 秒后再来报视为新告警。告警停止后保留当前前台应用。 |
| 倒车（16） | 使用小集本地后视预览和已有标定。可在「摄像头现场测试 → 倒车取景」调整整帧显示。 |
| 回正（0～15） | 结束本地档位触发的倒车预览。海康 App 和用户手动预览继续保留。 |
| 语音返回小集 | 后端沿用 `open_app`，传 `data.package = "com.fuji.xiaoji"`，客户端明确唤回小集主任务。 |

测试页的「模拟收到 BSD 告警」走同一外部启动入口。未安装或没有可用入口时记录失败，不启动小集相机。查 `gear_received` 或 `bsd_received` 后同一事件的 `external_launch_requested`、`external_already_foreground`、`preview_ignored`、`external_launch_failed`；请求成功提交给系统后，实际前台组件可对照 `ForegroundApp` 日志。海康 App 内部的取流和画面由海康管理。

## 远程排查画面放大

正常使用小集即可复现。真实倒车以及 H5、WS 打开摄像头时，小集会在当前业务预览里自动采样。复现后进入「摄像头现场测试」，点「导出日志和业务预览快照」即可分享此前的画面。Prod 包可在设置页长按标题进入调试设置，再从「帮助与维护」进入摄像头现场测试。

自动采样取当前流的首帧、约 800 毫秒后和 3 秒后的相机输入与小集预览区域。新流启动 250 毫秒仍未出帧时，另尝试保存一次当时的窗口。开始阶段的缩略图最长边 320 像素，3 秒时取 480 像素以便辨认画面边缘和叠字，后台回读、压缩和写盘。同一画面的连续回调每 20 秒最多补采一轮，新页面、方向或有效流变化可提前采样，任意 4 秒最多启动 4 轮自动采样。遇到突发限流时，额度恢复后会尝试补采仍在显示的最新画面。每次真实回调仍写文本日志，页面未打开或复制失败可查对应阶段。

需要指定方向或更大的对照图时，可在测试页打开「业务预览诊断」。

- 默认选项「业务预览（固定取流尺寸，优先 1280×720）」使用和日常预览相同的取流与显示路径。若需对照横屏放大现象，可另开一轮「旧版对照（车机协商尺寸）」，保留相同的镜头、方向和窗口。相机未公布可用尺寸时按车机协商。若驱动拒绝固定缓冲区的会话，日志会记录 `buffer_fallback`，当前页用新 Surface 按协商方式重试一次。
- 「立即打开业务预览」可手动对照总览和四个象限。「等待真实倒车」可采集倒车画面。选择后返回上一页，在 2 分钟内触发相应信号。匹配的真实回调可以新建预览，也可以在使用同一取流策略的已有页面上采样。模拟按钮、H5、WS 和启动档位查询均不会消耗这次等待。一次绑定一个页面，采集窗口最多 20 秒，关页即结束。
- 复现后点「导出日志和业务预览快照」。厂家测试入口的「导出测试结果和业务快照」也会附上已经采集的业务样本，并额外包含厂家直显图片。分享时会提示原帧和屏幕图配对的组数，ZIP 中的 `camera-preview/index.txt` 列出完整和部分样本。用户在首页触发后可直接导出已有日志和自动快照，跨午夜时会附上最近 24 小时内有写入的日志文件。普通设置的「上传日志」及后台定时上传均只发送文本日志。

按以下顺序读取 ZIP 中的证据。

1. 在当天日志中找到倒车对应的 `gear_received`。后视整帧模式下应看到 `renderMode=OVERVIEW`。如有自定义通道标定，`mode` 对应实际标定。普通日志中的 `变换` 会记录显示区域、缩放和平移。按 `page` 找 `evidence_armed`，用 `triggerId` 对应原始消息，`streamId` 对应本次取流。索引中的 `capture=automatic` 表示自动采样，`capture=manual` 表示手动诊断。
2. 跟随 `streamId` 查看 `camera_geometry`、`capture_request`、`session_configured`、`stream_started` 和 `capture_result`。`surface_attached.buffer` 记录应用请求的尺寸或「系统协商」。`capture_request` 记录预览请求中的裁剪、缩放和旋转。普通直显建流时，`camera_geometry` 记录设备的 `lensFacing`、`sensorOrientation` 和 `activeArray`。在同一条流的 `capture_result sample=first` 中查看驱动报告的 `resultCrop`、`resultZoom`、`resultRotateAndCrop` 和帧号。空值表示当前 API 或驱动未提供该字段。首帧采样失败可查 `capture_result_unavailable`。建流时启用手动诊断还会记录约 800 毫秒后的结果。`变换` 行记录小集设置的显示矩阵。
3. 打开 `camera-preview/<事件编号>/`。新建流开启后若仍在等待首个有效纹理更新（自动 250 毫秒、手动 100 毫秒），额外尝试在 `opening/` 留存小集窗口当时显示的画面。`first/` 和 `later/` 两组分别在本次取流已启动后的首个纹理更新、以及约 800 毫秒后请求。自动采样另有 `steady/`，对应约 3 秒后的画面。`source.jpg` 取自相机输出 Surface，保留小集选择象限前的内容。`display.jpg` 取自小集窗口内预览区域，包含本次裁剪、黑边及应用内控件。每路各取最新可用缓冲，`metadata.txt` 记录请求和完成时间，两张图可能相差若干帧。窗口截图不包含其他 App 的页面。
4. 用道路标线、硬件叠字和画面边缘对照两组取景。如果相机输入已经是单路，窗口却只显示其中一个角落，结合象限矩阵可判断是否发生二次裁剪。如果输入包含四宫格，可核对选中的象限是否显示完整。输入缩略图的像素尺寸记录在 `sourceThumbnailSize`；`sourceActualSize=unknown` 表示实际流尺寸未测得。旧版协商模式的缩略图使用参考画幅，不能凭 JPEG 的宽高判断相机实际输出的比例。

如果回正、切换视角、Surface 销毁、像素复制失败或实际没有可读缓冲，查看 `CameraEvidence` 及对应目录的 `metadata.txt`。只读到一侧时仍保留该侧。每次小集进程启动都在后台清理超过 24 小时的摄像头诊断缓存、厂家测试图片和应用内的旧分享包。自动和手动业务样本合计最多保留最近 96 段，每段最多 4 组。导出会短暂等待已经发起的读图，逐文件写入 ZIP，索引列出配对、单侧图和缺图记录。

## 拿到实车日志后如何定位

测试结束后在设置页点「上传日志」，或从摄像头现场测试页导出本轮诊断。打开对应日期的 `xiaoji-YYYY-MM-DD.log`，搜 `CameraTrace`。先按测试时间找 `stage=gear_received` 或 `stage=bsd_received`，再跟同一 `id`。同一预览页内切换画面时 `page` 不变；`surface_attached` 或 `mode_applied` 中的 `streamId` 对应 Camera2 取流日志的 `id`。各 `elapsedMs` 从各自事件或取流开始计算。

| 文件里看到的阶段 | 可以判断什么 |
| --- | --- |
| 左右转无反应且档位码无法解析 | 查看 `gear_received` 的 `raw` 和 `rawLength`，并对照同一时刻的 `io_received`（主机线束编号及电平）和 `sdk_preview_changed`（SDK 原始值）。`query_failed errorCode=305` 表示主机不支持该查询命令。 |
| 没有回调 | 查常驻服务启动记录、`monitor_attached accepted=true`、`sdk_connected`、`sdk_disconnected`。缺少录像服务会有 `monitor_unavailable`。启动查询和实时推送分别记为 `gear_reply` 和 `gear_received`。SDK 的主机连接通知另记为 `sdk_host_connected`、`sdk_host_disconnected`，通知错误记为 `sdk_notification_failed`。 |
| 回调到了但画面不对 | 倒车核对 `code` 和 `mapping`；左右转和 BSD 的画面由海康应用控制。 |
| 告警到达但没切屏 | 查看 `external_launch_failed`、`preview_ignored` 或 `external_already_foreground`；`ignored` 的 `reason` 可核对过期回调和过期查询。 |
| 请求开页后未出现 | 查 `launch`、`attached`、`visibility`；`launch_timeout` 表示普通预览 5 秒内页面未接入，`page_blocked` 表示权限引导拦截。 |
| 页面已打开但没有画面 | 顺着 `surface_attached → device_opened → session_configured → stream_started` 查，再看页面的 `first_texture_update` 和 `preview_state ready=true`。约 5 秒仍未就绪会记录 `frame_wait`；Camera2 异常写入 `camera_error`。`first_texture_update` 记录纹理首次更新的时刻和当时的 `streaming` 状态，镜头内容和方向仍需现场核对。 |
| 预览意外消失 | 查 `close` 的输入事件，以及同页的 `visibility`、`surface_detached`、`detached`。 |

车上排查时分开操作左转灯、右转灯、倒车及各自退出，并记录时间。导出日志后可逐段对应原始档位字符串、线束电平和预览通知。也可按同一时间查 `sdk_record_mcu`、`sdk_vehicle_control`、`sdk_preview_started`、`sdk_preview_stopped`，确认主机有没有发送其他通知。线路编号、电平和其他通知的含义按车型及接线实测确认。

## 现场对照测试

设置中的摄像头测试页保留 HDS / uni-app 对照流程，使用 Camera01、SurfaceView 和 SDK 回调。业务预览可从联调包「帮助与维护 → 摄像头测试预览」直接进入，调试菜单提供重连、通道检测、日志和当前画面导出。

## 来自 uniapp 版的踩坑结论

- RTSP（设备 7000 端口）不响应，不要用；
- `selectCamera("Camera02~04")` 没有有效帧，只选 Camera01 再裁剪；
- `setSurface` 重复调用会让 HDS 重启 EVS 会话导致黑屏；
- SurfaceView 不能 GONE（surface 销毁后推流中断），业务预览保持 Surface 在原位，叠加 ImageView；现场可在同一会话点「看底层直显」；
- 不调 `setCameraParams`：缺字段会把 HDS 进程搞崩；
- 帧回调节流到约 15fps，否则 UI 卡死。

上述 Camera01、960x480、四宫格以及 Camera02~04/RTSP 不可用的结论来自项目已有适配经验，不是所有海康设备或固件的通用规格。当前 AAR 还包含 `queryRtspInfo()`、`setPreviewChannel()` 等接口，但未验证目标车机是否支持，交付测试不自动调用或切换它们。

## 兼容性

SDK 与小集的 minSdk 均为 26。新版 AAR 不含旧版 HDS 测试页所用的 `HikCameraManager`，兼容 JAR 仅保留旧 AAR 中的该类和其内部回调；HDS 对照测试仍要求 Android 11+，业务预览要求车机暴露 Camera2 设备 100。
