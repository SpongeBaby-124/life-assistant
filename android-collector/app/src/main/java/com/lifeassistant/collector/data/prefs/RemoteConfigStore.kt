package com.lifeassistant.collector.data.prefs

import com.lifeassistant.collector.core.AppJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 远程配置内存态：启动时从 DataStore 并发安全载入，拉取成功后原子更新，解绑时可清空复位。
 */
class RemoteConfigStore(private val prefs: PrefsRepository) {

    private val mutex = Mutex()

    @Volatile
    private var loaded: Boolean = false

    private val _config = MutableStateFlow(RemoteConfig())
    val config: StateFlow<RemoteConfig> = _config.asStateFlow()

    /** 并发安全的单次加载屏障，防止冷启动竞态读取到默认 full 配置绕过 sharedMode。 */
    suspend fun ensureLoaded() {
        if (loaded) return
        mutex.withLock {
            if (loaded) return
            _config.value = parse(prefs.remoteConfigJson())
            loaded = true
        }
    }

    suspend fun load() = mutex.withLock {
        _config.value = parse(prefs.remoteConfigJson())
        loaded = true
    }

    suspend fun save(rawJson: String) = mutex.withLock {
        prefs.setRemoteConfig(rawJson, System.currentTimeMillis())
        _config.value = parse(rawJson)
        loaded = true
    }

    /** 解绑或更换凭证时重置内存态为默认配置，避免残留旧租户的 sharedMode/白名单/版本号。 */
    suspend fun reset() = mutex.withLock {
        _config.value = RemoteConfig()
        loaded = true
    }

    private fun parse(raw: String): RemoteConfig {
        if (raw.isBlank()) return RemoteConfig()
        return runCatching {
            AppJson.decodeFromString(RemoteConfig.serializer(), raw)
        }.getOrDefault(RemoteConfig())
    }
}
