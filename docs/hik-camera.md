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

## 海康主机档位联动

小集常驻服务在装有 `com.hikauto.record` 的车机上订阅 `onGearChange`，启动及服务重连时通过 `queryGearState` 恢复当前状态。0～15 关闭正在打开或已打开的业务预览，16 全屏后视、17 全屏左视、18 全屏右视。现场车机推送的档位字符串形如 `[{"gear":16}]`。应用读取单条记录中的整数 `gear`，并兼容直接传数字字符串的主机。方向沿用上表及本机标定；未配置的方向会关闭上一画面并提示标定。实车可在驻车条件下核对各方向，再测试方向间直接切换及恢复前进档。

## BSD 盲区报警

同一个主机通知监听器接收 `onBSDAlarm`，实时报警直接切换全屏预览。按目标车机合成画面的硬件叠字，`chanNo` 5、6、7、3 分别对应左上、右上、左下、右下。文档未规定所有车机采用这套编号，实车可用日志中的 `chanNo`、`detailType` 和画面叠字核对。

通道未知时按 `detailType` 选取本机标定的方向：0/2 左，1/3 右，5 前，8 后。4 是全区域，显示总览。接口文档第 36 页将 6/7 定义为二级前侧/一级后侧，当前 AAR 的常量分别为 `AFTER_LEVEL1` 和 `BEFOR_LEVEL2`；通道未知时这两种以及未识别类型都显示总览。

按文档，图片、录像附件生成后主机会补报同一报警；带附件名的补报不触发切屏。档位和报警最终选中同一象限时沿用当前画面（包括首帧尚未到达时）；不同象限才切换，0～15 档位仍可关闭监控。

收到 BSD 时，`bsd_received` 记录原始告警时间、车速和附件是否存在。`bsd_route` 记录选画面的依据。通道无法识别且 `detailType=255` 时记录 `ignored reason=unmapped_detail_255`，保留当时的画面，等待主机确认这一类型的含义。

## 远程排查画面放大

在 Prod 包的「设置」页长按标题并输入调试密码，进入「调试设置 → 帮助与维护 → 摄像头预览」。打开「摄像头现场测试」里的「业务预览诊断」。普通开页沿用现网取流和显示方式，快照只对显式启用的测试预览采集。

- 默认「现网取流」按车机原有方式协商缓冲区。需要比较不同取流尺寸时，可单独开一轮「验证固定尺寸」，优先使用设备支持的 1280×720。
- 「立即打开业务预览」打开与业务相同的 Camera2 页面，可在总览和四个象限之间手动对照。「等待真实转向/报警」返回上一页，2 分钟内下一次实际转向、倒车或有效报警新开的业务预览才会绑定。H5、WS、手动打开和启动档位查询均不会消耗这次等待。一次只绑定一个页面，采集窗口最多 20 秒，关页即结束。
- 复现后可在现场测试页点「导出日志和业务预览快照」分享 ZIP，或在普通设置中选择「上传日志 → 日志和预览快照」。取用完整 ZIP。后台定时上传与「仅上传日志」只包含文本。

按以下顺序读取 ZIP 中的证据。

1. 在当天日志中找到 `gear_received`、`bsd_received` 或打开预览的指令，再看 `mapping`、`launch/switch/reuse`。跟踪同一 `page`，从 `evidence_armed` 取事件编号和 `streamId`。重复指令复用画面时从 `activeId` 回查已有预览。
2. 跟随 `streamId` 查看 `camera_geometry`、`capture_request`、`session_configured` 和 `stream_started`。`surface_attached` 中的 `buffer` 是 App 请求的尺寸，`capture_request` 中的缩放、裁剪、旋转值来自预览请求模板。空值表示未提供。`变换` 行记录 App 实际设置的纹理矩阵、视图缩放和显示区域。
3. 打开 `camera-preview/<事件编号>/`。新建流约 100 毫秒后若仍在等待首个纹理更新，额外尝试在 `opening/` 留存小集窗口当时显示的画面。`first/` 和 `later/` 两组分别在首个纹理更新后、约 800 毫秒后请求。`source.jpg` 取自相机输出 Surface，保留小集选择象限前的内容。`display.jpg` 取自小集窗口内预览区域，包含本次裁剪、黑边及应用内控件。每路各取最新可用缓冲，`metadata.txt` 记录请求和完成时间，两张图可能相差若干帧。窗口截图不包含其他 App 的页面。
4. 当 `source.jpg` 已是完整的单路画面，而 `display.jpg` 只有该路的一角，配合 `textureScale` 和象限列、行可以确认小集又裁了一次。如果输入是四宫格，对比目标格四周的叠字、标线等固定参照物即可验证显示范围。两组间只有输入内容变化时，可据此继续查海康输出。

如果回正、切换视角、Surface 销毁、像素复制失败或实际没有可读缓冲，查看 `CameraEvidence` 及对应目录的 `metadata.txt`。只读到一侧时仍保留该侧。缓存按事件保留最近 6 次，写入或打包时清理超过 24 小时的旧事件。

## 拿到实车日志后如何定位

测试结束后在设置页点「上传日志」，或从摄像头现场测试页导出本轮诊断。打开对应日期的 `xiaoji-YYYY-MM-DD.log`，搜 `CameraTrace`。先按测试时间找 `stage=gear_received` 或 `stage=bsd_received`，再跟同一 `id`。同一预览页内切换画面时 `page` 不变；`surface_attached` 或 `mode_applied` 中的 `streamId` 对应 Camera2 取流日志的 `id`。各 `elapsedMs` 从各自事件或取流开始计算。

| 文件里看到的阶段 | 可以判断什么 |
| --- | --- |
| 左右转无反应且档位码无法解析 | 查看 `gear_received` 的 `raw` 和 `rawLength`，并对照同一时刻的 `io_received`（主机线束编号及电平）和 `sdk_preview_changed`（SDK 原始值）。`query_failed errorCode=305` 表示主机不支持该查询命令。 |
| 没有回调 | 查常驻服务启动记录、`monitor_attached accepted=true`、`sdk_connected`、`sdk_disconnected`。缺少录像服务会有 `monitor_unavailable`。启动查询和实时推送分别记为 `gear_reply` 和 `gear_received`。SDK 的主机连接通知另记为 `sdk_host_connected`、`sdk_host_disconnected`，通知错误记为 `sdk_notification_failed`。 |
| 回调到了但画面不对 | 核对档位 `code` 或 BSD 的 `chanNo/detailType`，再看 `mapping` 的目标、实际模式、列和行（从 0 开始）。 |
| 告警到达但没切屏 | `reuse` 是同画面复用，沿 `activeId` 查已在显示的那一次；`ignored` 的 `reason` 区分附件补报、无效值或过期查询。 |
| 请求开页后未出现 | 查 `launch`、`attached`、`visibility`；`launch_timeout` 表示 5 秒内页面未接入，`page_blocked` 表示权限引导拦截。 |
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
