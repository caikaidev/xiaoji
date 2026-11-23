# 海康车载摄像头

联调包「设置 → 海康摄像头」进入现场测试页，业务指令经 `CameraPreviewController` 打开 `HikCameraActivity`，参考 uniapp 版 `hik-video-player` 的实测结论用原生重写。

交付 APK 前按 [海康摄像头现场测试流程](hik-camera-test-plan.md) 执行，记录通道查询、真实画面、位置映射和生命周期恢复结果。

## 取流链路

画面来自平板本机预装的海康服务 `com.hikauto.device.server`（HDS），SDK（`app/libs/hiksdk.aar`，包名 `com.hikauto.sdk`）内部 bindService，**不走网络、不走 RTSP**，所以只能在海康车载终端（AE-AC4204 等）上出画面。

```
HikCameraManager.init(appContext)           // 进程内只绑定一次
registerCameraListener(listener)            // 帧回调：HardwareBuffer / Bitmap
selectCamera("Camera01")                    // 只有 Camera01 有数据
SurfaceView.surfaceChanged -> setSurface()  // 业务预览在每个 Surface 首次有效尺寸时提交
```

SDK 在绑定成功前收到的调用会缓存，绑定成功后统一下发。

## 显示

原适配样机输出 960×480，11/23 车机回调为 1280×720。业务预览按 2×2 合成帧处理：总览显示整帧，视频1~4 用 ImageView 的 Matrix 放大对应象限（左上 / 右上 / 左下 / 右下），见 `CameraMode`。

## 来自 uniapp 版的踩坑结论

- RTSP（设备 7000 端口）不响应，不要用；
- `selectCamera("Camera02~04")` 没有有效帧，只选 Camera01 再裁剪；
- `setSurface` 重复调用会让 HDS 重启 EVS 会话导致黑屏；
- SurfaceView 不能 GONE（surface 销毁后推流中断），业务预览保持 Surface 在原位，叠加 ImageView；现场可在同一会话点「看底层直显」；
- 不调 `setCameraParams`：缺字段会把 HDS 进程搞崩；
- 帧回调节流到约 15fps，否则 UI 卡死。

## 真机排查（没有 adb）

- 左上角实时显示帧率、帧数、摄像头状态和 SDK 内部状态（`bind` 服务是否绑定，`session` Surface 是否交给 HDS）；
- 「日志」展开页面日志面板；超过 5s / 15s / 60s 没有帧会自动打出排查提示；
- 「摄像头检测」调用当前 AAR 的 `HikRecordMediaManager.queryAllCameraStatus()`，展示 SDK 返回记录数、不同通道号数量、名称和原始连接/录像状态；查询快照包含在导出中。该查询依赖独立的 `com.hikauto.record` 服务，不代表 HDS 预览成功，也不能直接等同物理在线数量；
- 「导出」通过系统分享发出：本进程 Logcat（含 SDK 自己的日志）、状态快照、当前画面截图、当天文件日志。

上述 Camera01、960x480、四宫格以及 Camera02~04/RTSP 不可用的结论来自项目已有适配经验，不是所有海康设备或固件的通用规格。当前 AAR 还包含 `queryRtspInfo()`、`setPreviewChannel()` 等接口，但未验证目标车机是否支持，交付测试不自动调用或切换它们。

## 兼容性

SDK 声明 minSdk 30，小集保持 minSdk 26（manifest 里 `tools:overrideLibrary`），低于 Android 11 进入页面时提示不支持。
