package com.lifeassistant.collector

import android.app.Application
import com.lifeassistant.collector.core.AppContainer
import com.lifeassistant.collector.service.Notifications
import com.lifeassistant.collector.work.ConfigScheduler
import com.lifeassistant.collector.work.HeartbeatScheduler
import kotlinx.coroutines.launch

class App : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        Notifications.createChannels(this)
        container = AppContainer(this)
        container.initialize()
        // 仅在已绑定服务器凭证时排期，避免未绑定或解绑后后台周期唤醒写脏数据
        container.appScope.launch {
            container.awaitInitialized()
            if (container.secureStore.credentials.value != null) {
                val interval = container.prefs.uploadIntervalMin()
                HeartbeatScheduler.scheduleAligned(this@App, interval)
                ConfigScheduler.schedulePeriodic(this@App)
            } else {
                HeartbeatScheduler.cancelAll(this@App)
                ConfigScheduler.cancel(this@App)
            }
        }
    }

    companion object {
        lateinit var instance: App
            private set
    }
}
