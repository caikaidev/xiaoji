# 测试日志压缩上传

本入口仅用于测试阶段。摄像头页与语音诊断页保留原来的「导出」，新增「上传测试日志」。手动确认后上传，成功返回可复制报告编号。此 Cloudflare 入口没有自动上传、下载接口或自动删除；日志保留到维护人员在 Cloudflare 后台手动删除。业务服务器的按需自动上传见下节，两者使用独立接口和配置。

## 业务服务器按需上传

`XiaojiService` 启动后立即检查一次，之后每轮结束等待五分钟再检查。重复启动服务不增加轮询，停止服务会取消轮询和正在执行的 HTTP 请求；失败后等待下一轮重新检查，不立即重发 POST。系统挂起或服务未运行时，不保证五分钟精确执行。

- 地址来自 `BuildConfig.HTTP_URL`（`xiaoji.http.url`），与当前登录、定位接口一致。
- `POST /app-api/app/checkUploadLog` 发送 JSON：`type="app"`、`equipCode=ANDROID_ID`、`timestamp=Unix 毫秒`、`version=VERSION_NAME`。HTTP 成功且 `code=0` 时读取 `data.upload`，仅字符串 `"1"` 触发上传，`"0"` 跳过，其他响应视为本轮失败。
- `POST /app-api/app/uploadLog` 发送 multipart：`data` 为同结构的 JSON 字符串（上传时生成时间戳），`file` 为 `application/zip` 日志快照。必须同时 HTTP 成功、业务 `code=0` 才记为上传成功，`data=null` 合法。
- 范围为 foundation 当前保留的每日文本日志（默认最近三天），ZIP 保存各文件原文，不包含图片、录音或单独的 SDK 日志文件。自动上传不受 Cloudflare 测试入口的 `LOG_UPLOAD_ENABLED` 开关控制。

快照在日志写线程刷新缓冲后固定文件句柄和字节长度，再由上传线程读取固定范围生成 ZIP。后续追加继续写入原文件，跨天删除也不影响已打开的旧文件。ZIP 位于应用缓存 `server-log-upload/`，上传期间内容和长度固定；成功、失败或取消后删除临时 ZIP，原始日志只按原有保留策略清理。进程被强制杀死可能留下缓存文件，可通过清理应用缓存移除。

本地模拟服务器与 JVM 单测覆盖 JSON/multipart 字段、HTTP/业务异常、五分钟间隔、启停和重启互斥、快照后追加及跨天删除；真机联调需确认服务端支持 ZIP、`upload="1"` 后文件正常解压，以及断网和后台运行时的实际表现。

## 已配置的两个 Secret

- GitHub Actions Secret `XIAOJI_LOG_UPLOAD_TOKEN`。
- 现有 WS Worker Secret `LOG_UPLOAD_TOKEN`。
- 两者必须是同一个 `openssl rand -hex 32` 生成的 64 位十六进制字符串，不能用 CF 管理 API Token，也不复用 WS 的 ACCESS_TOKEN。

## 还需要的部署配置

GitHub 仓库 Settings → Secrets and variables → Actions → Variables：

| 名称 | 值 |
| --- | --- |
| XIAOJI_LOG_UPLOAD_ENABLED | true |
| XIAOJI_LOG_UPLOAD_URL | https://现有Worker域名/logs/upload |

未配置开关时默认关闭并不注入 Token。测试用 Release APK 同样受这个独立开关控制，与 BuildConfig.DEBUG 无关。上传地址必须为 HTTPS，固定 /logs/upload，不允许 query、fragment 或用户名密码。不会从可修改的 WS 地址推导目标，避免泄露上传 Token。配置改变后需要重新构建 APK。

CF 端在同一个 WS Worker 上新增：

1. 创建私有 R2 Bucket `xiaoji-test-logs`，不启用 r2.dev 公开访问和公开域名，不配置自动删除规则。
2. R2 绑定 `LOG_BUCKET` → 上面的 Bucket。
3. 部署仓库 `server/cloudflare-worker/worker.mjs`，同时应用 wrangler.jsonc 中的 `LogUploadGate` SQLite Durable Object migration 和 `LOG_UPLOAD_GATE` 绑定。不能只在控制台粘贴代码而漏掉 migration/绑定。
4. 设置变量 `LOG_UPLOAD_ENABLED=true`；已有 `LOG_UPLOAD_TOKEN` Secret 保持。
5. 保留线上已有 ACCESS_TOKEN、MODE、OPENAI_BASE_URL、OPENAI_MODEL、OPENAI_API_KEY 等 WS 配置和自定义域名。仓库默认 MODE=mock 不一定与线上一致。

