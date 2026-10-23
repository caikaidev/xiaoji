# Xiaoji 双向 Bridge v1 与车况通道边界

## 架构结论

**已确认：转向/倒车指令在后台或锁屏也必须响应。不能把 H5 WebSocket 当作唯一车况通道。**

- 服务端负责转向/倒车优先级、恢复策略、车辆通道映射，推送明确的预览指令。
- Native 常驻层负责连接保活/重连、鉴权、去重、过期检查及设备操作；后台拉起页面还需设备系统授权和实测。
- H5 负责 UI、手动操作、业务展示；通过 Bridge 调用同一个 Native 设备执行器，不直接操作海康 SDK。
- 语音唤醒、录音、识别保留在 Native。识别文本可以交给 H5 展示；后台业务执行不能等待 H5 就绪。

```mermaid
flowchart TD
    S[服务端策略] --> W[Native 车况连接：待接入]
    W --> C[共用相机执行器]
    H[H5 界面] <--> B[双向 Bridge]
    B --> C
    V[原生语音识别] --> N[当前原生处理器]
    V --> B
    C --> K[海康预览]
```

本次**未接真实 WebSocket**：地址、鉴权、心跳/重连约定、服务端消息格式和通道映射尚未提供。`app.getState.backgroundVehicleChannel` 明确返回 `not_configured`。当前相机公共入口可供后续原生 WS 适配器复用，但不能据此宣称后台车况闭环已经完成。

