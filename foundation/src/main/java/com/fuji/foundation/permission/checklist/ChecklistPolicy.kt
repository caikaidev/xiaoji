package com.fuji.foundation.permission.checklist

/** 与 Android 无关的门禁规则；未知状态必须明确确认，不能当作已授权。 */
enum class ChecklistState(val complete: Boolean) {
    GRANTED(true), CONFIRMED(true), NOT_APPLICABLE(true), DENIED(false), UNKNOWN(false),
}

object ChecklistPolicy {
    fun canContinue(items: List<Pair<Boolean, ChecklistState>>): Boolean =
        items.none { (required, state) -> required && !state.complete }
}