建议在已有 Worker 对应项目中合入新增配置后部署。使用本仓库 Wrangler 配置时，先核对 name/bucket/migrations，与线上不同则修改，并保留原有 migration。部署时使用 `npx wrangler deploy --keep-vars --name 实际Worker名称` 保留线上变量，然后在控制台核对 LOG_UPLOAD_ENABLED。不要把示例 name 当成真实 Worker 名，也不要覆盖线上额外修复。当前 CI 只测试和 dry-run，不自动部署 CF。

## 接口与保护

POST /logs/upload，Authorization: Bearer <日志专用Token>，Content-Type: application/zip，Content-Length 为真实 ZIP 字节数。成功 HTTP 201 返回 {code: "UPLOADED", reportId: "UUID"}。不支持 query Token、跨域网页上传、列表、下载、覆盖或删除。

- 先鉴权，再读取上传内容。
- 最大 20 MiB；检查声明长度、流的实际长度以及 ZIP 本地文件头签名。不会解压、不校验全部 ZIP 结构、不执行文件，不能把签名检查当杀毒。
- 流式写入 R2，不整包加载 Worker 内存。90 秒流传输超时；失败尝试清除残留，底层存储不可用时仍需后台核对。
- 一个持久化全局配额对象，每个 UTC 固定分钟窗口最多 5 次、UTC 日最多 100 次受理尝试；失败也消耗额度。跨节点/重启不会重置已保存计数。分钟窗口边界可能短时出现两倍速率；不宣称滑动窗口限制。
- 为控制测试阶段并发资源，一次只接收一份上传，其他返回 429；客户端不自动重试，避免 POST 重复存储。网络中断可能已完成存储，再手动上传会生成新编号。
- 鉴权失败 401、格式错误 415、缺长度 411、超限 413、限流 429、开关/绑定缺失 503。上传 Token 没有下载/删除权限。
- 服务端存放为 `logs/YYYY-MM-DD/UUID.zip`，日期为 UTC；只返回编号，不暴露公开 URL。

## 日志范围与脱敏

摄像头：现有状态/页面日志、当前进程 Logcat、当天文件日志，每个文件取尾部最多 2 MiB，不带截图。
语音诊断：复用现有安全导出（状态、最近事件和持久化诊断片段），不带音频。
额外记录版本、构建 ID、commit 与构建时间。

上传前过滤已知构建密钥、WS token、Bearer、常见密码/API key/token 字段及完整 HTTP/WS URL；原始本地导出保持不变。脱敏不能保证消除所有业务隐私，确认提示已说明；图片/录音一律不上传。解压前文本合计上限 12 MiB，ZIP 上限 20 MiB；上传临时 ZIP 在完成/失败后删除。崩溃可能留下 cache 临时文件，可清理应用缓存。

## 验收

1. 配置 Variables 后重新构建 Release，两个页面都出现上传按钮。
2. CF 上先用错误 Token 验证 401；缺绑定/开关时返回 503，原 /health 和 WS 功能正常。
3. App 上传后得到报告编号；R2 搜索编号，下载解压检查状态、构建 ID 和日志，确认无密钥/截图/音频。
4. 连续受理 5 次后同分钟再试返回 429；跨分钟允许恢复，当日最多 100 次。
5. 上传中断、断网、错误地址、错误 Token 均给出提示，导出仍可用。
6. 维护人员在 R2 中按日期目录或编号手动删除。

测试结束：先 CF 设置 LOG_UPLOAD_ENABLED=false 或撤销 LOG_UPLOAD_TOKEN，旧 APK 即失效；GitHub Variable 设为 false，再构建隐藏按钮并不写入 Token；最终可移除上传代码、Bucket、绑定与配额对象。

本仓库的自动化测试覆盖 Worker 鉴权、存储、拒绝、配额、原 WS 协议回归，以及 Android 归档脱敏/非法条目。Cloudflare 线上绑定与海康车机上传需要实际部署后联调。
