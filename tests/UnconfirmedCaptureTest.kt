package app.family.igguard

import android.app.Notification
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.UUID

/** What the child phone cannot tell for certain (a message or another notification, one person or a group) is said to the parent. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class UnconfirmedCaptureTest : UploadTestBase() {
    @Before fun full() { ParentUiAuthFixture.autoApprove = true; GuardEngine.captureServicesAvailable = true; Lang.choose(ctx, "en") }
    @After fun done() { GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES; Lang.choose(ctx, "auto") }

    // ---- a chat read from the screen only ----
    private var at = System.currentTimeMillis() - 600_000L
    private fun screen(who: String, text: String, direction: String = "incoming") = CapturedText(who, text, direction, if (direction == "incoming") "" else "子女", "", "visible_dm")
    private fun note(who: String, text: String) = (at++).let { CapturedText(who, text, "incoming", who, "", "notification", it, "$who:$text:$it", false, "direct") }
    private fun capture(vararg m: CapturedText) = GuardEngine.captureMessages(ctx, m.toList())
    private fun agree(screenOnly: Boolean) {
        installModel(); RiskLocal.receivePolicy(ctx, UUID.randomUUID().toString(), true, ScoresMethod.CAPTURE, acceptsTags = true, acceptsScreenOnly = screenOnly); assertTrue(RiskLocal.accept(ctx))
    }
    private fun report() = outbox().filter { it.optBoolean("relay_control") }.map { it.getJSONObject("envelope") }.last { it.optString("type") == "scores_mode_report" }
    private fun flags() = report().getJSONArray("conversations").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.associate { it.getString("account_label") to it.opt("screen_only") }

    @Test fun aChatReadOnlyFromTheScreenIsReportedAsSuchUntilANotificationNamesTheOtherPerson() {
        agree(true)
        capture(screen("Invented group", "one two"), screen("Invented group", "three four"), note("invented_pal", "hello there"), screen("invented_pal", "more words"))
        RiskBatch.run(ctx, { FakeScorer() }, { false })
        assertEquals(mapOf("Invented group" to true, "invented_pal" to null), flags())
        assertEquals("the child sees what the parent sees", setOf("Invented group"), RiskReporter.reported(ctx).filter { it.screenOnly }.map { it.accountLabel }.toSet())
        // The same words, seen on screen and then in a notification, count as named.
        capture(screen("Later named", "same words")); capture(note("Later named", "same words")); RiskBatch.run(ctx, { FakeScorer() }, { false }); assertEquals(null, flags()["Later named"])
        capture(note("Invented group", "five six")); RiskBatch.run(ctx, { FakeScorer() }, { false }); assertEquals(null, flags().getValue("Invented group"))
    }
    @Test fun aParentPhoneThatDoesNotKnowTheMarkNeverReceivesIt() {
        agree(false); capture(screen("Invented group", "one two")); RiskBatch.run(ctx, { FakeScorer() }, { false })
        assertFalse(report().toString().contains("screen_only")); assertTrue(RiskReporter.reported(ctx).none { it.screenOnly })
    }
    @Test fun theParentReadsStoresAndShowsTheMark() {
        val now = System.currentTimeMillis()
        fun row(label: String, mark: Any?) = JSONObject().put("account_label", label).put("score", 70.0).put("review_reason", JSONObject.NULL).put("scored_at_ms", now - 1000).apply { mark?.let { put("screen_only", it) } }
        agree(true); val sent = outboxState()
        fun parsed(vararg rows: JSONObject): ParsedScoresReport? {
            val r = JSONObject(sent.toString()).put("sent_at_ms", now).put("conversations", JSONArray(rows.toList())).put("scope", scope).put("command_id", UUID.randomUUID().toString())
            return ScoresReportCodec.parse(r, scope, now)
        }
        assertNull("only true or false", parsed(row("a", "yes")))
        val report = parsed(row("invented_group", true), row("invented_pal", null), row("invented_other", false))!!
        assertEquals(listOf(true, false, false), report.conversations.map { it.screenOnly })
        FamilyEvidence(ctx).use { it.storeScoresReport(scope, report, now); assertEquals(setOf("invented_group"), it.riskScores(scope).filter { r -> r.screenOnly }.map { r -> r.accountLabel }.toSet()) }
        val shown = FamilyEvidence(ctx).use { it.riskScores(scope) }.associateBy { it.accountLabel }
        assertTrue(ScoresUi.rowDescription(shown.getValue("invented_group")).contains(ScoresUi.SCREEN_ONLY)); assertFalse(ScoresUi.rowDescription(shown.getValue("invented_pal")).contains(ScoresUi.SCREEN_ONLY))
        assertEquals(listOf(ScoresUi.SCREEN_ONLY), ScoresUi.parentView(listOf(shown.getValue("invented_group"))).single().tags)
    }
    /** A report as this child phone sends it, used as the shape for the parent's reader. */
    private fun outboxState(): JSONObject { assertTrue(RiskReporter.send(ctx)); val r = report(); return JSONObject().put("type", r.getString("type")).put("state", r.getJSONObject("state")) }

    // ---- a notification that is not marked as a message ----
    private fun post(l: IgNotificationListener, id: Int, n: Notification) = l.onNotificationPosted(StatusBarNotification("com.instagram.android", "com.instagram.android", id, null, 0, 0, 0, n, android.os.UserHandle.getUserHandleForUid(0), System.currentTimeMillis()))
    private fun plain(title: String, text: String) = Notification.Builder(ctx, "test").setSmallIcon(android.R.drawable.ic_lock_idle_lock).setContentTitle(title).setContentText(text).build()
    private fun message(who: String, text: String) = Notification.Builder(ctx, "test").setSmallIcon(android.R.drawable.ic_lock_idle_lock)
        .setStyle(Notification.MessagingStyle(android.app.Person.Builder().setName("child").build()).addMessage(text, System.currentTimeMillis(), android.app.Person.Builder().setName(who).build())).build()
    private fun contacts() = outbox().filter { RiskLocal.aboutAContact(it.optString("reason")) }
    @Test fun aPlainNotificationIsStillReportedAndMarkedInEveryCaptureMode() {
        val c = Robolectric.buildService(IgNotificationListener::class.java).create(); val l = c.get(); l.onListenerConnected()
        fun check(mode: String, count: Int, base: Int) {
            post(l, base, plain("invented_a$base", "started following you")); post(l, base + 1, message("invented_b$base", "hello there"))
            val rows = contacts().associate { it.getString("sender") to it.optBoolean("plain_notification") }
            assertEquals(mode, count, rows.size); assertEquals(mode, true, rows["invented_a$base"]); assertEquals(mode, false, rows["invented_b$base"])
        }
        check("two-way", 2, 10); assertTrue(contacts().filter { it.optString("type") == "captured_message" }.all(ConversationCapture::valid))
        prefs.edit().remove("capture_local_ack_id").commit(); assertFalse(GuardEngine.fullCaptureEnabled(ctx)); check("alerts only", 4, 20)
        prefs.edit().putString("capture_local_ack_id", prefs.getString("capture_policy_id", "")).commit(); activate(ScoresMethod.CAPTURE); check("scores only", 2, 30); assertEquals("without the words", emptyList<JSONObject>(), outbox().filter { it.toString().contains("following") }); c.destroy()
    }
    @Test fun theParentIsToldThatTheNotificationMayNotBeAMessage() {
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD); AppConsent.accept(ctx, AppConsent.acknowledgments)
        fun details(plain: Boolean): List<String> {
            val row = JSONObject().put("type", "alert").put("event_id", "p$plain").put("reason", "stranger_message").put("sender", "invented_a").put("text", "started following you").put("ts_ms", System.currentTimeMillis()).apply { if (plain) put("plain_notification", true) }
            GuardEngine.recordParentAlert(ctx, row, "p$plain")
            val c = Robolectric.buildActivity(MainActivity::class.java).setup()
            try {
                val stored = FamilyEvidence(ctx).use { it.find(scope, "p$plain") }!!
                MainActivity::class.java.getDeclaredMethod("showAlertDetails", JSONObject::class.java, UiSupport.theme(c.get()).javaClass).apply { isAccessible = true }.invoke(c.get(), stored, UiSupport.theme(c.get()))
                return UiSupport.texts(ShadowDialog.getLatestDialog().window!!.decorView)
            } finally { c.pause().stop().destroy() }
        }
        assertTrue(details(true).any { it.contains("did not mark this as a message") }); assertTrue(details(false).none { it.contains("did not mark this as a message") })
    }
}
