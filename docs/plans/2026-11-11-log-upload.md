# 服务端按需日志上传实施计划

**目标：** 常驻服务启动后立即检查一次，此后每轮结束等待五分钟，再调用 `POST /app-api/app/checkUploadLog`；服务端要求上传时调用 `POST /app-api/app/uploadLog`。

**方案：** 沿用当前业务 HTTP 配置及 JSON 协议，设备编号为 ANDROID_ID，版本为 VERSION_NAME，timestamp 使用 Unix 毫秒。检查仅接受 HTTP 成功、业务 code=0、upload="1"；上传 multipart 包含 JSON 字符串 data 和 ZIP 文件 file，HTTP 与业务状态都成功才确认上传。

**并发写入：** foundation 提供纯 JVM 文件快照能力。日志写线程刷新缓冲，打开当前保留的每日文件并固定读取长度；压缩与网络传输都在上传线程执行。新日志继续写原文件，快照只读取固定长度，跨天清理也不影响已打开的文件。文件异常截短导致快照失败，不能上传不完整的归档。上传完成或失败后清理临时 ZIP，不清空原始日志。

**调度：** 复用 XiaojiService 生命周期；重复启动不创建第二个轮询，停止时取消任务和网络请求，互斥锁避免旧任务退出前与新任务并发上传。HTTP 使用可取消挂起请求，发送前绑定 Call.cancel，覆盖停止发生在请求登记前的竞态。失败记录摘要后等待下一轮，取消不能吞掉。相比直接上传活动文件，快照保证内容与 Content-Length 固定；相比在写线程压缩整个文件，固定句柄和长度可让日志写入持续进行。

**技术：** Kotlin、OkHttp、协程、RandomAccessFile、ZIP、JUnit、MockWebServer。

1. 先添加文件快照、HTTP 协议及轮询生命周期的失败测试。
2. foundation 实现固定长度快照和可测试的串行轮询；FileLoggingTree 接入写队列边界。
3. app 实现 JSON / multipart 客户端与常驻服务接入。
4. 运行针对性单测及 `./gradlew test assembleDebug`，检查 diff 并更新使用说明。

**验收边界：** 自动化测试使用本地模拟服务器；业务服务器接收 ZIP、后台调度与跨天运行需要真机联调。仅上传当前保留的每日文本文件，不采集图片、录音或原始 SDK 文件。调度依赖服务存活，系统休眠时不保证精确到五分钟。
