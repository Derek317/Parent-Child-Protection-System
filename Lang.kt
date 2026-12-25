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

fun L(zh: String, en: String): String = if (Lang.english) en else zh

/** "1 chat", "2 chats". */
internal fun count(n: Int, one: String, many: String): String = "$n ${if (n == 1) one else many}"
