package com.lifeassistant.collector

import com.lifeassistant.collector.core.GeoFilter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeoFilterTest {

    @Test
    fun `haversine 距离计算正确`() {
        // 纬度相差 0.001 度约 111 米
        val distance = GeoFilter.haversineMeters(39.9042, 116.4074, 39.9052, 116.4074)
        assertTrue("distance=$distance", distance in 100.0..120.0)
    }

    @Test
    fun `精度差于 250 米丢弃`() {
        assertTrue(
            GeoFilter.shouldDrop(
                accuracyM = 300.0,
                lat = 39.9042, lng = 116.4074,
                lastLat = null, lastLng = null,
                lastReportedAtMs = 0L, nowMs = 1_000_000L
            )
        )
    }

    @Test
    fun `80 米内且 60 分钟内去重`() {
        val now = 10_000_000L
        assertTrue(
            GeoFilter.shouldDrop(
                accuracyM = 20.0,
                lat = 39.90425, lng = 116.40740,
                lastLat = 39.90420, lastLng = 116.40740,
                lastReportedAtMs = now - 10L * 60_000L,
                nowMs = now
            )
        )
    }

    @Test
    fun `超过 80 米不去重`() {
        val now = 10_000_000L
        assertFalse(
            GeoFilter.shouldDrop(
                accuracyM = 20.0,
                lat = 39.9052, lng = 116.4074,
                lastLat = 39.9042, lastLng = 116.4074,
                lastReportedAtMs = now - 10L * 60_000L,
                nowMs = now
            )
        )
    }

    @Test
    fun `80 米内但超过 60 分钟不去重`() {
        val now = 10_000_000L
        assertFalse(
            GeoFilter.shouldDrop(
                accuracyM = 20.0,
                lat = 39.90421, lng = 116.40740,
                lastLat = 39.90420, lastLng = 116.40740,
                lastReportedAtMs = now - 61L * 60_000L,
                nowMs = now
            )
        )
    }

    @Test
    fun `无历史点位时只按精度过滤`() {
        assertFalse(
            GeoFilter.shouldDrop(
                accuracyM = 100.0,
                lat = 39.9, lng = 116.4,
                lastLat = null, lastLng = null,
                lastReportedAtMs = 0L, nowMs = 1_000_000L
            )
        )
    }

    @Test
    fun `对跖点不产生NaN且零精度或NaN丢弃且时钟回拨不误丢`() {
        val antipodal = GeoFilter.haversineMeters(0.0, 0.0, 0.0, 180.0)
        assertTrue("对跖点应为有限值", antipodal.isFinite() && antipodal > 20_000_000.0)

        assertTrue(GeoFilter.shouldDrop(0.0, 39.9, 116.4, null, null, 0L, 1_000_000L))
        assertTrue(GeoFilter.shouldDrop(-5.0, 39.9, 116.4, null, null, 0L, 1_000_000L))
        assertTrue(GeoFilter.shouldDrop(Double.NaN, 39.9, 116.4, null, null, 0L, 1_000_000L))

        // 时钟回拨（nowMs < lastReportedAtMs）不应继续误丢新定位点
        assertFalse(
            GeoFilter.shouldDrop(
                accuracyM = 20.0,
                lat = 39.90421, lng = 116.40740,
                lastLat = 39.90420, lastLng = 116.40740,
                lastReportedAtMs = 10_000_000L,
                nowMs = 9_500_000L
            )
        )
    }
}
