package com.lifeassistant.collector.core

/**
 * 通知脱敏器：
 * 1. 验证码整条丢弃判定（关键词 + 4~8 位数字码值同时命中）。
 * 2. 身份证 / 手机号 / 12 位以上长数字打码。
 * 3. 标题截断 100 字、正文截断 300 字。
 */
object Redactor {

    /** 严格验证码词：命中即整条丢弃，无任何例外（与服务端 privacy.py 同步）。 */
    private val STRICT_CODE_KEYWORD = Regex(
        "(验证码|校验码|动态码|动态口令|安全码|登录码|授权码|认证码|短信码|一次性密码|口令|" +
            "verification\\s*code|verify\\s*code|security\\s*code|login\\s*code|auth\\s*code|otp|passcode|2fa|\\bpin\\b)",
        RegexOption.IGNORE_CASE
    )

    /** “确认码”需区分账号/转账安全确认码与快递签收确认码，防止误杀顺丰/京东签收码。 */
    private val CONFIRM_CODE_KEYWORD = Regex("确认码")

    private val PARCEL_SIGN_CONTEXT = Regex(
        "(签收|派送|派件|快递|快件|包裹|驿站|丰巢|取件|收货|顺丰|京东|菜鸟)"
    )

    private val SECURITY_CONTEXT = Regex(
        "(登录|支付|付款|转账|密码|银行|修改|绑定|解绑|换绑|注册|注销|找回|重置|验证|风控|身份|安全|账户|授权|扣款|扣费|提现|消费|充值|还款)"
    )

    /** 兼容连续 4~8 位数字、123 456 / 123-456 分隔 6 位码，以及 4~8 位字母数字混合码。 */
    private val CODE_VALUE = Regex(
        "(?<![A-Za-z0-9])(?:\\d{4,8}|\\d{3}[\\s\\-]\\d{3}|(?=[A-Za-z0-9]*\\d)(?=[A-Za-z0-9]*[A-Za-z])[A-Za-z0-9]{4,8})(?![A-Za-z0-9])"
    )

    private val ID_CARD = Regex(
        "(?<!\\d)[1-9]\\d{5}(19|20)\\d{2}(0[1-9]|1[0-2])(0[1-9]|[12]\\d|3[01])\\d{3}[0-9Xx](?!\\d)"
    )

    /** 兼容连续 11 位与 138-1234-5678 / 138 1234 5678 分隔格式手机号。 */
    private val PHONE = Regex("(?<!\\d)1[3-9]\\d(?:[\\s\\-]?\\d{4}){2}(?!\\d)")

    /** 4 位分组 16~19 位银行卡号（如 6222 0212 3456 7890）。 */
    private val GROUPED_CARD_NUMBER = Regex("(?<!\\d)\\d{4}(?:[\\s\\-]\\d{4}){3}(?:[\\s\\-]\\d{1,3})?(?!\\d)")

    private val LONG_NUMBER = Regex("(?<!\\d)\\d{12,}(?!\\d)")

    /** 验证码类通知：整条丢弃，绝不上传（仅在明确快递签收语境且无安全词时放行“签收确认码”）。 */
    fun isVerificationCode(text: String): Boolean {
        if (!CODE_VALUE.containsMatchIn(text)) return false
        if (STRICT_CODE_KEYWORD.containsMatchIn(text)) return true
        if (CONFIRM_CODE_KEYWORD.containsMatchIn(text)) {
            val isParcelSign = PARCEL_SIGN_CONTEXT.containsMatchIn(text) &&
                !SECURITY_CONTEXT.containsMatchIn(text)
            return !isParcelSign
        }
        return false
    }

    /** 基础打码（顺序不可调换：身份证 → 手机号 → 分组卡号 → 长数字）。 */
    fun redact(input: String): String =
        input
            .replace(ID_CARD, "[ID]")
            .replace(PHONE, "[PHONE]")
            .replace(GROUPED_CARD_NUMBER, "[NUM]")
            .replace(LONG_NUMBER, "[NUM]")

    fun redactTitle(input: String): String = redact(input).take(100)

    fun redactText(input: String): String = redact(input).take(300)
}
