# Xiaoji 双向 Bridge v1 与车况通道边界

## 架构结论

**已确认：转向/倒车指令在后台或锁屏也必须响应。不能把 H5 WebSocket 当作唯一车况通道。**

- 服务端负责转向/倒车优先级、恢复策略、车辆通道映射，推送明确的预览指令。
- Native 常驻层负责连接保活/重连、鉴权、去重、过期检查及设备操作；后台拉起页面还需设备系统授权和实测。
- H5 负责 UI、手动操作、业务展示；通过 Bridge 调用同一个 Native 设备执行器，不直接操作海康 SDK。
- 语音唤醒、录音、识别保留在 Native。语音交互在唤醒后恢复首页，通过 Native WS 获取服务器决策；转向/倒车等后台车况执行不能等待 H5。

```mermaid
flowchart TD
    S[服务端策略] --> W[Native 车况连接：待接入]
    W --> C[共用相机执行器]
    H[H5 界面] <--> B[双向 Bridge]
    B --> C
    V[原生语音识别] --> B
    B --> N[H5 只展示语音状态]
    C --> K[海康预览]
```

语音已接入 Native WebSocket；后台车况主动推送尚未接入。`app.getState.backgroundVehicleChannel` 明确返回 `not_configured`。当前相机公共入口可供后续原生 WS 适配器复用，但不能据此宣称后台车况闭环已经完成。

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
| H5 → Native | `camera.open` | `mode` 必填：overview/ch1/ch2/ch3/ch4 或 front/behind/left/right；重复调用复用页面并切换模式 |
| H5 → Native | `camera.close` | 请求关闭预览；已关闭时无副作用 |
| H5 → Native | `camera.getState` | 查询预览状态 |
| Native → H5 事件 | `app.state` | 握手完成后的当前状态 |
| Native → H5 事件 | `app.visibilityChanged` | 首页可见性变化 |
| Native → H5 事件 | `camera.stateChanged` | 页面状态、通道、可见性、是否收到帧、错误 |
| Native → H5 事件 | `voice.recognized` | 识别文本、eventId、时间及处理归属 |

旧的 `window.XiaojiNative.openSettings()` 保留兼容；新代码使用 Promise API。

## 摄像头语义

H5 和业务 WS 共用[车机方位映射](hik-camera.md)。状态中的 mode 使用 overview/ch1/ch2/ch3/ch4；ch3 表示左下象限。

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

所有识别文本由 Native ServerVoiceHandler 通过 WS 发往服务器。H5 不接收 voice.handle 决策请求，也不能委托客户端模型。voice.ready 保留为空操作以兼容旧页面握手，不影响请求处理。

- voice.state：当前轮次状态与回复，握手时同步快照，仅用于展示。
- voice.recognized：只读识别事件，actionable=false，不得再次执行。
- voice.cancel：取消当前轮次与未完成的服务器请求。
- app.getState：voiceOwner=native、voiceBackend=websocket；voiceConfigured 表示是否填写地址。

唤醒仍请求恢复本地首页，但请求不等待网页就绪；远程无 Bridge 时使用原生浮层。摄像头执行仍要求首页或预览可见且设备未锁屏。未配置服务器时提示配置，不使用 H5 决策兜底。

H5 手动摄像头按钮、双向 Bridge 和页面信任规则保持不变。Mock 的自动切换演示仅用于联调。

## 信任边界与验证

- 仍仅本地可信页面注入 Bridge；远程模式不注入，不能因“内部 H5”就跳过来源、子 frame、脚本供应链与域名校验。
- 固定资源白名单增加 xiaoji-bridge.js；原网络/file/content/iframe/CSP 限制保持。
- 8 项 Node SDK/Mock 测试：`node --test scripts/tests/bridge.test.cjs`，覆盖握手、20 次调用、超时、错误、旧会话、订阅取消、反向 RPC、重复请求、卸载和超限消息。
- 新增 JVM 协议与相机状态测试，随 `./gradlew test` 执行。
- 必须在 Android 14/16 海康设备验证：真实 Bridge 双向调用、release 混淆、切换相机不重建、预览覆盖 H5 后关闭、快速 open/close、无帧/启动失败、真实语音事件、后台/锁屏行为。Node/JVM 测试不能替代这些验收。

### 语音恢复验收补充（Android 14 / 16，均待真机）

1. 首页前台唤醒；切其他 App 后唤醒；设置/预览页中唤醒：识别继续，恢复同一首页，不重复创建 WebView。
2. 销毁首页后唤醒，识别先于 H5 ready 完成：WS 请求仍正常发送，不等待网页、不因重建重发。
3. 无后台拉起权限/锁屏：检查通知引导；摄像头动作不能绕过可见性与锁屏检查。
4. 处理期间取消、再次唤醒或修改服务器配置：旧结果不执行；相同文本的新轮次可独立处理。
5. 杀死 WebView renderer：不取消或重发 WS 请求；重建后只恢复状态展示，不执行历史动作。
6. 服务端摄像头/App/电话动作；电话延迟期间取消；相机真实出帧及权限拒绝仍单独验收。

## 网页 URL 打开原生页面

本地首页、自定义远程首页及指令打开的内嵌网页，均支持在当前窗口跳转到 `xiaoji://settings`，打开原生设置。无需接入 JSBridge；远程网页仍不注入 Bridge。

```html
<a href="xiaoji://settings">打开小集设置</a>
```

也可以在按钮事件中执行：

```javascript
window.location.href = 'xiaoji://settings';
```

- 使用当前窗口（默认 `_self`），不使用 `target="_blank"`、`window.open` 或 iframe。
- 只处理主 frame 导航；消费链接后保留当前网页，设置页返回后继续浏览。
- 当前登记地址为 `xiaoji://settings`，允许尾部一个 `/`，协议和页面名忽略大小写。不接受查询参数、fragment、用户信息、端口或额外路径。
- 未登记或格式不正确的 `xiaoji:` 地址被消费并提示，不加载到 WebView，也不交给外部 App。iframe 内的此类导航静默拦截。
- 这是 App 内 WebView 路由，不注册 Android 系统 deep link，不能从外部浏览器直接拉起。
- 扩展页面时，在 `NativePageRoute` 登记目的地与地址，并在 `NativePageNavigator` 添加明确的 Activity 映射；禁止把 URL 中的类名或 Intent 直接执行。

验收：自定义 H5 点击链接和按钮跳转 → 设置 → 返回，原网页及历史保留；分别测试首页和内嵌网页；未知路由提示、iframe 不跳转，原生底部设置入口仍可使用。Android 14/16 真机验证待执行。
