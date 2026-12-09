package com.lifeassistant.collector.core

/**
 * 电量档位（带 2~3% 滞回区间，防止在 10%/20%/100% 边界边充边用时频繁乒乓上报）。
 */
object BatteryBand {
    const val CRITICAL = "critical"
    const val LOW = "low"
    const val NORMAL = "normal"
    const val FULL = "full"

    fun bandOf(level: Int, lastBand: String = ""): String = when (lastBand) {
        CRITICAL -> when {
            level <= 12 -> CRITICAL
            level <= 20 -> LOW
            level >= 100 -> FULL
            else -> NORMAL
        }
        LOW -> when {
            level <= 10 -> CRITICAL
            level <= 22 -> LOW
            level >= 100 -> FULL
            else -> NORMAL
        }
        FULL -> when {
            level >= 98 -> FULL
            level <= 10 -> CRITICAL
            level <= 20 -> LOW
            else -> NORMAL
        }
        else -> when {
            level <= 10 -> CRITICAL
            level <= 20 -> LOW
            level >= 100 -> FULL
            else -> NORMAL
        }
    }
}
