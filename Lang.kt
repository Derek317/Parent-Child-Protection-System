package app.family.igguard

import android.content.Context
import java.util.Locale

object Lang {
    @Volatile var english = false
        private set
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ui_language", Context.MODE_PRIVATE)
    fun choice(ctx: Context): String = prefs(ctx).getString("choice", "auto")!!
    fun load(ctx: Context) {
        val choice = choice(ctx)
        english = if (choice == "auto") Locale.getDefault().language != "zh" else choice == "en"
    }
    fun choose(ctx: Context, choice: String) {
        require(choice in setOf("auto", "zh", "en"))
        prefs(ctx).edit().putString("choice", choice).commit()
        load(ctx)
    }
}

/** One language on the screen: a Chinese text that ends with its own English copy is shown without the copy. */
fun L(zh: String, en: String): String = if (Lang.english) en else chineseOnly(zh, en)

/** Chinese and English together in Chinese mode, where the reader agrees to something or needs help fast. [zh] holds both. */
fun both(zh: String, en: String): String = if (Lang.english) en else zh

/** The same for texts written apart: the Chinese, then the English. */
fun bothOf(zh: String, en: String): String = if (Lang.english) en else "$zh\n$en"

private val JOINER = Regex("\\s*[/·] *$|\\n+$")
internal fun chineseOnly(zh: String, en: String): String {
    if (en.isEmpty() || !zh.endsWith(en)) return zh
    val head = zh.dropLast(en.length)
    val joiner = JOINER.find(head) ?: return zh
    return head.substring(0, joiner.range.first).takeIf { h -> h.any { it in '\u4E00'..'\u9FFF' } } ?: zh
}

/** "1 chat", "2 chats". */
internal fun count(n: Int, one: String, many: String): String = "$n ${if (n == 1) one else many}"
