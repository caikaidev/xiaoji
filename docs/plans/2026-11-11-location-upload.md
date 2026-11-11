# 定位上传实施计划

**目标：** 将现有定位采样接入 `POST /app-api/app/bds`，`type` 固定为 `app`。

**方案：** 复用本地 SQLite 待上传队列；上传使用独立工作线程，避免阻塞五秒采样。每次最多处理 20 条，HTTP 和业务状态均成功后删除对应记录，失败停止本轮并在五秒后重试。相比仅上传实时点，此方案支持断网补传；相比扩展旧 SM4 客户端，独立 JSON 客户端与当前登录、语音接口一致。

**字段：** 设备编号采用 ANDROID_ID，版本采用 BuildConfig.VERSION_NAME。timestamp 为定位采集时的 Unix 毫秒时间；坐标保持 WGS84 并四舍五入到六位小数；speed 从 m/s 转为整数 km/h，缺少速度时填 0，沿用旧定位协议单位。

**技术：** Kotlin、OkHttp、SQLiteOpenHelper、HandlerThread、JUnit、MockWebServer。

1. 先增加 HTTP 合约测试，覆盖字段、数值转换和 HTTP／业务／无效响应失败。
2. 将 PendingLocation 数据结构移到独立文件，增加 JSON 定位客户端。
3. 增加纯 Kotlin 队列上传逻辑与测试，验证逐条确认、失败保留、停止后不继续请求。
4. 定位服务启动独立上传线程；停止时移除任务，在线程结束前关闭各自数据库实例。更新通知与权限用途文案。
5. 运行 `./gradlew test assembleDebug`，检查本次 diff。

**验证边界：** 单测使用本地模拟服务器，不向业务服务器发送真实定位；设备定位、后台运行和网络切换需要真机验收。
