package com.galaxyssi.chat

internal object SkydivePhonePolicy {
    // Only exact navigation semantics count. A screen coordinate or the word "back" inside
    // a longer ID (e.g. payment_callback) is not evidence of a navigation button.
    private val backNames = setOf("返回", "返回上一页", "返回上一级", "向上导航", "返回按钮",
        "返回上一层", "转到上一层级", "向上返回", "back", "go back", "navigate up", "navigate back",
        "back button", "previous page")
    private val backIds = setOf("back", "btn_back", "back_btn", "back_button", "button_back",
        "iv_back", "nav_back", "toolbar_back", "navigate_up", "action_bar_back", "back_arrow",
        "backbutton", "btnback", "ivback")

    fun isBackName(value: String) = value.trim().lowercase() in backNames

    private fun backId(node: PhoneUiNode) =
        node.viewId.substringAfterLast('/').lowercase() in backIds

    private val secret = Regex("(?i)(?:验证码|校验码|密码|口令|动态码|安全码|助记词|一次性代码|passcode|password|verification code|one.time (?:pin|code)|\\b(?:otp|cvv|pin)\\b)")
    // Keep Skydive's foreground button policy separate from non-interactive agent tools.
    private val destructive = Regex("(?i)(?:删除|移除|清除|清空|卸载|抹掉|\\b(?:delete|remove|erase|clear|uninstall|wipe)\\b)")
    private val pay = Regex("(?i)(?:支付|付款|转账|购买|下单|红包|\\b(?:pay|payment|purchase|transfer|buy)\\b|^checkout$)")
    enum class ClickHint { NONE, BACK, NAMED, UNKNOWN, IMPORTANT, PROTECTED }

