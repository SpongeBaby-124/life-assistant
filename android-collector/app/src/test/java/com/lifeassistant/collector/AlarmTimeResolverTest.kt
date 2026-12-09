package com.lifeassistant.collector

import com.lifeassistant.collector.core.AlarmTimeResolver
import com.lifeassistant.collector.core.SyncClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.ZonedDateTime

class AlarmTimeResolverTest {

    @Test
    fun `drops fake keep-alive alarm with non-zero seconds like 10_32_13`() {
        val nowMs = ZonedDateTime.of(2026, 12, 1, 22, 51, 25, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()
        val fakeMs = ZonedDateTime.of(2026, 12, 7, 10, 32, 13, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()

        val resolved = AlarmTimeResolver.resolveTriggerTimeMs(
            triggerTimeMs = fakeMs,
            sourcePkg = null,
            systemFormattedAlarm = null,
            nowMs = nowMs,
            isXiaomiDevice = true
        )
        assertNull(resolved)
    }

    @Test
    fun `corrects Xiaomi deskclock 1-hour early pre-alarm using NEXT_ALARM_FORMATTED`() {
        val nowMs = ZonedDateTime.of(2026, 12, 1, 22, 32, 0, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()
        val raw0720 = ZonedDateTime.of(2026, 12, 2, 7, 20, 0, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()
        val resolved = AlarmTimeResolver.resolveTriggerTimeMs(
            triggerTimeMs = raw0720,
            sourcePkg = "com.android.deskclock",
            systemFormattedAlarm = "周三 08:20",
            nowMs = nowMs,
            isXiaomiDevice = true
        )
        assertNotNull(resolved)
        val resolvedZdt = Instant.ofEpochMilli(resolved!!).atZone(SyncClock.BEIJING_ZONE)
        assertEquals(2026, resolvedZdt.year)
        assertEquals(12, resolvedZdt.monthValue)
        assertEquals(2, resolvedZdt.dayOfMonth)
        assertEquals(8, resolvedZdt.hour)
        assertEquals(20, resolvedZdt.minute)
    }

    @Test
    fun `corrects Xiaomi HyperOS 1-hour early pre-alarm even when formatted text and sourcePkg are null`() {
        val nowMs = ZonedDateTime.of(2026, 12, 1, 22, 32, 0, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()
        val raw0720 = ZonedDateTime.of(2026, 12, 2, 7, 20, 0, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()
        val resolved = AlarmTimeResolver.resolveTriggerTimeMs(
            triggerTimeMs = raw0720,
            sourcePkg = null,
            systemFormattedAlarm = null,
            nowMs = nowMs,
            isXiaomiDevice = true
        )
        assertNotNull(resolved)
        val resolvedZdt = Instant.ofEpochMilli(resolved!!).atZone(SyncClock.BEIJING_ZONE)
        assertEquals(8, resolvedZdt.hour)
        assertEquals(20, resolvedZdt.minute)
    }

    @Test
    fun `does not shift short alarm within 1 hour on Xiaomi device`() {
        val nowMs = ZonedDateTime.of(2026, 12, 2, 7, 35, 0, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()
        val real0820 = ZonedDateTime.of(2026, 12, 2, 8, 20, 0, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()
        val resolved = AlarmTimeResolver.resolveTriggerTimeMs(
            triggerTimeMs = real0820,
            sourcePkg = null,
            systemFormattedAlarm = null,
            nowMs = nowMs,
            isXiaomiDevice = true
        )
        assertEquals(real0820, resolved)
    }

    @Test
    fun `does not alter third-party app alarm time`() {
        val nowMs = ZonedDateTime.of(2026, 12, 1, 22, 32, 0, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()
        val raw0720 = ZonedDateTime.of(2026, 12, 2, 7, 20, 0, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()
        val resolved = AlarmTimeResolver.resolveTriggerTimeMs(
            triggerTimeMs = raw0720,
            sourcePkg = "cn.ticktick.task",
            systemFormattedAlarm = "周三 08:20",
            nowMs = nowMs,
            isXiaomiDevice = true
        )
        assertEquals(raw0720, resolved)
    }

    @Test
    fun `handles midnight rollover when pre-alarm is 23_30 and real alarm is 00_30`() {
        val nowMs = ZonedDateTime.of(2026, 12, 1, 20, 0, 0, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()
        val raw2330 = ZonedDateTime.of(2026, 12, 1, 23, 30, 0, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()
        val resolved = AlarmTimeResolver.resolveTriggerTimeMs(
            triggerTimeMs = raw2330,
            sourcePkg = "com.android.deskclock",
            systemFormattedAlarm = "00:30",
            nowMs = nowMs,
            isXiaomiDevice = true
        )
        assertNotNull(resolved)
        val resolvedZdt = Instant.ofEpochMilli(resolved!!).atZone(SyncClock.BEIJING_ZONE)
        assertEquals(2, resolvedZdt.dayOfMonth)
        assertEquals(0, resolvedZdt.hour)
        assertEquals(30, resolvedZdt.minute)
    }

    @Test
    fun `keeps real 08_20 alarm when Xiaomi deskclock switches to T-15min preheat 08_05 at 07_20`() {
        val prev0820 = ZonedDateTime.of(2026, 12, 2, 8, 20, 0, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()
        val now0720 = ZonedDateTime.of(2026, 12, 2, 7, 20, 3, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()
        val raw0805 = ZonedDateTime.of(2026, 12, 2, 8, 5, 0, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()

        val resolved = AlarmTimeResolver.resolveTriggerTimeMs(
            triggerTimeMs = raw0805,
            sourcePkg = "com.android.deskclock",
            systemFormattedAlarm = null,
            nowMs = now0720,
            isXiaomiDevice = true,
            previousResolvedMs = prev0820
        )
        assertEquals(prev0820, resolved)
    }

    @Test
    fun `respects user manually changing 08_20 alarm to another time like 08_00 or 08_30`() {
        val prev0820 = ZonedDateTime.of(2026, 12, 2, 8, 20, 0, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()
        val now0735 = ZonedDateTime.of(2026, 12, 2, 7, 35, 0, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()
        val new0800 = ZonedDateTime.of(2026, 12, 2, 8, 0, 0, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()

        val resolved = AlarmTimeResolver.resolveTriggerTimeMs(
            triggerTimeMs = new0800,
            sourcePkg = "com.android.deskclock",
            systemFormattedAlarm = null,
            nowMs = now0735,
            isXiaomiDevice = true,
            previousResolvedMs = prev0820
        )
        assertEquals(new0800, resolved)
    }

    @Test
    fun `keeps real 08_20 alarm in T-2h to T-1h window when raw pre-alarm is 07_20`() {
        val prev0820 = ZonedDateTime.of(2026, 12, 2, 8, 20, 0, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()
        val now0640 = ZonedDateTime.of(2026, 12, 2, 6, 40, 0, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()
        val raw0720 = ZonedDateTime.of(2026, 12, 2, 7, 20, 0, 0, SyncClock.BEIJING_ZONE)
            .toInstant().toEpochMilli()

        val resolved = AlarmTimeResolver.resolveTriggerTimeMs(
            triggerTimeMs = raw0720,
            sourcePkg = "com.android.deskclock",
            systemFormattedAlarm = null,
            nowMs = now0640,
            isXiaomiDevice = true,
            previousResolvedMs = prev0820
        )
        assertEquals(prev0820, resolved)
    }

    @Test
    fun `parses 12-hour AM PM formatted alarm and respects custom timezone`() {
        val tokyo = java.time.ZoneId.of("Asia/Tokyo")
        val nowMs = ZonedDateTime.of(2026, 12, 1, 10, 0, 0, 0, tokyo).toInstant().toEpochMilli()
        val raw1330 = ZonedDateTime.of(2026, 12, 1, 13, 30, 0, 0, tokyo).toInstant().toEpochMilli()

        val resolved = AlarmTimeResolver.resolveTriggerTimeMs(
            triggerTimeMs = raw1330,
            sourcePkg = "com.android.deskclock",
            systemFormattedAlarm = "下午 2:30",
            nowMs = nowMs,
            isXiaomiDevice = true,
            zone = tokyo
        )
        assertNotNull(resolved)
        val zdt = Instant.ofEpochMilli(resolved!!).atZone(tokyo)
        assertEquals(14, zdt.hour)
        assertEquals(30, zdt.minute)
    }
}
