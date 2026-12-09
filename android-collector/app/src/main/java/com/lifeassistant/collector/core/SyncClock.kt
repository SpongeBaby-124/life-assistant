package com.lifeassistant.collector.core

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 北京时间（Asia/Shanghai）整点/半点刻度对齐工具。
 * 例如 intervalMinutes = 30 时，严格对齐到 00:00、00:30、...、12:00、12:30。
 */
object SyncClock {

    val BEIJING_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")
    val ALLOWED_INTERVALS: List<Int> = listOf(15, 30, 60, 120)
    const val DEFAULT_INTERVAL_MIN: Int = 30

    private val HM_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

    /** 规范化同步间隔（非法值回落到 30 分钟）。 */
    fun sanitizeInterval(minutes: Int): Int =
        if (minutes in ALLOWED_INTERVALS) minutes else DEFAULT_INTERVAL_MIN

    /**
     * 计算严格大于 nowEpochMs 的下一个北京时间对齐刻度（秒与纳秒归零）。
     * 示例：interval=30，12:00:00 → 12:30:00；12:01:15 → 12:30:00；23:45:00 → 次日 00:00:00。
     */
    fun nextAlignedSlotMs(nowEpochMs: Long, intervalMinutes: Int): Long {
        val step = sanitizeInterval(intervalMinutes)
        val now = Instant.ofEpochMilli(nowEpochMs).atZone(BEIJING_ZONE)
        val minuteOfDay = now.hour * 60 + now.minute
        val nextMinuteOfDay = ((minuteOfDay / step) + 1) * step

        val baseDay = now.toLocalDate()
        val nextZdt: ZonedDateTime = if (nextMinuteOfDay >= 24 * 60) {
            baseDay.plusDays(1).atStartOfDay(BEIJING_ZONE)
        } else {
            val h = nextMinuteOfDay / 60
            val m = nextMinuteOfDay % 60
            baseDay.atTime(h, m, 0).atZone(BEIJING_ZONE)
        }
        return nextZdt.toInstant().toEpochMilli()
    }

    /** 计算距下一个北京时间对齐刻度的毫秒延迟（保底 1 秒）。 */
    fun delayToNextSlotMs(nowEpochMs: Long, intervalMinutes: Int): Long =
        (nextAlignedSlotMs(nowEpochMs, intervalMinutes) - nowEpochMs).coerceAtLeast(1_000L)

    /** 格式化下一个同步时间为 HH:mm（北京时间）。 */
    fun formatSlotHm(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atZone(BEIJING_ZONE).format(HM_FORMATTER)

    /** 生成当前所属时间槽键（强制使用 Locale.US，避免非拉丁数字语言环境出错），例如 2026-12-01T12:30。 */
    fun currentSlotKey(nowEpochMs: Long, intervalMinutes: Int): String {
        val step = sanitizeInterval(intervalMinutes)
        val now = Instant.ofEpochMilli(nowEpochMs).atZone(BEIJING_ZONE)
        val minuteOfDay = now.hour * 60 + now.minute
        val slotMinute = (minuteOfDay / step) * step
        val h = slotMinute / 60
        val m = slotMinute % 60
        return String.format(Locale.US, "%sT%02d:%02d", now.toLocalDate().toString(), h, m)
    }

    /** 展示友好的间隔文案。 */
    fun intervalLabel(minutes: Int): String = when (sanitizeInterval(minutes)) {
        15 -> "15 分钟"
        30 -> "30 分钟"
        60 -> "1 小时"
        120 -> "2 小时"
        else -> "$minutes 分钟"
    }

    /** 展示该间隔的对齐刻度示例。 */
    fun intervalHint(minutes: Int): String = when (sanitizeInterval(minutes)) {
        15 -> "对齐北京时间 :00 / :15 / :30 / :45"
        30 -> "对齐北京时间 :00 / :30（如 12:00、12:30）"
        60 -> "对齐北京时间整点（如 12:00、13:00）"
        120 -> "对齐北京时间双数整点（如 12:00、14:00）"
        else -> "对齐北京时间整点刻度"
    }
}
