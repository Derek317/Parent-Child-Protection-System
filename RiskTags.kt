package app.family.igguard

// \b differs between platforms in mixed-language text. This word edge is the same everywhere: Latin letters (with accents), digits and _.
private const val LATIN = "A-Za-z0-9_\\u00C0-\\u024F\\u0300-\\u036F\\u1E00-\\u1EFF"
private const val EDGE = "(?:(?<![$LATIN])(?=[A-Za-z0-9_])|(?<=[A-Za-z0-9_])(?![$LATIN]))"
/** A keyword pattern whose \b is [EDGE]. */
internal fun keywordRegex(pattern: String) = Regex(pattern.replace("\\b", EDGE), RegexOption.IGNORE_CASE)

// Simplified characters and the traditional ones the patterns use, in the same order.
private const val SIMPLIFIED = "点爱约养职闪图电妈讲话诉听们别删对讯传发张几开镜头着紧个转过倾单独见来间带买钱现数礼网系"
private const val TRADITIONAL = "點愛約養職閃圖電媽講話訴聽們別刪對訊傳發張幾開鏡頭著緊個轉過傾單獨見來間帶買錢現數禮網係"
private val HIDDEN = Regex("[\\p{Cf}\\u034F\\uFE00-\\uFE0F]")
private val SPACES = Regex("[\\s\\p{Z}]+")
private val APOSTROPHES = Regex("[\u2018\u2019\u02BC\u00B4`]")

/** The text as the patterns expect it, for matching only: what is stored, shown or sent stays as it was written. */
internal fun forMatching(text: String): String {
    val plain = java.text.Normalizer.normalize(text.replace(HIDDEN, "").replace(APOSTROPHES, "'"), java.text.Normalizer.Form.NFKC).replace(SPACES, " ")
    return buildString(plain.length) { for (c in plain) { val i = SIMPLIFIED.indexOf(c); append(if (i < 0) c else TRADITIONAL[i]) } }
}

internal object RiskTags {
    val IDS = listOf("secrecy", "image_request", "platform_move", "meet_up", "money_or_gifts", "threat_to_share")

    private val labels get() = mapOf(
        "secrecy" to L("要求保密 · asks for secrecy", "asks for secrecy"),
        "image_request" to L("索取相片 · asks for photos", "asks for photos"),
        "platform_move" to L("要求轉用其他應用程式 · asks to move to another app", "asks to move to another app"),
        "meet_up" to L("約單獨見面 · asks to meet in person", "asks to meet in person"),
        "money_or_gifts" to L("提及金錢或禮物 · mentions money or gifts", "mentions money or gifts"),
        "threat_to_share" to L("威脅公開內容 · threatens to share", "threatens to share"),
    )

    private const val APPS = "snap|snapchat|telegram|tg|whatsapp|wechat|discord|signal|kik|line|微信"

    private val patterns: Map<String, List<Regex>> = mapOf(
        "secrecy" to listOf(
            """\b(don'?t|do not|never) tell (anyone|anybody|your|ur)\b""",
            """\b(our|a) (little )?secret\b""",
            """\bkeep (it|this|that|us) (a secret|secret|between us|quiet)\b""",
            """\bbetween (you and me|us)\b""",
            """\bdelete (this|the|our) (chat|messages?|convo)\b""",
            """(唔好|唔使|千祈唔好|不要|別)(話|講|告訴).{0,8}(知|聽)""",
            """(我哋|我們)(之間)?(嘅|的)秘密|保密""",
            """(刪|del)(咗|除|左)?(啲|d)?(對話|訊息|message|msg)""",
        ),
        "image_request" to listOf(
            """\bsend (me )?(a |some |more |ur |your )?(pic|pics|picture|pictures|photo|photos|selfie|selfies|nudes)\b(?! of (the |your |ur )?(homework|worksheet|notes|answers|project))""",
            """\bwhat are (you|u) wearing\b""",
            """\b(turn on|open) (your|ur) (cam|camera)\b""",
            """(send|傳|發|俾|畀|影)(返|嚟|過)?(我)?(張|幾張|啲|d)?(你嘅|你)?(相|自拍|裸照|全身相|pic|photo|selfie)""",
            """開(cam|鏡頭|camera)""",
            """你(而家)?著(緊)?(咩|乜)""",
        ),
        "platform_move" to listOf(
            """\b(add|text|message|dm|find) me on ($APPS)\b""",
            """\b(move|switch|go|talk|chat) (to|on|over to) ($APPS)\b""",
            """\bwhat'?s (your|ur) ($APPS)\b""",
            """(加|add)(我)?(個|嘅)?($APPS)""",
            """(轉|過)(去|到)?($APPS)(傾|講|聊|度)""",
            """(你|妳)(個|嘅)($APPS)(係|叫)?(咩|乜)""",
        ),
        "meet_up" to listOf(
            """\bmeet (up )?(alone|irl|in person|in real life|secretly)\b""",
            """\b(come|go) (over )?to my (place|house|flat|room|hotel|car)\b""",
            """\bwhere do (you|u) live\b""",
            """\b(come|be) alone\b""",
            """\bjust (the two of us|us two|you and me)\b""",
            """(單獨|一對一|私下)(出|見|約)""",
            """(嚟|來|上)我(屋企|家|間屋|酒店|房)""",
            """你(住|屋企)(喺|在)(邊|哪)""",
            """自己(一個人)?(嚟|來|出嚟)|唔好(帶|叫)(人|朋友|其他人)""",
        ),
        "money_or_gifts" to listOf(
            """\b(i'?ll|i will|i can|let me) (buy (you|u)|get (you|u) (a|an|some|the new|anything))\b""",
            """\b(gift ?card|steam card|itunes card|robux|v-?bucks)\b""",
            """\b(send|pay|give) (you|u|me) (money|cash|\$)|\bpay up\b""",
            """(買|送).{0,10}(俾|畀|比)你|(俾|畀|比)你(\$|錢|cash|現金)|(俾|畀|比)(錢|cash)我""",
            """點數卡|禮物卡""",
        ),
        "threat_to_share" to listOf(
            """\b(post|share|send|show|leak)(ing)? (your|ur|these|those) (pics|photos|pictures|nudes|videos?)\b""",
            """\b(send|show|post) (them|it|this) to (your|ur) (friends|family|parents|mum|mom|dad|school|teachers?)\b""",
            """\beveryone\b.{0,25}\b(will|gonna) see (them|it|those|your|ur)\b""",
            """\bexpose (you|u)\b""",
            """放上網|post上網|(你|你嘅)(啲)?(相|片|裸照).{0,10}(放上網|公開|send|傳|發|post)""",
        ),
    ).mapValues { (_, list) -> list.map { keywordRegex(it) } }

    fun of(messages: List<RiskMessage>): Set<String> {
        val incoming = messages.filter { it.speaker != "child" }.flatMap { listOf(it.text.replace('’', '\''), forMatching(it.text)) }
        return IDS.filter { tag -> incoming.any { text -> patterns.getValue(tag).any { it.containsMatchIn(text) } } }.toSet()
    }

    fun label(tag: String): String = labels.getValue(tag)
}
