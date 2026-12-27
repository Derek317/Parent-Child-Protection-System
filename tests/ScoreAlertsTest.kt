package app.family.igguard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import org.json.JSONArray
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
import java.util.UUID

/** Parent phone: each chat that newly reaches 50 is heard, reading the scores clears their notification, and a clock that was ahead hides no later score. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ScoreAlertsTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val nm get() = ctx.getSystemService(NotificationManager::class.java)
    private val scope get() = GuardEngine.getChannelTopic(ctx)
    private val token get() = GuardEngine.getOrCreateFamilyToken(ctx)
    @Before fun reset() {
        ParentUiAuthFixture.autoApprove = true
        prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db"); nm.cancelAll()
        TestKeyStore.privateKeys.clear(); TestKeyStore.certificates.clear()
        AppConsent.accept(ctx, AppConsent.acknowledgments); Lang.choose(ctx, "en")
        shadowOf(ctx).grantPermissions("android.permission.POST_NOTIFICATIONS")
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD)
        nm.createNotificationChannel(NotificationChannel("ig_guard_alerts", "x", NotificationManager.IMPORTANCE_HIGH))
    }
    @After fun done() { ParentUiAuthFixture.autoApprove = true; Lang.choose(ctx, "auto"); nm.cancelAll() }

    private fun row(label: String, score: Double, at: Long) = JSONObject().put("account_label", label).put("score", score).put("review_reason", JSONObject.NULL).put("scored_at_ms", at)
    /** A signed report as the relay hands it over, with the parent service's own notification behind it. */
    private fun deliver(sentAt: Long, vararg rows: JSONObject) { val service = Robolectric.buildService(ParentAlertService::class.java); deliver(sentAt, rows) { with(ParentAlertService) { service.get().fireNativeParentNotification(it) } } }
    private fun deliver(sentAt: Long, rows: Array<out JSONObject>, notify: (JSONObject) -> Unit) {
        val state = JSONObject().put("policy_id", UUID.randomUUID().toString()).put("model", "valid").put("consent", "accepted").put("active", true).put("paused", false)
            .put("paused_at_ms", JSONObject.NULL).put("last_run_ms", sentAt).put("scored_count", rows.size).put("unknown_threads", 0)
        val report = JSONObject().put("type", "scores_mode_report").put("sent_at_ms", sentAt).put("state", state).put("conversations", JSONArray(rows.toList())).put("scope", scope).put("command_id", UUID.randomUUID().toString())
        val line = JSONObject().put("event", "message").put("id", UUID.randomUUID().toString()).put("message", GuardEngine.encryptPayload(token, PairedChild.signed(ctx, report).toString()))
        assertEquals(RelayConsumption.CONSUMED, GuardEngine.processIncomingRelayLine(ctx, line.toString(), "parent", notify))
    }
    private fun lists() = nm.activeNotifications.filter { it.id == 100 }.mapNotNull { it.notification.extras.getString("ig_list") }.sorted()
    private fun scoreNotice(): Notification = nm.activeNotifications.single { it.tag == "$scope:scores" }.notification
    private fun heard(n: Notification) = n.flags and Notification.FLAG_ONLY_ALERT_ONCE == 0
    private fun body(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
    private fun open(page: String, block: (MainActivity) -> Unit = {}) {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try { UiSupport.nav(c.get(), page); UiSupport.views(c.get(), if (page == "scores") "scores_loading" else "evidence_loading"); block(c.get()) } finally { c.pause().stop().destroy() }
    }
    private fun keywordAlert() {
        val alert = JSONObject().put("type", "alert").put("event_id", UUID.randomUUID().toString()).put("reason", "sexual_or_grooming_content").put("sender", "invented_x").put("text", "z").put("ts_ms", System.currentTimeMillis()).put("time", "10:00")
        GuardEngine.recordParentAlert(ctx, alert, alert.getString("event_id")); with(ParentAlertService) { Robolectric.buildService(ParentAlertService::class.java).get().fireNativeParentNotification(alert) }
    }

    @Test fun aSecondChatThatReachesFiftyIsHeardWhileTheFirstNotificationIsStillThere() {
        val now = System.currentTimeMillis()
        deliver(now, row("invented_a", 60.0, now - 3000)); assertTrue(heard(scoreNotice()))
        deliver(now + 1, row("invented_b", 90.0, now - 2000))
        assertTrue("the second chat makes a sound", heard(scoreNotice())); assertTrue(body(scoreNotice()), body(scoreNotice()).contains("2 alerts"))
        // The same chat again is no new alert.
        deliver(now + 2, row("invented_b", 95.0, now - 1000)); assertTrue(body(scoreNotice()).contains("2 alerts"))
    }
    @Test fun openingTheScoresClearsTheirNotificationAndNothingElse() {
        val now = System.currentTimeMillis(); deliver(now, row("invented_a", 60.0, now - 3000)); keywordAlert()
        assertEquals(listOf("message", "scores"), lists())
        open("overview"); assertEquals(listOf("message", "scores"), lists())
        open("scores") { a -> assertTrue(UiSupport.texts(UiSupport.current(a)).any { it.contains("invented_a") }) }
        assertEquals(listOf("message"), lists())
    }
    @Test fun aLockedAppClearsNoScoreNotification() {
        val now = System.currentTimeMillis(); deliver(now, row("invented_a", 60.0, now - 3000)); ParentUiAuthFixture.autoApprove = false
        open("scores") { a -> assertTrue(UiSupport.texts(a.window.decorView).none { it.contains("invented_a") }) }
        assertEquals(listOf("scores"), lists())
    }
    @Test fun aPageThatCouldNotReadTheScoresClearsNothing() {
        val now = System.currentTimeMillis(); deliver(now, row("invented_a", 60.0, now - 3000))
        FamilyEvidence(ctx).use { it.writableDatabase.execSQL("UPDATE risk_scores SET result='damaged'") }
        open("scores"); assertEquals(listOf("scores"), lists())
    }
    @Test fun aScoreSentAfterTheChildClockWasSetRightReplacesTheOneFromTheFuture() {
        val now = System.currentTimeMillis(); val ahead = now + 5 * 3_600_000L
        deliver(ahead, row("invented_a", 20.0, ahead - 1000)); assertEquals(emptyList<String>(), lists())
        // The clock is right again; the child still dates the row by its latest-dated result.
        deliver(System.currentTimeMillis(), row("invented_a", 90.0, ahead - 1000))
        val stored = FamilyEvidence(ctx).use { it.riskScores(scope) }.single()
        assertEquals(90.0, stored.score!!, 0.0001); assertTrue(stored.scoredAt <= System.currentTimeMillis()); assertEquals(listOf("scores"), lists())
    }
    /** The alert is stored first and is not new when it comes again, so what follows must not depend on the notification. */
    @Test fun aNotificationThatAndroidRefusesDoesNotStopTheCheckInFromCounting() {
        val at = System.currentTimeMillis(); var asked = 0
        val alert = JSONObject().put("type", "alert").put("event_id", UUID.randomUUID().toString()).put("reason", "tamper_attempt").put("sender", "Convoy").put("text", "invented").put("ts_ms", at).put("time", "10:00")
        prefs.edit().putString("pending_rotation_json", JSONObject().put("old_token", UUID.randomUUID().toString()).put("new_token", token).toString()).commit()
        val line = JSONObject().put("event", "message").put("id", UUID.randomUUID().toString()).put("message", GuardEngine.encryptPayload(token, PairedChild.signed(ctx, alert).toString()))
        assertEquals(RelayConsumption.CONSUMED, GuardEngine.processIncomingRelayLine(ctx, line.toString(), "parent", { asked++; throw IllegalStateException("refused") }))
        assertEquals("the notification was tried", 1, asked); assertEquals("the alert is stored", 1, GuardEngine.getParentAlerts(ctx).size)
        assertFalse("the key update is finished", prefs.contains("pending_rotation_json"))
        assertEquals("a score report is taken at once too", 1, at.let { deliver(it, arrayOf(row("invented_a", 60.0, it - 3000))) { asked++; throw IllegalStateException("refused") }; FamilyEvidence(ctx).use { db -> db.riskScores(scope) }.size })
        assertEquals("its notification was tried", 2, asked)
        // Every other alert: stored and counted.
        val own = JSONObject().put("type", "alert").put("event_id", "own-1").put("reason", "tamper_attempt").put("sender", "x").put("text", "invented").put("ts_ms", at).put("time", "10:00")
        prefs.edit().remove("weekly_stats_json").commit()
        assertTrue(GuardEngine.recordParentAlert(ctx, own, "own-1") { throw IllegalStateException("refused") }); assertTrue("the statistics are written", prefs.contains("weekly_stats_json"))
    }
    /** What this phone stored while its own clock was three hours later than it is now. */
    private fun storedBeforeTheClockWentBack(at: Long, label: String, score: Double) = FamilyEvidence(ctx).use {
        it.storeScoresReport(scope, ParsedScoresReport(UUID.randomUUID().toString(), at, ChildScoresState(null, "valid", "accepted", false, null, at, 1, 0, true), listOf(ScoresReportRow(label, score, null, at - 1000))), at)
    }
    @Test fun aNewerScoreIsStoredAndToldAfterTheParentClockWasSetBack() {
        val then = System.currentTimeMillis() + 3 * 3_600_000L; storedBeforeTheClockWentBack(then, "invented_a", 20.0)
        val later = then + 3_600_000L; deliver(later, row("invented_a", 90.0, later - 1000))
        val stored = FamilyEvidence(ctx).use { it.riskScores(scope) }.single()
        assertEquals(90.0, stored.score!!, 0.0001); assertTrue(stored.scoredAt <= System.currentTimeMillis()); assertEquals(listOf("scores"), lists())
        // An older one is still not taken in its place.
        storedBeforeTheClockWentBack(System.currentTimeMillis() - 3_600_000L, "invented_a", 10.0)
        assertEquals(90.0, FamilyEvidence(ctx).use { it.riskScores(scope) }.single().score!!, 0.0001)
    }
    @Test fun aNewScoreIsStoredAfterADeletionAndAParentClockSetBack() {
        val then = System.currentTimeMillis() + 3 * 3_600_000L; storedBeforeTheClockWentBack(then, "invented_a", 20.0)
        FamilyEvidence(ctx).use { it.deleteArchive(scope); it.writableDatabase.execSQL("UPDATE risk_tombstones SET deleted_at=?,up_to=?", arrayOf(then, then)) }
        deliver(then - 60_000L, row("invented_a", 20.0, then - 61_000L)); assertEquals("scored before the deletion", 0, FamilyEvidence(ctx).use { it.riskScores(scope) }.size)
        val later = then + 3_600_000L; deliver(later, row("invented_a", 90.0, later - 1000))
        assertEquals(90.0, FamilyEvidence(ctx).use { it.riskScores(scope) }.single().score!!, 0.0001); assertEquals(listOf("scores"), lists())
    }
}
