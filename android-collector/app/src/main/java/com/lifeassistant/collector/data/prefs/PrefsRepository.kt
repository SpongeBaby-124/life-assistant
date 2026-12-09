package com.lifeassistant.collector.data.prefs

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.lifeassistant.collector.core.ModuleIds
import com.lifeassistant.collector.core.SyncClock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * DataStore 封装：模块开关、暂停、远程配置缓存、各类去重状态。
 */
class PrefsRepository(private val store: androidx.datastore.core.DataStore<Preferences>) {

    val data: Flow<Preferences> = store.data

    // ---------- 模块开关 ----------
    private fun moduleKey(id: String) = booleanPreferencesKey("module_enabled_$id")

    fun moduleEnabledFlow(id: String): Flow<Boolean> =
        store.data.map { it[moduleKey(id)] ?: ModuleIds.defaultEnabled(id) }

    suspend fun isModuleEnabled(id: String): Boolean =
        store.data.first()[moduleKey(id)] ?: ModuleIds.defaultEnabled(id)

    suspend fun enabledModules(): Map<String, Boolean> {
        val p = store.data.first()
        return ModuleIds.ALL.associateWith { p[moduleKey(it)] ?: ModuleIds.defaultEnabled(it) }
    }

    suspend fun setModuleEnabled(id: String, enabled: Boolean) {
        store.edit { it[moduleKey(id)] = enabled }
    }

    // ---------- 短信取件/取餐码本地零原文提取独立开关 ----------
    val smsPickupExtractFlow: Flow<Boolean> =
        store.data.map { it[Keys.SMS_PICKUP_EXTRACT_ENABLED] ?: true }

    suspend fun isSmsPickupExtractEnabled(): Boolean =
        store.data.first()[Keys.SMS_PICKUP_EXTRACT_ENABLED] ?: true

    suspend fun setSmsPickupExtractEnabled(enabled: Boolean) {
        store.edit { it[Keys.SMS_PICKUP_EXTRACT_ENABLED] = enabled }
    }

    // ---------- 暂停 ----------
    val pausedUntilFlow: Flow<Long> = store.data.map { it[Keys.PAUSED_UNTIL] ?: 0L }

    suspend fun pausedUntil(): Long = store.data.first()[Keys.PAUSED_UNTIL] ?: 0L

    suspend fun setPausedUntil(ms: Long) {
        store.edit { it[Keys.PAUSED_UNTIL] = ms }
    }

    /** 0 = 未暂停；-1 = 永久暂停；正数 = 截止时间戳。 */
    suspend fun isPaused(nowMs: Long = System.currentTimeMillis()): Boolean {
        val v = pausedUntil()
        return v == -1L || (v > 0L && nowMs < v)
    }

    // ---------- 远程配置 ----------
    suspend fun remoteConfigJson(): String = store.data.first()[Keys.REMOTE_CONFIG_JSON] ?: ""

    suspend fun remoteConfigFetchedAt(): Long = store.data.first()[Keys.REMOTE_CONFIG_FETCHED_AT] ?: 0L

    suspend fun remoteConfigEtag(): String = store.data.first()[Keys.REMOTE_CONFIG_ETAG] ?: ""

    suspend fun setRemoteConfig(json: String, fetchedAt: Long, etag: String? = null) {
        store.edit {
            it[Keys.REMOTE_CONFIG_JSON] = json
            it[Keys.REMOTE_CONFIG_FETCHED_AT] = fetchedAt
            if (etag != null) it[Keys.REMOTE_CONFIG_ETAG] = etag
        }
    }

    suspend fun setRemoteConfigFetchedAt(fetchedAt: Long) {
        store.edit { it[Keys.REMOTE_CONFIG_FETCHED_AT] = fetchedAt }
    }

    suspend fun clearRemoteConfigCache() {
        store.edit {
            it.remove(Keys.REMOTE_CONFIG_JSON)
            it.remove(Keys.REMOTE_CONFIG_FETCHED_AT)
            it.remove(Keys.REMOTE_CONFIG_ETAG)
        }
    }

    // ---------- 上传与鉴权 ----------
    val lastUploadOkFlow: Flow<Long> = store.data.map { it[Keys.LAST_UPLOAD_OK] ?: 0L }

    suspend fun setLastUploadOk(ms: Long) {
        store.edit { it[Keys.LAST_UPLOAD_OK] = ms }
    }

    val authInvalidFlow: Flow<Boolean> = store.data.map { it[Keys.AUTH_INVALID] ?: false }

