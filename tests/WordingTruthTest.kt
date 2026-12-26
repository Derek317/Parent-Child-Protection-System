package app.family.igguard

import android.app.KeyguardManager
import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Sentences that promise something say what the app really does, in both languages. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WordingTruthTest : UploadTestBase() {
    @Before fun allow() {
        GuardEngine.captureServicesAvailable = true; ParentUiAuthFixture.autoApprove = true; shadowOf(ctx).grantPermissions("android.permission.POST_NOTIFICATIONS")
        shadowOf(ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).setIsDeviceSecure(true)
    }
    @After fun restore() { GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES; Lang.choose(ctx, "auto") }
    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
    private fun <T> on(page: String, block: (MainActivity) -> T): T {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try { UiSupport.nav(c.get(), page); idle(); for (tag in listOf("scores_loading", "evidence_loading")) UiSupport.views(c.get(), tag); return block(c.get()) } finally { c.pause().stop().destroy() }
    }
    private fun shown(page: String) = on(page) { UiSupport.everything(UiSupport.current(it)).joinToString("\n") }
    private fun parent() { ShotSupport.parentReset(); Lang.choose(ctx, "auto") }
    private fun inBoth(block: (Boolean) -> Unit) { for (english in listOf(false, true)) { Lang.choose(ctx, if (english) "en" else "zh"); block(english) } }

    // ---------------- parent ----------------
    @Test fun theParentPageDeniesMessagesOnlyOnceTheChildHasAgreed() {
        parent()
        fun note() = on("scores") { a -> UiSupport.all(UiSupport.current(a)).filter { it.tag == "scores_messages_note" }.map { (it as TextView).text.toString() } }
        fun denies() = shown("scores").contains(ScoresUi.NO_MESSAGES)
        inBoth { assertEquals(emptyList<String>(), note()); assertFalse("off", denies()) }
        ShotSupport.report(consent = "none"); assertTrue(GuardEngine.sendScoresModePolicy(ctx, true)); ShotSupport.report(consent = "none")
        inBoth { assertEquals(listOf(ScoresUi.UNTIL_CHILD_AGREES), note()); assertFalse("waiting", denies()) }
        Lang.choose(ctx, "en"); assertTrue(note().single().contains("if messages reached you before, they still do")); Lang.choose(ctx, "auto")
        ShotSupport.report(rows = ShotSupport.rows())
        inBoth { assertEquals("agreed", listOf(ScoresUi.NO_MESSAGES), note()) }
    }
    @Test fun theParentSendsTheScopeAndTheChildDecides() {
        parent()
        inBoth { english -> on("alerts") { a ->
            UiSupport.all(UiSupport.current(a)).filterIsInstance<Button>().first { it.text.startsWith(if (english) "Two-way capture not confirmed" else "雙向擷取尚未確認") }.performClick(); idle()
            val sheet = UiSupport.texts(ShadowDialog.getLatestDialog().window!!.decorView).joinToString("\n")
            assertTrue(sheet, sheet.contains(if (english) "Your child then reads the scope on their own phone" else "由子女在自己的手機") && sheet.contains(if (english) "decides whether to confirm it" else "自行決定是否確認"))
            assertFalse(sheet, sheet.contains("then reads and confirms the scope on the child phone"))
        } }
    }
    @Test fun aSavedTrustedListIsNotCalledSynced() {
        parent()
        on("family") { a ->
            val box = UiSupport.all(UiSupport.current(a)).filterIsInstance<EditText>().first { it.hint?.contains("逗號") == true }; box.setText("invented_friend")
            UiSupport.all(UiSupport.current(a)).filterIsInstance<Button>().first { it.text.contains("儲存") }.performClick(); idle()
            assertEquals("已儲存；子女手機下次連線時會更新。", ShadowToast.getTextOfLatestToast()); assertEquals(setOf("invented_friend"), GuardEngine.getTrustedHandles(ctx).toSet())
        }
    }
    @Test fun theParentIsToldWhatTheLabelsCover() {
        for (play in listOf(false, true)) {
            GuardEngine.captureServicesAvailable = !play; parent()
            inBoth { english ->
                for ((page, tag) in listOf("scores" to "scores_coverage", "alerts" to "alerts_coverage")) {
                    val text = on(page) { a -> (UiSupport.all(UiSupport.current(a)).single { it.tag == tag } as TextView).text.toString() }
                    for (word in if (english) listOf("English", "Cantonese", "Other languages", "photos", "videos", "voice notes") else listOf("英文", "廣東話", "其他語言", "相片", "影片", "語音")) assertTrue("$page $word", text.contains(word))
                    assertEquals("the Play edition has no keyword alerts", !play, text.contains(if (english) "Keyword alerts" else "關鍵字提醒"))
                }
            }
        }
    }
    @Test fun oneThingIsCountedInTheSingular() {
        parent(); ShotSupport.enable(); Lang.choose(ctx, "en"); val now = System.currentTimeMillis()
        ShotSupport.report(rows = listOf(ScoresReportRow("test_account_a", 91.0, null, now - 1000), ScoresReportRow("test_account_b", null, "insufficient_context", now - 2000)))
        val one = shown("scores"); assertTrue(one, one.contains("1 chat has a score of 50 or above and is worth a look. 1 more chat needs review (the model could not give a score)."))
        parent(); ShotSupport.enable(); Lang.choose(ctx, "en"); ShotSupport.report(rows = ShotSupport.rows()); val two = shown("scores"); assertTrue(two, two.contains("2 chats have a score of 50 or above and are worth a look. 1 more chat needs review"))
        assertEquals("1 alert", count(1, "alert", "alerts")); assertEquals("0 alerts", count(0, "alert", "alerts"))
    }

    // ---------------- child ----------------
    @Test fun oldPairingsArePointedToTheQrCode() {
        prefs.edit().remove("parent_command_public_key").commit()
        inBoth { english ->
            val page = shown("permissions")
            assertTrue(page, page.contains(if (english) "Add a child" else "加入子女") && page.contains(if (english) "QR code" else "QR 碼"))
            assertFalse(page, page.contains("invitation", ignoreCase = true) || page.contains("邀請"))
        }
        prefs.edit().clear().commit(); Lang.choose(ctx, "en")
        assertFalse(shown("parent_setup").contains("invitation", ignoreCase = true))
    }
    @Test fun screenProtectionIsDescribedAsReadingOpenConversationsOnly() = inBoth { english ->
        val page = shown("overview")
        assertTrue(page, page.contains(if (english) "reads conversations that are open on the screen, and your account name on your own profile page, which it sends to your parent" else "在你自己的個人檔案頁上讀取你的帳戶名稱並傳給家長"))
        for (word in listOf("mute", "comment", "靜音", "留言")) assertFalse(word, page.contains(word, ignoreCase = true))
    }
    @Test fun manualUploadAsksForNoInstagramPermission() {
        installModel(); RiskLocal.receivePolicy(ctx, UUID.randomUUID().toString(), true, ScoresMethod.CAPTURE); assertTrue(RiskLocal.accept(ctx))
        assertTrue("capture needs both", shown("permissions").let { it.contains("未開啟。讀取 IG 通知") && it.contains("設定開關變灰了") })
        RiskLocal.receivePolicy(ctx, UUID.randomUUID().toString(), true, ScoresMethod.UPLOAD); assertTrue(RiskLocal.accept(ctx)); assertTrue(RiskLocal.uploadOnly(ctx))
        inBoth { english ->
            val page = shown("permissions")
            assertFalse(page, page.contains("未開啟。讀取") || page.contains("設定開關變灰了") || page.contains("Not on. Reads"))
            assertTrue(page, Regex(if (english) "Not needed in manual upload" else "手動上載不需要").findAll(page).count() >= 2)
        }
        on("permissions") { a ->   // the way to Android's own settings stays, to switch them off
            for (row in listOf("Instagram notifications", "Advanced screen protection")) assertTrue(row, UiSupport.all(UiSupport.current(a)).any { it.isClickable && it.contentDescription?.startsWith(row) == true })
        }
    }
    @Test fun whileReadingIsOnlyHeldTheTeenIsNotToldToSwitchAccessOff() {
        activate(ScoresMethod.UPLOAD); RiskLocal.receivePolicy(ctx, UUID.randomUUID().toString(), false, ScoresMethod.UPLOAD)
        assertTrue(RiskLocal.captureHeld(ctx))
        inBoth { english ->
            for (page in listOf("permissions", "overview")) shown(page).let { for (word in listOf("不需要", "你可以關閉", "Not needed in manual upload", "does not need notification access")) assertFalse("$page $word", it.contains(word)) }
            assertTrue(shown("overview").contains(if (english) "leave notification access as it is" else "請保留通知存取權限"))
        }
    }
    @Test fun aLanguageChangeAlsoChangesTheMonitoringNotice() {
        fun title() = shadowOf(ctx.getSystemService(android.app.NotificationManager::class.java)).getNotification(7001).extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString()
        Lang.choose(ctx, "zh"); GuardEngine.refreshMonitoringDisclosure(ctx); assertTrue(title(), title().contains("子女"))
        on("settings") { a -> UiSupport.all(a.window.decorView).last { it.tag == "language_en" }.performClick(); idle() }
        assertTrue(title(), title().none { it in '\u4E00'..'\u9FFF' })
    }
    @Test fun withNotificationsOffEveryPageNamesThatCause() {
        activate(ScoresMethod.UPLOAD); assertTrue(InstagramImport.allowed(ctx))
        shadowOf(ctx).denyPermissions("android.permission.POST_NOTIFICATIONS"); assertFalse("the import stays refused", InstagramImport.allowed(ctx))
        inBoth { english ->
            val cause = GuardEngine.noticeOffStatus(ctx)
            on("overview") { a ->
                val status = UiSupport.texts(UiSupport.all(UiSupport.current(a)).single { it.tag == "scores_status_block" }).joinToString("\n")
                assertTrue(status, status.contains(cause)); assertFalse(status, status.contains("雙向擷取") || status.contains("two-way", ignoreCase = true))
            }
            InstagramImport.last = ImportSummary(ImportResult.NOT_ALLOWED)
            on("overview") { a ->
                val page = UiSupport.current(a); val text = UiSupport.texts(page).single { it.contains(if (english) "then import again" else "再匯入一次") }
                assertTrue(text, text.contains(cause)); assertTrue(UiSupport.texts(page).none { it.contains("模型有效") || it.contains("model must be valid") })
                assertEquals(1, UiSupport.all(page).count { it.tag == "scores_export_result" }); assertEquals(1, UiSupport.all(page).count { it.tag == "scores_export_allow_notice" })
            }
            InstagramImport.dismiss()
            val next = ScoresUi.copy(ScoresPageModel(ScoresPage.NOT_RUNNING, emptyList(), 0, 0, null, method = ScoresMethod.UPLOAD)).let { it.body + it.next }
            assertTrue(next, next.contains(if (english) "notifications" else "通知")); assertFalse(next, next.contains("雙向擷取") || next.contains("two-way", ignoreCase = true))
        }
    }
    @Test fun aStatusWithoutNewsSaysSoInTheChosenLanguage() {
        inBoth { english ->
            val page = on("overview") { a -> GuardEngine.cpLastHttpStatus = ""; UiSupport.nav(a, "permissions"); UiSupport.everything(UiSupport.current(a)).joinToString("\n") }
            val none = if (english) "nothing yet since the app was opened" else "這次開啟 App 後未有更新"
            assertTrue(page, page.contains(L("最新傳送：", "Latest sending: ") + none))
        }
    }
    /** The hints fit a 360 dp phone in both languages. */
    @Test fun shortHintsFitTheirBoxes() = inBoth {
        fun fits(page: String, part: String) = on(page) { a ->
            val shell = MainActivity::class.java.getDeclaredField("screenShell").apply { isAccessible = true }.get(a) as View
            shell.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1500, View.MeasureSpec.EXACTLY)); shell.layout(0, 0, 360, 1500)
            val box = UiSupport.all(UiSupport.current(a)).filterIsInstance<EditText>().first { it.hint?.contains(part) == true }
            val room = box.width - box.compoundPaddingLeft - box.compoundPaddingRight; val need = box.paint.measureText(box.hint.toString())
            assertTrue("\"${box.hint}\" needs $need of $room", need <= room)
        }
        GuardEngine.setRole(ctx, "child"); fits("unlock", L("主密碼", "master password"))
        GuardEngine.setRole(ctx, "parent"); fits("family", L("逗號", "comma"))
    }
}
