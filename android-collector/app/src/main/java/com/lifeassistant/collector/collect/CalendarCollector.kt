package com.lifeassistant.collector.collect

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import com.lifeassistant.collector.core.AppJson
import com.lifeassistant.collector.core.CalendarEventItem
import com.lifeassistant.collector.core.CalendarSnapshotPayload
import com.lifeassistant.collector.core.Collector
import com.lifeassistant.collector.core.EventQueue
import com.lifeassistant.collector.core.ModuleIds
import com.lifeassistant.collector.core.ModuleStatus
import com.lifeassistant.collector.core.TimeUtils
import com.lifeassistant.collector.data.prefs.PrefsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.time.LocalDate

/**
 * 日历快照：必须查 Instances 表（正确展开重复日程），未来 7 天全量覆盖。
 * 30 秒防抖 + 内容 SHA-256 去重；06:00 / 20:00 由心跳任务强制上报。
 */
class CalendarCollector(
    private val context: Context,
    private val queue: EventQueue,
    private val prefs: PrefsRepository,
    private val scope: CoroutineScope
) : Collector {

    override val id: String = ModuleIds.CALENDAR
    override val allowedInSharedMode: Boolean = false

    @Volatile
    private var started = false
    private var observer: ContentObserver? = null
    private var debounceJob: Job? = null
    private val snapshotMutex = Mutex()

    override fun hasRequiredPermissions(): Boolean =
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.READ_CALENDAR
        ) == PackageManager.PERMISSION_GRANTED

    override fun currentStatus(enabled: Boolean, sharedMode: Boolean): ModuleStatus = when {
        !enabled -> ModuleStatus.DISABLED
        sharedMode && !allowedInSharedMode -> ModuleStatus.SHARED_BLOCKED
        !hasRequiredPermissions() -> ModuleStatus.NO_PERMISSION
        else -> ModuleStatus.OK
    }

    @Synchronized
    override fun start() {
        if (started || !hasRequiredPermissions()) return
        val contentObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                scheduleDebouncedSnapshot()
            }
        }
        val ok = runCatching {
            context.contentResolver.registerContentObserver(
                CalendarContract.Events.CONTENT_URI,
                true,
                contentObserver
            )
            true
        }.getOrDefault(false)
        if (ok) {
            observer = contentObserver
            started = true
        }
    }

    @Synchronized
    override fun stop() {
        if (!started) return
        started = false
        debounceJob?.cancel()
        debounceJob = null
        observer?.let { runCatching { context.contentResolver.unregisterContentObserver(it) } }
        observer = null
    }

    val isRunning: Boolean get() = started

    private fun scheduleDebouncedSnapshot() {
        debounceJob?.cancel()
        debounceJob = scope.launch(Dispatchers.IO) {
            delay(DEBOUNCE_MS)
            snapshot(force = false)
        }
    }

    /** 查询并上报未来 7 天快照；返回是否成功入队（或无变化跳过）。 */
    suspend fun snapshot(force: Boolean): Boolean = withContext(Dispatchers.IO) {
        snapshotMutex.withLock {
            if (!hasRequiredPermissions() || prefs.isPaused()) return@withLock false
            val excluded = prefs.excludedCalendarIds()
            // 单次取 today，防止跨午夜 00:00 瞬间 range_start 与查询区间错位 1 天
            val today = LocalDate.now()
            val events = queryInstances(today, excluded) ?: return@withLock false

            val payload = CalendarSnapshotPayload(
                range_start = today.toString(),
                range_end = today.plusDays(7).toString(),
                events = events
            )
            val json = AppJson.encodeToString(CalendarSnapshotPayload.serializer(), payload)
            val hash = sha256(json)
            if (!force && hash == prefs.lastCalendarHash()) return@withLock true

            val accepted = queue.enqueueReplacing(
                "calendar.snapshot",
                AppJson.encodeToJsonElement(CalendarSnapshotPayload.serializer(), payload)
            )
            if (accepted) {
                prefs.setLastCalendarHash(hash)
            }
            accepted
        }
    }

    private fun queryInstances(today: LocalDate, excludedCalendarIds: Set<String>): List<CalendarEventItem>? {
        val startMs = TimeUtils.epochMs(today)
        val endDateInclusive = today.plusDays(7)
        val endMs = TimeUtils.epochMs(today.plusDays(8)) - 1000L

        val uriBuilder = CalendarContract.Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(uriBuilder, startMs)
        ContentUris.appendId(uriBuilder, endMs)

        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
            CalendarContract.Instances.CALENDAR_ID,
            CalendarContract.Instances.STATUS,
            CalendarContract.Instances.VISIBLE
        )
        // 注意：禁止申请 DESCRIPTION
        val selection = "${CalendarContract.Instances.VISIBLE}=1 AND " +
            "${CalendarContract.Instances.STATUS}!=${CalendarContract.Events.STATUS_CANCELED}"

        val result = mutableListOf<CalendarEventItem>()
        runCatching {
            context.contentResolver.query(
                uriBuilder.build(),
                projection,
                selection,
                null,
                "${CalendarContract.Instances.BEGIN} ASC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.EVENT_ID)
                val beginIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.BEGIN)
                val endIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.END)
                val titleIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.TITLE)
                val allDayIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.ALL_DAY)
                val locIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.EVENT_LOCATION)
                val calNameIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.CALENDAR_DISPLAY_NAME)
                val calIdIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.CALENDAR_ID)

                while (cursor.moveToNext()) {
                    val calendarId = cursor.getLong(calIdIdx)
                    if (calendarId.toString() in excludedCalendarIds) continue

                    val begin = cursor.getLong(beginIdx)
                    val end = cursor.getLong(endIdx)
                    val allDay = cursor.getInt(allDayIdx) == 1
                    if (allDay) {
                        // Android 全天日程以 UTC 00:00 存储，UTC+8 查询会捞进昨天事件（end == today），需按日期显式过滤
                        val sDate = runCatching { LocalDate.parse(TimeUtils.utcDateOf(begin)) }.getOrNull()
                        val eDate = runCatching { LocalDate.parse(TimeUtils.utcDateOf(end)) }.getOrNull()
                        if (sDate != null && eDate != null) {
                            if (!eDate.isAfter(today) || sDate.isAfter(endDateInclusive)) continue
                        }
                    }
                    result.add(
                        CalendarEventItem(
                            instance_id = "${cursor.getLong(idIdx)}_$begin",
                            title = cursor.getString(titleIdx).orEmpty(),
                            start = if (allDay) TimeUtils.utcDateOf(begin) else TimeUtils.iso(begin),
                            end = if (allDay) TimeUtils.utcDateOf(end) else TimeUtils.iso(end),
                            all_day = allDay,
                            location = cursor.getString(locIdx),
                            calendar_name = cursor.getString(calNameIdx).orEmpty()
                        )
                    )
                }
            }
        }.getOrNull() ?: return null
        return result
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private companion object {
        const val DEBOUNCE_MS = 30_000L
    }
}