    // Keep only a classification; do not forward hidden tooltip or action text to the model.
    fun clickHint(click: CharSequence?, tooltip: CharSequence?): ClickHint {
        val hints = listOfNotNull(click, tooltip).map { it.toString().trim() }.filter { it.isNotEmpty() }
        return when {
            hints.isEmpty() -> ClickHint.NONE
            hints.any { protectedText(it) || pay.containsMatchIn(it) } -> ClickHint.PROTECTED
            hints.any { destructive.containsMatchIn(it) } -> ClickHint.IMPORTANT
            hints.all(::isBackName) -> ClickHint.BACK
            hints.all { it.equals(hints.first(), ignoreCase = true) } &&
                hints.first().lowercase() !in setOf("tap", "click", "button", "点击", "轻触", "按钮") ->
                ClickHint.NAMED
            else -> ClickHint.UNKNOWN
        }
    }
    fun protectedText(text: String) = secret.containsMatchIn(text)
    fun visible(node: PhoneUiNode): String {
        if (node.password || node.editable) return ""
        val text = listOf(node.text, node.description).filter { it.isNotBlank() }.distinct().joinToString(" ")
        return if (protectedText(text)) "" else text.take(240)
    }
    fun protectedPage(frame: PhoneUiSnapshot) = !PhoneUiObservationPolicy.canMutatePackage(frame.packageName) ||
        frame.nodes.any { it.password || protectedText(it.text) || protectedText(it.description) ||
            it.editorHint.isNotEmpty() && protectedText(it.editorHint) }
    fun label(frame: PhoneUiSnapshot, node: PhoneUiNode, navigation: Boolean = true): String {
        val title = visible(node)
        if (title.isNotEmpty() || node.editable || node.password) return title
        return frame.nodes.asSequence().filter { it.path.startsWith(node.path + "/") }
            .map(::visible).filter(String::isNotBlank).take(4).joinToString(" ").take(240)
            .ifBlank {
                if (navigation && !frame.truncated && node.enabled && node.clickable && node.checked == null &&
                    (node.clickHint == ClickHint.BACK || node.clickHint == ClickHint.NONE && backId(node))) "Back" else ""
            }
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
    enum class Decision { PROCEED, REOBSERVE, CONFIRM, MANUAL }
    fun ordinaryLabel(text: String) = text.isNotBlank() && !protectedText(text) &&
        !pay.containsMatchIn(text) && !destructive.containsMatchIn(text)

    fun decide(operation: String, label: String, node: PhoneUiNode): Decision {
        val controlId = node.viewId.substringAfterLast('/').replace('_', ' ')
        val hint = "$label $controlId"
        if (node.password || protectedText(hint) || pay.containsMatchIn(label.trim()) ||
            pay.containsMatchIn(controlId)) return Decision.MANUAL
        if (operation == "set_text") return if (node.text.isNotEmpty() || node.textTruncated)
            Decision.CONFIRM else Decision.PROCEED
        if (operation.startsWith("scroll_")) return Decision.PROCEED
        if (destructive.containsMatchIn(hint)) return Decision.CONFIRM
        if (label.isBlank()) return Decision.REOBSERVE
        return Decision.PROCEED
    }

    data class Review(val decision: Decision, val reason: String, val title: String = "")

    private fun sameNavigation(nodes: List<PhoneUiNode>, titles: Map<String, String>): Boolean {
        val chain = nodes.sortedBy { it.path.length }
        if (chain.size < 2 || chain.any { !it.clickable || it.editable || it.checked != null ||
                !isBackName(titles[it.path].orEmpty()) }) return false
        // A nested hit can be the same button twice. Siblings are distinct even with equal labels.
        return chain.zipWithNext().all { (parent, child) ->
            child.path.startsWith(parent.path + "/") &&
                (parent.bounds == child.bounds || isBackName(visible(parent)) || backId(parent))
        }
    }

    /** Only controls hit by the pointer participate. Resolve risk before folding nested targets. */
    fun review(frame: PhoneUiSnapshot, hits: List<PhoneUiNode>, action: String, alignedImage: Boolean = false): Review {
        val buttons = hits.filter { it.clickable || it.longClickable || it.editable || it.checked != null }
        val risk = if (action == "long_click") action else "click"
        val tap = action == "click" || action == "select"
        val titles = buttons.associate { it.path to label(frame, it, navigation = tap) }
        val checks = hits.map { node ->
            val text = titles[node.path] ?: visible(node)
            text to decide(risk, text, node)
        }
        if (checks.any { it.second == Decision.MANUAL } || hits.any { it.clickHint == ClickHint.PROTECTED })
            return Review(Decision.MANUAL, "protected")
        if (action == "scroll" && hits.any { it.enabled && it.scrollable })
            return Review(Decision.PROCEED, "scroll")
        if (buttons.any { !it.enabled }) return Review(Decision.REOBSERVE, "disabled")
        val sensitive = checks.firstOrNull { it.second == Decision.CONFIRM }
        if (sensitive != null || buttons.any { it.clickHint == ClickHint.IMPORTANT })
            return Review(Decision.CONFIRM, "sensitive", sensitive?.first.orEmpty())
        if (buttons.any { it.editable }) return Review(Decision.REOBSERVE, "editable")
        if (buttons.any { it.clickHint == ClickHint.UNKNOWN })
            return Review(Decision.REOBSERVE, "conflicting_hints")
        // A named Android click action can corroborate the model's visual choice on this exact frame.
        val icon = buttons.singleOrNull()
        if (tap && alignedImage && !frame.truncated && icon != null && icon.clickable &&
            icon.clickHint == ClickHint.NAMED && titles[icon.path].isNullOrBlank())
            return Review(Decision.PROCEED, "visual_named_action")
        if (buttons.any { titles[it.path].isNullOrBlank() })
            return Review(Decision.REOBSERVE, "missing_label")
        if (action in setOf("swipe", "pinch") && hits.any { it.enabled && it.scrollable })
            return Review(Decision.PROCEED, "scroll")
        if (buttons.isEmpty()) return Review(Decision.REOBSERVE, "no_control")
        if (buttons.size > 1) {
            if (tap && !frame.truncated && sameNavigation(buttons, titles))
                return Review(Decision.PROCEED, "nested_navigation")
            if (tap && !frame.truncated && buttons.all { it.clickable && it.checked == null } &&
                buttons.map { it.bounds }.distinct().size == 1 && titles.values.distinct().size == 1 &&
                buttons.sortedBy { it.path.length }.zipWithNext().all { (outer, inner) ->
                    inner.path.startsWith(outer.path + "/")
                }) return Review(Decision.PROCEED, "nested_control", titles.values.first())
            return Review(Decision.REOBSERVE, "overlap")
        }
        val title = titles.getValue(buttons.single().path)
        return Review(Decision.PROCEED, "identified", title)
    }

    fun gestureDecision(frame: PhoneUiSnapshot, hits: List<PhoneUiNode>, action: String) =
        review(frame, hits, action).decision
}
