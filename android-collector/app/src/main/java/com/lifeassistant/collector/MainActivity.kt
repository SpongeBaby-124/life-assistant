package com.lifeassistant.collector

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.lifeassistant.collector.service.CollectorService
import com.lifeassistant.collector.ui.AppNavGraph
import com.lifeassistant.collector.ui.theme.LifeAssistantTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            LifeAssistantTheme {
                AppNavGraph()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val container = (application as App).container
        container.collectorManager.refresh()
        if (container.secureStore.credentials.value != null) {
            runCatching { CollectorService.start(this) }
        }
    }
}
