package com.fuji.xiaoji.websocket

import android.util.Log
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * 集运语音助手 —— 原生端协议客户端（ShowDoc item 37，原生部分）。
 *
 * 通道分工（2026-11-02 架构定版：原生与 WebView 不直接交互，原生只走 WS）：
 *  - WebSocket 长连接：接收服务端下发指令 + 每 30 秒发一帧 SM4 加密心跳（3 分钟无心跳服务端会断开）
 *    + 语音识别结果上行（sendSttResult，见下注）。
 *  - HTTP POST /app/stt：文档现行的识别上行通道，与 WS 上行二选一（服务端定版后删其一）。
 *  - HTTP POST /app/version：版本升级检查（2026-11-05 文档改版：由 GET+账号密码改为 POST 加密 body，
 *    不再需要登录凭证；调用时机为 APP 启动时 + 每 10 分钟轮询）。
 *  - HTTP POST /app/bds：速度与定位上行（2026-11-05 新增，每 5 秒一条）。
 *  - HTTP POST /app/checkUploadLog + /app/uploadLog：日志上传（2026-11-05 新增，每 5 分钟问一次是否要传）。
 * 所有业务报文整包 SM4/ECB/PKCS7 加密，密文为小写 hex 字符串，见 [Sm4]。
 * 2026-11-05 起心跳、/app/stt 等上行报文统一带 version 字段（APP 版本号，心跳页注明 APP 必填）。
 *
 * 注：文档的 WS 上行只定义了心跳，没给语音内容留通道——这是协议缺口（对接说明待确认 #12）。
 * sendSttResult 按心跳同样的信封补了 cmdType="stt" 的上行帧，字段与 /app/stt 的 body 对齐；
 * CF 模拟端已同时支持 WS 上行与 HTTP 两条路，真服务端确认走哪条后删另一条即可。
 *
 * 落位：app/src/main/java/com/fuji/xiaoji/websocket/，与现有 ServerWebSocket.kt 并列、互不干扰
 * （现有链路连 xiaoji-voice 不动，本类只连集运服务端）。
 *
 * 配置来源（构造注入，调用方按本仓既有口径组装）：
 *  - 地址：沿用 ServerWebSocket 的模式——默认值常量 + SharedPreferences 覆盖（建议新开
 *    jiyun_server_ws_url / jiyun_server_http_url 两个键，勿与 voice_server_ws_url 混用）。
 *  - sm4Key：32 位 hex，从本地配置注入，勿写死进仓库提交。
 *  - equipCode：本仓现无此概念；建议用 Settings.Secure.ANDROID_ID（XiaoJiApp 的更新白名单
 *    检查已在用同一来源），由调用方读取后传入。
 *  - appVersion：APP 版本号字符串（如 "1.2.0"，取 PackageInfo.versionName），2026-11-05 起
 *    心跳与全部 HTTP 上行都要带 version 字段，由调用方传入。
 *
 * 线程：回调在 OkHttp 线程触发，UI 操作请自行切主线程；本类内部状态由单线程 executor 串行化心跳/重连。
 *
 * 传输层：本类自带薄 OkHttp 传输，开箱即用。如需与本仓统一到 foundation 的 WebSocketManager
 * （start(WebSocketConfig)/send(text)/messages SharedFlow，签名已核实），替换点仅 connect/send/
 * 消息回调三处，协议层（SM4/心跳/分发）不用动；注意 Manager 的 autoPing 是协议帧，
 * 集运 keep_alived 业务心跳仍要应用层定时发加密帧，不能省。
 */
