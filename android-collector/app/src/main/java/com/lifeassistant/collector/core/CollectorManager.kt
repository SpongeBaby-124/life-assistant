package com.lifeassistant.collector.core

import androidx.datastore.preferences.core.booleanPreferencesKey
import com.lifeassistant.collector.data.prefs.PrefsRepository
import com.lifeassistant.collector.data.prefs.RemoteConfigStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 采集器统一调度：单把 Mutex 串行化启停与刷新，杜绝停服后 TOCTOU 重拉起及并发双注册泄漏。
 */
class CollectorManager(
    private val collectors: List<Collector>,
    private val prefs: PrefsRepository,
    private val remoteConfigStore: RemoteConfigStore,
    private val scope: CoroutineScope
) {

    private val _statuses = MutableStateFlow<Map<String, ModuleStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, ModuleStatus>> = _statuses.asStateFlow()

    private val stateMutex = Mutex()

    @Volatile
    private var serviceRunning = false

    private var lastApplied: Pair<Map<String, Boolean>, Boolean>? = null

    init {
        // 仅在模块开关或 sharedMode 实际变化时触发重算与启停，消除 DataStore 任意写触发的 IPC 风暴
        val enabledFlow = prefs.data
            .map { preferences ->
                ModuleIds.ALL.associateWith {
                    preferences[booleanPreferencesKey("module_enabled_$it")]
                        ?: ModuleIds.defaultEnabled(it)
                }
            }
            .distinctUntilChanged()
        val sharedFlow = remoteConfigStore.config
            .map { it.sharedMode }
            .distinctUntilChanged()

        scope.launch {
            remoteConfigStore.ensureLoaded()
            combine(enabledFlow, sharedFlow) { enabled, shared -> enabled to shared }
                .collect { (enabled, shared) ->
                    stateMutex.withLock {
                        recompute(enabled, shared)
                        val key = enabled to shared
                        if (serviceRunning && key != lastApplied) {
                            lastApplied = key
                            applyLocked(enabled, shared)
                        }
                    }
                }
        }
    }

    fun onServiceStarted() {
        serviceRunning = true
        scope.launch {
            remoteConfigStore.ensureLoaded()
            stateMutex.withLock {
                if (!serviceRunning) return@withLock
                val enabled = prefs.enabledModules()
                val shared = remoteConfigStore.config.value.sharedMode
                recompute(enabled, shared)
                lastApplied = enabled to shared
                applyLocked(enabled, shared)
            }
        }
    }

    fun onServiceStopped() {
        serviceRunning = false
        // 立即同步通知各采集器停机，再在互斥锁内收尾清空状态，杜绝在途协程反向重拉起
        collectors.forEach { runCatching { it.stop() } }
        scope.launch {
            stateMutex.withLock {
                if (!serviceRunning) {
                    lastApplied = null
                    collectors.forEach { runCatching { it.stop() } }
                }
            }
        }
    }

    /** UI 回到前台时调用：刷新权限状态并重新应用启停。 */
    fun refresh() {
        scope.launch {
            remoteConfigStore.ensureLoaded()
            stateMutex.withLock {
                val enabled = prefs.enabledModules()
                val shared = remoteConfigStore.config.value.sharedMode
                recompute(enabled, shared)
                if (serviceRunning) {
                    lastApplied = enabled to shared
                    applyLocked(enabled, shared)
                }
            }
        }
    }

    /** 供心跳任务使用：同步计算最新状态并返回。 */
    suspend fun refreshStatusesNow(): Map<String, ModuleStatus> {
        remoteConfigStore.ensureLoaded()
        val enabled = prefs.enabledModules()
        val shared = remoteConfigStore.config.value.sharedMode
        val computed = collectors.associate { it.id to statusOf(it, enabled[it.id] ?: false, shared) }
        _statuses.value = computed
        return computed
    }

    private fun recompute(enabled: Map<String, Boolean>, shared: Boolean) {
        _statuses.value = collectors.associate { c ->
            c.id to statusOf(c, enabled[c.id] ?: false, shared)
        }
    }

    private fun applyLocked(enabled: Map<String, Boolean>, shared: Boolean) {
        if (!serviceRunning) return
        collectors.forEach { c ->
            if (statusOf(c, enabled[c.id] ?: false, shared) == ModuleStatus.OK) {
                runCatching { c.start() }
            } else {
                runCatching { c.stop() }
            }
        }
    }

    private fun statusOf(c: Collector, enabled: Boolean, shared: Boolean): ModuleStatus =
        runCatching { c.currentStatus(enabled, shared) }.getOrDefault(ModuleStatus.ERROR)
}
