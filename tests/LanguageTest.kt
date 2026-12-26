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

    @Test fun chineseModeShowsOneLanguage() {
        // A Chinese text followed by its own English copy, in the forms the app uses.
        for ((zh, en) in listOf("加入子女 · Add a child" to "Add a child", "僅分數模式 / Scores-only mode" to "Scores-only mode", "子女手機的擷取已暫停。\nCapture is paused." to "Capture is paused.", "先了解。\n\nRead first." to "Read first."))
            assertEquals(zh.substringBefore(en).trimEnd(' ', '·', '/', '\n'), L(zh, en))
        // Everything else is left as it is: names, numbers, and English that is part of the sentence.
        for ((zh, en) in listOf("中文" to "Chinese", "Convoy" to "Convoy", "在 Instagram" to "Instagram", "App: Convoy" to "Convoy", "A / B" to "B", "版本 6.2" to "6.2", "共 3 / 3" to "Total 3 / 3", "標題" to "")) assertEquals(zh, L(zh, en))
        // Where someone agrees or needs help fast, both stay together.
        assertEquals("我同意 / I agree", both("我同意 / I agree", "I agree"))
        Lang.choose(ctx, "en")
        assertEquals("Add a child", L("加入子女 · Add a child", "Add a child")); assertEquals("I agree", both("我同意 / I agree", "I agree"))
    }

    @Test fun noPageMixesTheTwoLanguages() {
        val pairs = Regex("[\\u4E00-\\u9FFF」。)]\\s*(?:[·/]|\\n)\\s*[A-Z][a-z]+ [a-z]+")
        fun pages(role: String) = if (role == "parent") listOf("overview", "alerts", "family", "scores", "settings", "role") else listOf("overview", "permissions", "settings", "unlock", "parent_view")
        for (role in listOf("parent", "child")) {
            LocalVault.preferences(ctx).edit().clear().commit(); ctx.deleteDatabase("family_evidence.db"); GuardEngine.setRole(ctx, role)
            val c = Robolectric.buildActivity(MainActivity::class.java).setup()
            try { for (page in pages(role)) {
                UiSupport.nav(c.get(), page); UiSupport.views(c.get(), "scores_loading"); org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                for (text in UiSupport.everything(UiSupport.current(c.get())) - setOf(ScoresUi.NEXT_STEPS, TeenHelp.TITLE, TeenHelp.ROW, "${TeenHelp.TITLE}。${TeenHelp.ROW}", "語言 · Language")) assertFalse("$role $page: $text", pairs.containsMatchIn(text))
            } } finally { c.pause().stop().destroy() }
        }
    }

    private fun button(a: MainActivity, choice: String) = UiSupport.all(a.window.decorView).last { it.tag == "language_$choice" } as Button

    /** Whoever agrees, withdraws or needs help fast can read it in either language. */
    @Test fun textsToAgreeToOrToActOnShowBothLanguages() {
        for (play in listOf(false, true)) {
            GuardEngine.captureServicesAvailable = !play
            fun texts() = with(ScoresChildCopy) { listOf(HOLD_TITLE, HOLD_BODY, HOLD_ASK, HOLD_ALLOW, WITHDRAW, WITHDRAW_TITLE, WITHDRAW_BODY, WITHDRAW_CONFIRM, CARD_TITLE, CARD_BODY, RECONSENT_CARD_TITLE, RECONSENT_CARD_BODY, METHOD_CARD_TITLE, METHOD_CARD_BODY, CARD_HELD, MODE_NOTICE_MAIN, MODE_NOTICE_TRANSPORT) } +
                ScoresUi.PARENT_ON_POINTS + ScoresUi.NEXT_STEPS
            Lang.choose(ctx, "en"); val english = texts(); Lang.choose(ctx, "zh"); val both = texts()
            for ((zh, en) in both.zip(english)) { assertTrue(zh, zh.endsWith(en) && zh.any { it in '\u4E00'..'\u9FFF' }); assertFalse(en, en.any { it in '\u4E00'..'\u9FFF' }) }
            // The first page: every paragraph a reader agrees to.
            val consent = ctx.getSharedPreferences("ig_guard_consent", android.content.Context.MODE_PRIVATE); consent.edit().clear().commit()
            val c = Robolectric.buildActivity(MainActivity::class.java).setup()
            try { for (text in UiSupport.texts(c.get().findViewById(android.R.id.content))) if (text.length > 40) assertTrue(text, Regex("[a-z]{3,} [a-z]{2,} [a-z]{2,}").containsMatchIn(text) && text.any { it in '\u4E00'..'\u9FFF' }) }
            finally { c.pause().stop().destroy(); AppConsent.accept(ctx, AppConsent.acknowledgments) }
        }
        GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES
    }
    @Test fun everyRiskTagHasALabelInTheChosenLanguage() {
        Lang.choose(ctx, "en"); for (tag in RiskTags.IDS) assertTrue(tag, RiskTags.label(tag).matches(Regex("[a-z][a-z ]+")))
        Lang.choose(ctx, "zh"); for (tag in RiskTags.IDS) assertTrue(tag, RiskTags.label(tag).none { it in 'a'..'z' })
    }
    @Test fun theChoiceCanFollowThePhoneAgain() {
        Lang.choose(ctx, "en"); GuardEngine.setRole(ctx, "child")
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            UiSupport.nav(c.get(), "settings"); assertTrue(button(c.get(), "en").isSelected); assertFalse(button(c.get(), "auto").isSelected)
            button(c.get(), "auto").performClick()
            assertEquals("auto", Lang.choice(ctx)); assertTrue(UiSupport.texts(UiSupport.current(c.get())).contains("淺色模式")); assertTrue(button(c.get(), "auto").isSelected)
        } finally { c.pause().stop().destroy() }
    }

    @Test fun theLanguageCanBeChangedBeforeSetupWithoutAgreeingToAnything() {
        val consent = ctx.getSharedPreferences("ig_guard_consent", android.content.Context.MODE_PRIVATE)
        LocalVault.preferences(ctx).edit().clear().commit(); consent.edit().clear().commit()
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get()
        try {
            fun box(tag: String) = a.findViewById<android.view.View>(android.R.id.content).findViewWithTag<android.widget.CheckBox>(tag)
            fun accept() = a.findViewById<android.view.View>(android.R.id.content).findViewWithTag<Button>("consent_accept")
            box("consent_terms").isChecked = true; box("consent_family").isChecked = true
            button(a, "en").performClick()
            assertEquals("Agree and continue", accept().text.toString())
            assertTrue("a ticked box stays ticked", box("consent_terms").isChecked && box("consent_family").isChecked); assertFalse("and no other is ticked", box("consent_transfer").isChecked)
            assertFalse(accept().isEnabled); assertFalse(AppConsent.hasAccepted(ctx))
            box("consent_transfer").isChecked = true; button(a, "zh").performClick()
            assertTrue(accept().isEnabled); assertFalse("changing the language is no agreement", AppConsent.hasAccepted(ctx))
            accept().performClick(); assertTrue(AppConsent.hasAccepted(ctx))
            val next = Robolectric.buildActivity(MainActivity::class.java).setup(); val role = next.get()
            try {
                assertFalse(UiSupport.texts(role.window.decorView).any { it.contains("we watch over growing up.") })
                button(role, "en").performClick(); assertTrue("the role page has it too", UiSupport.texts(role.window.decorView).any { it.contains("we watch over growing up.") })
                assertEquals("unconfigured", GuardEngine.getRole(ctx))
            } finally { next.pause().stop().destroy() }
        } finally { c.pause().stop().destroy(); consent.edit().clear().commit(); AppConsent.accept(ctx, AppConsent.acknowledgments) }
    }

    @Test fun theFirstPageSaysWhoIsReadingAndNamesTheStopPageForEnglishReaders() {
        val consent = ctx.getSharedPreferences("ig_guard_consent", android.content.Context.MODE_PRIVATE); consent.edit().clear().commit()
        for (play in listOf(false, true)) for (language in listOf("zh", "en")) {
            GuardEngine.captureServicesAvailable = !play; Lang.choose(ctx, language)
            val c = Robolectric.buildActivity(MainActivity::class.java).setup()
            try {
                val shown = UiSupport.texts(c.get().findViewById(android.R.id.content)); val summary = shown.indexOf(AppConsent.CHILD_SUMMARY)
                val parent = shown.indexOfFirst { it.contains("If this is the parent's phone") }; val child = shown.indexOfFirst { it.contains("If this is the child's phone:") }
                assertTrue("$language $play: $parent $child $summary", parent in 0 until child && child in 0 until summary)
                if (language == "zh" && !play) assertTrue(shown[summary].contains("under 「擷取範圍與停止」 (Capture scope and stop)"))
            } finally { c.pause().stop().destroy(); GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES }
        }
        AppConsent.accept(ctx, AppConsent.acknowledgments)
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
