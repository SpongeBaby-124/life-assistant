package com.lifeassistant.collector.core

import com.lifeassistant.collector.data.prefs.PrefsRepository
import com.lifeassistant.collector.data.prefs.RemoteConfig
import com.lifeassistant.collector.data.prefs.RemoteConfigStore
import com.lifeassistant.collector.net.ApiClient
import com.lifeassistant.collector.net.ApiResult

/**
 * 远程配置拉取：App 启动（距上次 > 1 小时）、每 6 小时、设置页手动触发。
 */
class ConfigRepository(
    private val api: ApiClient,
    private val prefs: PrefsRepository,
    private val remoteConfigStore: RemoteConfigStore
) {

    sealed class FetchResult {
        data object Applied : FetchResult()
        data object Unchanged : FetchResult()
        data object Skipped : FetchResult()
        data object NotConfigured : FetchResult()
        data class Failed(val message: String) : FetchResult()
    }

    suspend fun fetch(force: Boolean): FetchResult {
        val last = prefs.remoteConfigFetchedAt()
        if (!force && System.currentTimeMillis() - last < ONE_HOUR_MS) {
            return FetchResult.Skipped
        }

        remoteConfigStore.ensureLoaded()
        val savedEtag = prefs.remoteConfigEtag()
        val knownVersion = remoteConfigStore.config.value.version
        val etagToSend = savedEtag.ifBlank {
            if (knownVersion > 0) "\"v$knownVersion\"" else ""
        }
        return when (val result = api.fetchConfig(etagToSend)) {
            is ApiResult.Success -> {
                val rawJson = AppJson.encodeToString(RemoteConfig.serializer(), result.value.config)
                val newEtag = result.value.etag ?: "\"v${result.value.config.version}\""
                prefs.setRemoteConfig(rawJson, System.currentTimeMillis(), etag = newEtag)
                remoteConfigStore.load()
                FetchResult.Applied
            }

            ApiResult.NotModified -> {
                prefs.setRemoteConfigFetchedAt(System.currentTimeMillis())
                FetchResult.Unchanged
            }

            ApiResult.NotConfigured -> FetchResult.NotConfigured

            is ApiResult.AuthInvalid -> {
                prefs.setAuthInvalid(true)
                FetchResult.Failed("鉴权失败，请检查配置")
            }

            is ApiResult.Retryable -> FetchResult.Failed(result.message)
            is ApiResult.BadRequest -> FetchResult.Failed(result.message)
            is ApiResult.Fatal -> FetchResult.Failed(result.message)
            is ApiResult.TooLarge -> FetchResult.Failed(result.message)
        }
    }

    private companion object {
        const val ONE_HOUR_MS = 60L * 60_000L
    }
}
