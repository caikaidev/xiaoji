package com.fuji.foundation.permission

/** 与 Android API 分离，便于验证首次初始化、权限撤销和普通设备降级。 */
internal interface PermissionInitializationStore {
    fun wasHandled(id: String): Boolean
    fun markHandled(id: String): Boolean
}

internal data class PermissionInitializationAction(
    val id: String,
    val canApply: Boolean,
    val isGranted: () -> Boolean,
    val apply: () -> Unit,
    val hasUserOrPolicyDecision: () -> Boolean = { false },
)

enum class PermissionInitializationStatus {
    ALREADY_GRANTED,
    GRANTED,
    MANUAL_REQUIRED,
    PREVIOUSLY_HANDLED,
    USER_OR_POLICY_CONTROLLED,
    FAILED,
}

data class PermissionInitializationResult(
    val id: String,
    val status: PermissionInitializationStatus,
    val granted: Boolean?,
    val detail: String? = null,
)

/** 每项独立失败并回读；已处理的项目被用户撤销后，后续启动不强行再次授权。 */
internal class PermissionInitializationRunner(private val store: PermissionInitializationStore) {
    fun run(actions: List<PermissionInitializationAction>): List<PermissionInitializationResult> =
        actions.map(::runOne)

    private fun runOne(action: PermissionInitializationAction): PermissionInitializationResult {
        fun result(status: PermissionInitializationStatus, granted: Boolean?, detail: String? = null) =
            PermissionInitializationResult(action.id, status, granted, detail)

        return try {
            val granted = action.isGranted()
            // 普通手机只做公开接口检测；连用户权限标志的隐藏查询也不执行。
            if (!action.canApply) {
                result(if (granted) PermissionInitializationStatus.ALREADY_GRANTED
                    else PermissionInitializationStatus.MANUAL_REQUIRED, granted)
            } else if (store.wasHandled(action.id)) {
                result(if (granted) PermissionInitializationStatus.ALREADY_GRANTED
                    else PermissionInitializationStatus.PREVIOUSLY_HANDLED, granted)
            } else if (granted) {
                if (store.markHandled(action.id)) {
                    result(PermissionInitializationStatus.ALREADY_GRANTED, true)
                } else {
                    result(PermissionInitializationStatus.FAILED, true, "初始化记录写入失败")
                }
            } else if (action.hasUserOrPolicyDecision()) {
                result(PermissionInitializationStatus.USER_OR_POLICY_CONTROLLED, false)
            } else if (!store.markHandled(action.id)) {
                // 先持久化本次尝试，避免进程重启后覆盖用户已经改变的权限。
                result(PermissionInitializationStatus.FAILED, false, "初始化记录写入失败")
            } else {
                val failure = runCatching(action.apply).exceptionOrNull()
                val after = runCatching(action.isGranted).getOrNull()
                result(
                    if (after == true) PermissionInitializationStatus.GRANTED
                    else PermissionInitializationStatus.FAILED,
                    after,
                    failure?.javaClass?.simpleName ?: if (after != true) "回读未确认授权" else null,
                )
            }
        } catch (error: Exception) {
            result(PermissionInitializationStatus.FAILED, null, error.javaClass.simpleName)
        }
    }
}
