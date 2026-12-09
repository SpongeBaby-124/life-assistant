package com.lifeassistant.collector.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// ===== 1. device.heartbeat =====
@Serializable
data class HeartbeatPayload(
    val app_version: String,
    val os_sdk: Int,
    val battery: Int,
    val charging: Boolean,
    val network: String,
    val paused: Boolean,
    val outbox_pending: Int,
    val photo_pending: Int,
    val modules: Map<String, String>
)

// ===== 2. device.battery =====
@Serializable
data class BatteryPayload(
    val level: Int,
    val band: String,
    val charging: Boolean
)

// ===== 3. device.power =====
@Serializable
data class PowerPayload(
    val charging: Boolean,
    val level: Int
)

// ===== 4. device.screen =====
@Serializable
data class ScreenTransition(
    val ts: String,
    val state: String // "on" | "off"
)

@Serializable
data class ScreenPayload(
    val transitions: List<ScreenTransition>
)

// ===== 5. device.first_unlock =====
@Serializable
data class FirstUnlockPayload(
    val logical_date: String,
    val unlocked_at: String
)

// ===== 6. alarm.next =====
@Serializable
data class AlarmPayload(
    val trigger_at: String?,
    val source_pkg: String?
)

// ===== 7. calendar.snapshot =====
@Serializable
data class CalendarEventItem(
    val instance_id: String,
    val title: String,
    val start: String,
    val end: String,
    val all_day: Boolean,
    val location: String?,
    val calendar_name: String
)

@Serializable
data class CalendarSnapshotPayload(
    val range_start: String,
    val range_end: String,
    val events: List<CalendarEventItem>
)

// ===== 8. net.wifi =====
@Serializable
data class WifiPayload(
    val state: String, // "connected" | "disconnected"
    val ssid: String?
)

// ===== 9. bt.device =====
@Serializable
data class BtPayload(
    val state: String, // "connected" | "disconnected"
    val name: String?
)

// ===== 10. geo.point =====
@Serializable
data class GeoPointPayload(
    val lat: Double,
    val lng: Double,
    val accuracy_m: Double,
    val provider: String,
    val moving: Boolean
)

// ===== 11. geo.parked =====
@Serializable
data class GeoParkedPayload(
    val lat: Double,
    val lng: Double,
    val accuracy_m: Double,
    val provider: String,
    val bt_name: String
)

// ===== 12. notify.raw =====
@Serializable
data class NotifyRawPayload(
    @SerialName("package") val packageName: String,
    val app: String,
    val category_hint: String,
    val title: String,
    val text: String,
    val posted_at: String
)

// ===== 13. app.paused =====
@Serializable
data class AppPausedPayload(
    val scope: String,
    val paused: Boolean,
    val until: String?
)

// ===== 14. health.steps =====
@Serializable
data class HealthStepsPayload(
    val date: String,
    val hour: Int,
    val steps: Int,
    val day_total: Int
)

// ===== 15. usage.daily =====
@Serializable
data class UsagePackageItem(
    @SerialName("package") val packageName: String,
    val app: String,
    val minutes: Int
)

@Serializable
data class LateNightSession(
    val start: String,
    val end: String,
    @SerialName("package") val packageName: String
)

@Serializable
data class UsageDailyPayload(
    val date: String,
    val total_min: Int,
    val unlocks: Int,
    val by_package: List<UsagePackageItem>,
    val late_night_sessions: List<LateNightSession>
)
