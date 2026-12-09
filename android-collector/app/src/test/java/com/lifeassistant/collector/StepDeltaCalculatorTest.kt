package com.lifeassistant.collector

import com.lifeassistant.collector.core.StepDeltaCalculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StepDeltaCalculatorTest {

    private val bootTime1 = 1_764_000_000_000L
    private val bootTime2 = bootTime1 + 86_400_000L // 第二天重启后的新开机时间

    @Test
    fun `first sample only sets baseline without dumping 118672 cumulative steps`() {
        val out = StepDeltaCalculator.compute(
            StepDeltaCalculator.Input(
                currentValue = 118_672f,
                lastBaseline = 0f,
                lastBootEpochMs = 0L,
                currentBootEpochMs = bootTime1,
                lastSampleMs = 0L,
                nowMs = bootTime1 + 50_000_000L
            )
        )
        assertEquals(0, out.delta)
        assertEquals(118_672f, out.nextBaseline, 0.01f)
        assertEquals(bootTime1, out.nextBootEpochMs)
        assertFalse(out.anomalyCalibrated)
    }

    @Test
    fun `out-of-order smaller sensor callback within same boot NEVER triggers fake reboot 118k spike`() {
        val t0 = bootTime1 + 50_000_000L
        // 实机踩坑复现：批处理 118673 先到，随后 118672 乱序到达，绝不能把 118672 当作重启增量加进当天步数
        val out = StepDeltaCalculator.compute(
            StepDeltaCalculator.Input(
                currentValue = 118_672f,
                lastBaseline = 118_673f,
                lastBootEpochMs = bootTime1,
                currentBootEpochMs = bootTime1 + 500L, // 同一次开机（NTP 轻微偏移 <2 分钟）
                lastSampleMs = t0,
                nowMs = t0 + 1_000L
            )
        )
        assertEquals(0, out.delta)
        assertEquals(118_673f, out.nextBaseline, 0.01f)
        assertTrue(out.anomalyCalibrated)
    }

    @Test
    fun `normal walking delta accumulates accurately`() {
        val t0 = bootTime1 + 50_000_000L
        val out = StepDeltaCalculator.compute(
            StepDeltaCalculator.Input(
                currentValue = 118_920f,
                lastBaseline = 118_672f,
                lastBootEpochMs = bootTime1,
                currentBootEpochMs = bootTime1,
                lastSampleMs = t0,
                nowMs = t0 + 180_000L
            )
        )
        assertEquals(248, out.delta)
        assertEquals(118_920f, out.nextBaseline, 0.01f)
        assertFalse(out.anomalyCalibrated)
    }

    @Test
    fun `real device reboot resets counter and counts reasonable post-reboot steps`() {
        val out = StepDeltaCalculator.compute(
            StepDeltaCalculator.Input(
                currentValue = 320f,
                lastBaseline = 118_672f,
                lastBootEpochMs = bootTime1,
                currentBootEpochMs = bootTime2,
                lastSampleMs = bootTime2 - 3_600_000L,
                nowMs = bootTime2 + 600_000L
            )
        )
        assertEquals(320, out.delta)
        assertEquals(320f, out.nextBaseline, 0.01f)
        assertEquals(bootTime2, out.nextBootEpochMs)
        assertFalse(out.anomalyCalibrated)
    }

    @Test
    fun `implausible physiological spike only recalibrates baseline without polluting day total`() {
        val t0 = bootTime1 + 50_000_000L
        val out = StepDeltaCalculator.compute(
            StepDeltaCalculator.Input(
                currentValue = 156_000f,
                lastBaseline = 118_000f,
                lastBootEpochMs = bootTime1,
                currentBootEpochMs = bootTime1,
                lastSampleMs = t0,
                nowMs = t0 + 60_000L // 1 分钟骤增 38000 步违背生理极限
            )
        )
        assertEquals(0, out.delta)
        assertEquals(156_000f, out.nextBaseline, 0.01f)
        assertTrue(out.anomalyCalibrated)
    }

    @Test
    fun `valid zero baseline after reboot counts first walking batch without swallowing`() {
        val out = StepDeltaCalculator.compute(
            StepDeltaCalculator.Input(
                currentValue = 120f,
                lastBaseline = 0f,
                lastBootEpochMs = bootTime2,
                currentBootEpochMs = bootTime2,
                lastSampleMs = bootTime2 + 60_000L,
                nowMs = bootTime2 + 120_000L,
                lastBootCount = 12,
                currentBootCount = 12
            )
        )
        assertEquals(120, out.delta)
        assertEquals(120f, out.nextBaseline, 0.01f)
        assertFalse(out.anomalyCalibrated)
    }

    @Test
    fun `NTP clock rollback does not falsely trigger reboot when bootCount unchanged`() {
        val t0 = bootTime1 + 50_000_000L
        val out = StepDeltaCalculator.compute(
            StepDeltaCalculator.Input(
                currentValue = 5_200f,
                lastBaseline = 5_000f,
                lastBootEpochMs = bootTime1,
                // 模拟系统时间回拨 10 分钟
                currentBootEpochMs = bootTime1 - 600_000L,
                lastSampleMs = t0,
                nowMs = t0 + 120_000L,
                lastBootCount = 7,
                currentBootCount = 7
            )
        )
        assertEquals(200, out.delta)
        assertEquals(5_200f, out.nextBaseline, 0.01f)
        assertFalse(out.anomalyCalibrated)
    }
}
