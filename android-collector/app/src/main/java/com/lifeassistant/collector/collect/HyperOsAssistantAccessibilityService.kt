package com.lifeassistant.collector.collect

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.lifeassistant.collector.App
import com.lifeassistant.collector.core.AppJson
import com.lifeassistant.collector.core.HyperOsAssistantParser
import com.lifeassistant.collector.core.ModuleIds
import com.lifeassistant.collector.core.NotifyRawPayload
import com.lifeassistant.collector.core.Redactor
import com.lifeassistant.collector.core.TimeUtils
import com.lifeassistant.collector.work.UploadScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

/**
 * 极窄单包名无障碍服务：
 * - 在 XML 与代码双重硬锁，仅监听小米澎湃负一屏 / 智能助理（com.miui.personalassistant）；
 * - 绝不监听微信、QQ、支付宝、短信、银行或任何其他应用；
 * - 兼容澎湃 OS 负一屏作为桌面嵌入式交互窗口（遍历 windows + rootInActiveWindow + event.source 回溯）；
 * - 仅提取负一屏上的快递卡片（待取件/运输中/取件码）与出行卡片（高铁/航班），持久化哈希去重后入队；
 * - 支持手动一键「读取负一屏」：清空去重缓存并在 60 秒内加速捕获存量卡片并给出轻提示。
 */
