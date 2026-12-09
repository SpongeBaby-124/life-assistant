package com.lifeassistant.collector.collect

import android.app.Notification
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.lifeassistant.collector.App
import com.lifeassistant.collector.core.AppJson
import com.lifeassistant.collector.core.HardBlacklist
import com.lifeassistant.collector.core.HyperOsFocusParser
import com.lifeassistant.collector.core.ModuleIds
import com.lifeassistant.collector.core.NotificationFilter
import com.lifeassistant.collector.core.NotifyRawPayload
import com.lifeassistant.collector.core.Redactor
import com.lifeassistant.collector.core.SmsPickupExtractor
import com.lifeassistant.collector.core.TakeoutStageTracker
import com.lifeassistant.collector.core.TimeUtils
import com.lifeassistant.collector.work.UploadScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.security.MessageDigest

/**
 * 通知白名单与澎湃超级岛采集：
 * - 音乐/媒体播放胶囊（MediaStyle / MediaSession）绝不入队、绝不上云（仅探针开启时本地标注）；
 * - 短信通知绝不走普通白名单、绝不传原文；仅在用户开启独立开关时于内存通过 SmsPickupExtractor 抽极简结构化码；
 * - 澎湃超级岛焦点通知与外卖实时进度条精准放行，外卖按 6 阶段 45 分钟窗口防刷屏；
 * - 命中高时效履约（取件码/取餐码/外卖送达/检票口变更）触发 15 秒防抖快传；
 * - 严禁读取通知 actions / RemoteInput，严禁自动回复或取消通知。
 */
