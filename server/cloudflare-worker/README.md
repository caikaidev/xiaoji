# 小集 Cloudflare WebSocket 服务

独立部署的 Worker，兼容 `docs/voice-websocket-protocol.md` v1。无需改客户端代码。讯飞唤醒/听写留在客户端，发送最终识别文本，不传 PCM；服务端返回动作，由客户端权限、白名单和当前轮次校验后执行。`say` 目前只展示，唤醒回应“在的”仍由客户端缓存的讯飞 TTS 播放。

## 方案

- OpenAI 兼容模型 API Key 仅保存于 CF Secret，不下发给客户端，不接受客户端上传 API Key。
- 客户端只配置 `wss://你的域名/ws?token=独立访问令牌`。Token 不是 OpenAI 兼容模型 Key，不能用于直接访问 上游模型服务。
- `MODE=mock`：不调用 上游模型服务，固定指令返回真实可执行动作；其他内容返回 Mock 文本。
- `MODE=openai`：Worker 调用配置的 OpenAI 兼容 Chat Completions 接口，将结果校验为协议 v1 后返回。每次独立请求，不保存多轮历史。
- 后续正式服务器保持路径/鉴权形式、协议字段和动作语义一致，客户端只替换完整 WS 地址。新增流式语音、音频上传、主动推送等能力仍需升级客户端，不能仅靠换地址实现。

## 通过 CF 控制台部署（无需本地命令）

1. 登录 https://dash.cloudflare.com/ ，进入 Workers & Pages，创建一个 Worker（可选择 Hello World），命名如 `xiaoji-voice` 并部署。
2. 打开编辑代码，将本目录 `worker.mjs` 的**全部内容**替换默认代码并部署。单文件无运行时依赖，不要复制 package.json 或测试文件。
3. 在 Settings → Variables and Secrets 添加以下配置，再部署使其生效：

| 名称 | 类型 | 初次测试值 |
| --- | --- | --- |
| `MODE` | 文本变量 | `mock` |
| `ACCESS_TOKEN` | Secret | 密码管理器生成的 32–256 位随机字母、数字、下划线或连字符；建议 64 位 |
| `OPENAI_API_KEY` | Secret | Mock 不需要；接真实模型时填写 上游模型服务 Key |
| `OPENAI_BASE_URL` | 文本变量 | API 根路径，例如 `https://api.openai.com/v1` 或 `https://你的网关/v1`；不填默认 OpenAI 官方地址 |
| `OPENAI_MODEL` | 文本变量 | 上游服务实际支持的模型 ID，原样传给 model 字段；允许包含 `/` |
| `OPENAI_JSON_MODE` | 文本变量，可选 | 默认 `true`，发送 response_format=json_object；上游不支持 JSON 模式时填 `false`，仍要求输出合法 JSON |

4. 确认 Worker 的 `workers.dev` 域名已启用，或绑定自己的域名。访问 `https://实际域名/health` 应返回 `{"ok":true,"protocol":1}`。这是部署存活检查，不代表鉴权或 OpenAI 兼容模型 已配好。
5. 在小集设置中启用 WebSocket，填入：

   ```text
   wss://xiaoji-voice.你的子域.workers.dev/ws?token=你刚设置的ACCESS_TOKEN
   ```

   不要打开不安全 ws 开关。Token 有效字符限定为上述字符，无需额外 URL 编码。地址本身具有访问权限，不要截图分享。Worker 拒绝带浏览器 Origin 的连接，浏览器在线 WS 测试站不适用，使用 App 测试。
6. 服务启动后，唤醒小集并说“你好”，应展示“Mock 服务已收到：你好”。再在前台说“打开视频二”“关闭视频”“打开微信”验证动作。应用未安装或摄像头不可用时，客户端原有提示仍生效。
7. Mock 通过后，在 CF 添加 `OPENAI_API_KEY`、`OPENAI_BASE_URL`、`OPENAI_MODEL`，将 `MODE` 改成 `openai` 并部署。App 点“重连”，使新连接进入新版本，然后测试自然语言；无需改地址或重新装 APK。

**不要把 OpenAI 兼容模型 Key 发到聊天或写进源码/WS URL。** 同样不要把 ACCESS_TOKEN 提交到仓库。已有 APK 若内置旧 OpenAI 兼容模型 Key，部署 Worker 不会自动移除它；不再需要直连回退时，应另行停止构建注入并轮换旧 Key。

## 从原 Gemini Worker 迁移

替换 worker.mjs 后，将 `MODE` 改为 `openai`，配置 `OPENAI_BASE_URL`、`OPENAI_MODEL` 和 Secret `OPENAI_API_KEY`。旧 `MODE=gemini` 不再支持，会返回 503；旧 GEMINI_API_KEY/GEMINI_MODEL 不读取，可删除。若暂时没有上游服务，保持 `MODE=mock` 即可。App 只需重连，WS 地址和 ACCESS_TOKEN 均可继续使用。

baseUrl 是接口前缀，Worker 自动追加 `/chat/completions`，不自动追加 `/v1`。尾部斜杠会去掉，自定义路径会保留；不要填写完整 `/chat/completions` 地址。仅允许 HTTPS，不接受 URL 内的账号、密码、query 或 fragment，并禁止上游重定向，避免 Key 被转发到其他地址。Key 和识别文本会发送给你配置的 baseUrl 对应服务，请仅填写可信服务。

