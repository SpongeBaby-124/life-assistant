package com.lifeassistant.collector.collect

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 通知探针：仅内存态，不落盘、不上传、不记录正文。
 * 开启 30 分钟后自动失效（进程重启或手动关闭立即清空内存条目，更安全）。
 */
class NotificationProbeStore {

    data class Entry(
        val timeMs: Long,
        val packageName: String,
        val appName: String,
        val title: String,
        val matchedWhitelist: Boolean,
        val matchLabel: String = ""
    )

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    private val _enabledUntilMs = MutableStateFlow(0L)
    val enabledUntilMs: StateFlow<Long> = _enabledUntilMs.asStateFlow()

    fun enable(minutes: Long = 30L) {
        _enabledUntilMs.value = System.currentTimeMillis() + minutes * 60_000L
    }

    fun disable() {
        _enabledUntilMs.value = 0L
        _entries.value = emptyList()
    }

    fun isEnabled(): Boolean = System.currentTimeMillis() < _enabledUntilMs.value

    fun record(entry: Entry) {
        if (!isEnabled()) return
        _entries.update { current -> (listOf(entry) + current).take(MAX_ENTRIES) }
    }

    private companion object {
        const val MAX_ENTRIES = 50
    }
}
