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
