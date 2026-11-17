package com.fuji.foundation.permission.checklist

/** 与 Android 无关的门禁规则；未知状态需确认或明确选择稍后设置；放行不代表系统已授权。 */
enum class ChecklistState(val complete: Boolean) {
    GRANTED(true), CONFIRMED(true), DEFERRED(true), NOT_APPLICABLE(true), DENIED(false), UNKNOWN(false),
}

object ChecklistPolicy {
    fun canOfferContinue(items: List<Pair<Boolean, ChecklistState>>): Boolean =
        items.all { (required, state) -> !required || state != ChecklistState.DENIED }

    fun canContinue(items: List<Pair<Boolean, ChecklistState>>): Boolean =
        items.all { (required, state) -> !required || state.complete }
}