class NotifyListenerService : NotificationListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val dedupeCache = object : LinkedHashMap<String, Long>(160, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > 140
    }

    /** 已扫描常驻通知实例指纹（key -> "postTime|contentHash"），彻底杜绝未划掉存量通知在 5/30/45 分钟后无限重复入队。 */
    private val activeInstanceFingerprints = object : LinkedHashMap<String, String>(200, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > 200
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        activeInstance = WeakReference(this)
        scanActiveNotificationsInternal(bypassDedupe = false)
    }

    override fun onListenerDisconnected() {
        if (activeInstance?.get() === this) {
            activeInstance = null
        }
        synchronized(activeInstanceFingerprints) { activeInstanceFingerprints.clear() }
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val statusBarNotification = sbn ?: return
        processNotification(statusBarNotification, bypassDedupe = false)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val key = sbn?.key ?: return
        synchronized(activeInstanceFingerprints) {
            activeInstanceFingerprints.remove(key)
        }
    }

    internal fun scanActiveNotificationsInternal(bypassDedupe: Boolean): Int {
        val list = runCatching { activeNotifications }.getOrNull() ?: return 0
        list.forEach { sbn ->
            processNotification(sbn, bypassDedupe = bypassDedupe)
        }
        return list.size
    }

    private fun processNotification(statusBarNotification: StatusBarNotification, bypassDedupe: Boolean) {
        val packageName = statusBarNotification.packageName
        val notification = statusBarNotification.notification ?: return
        val flags = notification.flags
        val extras = notification.extras ?: return

        // 永远过滤分组摘要通知
        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        // Step 0（短信独立零原文通道）：系统短信包名绝不进入普通白名单与通知探针；
        // 仅在独立开关开启时于手机内存抽取消化，销毁原文后仅上传受控结构化取件/取餐摘要。
        if (HardBlacklist.isSmsPackage(packageName)) {
            handleSmsNotificationMemoryOnly(statusBarNotification, extras, bypassDedupe)
            return
        }

        // Step 1（安全前置）：绝对硬黑名单（微信/QQ/IM/银行/系统安全）连 extras 都不读取直接丢弃
        if (HardBlacklist.isAbsolutelyBlocked(packageName)) return

        // Step 1.5（音乐/媒体超级岛静默忽略）：按用户要求，音乐播放信息不上传云端
        val isMedia = runCatching { isMediaPlaybackNotification(packageName, notification, extras) }.getOrDefault(false)
        if (isMedia) {
            val stdTitle = safeCharSeq(extras, Notification.EXTRA_TITLE)
            recordMediaIgnoredProbeAsync(packageName, stdTitle)
            return
        }

        // Step 2：优先识别小米澎湃 OS 焦点通知 / 超级岛（miui.focus.param）与标准文案（全程容错防 BadParcelableException）
        val focusParam = safeString(extras, "miui.focus.param")
        val focusTicker = safeString(extras, "miui.focus.ticker")
        val isHyperOsFocus = !focusParam.isNullOrBlank()
        val hasProgressBar = runCatching { extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0) > 0 }.getOrDefault(false)
        val isOngoing = statusBarNotification.isOngoing ||
            (flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (flags and Notification.FLAG_FOREGROUND_SERVICE) != 0

        val stdTitle = safeCharSeq(extras, Notification.EXTRA_TITLE)
        val bigText = safeCharSeq(extras, Notification.EXTRA_BIG_TEXT)
        val stdText = if (bigText.isNotEmpty()) bigText else safeCharSeq(extras, Notification.EXTRA_TEXT)
        val focusExtract = if (isHyperOsFocus) HyperOsFocusParser.extract(focusParam, focusTicker) else null
        if (focusExtract != null && isIgnoredMediaBusiness(focusExtract.business)) {
            recordMediaIgnoredProbeAsync(packageName, focusExtract.title.ifBlank { stdTitle })
            return
        }
        val (title, text) = HyperOsFocusParser.mergeWithStandard(stdTitle, stdText, focusExtract)
        if (title.isEmpty() && text.isEmpty()) return

        val sbnKey = statusBarNotification.key.orEmpty()
        val postTime = statusBarNotification.postTime
        val postedAt = TimeUtils.iso(postTime)
        val appName = resolveAppName(packageName)

        scope.launch {
            val container = (applicationContext as App).container
            container.awaitInitialized()

            // Step 4：暂停 / shared 模式 / 模块开关
            if (container.prefs.isPaused()) return@launch
            val config = container.remoteConfigStore.config.value
            if (config.sharedMode) return@launch
            if (!container.prefs.isModuleEnabled(ModuleIds.NOTIFICATION)) return@launch

            // Step 4.2：常驻/进度条屏障（澎湃焦点通知直接放行，但屏蔽小米运动健康常驻计步；
            // 非焦点通知仅对命中外卖/出行/快递实时履约进度条的白名单放行）
            val allowOngoingProgress = NotificationFilter.shouldAllowOngoingProgress(
                packageName, title, text, config
            )
            if (!isHyperOsFocus && hasProgressBar && !allowOngoingProgress) return@launch
            if (isOngoing) {
                if (packageName == MI_HEALTH_PKG) return@launch
                if (!isHyperOsFocus && !allowOngoingProgress) return@launch
            }

            // Step 5 & 6：四层通知门控
            val decision = NotificationFilter.evaluate(packageName, title, text, config)
            val isRestrictedApp = HardBlacklist.isRestrictedParcelOnly(packageName)

            // Step 4.5：通知探针（内存态，不落盘不上传；支付宝未放行条目不进探针以保护隐私）
            if (container.probeStore.isEnabled() && (!isRestrictedApp || decision is NotificationFilter.Decision.Allow)) {
                val allowed = decision as? NotificationFilter.Decision.Allow
                val probeLabel = when {
                    allowed != null && isHyperOsFocus -> "${allowed.label}·超级岛"
                    allowed != null -> allowed.label
                    isHyperOsFocus -> "超级岛·未匹配"
                    else -> "未匹配"
                }
                container.probeStore.record(
                    NotificationProbeStore.Entry(
                        timeMs = System.currentTimeMillis(),
                        packageName = packageName,
                        appName = appName,
                        title = Redactor.redactTitle(title).take(40),
                        matchedWhitelist = allowed != null,
                        matchLabel = probeLabel
                    )
                )
            }

            val allow = decision as? NotificationFilter.Decision.Allow ?: return@launch

            // Step 7：打码与截断
            val redactedTitle = Redactor.redactTitle(title)
            val redactedText = Redactor.redactText(text)

            // Step 8：实例指纹去重 + 内存 LRU 阶段防抖去重
            // - 同一未更新的常驻通知实例（sbn.key + postTime + 归一化内容）只入队一次，避免每 30 分钟/切前台无限重复入队；
            // - 外卖走 6 阶段 45 分钟防抖；其余焦点通知做动态数字归一化 + 5 分钟防抖。
            val isTakeout = allow.categoryHint == "takeout"
            val dedupeWindowMs = if (isTakeout) TAKEOUT_STAGE_DEDUPE_WINDOW_MS else DEDUPE_WINDOW_MS
            val dedupeSeed = when {
                isTakeout -> TakeoutStageTracker.buildStageDedupeSeed(packageName, redactedTitle, redactedText)
                isHyperOsFocus -> "$packageName|$redactedTitle|${HyperOsFocusParser.normalizeForDedupe(redactedText)}"
                else -> "$packageName|$redactedTitle|$redactedText"
            }
            if (!bypassDedupe && isSameActiveInstance(sbnKey, postTime, dedupeSeed)) return@launch
            if (isDuplicateAndRecord(dedupeSeed, dedupeWindowMs, bypassDedupe)) return@launch

            val accepted = container.eventQueue.enqueue(
                "notify.raw",
                AppJson.encodeToJsonElement(
                    NotifyRawPayload.serializer(),
                    NotifyRawPayload(
                        packageName = packageName,
                        app = appName,
                        category_hint = allow.categoryHint,
                        title = redactedTitle,
                        text = redactedText,
                        posted_at = postedAt
                    )
                )
            )
            if (accepted) {
                recordActiveInstance(sbnKey, postTime, dedupeSeed)
                // Step 9：高时效关键履约事件触发 2 分钟合并快传（不等 30 分钟整点）
                if (NotificationFilter.isHighPriorityFulfillment(allow.categoryHint, redactedTitle, redactedText)) {
                    UploadScheduler.scheduleFastSync(applicationContext)
                }
            }
        }
    }

    /**
     * 短信本地严苛过滤通道：
     * 严禁验证码/银行/金融/金额/私聊进入网络；放行脱敏后的快递取件与外卖取餐短信原文。
     */
    private fun handleSmsNotificationMemoryOnly(
        statusBarNotification: StatusBarNotification,
        extras: Bundle,
        bypassDedupe: Boolean
    ) {
        val rawTitle = safeCharSeq(extras, Notification.EXTRA_TITLE)
        val rawBig = safeCharSeq(extras, Notification.EXTRA_BIG_TEXT)
        val rawText = if (rawBig.isNotEmpty()) rawBig else safeCharSeq(extras, Notification.EXTRA_TEXT)
        if (rawTitle.isEmpty() && rawText.isEmpty()) return

        // 在进入协程前立刻于内存完成门控与脱敏
        val extracted = SmsPickupExtractor.extract(rawTitle, rawText) ?: return
        val sbnKey = statusBarNotification.key.orEmpty()
        val postTime = statusBarNotification.postTime
        val postedAt = TimeUtils.iso(postTime)

        scope.launch {
            val container = (applicationContext as App).container
            container.awaitInitialized()
            if (container.prefs.isPaused()) return@launch
            val config = container.remoteConfigStore.config.value
            if (config.sharedMode) return@launch
            if (!container.prefs.isModuleEnabled(ModuleIds.NOTIFICATION)) return@launch
            if (!container.prefs.isSmsPickupExtractEnabled()) return@launch

            val seed = "sms_struct|${extracted.categoryHint}|${extracted.title}|${extracted.text}"
            if (!bypassDedupe && isSameActiveInstance(sbnKey, postTime, seed)) return@launch
            if (isDuplicateAndRecord(seed, SMS_STRUCT_DEDUPE_WINDOW_MS, bypassDedupe)) return@launch

            val accepted = container.eventQueue.enqueue(
                "notify.raw",
                AppJson.encodeToJsonElement(
                    NotifyRawPayload.serializer(),
                    NotifyRawPayload(
                        packageName = SmsPickupExtractor.SYNTHETIC_PACKAGE,
                        app = extracted.appName,
                        category_hint = extracted.categoryHint,
                        title = extracted.title,
                        text = extracted.text,
                        posted_at = postedAt
                    )
                )
            )
            if (accepted) {
                recordActiveInstance(sbnKey, postTime, seed)
                if (extracted.highPriority) {
                    UploadScheduler.scheduleFastSync(applicationContext)
                }
            }
        }
    }

    private fun safeCharSeq(extras: Bundle, key: String): String =
        runCatching { extras.getCharSequence(key)?.toString()?.trim().orEmpty() }.getOrDefault("")

    private fun safeString(extras: Bundle, key: String): String? =
        runCatching { extras.getString(key) }.getOrNull()

    private fun isMediaPlaybackNotification(packageName: String, notification: Notification, extras: Bundle): Boolean {
        if (packageName.lowercase() in IGNORED_MEDIA_PACKAGES) return true
        if (notification.category == Notification.CATEGORY_TRANSPORT) return true
        if (extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) return true
        val template = extras.getString(Notification.EXTRA_TEMPLATE).orEmpty()
        if (template.contains("MediaStyle", ignoreCase = true)) return true
        return false
    }

    private fun isIgnoredMediaBusiness(business: String): Boolean {
        val lower = business.lowercase()
        if (lower.isEmpty()) return false
        return lower in IGNORED_MEDIA_BUSINESSES ||
            IGNORED_MEDIA_BUSINESS_TOKENS.any { lower.contains(it) }
    }

    private fun recordMediaIgnoredProbeAsync(packageName: String, title: String) {
        val app = applicationContext as? App ?: return
        val container = app.container
        if (!container.probeStore.isEnabled()) return
        scope.launch {
            container.awaitInitialized()
            if (container.prefs.isPaused()) return@launch
            if (container.remoteConfigStore.config.value.sharedMode) return@launch
            if (!container.prefs.isModuleEnabled(ModuleIds.NOTIFICATION)) return@launch
            val appName = resolveAppName(packageName)
            container.probeStore.record(
                NotificationProbeStore.Entry(
                    timeMs = System.currentTimeMillis(),
                    packageName = packageName,
                    appName = appName,
                    title = Redactor.redactTitle(title).take(40),
                    matchedWhitelist = false,
                    matchLabel = "媒体播放·已忽略(不上云)"
                )
            )
        }
    }

    private fun isSameActiveInstance(sbnKey: String, postTime: Long, seed: String): Boolean {
        if (sbnKey.isEmpty()) return false
        val fp = "$postTime|${sha256(seed)}"
        return synchronized(activeInstanceFingerprints) {
            activeInstanceFingerprints[sbnKey] == fp
        }
    }

    private fun recordActiveInstance(sbnKey: String, postTime: Long, seed: String) {
        if (sbnKey.isEmpty()) return
        val fp = "$postTime|${sha256(seed)}"
        synchronized(activeInstanceFingerprints) {
            activeInstanceFingerprints[sbnKey] = fp
        }
    }

    private fun isDuplicateAndRecord(seed: String, windowMs: Long, bypassDedupe: Boolean): Boolean {
        val key = sha256(seed)
        val now = System.currentTimeMillis()
        return synchronized(dedupeCache) {
            val last = dedupeCache[key]
            if (!bypassDedupe && last != null && now - last < windowMs) {
                true
            } else {
                dedupeCache[key] = now
                false
            }
        }
    }

    private fun resolveAppName(packageName: String): String {
        KNOWN_APP_NAMES[packageName]?.let { return it }
        return runCatching {
            val pm = packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
        }.getOrDefault(packageName)
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    override fun onDestroy() {
        if (activeInstance?.get() === this) {
            activeInstance = null
        }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val DEDUPE_WINDOW_MS = 5L * 60_000L
        private const val TAKEOUT_STAGE_DEDUPE_WINDOW_MS = 45L * 60_000L
        private const val SMS_STRUCT_DEDUPE_WINDOW_MS = 30L * 60_000L
        private const val MI_HEALTH_PKG = "com.mi.health"
        private val IGNORED_MEDIA_BUSINESSES: Set<String> = setOf("music", "media", "audio", "podcast", "player")
        private val IGNORED_MEDIA_BUSINESS_TOKENS: List<String> = listOf("music", "lyric", "media", "audio", "podcast", "player")
        private val IGNORED_MEDIA_PACKAGES: Set<String> = setOf(
            "com.netease.cloudmusic", "com.tencent.qqmusic", "com.kugou.android",
            "cn.kuwo.player", "com.miui.player", "com.apple.android.music",
            "com.spotify.music", "com.luna.music", "com.ximalaya.ting.android",
            "fm.xiami.main", "com.google.android.apps.youtube.music"
        )

        /** 常用包名中文名兜底，避免 Android 11+ 包可见性受限时退化显示裸包名。 */
        private val KNOWN_APP_NAMES: Map<String, String> = mapOf(
            "com.eg.android.AlipayGphone" to "支付宝",
            "com.cainiao.wireless" to "菜鸟",
            "com.fcbox.hivebox" to "丰巢",
            "com.sf.activity" to "顺丰速运",
            "com.sankuai.meituan" to "美团",
            "com.sankuai.meituan.takeoutnew" to "美团外卖",
            "me.ele" to "饿了么",
            "com.dada.mobile.android" to "京东秒送",
            "com.jingdong.app.mall" to "京东",
            "com.taobao.taobao" to "淘宝",
            "com.xunmeng.pinduoduo" to "拼多多",
            "com.MobileTicket" to "铁路12306",
            "com.miui.personalassistant" to "澎湃智能助理"
        )

        @Volatile
        private var activeInstance: WeakReference<NotifyListenerService>? = null

        /**
         * 主动重扫当前通知栏/澎湃超级岛全部挂着的活跃通知（解决安装前/授权前已有快递或行程通知未触发回调的存量盲区）。
         * 返回扫描到的活跃通知数；返回 -1 表示通知监听服务尚未连接。
         */
        fun rescanActiveNotifications(bypassDedupe: Boolean = true): Int {
            val service = activeInstance?.get() ?: return -1
            return service.scanActiveNotificationsInternal(bypassDedupe = bypassDedupe)
        }
    }
}
