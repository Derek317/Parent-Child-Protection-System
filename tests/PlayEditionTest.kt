package app.family.igguard

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.Person
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.service.notification.StatusBarNotification
import android.view.View
import android.widget.TextView
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog
import java.io.IOException
import java.net.*
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PlayEditionChildTest : UploadTestBase() {
    private lateinit var authority: FamilySecurity.SigningIdentity
    private val nm get() = ctx.getSystemService(NotificationManager::class.java)

    @Before fun playEdition() {
        authority = FamilySecurity.newSigningIdentity()
        prefs.edit().putString("parent_command_public_key", authority.publicKey).commit()
        GuardEngine.captureServicesAvailable = false
    }
    @After fun fullEdition() { GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES }

    private fun command(type: String) = JSONObject().put("type", type).put("scope", scope).put("command_id", UUID.randomUUID().toString()).put("ts_ms", System.currentTimeMillis())
    private fun scoresPolicy(enabled: Boolean, method: String?) = command("scores_mode_policy").put("policy_id", UUID.randomUUID().toString()).put("enabled", enabled)
        .apply { if (method != null) put("method", method) }
    private fun deliver(inner: JSONObject): RelayConsumption {
        val line = JSONObject().put("event", "message").put("id", UUID.randomUUID().toString())
            .put("message", GuardEngine.encryptPayload(token, FamilySecurity.signCommand(inner, authority.privateKey).toString()))
        return GuardEngine.processIncomingRelayLine(ctx, line.toString(), "child", null)
    }
    private fun postInstagramNotification() {
        val style = Notification.MessagingStyle(Person.Builder().setName("child").build()).setConversationTitle("stranger")
            .addMessage("hello there", System.currentTimeMillis(), Person.Builder().setName("stranger").build())
        val n = Notification.Builder(ctx, "test").setSmallIcon(android.R.drawable.ic_lock_idle_lock).setStyle(style).build()
        val c = Robolectric.buildService(IgNotificationListener::class.java).create()
        try { c.get().onNotificationPosted(StatusBarNotification("com.instagram.android", "com.instagram.android", 1, null, 0, 0, 0, n, android.os.UserHandle.getUserHandleForUid(0), System.currentTimeMillis())) } finally { c.destroy() }
    }
    private fun <T> onScreen(page: String, block: (ActivityController<MainActivity>) -> T): T {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try { UiSupport.nav(c.get(), page); return block(c) } finally { c.pause().stop().destroy() }
    }
    private fun texts(c: ActivityController<MainActivity>) = UiSupport.texts(UiSupport.current(c.get()))
    private fun tagged(c: ActivityController<MainActivity>, tag: String) = UiSupport.all(UiSupport.current(c.get())).filter { it.tag == tag }

    @Test fun aSignedPolicyAskingForAutomaticCaptureIsRefused() {
        assertEquals(RelayConsumption.REJECTED, deliver(scoresPolicy(true, ScoresMethod.CAPTURE)))
        assertEquals(RelayConsumption.REJECTED, deliver(scoresPolicy(true, null)))
        assertFalse(RiskLocal.policyEnabled(ctx))
        val before = GuardEngine.pendingCapturePolicy(ctx)
        assertEquals(RelayConsumption.REJECTED, deliver(command("capture_policy").put("schema_version", 2).put("mode", "full_visible_conversation").put("policy_id", UUID.randomUUID().toString())))
        assertEquals(before, GuardEngine.pendingCapturePolicy(ctx))
        assertEquals(RelayConsumption.CONSUMED, deliver(scoresPolicy(true, ScoresMethod.UPLOAD)))
        assertTrue(RiskLocal.policyEnabled(ctx)); assertEquals(ScoresMethod.UPLOAD, RiskLocal.policyMethod(ctx))
    }
    @Test fun thePermissionScreensNeverShowOrAskForNotificationOrAccessibilityAccess() {
        onScreen("permissions") { c ->
            val shown = texts(c)
            assertTrue(shown.contains("監察狀態通知"))
            for (gone in listOf("Instagram 通知", "進階畫面保護", "雙向對話記錄", "設定開關變灰了？")) assertFalse(gone, shown.contains(gone))
            for (name in listOf("openDirectNotificationToggle", "openAccessibilityToggle")) {
                MainActivity::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(c.get())
                assertNull(name, ShadowDialog.getLatestDialog())
            }
        }
        onScreen("overview") { c -> assertFalse(texts(c).contains("雙向對話記錄")) }
    }
    @Test fun everyCaptureEntryPointReturnsFalse() {
        assertFalse(GuardEngine.fullCaptureEnabled(ctx))
        val observation = CapturedText("stranger", "hello there", "incoming", "stranger", "", "notification", System.currentTimeMillis(), "k1")
        assertFalse(GuardEngine.captureObservationAllowed(ctx, observation, trusted = false, flagged = false))
        assertTrue(GuardEngine.captureMessages(ctx, listOf(observation)).isEmpty())
        postInstagramNotification()
        prefs.edit().remove("capture_local_ack_id").commit(); postInstagramNotification()
        assertTrue(outbox().none { it.optString("type") == "captured_message" || it.optString("reason") == "stranger_message" })
        assertTrue("scores still reach the parent", GuardEngine.transferAllowed(ctx))
    }
    @Test fun theChildComponentsAreNeverTouched() {
        val listener = ComponentName(ctx, IgNotificationListener::class.java)
        ctx.packageManager.setComponentEnabledSetting(listener, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        GuardEngine.syncChildComponents(ctx)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, ctx.packageManager.getComponentEnabledSetting(listener))
    }
    @Test fun aPairedFamilyWithoutScoresModeSeesTheEditionCard() {
        onScreen("overview") { c ->
            val card = tagged(c, "play_edition_card").single()
            assertTrue(UiSupport.texts(card).contains(ScoresChildCopy.PLAY_EDITION))
        }
        activate(ScoresMethod.UPLOAD)
        onScreen("overview") { c -> assertTrue(tagged(c, "play_edition_card").isEmpty()) }
    }
    @Test fun thePersistentNoticeShowsWhilePairedInEveryMode() {
        fun notice(): Notification { GuardEngine.refreshMonitoringDisclosure(ctx); return shadowOf(nm).getNotification(7001)!! }
        val idle = notice()
        assertTrue(idle.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals("Convoy · 子女監察模式", idle.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(ScoresChildCopy.PLAY_EDITION, idle.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        activate(ScoresMethod.UPLOAD)
        val upload = notice()
        assertTrue(upload.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals("Convoy · 子女監察模式", upload.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertTrue(upload.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("Manual upload"))
    }
    @Test fun theChildDisclaimerSpeaksAboutTheImportedExport() {
        for (page in listOf("overview", "permissions")) onScreen(page) { c ->
            val shown = texts(c)
            assertTrue(page, shown.contains(ScoresChildCopy.PLAY_DISCLAIMER))
            assertTrue(page, shown.none { it.contains("擷取可能不完整") })
        }
        activate(ScoresMethod.UPLOAD)
        onScreen("overview") { c -> assertTrue(texts(c).contains(ScoresChildCopy.PLAY_DISCLAIMER)) }
    }
    @Test fun noNotificationAccessIsNoTampering() {
        GuardEngine.checkAndSendChildHeartbeatIfDue(ctx, force = true)
        assertEquals("heartbeat_ok", heartbeats().single().getString("reason"))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PlayEditionParentTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val scope get() = GuardEngine.getChannelTopic(ctx)
    private var original: ProxySelector? = null

    @Before fun reset() {
        ParentUiAuthFixture.autoApprove = true
        RuntimeEnvironment.setFontScale(1f)
        ctx.deleteDatabase("family_evidence.db"); LocalVault.preferences(ctx).edit().clear().commit()
        GuardEngine.setFamilyToken(ctx, UUID.randomUUID().toString()); GuardEngine.setRole(ctx, "parent")
        LocalVault.preferences(ctx).edit().putLong("parent_last_child_hb_ms", System.currentTimeMillis()).commit()
        original = original ?: ProxySelector.getDefault()
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(u: URI) = if (u.host == "ntfy.sh") listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 9))) else original?.select(u) ?: listOf(Proxy.NO_PROXY)
            override fun connectFailed(u: URI, a: SocketAddress, e: IOException) {}
        })
        GuardEngine.captureServicesAvailable = false
    }
    @After fun cleanup() { GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES; ProxySelector.setDefault(original); original = null; ScoresEngineBridge.reset() }

    private fun validReport() {
        val sent = System.currentTimeMillis() - 1000
        val state = ChildScoresState(GuardEngine.scoresModePolicy(ctx)?.policyId, "valid", "accepted", false, null, sent - 100, 0, 0, true)
        FamilyEvidence(ctx).use { it.storeScoresReport(scope, ParsedScoresReport(UUID.randomUUID().toString(), sent, state, emptyList()), System.currentTimeMillis()) }
    }
    private fun launch(page: String): ActivityController<MainActivity> = Robolectric.buildActivity(MainActivity::class.java).setup().also {
        shadowOf(ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).setIsDeviceSecure(true); UiSupport.nav(it.get(), page)
    }
    private fun screen(c: ActivityController<MainActivity>): List<View> = UiSupport.all(c.get().window.decorView)
    private fun dialog(): List<View> = UiSupport.all(ShadowDialog.getLatestDialog().window!!.decorView)
    private fun openSwitch(c: ActivityController<MainActivity>) = screen(c).single { it.tag == "scores_mode_switch" }.performClick()
    private fun approve(a: MainActivity) = MainActivity::class.java.getDeclaredMethod("onActivityResult", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Intent::class.java)
        .apply { isAccessible = true }.invoke(a, 9031, Activity.RESULT_OK, null)

    @Test fun theMethodChooserOffersManualUploadOnly() {
        validReport()
        val c = launch("family")
        try {
            openSwitch(c)
            assertEquals(1, dialog().count { it.tag == "scores_method_upload" })
            assertTrue(dialog().none { it.tag == "scores_method_capture" || it.tag == "scores_capture_ack" })
            dialog().single { it.tag == "scores_on_confirm" }.performClick(); approve(c.get())
            assertEquals(ScoresMethod.UPLOAD, GuardEngine.scoresModePolicy(ctx)!!.method)
        } finally { c.pause().stop().destroy() }
    }
    @Test fun neitherAMethodChangeNorTheTwoWayCaptureRequestIsOffered() {
        validReport(); assertTrue(GuardEngine.sendScoresModePolicy(ctx, true, ScoresMethod.UPLOAD))
        val c = launch("family")
        try {
            assertTrue(screen(c).none { it.tag == "scores_method_change" })
            UiSupport.nav(c.get(), "alerts")
            assertTrue(UiSupport.texts(UiSupport.current(c.get())).none { it.contains("雙向擷取") })
        } finally { c.pause().stop().destroy() }
    }
    @Test fun aPairedFamilyWithoutScoresModeSeesTheEditionCardAndCanTurnItOn() {
        validReport()
        val c = launch("overview")
        try {
            val card = screen(c).single { it.tag == "play_edition_card" }
            assertTrue(UiSupport.texts(card).contains(ScoresUi.PLAY_EDITION))
            UiSupport.all(card).single { it.tag == "play_edition_turn_on" }.performClick()
            assertEquals(1, dialog().count { it.tag == "scores_on_confirm" })
        } finally { c.pause().stop().destroy() }
        assertTrue(GuardEngine.sendScoresModePolicy(ctx, true, ScoresMethod.UPLOAD))
        val on = launch("overview")
        try { assertTrue(screen(on).none { it.tag == "play_edition_card" }) } finally { on.pause().stop().destroy() }
    }
    @Test fun theCaptureWarningShowsOneLanguageInEnglishMode() {
        GuardEngine.captureServicesAvailable = true
        validReport()
        fun warning(): List<String> {
            val c = launch("family")
            try { openSwitch(c); dialog().single { it.tag == "scores_method_capture" }.performClick(); return UiSupport.texts(ShadowDialog.getLatestDialog().window!!.decorView) } finally { c.pause().stop().destroy() }
        }
        val zh = warning()
        assertTrue(zh.contains(ScoresUi.WARNING_ZH_TITLE)); assertTrue(zh.contains(ScoresUi.WARNING_EN_TITLE))
        try {
            Lang.choose(ctx, "en")
            val en = warning()
            assertTrue(en.contains(ScoresUi.WARNING_EN_TITLE)); assertTrue(en.contains(ScoresUi.WARNING_EN_BODY))
            assertFalse(en.contains(ScoresUi.WARNING_ZH_TITLE)); assertFalse(en.contains(ScoresUi.WARNING_ZH_BODY))
        } finally { Lang.choose(ctx, "auto") }
    }
    @Test fun theFullEditionStillOffersBothMethodsAndNoEditionCard() {
        GuardEngine.captureServicesAvailable = true
        validReport()
        val c = launch("family")
        try {
            openSwitch(c)
            assertEquals(1, dialog().count { it.tag == "scores_method_upload" })
            assertEquals(1, dialog().count { it.tag == "scores_method_capture" })
            UiSupport.nav(c.get(), "overview")
            assertTrue(screen(c).none { it.tag == "play_edition_card" })
        } finally { c.pause().stop().destroy() }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PlayEditionPairingTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        LocalVault.preferences(ctx).edit().clear().commit(); ctx.deleteDatabase("family_evidence.db")
        TestKeyStore.privateKeys.clear(); TestKeyStore.certificates.clear()
        GuardEngine.captureServicesAvailable = false
    }
    @After fun cleanup() { GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES }

    @Test fun completingAQrPairingQueuesTheSignedPairingVerifiedRecordWithoutNotificationAccess() {
        QrPairing.pairChild(ctx)
        assertFalse(GuardEngine.isNotificationListenerEnabledStatic(ctx))
        val token = GuardEngine.getOrCreateFamilyToken(ctx)
        val parts = FamilyEvidence(ctx).use { it.due(GuardEngine.getChannelTopic(ctx), Long.MAX_VALUE) }.groupBy { it.id.substringBeforeLast(':') }.values.map { group ->
            val decoded = group.map { GuardEngine.decryptPayload(token, it.wire)!! }
            if (decoded.size == 1 && decoded[0].optString("type") != "alert_fragment") decoded[0]
            else JSONObject(String(decoded.sortedBy { it.getInt("part") }.flatMap { android.util.Base64.decode(it.getString("data"), android.util.Base64.NO_WRAP).toList() }.toByteArray(), Charsets.UTF_8))
        }
        val signed = parts.filter { it.has("child_signed") }.map { JSONObject(it.getString("child_signed")) }
        assertEquals(1, signed.count { it.optString("reason") == "pairing_verified" })
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PlayEditionTextTest : UploadTestBase() {
    private val nm get() = ctx.getSystemService(NotificationManager::class.java)
    @Before fun playEdition() { GuardEngine.captureServicesAvailable = false }
    @After fun restore() { GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES; Lang.choose(ctx, "auto") }

    private fun shown(page: String): List<String> {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try { UiSupport.nav(c.get(), page); return UiSupport.everything(c.get().window.decorView) } finally { c.pause().stop().destroy() }
    }
    private fun full(block: () -> Unit) { GuardEngine.captureServicesAvailable = true; try { block() } finally { GuardEngine.captureServicesAvailable = false } }

    @Test fun theChildHeaderNeverMentionsNotificationsScreensOrCapture() {
        fun check(state: String) {
            val all = shown("overview")
            assertTrue(state, all.any { it.contains("手動上載 · 不讀取 Instagram") && !it.contains("擷取") })
            assertTrue(state, all.none { it.contains("通知未授權") || it.contains("畫面未授權") || it.contains("只擷取傳入警報") })
        }
        check("plain")
        activate(ScoresMethod.UPLOAD); check("upload")
        switchOff(); assertTrue(RiskLocal.captureHeld(ctx)); check("held")
        Lang.choose(ctx, "en")
        assertTrue(shown("overview").any { it.contains("Manual upload · reads nothing from Instagram") })
    }
    @Test fun theNotificationOffStatusIsTrueInThePlayEdition() {
        shadowOf(nm).setNotificationsEnabled(false)
        val all = shown("permissions")
        assertTrue(all.contains("未允許通知：監察通知無法顯示 · Notifications not allowed: the monitoring notice cannot show"))
        assertTrue(all.none { it.contains("擷取已暫停") })
        Lang.choose(ctx, "en")
        assertTrue(shown("settings").contains("Notifications not allowed: the monitoring notice cannot show"))
        full { assertEquals("Capture paused: notifications are not allowed", GuardEngine.NOTICE_OFF_STATUS) }
    }
    @Test fun theScoresOnlySheetDescribesTheImportedExportInThePlayEdition() {
        val zh = ScoresUi.PARENT_ON_POINTS.first()
        assertTrue(zh.startsWith("子女手機會在充電時，於手機上分析子女自己匯入的 Instagram 資料中的一對一對話；群組聊天不會被分析，很長的對話可能只分析到一部分。你只會收到分數、對方的帳戶名稱、風險標籤和不含文字的通知。\nYour child's phone analyses, while charging, the one-to-one chats in the Instagram export your child imports; group chats are not analysed, and a very long chat may be analysed only in part. You receive only scores, the other account's name, risk labels and notices without text."))
        assertFalse(zh.contains("從畫面讀取"))
        Lang.choose(ctx, "en")
        assertEquals("Your child's phone analyses, while charging, the one-to-one chats in the Instagram export your child imports; group chats are not analysed, and a very long chat may be analysed only in part. You receive only scores, the other account's name, risk labels and notices without text.", ScoresUi.PARENT_ON_POINTS.first())
        full { assertTrue(ScoresUi.PARENT_ON_POINTS.first().contains("cannot be told apart from group chats")) }
    }
    @Test fun theChildChangePageSaysWhatTheParentReceivesInThePlayEdition() {
        val zh = ScoresChildCopy.CHANGE_ON_BODY
        assertTrue(zh.contains("家長只會收到分數、你聊天對象的帳戶名稱、風險標籤和不含文字的通知；訊息文字留在這部手機。\nYour parent receives only scores, the names of the accounts you chat with, risk labels and notices without text. Message text stays on this phone."))
        assertFalse(zh.contains("新訊息不再傳給家長"))
        full { assertTrue(ScoresChildCopy.CHANGE_ON_BODY.contains("新訊息不再傳給家長")) }
    }
    @Test fun theScoresConsentPageNeverMentionsAccessOrForwardedMessagesInThePlayEdition() {
        for (english in listOf(false, true)) {
            Lang.choose(ctx, if (english) "en" else "zh")
            for (again in listOf(true, false)) {
                val page = ScoresChildCopy.consentPoints(again, ScoresMethod.UPLOAD).joinToString(" ") { it.first + it.second }
                for (wrong in listOf("通知存取", "無障礙", "Notification access", "Accessibility", "不再傳給家長", "no longer sent", "關鍵字提醒", "keyword alerts")) assertFalse("$english $wrong", page.contains(wrong))
                assertTrue(page.contains(if (english) "Message text stays on this phone" else "訊息文字留在這部手機"))
            }
        }
    }
    @Test fun theUploadNoteIsOnlyTheFirstSentenceInThePlayEdition() {
        assertEquals("本 App 不讀取 Instagram 的通知或畫面。\nThis app reads nothing from Instagram notifications or screens.", ScoresChildCopy.UPLOAD_ON_NOTE)
        Lang.choose(ctx, "en")
        assertEquals("This app reads nothing from Instagram notifications or screens.", ScoresChildCopy.UPLOAD_ON_NOTE)
        full { assertTrue(ScoresChildCopy.UPLOAD_ON_NOTE.contains("Android")) }
    }
    @Test fun whatMyParentSeesNamesRiskLabelsInBothEditions() {
        for (edition in listOf(false, true)) {
            GuardEngine.captureServicesAvailable = edition; Lang.choose(ctx, "auto")
            assertEquals("家長會收到這些分數、帳戶名稱和風險標籤，不會收到訊息文字。\nYour parent receives these scores, account names and risk labels, never message text.", ScoresChildCopy.PARENT_VIEW_NOTE)
            Lang.choose(ctx, "en")
            assertEquals("Your parent receives these scores, account names and risk labels, never message text.", ScoresChildCopy.PARENT_VIEW_NOTE)
        }
    }
    @Test fun theSpokenDescriptionReadsNaturallyInEnglishAndStaysTheSameInChinese() {
        val at = 1_700_000_000_000L
        val scored = RiskScoreRow("alice", 60.0, null, at); val review = RiskScoreRow("alice", null, null, at)
        val zhScored = ScoresUi.rowDescription(scored); val zhReview = ScoresUi.rowDescription(review)
        assertTrue(zhScored, zhScored.contains("，分數 60，滿分 100，對話對象 alice，日期 "))
        assertTrue(zhReview, zhReview.startsWith("需要檢視，未能給出分數：模型未能肯定，內容可能不足以判斷，或匯入的檔案分不出對話中的兩個人。對話對象 alice"))
        Lang.choose(ctx, "en")
        val s = ScoresUi.rowDescription(scored); val r = ScoresUi.rowDescription(review)
        assertTrue(s, s.contains("score 60 out of 100. Chat with alice, date 14 November 2023")); assertFalse(s, s.contains(", Chat"))
        assertTrue(r, r.startsWith("Needs review. There is no score: the model could not be sure, there may not be enough to judge, or the imported file does not tell the two people in the chat apart. Chat with alice, date "))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PlayEditionConsentTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    @Before fun reset() {
        CloudRelay.disconnect()
        ctx.getSharedPreferences("ig_guard_consent", Context.MODE_PRIVATE).edit().clear().commit()
        LocalVault.preferences(ctx).edit().clear().commit()
        ctx.deleteDatabase("family_evidence.db")
        GuardEngine.captureServicesAvailable = false
    }
    @After fun restore() { GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES; Lang.choose(ctx, "auto") }

    private fun page(): List<View> { val c = Robolectric.buildActivity(MainActivity::class.java).setup(); try { return UiSupport.all(c.get().findViewById(android.R.id.content)) } finally { c.pause().stop().destroy() } }
    private fun View.shown() = (this as TextView).text.toString()

    @Test fun theSummaryAndTheTransferBoxNeverSayAnythingIsReadFromInstagramNotificationsOrScreens() {
        val views = page()
        val summary = views.single { it.tag == "consent_child_summary" }.shown()
        assertEquals(AppConsent.CHILD_SUMMARY, summary)
        assertTrue(summary.startsWith("同意之前\n• 這個 App 裝在你的手機，是因為家長想知道有沒有人在 Instagram 向你施壓。\n• 它不會讀取 Instagram 的通知或畫面。"))
        assertTrue(summary.contains("\n\nBefore you agree\n• This app is on your phone"))
        assertTrue(summary.contains("• It does not read Instagram notifications or screens. Only the Instagram export that you download and import yourself is analysed, and only after you agree."))
        assertFalse(summary.contains("擷取範圍與停止")); assertFalse(summary.contains("can read your Instagram"))
        assertEquals("我了解並同意：在子女模式中，風險分數、對方帳戶名稱、風險標籤及不含訊息文字的通知會加密傳送至指定、已核對配對的家長／法定監護人；本機、中繼保護與保留期限如上。\nI understand and agree that risk scores, the other account's name, risk labels and notices without message text are sent encrypted to my verified paired parent or legal guardian, with the protection and retention described above.", views.single { it.tag == "consent_transfer" }.shown())
        Lang.choose(ctx, "en")
        val en = page()
        assertTrue(en.single { it.tag == "consent_child_summary" }.shown().startsWith("Before you agree\n"))
        assertEquals("I understand and agree that risk scores, the other account's name, risk labels and notices without message text are sent encrypted to my verified paired parent or legal guardian, with the protection and retention described above.", en.single { it.tag == "consent_transfer" }.shown())
    }
    @Test fun thePlayConsentPageOutsideTheBundledTermsNeverDescribesCapture() {
        for (language in listOf("zh", "en")) {
            Lang.choose(ctx, language)
            val own = page().filter { it is TextView && it.tag != "consent_document" }.joinToString(" ") { it.shown() }
            for (word in listOf("擷取", "captures", "notification access", "通知存取", "Accessibility", "無障礙")) assertFalse("$language page shows $word", own.contains(word, ignoreCase = true))
            assertTrue(own.contains(if (language == "zh") "最多保留 7 天" else "7 days"))
        }
    }
    @Test fun theFullEditionConsentPageKeepsItsCaptureParagraphs() {
        GuardEngine.captureServicesAvailable = true
        Lang.choose(ctx, "zh")
        val own = page().filter { it is TextView && it.tag != "consent_document" }.joinToString(" ") { it.shown() }
        assertTrue(own.contains("子女模式會將實際擷取的 Instagram 訊息及相關資料傳至指定、已核對配對的家長／法定監護人。"))
        assertTrue(own.contains("Android 兩項存取權限亦可另行關閉。"))
    }
    @Test fun theFullEditionKeepsItsOwnSummaryAndBox() {
        GuardEngine.captureServicesAvailable = true
        val views = page()
        assertTrue(views.single { it.tag == "consent_child_summary" }.shown().contains("它會讀取 Instagram 訊息通知"))
        assertTrue(views.single { it.tag == "consent_transfer" }.shown().contains("按已確認範圍擷取的訊息"))
    }
}
