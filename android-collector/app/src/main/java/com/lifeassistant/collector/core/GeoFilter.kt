package com.lifeassistant.collector.core

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 定位过滤纯逻辑：精度阈值、位移与时间双条件去重。
 */
object GeoFilter {

    const val MAX_ACCURACY_M = 250.0
    const val MIN_MOVE_M = 80.0
    const val MIN_INTERVAL_MS = 60L * 60L * 1000L

    private const val EARTH_RADIUS_M = 6371000.0

    /** Haversine 球面距离（米），夹紧浮点范围避免对跖点计算 NaN。 */
    fun haversineMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val raw = sin(dLat / 2).pow(2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLng / 2).pow(2)
        val a = raw.coerceIn(0.0, 1.0)
        return 2 * EARTH_RADIUS_M * asin(sqrt(a))
    }

    /**
     * 是否应丢弃本次定位点：
     * - 坐标或精度非法（NaN / Infinity / <= 0 / 差于 250 米）；
     * - 与上次上报点距离 < 80 米且距上次上报处于 [0, 60 分钟) 内（时钟回拨时不误丢新点）。
     */
    fun shouldDrop(
        accuracyM: Double,
        lat: Double,
        lng: Double,
        lastLat: Double?,
        lastLng: Double?,
        lastReportedAtMs: Long,
        nowMs: Long
    ): Boolean {
        if (!lat.isFinite() || !lng.isFinite()) return true
        if (!accuracyM.isFinite() || accuracyM <= 0.0 || accuracyM > MAX_ACCURACY_M) return true
        if (lastLat != null && lastLng != null && lastReportedAtMs > 0L) {
            val elapsedMs = nowMs - lastReportedAtMs
            if (elapsedMs in 0L until MIN_INTERVAL_MS) {
                val distance = haversineMeters(lastLat, lastLng, lat, lng)
                if (distance < MIN_MOVE_M) return true
            }
        }
        return false
    }
}
