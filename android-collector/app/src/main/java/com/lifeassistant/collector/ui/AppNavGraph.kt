package com.lifeassistant.collector.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.SpaceDashboard
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.lifeassistant.collector.App
import com.lifeassistant.collector.ui.camera.CameraScreen
import com.lifeassistant.collector.ui.collect.CollectViewModel
import com.lifeassistant.collector.ui.data.DataScreen
import com.lifeassistant.collector.ui.data.DataViewModel
import com.lifeassistant.collector.ui.home.HomeScreen
import com.lifeassistant.collector.ui.home.HomeViewModel
import com.lifeassistant.collector.ui.keepalive.KeepAliveScreen
import com.lifeassistant.collector.ui.mihealth.MiHealthScreen
import com.lifeassistant.collector.ui.mihealth.MiHealthViewModel
import com.lifeassistant.collector.ui.settings.SettingsScreen
import com.lifeassistant.collector.ui.settings.SettingsViewModel

private data class MainTab(val route: String, val label: String, val icon: ImageVector)

@Composable
fun AppNavGraph() {
    val navController = rememberNavController()
    val context = LocalContext.current
    val container = (context.applicationContext as App).container

    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route

    val outboxCount by container.db.outboxDao().countFlow().collectAsStateWithLifecycle(initialValue = 0)
    val photoPendingCount by container.db.photoQueueDao().pendingCountFlow().collectAsStateWithLifecycle(initialValue = 0)
    val totalPending = outboxCount + photoPendingCount

    val tabs = listOf(
        MainTab("home", "概览", Icons.Rounded.SpaceDashboard),
        MainTab("data", "数据", Icons.Rounded.CloudSync)
    )
    val showBottomBar = tabs.any { it.route == currentRoute }

    fun navigateSingleTop(route: String) {
        navController.navigate(route) {
            launchSingleTop = true
        }
    }

    fun safePopBackStack() {
        val current = navController.currentBackStackEntry
        if (current?.lifecycle?.currentState == Lifecycle.State.RESUMED &&
            navController.previousBackStackEntry != null
        ) {
            navController.popBackStack()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            if (showBottomBar) {
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface,
                    tonalElevation = 2.dp
                ) {
                    tabs.forEach { tab ->
                        NavigationBarItem(
                            selected = currentRoute == tab.route,
                            onClick = {
                                navController.navigate(tab.route) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = {
                                if (tab.route == "data" && totalPending > 0) {
                                    BadgedBox(
                                        badge = {
                                            Badge {
                                                Text(if (totalPending > 99) "99+" else "$totalPending")
                                            }
                                        }
                                    ) {
                                        Icon(tab.icon, contentDescription = tab.label)
                                    }
                                } else {
                                    Icon(tab.icon, contentDescription = tab.label)
                                }
                            },
                            label = { Text(tab.label) }
                        )
                    }
                }
            }
        }
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = "home",
            modifier = Modifier.padding(padding)
        ) {
            composable("home") {
                val homeVm: HomeViewModel = viewModel(factory = HomeViewModel.factory(container))
                val collectVm: CollectViewModel = viewModel(factory = CollectViewModel.factory(container))
                HomeScreen(
                    viewModel = homeVm,
                    collectViewModel = collectVm,
                    updateManager = container.appUpdateManager,
                    dismissedUpdateCodeFlow = container.prefs.dismissedUpdateCodeFlow,
                    onOpenCamera = { navigateSingleTop("camera") },
                    onOpenKeepAlive = { navigateSingleTop("keepalive") },
                    onOpenSettings = { navigateSingleTop("settings") },
                    onOpenData = {
                        navController.navigate("data") {
                            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    }
                )
            }
            composable("data") {
                val dataVm: DataViewModel = viewModel(factory = DataViewModel.factory(container))
                DataScreen(viewModel = dataVm)
            }
            composable("settings") {
                val settingsVm: SettingsViewModel = viewModel(factory = SettingsViewModel.factory(container))
                SettingsScreen(
                    viewModel = settingsVm,
                    updateManager = container.appUpdateManager,
                    onBack = ::safePopBackStack,
                    onOpenKeepAlive = { navigateSingleTop("keepalive") },
                    onOpenMiHealth = { navigateSingleTop("mihealth") }
                )
            }
            composable("mihealth") {
                val miVm: MiHealthViewModel = viewModel(factory = MiHealthViewModel.factory(container))
                MiHealthScreen(
                    viewModel = miVm,
                    onBack = ::safePopBackStack
                )
            }
            composable("camera") {
                CameraScreen(onDone = ::safePopBackStack)
            }
            composable("keepalive") {
                KeepAliveScreen(onBack = ::safePopBackStack)
            }
        }
    }
}
