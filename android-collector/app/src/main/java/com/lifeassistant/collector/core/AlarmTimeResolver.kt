package com.lifeassistant.collector.core

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.abs

/**
 * 系统下一个闹钟过滤与时间校准器（纯逻辑，零 Android 依赖）。
 *
 * 解决三类国行小米澎湃 OS（HyperOS）真机实测问题：
 * 1. 过滤幽灵假闹钟：部分第三方 App/系统同步组件滥用 AlarmManager.setAlarmClock 保活，
 *    产生带非零秒数（如 2026-12-07 10:32:13）且来源为 null 的假闹钟；真实用户闹钟秒数必为 :00。
 * 2. 校准小米时钟早 1 小时偏差：小米原生时钟（com.android.deskclock）为提前 1 小时弹出“即将响铃提醒”，
 *    会将距今超过 1 小时的闹钟以「真实时间 T - 60 分钟」注册进 AlarmManager.nextAlarmClock。
 * 3. 识别小米时钟二级预热触发器：当 T - 60 分钟触发后（例如 08:20 闹钟在 07:20:03），
 *    小米原生时钟会继续向系统注册「T - 15 分钟」（08:05:00）的内部预唤醒触发器；
 *    结合已确认的真实闹钟 previousResolvedMs 自动保持真实响铃时刻 08:20，不误报 08:05。
 */
object AlarmTimeResolver {

    private val HM_REGEX = Regex("(?<!\\d)([01]?\\d|2[0-3]):([0-5]\\d)(?!\\d)")

    /** 已知常滥用 setAlarmClock 做后台保活的非闹钟包名关键字。 */
    private val NON_ALARM_PKG_KEYWORDS: List<String> = listOf(
        "tencent.mm", "mobileqq", "taobao", "pinduoduo", "ugc.aweme", "meituan", "alipay", "weibo"
    )

    private const val MINUTE_MS = 60_000L
    private const val ONE_HOUR_MS = 60L * MINUTE_MS
    private const val FIFTEEN_MIN_MS = 15L * MINUTE_MS
    private const val MAX_UNKNOWN_FUTURE_MS = 7L * 24L * 60L * MINUTE_MS
    private val HANDOFF_PREHEAT_LEAD_MINUTES = setOf(5L, 10L, 15L, 20L, 30L)

