package app.family.igguard

import android.app.Notification
import android.app.NotificationManager
import android.os.Looper
import android.widget.CheckBox
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.UUID
import java.util.concurrent.TimeUnit

/** The Play edition reads nothing from Instagram and sends no message text, so no page, sheet or notification says that it does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlayWordingTest : UploadTestBase() {
    private val nm get() = ctx.getSystemService(NotificationManager::class.java)
    private val untrue = listOf("still receives messages", "sends messages to your parent", "messages are sent to your parent", "earlier behaviour applies", "earlier behaviour continues", "earlier mode continues", "earlier mode applies",
        "reads Instagram notifications", "read Instagram notifications and conversation", "reading service", "capture", "Screen protection", "found automatically", "after a notification arrives",
        "read from the screen", "Restricted settings", "until your child allows", "until you allow",
        "像以往一樣收到訊息", "原有的運作方式", "再次把訊息加密傳給家長", "擷取", "訊息會再傳送給家長", "子女模式會讀取", "讀取服務", "畫面擷取", "畫面保護", "後自動識別", "等待自動識別", "從畫面讀取", "受限設定", "直到子女在自己")

    @Before fun playEdition() { GuardEngine.captureServicesAvailable = false; ParentUiAuthFixture.autoApprove = true; shadowOf(ctx).grantPermissions("android.permission.POST_NOTIFICATIONS") }
    @After fun restore() { GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES; Lang.choose(ctx, "auto") }

    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
    private fun policy(on: Boolean) = RiskLocal.receivePolicy(ctx, UUID.randomUUID().toString(), on, ScoresMethod.UPLOAD)
    private fun <T> on(page: String, block: (MainActivity) -> T): T {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try { UiSupport.nav(c.get(), page); idle(); if (page == "scores") UiSupport.views(c.get(), "scores_loading"); return block(c.get()) } finally { c.pause().stop().destroy() }
    }
    /** The page and each of [sheets] (rows and buttons that open one), with every word a reader can meet. */
    private fun words(page: String, vararg sheets: String): String = on(page) { a ->
        val out = UiSupport.everything(UiSupport.current(a)).toMutableList()
        for (sheet in sheets) {
            UiSupport.all(UiSupport.current(a)).first { it.isClickable && (it.contentDescription?.startsWith(sheet) == true || (it as? android.widget.TextView)?.text?.toString() == sheet) }.performClick(); idle()
            val dialog = ShadowDialog.getLatestDialog(); assertTrue(sheet, dialog.isShowing)
            out += UiSupport.everything(dialog.window!!.decorView); dialog.dismiss(); idle()
        }
        out.joinToString("\n").replace("never reads Instagram", "")
    }
    private fun check(state: String) {
        for (english in listOf(true, false)) {
            Lang.choose(ctx, if (english) "en" else "zh")
            val scope = L("停止分析及傳送", "Stop analysis and sending"); val details = L("裝置及家庭詳情", "Device and family details"); val terms = L("權限與相容性", "Permissions and compatibility"); val diagnostics = L("連接與診斷", "Connection and diagnostics")
            for ((page, seen) in listOf("overview" to words("overview", scope, details), "permissions" to words("permissions"), "scores_consent" to words("scores_consent"), "scores_change" to words("scores_change"), "unlock" to words("unlock"), "help" to words("help"), "parent_view" to words("parent_view"), "settings" to words("settings", terms, diagnostics)))
                for (word in untrue) assertFalse("$state, $page: \"$word\" in\n$seen", seen.contains(word, ignoreCase = true))
        }
    }

    @Test fun noChildPageOrSheetSpeaksOfReadingInstagram() {
        check("paired")
        installModel(); policy(true); check("asked, not agreed")
        RiskModelStore.memoryProbe = { 2L shl 30 }; check("asked, phone too small"); RiskModelStore.memoryProbe = { 8L shl 30 }
        assertTrue(RiskLocal.accept(ctx)); check("agreed")
        policy(false); check("switched off")
        prefs.edit().putBoolean("collection_withdrawn", true).commit(); check("stopped")
    }
    @Test fun beforeAgreementTheTeenIsToldThatNothingIsSent() {
        installModel(); policy(true)
        assertTrue(words("overview").contains("你同意之前，不會儲存或分析任何內容，也不會傳送訊息或分數給家長。"))
        Lang.choose(ctx, "en")
        assertTrue(words("overview").contains("Until you agree, nothing is stored or analysed, and no messages or scores are sent to your parent."))
    }
    @Test fun aSwitchOffBeforeAgreementPromisesNoMessagesToTheParent() {
        installModel(); policy(true); policy(false)
        assertEquals("off", RiskLocal.pendingChangeNotice(ctx))
        val notice = nm.let { shadowOf(it).getNotification(7002) }.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        for (text in listOf(words("scores_change"), notice)) { assertTrue(text, text.contains("你的訊息也不會傳給家長")); for (word in untrue) assertFalse(word, text.contains(word)) }
        Lang.choose(ctx, "en")
        val page = words("scores_change"); assertTrue(page, page.contains("your messages are not sent to your parent")); for (word in untrue) assertFalse(word, page.contains(word))
    }
    @Test fun afterASwitchOffTheTeenIsNotAskedToAllowReading() {
        activate(ScoresMethod.UPLOAD); policy(false)
        fun cards() = on("overview") { a -> UiSupport.all(UiSupport.current(a)).count { it.tag == "scores_hold_card" } }
        assertFalse(RiskLocal.captureHeld(ctx)); assertEquals(0, cards())
        assertEquals("the gate stays shut", RiskCapture.UPLOAD, RiskLocal.captureMode(ctx)); assertTrue(RiskLocal.uploadOnly(ctx))
        // A phone that an earlier version left waiting for that answer is not asked either.
        prefs.edit().putBoolean("scores_capture_held", true).commit()
        assertFalse(RiskLocal.captureHeld(ctx)); assertEquals(0, cards())
        GuardEngine.checkAndSendChildHeartbeatIfDue(ctx, force = true)
        assertFalse(heartbeats().last().getString("text").contains(GuardEngine.CAPTURE_HELD_MARK))
        // The full edition did read, so there the answer still counts.
        GuardEngine.captureServicesAvailable = true
        assertTrue(RiskLocal.captureHeld(ctx)); assertEquals(1, cards())
    }
    @Test fun theStatusReportSaysThatThisEditionReadsNothing() {
        GuardEngine.checkAndSendChildHeartbeatIfDue(ctx, force = true)
        val text = heartbeats().last().getString("text")
        assertTrue(text, text.contains("手動上載版本，不讀取 Instagram")); assertFalse(text, text.contains("通知讀取")); assertFalse(text, text.contains("畫面保護"))
    }
    @Test fun stoppingStaysPossibleWithoutTheTwoReadingChoices() = on("overview") { a ->
        UiSupport.all(UiSupport.current(a)).first { it.contentDescription?.startsWith("停止分析及傳送") == true }.performClick(); idle()
        val sheet = UiSupport.all(ShadowDialog.getLatestDialog().window!!.decorView)
        assertTrue(sheet.none { it is CheckBox && it.text.startsWith("允許") })
        assertTrue(sheet.filterIsInstance<android.widget.Button>().any { it.text.contains("停止") })
    }
    @Test fun noPageSendsAFamilyToAnotherPackageAndTheSummaryNamesTheAppStatus() {
        for (language in listOf("en", "zh")) {
            Lang.choose(ctx, language)
            fun missing() = ScoresUi.copy(ScoresUi.classify(ScoresModePolicy("p1", true, 1L, ScoresMethod.UPLOAD), ScoresModeState("p1", "missing", "accepted", false, null, null, 0, 0, System.currentTimeMillis(), System.currentTimeMillis(), false, true), emptyList(), active = true)).let { "${it.title} ${it.body} ${it.next}" }
            for (text in listOf(missing(), ScoresUi.enableBlockedWhy(ScoresModeState("", "missing", "none", false, null, null, 0, 0, 1L, 1L, false, true)), ScoresChildCopy.IMPORT_ROW_DESC)) {
                assertTrue(text, text.contains(L("內附模型", "include the model"))); assertFalse(text, text.contains("安裝包") || text.contains("package", ignoreCase = true))
            }
            assertTrue(AppConsent.CHILD_SUMMARY.contains(L("App 狀態", "the app status"))); assertFalse(AppConsent.CHILD_SUMMARY.contains(L("家長只會收到", "gets only")))
        }
    }
    @Test fun theStopPageSaysWhoIsToldAndWhatIsDeleted() {
        for ((language, needles) in listOf("zh" to listOf("停止時會先嘗試通知家長", "刪除為分析儲存的對話"), "en" to listOf("tries to tell your parent that you stopped", "deletes the chats stored for analysis"))) {
            Lang.choose(ctx, language); val sheet = words("overview", L("停止分析及傳送", "Stop analysis and sending")); for (needle in needles) assertTrue(needle, sheet.contains(needle))
        }
    }
    @Test fun aStoppedPhoneSpeaksOfAnalysisNotOfCapture() {
        prefs.edit().putBoolean("collection_withdrawn", true).commit(); assertFalse(GuardEngine.collectionAllowed(ctx))
        for ((language, capture, analysis) in listOf(Triple("zh", "擷取", "分析"), Triple("en", "capture", "analys"))) {
            Lang.choose(ctx, language); GuardEngine.refreshMonitoringDisclosure(ctx)
            val notice = shadowOf(nm).getNotification(7001).extras.let { "${it.getCharSequence(Notification.EXTRA_TITLE)} ${it.getCharSequence(Notification.EXTRA_TEXT)}" }
            assertFalse(notice, notice.contains(capture, ignoreCase = true)); assertTrue(notice, notice.contains(analysis, ignoreCase = true))
            on("overview") { a ->
                val status = MainActivity::class.java.getDeclaredMethod("childCaptureStatus").apply { isAccessible = true }.invoke(a) as String
                assertFalse(status, status.contains(capture, ignoreCase = true)); assertTrue(status, status.contains(analysis, ignoreCase = true))
            }
        }
    }
    @Test fun theParentsPagesNeitherPromiseReadingNorAnEffectOfTheTrustedList() {
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setTrustedHandles(ctx, listOf("invented_friend"))
        for (language in listOf("en", "zh")) {
            Lang.choose(ctx, language)
            val family = words("family"); val off = words("scores")
            GuardEngine.recordParentAlert(ctx, org.json.JSONObject().put("type", "alert").put("reason", "tamper_attempt").put("event_id", "ev-1").put("text", "invented").put("ts_ms", System.currentTimeMillis()), "ev-1")
            for (page in listOf("overview", "alerts")) { val seen = words(page); for (word in untrue) assertFalse("$page: $word in\n$seen", seen.contains(word, ignoreCase = true)) }
            for (word in untrue) { assertFalse("$word in\n$family", family.contains(word, ignoreCase = true)); assertFalse("$word in\n$off", off.contains(word, ignoreCase = true)) }
            assertTrue(family, family.contains(L("這份名單不會改變風險分數。", "This list does not change risk scores.")))
            for (method in listOf(ScoresMethod.UPLOAD, ScoresMethod.CAPTURE)) ScoresUi.parentOffBody(method).let {   // the child's phone may have the full edition
                assertTrue(it, it.contains(L("如子女手機使用會讀取 Instagram 的完整版", "If your child's phone has the full edition"))); assertTrue(it, it.contains(L("直到子女在自己的手機上允許", "until your child allows it on their own phone")))
            }
            assertEquals("no message text reaches this edition", ScoresUi.NO_MESSAGES, ScoresUi.messagesNote(ScoresPage.WAITING))
            for (method in listOf(ScoresMethod.UPLOAD, ScoresMethod.CAPTURE)) assertTrue(ScoresUi.parentOffBody(method).contains(L("不含訊息文字的提醒可能傳到你的手機", "alerts without message text may then reach your phone")))
            assertFalse(family, family.contains(L("關鍵字提醒", "Keyword alerts")))
            prefs.edit().putString("child_edition", "full").commit(); words("family").let { assertTrue(it, it.contains(L("關鍵字提醒對名單內的好友同樣有效", "Keyword alerts also work for friends on the list"))) }; prefs.edit().remove("child_edition").commit()
            assertTrue(ScoresUi.PLAY_EDITION.contains(L("如子女手機使用完整版", "If your teen's phone has the full edition")))
            for (word in untrue + "again" + "再次允許") assertFalse(word, ScoresUi.PARENT_CAPTURE_HELD.contains(word))
        }
        // In the full edition the list does change alerts, so the note would be wrong there.
        GuardEngine.captureServicesAvailable = true
        assertFalse(words("family").contains("這份名單不會改變風險分數。"))
        Lang.choose(ctx, "en"); assertTrue(words("family").contains("Keyword alerts also work")); prefs.edit().putString("child_edition", "play").commit(); assertFalse("the child's phone sends none", words("family").contains("Keyword alerts also work"))
    }
}
