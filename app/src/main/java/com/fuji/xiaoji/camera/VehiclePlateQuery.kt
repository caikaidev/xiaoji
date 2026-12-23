package com.fuji.xiaoji.camera

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface VehiclePlateResult {
    data class Found(val number: String) : VehiclePlateResult
    data class Failed(val code: Int) : VehiclePlateResult
    object Empty : VehiclePlateResult
    object NotAccepted : VehiclePlateResult
    object Timeout : VehiclePlateResult

    companion object {
        fun fromNumber(number: String?): VehiclePlateResult =
            number?.trim()?.takeIf { it.isNotEmpty() }?.let { Found(it) } ?: Empty
    }
}

/** 一次独立查询；仅在 SDK 未受理时重试，迟到或重复的回调不能覆盖下一次查询。 */
internal suspend fun queryVehiclePlate(
    submit: suspend (complete: (VehiclePlateResult) -> Unit) -> Boolean,
): VehiclePlateResult = withTimeoutOrNull<VehiclePlateResult>(8_000L) {
    repeat(4) { attempt ->
        val reply = CompletableDeferred<VehiclePlateResult>()
        try {
            val accepted = submit { reply.complete(it) }
            if (accepted || reply.isCompleted) return@withTimeoutOrNull reply.await()
        } finally {
            reply.cancel()
        }
        if (attempt < 3) delay(2_000L)
    }
    VehiclePlateResult.NotAccepted
} ?: VehiclePlateResult.Timeout

/** 仅保留本进程最后一次有效车牌；失败或空值不覆盖，但必须标记为历史结果。 */
internal data class VehiclePlateState(
    val lastPlate: String? = null,
    val status: String = "尚未查询",
    val querying: Boolean = false,
    val fresh: Boolean = false,
) {
    fun querying() = copy(status = "正在查询…", querying = true, fresh = false)

    fun finish(result: VehiclePlateResult): VehiclePlateState = when (result) {
        is VehiclePlateResult.Found -> VehiclePlateState(result.number, "查询成功", fresh = true)
        is VehiclePlateResult.Failed -> failure("查询失败（错误码 ${result.code}）")
        VehiclePlateResult.Empty -> failure("海康未返回车牌")
        VehiclePlateResult.NotAccepted -> failure("查询未受理")
        VehiclePlateResult.Timeout -> failure("查询超时")
    }

    fun failure(message: String) = copy(status = message, querying = false, fresh = false)

    fun summary(): String {
        val plate = lastPlate
        return when {
            plate == null -> status
            fresh -> plate
            else -> "上次：$plate · $status"
        } + if (querying) "" else " · 点击查询"
    }
}