    suspend fun authInvalid(): Boolean = store.data.first()[Keys.AUTH_INVALID] ?: false

    suspend fun setAuthInvalid(value: Boolean) {
        store.edit { it[Keys.AUTH_INVALID] = value }
    }

    // ---------- 去重状态 ----------
    suspend fun lastFirstUnlockDate(): String = store.data.first()[Keys.LAST_FIRST_UNLOCK_DATE] ?: ""

    suspend fun setLastFirstUnlockDate(date: String) {
        store.edit { it[Keys.LAST_FIRST_UNLOCK_DATE] = date }
    }

    suspend fun lastBatteryBand(): String = store.data.first()[Keys.LAST_BATTERY_BAND] ?: ""

    suspend fun setLastBatteryBand(band: String) {
        store.edit { it[Keys.LAST_BATTERY_BAND] = band }
    }

    suspend fun lastCalendarHash(): String = store.data.first()[Keys.LAST_CALENDAR_HASH] ?: ""

    suspend fun setLastCalendarHash(hash: String) {
        store.edit { it[Keys.LAST_CALENDAR_HASH] = hash }
    }

    suspend fun lastAlarmJson(): String = store.data.first()[Keys.LAST_ALARM_JSON] ?: ""

    suspend fun setLastAlarmJson(json: String) {
        store.edit { it[Keys.LAST_ALARM_JSON] = json }
    }

    /** 记录最近一次确认的真实闹钟毫秒时间戳（用于识别小米时钟 T-60min → T-15min 二级预热）。 */
    suspend fun lastResolvedAlarmMs(): Long = store.data.first()[Keys.LAST_RESOLVED_ALARM_MS] ?: 0L

    suspend fun setLastResolvedAlarmMs(ms: Long) {
        store.edit { it[Keys.LAST_RESOLVED_ALARM_MS] = ms }
    }

    // ---------- 定位去重 ----------
    data class LastGeo(val lat: Double, val lng: Double, val reportedAtMs: Long)

    suspend fun lastGeo(): LastGeo? {
        val p = store.data.first()
        val lat = p[Keys.LAST_GEO_LAT] ?: 0.0
        val lng = p[Keys.LAST_GEO_LNG] ?: 0.0
        val ms = p[Keys.LAST_GEO_MS] ?: 0L
        if (ms <= 0L) return null
        return LastGeo(lat, lng, ms)
    }

    suspend fun setLastGeo(lat: Double, lng: Double, reportedAtMs: Long) {
        store.edit {
            it[Keys.LAST_GEO_LAT] = lat
            it[Keys.LAST_GEO_LNG] = lng
            it[Keys.LAST_GEO_MS] = reportedAtMs
        }
    }

    // ---------- 定时同步间隔（对齐北京时间整点/半点刻度） ----------
    val uploadIntervalMinFlow: Flow<Int> = store.data.map {
        SyncClock.sanitizeInterval(it[Keys.UPLOAD_INTERVAL_MIN] ?: SyncClock.DEFAULT_INTERVAL_MIN)
    }

    suspend fun uploadIntervalMin(): Int =
        SyncClock.sanitizeInterval(store.data.first()[Keys.UPLOAD_INTERVAL_MIN] ?: SyncClock.DEFAULT_INTERVAL_MIN)

    suspend fun setUploadIntervalMin(minutes: Int) {
        store.edit { it[Keys.UPLOAD_INTERVAL_MIN] = SyncClock.sanitizeInterval(minutes) }
    }

    suspend fun lastSyncSlotKey(): String = store.data.first()[Keys.LAST_SYNC_SLOT_KEY] ?: ""

    suspend fun setLastSyncSlotKey(slotKey: String) {
        store.edit { it[Keys.LAST_SYNC_SLOT_KEY] = slotKey }
    }

    suspend fun lastCalendarForcedSlot(): String = store.data.first()[Keys.LAST_CALENDAR_FORCED_SLOT] ?: ""

    suspend fun setLastCalendarForcedSlot(slot: String) {
        store.edit { it[Keys.LAST_CALENDAR_FORCED_SLOT] = slot }
    }

    suspend fun lastAlarmForcedDate(): String = store.data.first()[Keys.LAST_ALARM_FORCED_DATE] ?: ""

    suspend fun setLastAlarmForcedDate(date: String) {
        store.edit { it[Keys.LAST_ALARM_FORCED_DATE] = date }
    }

