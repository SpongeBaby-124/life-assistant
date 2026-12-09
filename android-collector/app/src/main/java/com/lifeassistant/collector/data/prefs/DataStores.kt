package com.lifeassistant.collector.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore

/** 普通偏好（文件名 collector_prefs），含文件损坏自愈处理器避免崩溃。 */
val Context.collectorPrefs: DataStore<Preferences> by preferencesDataStore(
    name = "collector_prefs",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

/** 加密凭证（文件名 collector_secure），含文件损坏自愈处理器避免崩溃。 */
val Context.collectorSecure: DataStore<Preferences> by preferencesDataStore(
    name = "collector_secure",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)
