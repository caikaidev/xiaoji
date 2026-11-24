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

小集常驻服务在装有 `com.hikauto.record` 的车机上订阅 `onGearChange`，启动及服务重连时通过 `queryGearState` 恢复当前状态。0～15 关闭正在打开或已打开的业务预览，16 全屏后视、17 全屏左视、18 全屏右视。方向沿用上表及本机标定；未配置的方向会关闭上一画面并提示标定。实车可在驻车条件下核对各方向，再测试方向间直接切换及恢复前进档。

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