    suspend fun seenAssistantCardHashes(): List<String> {
        val p = store.data.first()
        val ordered = p[Keys.SEEN_ASSISTANT_CARDS_LRU]
        if (!ordered.isNullOrBlank()) {
            return ordered.split(',').filter { it.isNotBlank() }
        }
        return (p[Keys.SEEN_ASSISTANT_CARDS] ?: emptySet()).toList()
    }

    suspend fun setSeenAssistantCardHashes(hashes: Collection<String>) {
        val deduped = LinkedHashSet(hashes.filter { it.isNotBlank() })
        store.edit {
            it[Keys.SEEN_ASSISTANT_CARDS_LRU] = deduped.joinToString(",")
            it[Keys.SEEN_ASSISTANT_CARDS] = deduped
        }
    }

    // ---------- 计步（v2） ----------
    suspend fun stepBaseline(): Float = store.data.first()[Keys.STEP_BASELINE] ?: -1f

    suspend fun setStepBaseline(value: Float) {
        store.edit { it[Keys.STEP_BASELINE] = value }
    }

    suspend fun stepDayDate(): String = store.data.first()[Keys.STEP_DAY_DATE] ?: ""

    suspend fun setStepDayDate(date: String) {
        store.edit { it[Keys.STEP_DAY_DATE] = date }
    }

    suspend fun stepDayTotal(): Int = store.data.first()[Keys.STEP_DAY_TOTAL] ?: 0

    suspend fun setStepDayTotal(value: Int) {
        store.edit { it[Keys.STEP_DAY_TOTAL] = value }
    }

    suspend fun stepBootEpochMs(): Long = store.data.first()[Keys.STEP_BOOT_EPOCH_MS] ?: 0L

    suspend fun stepLastSampleMs(): Long = store.data.first()[Keys.STEP_LAST_SAMPLE_MS] ?: 0L

    suspend fun stepBootCount(): Int = store.data.first()[Keys.STEP_BOOT_COUNT] ?: -1

    suspend fun stepHourDelta(): Int = store.data.first()[Keys.STEP_HOUR_DELTA] ?: 0

    suspend fun stepLastEmitHour(): String = store.data.first()[Keys.STEP_LAST_EMIT_HOUR] ?: ""

    /** 合并单次原子落盘，避免每次计步回调触发多次独立磁盘写入。 */
    suspend fun saveStepState(
        baseline: Float,
        dayDate: String,
        dayTotal: Int,
        bootEpochMs: Long = 0L,
        lastSampleMs: Long = 0L,
        bootCount: Int = -1,
        hourDelta: Int? = null,
        lastEmitHour: String? = null
    ) {
        store.edit {
            it[Keys.STEP_BASELINE] = baseline
            it[Keys.STEP_DAY_DATE] = dayDate
            it[Keys.STEP_DAY_TOTAL] = dayTotal
            if (bootEpochMs > 0L) it[Keys.STEP_BOOT_EPOCH_MS] = bootEpochMs
            if (lastSampleMs > 0L) it[Keys.STEP_LAST_SAMPLE_MS] = lastSampleMs
            if (bootCount >= 0) it[Keys.STEP_BOOT_COUNT] = bootCount
            if (hourDelta != null) it[Keys.STEP_HOUR_DELTA] = hourDelta
            if (lastEmitHour != null) it[Keys.STEP_LAST_EMIT_HOUR] = lastEmitHour
        }
    }

    // ---------- 使用时长（v2） ----------
    suspend fun lastUsageSlot(): String = store.data.first()[Keys.LAST_USAGE_SLOT] ?: ""

    suspend fun setLastUsageSlot(slot: String) {
        store.edit { it[Keys.LAST_USAGE_SLOT] = slot }
    }

    // ---------- 日历排除 ----------
    suspend fun excludedCalendarIds(): Set<String> =
        store.data.first()[Keys.EXCLUDED_CALENDARS] ?: emptySet()

    suspend fun setExcludedCalendarIds(ids: Set<String>) {
        store.edit { it[Keys.EXCLUDED_CALENDARS] = ids }
    }

    // ---------- 应用远程更新偏好 ----------
    suspend fun lastUpdateCheckAt(): Long = store.data.first()[Keys.LAST_UPDATE_CHECK_AT] ?: 0L

    suspend fun setLastUpdateCheckAt(ms: Long) {
        store.edit { it[Keys.LAST_UPDATE_CHECK_AT] = ms }
    }

