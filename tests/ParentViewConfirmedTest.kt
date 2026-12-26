package app.family.igguard

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/** Child phone paired by QR code: "What my parent sees" keeps showing what the parent's phone last confirmed while newer results wait. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ParentViewConfirmedTest : UploadTestBase() {
    private lateinit var parent: FamilySecurity.SigningIdentity
    private var clock = System.currentTimeMillis() - 600_000L

    @Before fun pair() {
        GuardEngine.setRole(ctx, "unconfigured"); parent = FamilySecurity.newSigningIdentity(); QrPairing.pairChild(ctx, parent)
        val policy = UUID.randomUUID().toString()
        prefs.edit().putString("capture_policy_id", policy).putString("capture_local_ack_id", policy).commit()
        activate(PlayEditionSkips.method)
    }
    private fun chat(name: String, text: String) { val t = clock++; RiskSeed.store(ctx, listOf(CapturedText(name, text, "incoming", name, "", "notification", t, "$name:$t", false, "direct"))) }
    private fun analyse() { Thread.sleep(5); RiskBatch.run(ctx, { FakeScorer(logits = { if (it.contains("HIGHCHAT")) FakeScorer.HIGH else FakeScorer.LOW }) }, { false }) }
    /** The scores report that waits now: its event id and its rows as the parent would read them. */
    private fun waiting(): Pair<String, Map<String, Double?>> {
        val report = outbox().filter { it.has("child_signed") }.map { JSONObject(it.getString("child_signed")) }.filter { it.optString("type") == "scores_mode_report" }.maxByOrNull { it.getLong("sent_at_ms") }!!
        val rows = report.getJSONArray("conversations")
        return "control:" + report.getString("command_id") to (0 until rows.length()).map { rows.getJSONObject(it) }.associate { it.getString("account_label") to if (it.isNull("score")) null else it.getDouble("score") }
    }
    private fun command(inner: JSONObject) {
        val signed = FamilySecurity.signCommand(inner.put("scope", scope).put("command_id", UUID.randomUUID().toString()).put("ts_ms", System.currentTimeMillis()), parent.privateKey)
        assertEquals(RelayConsumption.CONSUMED, GuardEngine.processIncomingRelayLine(ctx, JSONObject().put("event", "message").put("id", UUID.randomUUID().toString()).put("message", GuardEngine.encryptPayload(token, signed.toString())).toString(), "child", null))
    }
    private fun confirm(event: String = waiting().first) = command(JSONObject().put("type", "alert_receipt").put("event_id", event).put("outcome", "stored"))
    private class Page(val rows: Map<String, Int>, val labels: Set<String>, val waits: Boolean, val empty: Boolean, val text: List<String>)
    private fun page(): Page {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            UiSupport.nav(c.get(), "parent_view"); val all = UiSupport.all(UiSupport.current(c.get()))
            val shown = RiskReporter.reported(ctx)
            assertEquals("the page lists exactly these rows", shown.size, all.count { it.tag == "score_row" })
            return Page(shown.associate { it.accountLabel to Math.round(it.score!!).toInt() }, all.filter { it.tag == "score_tag" }.map { (it as android.widget.TextView).text.toString() }.toSet(),
                all.any { it.tag == "parent_view_waiting" }, all.any { it.tag == "parent_view_empty" }, UiSupport.everything(UiSupport.current(c.get())))
        } finally { c.pause().stop().destroy() }
    }

    @Test fun confirmedScoresStayOnThePageWhileNewerReportsWaitForTheParentPhone() {
        chat("alpha", "invented low"); chat("beta", "invented low"); analyse()
        page().let { assertEquals(emptyMap<String, Int>(), it.rows); assertTrue(it.empty) }
        confirm()
        page().let { assertEquals(mapOf("alpha" to 0, "beta" to 0), it.rows); assertFalse(it.waits); assertFalse(it.empty) }

        // The parent phone is away. One chat gets a new score, and later another report takes the place of the waiting one.
        chat("alpha", "invented HIGHCHAT"); analyse()
        page().let { assertEquals("as confirmed", mapOf("alpha" to 0, "beta" to 0), it.rows); assertTrue(it.waits) }
        val replaced = waiting().first
        assertTrue(RiskReporter.send(ctx)); assertNotEquals(replaced, waiting().first)
        assertTrue(RiskReporter.send(ctx))
        page().let { assertEquals("as confirmed", mapOf("alpha" to 0, "beta" to 0), it.rows); assertTrue(it.waits); assertFalse(it.empty) }
        assertEquals("every row still goes out again", mapOf("alpha" to 100.0, "beta" to 0.0), waiting().second.mapValues { Math.round(it.value!!).toDouble() })

        confirm()
        page().let { assertEquals(mapOf("alpha" to 100, "beta" to 0), it.rows); assertFalse(it.waits) }
    }
    @Test fun aReportThatOnlyRepeatsConfirmedScoresIsNotCalledNewer() {
        chat("alpha", "invented low"); chat("beta", "invented low"); analyse(); confirm()
        // The parent phone is away and nothing new was analysed: the first report carries no rows, the next one carries all again.
        assertTrue(RiskReporter.send(ctx)); assertEquals(emptyMap<String, Double?>(), waiting().second); Thread.sleep(5)
        assertTrue(RiskReporter.send(ctx)); assertEquals(setOf("alpha", "beta"), waiting().second.keys)
        page().let { assertEquals(mapOf("alpha" to 0, "beta" to 0), it.rows); assertFalse("nothing newer waits", it.waits) }
        chat("alpha", "invented HIGHCHAT"); analyse(); assertTrue(page().waits)
    }
    @Test fun theHeadingSaysThatTheListIsWhatTheParentPhoneConfirmed() {
        chat("alpha", "invented low"); analyse(); confirm(); chat("alpha", "invented HIGHCHAT"); analyse()
        fun has(text: String) = page().text.any { it.contains(text) }
        assertTrue(has("上次確認收到的分數")); assertFalse("a newer score was sent", has("最近傳送給家長的分數"))
        // Paired without a QR code there are no receipts: the list is what was sent.
        prefs.edit().putBoolean("child_qr_paired", false).commit(); assertTrue(has("最近傳送給家長的分數")); assertFalse(has("上次確認收到的分數"))
    }
    @Test fun aChatThatWasNeverConfirmedIsNotListedYet() {
        chat("alpha", "invented low"); analyse(); confirm(); chat("gamma", "invented HIGHCHAT"); analyse()
        page().let { assertEquals(mapOf("alpha" to 0), it.rows); assertTrue(it.waits) }
        confirm(); assertEquals(mapOf("alpha" to 0, "gamma" to 100), page().rows)
    }
    private fun policy(tags: Boolean) = command(JSONObject().put("type", "scores_mode_policy").put("policy_id", RiskLocal.policyId(ctx)).put("enabled", true).put("method", PlayEditionSkips.method).put("accepts_tags", tags))
    @Test fun riskLabelsAreShownAsTheyWereSentAndNotBeforeTheyAreConfirmed() {
        chat("alpha", "send me a pic"); analyse(); confirm(); assertEquals("the parent phone cannot read labels", emptySet<String>(), page().labels)
        policy(tags = true)
        assertEquals("not confirmed with labels yet", emptySet<String>(), page().labels); assertEquals(mapOf("alpha" to 0), page().rows)
        assertTrue("the label is newer than what was confirmed", page().waits)
        if (page().waits) { if (waiting().second.isEmpty()) assertTrue(RiskReporter.send(ctx)); confirm() }
        val first = page().labels; assertEquals(1, first.size)
        chat("alpha", "keep this between us"); analyse()
        assertEquals("the new label waits with its score", first, page().labels)
        confirm(); assertEquals(2, page().labels.size)
    }
    @Test fun thePageSaysInBothLanguagesThatNewerResultsWait() {
        chat("alpha", "invented low"); analyse(); assertTrue("also before the first confirmation", page().waits); confirm(); chat("alpha", "invented more"); analyse()
        assertTrue(page().text.any { it.contains("尚未確認") })
        try { Lang.choose(ctx, "en"); assertTrue(page().text.any { it.contains("has not confirmed") }) } finally { Lang.choose(ctx, "auto") }
    }
}
