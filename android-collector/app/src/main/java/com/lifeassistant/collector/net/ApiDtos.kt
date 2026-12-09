package com.lifeassistant.collector.net

import com.lifeassistant.collector.core.EventEnvelope
import com.lifeassistant.collector.data.prefs.RemoteConfig
import kotlinx.serialization.Serializable

@Serializable
data class PingResponse(
    val ok: Boolean = false,
    val device_id: String? = null,
    val server_time: String? = null,
    val mode: String? = null,
    val error: String? = null
)

@Serializable
data class EventsRequest(
    val batch_id: String,
    val sent_at: String,
    val events: List<EventEnvelope>
)

@Serializable
data class RejectedEvent(
    val event_id: String,
    val reason: String
)

@Serializable
data class EventsResponse(
    val accepted: Int = 0,
    val duplicated: Int = 0,
    val rejected: List<RejectedEvent> = emptyList()
)

@Serializable
data class PhotoUploadResponse(
    val photo_id: String,
    val status: String,
    val duplicated: Boolean = false
)

@Serializable
data class PhotoStatusItem(
    val photo_id: String,
    val status: String,
    val items_count: Int = 0,
    val updated_at: String? = null
)

@Serializable
data class PhotoStatusResponse(
    val items: List<PhotoStatusItem> = emptyList()
)

@Serializable
data class DeleteResponse(
    val ok: Boolean = false,
    val deleted_events: Int = 0,
    val deleted_photos: Int = 0
)

/** GET /v1/config 成功时解析为 RemoteConfig。 */
typealias ConfigResponse = RemoteConfig

// ---------- 小米运动健康（手环云端同步与扫码登录）----------

@Serializable
data class MiHealthDailySummary(
    val local_date: String = "",
    val sleep_at: String? = null,
    val wake_at: String? = null,
    val sleep_duration_min: Int? = null,
    val deep_sleep_min: Int? = null,
    val light_sleep_min: Int? = null,
    val rem_sleep_min: Int? = null,
    val sleep_score: Int? = null,
    val resting_hr: Int? = null,
    val hr_avg: Int? = null,
    val spo2_avg: Int? = null,
    val stress_avg: Int? = null,
    val steps: Int? = null,
    val calories: Int? = null,
    val synced_at: String? = null
)

@Serializable
data class MiHealthStatusResponse(
    val bound: Boolean = false,
    val status: String = "unbound",
    val mi_user_id_masked: String = "",
    val region: String = "cn",
    val last_sync_at: String? = null,
    val last_error: String = "",
    val latest_daily: MiHealthDailySummary? = null
)

@Serializable
data class MiHealthQrStartResponse(
    val ok: Boolean = false,
    val session_id: String = "",
    val qr_image_base64: String = "",
    val login_url: String = "",
    val qr_tips: String = "",
    val expires_in: Int = 300
)

@Serializable
data class MiHealthQrPollResponse(
    val status: String = "pending",
    val message: String = "",
    val mi_user_id_masked: String = "",
    val synced_days: Int = 0
)

@Serializable
data class MiHealthCredentialsRequest(
    val user_id: String,
    val pass_token: String,
    val region: String = "cn"
)

@Serializable
data class MiHealthCredentialsResponse(
    val ok: Boolean = false,
    val bound: Boolean = false,
    val mi_user_id_masked: String = "",
    val synced_days: Int = 0
)

@Serializable
data class MiHealthSyncResponse(
    val ok: Boolean = false,
    val skipped: Boolean = false,
    val expired: Boolean = false,
    val synced_days: Int = 0,
    val last_sync_at: String? = null,
    val error: String? = null
)

@Serializable
data class MiHealthUnbindResponse(
    val ok: Boolean = false,
    val bound: Boolean = false,
    val secret_removed: Boolean = false
)

// ---------- 客户端远程一键更新（GET /v1/app/latest）----------

@Serializable
data class AppReleaseResponse(
    val has_release: Boolean = false,
    val version_code: Int = 0,
    val version_name: String = "",
    val size_bytes: Long = 0L,
    val sha256: String = "",
    val changelog: String = "",
    val published_at: String = "",
    val force: Boolean = false,
    val min_supported_code: Int = 0,
    val download_path: String = "/v1/app/download"
)
