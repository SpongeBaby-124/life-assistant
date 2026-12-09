package com.lifeassistant.collector

import com.lifeassistant.collector.core.SyncClock
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZonedDateTime

class SyncClockTest {

    private fun bjMs(year: Int, month: Int, day: Int, hour: Int, min: Int, sec: Int = 0): Long =
        ZonedDateTime.of(year, month, day, hour, min, sec, 0, SyncClock.BEIJING_ZONE)
            .toInstant()
            .toEpochMilli()

    @Test
    fun `30 分钟间隔严格对齐北京时间整点与半点`() {
        // 12:00:00 的下一个同步点是 12:30:00
        assertEquals(
            bjMs(2026, 12, 1, 12, 30, 0),
            SyncClock.nextAlignedSlotMs(bjMs(2026, 12, 1, 12, 0, 0), 30)
        )
        // 12:01:15 的下一个同步点是 12:30:00
        assertEquals(
            bjMs(2026, 12, 1, 12, 30, 0),
            SyncClock.nextAlignedSlotMs(bjMs(2026, 12, 1, 12, 1, 15), 30)
        )
        // 12:30:00 的下一个同步点是 13:00:00
        assertEquals(
            bjMs(2026, 12, 1, 13, 0, 0),
            SyncClock.nextAlignedSlotMs(bjMs(2026, 12, 1, 12, 30, 0), 30)
        )
        // 23:45:20 跨午夜对齐到次日 00:00:00
        assertEquals(
            bjMs(2026, 12, 2, 0, 0, 0),
            SyncClock.nextAlignedSlotMs(bjMs(2026, 12, 1, 23, 45, 20), 30)
        )
    }

    @Test
    fun `60 分钟与 120 分钟间隔对齐正确`() {
        assertEquals(
            "13:00",
            SyncClock.formatSlotHm(SyncClock.nextAlignedSlotMs(bjMs(2026, 12, 1, 12, 10, 0), 60))
        )
        assertEquals(
            "14:00",
            SyncClock.formatSlotHm(SyncClock.nextAlignedSlotMs(bjMs(2026, 12, 1, 12, 10, 0), 120))
        )
    }

    @Test
    fun `非法间隔自动回落到默认 30 分钟`() {
        assertEquals(30, SyncClock.sanitizeInterval(7))
        assertEquals(15, SyncClock.sanitizeInterval(15))
    }
}