    /**
     * 过滤假闹钟并校准真实响铃时间戳；若判定为非用户假闹钟则返回 null（等效当前无闹钟）。
     */
    fun resolveTriggerTimeMs(
        triggerTimeMs: Long,
        sourcePkg: String?,
        systemFormattedAlarm: String?,
        nowMs: Long = System.currentTimeMillis(),
        isXiaomiDevice: Boolean = false,
        zone: ZoneId = SyncClock.BEIJING_ZONE,
        previousResolvedMs: Long? = null
    ): Long? {
        val pkg = sourcePkg.orEmpty().lowercase()

        // 规则 1：屏蔽已知非闹钟类 App 滥用 setAlarmClock 产生的伪闹钟
        if (pkg.isNotEmpty() && NON_ALARM_PKG_KEYWORDS.any { pkg.contains(it) }) {
            return null
        }

        // 规则 2：真实用户设置的闹钟秒数必为 :00；带零头秒数（如 10:32:13）100% 为后台定时保活假闹钟
        val rawZdt = Instant.ofEpochMilli(triggerTimeMs).atZone(zone)
        if (rawZdt.second != 0 || (triggerTimeMs % MINUTE_MS) != 0L) {
            return null
        }

        // 规则 3：来源未知且超过 7 天之后的远期触发器，视为后台保活/异常残留
        val deltaMs = triggerTimeMs - nowMs
        if (pkg.isEmpty() && deltaMs > MAX_UNKNOWN_FUTURE_MS) {
            return null
        }

        val isStockClock = pkg.contains("deskclock") || pkg.contains("clock") || pkg.isEmpty()
        if (!isStockClock) return triggerTimeMs

        // 第 1 优先级：若系统 NEXT_ALARM_FORMATTED 提供了真实 HH:mm（兼容 12/24 小时制），以系统展示时间为准精准校准
        if (!systemFormattedAlarm.isNullOrBlank()) {
            val match = HM_REGEX.find(systemFormattedAlarm)
            if (match != null) {
                var parsedHour = match.groupValues[1].toIntOrNull()
                val parsedMin = match.groupValues[2].toIntOrNull()
                if (parsedHour != null && parsedMin != null) {
                    val fmtLower = systemFormattedAlarm.lowercase()
                    val isPm = fmtLower.contains("pm") || systemFormattedAlarm.contains("下午") || systemFormattedAlarm.contains("晚上")
                    val isAm = fmtLower.contains("am") || systemFormattedAlarm.contains("上午") || systemFormattedAlarm.contains("凌晨")
                    if (isPm && parsedHour in 1..11) parsedHour += 12
                    if (isAm && parsedHour == 12) parsedHour = 0

                    val targetTime = LocalTime.of(parsedHour, parsedMin)
                    if (rawZdt.hour == targetTime.hour && rawZdt.minute == targetTime.minute) {
                        return triggerTimeMs
                    }
                    val candidates = listOf(
                        rawZdt.toLocalDate().atTime(targetTime).atZone(zone),
                        rawZdt.toLocalDate().plusDays(1).atTime(targetTime).atZone(zone),
                        rawZdt.toLocalDate().minusDays(1).atTime(targetTime).atZone(zone)
                    )
                    val nearest: ZonedDateTime? = candidates.minByOrNull {
                        abs(it.toInstant().toEpochMilli() - triggerTimeMs)
                    }
                    if (nearest != null) {
                        val diffMin = (nearest.toInstant().toEpochMilli() - triggerTimeMs) / MINUTE_MS
                        if (diffMin in 1L..120L) {
                            return nearest.toInstant().toEpochMilli()
                        }
                    }
                }
            }
        }

        // 第 2 优先级（小米澎湃 OS 实测一小时/二级预热识别）：
        // - T-2h ~ T-1h 窗口内：小米时钟仍挂着 T-60min（此时 deltaMs <= 60m 会跳过第 3 优先级），
        //   必须靠 previousResolvedMs 保持真实响铃时刻，杜绝早报 1 小时并污染状态；
        // - T-60min 交棒后：小米时钟改写为 T-15min（或 5/10/20/30min），同样维持原真实响铃时刻。
        if (isXiaomiDevice && previousResolvedMs != null && previousResolvedMs > nowMs && triggerTimeMs < previousResolvedMs) {
            val leadMs = previousResolvedMs - triggerTimeMs
            val untilPrevMs = previousResolvedMs - nowMs
            // T-60min 一级预提醒处于距今 1~2 小时窗口内，维持原真实响铃时刻
            if (leadMs == ONE_HOUR_MS && untilPrevMs in (58L * MINUTE_MS)..(125L * MINUTE_MS)) {
                return previousResolvedMs
            }
            // 精确提前 15 分钟：在整个最后 1 小时预热窗内均识别为同一闹钟的二级触发器
            if (leadMs == FIFTEEN_MIN_MS && untilPrevMs in (14L * MINUTE_MS)..(62L * MINUTE_MS)) {
                return previousResolvedMs
            }
            // 其他常见预热提前量（5/10/20/30 分钟）：仅在 T-60min 自动交棒瞬间窗口内维持原真实闹钟
            if (leadMs % MINUTE_MS == 0L &&
                (leadMs / MINUTE_MS) in HANDOFF_PREHEAT_LEAD_MINUTES &&
                untilPrevMs in (55L * MINUTE_MS)..(62L * MINUTE_MS)
            ) {
                return previousResolvedMs
            }
        }

        // 第 3 优先级（小米澎湃 OS 实测一小时预提醒兜底）：
        // Android 14/15/17 澎湃 OS 常将 NEXT_ALARM_FORMATTED 置空，且对距今 >1 小时的闹钟提前 60 分钟注册预提醒。
        // 仅在 triggerTime 仍距今 >60 分钟时 +60 分钟还原真实响铃时刻，避免误伤 1 小时内短闹钟或已切回真时间的闹钟。
        if (isXiaomiDevice && deltaMs > ONE_HOUR_MS) {
            return triggerTimeMs + ONE_HOUR_MS
        }

        return triggerTimeMs
    }
}
