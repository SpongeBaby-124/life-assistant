package com.lifeassistant.collector.core

/**
 * 硬黑名单：写死在代码内，服务器下发的白名单永远无法覆盖。
 * - 短信、聊天、办公 IM、银行、安全类应用绝对拦截，连通知正文都不读取，彻底禁止上云。
 * - 支付宝仍位于黑名单内（服务器白名单无法覆盖），仅允许在手机本地通过
 *   硬编码的“超窄快递取件/出行/充电宝特例”检查，严禁一切验证码、金融、金额与账单内容。
 */
object HardBlacklist {

    /**
     * 受限特例包名（仅限支付宝；短信已彻底移出，100% 绝对禁止上云）：
     * 绝对不受服务器白名单控制，仅允许在本地通过 NotificationFilter 的硬编码超窄防线。
     */
    val RESTRICTED_PARCEL_PACKAGES: Set<String> = setOf(
        "com.eg.android.AlipayGphone"
    )

    /** 精确包名黑名单。 */
    val EXACT_BLACKLIST: Set<String> = setOf(
        // 短信（绝对禁止，绝不上云）
        "com.android.mms",
        "com.miui.mms",
        "com.google.android.apps.messaging",
        "com.android.messaging",
        // 聊天与办公 IM（绝对禁止）
        "com.tencent.mm",                  // 微信
        "com.tencent.mobileqq",            // QQ
        "com.tencent.tim",                 // TIM
        "com.tencent.wework",              // 企业微信
        "com.alibaba.android.rimet",       // 钉钉
        "com.ss.android.lark",             // 飞书
        "org.telegram.messenger",
        "com.whatsapp",
        "org.thoughtcrime.securesms",      // Signal
        "com.Slack",                       // Slack
        "com.discord",                     // Discord
        "jp.naver.line.android",           // Line
        "com.viber.voip",                  // Viber
        // 邮件客户端（可能含验证码、隐私附件与账单，绝对禁止）
        "com.google.android.gm",           // Gmail
        "com.tencent.androidqqmail",       // QQ 邮箱
        "com.netease.mail",                // 网易邮箱大师
        "com.microsoft.office.outlook",    // Outlook
        "com.android.email",               // 系统邮件
        "com.xiaomi.email",                // 小米邮件
        // 密码管理器（绝对禁止）
        "com.x8bit.bitwarden",             // Bitwarden
        "com.onepassword.android",         // 1Password
        "keepass2android.keepass2android", // KeePass2Android
        "com.kunzisoft.keepass.free",      // KeePassDX
        "com.dashlane",                    // Dashlane
        "com.lastpass.lpandroid",          // LastPass
        // 支付与金融/银行/券商（除支付宝超窄快递特例外绝对禁止）
        "com.eg.android.AlipayGphone",     // 支付宝
        "com.unionpay",                    // 云闪付
        "cn.gov.pbc.dcep",                 // 数字人民币
        "com.chinamworld.main",            // 建行
        "com.icbc",                        // 工行
        "com.android.bankabc",             // 农行
        "com.chinamworld.bocmbci",         // 中行
        "cmb.pb",                          // 招行
        "com.cmbchina.ccd.pluto.cmbActivity", // 掌上生活
        "com.bankcomm.Bankcomm",           // 交行
        "com.pingan.paces.ccms",           // 平安口袋银行
        "com.cib.cibmb",                   // 兴业银行
        "com.cgbchina.xpt",                // 广发发现精彩
        "com.hx.hxmb",                     // 华夏银行
        "com.yitong.mbank.psbc",           // 邮储银行
        "com.cebbank.mobile.cemb",         // 光大银行
        "com.jd.jrapp",                    // 京东金融
        "com.hexin.plat.android",          // 同花顺
        "com.eastmoney.android.berlin",    // 东方财富
        "com.hundsun.winner.pazq",         // 平安证券
        "com.lphtsccft",                   // 华泰涨乐财富通
        "com.gtja.android.yy",             // 国泰君安君弘
        // 自身与系统安全（绝对禁止）
        "com.lifeassistant.collector",
        "com.miui.securitycenter",
        "com.android.systemui"
    )

    /** 包名关键字兜底黑名单（忽略大小写）。 */
    val KEYWORD_BLACKLIST: List<String> = listOf(
        "bank", "pay", "wallet", "mms", "sms",
        "authenticator", "otp", "keepass", "1password", "bitwarden", "password"
    )

    /** 判断包名是否命中硬黑名单（精确名单与关键字必须同时检查；服务器白名单无法覆盖）。 */
    fun isBlocked(packageName: String): Boolean {
        if (packageName.isBlank()) return true
        if (EXACT_BLACKLIST.any { it.equals(packageName, ignoreCase = true) }) return true
        // 避免共享充电宝包名（如 powerbank）误触银行关键字 bank
        val normalized = packageName.lowercase().replace("powerbank", "")
        return KEYWORD_BLACKLIST.any { normalized.contains(it) }
    }

    /** 是否属于仅开放“本地硬编码超窄取件/出行/充电宝特例”的受限应用（仅支付宝）。 */
    fun isRestrictedParcelOnly(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        return RESTRICTED_PARCEL_PACKAGES.any { it.equals(packageName, ignoreCase = true) }
    }

    /** 系统短信应用包名集合（绝不进入普通通知白名单，仅在用户开启本地零原文抽码开关时走 SmsPickupExtractor）。 */
    val SMS_PACKAGES: Set<String> = setOf(
        "com.android.mms",
        "com.miui.mms",
        "com.google.android.apps.messaging",
        "com.android.messaging"
    )

    /** 判断包名是否属于系统短信应用。 */
    fun isSmsPackage(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        return SMS_PACKAGES.any { it.equals(packageName, ignoreCase = true) }
    }

    /** 是否属于绝对禁止读取任何内容的应用（短信/微信/QQ/IM/银行/系统安全等）。 */
    fun isAbsolutelyBlocked(packageName: String): Boolean =
        isBlocked(packageName) && !isRestrictedParcelOnly(packageName)
}
