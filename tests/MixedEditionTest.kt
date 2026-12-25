package app.family.igguard

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.UUID

/** A family whose two phones have different editions: each phone says what works, and a Google Play parent phone never gets message text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MixedEditionTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val parent = FamilySecurity.newSigningIdentity()
    @Before fun reset() {
        ParentUiAuthFixture.autoApprove = true
        prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db"); TestKeyStore.privateKeys.clear(); TestKeyStore.certificates.clear(); Lang.choose(ctx, "en")
    }
    @After fun restore() { GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES; Lang.choose(ctx, "auto") }
    private fun edition(full: Boolean) { GuardEngine.captureServicesAvailable = full }

    private fun wires(token: String) = FamilyEvidence(ctx).use { it.due(GuardEngine.getChannelTopicForToken(token), Long.MAX_VALUE) }.map { it.wire }
    private fun records(token: String) = wires(token).mapNotNull { GuardEngine.decryptPayload(token, it) }.map { if (it.has("child_signed")) JSONObject(it.getString("child_signed")) else it }
    private fun line(wire: String) = JSONObject().put("event", "message").put("id", UUID.randomUUID().toString()).put("message", wire).toString()
    private fun toParent(wire: String, seen: MutableList<JSONObject> = mutableListOf()) = GuardEngine.processIncomingRelayLine(ctx, line(wire), "parent", { seen += it })
    /** This phone becomes the parent of the child paired with [r]. */
    private fun parentOf(r: ChildPairing.Result) {
        // The key first: a delivery that still runs would otherwise make one of its own as soon as the role changes.
        prefs.edit().putString("parent_signing_private", parent.privateKey).putString("parent_signing_public", parent.publicKey).commit(); GuardEngine.setRole(ctx, "parent")
        prefs.edit().putString("parent_signing_private", parent.privateKey).putString("parent_signing_public", parent.publicKey).putString("pinned_child_key", FamilySecurity.canonicalKeyText(r.childKey)).putString("parent_master_password", QrPairing.PASSWORD).commit()
        GuardEngine.forgetParentIdentityCache()
    }
    private fun command(token: String, type: String, vararg extra: Pair<String, Any>) = JSONObject().put("type", type).put("scope", GuardEngine.getChannelTopicForToken(token)).put("command_id", UUID.randomUUID().toString()).put("ts_ms", System.currentTimeMillis()).apply { extra.forEach { put(it.first, it.second) } }
    private fun toChild(token: String, command: JSONObject) = GuardEngine.processIncomingRelayLine(ctx, line(GuardEngine.encryptPayload(token, FamilySecurity.signCommand(command, parent.privateKey).toString())), "child", null)
    private fun receipt(token: String, vararg extra: Pair<String, Any>) = command(token, "alert_receipt", "event_id" to "e-1", "outcome" to "stored", *extra)
    private fun page(p: String): List<String> {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try { UiSupport.nav(c.get(), p); UiSupport.views(c.get(), "evidence_loading"); return UiSupport.everything(UiSupport.current(c.get())) } finally { c.pause().stop().destroy() }
    }

    private fun details(row: JSONObject): List<String> {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            MainActivity::class.java.getDeclaredMethod("showAlertDetails", JSONObject::class.java, UiSupport.theme(c.get()).javaClass).apply { isAccessible = true }.invoke(c.get(), row, UiSupport.theme(c.get()))
            return UiSupport.texts(ShadowDialog.getLatestDialog().window!!.decorView)
        } finally { c.pause().stop().destroy() }
    }

    @Test fun aParentPhoneSaysWhatAPlayChildPhoneCannotDoAndOffersOnlyManualUpload() {
        edition(false); val r = QrPairing.pairChild(ctx, parent)
        assertEquals("the pairing record names the edition", "play", records(r.token).single { it.optString("reason") == "pairing_verified" }.getString("edition")); val paired = wires(r.token)
        parentOf(r); edition(true); assertTrue(GuardEngine.captureOffered(ctx)); assertTrue(page("overview").none { it.contains("Google Play edition") }); assertTrue(page("alerts").any { it.contains("Two-way capture") })
        paired.forEach { assertEquals(GuardEngine.decryptPayload(r.token, it).toString().take(300), RelayConsumption.CONSUMED, toParent(it)) }
        assertEquals("play", GuardEngine.childEdition(ctx)); assertFalse(GuardEngine.captureOffered(ctx))
        assertTrue(page("overview").contains(ScoresUi.CHILD_HAS_PLAY)); assertTrue(page("alerts").none { it.contains("Two-way capture") })
        // Automatic capture was asked for earlier: the card stays and leads to the change, where only manual upload is offered.
        val sent = System.currentTimeMillis() - 1000
        FamilyEvidence(ctx).use { it.storeScoresReport(GuardEngine.getChannelTopic(ctx), ParsedScoresReport(UUID.randomUUID().toString(), sent, ChildScoresState(null, "valid", "accepted", false, null, sent - 100, 0, 0, true), emptyList()), System.currentTimeMillis()) }
        assertTrue(GuardEngine.sendScoresModePolicy(ctx, true, ScoresMethod.CAPTURE)); assertTrue(page("overview").contains(ScoresUi.CHILD_HAS_PLAY))
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            UiSupport.nav(c.get(), "family"); UiSupport.all(UiSupport.current(c.get())).single { it.tag == "scores_method_change" }.performClick()
            val tags = UiSupport.all(ShadowDialog.getLatestDialog().window!!.decorView).map { it.tag }; assertTrue("scores_method_upload" in tags); assertFalse("scores_method_capture" in tags)
        } finally { c.pause().stop().destroy() }
        assertTrue(GuardEngine.sendScoresModePolicy(ctx, true, ScoresMethod.UPLOAD)); assertTrue(page("overview").none { it == ScoresUi.CHILD_HAS_PLAY }); assertTrue(page("family").none { it == ScoresUi.METHOD_CHANGE })
    }
    @Test fun anUnknownEditionChangesNothingAndTheAnswerEndsWithThePairing() {
        edition(true); val r = QrPairing.pairChild(ctx, parent); GuardEngine.checkAndSendChildHeartbeatIfDue(ctx, force = true)
        assertEquals("full", records(r.token).single { it.optString("sender") == GuardEngine.HEARTBEAT_SENDER }.getString("edition")); val out = wires(r.token)
        parentOf(r); assertEquals("", GuardEngine.childEdition(ctx)); assertTrue(GuardEngine.captureOffered(ctx))
        out.forEach { toParent(it) }; assertEquals("full", GuardEngine.childEdition(ctx)); assertTrue(GuardEngine.captureOffered(ctx))
        GuardEngine.setFamilyToken(ctx, UUID.randomUUID().toString()); assertEquals("", GuardEngine.childEdition(ctx))
    }
    @Test fun aPlayParentPhoneTellsTheChildPhoneAndTakesNoTextIn() {
        edition(true); val r = QrPairing.pairChild(ctx, parent)
        GuardEngine.sendAlertFromChild(ctx, "sexual_or_grooming_content", "invented_peer", "invented text 8842", bypassDedupe = true); val out = wires(r.token)
        parentOf(r); edition(false); val seen = mutableListOf<JSONObject>()
        out.forEach { assertEquals(RelayConsumption.CONSUMED, toParent(it, seen)) }
        assertEquals("the alert itself is raised", listOf("sexual_or_grooming_content"), seen.map { it.optString("reason") }); assertFalse(seen.toString().contains("8842"))
        val stored = GuardEngine.getParentAlerts(ctx); assertTrue(stored.any { it.optString("sender") == "invented_peer" }); assertFalse(stored.toString().contains("8842"))
        assertTrue(page("alerts").none { it.contains("8842") }); assertTrue(details(stored.single { it.optString("sender") == "invented_peer" }).any { it.contains("does not take message text in") }); assertTrue(page("overview").contains(ScoresUi.CHILD_HAS_GITHUB))
        fun commands() = FamilyEvidence(ctx).use { it.due(GuardEngine.getChannelTopicForToken(r.token), Long.MAX_VALUE, "parent") }.mapNotNull { GuardEngine.decryptPayload(r.token, it.wire) }.mapNotNull { it.optJSONObject("envelope")?.optString("payload")?.let(::JSONObject) }
        assertTrue(commands().isNotEmpty()); assertTrue("every command says so", commands().all { it.optBoolean("text_free") })
        edition(true); val before = commands().size; GuardEngine.syncTrustedFromParent(ctx); assertTrue(commands().drop(before).isNotEmpty()); assertTrue("a GitHub parent phone does not", commands().drop(before).none { it.has("text_free") })
    }
    @Test fun aChildPhoneThatWasToldSendsItsAlertsWithoutTextUntilTheFamilyEnds() {
        edition(true); val r = QrPairing.pairChild(ctx, parent)
        fun alert(text: String): JSONObject { assertTrue(GuardEngine.sendAlertFromChild(ctx, "stranger_message", "invented_peer", text, bypassDedupe = true)); return records(GuardEngine.getOrCreateFamilyToken(ctx)).last { it.optString("reason") == "stranger_message" } }
        assertEquals(RelayConsumption.CONSUMED, toChild(r.token, receipt(r.token))); assertEquals("words one", alert("words one").getString("text"))
        // Only a signed command counts.
        val unsigned = GuardEngine.processIncomingRelayLine(ctx, line(GuardEngine.encryptPayload(r.token, receipt(r.token, "text_free" to true).toString())), "child", null); assertEquals(RelayConsumption.REJECTED, unsigned); assertEquals("words two", alert("words two").getString("text"))
        assertEquals(RelayConsumption.CONSUMED, toChild(r.token, receipt(r.token, "text_free" to true)))
        assertEquals("", alert("words three").getString("text")); assertTrue(alert("words four").getBoolean("content_free"))
        assertEquals("later commands without the field change nothing", RelayConsumption.CONSUMED, toChild(r.token, receipt(r.token))); assertEquals("", alert("words five").getString("text"))
        QrPairing.pairChild(ctx, FamilySecurity.newSigningIdentity(), password = QrPairing.PASSWORD)
        assertEquals("another family starts anew", "words six", alert("words six").getString("text"))
    }
}
