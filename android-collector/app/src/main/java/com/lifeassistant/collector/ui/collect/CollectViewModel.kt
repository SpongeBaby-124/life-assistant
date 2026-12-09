package com.lifeassistant.collector.ui.collect

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.lifeassistant.collector.core.AppContainer
import com.lifeassistant.collector.core.ModuleIds
import com.lifeassistant.collector.core.ModuleStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ModuleUi(
    val id: String,
    val name: String,
    val description: String,
    val enabled: Boolean,
    val status: ModuleStatus,
    val isV2: Boolean
)

data class ProbeEntryUi(
    val timeMs: Long,
    val packageName: String,
    val appName: String,
    val title: String,
    val matchedWhitelist: Boolean,
    val matchLabel: String = ""
)

data class ProbeUi(
    val enabled: Boolean = false,
    val remainingMinutes: Long = 0L,
    val entries: List<ProbeEntryUi> = emptyList()
)

data class CollectUiState(
    val modules: List<ModuleUi> = emptyList(),
    val smsPickupExtractEnabled: Boolean = true,
    val probe: ProbeUi = ProbeUi()
)

class CollectViewModel(private val container: AppContainer) : ViewModel() {

    private val modules = combine(
        container.prefs.data,
        container.collectorManager.statuses,
        container.remoteConfigStore.config
    ) { preferences, statuses, config ->
        ModuleIds.ALL.map { id ->
            ModuleUi(
                id = id,
                name = ModuleIds.displayName(id),
                description = ModuleIds.description(id),
                enabled = preferences[booleanPreferencesKey("module_enabled_$id")]
                    ?: ModuleIds.defaultEnabled(id),
                status = statuses[id] ?: ModuleStatus.DISABLED,
                isV2 = id !in ModuleIds.V1
            )
        }
    }

    /** 30 秒刷新一次当前时间戳，让探针倒计时在界面上实时递减并在到期后自动切换为已关闭。 */
    private val probeTicker = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(30_000L)
        }
    }

    private val probe = combine(
        container.probeStore.enabledUntilMs,
        container.probeStore.entries,
        probeTicker
    ) { untilMs, entries, now ->
        val remainingMs = (untilMs - now).coerceAtLeast(0L)
        val remainingMin = if (remainingMs > 0L) ((remainingMs + 59_999L) / 60_000L) else 0L
        ProbeUi(
            enabled = now < untilMs,
            remainingMinutes = remainingMin,
            entries = entries.map {
                ProbeEntryUi(
                    timeMs = it.timeMs,
                    packageName = it.packageName,
                    appName = it.appName,
                    title = it.title,
                    matchedWhitelist = it.matchedWhitelist,
                    matchLabel = it.matchLabel
                )
            }
        )
    }

    val state: StateFlow<CollectUiState> = combine(
        modules,
        container.prefs.smsPickupExtractFlow,
        probe
    ) { moduleList, smsExtractEnabled, probeState ->
        CollectUiState(
            modules = moduleList,
            smsPickupExtractEnabled = smsExtractEnabled,
            probe = probeState
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CollectUiState())

    fun setModuleEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch { container.prefs.setModuleEnabled(id, enabled) }
    }

    fun setSmsPickupExtractEnabled(enabled: Boolean) {
        viewModelScope.launch { container.prefs.setSmsPickupExtractEnabled(enabled) }
    }

    fun refresh() {
        container.collectorManager.refresh()
    }

    fun enableProbe() {
        container.probeStore.enable(30)
    }

    fun disableProbe() {
        container.probeStore.disable()
    }

    companion object {
        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { CollectViewModel(container) }
        }
    }
}
