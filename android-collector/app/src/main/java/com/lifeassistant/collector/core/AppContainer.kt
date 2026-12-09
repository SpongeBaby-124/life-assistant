package com.lifeassistant.collector.core

import android.app.ActivityManager
import android.app.Application
import com.lifeassistant.collector.collect.AlarmCollector
import com.lifeassistant.collector.collect.CalendarCollector
import com.lifeassistant.collector.collect.ConnectivityCollector
import com.lifeassistant.collector.collect.DeviceStateCollector
import com.lifeassistant.collector.collect.HyperOsAssistantAccessibilityService
import com.lifeassistant.collector.collect.HyperOsAssistantCollector
import com.lifeassistant.collector.collect.LocationCollector
import com.lifeassistant.collector.collect.NotificationCollector
import com.lifeassistant.collector.collect.NotificationProbeStore
import com.lifeassistant.collector.collect.NotifyListenerService
import com.lifeassistant.collector.collect.StepsCollector
import com.lifeassistant.collector.collect.UsageCollector
import com.lifeassistant.collector.data.db.CollectorDatabase
import com.lifeassistant.collector.data.prefs.PrefsRepository
import com.lifeassistant.collector.data.prefs.RemoteConfigStore
import com.lifeassistant.collector.data.prefs.collectorPrefs
import com.lifeassistant.collector.data.secure.SecureStore
import com.lifeassistant.collector.net.ApiClient
import com.lifeassistant.collector.service.CollectorService
import com.lifeassistant.collector.todo.PhotoProcessor
import com.lifeassistant.collector.work.HeartbeatEmitter
import com.lifeassistant.collector.work.UploadExecutor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 手写单例容器（无 DI 框架）。
 */
class AppContainer(private val app: Application) {

    /** 供 ViewModel / 调度器使用的应用上下文。 */
    val context: android.content.Context get() = app

