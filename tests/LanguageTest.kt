package app.family.igguard

import android.app.Application
import android.widget.Button
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LanguageTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()

    @After fun chinese() { Locale.setDefault(Locale("zh", "HK")); Lang.choose(ctx, "auto") }

    @Test fun aPhoneSetToChineseShowsChineseAndAnyOtherLanguageShowsEnglish() {
        Lang.load(ctx)
        assertEquals("中文", L("中文", "English"))
        for (tag in listOf("en-US", "ja-JP", "fr-FR")) {
            Locale.setDefault(Locale.forLanguageTag(tag)); Lang.load(ctx)
            assertEquals(tag, "English", L("中文", "English"))
        }
        Locale.setDefault(Locale.forLanguageTag("zh-TW")); Lang.load(ctx)
        assertEquals("中文", L("中文", "English"))
    }

    @Test fun theChoiceInSettingsWinsOverThePhoneLanguageAndIsKept() {
        Lang.choose(ctx, "en")
        assertEquals("English", L("中文", "English"))
        Locale.setDefault(Locale.forLanguageTag("en-US")); Lang.choose(ctx, "zh")
        assertEquals("中文", L("中文", "English"))
        Lang.load(ctx)
        assertEquals("zh", Lang.choice(ctx))
    }

    @Test fun settingsOffersBothLanguagesAndSwitchesTheScreenAtOnce() {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            UiSupport.nav(c.get(), "settings")
            assertTrue(UiSupport.texts(UiSupport.current(c.get())).contains("淺色模式"))
            val english = UiSupport.all(UiSupport.current(c.get())).single { it.tag == "language_en" } as Button
            assertEquals("English", english.text.toString())
            assertEquals("中文", (UiSupport.all(UiSupport.current(c.get())).single { it.tag == "language_zh" } as Button).text.toString())
            english.performClick()
            val texts = UiSupport.texts(UiSupport.current(c.get()))
            assertTrue(texts.toString(), texts.contains("Light mode"))
            assertFalse(texts.contains("淺色模式"))
            assertEquals("en", Lang.choice(ctx))
        } finally { c.pause().stop().destroy() }
    }
}
