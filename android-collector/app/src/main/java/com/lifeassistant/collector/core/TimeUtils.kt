package com.lifeassistant.collector.core

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * 时间工具：统一使用带偏移量的 ISO-8601（精确到秒），如 2026-12-01T08:00:00+08:00。
 */
object TimeUtils {

    private val ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME

    fun nowIso(): String = iso(Instant.now())

    fun iso(instant: Instant): String =
        OffsetDateTime.ofInstant(instant, ZoneId.systemDefault())
            .truncatedTo(ChronoUnit.SECONDS)
            .format(ISO)

    fun iso(epochMs: Long): String = iso(Instant.ofEpochMilli(epochMs))

    fun localDateOf(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    fun todayString(): String = LocalDate.now().toString()

    /** 逻辑日：凌晨 4 点前算前一天（用于「每日首次解锁」）。 */
    fun logicalDate(now: LocalDateTime = LocalDateTime.now()): String =
        if (now.hour < 4) now.toLocalDate().minusDays(1).toString() else now.toLocalDate().toString()

    fun epochMsOf(iso: String): Long? =
        runCatching { OffsetDateTime.parse(iso).toInstant().toEpochMilli() }.getOrNull()

    /** 全天事件在 Android 中存为 UTC 零点，取 UTC 日期避免时区偏移。 */
    fun utcDateOf(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atZone(ZoneOffset.UTC).toLocalDate().toString()

    fun epochMs(date: LocalDate): Long =
        date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    fun startOfDayMs(epochMs: Long): Long =
        Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).toLocalDate()
            .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
}
