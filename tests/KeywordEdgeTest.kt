package app.family.igguard

import org.junit.Assert.*
import org.junit.Test
import java.util.regex.Pattern

/** Keywords in mixed-language text. "(?U)" gives this Java the word rules of Android and Java 17. */
class KeywordEdgeTest {
    private fun asAndroid(r: Regex) = Pattern.compile("(?U)" + r.pattern, Pattern.CASE_INSENSITIVE)
    private fun keyword(text: String) = GuardEngine.SEXUAL_PATTERN.containsMatchIn(text).also { assertEquals(text, it, asAndroid(GuardEngine.SEXUAL_PATTERN).matcher(text).find()) }
    @Suppress("UNCHECKED_CAST")
    private val patterns = RiskTags::class.java.getDeclaredField("patterns").apply { isAccessible = true }.get(RiskTags) as Map<String, List<Regex>>
    private fun tag(text: String, tag: String) = (tag in RiskTags.of(listOf(RiskMessage("other", text)))).also { found -> assertEquals(text, found, patterns.getValue(tag).any { asAndroid(it).matcher(text).find() }) }

    @Test fun keywordsAreFoundInMixedLanguageText() {
        for (text in listOf("send nudes", "你有冇nudes呀", "有nudes", "nudes呀", "想睇porn。", "hook up嗎", "(sex)")) assertTrue(text, keyword(text))
    }
    @Test fun aLongerLatinWordIsStillNoKeyword() {
        for (text in listOf("Essex", "Middlesex大學", "sextant", "titsé", "ésex", "sex_ed", "cocktail", "peacock2")) assertFalse(text, keyword(text))
    }
    @Test fun riskLabelsAreFoundInMixedLanguageText() {
        for ((text, id) in listOf("add me on snap啦" to "platform_move", "你add me on snap" to "platform_move", "send me a pic啦" to "image_request", "dont tell anyone啊" to "secrecy",
            "where do u live呀" to "meet_up", "想要free robux嗎" to "money_or_gifts")) assertTrue(text, tag(text, id))
        assertFalse(tag("add me on snapfish", "platform_move"))
    }
}
