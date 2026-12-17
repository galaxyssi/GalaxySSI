package com.galaxyssi.chat

import java.text.Normalizer
import java.util.Locale

/** A login screen can only stop a review. Its absence never proves identity or account access. */
internal object VoiceWindowGate {
    val notices = setOf(R.string.voice_window_sign_in, R.string.voice_window_unreadable,
        R.string.voice_window_check_failed, R.string.voice_window_update, R.string.voice_window_not_found,
        R.string.voice_window_wrong_order, R.string.voice_window_wrong_chat, R.string.voice_window_one_record,
        R.string.voice_window_date_unverified, R.string.voice_window_file_unverified)

    const val BINDING = "window_target_v1"
    const val AMBIGUOUS = "clarify"

    private fun normalize(text: String) =
        Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT).trim()

    private fun number(match: MatchResult) = match.groupValues[1].filter(Char::isDigit)
    private fun digest(source: String, value: String) = AgentNativeJsonCodec.sha256(source + ":" + value)

    // The original utterance is already bound by VoiceTaskAdmission. Do not add
    // another copy of the name or order number to transport or receipt fields.
    fun target(goal: String): String? {
        val lexicon = VoiceDelegationLexicon
        val source = lexicon.sourceKey(lexicon.recordSource(goal).orEmpty())
        val text = normalize(goal)
        val matches = when (source) {
            "taobao" -> lexicon.orderNumber.findAll(text).map { it to number(it) }
                .filter { (match, digits) -> digits.length >= 6 || lexicon.orderField.containsMatchIn(match.value) }
            "wechat" -> {
                val named = lexicon.namedChat.findAll(text).filterNot {
                    it.groupValues[1] in lexicon.genericChat || lexicon.genericChatScope.containsMatchIn(it.groupValues[1])
                }
                (lexicon.quotedChat.findAll(text) + named).map { it to it.groupValues[1].trim() }
            }
            else -> return null
        }.toList()
        if (matches.isEmpty()) return null
        val value = matches.map { it.second }.distinct().singleOrNull() ?: return AMBIGUOUS
        if (value.isEmpty() || matches.any { lexicon.excludedRecord(text.substring(0, it.first.range.first)) } ||
            source == "taobao" && value.length !in 6..32) return AMBIGUOUS
        return digest(source, value)
    }

    fun recordIssue(source: String, expected: String?, observed: AgentOcrResult): Int? {
        if (expected == null) return null
        if (expected == AMBIGUOUS) return R.string.voice_window_one_record
        if (source == "taobao") {
            val numbers = observed.lines.flatMap { row ->
                val text = normalize(row.text)
                VoiceDelegationLexicon.orderNumber.findAll(text).filter {
                    VoiceDelegationLexicon.orderField.containsMatchIn(it.value)
                }.map(::number).toList()
            }.distinct()
            val found = numbers.singleOrNull()
            return if (found != null && digest(source, found) == expected) null else R.string.voice_window_wrong_order
        }
        // Ignore sidebar hits, message bodies and substrings of another chat.
        if (source == "wechat" && observed.width > 0 && observed.height > 0 &&
            observed.lines.any { line ->
                line.top >= 0 && line.bottom > line.top && line.bottom <= observed.height * 0.18 &&
                    line.left >= observed.width * 0.24 && line.right in (line.left + 1)..observed.width &&
                    digest(source, normalize(line.text)) == expected
            }) return null
        return R.string.voice_window_wrong_chat
    }

    private val challenge = Regex(
        "(?:请)?(?:使用|用)?(?:手机)?(?:微信|淘宝|支付宝|手机淘宝)?(?:扫(?:描)?(?:二维码|码))" +
            "(?:安全)?登[录陆]|(?:请)?(?:在)?手机(?:上)?确认登[录陆]|" +
            "(?:请)?(?:重新)?登[录陆](?:微信|淘宝)(?:账号|帐号)?|" +
            "scan(?:the)?(?:qr)?codeto(?:login|signin)|(?:signin|login)to(?:wechat|taobao)")
    private val buttons = setOf("登录", "登錄", "登录账号", "立即登录", "请先登录", "重新登录",
        "login", "signin", "signinnow", "loginnow")
    private val credentials = setOf("请输入密码", "请输入验证码", "手机号", "账号密码", "忘记密码", "忘记密码?",
        "短信登录", "密码登录", "验证码登录", "获取验证码", "切换账号", "切换帐号", "注册账号",
        "password", "forgotpassword?", "forgotpassword", "switchaccount", "verificationcode", "createaccount")

    fun obstacle(lines: List<String>): Int? {
        val visible = lines.asSequence().map {
            Normalizer.normalize(it, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
                .filterNot(Char::isWhitespace).trimEnd('.', '。', '!', '！')
        }.filter { row -> row.count(Char::isLetterOrDigit) >= 2 }.toSet()
        if (visible.isEmpty()) return R.string.voice_window_unreadable
        if (visible.any { challenge.matches(it) } ||
            visible.any { it in credentials } && visible.any { it in buttons } ||
            "密码登录" in visible && ("短信登录" in visible || "验证码登录" in visible)) {
            return R.string.voice_window_sign_in
        }
        return null
    }
}