请求包含 model、system/user messages、stream=false，以及默认的 response_format=json_object。不绑定 temperature、max_tokens 等各模型兼容性不同的可选参数。响应读取 choices[0].message.content，只接受 finish_reason=stop 的完整 JSON；拒绝截断、拒答、工具调用及未知动作。不调用 Responses API，不接收 SSE 流。

## Mock 可测试的动作

| 语音 | 响应 |
| --- | --- |
| 打开视频一/二/三/四（也支持 1–4） | camera.open，ch1–ch4 |
| 打开全景 / 打开摄像头 | camera.open，overview |
| 关闭视频 / 关闭摄像头 / 关闭预览 | camera.close |
| 打开高德地图/百度地图/微信/QQ音乐/设置 | launch_app |
| 打开百度 / 打开天气 | open_web |
| 打电话给张三 / 打电话给号码 | call：会进入真实拨号流程，保留客户端取消窗口，谨慎测试 |
| 其他文本 | reply，显示收到的文本 |

Mock 是固定短语匹配；自然表达由 OpenAI 兼容模型 模式处理。不假定左右摄像头与通道对应关系。

## 连接、安全与限制

- WebSocket 使用平台协议 Ping/Pong，兼容客户端 OkHttp 30 秒 Ping，不需要另加 JSON 心跳。
- 单连接每分钟最多 20 条消息，最多记录 256 个请求 ID；重复 ID 不重放、不再次调用上游。一次只处理一个请求，其他新 ID 返回 BUSY。
- 请求最大 32 KiB，文本最多 4000 UTF-16 单位。OpenAI 兼容模型 响应读取最大 64 KiB，最终动作有严格白名单和字段长度校验。
- OpenAI 兼容模型 请求 9 秒超时，给客户端 12 秒等待留出余量；不自动重试。异常只返回通用错误，不回传上游响应或密钥。慢网络仍可能触发客户端超时。
- 断线取消进行中的上游请求，但不能保证 上游模型服务 未开始计费。每条连接最长 30 分钟，之后正常关闭由客户端重连并重新鉴权。CF 发布/维护也可能导致断线。
- 去重/限流只在单连接内，不是全局配额；跨连接不缓存结果，客户端已有“不自动重发”策略。适合个人联调，开放多人使用前需增加账号鉴权、跨连接限流和额度控制。
- Token 泄露会允许别人借用服务调用 OpenAI 兼容模型，需更换 ACCESS_TOKEN，并让 App 更新地址。旧连接可能存活到关闭/最长会话到期；若需立刻停用，应停用服务并轮换上游 Key。不要将限流视作泄露后的费用保障。
- 代码不记录请求、语音、回复或密钥。Wrangler 配置默认关闭 observability；控制台部署时检查 Settings → Observability/Logs，避免采集含 token 的完整 URL。平台、代理或自建日志仍可能记录 URL，因此这是一种兼容现有 App 的个人测试鉴权；也支持 Authorization: Bearer 供未来客户端使用。
- WSS 加密传输，CF 仍能处理明文；Secret 防止源码/前端泄露，不代表对拥有 Worker 修改权限的管理员保密。
- `/health` 不检测 上游模型服务 可达性。真实 OpenAI 兼容模型 可用性受账户权限、地区、模型和额度影响，需要实际部署验证。

## 本地开发与命令行部署

需 Node.js 22 或更新版本。在本目录运行：

```sh
npm ci
npm test
npx wrangler login
npx wrangler secret put ACCESS_TOKEN
npm run deploy
```

OpenAI 兼容模型 模式：先在 `wrangler.jsonc` 的 vars 增加 `OPENAI_BASE_URL`、`OPENAI_MODEL` 并将 `MODE` 改为 `openai`，运行 `npx wrangler secret put OPENAI_API_KEY`，再部署。密钥不要填进 vars。
本地开发可在忽略的 `.dev.vars` 中填写 ACCESS_TOKEN 等配置后运行 `npm run dev`；仅本地开发使用 ws，正式服务用 wss。
控制台编辑与 Wrangler 部署二选一维护，避免下一次 CLI 部署覆盖控制台变量配置。

## 验收与排障

- 401：Token 不匹配或使用了带 Origin 的浏览器连接；改正地址后手动重连。
- 503：缺少 Secret、Token 格式错误、MODE 拼错或 OpenAI 兼容模型 模型配置缺失。
- 连接成功但 OpenAI 兼容模型 失败：检查 Key、模型 ID、账户地区/额度和上游耗时；禁止用打印 Key/完整请求排查。
- 1008 关闭：协议错误、二进制消息或单连接限流；客户端可能进入 BLOCKED，纠正后手动重连。
- 测试断网后恢复、重新唤醒、关闭面板、切换地址，确保旧响应不执行；有地址但服务故障时不悄悄回退本地 OpenAI 兼容模型。
- 自动化覆盖真实 workerd WS 升级/回包，以及纯逻辑鉴权配置、协议、白名单、上游适配、去重、忙碌、取消和错误。测试不访问真实 上游模型服务，也不等于 Android 真机/CF 线上验收。

参考：
- https://developers.cloudflare.com/workers/get-started/dashboard/
- https://developers.cloudflare.com/workers/configuration/secrets/
- https://developers.cloudflare.com/workers/examples/websockets/
- https://developers.openai.com/api/reference/resources/chat
