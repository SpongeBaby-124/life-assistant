package com.lifeassistant.collector

import com.lifeassistant.collector.core.BatteryBand
import org.junit.Assert.assertEquals
import org.junit.Test

class BatteryBandTest {

    @Test
    fun `档位边界正确`() {
        assertEquals("critical", BatteryBand.bandOf(10))
        assertEquals("low", BatteryBand.bandOf(11))
        assertEquals("low", BatteryBand.bandOf(20))
        assertEquals("normal", BatteryBand.bandOf(21))
        assertEquals("normal", BatteryBand.bandOf(99))
        assertEquals("full", BatteryBand.bandOf(100))
    }

    @Test
    fun `21 到 20 到 19 到 20 只触发一次档位变化`() {
        val levels = listOf(21, 20, 19, 20)
        var lastBand = BatteryBand.bandOf(levels.first())
        var changes = 0
        for (level in levels.drop(1)) {
            val band = BatteryBand.bandOf(level)
            if (band != lastBand) {
                changes++
                lastBand = band
            }
        }
        // 仅在 21→20 时从 normal 跨到 low，随后 19、20 均保持 low
        assertEquals(1, changes)
    }

    @Test
    fun `电量回升到正常档位再次触发`() {
        val levels = listOf(20, 21, 20, 21)
        var lastBand = BatteryBand.bandOf(levels.first())
        var changes = 0
        for (level in levels.drop(1)) {
            val band = BatteryBand.bandOf(level)
            if (band != lastBand) {
                changes++
                lastBand = band
            }
        }
        // 20→21、21→20、20→21 共跨档 3 次
        assertEquals(3, changes)
    }

    @Test
    fun `带滞回档位消除临界值乒乓抖动`() {
        // 20% 进入 low 后，在 21% / 22% 波动保持 low，直到 23% 才回到 normal
        assertEquals("low", BatteryBand.bandOf(20, "normal"))
        assertEquals("low", BatteryBand.bandOf(21, "low"))
        assertEquals("low", BatteryBand.bandOf(22, "low"))
        assertEquals("normal", BatteryBand.bandOf(23, "low"))

        // 10% 进入 critical 后，11% / 12% 保持 critical，13% 升至 low
        assertEquals("critical", BatteryBand.bandOf(10, "low"))
        assertEquals("critical", BatteryBand.bandOf(11, "critical"))
        assertEquals("critical", BatteryBand.bandOf(12, "critical"))
        assertEquals("low", BatteryBand.bandOf(13, "critical"))

        // 100% 充满后，99% / 98% 保持 full，97% 回到 normal
        assertEquals("full", BatteryBand.bandOf(100, "normal"))
        assertEquals("full", BatteryBand.bandOf(99, "full"))
        assertEquals("full", BatteryBand.bandOf(98, "full"))
        assertEquals("normal", BatteryBand.bandOf(97, "full"))
    }
}