class XiaojiServerClient(
    httpBaseUrl: String,
    wsUrl: String,
    private val sm4Key: String,
    private val equipCode: String,
    private val appVersion: String,
    private val listener: CommandListener
) {
    @Volatile private var httpBaseUrl: String = httpBaseUrl
    @Volatile private var wsUrl: String = wsUrl
    /** 服务端下发指令的落点：由 App 把现有能力（TTS/拨号/监控/开APP/WebView/识别启停）接进来。 */
    interface CommandListener {
        fun onTts(content: String)
        fun onCall(phone: String)
        fun onCamera(operateType: String, camera: String) // operateType: open/close; camera: all/left/right/behind（原样透传）
        fun onOpenApp(packageName: String)
        fun onOpenH5(url: String)
        fun onRecSound(status: String) // 0 开启 / 1 结束 / 2 取消
        fun onUnknown(cmdType: String?, rawData: JSONObject) {}
        fun onConnected() {}
        fun onDisconnected(reason: String) {}
    }

    data class VersionInfo(
        val versionCode: Int,
        val versionName: String,
        val content: String,
        val minSupport: Int,
        val url: String,
        val deviceList: List<String>
    ) {
        /** deviceList 非空且不含本机时，视为不对本机下发升级。 */
        fun appliesTo(equipCode: String): Boolean = deviceList.isEmpty() || deviceList.contains(equipCode)
    }

    // pingInterval 是传输层探活：半开连接（NAT 断开无 RST）时靠它触发 onFailure 进重连；
    // 它顶不了服务端的 keep_alived 业务心跳，两者都要。
    private val client = OkHttpClient.Builder()
        .pingInterval(30, TimeUnit.SECONDS)
        .build()
    @Volatile private var scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var running = false
    @Volatile private var reconnectAttempts = 0
    @Volatile private var heartbeatFuture: java.util.concurrent.ScheduledFuture<*>? = null
    @Volatile private var reconnectPending = false

    fun start() {
        if (running) return
        running = true
        if (scheduler.isShutdown) scheduler = Executors.newSingleThreadScheduledExecutor()
        connect()
    }

    fun stop() {
        running = false
        heartbeatFuture?.cancel(false)
        heartbeatFuture = null
        webSocket?.close(1000, "client stop")
        webSocket = null
        scheduler.shutdownNow()
    }

    /** 设置里改了服务器地址时调用：关旧连接、用新地址立即重连（对齐 ServerWebSocket.applyConfig 的口径）。 */
    fun updateEndpoints(newWsUrl: String, newHttpBaseUrl: String) {
        wsUrl = newWsUrl
        httpBaseUrl = newHttpBaseUrl
        if (!running) return
        heartbeatFuture?.cancel(false)
        heartbeatFuture = null
        val old = webSocket
        webSocket = null
        reconnectAttempts = 0
        old?.close(1000, "endpoint changed")
        connect()
    }

    // ---------------- WebSocket ----------------

    private fun connect() {
        reconnectPending = false
        if (!running) return
        // 模拟端约定握手带 equipCode；真服务端的握手方式确认后只改这一处。
        val url = wsUrl.toHttpUrl().newBuilder()
            .addQueryParameter("equipCode", equipCode)
            .build()
        val request = Request.Builder().url(url).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                reconnectAttempts = 0
                listener.onConnected()
                sendHeartbeat(ws)
                // 心跳 30 秒一帧；重连时先取消上一条连接的心跳任务，避免叠加
                heartbeatFuture?.cancel(false)
                heartbeatFuture = scheduler.scheduleAtFixedRate({
                    if (running && webSocket === ws) sendHeartbeat(ws)
                }, HEARTBEAT_INTERVAL_SEC, HEARTBEAT_INTERVAL_SEC, TimeUnit.SECONDS)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleDownlink(text)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== ws) return // 已被新连接取代的旧连接，忽略其断开事件，避免重复重连
                listener.onDisconnected(t.message ?: "ws failure")
                scheduleReconnect()
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (webSocket !== ws) return
                listener.onDisconnected("closed: $code $reason")
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (!running) return
        heartbeatFuture?.cancel(false)
        heartbeatFuture = null
        webSocket = null
        if (reconnectPending) return // onFailure/onClosed 可能接连触发，只排一次
        reconnectPending = true
        val delaySec = min(1L shl min(reconnectAttempts, 6), 60L) // 1,2,4,…,60，与 foundation WebSocketConfig 的退避口径一致
        reconnectAttempts++
        scheduler.schedule({ connect() }, delaySec, TimeUnit.SECONDS)
    }

    private fun sendHeartbeat(ws: WebSocket) {
        val ok = runCatching {
            ws.send(Sm4.encryptEcbHex(sm4Key, envelopeJson("keep_alived").toString()))
        }.getOrDefault(false)
        if (!ok) {
            // send 返回 false = 连接已死或发送队列满；主动断开走重连，别等服务端 3 分钟超时
            Log.w(TAG, "heartbeat send returned false, force reconnect")
            ws.cancel()
        }
    }

    private fun envelopeJson(cmdType: String): JSONObject {
        val data = JSONObject()
            .put("type", "app")
            .put("equipCode", equipCode)
            .put("version", appVersion) // 2026-11-05 文档：心跳 data 新增 version，注明 APP 必填
            .put("cmdType", cmdType)
            .put("timestamp", System.currentTimeMillis())
        return JSONObject()
            .put("code", 0)
            .put("msg", "success")
            .put("data", data)
    }

    /**
     * 语音识别结果上行（WS 通道）：讯飞 IAT 出最终文本后调用。
     * 协议缺口的补定义（待确认 #12）：信封与心跳一致，data 字段与 /app/stt 的 body 对齐。
     * 返回 false 表示当前未连接、没发出去，调用方决定丢弃还是走 HTTP 的 uploadStt 兜底。
     */
    fun sendSttResult(content: String): Boolean {
        val ws = webSocket ?: return false
        val packet = envelopeJson("stt")
        packet.getJSONObject("data").put("content", content)
        return runCatching { ws.send(Sm4.encryptEcbHex(sm4Key, packet.toString())) }
            .getOrDefault(false)
    }

    private fun handleDownlink(cipherText: String) {
        if (cipherText.length > MAX_FRAME_HEX_LENGTH) {
            Log.w(TAG, "downlink frame too large: ${cipherText.length}")
            return
        }
        val plain = runCatching { Sm4.decryptEcbHex(sm4Key, cipherText) }
            .getOrElse { Log.w(TAG, "downlink decrypt failed", it); return }
        val packet = runCatching { JSONObject(plain) }
            .getOrElse { Log.w(TAG, "downlink not json: $plain"); return }
        val code = packet.optInt("code", 0)
        if (code != 0) {
            Log.w(TAG, "downlink business error code=$code msg=${packet.optString("msg")}")
            return
        }
        val data = packet.optJSONObject("data") ?: return
        val cmdType = data.optString("cmdType")
        // 注意：不校验 data.type（文档示例取值混乱）；带 url 的包一律按跳 H5 处理，
        // 兼容服务端把跳 H5 的 cmdType 误写成 keep_alived 的情况。
        when {
            data.has("url") && (cmdType == "open_h5" || cmdType == "keep_alived" || cmdType.isEmpty()) ->
                listener.onOpenH5(data.optString("url"))
            cmdType == "tts" -> listener.onTts(data.optString("content"))
            cmdType == "call_up" -> listener.onCall(data.optString("phone"))
            cmdType == "operate_camera" -> listener.onCamera(
                data.optString("operateType"), data.optString("camera"))
            cmdType == "open_app" -> listener.onOpenApp(data.optString("package"))
            cmdType == "rec_sound" -> listener.onRecSound(data.optString("status"))
            else -> listener.onUnknown(cmdType, data)
        }
    }

    // ---------------- HTTP: /app/stt ----------------

    /**
     * 语音识别结果上行。阻塞调用，请在子线程执行。
     * 响应格式文档未定义：这里按加密信封解析并返回 code，解析失败返回 null，不影响主流程（指令走 WS）。
     */
    fun uploadStt(content: String): Int? {
        val body = JSONObject()
            .put("type", "app")
            .put("equipCode", equipCode)
            .put("timestamp", System.currentTimeMillis())
            .put("version", appVersion) // 2026-11-05 文档新增字段
            .put("content", content)
        val cipher = Sm4.encryptEcbHex(sm4Key, body.toString())
        val request = Request.Builder()
            .url(httpBaseUrl.trimEnd('/') + "/app/stt")
            .post(cipher.toRequestBody("text/plain; charset=utf-8".toMediaType()))
            .build()
        return runCatching {
            client.newCall(request).execute().use { resp ->
                val text = resp.body?.string()?.trim().orEmpty()
                if (text.isEmpty()) null
                else runCatching { JSONObject(Sm4.decryptEcbHex(sm4Key, text)).optInt("code") }.getOrNull()
            }
        }.getOrElse { Log.w(TAG, "uploadStt failed", it); null }
    }

    // ---------------- HTTP: /app/version ----------------

    /**
     * 版本检查。阻塞调用，请在子线程执行；调用时机（文档）：APP 启动时 + 每 10 分钟轮询一次。
     * 2026-11-05 文档改版：POST + 整包 SM4 加密 body {type, equipCode, timestamp, version}，
     * 不再需要 username/password（原 GET query 方案已废弃）。响应仍是无信封的加密裸 JSON。
     */
    fun checkVersion(): VersionInfo? {
        val body = JSONObject()
            .put("type", "app")
            .put("equipCode", equipCode)
            .put("timestamp", System.currentTimeMillis())
            .put("version", appVersion)
        val cipher = Sm4.encryptEcbHex(sm4Key, body.toString())
        val request = Request.Builder()
            .url(httpBaseUrl.trimEnd('/') + "/app/version")
            .post(cipher.toRequestBody("text/plain; charset=utf-8".toMediaType()))
            .build()
        return runCatching {
            client.newCall(request).execute().use { resp ->
                val text = resp.body?.string()?.trim().orEmpty()
                val obj = JSONObject(Sm4.decryptEcbHex(sm4Key, text))
                VersionInfo(
                    versionCode = obj.optInt("versionCode"),
                    versionName = obj.optString("versionName"),
                    content = obj.optString("content"),
                    minSupport = obj.optInt("minSupport"),
                    url = obj.optString("url"),
                    deviceList = obj.optJSONArray("deviceList").toStringList()
                )
            }
        }.getOrElse { Log.w(TAG, "checkVersion failed", it); null }
    }

    // ---------------- HTTP: /app/bds（2026-11-05 新增） ----------------

    /**
     * 速度与定位上行，文档要求每 5 秒一条。阻塞调用，请在子线程执行。
     * 经纬度为 WGS84 坐标系、保留 6 位小数（传入前请先取整到 6 位）；speed 单位千米/时、整数。
     * 响应格式文档未定义：这里只看 HTTP 是否成功，返回 true/false。
     * 调用方负责定位采集与调度（无定位结果时是否跳过本条，文档未写，暂按跳过处理）。
     */
    fun uploadBds(lngWgs: Double, latWgs: Double, speedKmh: Int): Boolean {
        val body = JSONObject()
            .put("type", "app")
            .put("equipCode", equipCode)
            .put("version", appVersion)
            .put("timestamp", System.currentTimeMillis())
            .put("lngWgs", lngWgs)
            .put("latWgs", latWgs)
            .put("speed", speedKmh)
        val cipher = Sm4.encryptEcbHex(sm4Key, body.toString())
        val request = Request.Builder()
            .url(httpBaseUrl.trimEnd('/') + "/app/bds")
            .post(cipher.toRequestBody("text/plain; charset=utf-8".toMediaType()))
            .build()
        return runCatching {
            client.newCall(request).execute().use { it.isSuccessful }
        }.getOrElse { Log.w(TAG, "uploadBds failed", it); false }
    }

    // ---------------- HTTP: 日志上传（2026-11-05 新增） ----------------

    /**
     * 问服务端要不要上传日志，文档要求每 5 分钟问一次。阻塞调用，请在子线程执行。
     * 返回 true = 服务端要求上传（data.upload == "1"）；false = 不上传；null = 请求/解析失败。
     * 文档返回示例未注明是否加密，按协议总则（HTTP 响应整包 SM4 加密）先解密、失败再按明文兜底。
     */
    fun checkUploadLog(): Boolean? {
        val body = JSONObject()
            .put("type", "app")
            .put("equipCode", equipCode)
            .put("timestamp", System.currentTimeMillis())
            .put("version", appVersion)
        val cipher = Sm4.encryptEcbHex(sm4Key, body.toString())
        val request = Request.Builder()
            .url(httpBaseUrl.trimEnd('/') + "/app/checkUploadLog")
            .post(cipher.toRequestBody("text/plain; charset=utf-8".toMediaType()))
            .build()
        return runCatching {
            client.newCall(request).execute().use { resp ->
                val text = resp.body?.string()?.trim().orEmpty()
                val plain = runCatching { Sm4.decryptEcbHex(sm4Key, text) }.getOrDefault(text)
                val data = JSONObject(plain).optJSONObject("data")
                data?.optString("upload") == "1"
            }
        }.getOrElse { Log.w(TAG, "checkUploadLog failed", it); null }
    }

    /**
     * 上传日志文件：multipart/form-data，file 为日志文件本体，data 为 SM4 加密的 JSON 包
     * {type, equipCode, timestamp, version}（以字符串 part 发送，本身不再套信封）。
     * 阻塞调用，请在子线程执行。响应格式文档未定义，只看 HTTP 是否成功。
     * 日志文件的采集/打包（范围、脱敏、大小）文档未写，由调用方决定。
     */
    fun uploadLog(logFile: File): Boolean {
        val dataJson = JSONObject()
            .put("type", "app")
            .put("equipCode", equipCode)
            .put("timestamp", System.currentTimeMillis())
            .put("version", appVersion)
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", logFile.name,
                logFile.asRequestBody("application/octet-stream".toMediaType()))
            .addFormDataPart("data", Sm4.encryptEcbHex(sm4Key, dataJson.toString()))
            .build()
        val request = Request.Builder()
            .url(httpBaseUrl.trimEnd('/') + "/app/uploadLog")
            .post(multipart)
            .build()
        return runCatching {
            client.newCall(request).execute().use { it.isSuccessful }
        }.getOrElse { Log.w(TAG, "uploadLog failed", it); false }
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return List(length()) { i -> optString(i) }
    }

    companion object {
        private const val TAG = "XiaojiServer"
        private const val HEARTBEAT_INTERVAL_SEC = 30L
        private const val MAX_FRAME_HEX_LENGTH = 128 * 1024 // 入站密文上限（hex 字符数），异常帧直接丢弃
    }
}
