package com.lifeassistant.collector.collect

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import androidx.core.content.ContextCompat
import com.lifeassistant.collector.core.AppJson
import com.lifeassistant.collector.core.Collector
import com.lifeassistant.collector.core.EventQueue
import com.lifeassistant.collector.core.GeoFilter
import com.lifeassistant.collector.core.GeoParkedPayload
import com.lifeassistant.collector.core.GeoPointPayload
import com.lifeassistant.collector.core.ModuleIds
import com.lifeassistant.collector.core.ModuleStatus
import com.lifeassistant.collector.data.prefs.PrefsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * 无 GMS 低频网络定位。
 * - 已知 Wi-Fi 时零定位请求；
 * - 移动 5 分钟 / 静止 30 分钟 / 无计步权限 20 分钟；
 * - 仅用 NETWORK_PROVIDER 常规循环，停车时 GPS + 网络并行单次定位。
 */
class LocationCollector(
    private val context: Context,
    private val queue: EventQueue,
    private val prefs: PrefsRepository,
    private val connectivity: ConnectivityCollector,
    private val scope: CoroutineScope
) : Collector {

    override val id: String = ModuleIds.LOCATION
    override val allowedInSharedMode: Boolean = false

    @Volatile
    private var started = false
    private var loopJob: Job? = null
    private var sensorManager: SensorManager? = null
    private var stepListener: SensorEventListener? = null

    @Volatile
    private var hasStepSensor = false

    private val stepWindow = ArrayDeque<Pair<Long, Float>>()
    private val emitMutex = Mutex()

    private val locationManager by lazy { context.getSystemService(LocationManager::class.java) }

    override fun hasRequiredPermissions(): Boolean {
        val fineOrCoarse =
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val background = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_BACKGROUND_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val locationEnabled = runCatching { locationManager?.isLocationEnabled == true }.getOrDefault(false)
        return fineOrCoarse && background && locationEnabled
    }

    override fun currentStatus(enabled: Boolean, sharedMode: Boolean): ModuleStatus = when {
        !enabled -> ModuleStatus.DISABLED
        sharedMode && !allowedInSharedMode -> ModuleStatus.SHARED_BLOCKED
        !hasRequiredPermissions() -> ModuleStatus.NO_PERMISSION
        else -> ModuleStatus.OK
    }

    @Synchronized
    override fun start() {
        if (started) return
        started = true
        startStepSensor()
        loopJob = scope.launch(Dispatchers.Default) {
            connectivity.isOnKnownWifi.collectLatest { onKnownWifi ->
                if (onKnownWifi) return@collectLatest
                while (isActive) {
                    delay(intervalMs())
                    collectPoint()
                }
            }
        }
    }

    @Synchronized
    override fun stop() {
        if (!started) return
        started = false
        loopJob?.cancel()
        loopJob = null
        stepListener?.let { listener ->
            runCatching { sensorManager?.unregisterListener(listener) }
        }
        stepListener = null
        sensorManager = null
        hasStepSensor = false
        synchronized(stepWindow) { stepWindow.clear() }
    }

    val isRunning: Boolean get() = started

    private fun intervalMs(): Long = when {
        !hasStepSensor -> NO_STEP_SENSOR_INTERVAL_MS // 无计步权限：20 分钟保守采集
        isMoving() -> MOVING_INTERVAL_MS
        else -> STILL_INTERVAL_MS
    }

    // ---------- 常规低频采集 ----------

    private suspend fun collectPoint() {
        if (!started || prefs.isPaused() || !hasRequiredPermissions()) return
        val manager = locationManager ?: return
        val netEnabled = runCatching { manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)
        if (!netEnabled) return

        val location = requestSingle(manager, LocationManager.NETWORK_PROVIDER, SINGLE_FIX_TIMEOUT_MS) ?: return
        val accuracy = location.accuracy.toDouble()
        val now = System.currentTimeMillis()
        val last = prefs.lastGeo()
        if (GeoFilter.shouldDrop(
                accuracyM = accuracy,
                lat = location.latitude,
                lng = location.longitude,
                lastLat = last?.lat,
                lastLng = last?.lng,
                lastReportedAtMs = last?.reportedAtMs ?: 0L,
                nowMs = now
            )
        ) return

        emitMutex.withLock {
            val accepted = queue.enqueue(
                "geo.point",
                AppJson.encodeToJsonElement(
                    GeoPointPayload.serializer(),
                    GeoPointPayload(
                        lat = location.latitude,
                        lng = location.longitude,
                        accuracy_m = accuracy,
                        provider = "network",
                        moving = isMoving()
                    )
                )
            )
            if (accepted) {
                prefs.setLastGeo(location.latitude, location.longitude, now)
            }
        }
    }

    // ---------- 停车单点定位 ----------

    fun requestParkingFix(btName: String) {
        scope.launch(Dispatchers.Default) {
            // 严格遵守位置模块开关、暂停态与运行态，绝不在用户关闭位置模块时偷跑 GPS
            if (!started || prefs.isPaused() || !prefs.isModuleEnabled(ModuleIds.LOCATION) || !hasRequiredPermissions()) {
                return@launch
            }
            val manager = locationManager ?: return@launch
            val providers = listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER
            ).filter { p -> runCatching { manager.isProviderEnabled(p) }.getOrDefault(false) }
            if (providers.isEmpty()) return@launch

            val results = providers
                .map { provider -> async { requestSingle(manager, provider, PARKING_FIX_TIMEOUT_MS) } }
                .awaitAll()
                .filterNotNull()
                // 过滤 accuracy <= 0f 的脏点与超差定位，避免 0f 脏点击败高精度 GPS
                .filter { it.accuracy > 0f && it.accuracy.toDouble() <= GeoFilter.MAX_ACCURACY_M }
            val best = results.minByOrNull { it.accuracy } ?: return@launch

            val lat = Math.round(best.latitude * 10000.0) / 10000.0
            val lng = Math.round(best.longitude * 10000.0) / 10000.0
            emitMutex.withLock {
                queue.enqueue(
                    "geo.parked",
                    AppJson.encodeToJsonElement(
                        GeoParkedPayload.serializer(),
                        GeoParkedPayload(
                            lat = lat,
                            lng = lng,
                            accuracy_m = best.accuracy.toDouble(),
                            provider = best.provider ?: "gps",
                            bt_name = btName
                        )
                    )
                )
            }
        }
    }

    // ---------- 单次定位 ----------

    private suspend fun requestSingle(
        manager: LocationManager,
        provider: String,
        timeoutMs: Long
    ): Location? {
        val enabled = runCatching { manager.isProviderEnabled(provider) }.getOrDefault(false)
        if (!enabled) return null
        return if (Build.VERSION.SDK_INT >= 30) {
            val signal = CancellationSignal()
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { continuation ->
                    try {
                        manager.getCurrentLocation(
                            provider,
                            signal,
                            ContextCompat.getMainExecutor(context)
                        ) { location ->
                            if (continuation.isActive) continuation.resume(location)
                        }
                        continuation.invokeOnCancellation { runCatching { signal.cancel() } }
                    } catch (_: SecurityException) {
                        if (continuation.isActive) continuation.resume(null)
                    } catch (_: IllegalArgumentException) {
                        if (continuation.isActive) continuation.resume(null)
                    }
                }
            }
        } else {
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { continuation ->
                    val listener = object : LocationListener {
                        override fun onLocationChanged(location: Location) {
                            if (continuation.isActive) continuation.resume(location)
                        }

                        @Deprecated("Deprecated in API 29")
                        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {
                            // no-op
                        }

                        override fun onProviderEnabled(provider: String) {
                            // no-op
                        }

                        override fun onProviderDisabled(provider: String) {
                            // no-op
                        }
                    }
                    try {
                        @Suppress("DEPRECATION")
                        manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                        continuation.invokeOnCancellation { runCatching { manager.removeUpdates(listener) } }
                    } catch (_: SecurityException) {
                        if (continuation.isActive) continuation.resume(null)
                    } catch (_: IllegalArgumentException) {
                        if (continuation.isActive) continuation.resume(null)
                    }
                }
            }
        }
    }

    // ---------- 运动状态（步数传感器） ----------

    private fun startStepSensor() {
        if (ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACTIVITY_RECOGNITION
            ) != PackageManager.PERMISSION_GRANTED
        ) return
        val manager = context.getSystemService(SensorManager::class.java) ?: return
        val sensor = manager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val value = event.values.getOrNull(0) ?: return
                val now = System.currentTimeMillis()
                synchronized(stepWindow) {
                    stepWindow.addLast(now to value)
                    while (stepWindow.isNotEmpty() && now - stepWindow.first().first > STEP_WINDOW_MS) {
                        stepWindow.removeFirst()
                    }
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                // no-op
            }
        }
        // 使用 60 秒硬件批处理延迟，减少行走期间对主 CPU 的唤醒
        val registered = runCatching {
            manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, 60_000_000)
        }.getOrDefault(false)
        if (registered) {
            hasStepSensor = true
            sensorManager = manager
            stepListener = listener
        }
    }

    private fun isMoving(): Boolean {
        if (!hasStepSensor) return false
        val now = System.currentTimeMillis()
        val snapshot = synchronized(stepWindow) {
            // 读取时实时淘汰超过 5 分钟的旧步数样本，彻底解决静止后永久卡死 5 分钟高频定位耗电
            while (stepWindow.isNotEmpty() && now - stepWindow.first().first > STEP_WINDOW_MS) {
                stepWindow.removeFirst()
            }
            stepWindow.toList()
        }
        if (snapshot.size < 2) return false
        return snapshot.last().second - snapshot.first().second >= 15f
    }

    private companion object {
        const val MOVING_INTERVAL_MS = 5L * 60_000L
        const val STILL_INTERVAL_MS = 30L * 60_000L
        const val NO_STEP_SENSOR_INTERVAL_MS = 20L * 60_000L
        const val SINGLE_FIX_TIMEOUT_MS = 10_000L
        const val PARKING_FIX_TIMEOUT_MS = 12_000L
        const val STEP_WINDOW_MS = 5L * 60_000L
    }
}
