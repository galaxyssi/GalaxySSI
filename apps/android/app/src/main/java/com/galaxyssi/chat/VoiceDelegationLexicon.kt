package com.galaxyssi.chat

/** Input vocabulary only. None of these phrases grant access outside a live, scoped review. */
internal object VoiceDelegationLexicon {
    val recurring = Regex(
        "^(?:每(?:隔|天|日|晚|早|周|星期|个?月|个?工作日|小时|[0-9一二两三四五六七八九十]+(?:分钟|小时|天))|工作日|" +
            "(?:daily|weekly|monthly|every|recurring|weekdays)\\b)", RegexOption.IGNORE_CASE)
    val dailyTime = Regex("^every day at (\\d{1,2}:\\d{2})(?=\\s|,)", RegexOption.IGNORE_CASE)
    private val schedulePrefix = Regex("^(?:(?:请)?帮我|请|please\\s+)[，, ]*", RegexOption.IGNORE_CASE)

    fun scheduleRequest(value: String): String? = value.trim().replaceFirst(schedulePrefix, "")
        .takeIf { recurring.containsMatchIn(it) }
    val extraTime = Regex(
        "^(?:[0-9:]|[上下]午|早上|晚上|中午|半|点|\\b(?:at|am|pm|a\\.m\\.|p\\.m\\.|except|on weekdays)\\b)",
        RegexOption.IGNORE_CASE)
    val privateSchedule = Regex(
        "聊天|微信|短信|订单|客户|文件|附件|账号|账户|通讯录|联系人|日历|健康记录|项目|交易|" +
            "\\b(?:chats?|contacts?|customers?|messages?|wechat|orders?|files?|accounts?|attachments?|calendar|projects?)\\b",
        RegexOption.IGNORE_CASE)
    val mailTask = Regex(
        "邮箱|邮件|收件箱|发件人|电子信箱|电邮|\\b(?:gmail|inbox|mailbox|mails?|e-?mails?)\\b|\\S+@\\S+",
        RegexOption.IGNORE_CASE)
    val mailPreviews = setOf("同意查询", "同意查邮件", "可以查邮件", "查邮件吧", "check mail", "check my mail")
    val mailExcerpts = setOf("同意读正文", "同意读取正文", "可以读正文", "read excerpts", "read the excerpts")
    val mailDocuments = setOf("同意查文件", "同意找文件", "可以查文件", "find files", "find the files")
    val refusals = setOf("不同意", "不允许", "取消", "不要", "不用了", "别查了", "不查了",
        "不行", "拒绝", "no", "no thanks", "cancel", "stop")
    val withdrawals = setOf("取消", "cancel", "stop")
    val manualExcerpt = setOf("手动选择", "手动选", "我自己选", "select manually", "choose manually")
    val wholeExcerpt = setOf("整条回复", "整条回答", "全部段落", "全文", "the whole reply", "whole reply", "all lines")
    private val cardinal = listOf("one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten")
    private val paragraph = Regex(
        """(?:选|只选|引用)?第?\s*([1-9]\d{0,2}|[一二三四五六七八九十])\s*[段行]|""" +
            """(?:line|paragraph) ([1-9]\d{0,2}|[a-z]+)|""" +
            """(?:the )?(first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth) (?:line|paragraph)""")