    val dismissedUpdateCodeFlow: Flow<Int> =
        store.data.map { it[Keys.DISMISSED_UPDATE_CODE] ?: 0 }

    suspend fun dismissedUpdateCode(): Int = store.data.first()[Keys.DISMISSED_UPDATE_CODE] ?: 0

    suspend fun setDismissedUpdateCode(code: Int) {
        store.edit { it[Keys.DISMISSED_UPDATE_CODE] = code }
    }

    // ---------- 受控 HTTP / IP 直连开关（默认严格关闭，强制 HTTPS） ----------
    val allowInsecureHttpFlow: Flow<Boolean> =
        store.data.map { it[Keys.ALLOW_INSECURE_HTTP] ?: false }

    suspend fun allowInsecureHttp(): Boolean =
        store.data.first()[Keys.ALLOW_INSECURE_HTTP] ?: false

    suspend fun setAllowInsecureHttp(enabled: Boolean) {
        store.edit { it[Keys.ALLOW_INSECURE_HTTP] = enabled }
    }

    // ---------- 清空 ----------
    suspend fun clearAll() {
        store.edit { it.clear() }
    }

    private object Keys {
        val PAUSED_UNTIL = longPreferencesKey("paused_until_ms")
        val REMOTE_CONFIG_JSON = stringPreferencesKey("remote_config_json")
        val REMOTE_CONFIG_FETCHED_AT = longPreferencesKey("remote_config_fetched_at")
        val REMOTE_CONFIG_ETAG = stringPreferencesKey("remote_config_etag")
        val LAST_UPLOAD_OK = longPreferencesKey("last_upload_ok_ms")
        val AUTH_INVALID = booleanPreferencesKey("auth_invalid")
        val LAST_FIRST_UNLOCK_DATE = stringPreferencesKey("last_first_unlock_date")
        val LAST_BATTERY_BAND = stringPreferencesKey("last_battery_band")
        val LAST_CALENDAR_HASH = stringPreferencesKey("last_calendar_hash")
        val LAST_ALARM_JSON = stringPreferencesKey("last_alarm_json")
        val LAST_RESOLVED_ALARM_MS = longPreferencesKey("last_resolved_alarm_ms")
        val LAST_GEO_LAT = doublePreferencesKey("last_geo_lat")
        val LAST_GEO_LNG = doublePreferencesKey("last_geo_lng")
        val LAST_GEO_MS = longPreferencesKey("last_geo_ms")
        val STEP_BASELINE = floatPreferencesKey("step_baseline_value")
        val STEP_DAY_DATE = stringPreferencesKey("step_day_date")
        val STEP_DAY_TOTAL = intPreferencesKey("step_day_total")
        val STEP_BOOT_EPOCH_MS = longPreferencesKey("step_boot_epoch_ms")
        val STEP_LAST_SAMPLE_MS = longPreferencesKey("step_last_sample_ms")
        val STEP_BOOT_COUNT = intPreferencesKey("step_boot_count")
        val STEP_HOUR_DELTA = intPreferencesKey("step_hour_delta")
        val STEP_LAST_EMIT_HOUR = stringPreferencesKey("step_last_emit_hour")
        val LAST_USAGE_SLOT = stringPreferencesKey("last_usage_slot")
        val EXCLUDED_CALENDARS = stringSetPreferencesKey("excluded_calendar_ids")
        val UPLOAD_INTERVAL_MIN = intPreferencesKey("upload_interval_min")
        val LAST_SYNC_SLOT_KEY = stringPreferencesKey("last_sync_slot_key")
        val LAST_CALENDAR_FORCED_SLOT = stringPreferencesKey("last_calendar_forced_slot")
        val LAST_ALARM_FORCED_DATE = stringPreferencesKey("last_alarm_forced_date")
        val SEEN_ASSISTANT_CARDS = stringSetPreferencesKey("seen_assistant_card_hashes")
        val SEEN_ASSISTANT_CARDS_LRU = stringPreferencesKey("seen_assistant_card_hashes_lru")
        val SMS_PICKUP_EXTRACT_ENABLED = booleanPreferencesKey("sms_pickup_extract_enabled")
        val LAST_UPDATE_CHECK_AT = longPreferencesKey("last_update_check_at_ms")
        val DISMISSED_UPDATE_CODE = intPreferencesKey("dismissed_update_code")
        val ALLOW_INSECURE_HTTP = booleanPreferencesKey("allow_insecure_http")
    }
}
