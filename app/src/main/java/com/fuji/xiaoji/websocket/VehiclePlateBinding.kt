package com.fuji.xiaoji.websocket

import com.fuji.xiaoji.camera.HikVehicleInfoProvider
import com.fuji.xiaoji.camera.VehiclePlateState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import timber.log.Timber
import java.util.concurrent.TimeUnit

internal fun VehiclePlateState.bindingPlate(): String? =
    lastPlate?.trim()?.takeIf { fresh && !querying && it.isNotEmpty() }

/** 首页和 WS 可能并发取令牌，相同设备的并发绑定只执行一次。 */
internal object VehiclePlateBinding {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = java.util.concurrent.ConcurrentHashMap.newKeySet<Pair<String, String>>()

    fun schedule(baseUrl: String, equipCode: String) {
        val key = baseUrl to equipCode
        if (!pending.add(key)) return
        scope.launch {
            try {
                // 复用服务启动时的海康查询，超时仍上报，不阻塞取令牌的调用方。
                val plate = withTimeoutOrNull(8_000L) {
                    val initial = VehiclePlateState()
                    HikVehicleInfoProvider.state.first { !it.querying && it != initial }.bindingPlate()
                }
                val success = submit(baseUrl, equipCode, plate)
                Timber.tag("PlateBind").i("绑定完成 success=%s hasPlate=%s", success, plate != null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.tag("PlateBind").w("绑定失败 error=%s", error.javaClass.simpleName)
            } finally {
                pending.remove(key)
            }
        }
    }

    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    internal fun submit(baseUrl: String, equipCode: String, plate: String?): Boolean {
        val codec = ServerPacketCodec.http()
        val body = JSONObject().put("equipCode", equipCode)
            .put("plateNumber", plate ?: JSONObject.NULL)
        val request = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/app-api/app/device-bind/bind-by-plate")
            .post(codec.body(body.toString()))
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                Timber.tag("PlateBind").w("绑定请求失败 http=%d", response.code)
                return@use false
            }
            val code = JSONObject(codec.read(response.body)).opt("code") as? Number
            Timber.tag("PlateBind").i("绑定响应 code=%s", code ?: "invalid")
            code?.toDouble() == 0.0
        }
    }
}