    fun excerptNumber(words: String): Int? {
        val value = paragraph.matchEntire(words)?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() } ?: return null
        return value.toIntOrNull() ?: if (value in cardinal) cardinal.indexOf(value) + 1
            else VoiceMessageDraft.explicitChoice(value).takeIf { it > 0 }
    }

    val desktopRoute = Regex(
        """(?:发(?:送)?[到给至]|交给)\s*(?:我的?)?\s*(?:电脑(?:端|上)?|桌面端|desktop\b)[，,：: ]*|""" +
            """\bsend\s+(?:(?:this|the)\s+(?:task|request|instruction)\s+)?to\s+(?:my\s+)?(?:computer|desktop|pc)\b[,: ]*""",
        RegexOption.IGNORE_CASE)

    val toSelf = Regex("(?:发送|发给|发到|传到|分享给)(?:到|给)?我(?:的)?手机|\\bsend to my phone\\b", RegexOption.IGNORE_CASE)
    val mentionsDraft = Regex("附件|草稿|上传的|\\b(attachments?|draft|uploaded)\\b", RegexOption.IGNORE_CASE)
    val alarm = Regex("^(?:请|帮我|给我|在手机上)*(?:设置|设定|设|定)(?:一个|个)?(.+?)的?闹钟$")
    val alarmEn = Regex("^(?:please )?set (?:an? |the )?alarm (?:for |at )?(.+)$", RegexOption.IGNORE_CASE)
    val clock = Regex("^(今天|明天|明早|明晚)?(早上|上午|下午|晚上)?" +
        "([0-9]{1,2}|[一二两三四五六七八九十]{1,3})(?:(?:点|时)(半|[0-9]{1,2}分?)?|[:：]([0-9]{2}))$")
    val clockEn = Regex("^(?:([01]?\\d|2[0-3]):([0-5]\\d)|([1-9]|1[0-2])(?::([0-5]\\d))? ?(am|pm))( tomorrow| today)?$",
        RegexOption.IGNORE_CASE)
    val once = Regex("^(?:请|帮我|在手机上)*(.{1,35}?)后提醒我(.{1,100})$")
    val onceEn = Regex("^(?:please )?remind me in (.{1,35}?) to (.{1,100})$", RegexOption.IGNORE_CASE)
    val compound = Regex("再帮我|然后|并且|并帮我|同时|顺便|每[天周月年]|[?？。；;!！]|\\b(?:and then|every|repeat|also)\\b",
        RegexOption.IGNORE_CASE)

    fun localAlarmTime(raw: String): Pair<java.time.LocalTime, Int?>? {
        val english = clockEn.matchEntire(raw.lowercase())?.groupValues
        if (english != null) {
            val hour = if (english[1].isNotEmpty()) english[1].toInt() else
                english[3].toInt() % 12 + if (english[5] == "pm") 12 else 0
            val minute = english[2].ifEmpty { english[4] }.toIntOrNull() ?: 0
            return java.time.LocalTime.of(hour, minute) to when (english[6]) {
                " today" -> 0
                " tomorrow" -> 1
                else -> null
            }
        }
        val parts = clock.matchEntire(raw)?.groupValues ?: return null
        val day = when (parts[1]) {
            "今天" -> 0
            "" -> null
            else -> 1
        }
        val period = when (parts[1]) {
            "明早", "明晚" -> if (parts[2].isNotEmpty()) return null else parts[1]
            else -> parts[2]
        }
        val token = parts[3]
        val hour = token.toIntOrNull() ?: AgentDeviceIntent.completeDurationSeconds(token + "秒") ?: return null
        val normalized = when (period) {
            "" -> hour
            "上午", "早上", "明早" -> hour.takeIf { it in 1..11 } ?: return null
            else -> hour.takeIf { it in 1..11 }?.plus(12) ?: return null
        }
        val field = parts[4].ifEmpty { parts[5] }
        val minute = when (field) {
            "" -> 0
            "半" -> 30
            else -> field.removeSuffix("分").toIntOrNull() ?: return null
        }
        if (normalized !in 0..23 || minute !in 0..59) return null
        return java.time.LocalTime.of(normalized, minute) to day
    }
    val projectFolder = Regex(
        "项目(?:的)?(?:文件夹|目录|资料夹)|\\bproject (?:folder|directory)\\b", RegexOption.IGNORE_CASE)
    val documentTask = Regex(
        "文件|资料|报价单?|合同|定稿|终稿|附件|文档|表格|演示稿|草稿|" +
            "\\b(?:files?|documents?|quotes?|quotations?|contracts?|attachments?|spreadsheet|drafts?)\\b|" +
            "pdf|docx|xlsx|pptx", RegexOption.IGNORE_CASE)
    val documentFormats = setOf("pdf", "docx", "xlsx", "pptx", "csv", "txt", "md")
    private val reference = Regex("""(?<![a-z0-9_.-])[a-z]{1,12}[-_]\d{2,16}(?:\.\d{1,8})*(?:[-_][a-z0-9]{1,12})*(?![a-z0-9_-]|\.\d)""",
        RegexOption.IGNORE_CASE)

    fun documentNumbers(text: String) = reference.findAll(text).map { it.value.lowercase() }

    fun requestedReference(goal: String): String? {
        if (!documentTask.containsMatchIn(goal)) return null
        val matches = reference.findAll(goal).toList()
        if (matches.isEmpty()) return null
        if (matches.any { it.value.length > 80 ||
                excludedFormat.containsMatchIn(goal.substring(0, it.range.first).takeLast(32)) })
            return VoiceDocumentIntent.CLARIFY
        return matches.map { it.value.lowercase() }.distinct().singleOrNull() ?: VoiceDocumentIntent.CLARIFY
    }

    private val documentFormat = Regex("(?<![a-z0-9])(" + documentFormats.joinToString("|") +
        ")(?:s)?(?![a-z0-9])", RegexOption.IGNORE_CASE)
    private val genericDocument = Regex(
        "报价单?|文档|文件|资料|合同|附件|定稿|终稿|正式版|最终版|最新版?|草稿|初稿|表格|演示稿|" +
            "\\b(?:the|a|an|files?|documents?|quotes?|quotations?|contracts?|attachments?|spreadsheets?|drafts?|final|latest|signed|version)\\b",
        RegexOption.IGNORE_CASE)

    fun distinctiveDocumentClue(value: String): Boolean {
        val stem = if (value.substringAfterLast('.', "").lowercase() in documentFormats)
            value.substringBeforeLast('.') else value
        return stem.lowercase() !in documentFormats &&
            genericDocument.replace(stem, "").any { it.isLetterOrDigit() }
    }
    private val excludedFormat = Regex(
        "(?:不要|不用|不发|别发|排除|忽略|不含|而非|而不是|不要发|不要找|不需要|不是|除了?)\\s*\\.?$|" +
            "\\b(?:not|no|exclude|except|skip|without|instead of|rather than)\\s+(?:a |the )?\\.?$", RegexOption.IGNORE_CASE)

    // Multiple positive formats may describe a conversion, not a choice of interchangeable files.
    fun requestedFormat(goal: String): String? {
        val mentions = documentFormat.findAll(goal).toList()
        if (mentions.isEmpty()) return null
        val (excluded, requested) = mentions.partition {
            excludedFormat.containsMatchIn(goal.substring(0, it.range.first).takeLast(32))
        }
        val only = requested.map { it.groupValues[1].lowercase() }.distinct().singleOrNull()
        return if (only == null || excluded.any { it.groupValues[1].equals(only, ignoreCase = true) })
            VoiceDocumentIntent.CLARIFY else only
    }

    private val appNames = Regex("微信|淘宝|(?<![a-z0-9])(?:wechat|weixin|taobao)(?![a-z0-9])", RegexOption.IGNORE_CASE)
    private val appRecords = Regex(
        "消息|聊天|客户|提到|说的|订单|物流|快递|包裹|到哪|发货|签收|报价单|公众号|视频号|" +
            "\\b(?:messages?|chats?|customers?|clients?|mentioned|orders?|parcels?|packages?|delivery|tracking|shipment|quotes?)\\b",
        RegexOption.IGNORE_CASE)
    private val excludedApp = Regex(
        "(?:不要|不用|不必|不查|别|禁止|排除|除了?|忽略|不含)[^，。！？,;；]{0,10}$|" +
            "\\b(?:not|never|exclude|except|skip|don['’]t|without)\\b[^.,;!?]{0,25}$", RegexOption.IGNORE_CASE)
    private val fileLookup = Regex(
        "找|搜|核对|比对|匹配|对照|查(?:一下|看|询)?(?:电脑|本地|项目|文件)|" +
            "\\b(?:find|locate|look up|search|compare|cross-check|match|verify)\\b", RegexOption.IGNORE_CASE)
    private val noLookup = Regex(
        "(?:不要|不用|禁止|别|不要再|无需|不必|不准|不许|不需要)[^，。；,;]{0,10}(?:找|搜|文件|电脑|本地|项目目录)|" +
            "\\b(?:not|never|without|don['’]t)\\b[^.,;]{0,28}\\b(?:find|locate|search|files?|look up)\\b",
        RegexOption.IGNORE_CASE)

    private val messageObject = Regex(
        "消息|聊天记录|对话|记录|订单|物流|公众号|视频号|" +
            "\\b(?:messages?|chats?|conversations?|orders?|tracking|posts?)\\b", RegexOption.IGNORE_CASE)

    fun wantsFileLookup(goal: String): Boolean {
        if (!documentTask.containsMatchIn(goal) || noLookup.containsMatchIn(goal)) return false
        // Looking for *messages* about a quote is not permission to search local files.
        // A separate lookup clause or an explicit file destination can narrow the object.
        if (!messageObject.containsMatchIn(goal)) return fileLookup.containsMatchIn(goal) ||
            VoiceDocumentIntent(goal).delivery
        return goal.split('，', '。', ',', ';', '；', '\n').any { part ->
            documentTask.containsMatchIn(part) &&
                (!messageObject.containsMatchIn(part) || projectFolder.containsMatchIn(part)) &&
                (fileLookup.containsMatchIn(part) || VoiceDocumentIntent(part).delivery)
        }
    }

    // null = no named record lookup; empty = excluded or more than one source, clarify first.
    fun recordSource(goal: String): String? {
        if (!appRecords.containsMatchIn(goal) || projectWork.containsMatchIn(goal)) return null
        val names = appNames.findAll(goal).toList()
        if (names.isEmpty()) return null
        val included = names.filterNot { excludedApp.containsMatchIn(goal.substring(0, it.range.first)) }
        return included.distinctBy { sourceKey(it.value) }.singleOrNull()?.value.orEmpty()
    }

    fun sourceKey(name: String): String = when (name.lowercase()) {
        "微信", "wechat", "weixin" -> "wechat"
        "淘宝", "taobao" -> "taobao"
        else -> ""
    }

    // Only explicit labels, not amounts, dates, phone numbers or tracking references.
    val orderNumber = Regex(
        """(?:订单(?:编?号(?:码)?|ID)?|\border(?:\s*(?:no\.?|number|id))?)\s*(?:为|是|[:#])?\s*([0-9](?:[ \t]*[0-9])*)(?![A-Za-z0-9_-])""",
        RegexOption.IGNORE_CASE)
    val orderField = Regex("""(?:订单(?:编?号(?:码)?|ID)|\border\s*(?:no\.?|number|id))""", RegexOption.IGNORE_CASE)
    val quotedChat = Regex(
        """(?:微信(?:里|上|中)?(?:的)?(?:客户|联系人|群聊)?|客户|联系人|群聊|\b(?:chat with|messages from|client|customer|contact|group))\s*["“「『]([^"“”「」『』\r\n]{1,80})["”」』]""",
        RegexOption.IGNORE_CASE)
    val namedChat = Regex(
        """(?:微信(?:里|上|中)?(?:的)?(?:客户|联系人|群聊)?|客户|联系人|群聊)\s*([\u3400-\u9fffA-Za-z0-9_·-]{2,32}?)(?:的消息|的聊天记录|提到的|发来的|说的)""")
    val genericChatScope = Regex("^(?:关于|所有|全部|今天|昨天|昨日|今日|上周|本周|最近|刚才|上次|最新|重要|未读|包含|有关)")
    val genericChat = setOf("客户", "联系人", "群聊", "朋友", "所有人", "全部", "所有", "今天", "昨天", "昨日",
        "今日", "上周", "最近", "上次那个客户", "那个客户", "这位客户", "重要", "未读", "里的", "群里", "对方")
    fun excludedRecord(prefix: String) = excludedApp.containsMatchIn(prefix.takeLast(40))

    private val chatDay = Regex(
        """(?:上个?|这个?|本)(?:周|星期|礼拜)[一二三四五六日天末]?|今天|今日|昨天|昨日|最近(?:七|7)天|\b(?:today|yesterday|last week|this week|(?:last|past) (?:7|seven) days)\b""",
        RegexOption.IGNORE_CASE)
    private val timeQualifier = Regex("""^(?:之前|之后|以前|以后|以来|上午|下午|晚上|早上|凌晨|中午|前|后|起|至|到|\s+(?:morning|evening|afternoon|before|after)\b)""",
        RegexOption.IGNORE_CASE)

    // A time constraint on WeChat messages is not a file modification date.
    fun chatPeriod(goal: String): String? {
        val source = recordSource(goal) ?: return null
        val days = chatDay.findAll(goal).toList()
        if (days.isEmpty()) return null
        // An excluded or conflicting chat source is not an unrestricted time range.
        if (source.isEmpty() && appNames.findAll(goal).any { sourceKey(it.value) == "wechat" })
            return VoiceWindowGate.AMBIGUOUS
        if (sourceKey(source) != "wechat") return null
        val match = days.singleOrNull() ?: return VoiceWindowGate.AMBIGUOUS
        if (excludedRecord(goal.substring(0, match.range.first)) ||
            timeQualifier.containsMatchIn(goal.substring(match.range.last + 1))) return VoiceWindowGate.AMBIGUOUS
        return when (val day = match.value.lowercase()) {
            "昨天", "昨日", "yesterday" -> "yesterday"
            "今天", "今日", "today" -> "today"
            "最近七天", "最近7天", "last 7 days", "past 7 days", "last seven days", "past seven days" -> "last_7_days"
            "last week" -> "last_week"
            "this week" -> "this_week"
            else -> {
                val week = if (day.startsWith("上")) "last_week" else "this_week"
                val index = "一二三四五六日天".indexOf(day.last())
                when {
                    day.endsWith("末") -> week + "_weekend"
                    index >= 0 -> week + "_" + index.coerceAtMost(6)
                    else -> week
                }
            }
        }
    }

    val otherRecipient = Regex(
        "(?:发给|传给|分享给|转给|发送给)(?:我们|我方|我司|我的(?!手机|设备))|" +
            "\\breturn\\b.{0,60}\\bto (?!me\\b|(?:my|this) (?:phone|device)\\b)", RegexOption.IGNORE_CASE)
    val finalDocument = Regex("定稿|终稿|正式版|最终版|\\bfinal(?:ized)?\\b", RegexOption.IGNORE_CASE)
    val noFinal = Regex(
        "不要[^，。；,;]{0,3}(?:定稿|终稿|正式版|最终版)|未定稿|非定稿|非正式版|非最终版|\\b(?:not|non)[ -]final\\b",
        RegexOption.IGNORE_CASE)
    val returnDocument = Regex(
        "发回(?:来|我)|发给我|传给我|传回来|回传.{0,6}(?:手机|本机|给我)|(?:下载|存|保存|传输)到(?:我的?)?手机|" +
            "\\breturn\\b|\\b(?:download|send|transfer|save|deliver)\\b.{0,55}\\b(?:to (?:my |this )?(?:phone|device)|back to me|to me)\\b",
        RegexOption.IGNORE_CASE)
    val avoidReturn = Regex(
        "(?:不准|不要|禁止|别|不用|不必|不需要|无需|不能|不)[^，。；,;]{0,8}(?:发给|发到|发送|回传|传给|下载|保存)|" +
            "(?:不准|不要|禁止|别|不用|不必|不需要|无需|不能|不)(?:再|给我)?(?:发|传)(?:了|送|[，。！？,!?\\s]|$)|" +
            "\\b(?:never|not|don['’]t|without|no)\\b[^.,;]{0,22}\\b(?:send\\w*|return\\w*|download\\w*|transfer\\w*|sav\\w*|deliver\\w*)\\b",
        RegexOption.IGNORE_CASE)
    val negativeDocument = Regex(
        "草稿|初稿|待审|未定稿|非定稿|暂定|非正式版|非最终版|\\b(?:drafts?|preliminary|wip|not final|non final|unapproved)\\b",
        RegexOption.IGNORE_CASE)
    val skipDrafts = Regex(
        "(?:排除|不要|别发|忽略|去掉|不含).{0,6}(?:草稿|初稿)|" +
            "\\b(?:exclude|skip|omit|ignore|excluding|without|no) (?:the )?drafts?\\b", RegexOption.IGNORE_CASE)
    val versionOrder = Regex(
        "(?:最高|最大|最新)版本号|版本号(?:最高|最大)|\\b(?:highest|largest) (?:file(?:name)? )?version\\b",
        RegexOption.IGNORE_CASE)
    val modifiedOrder = Regex(
        "(?:最后|最近|最新|最晚)(?:一次)?修改|修改时间(?:最近|最新|最晚)|\\b(?:last|most recently|latest) modified\\b",
        RegexOption.IGNORE_CASE)
    val avoidFileOrder = Regex(
        "(?:不要|别|不能|不按|忽略).{0,12}(?:版本号|修改)|" +
            "\\b(?:never|not|don't|ignore|without)\\b.{0,32}\\b(?:version|modified)\\b", RegexOption.IGNORE_CASE)
    val avoidProjectFolder = Regex(
        "(?:不要|不许|别|不能|不去|排除).{0,12}项目|\\b(?:never|except|don['’]t|do not|exclude)\\b.{0,26}\\bproject\\b",
        RegexOption.IGNORE_CASE)
    val projectReference = Regex(
        "接着|接续|继续|原来?的?(对话|项目|会话)|刚才|上次|之前的|codex|\\b(continue|resume|previous|last|earlier)\\b",
        RegexOption.IGNORE_CASE)
    val projectWork = Regex(
        "修复|修一下|接着修|修好|继续修|改代码|写代码|跑.{0,6}测试|运行.{0,6}测试|编译|构建|重构|" +
            "\\b(fix|refactor|implement|debug|build|compile|run (?:the )?tests?)\\b", RegexOption.IGNORE_CASE)
    val projectUnsafe = Regex(
        "不要|别再|取消|停止|部署|推送|提交|发布|上传|登录|账户|账号|微信|邮箱|邮件|订单|[;；\u0060$<>|&\\\\/]|" +
            "\\b(never|stop|cancel|don't|do not|deploy|push|commit|upload|email|login|account|order|sudo)\\b",
        RegexOption.IGNORE_CASE)
    // A return to this call is display, not forwarding to a third party.
    // Only remove the local destination clause when checking an ordinary caption.
    private val toCurrentCall = Regex(
        """(?:转发|发送|发|传|回传)(?:回来?|到|至)(?:到|在)?(?:(?:本次|当前|这次|这个)(?:通话|会话|(?:实时)?对话)|实时对话)""" +
            """(?:里|中)?(?=$|[\s，。！？,;；.!?]|并|再)|""" +
            """\b(?:send|forward)\s+(?:it\s+)?(?:back\s+)?to\s+this\s+(?:call|chat)\b(?!\s+(?:room|group))""",
        RegexOption.IGNORE_CASE)
    private val pastAction = Regex("""(?:已经?|的|昨天|今天|刚才|刚刚|之前|刚)发送(?:过|了)?的""")

    fun desktopReviewScope(value: String): String {
        if ("群发" in value) return value
        val scope = value.trim().replaceFirst(desktopRoute, "").replace(toSelf, "")
        return if (toCurrentCall.containsMatchIn(scope)) scope.replace(toCurrentCall, " ").replace(pastAction, " ")
            else scope
    }

    val review = Regex(
        "付款|支付|转账|购买|下单|删除|移除|清空|卸载|密码|密钥|验证码|授权登录|公开发布|转发|群发|" +
            "发送|发给|发到|发邮件给|分享给|团队持续执行|多智能体|" +
            "\\b(pay|payment|purchase|transfer money|place an order|delete|remove|erase|uninstall|password|" +
            "passcode|credentials?|api key|publish|forward|send|share|multi-agent)\\b",
        RegexOption.IGNORE_CASE
    )

    val independentTasks = Regex("""\s*[，,。;；]?\s*(?:另外|同时|顺便|\band also\b)\s*[，,]?\s*""",
        RegexOption.IGNORE_CASE)
}
