# 日志上传

`XiaojiService` 启动后立即检查一次，之后每轮结束等待五分钟再检查。重复启动服务不增加轮询，停止服务会取消轮询和正在执行的 HTTP 请求；失败后等待下一轮重新检查，不立即重发 POST。系统挂起或服务未运行时，不保证五分钟精确执行。

- 地址来自 `BuildConfig.HTTP_URL`（`xiaoji.http.url`），与当前登录、定位接口一致。
- `POST /app-api/app/checkUploadLog` 发送 JSON：`type="app"`、`equipCode=ANDROID_ID`、`timestamp=Unix 毫秒`、`version=VERSION_NAME`。HTTP 成功且 `code=0` 时读取 `data.upload`，仅字符串 `"1"` 触发上传，`"0"` 跳过，其他响应视为本轮失败。
- `POST /app-api/app/uploadLog` 发送 multipart：`data` 为同结构的 JSON 字符串（上传时生成时间戳），`file` 为 `application/zip` 日志快照。必须同时 HTTP 成功、业务 `code=0` 才记为上传成功，`data=null` 合法。
- 默认上传 foundation 当前保留的每日文本日志（最近三天），ZIP 保留各文件原文。只有在摄像头现场测试页开启「业务预览诊断」才会采样。「日志和预览快照」附带最近的诊断样本，路径为 `camera-preview/<事件编号>/`，其中 `opening/`、`first/`、`later/` 按实际采集情况包含取样信息和 JPEG。定时上传和「仅上传日志」沿用纯文本 ZIP。现场操作与判读步骤见[海康摄像头](hik-camera.md#远程排查画面放大)。

快照在日志写线程刷新缓冲后固定文件句柄和字节长度，再由上传线程读取固定范围生成 ZIP。后续追加继续写入原文件，跨天删除也不影响已打开的旧文件。ZIP 位于应用缓存 `server-log-upload/`，上传期间内容和长度固定；成功、失败或取消后删除临时 ZIP，原始日志只按原有保留策略清理。进程被强制杀死可能留下缓存文件，可通过清理应用缓存移除。

本地模拟服务器与 JVM 单测覆盖 JSON/multipart 字段、HTTP/业务异常、五分钟间隔、启停和重启互斥、快照后追加及跨天删除；真机联调需确认服务端支持 ZIP、`upload="1"` 后文件正常解压，以及断网和后台运行时的实际表现。

旧 Cloudflare 手动上传入口已移除，App 统一使用上述业务接口；诊断页与摄像头页保留本地导出。

仓库中的 CF 上传路由、R2 绑定和配额逻辑已移除。Wrangler 保留原迁移历史并追加 LogUploadGate 删除迁移，遵循 [Cloudflare 迁移规则](https://developers.cloudflare.com/durable-objects/reference/durable-object-class-migrations-legacy/)。部署时会删除旧配额对象；R2 历史日志不在本次清理范围。
