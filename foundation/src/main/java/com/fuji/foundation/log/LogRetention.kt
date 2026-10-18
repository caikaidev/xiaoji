package com.fuji.foundation.log

import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * 日志文件命名与保留规则（纯逻辑，便于 JVM 单测）。
 *
 * 文件名形如 `<prefix>-yyyy-MM-dd.log`；保留 [retainDays] 天指包含今天在内的最近 N 个自然日，
 * 例如 3 天 = 今天、昨天、前天，更早的视为过期。
 */
object LogRetention {

    private val dayFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    fun fileName(prefix: String, date: LocalDate): String = "$prefix-${date.format(dayFormat)}.log"

    /** 从文件名解析日期；不是该前缀的日志文件时返回 null。 */
    fun parseDate(prefix: String, fileName: String): LocalDate? {
        val namePrefix = "$prefix-"
        if (!fileName.startsWith(namePrefix) || !fileName.endsWith(".log")) {
            return null
        }
        val datePart = fileName.removePrefix(namePrefix).removeSuffix(".log")
        return runCatching { LocalDate.parse(datePart, dayFormat) }.getOrNull()
    }

    /** 是否为需要删除的过期日志；非本前缀的文件一律不动。 */
    fun isExpired(prefix: String, fileName: String, today: LocalDate, retainDays: Long): Boolean {
        val date = parseDate(prefix, fileName) ?: return false
        val cutoff = today.minusDays(retainDays.coerceAtLeast(1) - 1)
        return date.isBefore(cutoff)
    }
}
