package com.lifeassistant.collector.collect

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.lifeassistant.collector.core.AppJson
import com.lifeassistant.collector.core.BtPayload
import com.lifeassistant.collector.core.Collector
import com.lifeassistant.collector.core.EventQueue
import com.lifeassistant.collector.core.ModuleIds
import com.lifeassistant.collector.core.ModuleStatus
import com.lifeassistant.collector.core.WifiPayload
import com.lifeassistant.collector.data.prefs.PrefsRepository
import com.lifeassistant.collector.data.prefs.RemoteConfigStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Wi-Fi 与蓝牙连接采集。
 * - SSID 清洗后仅在变化时上报；
 * - isOnKnownWifi 供 LocationCollector 订阅（已知 Wi-Fi 时零定位）；
 * - 车载蓝牙断开触发停车单点定位。
 */
class ConnectivityCollector(
    private val context: Context,
    private val queue: EventQueue,
    private val prefs: PrefsRepository,
    private val remoteConfigStore: RemoteConfigStore,
    private val scope: CoroutineScope
) : Collector {

    override val id: String = ModuleIds.CONNECTIVITY
    override val allowedInSharedMode: Boolean = false

    @Volatile
    private var currentSsid: String? = null

    @Volatile
    private var started = false
    private var configJob: Job? = null

    private val wifiLock = Any()
    private val activeWifiNetworks = LinkedHashMap<Network, String?>()
    private val lastCarBtDisconnectMs = HashMap<String, Long>()

    private val _isOnKnownWifi = MutableStateFlow(false)
    val isOnKnownWifi: StateFlow<Boolean> = _isOnKnownWifi.asStateFlow()

    /** 由 LocationCollector 注入，避免循环依赖。 */
    var parkingFixHandler: ((String) -> Unit)? = null

    private val connectivityManager by lazy {
        context.getSystemService(ConnectivityManager::class.java)
    }
    private val wifiManager by lazy {
        context.applicationContext.getSystemService(WifiManager::class.java)
    }

    override fun hasRequiredPermissions(): Boolean {
        // Android 10+ 读取真实 Wi-Fi SSID 必须具备精确定位权限（仅粗略定位恒返回 <unknown ssid>）
        val locationOk = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val btOk = if (Build.VERSION.SDK_INT >= 31) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else true
        return locationOk && btOk
    }

    override fun currentStatus(enabled: Boolean, sharedMode: Boolean): ModuleStatus = when {
        !enabled -> ModuleStatus.DISABLED
        sharedMode && !allowedInSharedMode -> ModuleStatus.SHARED_BLOCKED
        !hasRequiredPermissions() -> ModuleStatus.NO_PERMISSION
        else -> ModuleStatus.OK
    }

    @Synchronized
    override fun start() {
        if (started) return
        started = true
        registerWifiCallback()
        registerBluetoothReceiver()
        configJob = scope.launch {
            remoteConfigStore.config.collect { recomputeKnownWifi() }
        }
    }

    @Synchronized
    override fun stop() {
        if (!started) return
        started = false
        configJob?.cancel()
        configJob = null
        runCatching { connectivityManager.unregisterNetworkCallback(networkCallback) }
        runCatching { context.unregisterReceiver(btReceiver) }
        // 停机时清空当前 Wi-Fi 状态并复位 _isOnKnownWifi，防止永久卡死 true 饿死 LocationCollector
        synchronized(wifiLock) {
            activeWifiNetworks.clear()
            currentSsid = null
        }
        _isOnKnownWifi.value = false
    }

    val isRunning: Boolean get() = started

    /** 主动补扫当前已连接的 Wi-Fi 状态（用于存量扫描）。 */
    fun snapshotCurrentState() {
        if (!hasRequiredPermissions()) return
        val activeNet = runCatching { connectivityManager.activeNetwork }.getOrNull() ?: return
        val caps = runCatching { connectivityManager.getNetworkCapabilities(activeNet) }.getOrNull() ?: return
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return
        val wifiInfo = caps.transportInfo as? WifiInfo
        // 先 cleanSsid 再回退：Android 12+ 未带 FLAG 时 wifiInfo.ssid 恒为非空 "<unknown ssid>"，不能用 ?: 直接判断
        val ssid = cleanSsid(wifiInfo?.ssid)
            ?: cleanSsid(runCatching { @Suppress("DEPRECATION") wifiManager.connectionInfo?.ssid }.getOrNull())
        handleWifiSsid(activeNet, ssid)
    }

    // ---------- Wi-Fi ----------

    private fun registerWifiCallback() {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        runCatching {
            connectivityManager.registerNetworkCallback(request, networkCallback)
        }
    }

    // Android 12+ 必须在 NetworkCallback 构造函数中传 FLAG_INCLUDE_LOCATION_INFO，
    // 否则 transportInfo 中的 WifiInfo.ssid 会被系统脱敏为 <unknown ssid>
    private val networkCallback: ConnectivityManager.NetworkCallback =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    val wifiInfo = networkCapabilities.transportInfo as? WifiInfo
                    val ssid = cleanSsid(wifiInfo?.ssid)
                        ?: cleanSsid(runCatching { @Suppress("DEPRECATION") wifiManager.connectionInfo?.ssid }.getOrNull())
                    handleWifiSsid(network, ssid)
                }

                override fun onAvailable(network: Network) {
                    val ssid = cleanSsid(runCatching { @Suppress("DEPRECATION") wifiManager.connectionInfo?.ssid }.getOrNull())
                    handleWifiSsid(network, ssid)
                }

                override fun onLost(network: Network) {
                    handleWifiLost(network)
                }
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    val ssid = cleanSsid(runCatching { @Suppress("DEPRECATION") wifiManager.connectionInfo?.ssid }.getOrNull())
                    handleWifiSsid(network, ssid)
                }

                override fun onAvailable(network: Network) {
                    val ssid = cleanSsid(runCatching { @Suppress("DEPRECATION") wifiManager.connectionInfo?.ssid }.getOrNull())
                    handleWifiSsid(network, ssid)
                }

                override fun onLost(network: Network) {
                    handleWifiLost(network)
                }
            }
        }

    private fun handleWifiSsid(network: Network, cleanedSsid: String?) {
        val ssidToEmit: String? = synchronized(wifiLock) {
            activeWifiNetworks[network] = cleanedSsid ?: activeWifiNetworks[network]
            val effective = cleanedSsid ?: return@synchronized null
            if (effective == currentSsid) return@synchronized null
            currentSsid = effective
            effective
        }
        recomputeKnownWifi()
        if (ssidToEmit == null) return
        scope.launch(Dispatchers.IO) {
            val accepted = queue.enqueue(
                "net.wifi",
                AppJson.encodeToJsonElement(
                    WifiPayload.serializer(),
                    WifiPayload(state = "connected", ssid = ssidToEmit)
                )
            )
            // 暂停期未入队时回退游标，确保恢复后若仍连该 Wi-Fi 能补报
            if (!accepted) {
                synchronized(wifiLock) {
                    if (currentSsid == ssidToEmit) currentSsid = null
                }
            }
        }
    }

    private fun handleWifiLost(network: Network) {
        val disconnectedSsid: String? = synchronized(wifiLock) {
            activeWifiNetworks.remove(network)
            // 多 WLAN / Mesh 漫游时若仍有其他活跃 Wi-Fi，切换过去不误报断连
            if (activeWifiNetworks.isNotEmpty()) {
                val fallback = activeWifiNetworks.values.lastOrNull { it != null }
                if (fallback != null) {
                    currentSsid = fallback
                }
                return@synchronized null
            }
            val last = currentSsid
            currentSsid = null
            last
        }
        recomputeKnownWifi()
        if (disconnectedSsid == null) return
        scope.launch(Dispatchers.IO) {
            queue.enqueue(
                "net.wifi",
                AppJson.encodeToJsonElement(
                    WifiPayload.serializer(),
                    WifiPayload(state = "disconnected", ssid = disconnectedSsid)
                )
            )
        }
    }

    private fun cleanSsid(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        val wasQuoted = trimmed.length >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")
        val ssid = if (wasQuoted) trimmed.substring(1, trimmed.length - 1) else trimmed
        if (ssid.isEmpty() || ssid == "<unknown ssid>") return null
        // 仅在无引号且为纯十六进制长串时过滤系统返回的裸 0x 字节串，避免误杀合法以 "0x" 开头的 Wi-Fi 名称
        if (!wasQuoted && HEX_SSID_RE.matches(ssid)) return null
        return ssid
    }

    private fun recomputeKnownWifi() {
        val ssid = currentSsid
        _isOnKnownWifi.value =
            ssid != null && remoteConfigStore.config.value.known_wifi_ssids.contains(ssid)
    }

    // ---------- 蓝牙 ----------

    private fun registerBluetoothReceiver() {
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        runCatching {
            ContextCompat.registerReceiver(context, btReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val device = (if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }) ?: return

            if (Build.VERSION.SDK_INT >= 31 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val name = runCatching { device.name }.getOrNull() ?: return

            when (action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> scope.launch(Dispatchers.IO) {
                    queue.enqueue(
                        "bt.device",
                        AppJson.encodeToJsonElement(
                            BtPayload.serializer(),
                            BtPayload(state = "connected", name = name)
                        )
                    )
                }

                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    scope.launch(Dispatchers.IO) {
                        queue.enqueue(
                            "bt.device",
                            AppJson.encodeToJsonElement(
                                BtPayload.serializer(),
                                BtPayload(state = "disconnected", name = name)
                            )
                        )
                    }
                    if (remoteConfigStore.config.value.car_bt_names.contains(name)) {
                        // 车载双模蓝牙（HFP/A2DP）断开常连发多条广播，20 秒同设备防抖避免重复拉起多次 GPS 停车定位
                        val now = System.currentTimeMillis()
                        val shouldTrigger = synchronized(lastCarBtDisconnectMs) {
                            val prev = lastCarBtDisconnectMs[name] ?: 0L
                            if (now - prev >= CAR_BT_PARKING_DEBOUNCE_MS) {
                                lastCarBtDisconnectMs[name] = now
                                true
                            } else {
                                false
                            }
                        }
                        if (shouldTrigger) {
                            parkingFixHandler?.invoke(name)
                        }
                    }
                }
            }
        }
    }

    private companion object {
        val HEX_SSID_RE = Regex("^0x[0-9a-fA-F]{6,}$")
        const val CAR_BT_PARKING_DEBOUNCE_MS = 20_000L
    }
}