    private val exceptionHandler = CoroutineExceptionHandler { _, _ ->
        // 兜底吸收未捕获后台协程异常，绝不让单次后台异步故障直接击穿常驻进程
    }

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + exceptionHandler)

    private val initDone = CompletableDeferred<Unit>()

    val db: CollectorDatabase = CollectorDatabase.build(app)
    val prefs = PrefsRepository(app.collectorPrefs)
    val secureStore = SecureStore(app)
    val remoteConfigStore = RemoteConfigStore(prefs)
    val probeStore = NotificationProbeStore()

    val eventQueue = EventQueue(
        outboxDao = db.outboxDao(),
        pauseChecker = { prefs.isPaused() },
        deviceIdProvider = {
            secureStore.ensureLoaded()
            secureStore.credentials.value?.device_id ?: "unknown"
        }
    )

    val apiClient = ApiClient(secureStore, allowHttpProvider = { prefs.allowInsecureHttp() })
    val configRepository = ConfigRepository(apiClient, prefs, remoteConfigStore)
    val appUpdateManager = AppUpdateManager(app, apiClient, prefs, appScope)
    val maintenance = Maintenance(app, db)
    val photoProcessor = PhotoProcessor(app, db)

    val deviceStateCollector = DeviceStateCollector(app, eventQueue, prefs, appScope)
    val alarmCollector = AlarmCollector(app, eventQueue, prefs, appScope)
    val calendarCollector = CalendarCollector(app, eventQueue, prefs, appScope)
    val connectivityCollector = ConnectivityCollector(app, eventQueue, prefs, remoteConfigStore, appScope)
    val locationCollector = LocationCollector(app, eventQueue, prefs, connectivityCollector, appScope)
    val notificationCollector = NotificationCollector(app)
    val hyperOsAssistantCollector = HyperOsAssistantCollector(app)
    val stepsCollector = StepsCollector(app, eventQueue, prefs, appScope)
    val usageCollector = UsageCollector(app, eventQueue, prefs, appScope)

    val collectorManager = CollectorManager(
        collectors = listOf(
            deviceStateCollector,
            alarmCollector,
            calendarCollector,
            connectivityCollector,
            locationCollector,
            notificationCollector,
            hyperOsAssistantCollector,
            stepsCollector,
            usageCollector
        ),
        prefs = prefs,
        remoteConfigStore = remoteConfigStore,
        scope = appScope
    )

    val heartbeatEmitter = HeartbeatEmitter(
        app, eventQueue, prefs, db, deviceStateCollector, collectorManager
    )
    val uploadExecutor = UploadExecutor(
        context = app,
        db = db,
        api = apiClient,
        prefs = prefs,
        ensureHeartbeat = { heartbeatEmitter.emit() }
    )

    init {
        // 车载蓝牙断开 → 停车单点定位（避免两个采集器直接互相依赖）
        connectivityCollector.parkingFixHandler = { name ->
            locationCollector.requestParkingFix(name)
        }
    }

    data class InventoryScanResult(
        val activeNotificationsScanned: Int,
        val calendarScanned: Boolean,
        val alarmScanned: Boolean,
        val assistantEnabled: Boolean,
        val assistantResult: HyperOsAssistantAccessibilityService.ManualScanResult
    )

    /**
     * 一键全量存量扫描：补齐“安装前/开启前已存在但系统不发新通知”的全部冷启动盲区：
     * 1. 重扫通知栏与澎湃超级岛当前全部挂着的活跃通知；
     * 2. 强制快照未来 7 天日历存量日程；
     * 3. 强制读取系统当前下一个闹钟；
     * 4. 补采当前已连 Wi-Fi 并刷出计步硬件缓存；
     * 5. 启动澎湃负一屏一次性全量抓卡（清空旧指纹缓存并激活 60 秒优先抓取窗口）。
     */
    suspend fun runInventoryScan(): InventoryScanResult = withContext(Dispatchers.IO) {
        awaitInitialized()
        val shared = remoteConfigStore.config.value.sharedMode
        val activeNotifs = if (!shared && prefs.isModuleEnabled(ModuleIds.NOTIFICATION)) {
            NotifyListenerService.rescanActiveNotifications(bypassDedupe = true)
        } else {
            -1
        }

        val calScanned = if (!shared && prefs.isModuleEnabled(ModuleIds.CALENDAR) && calendarCollector.hasRequiredPermissions()) {
            try {
                calendarCollector.snapshot(force = true)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
        } else {
            false
        }

        val alarmScanned = if (!shared && prefs.isModuleEnabled(ModuleIds.ALARM)) {
            try {
                alarmCollector.readAndEnqueue(force = true)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
        } else {
            false
        }

        if (!shared && prefs.isModuleEnabled(ModuleIds.CONNECTIVITY)) {
            runCatching { connectivityCollector.snapshotCurrentState() }
        }
        if (!shared && prefs.isModuleEnabled(ModuleIds.STEPS)) {
            runCatching { stepsCollector.flushHardwareBatch() }
        }

        val assistantEnabled = !shared &&
            prefs.isModuleEnabled(ModuleIds.HYPEROS_ASSISTANT) &&
            hyperOsAssistantCollector.hasRequiredPermissions()
        val assistantResult = if (assistantEnabled) {
            HyperOsAssistantAccessibilityService.armManualRescan(app, clearSeenCache = true)
        } else {
            HyperOsAssistantAccessibilityService.ManualScanResult.ServiceNotConnected
        }

        InventoryScanResult(
            activeNotificationsScanned = activeNotifs,
            calendarScanned = calScanned,
            alarmScanned = alarmScanned,
            assistantEnabled = assistantEnabled,
            assistantResult = assistantResult
        )
    }

    /** 等待本地加密凭证与本地远程配置缓存加载完毕（不等待网络请求），避免冷启动竞态。 */
    suspend fun awaitInitialized() {
        initDone.await()
    }

    fun initialize() {
        appScope.launch {
            try {
                runCatching { secureStore.ensureLoaded() }
                runCatching { remoteConfigStore.ensureLoaded() }
            } finally {
                initDone.complete(Unit)
            }
            // 本地状态就绪后立即尝试启动前台服务，绝不被最长 45s 的网络配置拉取阻塞
            if (secureStore.credentials.value != null && isAppInForeground()) {
                runCatching { CollectorService.start(app) }
            }
            // 后台异步拉取远程配置与清理过期升级包，异常兜底不影响启动流程
            appScope.launch(Dispatchers.IO) {
                runCatching { appUpdateManager.cleanupStaleApks() }
                runCatching { configRepository.fetch(force = false) }
            }
        }
    }

    /** 检查当前进程是否处于前台，避免后台广播冷启进程时触发无意义的前台服务拦截日志。 */
    private fun isAppInForeground(): Boolean = runCatching {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }.getOrDefault(false)
}
