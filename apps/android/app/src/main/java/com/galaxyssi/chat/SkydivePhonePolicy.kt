package com.galaxyssi.chat

internal object SkydivePhonePolicy {
    private val secret = Regex("(?i)(?:验证码|校验码|密码|口令|动态码|安全码|助记词|一次性代码|passcode|password|verification code|one.time (?:pin|code)|\\b(?:otp|cvv|pin)\\b)")
    private val important = Regex("(?i)(?:拨打|呼叫|打电话|发送|拨号|通话|确认|同意|授权|订阅|提交|移除|清除|卸载|购买|发布|转发|分享|红包|\\b(?:call|dial|install|allow|approve|confirm|subscribe|share|forward|post|erase|clear|uninstall)\\b)")
    private val pay = Regex("(?i)(支付|付款|转账|pay now|confirm payment|transfer funds)")
    fun protectedText(text: String) = secret.containsMatchIn(text)
    fun visible(node: PhoneUiNode): String {
        if (node.password || node.editable) return ""
        val text = listOf(node.text, node.description).filter { it.isNotBlank() }.distinct().joinToString(" ")
        return if (protectedText(text)) "" else text.take(240)
    }
    fun protectedPage(frame: PhoneUiSnapshot) = !PhoneUiObservationPolicy.canMutatePackage(frame.packageName) ||
        frame.nodes.any { it.password || protectedText(it.text) || protectedText(it.description) }
    fun label(frame: PhoneUiSnapshot, node: PhoneUiNode): String {
        val title = visible(node)
        if (title.isNotEmpty() || node.editable) return title
        return frame.nodes.asSequence().filter { it.path.startsWith(node.path + "/") }
            .map(::visible).filter(String::isNotBlank).take(4).joinToString(" ").take(240)
    }
    fun operation(action: String, value: String, node: PhoneUiNode): String? {
        if (!node.enabled || node.password) return null
        return when {
            action in setOf("click", "select") && node.clickable -> "click"
            action == "long_click" && node.longClickable -> "long_click"
            action == "input" && node.editable && value.isNotBlank() && value.length <= 2000 -> "set_text"
            action == "scroll" && node.scrollable && value in setOf("down", "right") -> "scroll_forward"
            action == "scroll" && node.scrollable && value in setOf("up", "left") -> "scroll_backward"
            else -> null
        }
    }
    enum class Decision { PROCEED, CONFIRM, MANUAL }
    fun decide(operation: String, label: String, node: PhoneUiNode): Decision {
        val hint = label + " " + node.viewId.substringAfterLast('/').replace('_', ' ')
        if (node.password || protectedText(hint) || pay.containsMatchIn(hint)) return Decision.MANUAL
        if (operation == "set_text") return if (node.text.isNotBlank()) Decision.CONFIRM else Decision.PROCEED
        if (operation.startsWith("scroll_")) return Decision.PROCEED
        if (label.isBlank() || operation == "long_click" || node.checked != null ||
            important.containsMatchIn(hint) || PhoneUiMutationRisk.requiresConfirmation(operation, hint, node.description))
            return Decision.CONFIRM
        return Decision.PROCEED
    }
}
