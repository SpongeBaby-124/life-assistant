package com.lifeassistant.collector.work

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.lifeassistant.collector.BuildConfig
import com.lifeassistant.collector.collect.DeviceStateCollector
import com.lifeassistant.collector.core.AppJson
import com.lifeassistant.collector.core.CollectorManager
import com.lifeassistant.collector.core.EventQueue
import com.lifeassistant.collector.core.HeartbeatPayload
import com.lifeassistant.collector.data.db.CollectorDatabase
import com.lifeassistant.collector.data.prefs.PrefsRepository

/**
 * 生成 device.heartbeat（含暂停标记、待传数量与各模块状态）。
 */
class HeartbeatEmitter(
    private val context: Context,
    private val queue: EventQueue,
    private val prefs: PrefsRepository,
    private val db: CollectorDatabase,
    private val deviceStateCollector: DeviceStateCollector,
    private val collectorManager: CollectorManager
) {

    suspend fun emit() {
        val level = deviceStateCollector.currentBatteryLevel().coerceAtLeast(0)
        val charging = deviceStateCollector.isCurrentlyCharging()
        val modules = collectorManager.refreshStatusesNow()
            .mapValues { (_, status) -> status.wireValue }

        val payload = HeartbeatPayload(
            app_version = BuildConfig.VERSION_NAME,
            os_sdk = Build.VERSION.SDK_INT,
            battery = level,
            charging = charging,
            network = currentNetworkType(),
            paused = prefs.isPaused(),
            outbox_pending = db.outboxDao().count(),
            photo_pending = db.photoQueueDao().pendingCount(),
            modules = modules
        )
        queue.enqueue(
            "device.heartbeat",
            AppJson.encodeToJsonElement(HeartbeatPayload.serializer(), payload)
        )
    }

    private fun currentNetworkType(): String {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return "none"
        val capabilities = runCatching {
            manager.getNetworkCapabilities(manager.activeNetwork)
        }.getOrNull() ?: return "none"
        return when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> "other"
        }
    }
}