class HyperOsAssistantAccessibilityService : AccessibilityService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scanMutex = Mutex()
    private var debounceJob: Job? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = WeakReference(this)
        // 连接时立即尝试扫一遍当前交互窗口，若用户已在负一屏则不漏存量卡片
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(500L)
            scanAssistantCards(eventRoot = null, forceNotifyManual = false)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString().orEmpty()
        if (pkg != TARGET_PACKAGE) return

        val nowMs = System.currentTimeMillis()
        val manualArmed = nowMs < manualRescanUntilMs
        val preSyncArmed = nowMs < preSyncUntilMs
        val delayMs = if (manualArmed || preSyncArmed) MANUAL_DEBOUNCE_MS else AUTO_DEBOUNCE_MS

        // 防抖期间不在主线程做任何跨进程 parent 回溯，等待渲染稳定后在 IO 线程统一实时取树；
        // 且仅取消等待中的防抖 Job，不腰斩已进入 scanMutex 的入队与去重落盘事务。
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(delayMs)
            scanAssistantCards(eventRoot = null, forceNotifyManual = manualArmed)
        }
    }

    override fun onInterrupt() {
        debounceJob?.cancel()
    }

    override fun onDestroy() {
        if (activeInstance?.get() === this) {
            activeInstance = null
        }
        debounceJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    /** 主动扫描当前所有属于 com.miui.personalassistant 的交互窗口，返回 (发现卡片数, 新入队数)。 */
    internal suspend fun scanAssistantCards(
        eventRoot: AccessibilityNodeInfo? = null,
        forceNotifyManual: Boolean = false,
        clearSeenCacheBeforeScan: Boolean = false
    ): ScanOutcome = scanMutex.withLock {
        val app = applicationContext as? App ?: return@withLock ScanOutcome(windowFound = false, foundCards = 0, enqueuedCards = 0)
        val container = app.container
        container.awaitInitialized()

        if (container.prefs.isPaused()) return@withLock ScanOutcome(windowFound = false, foundCards = 0, enqueuedCards = 0)
        if (container.remoteConfigStore.config.value.sharedMode) return@withLock ScanOutcome(windowFound = false, foundCards = 0, enqueuedCards = 0)
        if (!container.prefs.isModuleEnabled(ModuleIds.HYPEROS_ASSISTANT)) {
            return@withLock ScanOutcome(windowFound = false, foundCards = 0, enqueuedCards = 0)
        }

        if (clearSeenCacheBeforeScan) {
            container.prefs.setSeenAssistantCardHashes(emptyList())
        }

        // 收集全部属于 com.miui.personalassistant 的窗口根节点并在扫描结束后安全回收（兼容 API 29-33）
        val roots = collectTargetRoots(eventRoot)
        if (roots.isEmpty()) {
            return@withLock ScanOutcome(windowFound = false, foundCards = 0, enqueuedCards = 0)
        }

        val blocks = ArrayList<List<String>>(24)
        try {
            for (root in roots) {
                collectCardBlocks(root, blocks)
            }
        } finally {
            roots.forEach { safeRecycle(it) }
        }

        val nowMs = System.currentTimeMillis()
        if (blocks.isEmpty()) {
            updateStatus(nowMs, found = 0, enqueued = 0, waiting = nowMs < manualRescanUntilMs)
            return@withLock ScanOutcome(windowFound = true, foundCards = 0, enqueuedCards = 0)
        }

        val cards = HyperOsAssistantParser.extractCardsFromBlocks(blocks)
        // 仅记录已通过负一屏卡片解析的脱敏摘要（绝不留存日历/无关私密卡片文本）
        _lastDiagnosticBlocks.value = cards.take(12).map { c ->
            "${c.title} | ${c.text}".take(120)
        }
        if (cards.isEmpty()) {
            updateStatus(nowMs, found = 0, enqueued = 0, waiting = nowMs < manualRescanUntilMs)
            return@withLock ScanOutcome(windowFound = true, foundCards = 0, enqueuedCards = 0)
        }

        // 使用有序 LRU 集合 + NonCancellable 保护入队与持久化 seen，防止防抖取消腰斩事务致重复入队
        val seenLru = LinkedHashSet(container.prefs.seenAssistantCardHashes())
        var enqueued = 0
        var hasHighPriority = false
        var touchedLru = false
        val postedAt = TimeUtils.nowIso()

        withContext(NonCancellable) {
            for (card in cards) {
                if (card.dedupeHash in seenLru) {
                    // 命中已有卡片时移至末尾实现真正 LRU，防止常驻老卡片满 120 条后被误淘汰重复上报
                    seenLru.remove(card.dedupeHash)
                    seenLru.add(card.dedupeHash)
                    touchedLru = true
                    continue
                }
                val accepted = container.eventQueue.enqueue(
                    "notify.raw",
                    AppJson.encodeToJsonElement(
                        NotifyRawPayload.serializer(),
                        NotifyRawPayload(
                            packageName = TARGET_PACKAGE,
                            app = "澎湃负一屏",
                            category_hint = card.categoryHint,
                            title = Redactor.redactTitle(card.title),
                            text = Redactor.redactText(card.text),
                            posted_at = postedAt
                        )
                    )
                )
                if (accepted) {
                    seenLru.add(card.dedupeHash)
                    enqueued++
                    touchedLru = true
                    if (card.highPriority) hasHighPriority = true
                }
            }

            if (touchedLru) {
                val trimmed = if (seenLru.size > MAX_SEEN_HASHES) {
                    seenLru.toList().takeLast(MAX_SEEN_HASHES)
                } else {
                    seenLru.toList()
                }
                container.prefs.setSeenAssistantCardHashes(trimmed)
            }
            if (enqueued > 0 && hasHighPriority) {
                UploadScheduler.scheduleFastSync(app)
            }
        }

        val manualHit = forceNotifyManual || nowMs < manualRescanUntilMs
        if (manualHit && cards.isNotEmpty()) {
            // 手动重扫命中卡片后关闭等待态，并通过轻 Toast 即时告知用户
            manualRescanUntilMs = 0L
            val tip = if (enqueued > 0) {
                "生活助手：已读取负一屏 $enqueued 条快递/出行"
            } else {
                "生活助手：负一屏 ${cards.size} 条快递/出行均已在记录中"
            }
            showToastOnMain(app, tip)
        }

        updateStatus(nowMs, found = cards.size, enqueued = enqueued, waiting = nowMs < manualRescanUntilMs)
        ScanOutcome(windowFound = true, foundCards = cards.size, enqueuedCards = enqueued)
    }

    /** 严格仅收集包名为 com.miui.personalassistant 的窗口根节点，绝不触碰其他任何应用窗口。 */
    private fun collectTargetRoots(eventRoot: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>(3)
        val seenWindowIds = HashSet<Int>()

        fun tryAdd(node: AccessibilityNodeInfo?) {
            val n = node ?: return
            val pkg = n.packageName?.toString().orEmpty()
            if (pkg != TARGET_PACKAGE) {
                safeRecycle(n)
                return
            }
            val winId = n.windowId
            if (winId >= 0 && !seenWindowIds.add(winId)) {
                safeRecycle(n)
                return
            }
            result.add(n)
        }

        // 1. 优先遍历系统全部交互窗口（关键：解决澎湃负一屏挂在桌面之上时 rootInActiveWindow 为 com.miui.home 的问题）
        runCatching { windows }.getOrNull()?.forEach { window ->
            runCatching { window.root }.getOrNull()?.let { tryAdd(it) }
        }

        // 2. 兜底检查事件源所属根窗口
        tryAdd(eventRoot)

        // 3. 兜底检查当前活跃窗口
        tryAdd(runCatching { rootInActiveWindow }.getOrNull())

        return result
    }

    private fun findTopRoot(source: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var cur = source ?: return null
        if (cur.packageName?.toString() != TARGET_PACKAGE) return null
        var steps = 0
        while (steps < 32) {
            val parent = runCatching { cur.parent }.getOrNull() ?: break
            if (parent.packageName?.toString() != TARGET_PACKAGE) break
            cur = parent
            steps++
        }
        return cur
    }

    /**
     * 按视觉卡片容器分块收集负一屏可见文本（DFS 前序遍历）：
     * - 遇到 RecyclerView / ListView / 滚动卡片列表容器时，将其每个直接子卡片作为独立 block；
     * - 每个卡片块内部严格使用深度优先前序遍历（DFS），确保同一包裹的「承运商 + 状态标签 + 运单号 + 驿站」紧邻成组，
     *   彻底根治此前 BFS 按层打散导致的状态丢失与邻卡（如「新建日程」）粘连问题；
     * - 若为无列表容器的二级详情页（如点开快递详情），自动退化为整页单个 DFS 块。
     */
    private fun collectCardBlocks(root: AccessibilityNodeInfo, out: MutableList<List<String>>) {
        val cardContainers = ArrayList<AccessibilityNodeInfo>(16)
        findCardContainers(root, depth = 0, budget = intArrayOf(MAX_NODES), out = cardContainers)

        if (cardContainers.isNotEmpty()) {
            val budget = intArrayOf(MAX_NODES)
            for (cardRoot in cardContainers) {
                try {
                    if (budget[0] > 0) {
                        val lines = ArrayList<String>(16)
                        collectTextsDfs(cardRoot, lines, budget)
                        if (lines.isNotEmpty()) {
                            out.add(lines)
                        }
                    }
                } finally {
                    safeRecycle(cardRoot)
                }
            }
            return
        }

        // 回退：整棵子树单块 DFS 前序遍历（覆盖负一屏二级详情页或非标准扁平树）
        val fallbackLines = ArrayList<String>(64)
        collectTextsDfs(root, fallbackLines, intArrayOf(MAX_NODES))
        if (fallbackLines.isNotEmpty()) {
            out.add(fallbackLines)
        }
    }

    /** 定位负一屏主列表（RecyclerView / ListView）的直接子卡片节点，避免误拆单卡内嵌可滚动子栏。 */
    private fun findCardContainers(
        node: AccessibilityNodeInfo,
        depth: Int,
        budget: IntArray,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        if (budget[0] <= 0 || depth > 14) return
        budget[0]--

        val cls = node.className?.toString().orEmpty()
        val childCount = node.childCount
        val isExplicitList = childCount >= 2 && (
            cls.contains("RecyclerView", ignoreCase = true) ||
                cls.contains("ListView", ignoreCase = true) ||
                cls.contains("GridView", ignoreCase = true)
            )
        if (isExplicitList) {
            for (idx in 0 until childCount) {
                val child = runCatching { node.getChild(idx) }.getOrNull() ?: continue
                if (child.isVisibleToUser) {
                    out.add(child)
                } else {
                    safeRecycle(child)
                }
            }
            return
        }

        for (idx in 0 until childCount) {
            val child = runCatching { node.getChild(idx) }.getOrNull() ?: continue
            try {
                findCardContainers(child, depth + 1, budget, out)
            } finally {
                safeRecycle(child)
            }
        }
    }

    /** 深度优先前序遍历（DFS）：严格保持卡片内部视觉与逻辑顺序，同时在 API < 34 安全回收子节点。 */
    private fun collectTextsDfs(
        node: AccessibilityNodeInfo,
        out: MutableList<String>,
        budget: IntArray
    ) {
        if (budget[0] <= 0) return
        budget[0]--

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (text.isNotEmpty()) {
            out.add(text)
        }
        if (desc.isNotEmpty() && desc != text) {
            out.add(desc)
        }

        val childCount = node.childCount
        for (idx in 0 until childCount) {
            if (budget[0] <= 0) break
            val child = runCatching { node.getChild(idx) }.getOrNull() ?: continue
            try {
                collectTextsDfs(child, out, budget)
            } finally {
                safeRecycle(child)
            }
        }
    }

    private fun safeRecycle(node: AccessibilityNodeInfo?) {
        if (node == null) return
        // API 34+ recycle() 为空操作，API 29-33 必须显式回收以防节点池耗尽
        if (Build.VERSION.SDK_INT < 34) {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
    }

    private fun showToastOnMain(context: Context, text: String) {
        Handler(Looper.getMainLooper()).post {
            runCatching { Toast.makeText(context, text, Toast.LENGTH_SHORT).show() }
        }
    }

    data class ScanOutcome(
        val windowFound: Boolean,
        val foundCards: Int,
        val enqueuedCards: Int
    )

    data class ScanStatus(
        val lastScanMs: Long = 0L,
        val lastFoundCards: Int = 0,
        val lastEnqueuedCards: Int = 0,
        val waitingForAssistant: Boolean = false
    )

    sealed class ManualScanResult {
        data object ServiceNotConnected : ManualScanResult()
        data class ImmediateScanned(val foundCards: Int, val enqueuedCards: Int) : ManualScanResult()
        data object ArmedWaiting : ManualScanResult()
    }

    companion object {
        const val TARGET_PACKAGE = "com.miui.personalassistant"
        private const val AUTO_DEBOUNCE_MS = 900L
        private const val MANUAL_DEBOUNCE_MS = 350L
        private const val MANUAL_WINDOW_MS = 60_000L
        private const val MAX_NODES = 1_600
        private const val MAX_SEEN_HASHES = 120

        @Volatile
        private var activeInstance: WeakReference<HyperOsAssistantAccessibilityService>? = null

        @Volatile
        private var manualRescanUntilMs: Long = 0L

        @Volatile
        private var preSyncUntilMs: Long = 0L

        private val _scanStatus = MutableStateFlow(ScanStatus())
        val scanStatus: StateFlow<ScanStatus> = _scanStatus.asStateFlow()

        /** 纯本机内存诊断快照（仅脱敏卡片分块摘要，绝不落盘、绝不上传）。 */
        private val _lastDiagnosticBlocks = MutableStateFlow<List<String>>(emptyList())
        val lastDiagnosticBlocks: StateFlow<List<String>> = _lastDiagnosticBlocks.asStateFlow()

        private fun updateStatus(timeMs: Long, found: Int, enqueued: Int, waiting: Boolean) {
            _scanStatus.value = ScanStatus(
                lastScanMs = timeMs,
                lastFoundCards = found,
                lastEnqueuedCards = enqueued,
                waitingForAssistant = waiting
            )
        }

        fun isServiceConnected(): Boolean = activeInstance?.get() != null

        /**
         * 上传前 3 分钟自动静默预采集（绝不抢前台、不弹 Toast、不清空正常去重缓存）：
         * - 若负一屏当前挂载在系统交互窗口栈中，当场静默抓取新增或状态变化的快递/行程入队；
         * - 若当前锁屏或正在使用其他全屏应用导致负一屏未渲染，则开启直到整点上传前的加速等待窗口，
         *   期间只要用户切回桌面或滑过负一屏即刻在 350ms 内捕获入队。
         */
        suspend fun runPreSyncSilentScan(context: Context, untilMs: Long): ScanOutcome {
            val service = activeInstance?.get()
                ?: return ScanOutcome(windowFound = false, foundCards = 0, enqueuedCards = 0)
            if (untilMs > preSyncUntilMs) {
                preSyncUntilMs = untilMs
            }
            val outcome = runCatching {
                service.scanAssistantCards(eventRoot = null, forceNotifyManual = false)
            }.getOrDefault(ScanOutcome(windowFound = false, foundCards = 0, enqueuedCards = 0))
            if (outcome.windowFound) {
                preSyncUntilMs = 0L
            }
            return outcome
        }

        /**
         * 一键启动「手动读取负一屏」：
         * 1. 清空卡片去重缓存（保证安装前已有的存量快递/行程必能抓到）；
         * 2. 若负一屏当前已挂载在交互窗口中则立刻提取；
         * 3. 否则开启 60 秒加速抓卡窗口，用户右滑到负一屏即刻自动抓取并 Toast 提示。
         */
        suspend fun armManualRescan(context: Context, clearSeenCache: Boolean = true): ManualScanResult {
            val app = context.applicationContext as? App
            if (app != null) {
                app.container.awaitInitialized()
                if (app.container.prefs.isPaused() || app.container.remoteConfigStore.config.value.sharedMode) {
                    return ManualScanResult.ImmediateScanned(0, 0)
                }
            }
            val service = activeInstance?.get() ?: run {
                if (clearSeenCache && app != null) {
                    app.container.prefs.setSeenAssistantCardHashes(emptyList())
                }
                return ManualScanResult.ServiceNotConnected
            }
            manualRescanUntilMs = System.currentTimeMillis() + MANUAL_WINDOW_MS
            _scanStatus.value = _scanStatus.value.copy(waitingForAssistant = true)

            // 将清空 seen 缓存放进 scanMutex 内部执行，避免与并发自动扫描竞态写回旧集合
            val immediate = service.scanAssistantCards(
                eventRoot = null,
                forceNotifyManual = true,
                clearSeenCacheBeforeScan = clearSeenCache
            )
            return if (immediate.windowFound && immediate.foundCards > 0) {
                ManualScanResult.ImmediateScanned(immediate.foundCards, immediate.enqueuedCards)
            } else {
                ManualScanResult.ArmedWaiting
            }
        }
    }
}
