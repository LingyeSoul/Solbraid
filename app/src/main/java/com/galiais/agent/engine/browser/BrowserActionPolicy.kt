package com.galiais.agent.engine.browser

/** Facts about the form around a clicked/submitted element, reported by the page script. */
data class BrowserFormFacts(
    val hasPassword: Boolean = false,
    val hasPayment: Boolean = false,
    val isSearch: Boolean = false,
    val hasSubmit: Boolean = false,
)

/** The outcome of classifying a mutating browser action. */
data class BrowserActionVerdict(
    val requiresApproval: Boolean,
    val reason: String = "",
    val forbidden: Boolean = false,
)

/**
 * Pure safety classifier for browser actions. It is a heuristic, not a trust boundary:
 * page content is untrusted and the real boundary is the user approval plus URL policy.
 */
object BrowserActionPolicy {
    private val sensitiveLabelWords = listOf(
        "支付", "付款", "购买", "下单", "结算", "删除", "移除", "发送", "提交", "登录", "注册",
        "转账", "充值", "提现", "授权", "确认支付", "立即购买", "立即下单", "取消订单", "退款",
        "pay", "purchase", "buy", "order", "checkout", "delete", "remove", "send", "submit",
        "login", "log in", "sign in", "sign up", "register", "transfer", "authorize", "confirm",
        "place order", "complete purchase", "cancel order", "refund",
    )

    private val passwordTokens = listOf("password", "passwd", "pwd", "current-password", "new-password")
    private val paymentTokens = listOf("cc-number", "cc-csc", "cc-exp", "card", "cvv", "cvc", "creditcard", "银行卡", "卡号")
    private val otpTokens = listOf("one-time-code", "otp", "authcode", "securitycode", "mfacode", "mfa", "2fa", "verification code", "验证码", "动态码", "短信码")

    fun isSensitiveLabel(label: String): Boolean {
        val text = label.replace(Regex("\\s+"), " ").trim().lowercase()
        if (text.isEmpty()) return false
        return sensitiveLabelWords.any { word ->
            if (word.any { it.code > 127 }) text.contains(word) else Regex("(^|[^a-z])${Regex.escape(word)}([^a-z]|$)").containsMatchIn(text)
        }
    }

    fun isSensitiveField(type: String, autocomplete: String, name: String, id: String): Boolean {
        val typeText = type.lowercase()
        val autoText = autocomplete.lowercase()
        val nameText = "$name $id".lowercase()
        return typeText == "password" ||
            passwordTokens.any { autoText.contains(it) || nameText.contains(it) } ||
            paymentTokens.any { autoText.contains(it) || nameText.contains(it) } ||
            otpTokens.any { autoText.contains(it) || nameText.contains(it) }
    }

    fun looksLikeCardNumber(value: String): Boolean {
        val digits = value.filter(Char::isDigit)
        if (digits.length !in 13..19) return false
        val validPrefix = digits.startsWith("4") || digits.startsWith("5") || digits.startsWith("2") ||
            digits.startsWith("3") || digits.startsWith("6")
        if (!validPrefix) return false
        return luhnValid(digits)
    }

    fun classifyClick(label: String, facts: BrowserFormFacts): BrowserActionVerdict {
        val sensitiveLabel = isSensitiveLabel(label)
        if (facts.hasPayment) {
            return BrowserActionVerdict(true, "目标表单包含支付/银行卡字段")
        }
        if (facts.hasPassword) {
            return BrowserActionVerdict(true, "目标表单包含密码字段（登录/注册）")
        }
        if (sensitiveLabel) {
            return BrowserActionVerdict(true, "目标按钮/链接文本可能触发敏感操作：$label")
        }
        if (facts.hasSubmit && !facts.isSearch) {
            return BrowserActionVerdict(true, "目标是非搜索表单的提交按钮")
        }
        return BrowserActionVerdict(false)
    }

    fun classifyTyping(submit: Boolean, facts: BrowserFormFacts): BrowserActionVerdict {
        if (facts.hasPayment) return BrowserActionVerdict(true, "目标表单包含支付/银行卡字段")
        if (facts.hasPassword) return BrowserActionVerdict(true, "目标表单包含密码字段")
        if (submit && facts.hasSubmit && !facts.isSearch) {
            return BrowserActionVerdict(true, "输入后会提交非搜索表单")
        }
        return BrowserActionVerdict(false)
    }

    private fun luhnValid(digits: String): Boolean {
        var sum = 0
        var double = false
        for (index in digits.lastIndex downTo 0) {
            var digit = digits[index].digitToIntOrNull() ?: return false
            if (double) {
                digit *= 2
                if (digit > 9) digit -= 9
            }
            sum += digit
            double = !double
        }
        return sum % 10 == 0
    }
}