依据：[WebView 生命周期/JavaScript 接口](https://developer.android.com/reference/android/webkit/WebView)、[Android 进程生命周期](https://developer.android.com/guide/components/activities/process-lifecycle)、[后台启动 Activity 限制](https://developer.android.com/guide/components/activities/background-starts)。`WebView.onPause()` 不等于停止所有 JS，但这也不是后台连接与执行时限的可靠性保证。

## 传输层与接入

H5 → Native：`window.XiaojiNative.postMessage(JSON.stringify(message))`。Native → H5：在主线程调用固定 `XiaojiBridge._receive(message)`。所有数据进行 JSON 编码，不接受任意回调代码、Intent 或文件路径。

页面加载顺序：

```html
<script src="xiaoji-bridge.js" defer></script>
<script src="app.js" defer></script>
```

```javascript
const off = XiaojiBridge.on('camera.stateChanged', state => renderPreviewStatus(state));
const capabilities = await XiaojiBridge.ready();
await XiaojiBridge.call('camera.open', { mode: 'ch2' });
await XiaojiBridge.call('camera.close');
off();

// H5 向 Native 提供新方法；当前内置 bridge.ping 用于双向连通测试。
const unregister = XiaojiBridge.handle('h5.getBusinessState', async () => ({ page: 'home' }));
```

Native 新增能力使用 `BridgeSession.register(method, handler)`；调用 H5 使用 `BridgeSession.request(method, params, timeoutMs, callback)`；通知 H5 使用 `event(name, data)`。Android 相关授权、前后台判断和参数校验放在宿主能力处理器，不放进 JSON 解析层。注册/调用/回调均在主线程串行进行；耗时工作自行切线程，再回主线程完成回调。

## 消息格式

| 字段 | 含义 |
| --- | --- |
| `v` | 整数协议版本，本版固定 `1` |
| `type` | `request` / `response` / `event` |
| `sessionId` | Native 为每次页面导航生成的 UUID；握手请求可为空，其余必须匹配 |
| `id` | 请求/响应关联 ID；H5 使用递增 `h5:1`，Native 使用递增 `native:1` |
| `method` / `params` | 请求的方法名和 JSON 对象参数 |
| `ok` / `result` / `error` | 响应成功标志；成功带对象 `result`，失败带 `{code,message}` |
| `event` / `data` | 事件名与对象数据，无请求 ID、无自动 ACK |

```json
{"v":1,"type":"request","sessionId":"<session>","id":"h5:2","method":"camera.open","params":{"mode":"ch2"}}
```

```json
{"v":1,"type":"response","sessionId":"<session>","id":"h5:2","ok":true,"result":{"accepted":true,"state":{"phase":"opening","mode":"ch2","visible":false,"frameReady":false,"error":null}}}
```

```json
{"v":1,"type":"event","sessionId":"<session>","event":"camera.stateChanged","data":{"phase":"open","mode":"ch2","visible":true,"frameReady":true,"error":null}}
```

- `bridge.ready` 返回 sessionId、协议版本、可调用方法及大小/并发上限。先安装事件监听，再握手，以接收初始状态快照。
- 默认 RPC 超时 5 秒，H5 可在 `call` 第三个参数传 `{timeoutMs}`（100～30000ms）。Native 未完成入站请求最长保留 30 秒。超时不代表操作已撤销；不自动重试有副作用的请求。
- 每条消息最大 32768 个字符串字符，每方向最多 32 个未完成请求。最近 64 个完成响应缓存；重复 ID/相同请求复用结果，不重新执行。缓存淘汰后的旧序号仍拒绝执行；H5 → Native 同 ID 不同请求返回 `DUPLICATE_ID`。
- 同一方向的请求编号必须按发送顺序递增；不能并行使用多个独立计数器。响应可以乱序返回，由 ID 关联。
- 页面导航使旧 session 失效，清理待回调请求；旧页异步结果和旧会话响应丢弃。旧 DOM 销毁会使 JS 状态重建，设置页往返不会重新握手。
- 事件用于展示/状态同步，不保证持久投递或逐条回放。未就绪期间不堆积相机控制指令；握手后发送当前相机快照与最新语音快照。需要明确完成语义的调用使用 RPC，不把普通事件当作可靠命令队列。
- 典型错误：`BRIDGE_UNAVAILABLE`、`UNSUPPORTED_VERSION`、`INVALID_MESSAGE`、`INVALID_PARAMS`、`NOT_READY`、`SESSION_EXPIRED`、`METHOD_NOT_FOUND`、`NOT_FOREGROUND`、`BUSY`、`TIMEOUT`、`PAGE_UNLOADED`、`STALE_REQUEST`、`DUPLICATE_ID`、`PAYLOAD_TOO_LARGE`、`INTERNAL_ERROR`。

## 当前方法与事件

| 方向 | 名称 | 行为 |
| --- | --- | --- |
| H5 → Native | `bridge.ready` | 握手与能力发现，SDK 自动执行 |
| 双向 | `bridge.ping` | 返回 pong |
| H5 → Native → H5 | `bridge.pingH5` | Native 发起 RPC 调用 H5 的 bridge.ping，回传结果 |
| H5 → Native | `app.getState` | 首页可见性、语音处理方、相机状态、车况连接状态 |
| H5 → Native | `settings.open` | 首页可见时打开原生设置 |
| H5 → Native | `camera.open` | `mode` 必填：overview/ch1/ch2/ch3/ch4；重复调用复用页面并切换模式 |
| H5 → Native | `camera.close` | 请求关闭预览；已关闭时无副作用 |
| H5 → Native | `camera.getState` | 查询预览状态 |
| Native → H5 事件 | `app.state` | 握手完成后的当前状态 |
| Native → H5 事件 | `app.visibilityChanged` | 首页可见性变化 |
| Native → H5 事件 | `camera.stateChanged` | 页面状态、通道、可见性、是否收到帧、错误 |
| Native → H5 事件 | `voice.recognized` | 识别文本、eventId、时间及处理归属 |

旧的 `window.XiaojiNative.openSettings()` 保留兼容；新代码使用 Promise API。

## 摄像头语义

当前海康只提供四合一帧，ch1/ch2/ch3/ch4 是四个象限，**不代表已确认的左/右/前/后**。本次不做方向映射。

`accepted` 仅表示指令被接收；`phase=open` 表示预览 Activity 已建立；`visible=true` 表示 Activity 处于 resumed；`frameReady=true` 表示本次页面已收到可显示的视频帧，不是持续视频健康证明。不能用 accepted 替代出图验收。

共用 `CameraPreviewController` / `CameraPreviewSession` 处理：

- 连续打开不重复建立 Activity；打开过程中的模式变化以最后收到的模式为准。
- 打开尚未完成就关闭，迟到的页面直接结束，不初始化 SDK。
- 关闭中收到新 open 返回 BUSY；等待 closed 后重新下发当前有效意图。
- 5 秒未建立页面报 `LAUNCH_TIMEOUT`；旧 token 的迟到页面不会覆盖新会话。
- 用户退出或页面销毁发送 closed；切换模式只调整原来的象限展示，不重建 SDK。
- 配置变化由现有 manifest 的 configChanges 覆盖；进程死亡/未覆盖的 Activity 重建不自动重放旧车况指令，需新通道恢复时同步最新状态。

H5 手动操作只允许首页或预览可见且未锁屏。预览覆盖 H5 后，已有 H5 仍可请求切换/关闭；不把这一点扩展成后台可靠性承诺。真正的后台车况入口将走 Native 连接与受控展示方案，不绕过 Bridge 的限制。

服务端正式协议还需确定：commandId、车辆/会话标识、严格递增序号、有效期与时钟误差处理、断线后的当前状态快照、ACK 阶段、通道映射和优先级。重连时不得回放已过期的转向/倒车瞬时指令。H5 与 Native 不应各持一条重复执行相同车况命令的连接。

## 语音处理归属

`VoiceRecognitionEvents.forwardingTo(Assistant)` 只在原有识别处理入口旁发布事件，随后仍调用一次现有 Assistant；不改 VoiceController/讯飞生命周期。相同文本的两次识别有不同 eventId，不会被当作同一条。

事件中的 `handledBy=native`、`actionable=false` 表示**观察事件**，H5 不应再将它作为指令执行。握手重发的最新识别带 `replayed=true`，更不能触发动作。没有 H5 时语音处理照常运行，事件不是持久消息队列。

若下一阶段将 LLM/策略移交 H5 或服务端，必须先引入明确的处理权切换与幂等 commandId。不能先同时发给两边、超时后再执行一次原生动作。鉴于后台要求，建议最终语音业务也由 Native 与服务端的稳定通道完成，H5 展示状态；前台专属的 H5 策略可另行通过双向 RPC 接入。

Mock 的「打开、切换并自动关闭」按钮会请求总览、约 2 秒后切换 ch2、再约 2 秒后关闭，用于验证原生预览覆盖 H5 时的 Bridge 控制。计时只用于联调，不是车况时限保证。

## 信任边界与验证

- 仍仅本地可信页面注入 Bridge；远程模式不注入，不能因“内部 H5”就跳过来源、子 frame、脚本供应链与域名校验。
- 固定资源白名单增加 xiaoji-bridge.js；原网络/file/content/iframe/CSP 限制保持。
- 7 项 Node SDK 测试：`node --test scripts/tests/bridge.test.cjs`，覆盖握手、20 次调用、超时、错误、旧会话、订阅取消、反向 RPC、重复请求、卸载和超限消息。
- 新增 JVM 协议与相机状态测试，随 `./gradlew test` 执行。
- 必须在 Android 14/16 海康设备验证：真实 Bridge 双向调用、release 混淆、切换相机不重建、预览覆盖 H5 后关闭、快速 open/close、无帧/启动失败、真实语音事件、后台/锁屏行为。Node/JVM 测试不能替代这些验收。
