package app.family.igguard

import android.app.Application
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

/** Scores-only family mode, parent side: strict receiver, score tables, policy sender, notification. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ScoresModeParentTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val scope get() = GuardEngine.getChannelTopic(ctx)
    private val token get() = GuardEngine.getOrCreateFamilyToken(ctx)
    private val day = 86_400_000L

    @Before fun reset() {
        ctx.deleteDatabase("family_evidence.db"); prefs.edit().clear().commit()
        GuardEngine.setFamilyToken(ctx, UUID.randomUUID().toString()); GuardEngine.setRole(ctx, "parent")
    }

    private fun row(label: String, score: Double?, at: Long, reason: String? = if (score == null) "insufficient_context" else null) =
        JSONObject().put("account_label", label).put("score", score ?: JSONObject.NULL).put("review_reason", reason ?: JSONObject.NULL).put("scored_at_ms", at)
    private fun state(model: String = "valid") = JSONObject().put("policy_id", UUID.randomUUID().toString()).put("model", model).put("consent", "accepted")
        .put("active", true).put("paused", false).put("paused_at_ms", JSONObject.NULL).put("last_run_ms", System.currentTimeMillis()).put("scored_count", 2).put("unknown_threads", 1)
    private fun report(rows: List<JSONObject> = listOf(row("alice", 42.0, System.currentTimeMillis() - 1000)), sentAt: Long = System.currentTimeMillis(), state: JSONObject = state()) =
        JSONObject().put("type", "scores_mode_report").put("sent_at_ms", sentAt).put("state", state).put("conversations", JSONArray(rows))
            .put("scope", scope).put("command_id", UUID.randomUUID().toString())
    private fun deliver(payload: JSONObject, callback: ((JSONObject) -> Unit)? = null): RelayConsumption {
        val line = JSONObject().put("event", "message").put("id", UUID.randomUUID().toString()).put("message", GuardEngine.encryptPayload(token, PairedChild.signed(ctx, payload).toString()))
        return GuardEngine.processIncomingRelayLine(ctx, line.toString(), "parent", callback)
    }
    private fun count(table: String) = FamilyEvidence(ctx).use { db -> db.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use { it.moveToFirst(); it.getInt(0) } }
    private fun scores() = FamilyEvidence(ctx).use { it.riskScores(scope) }
    private fun childState() = FamilyEvidence(ctx).use { it.scoresModeState(scope) }

    @Test fun aValidReportIsStoredAndReadable() {
        val at = System.currentTimeMillis() - 5000
        assertEquals(RelayConsumption.CONSUMED, deliver(report(listOf(row("alice", 42.5, at), row("bob", null, at + 1)))))
        val rows = scores()
        assertEquals(listOf("bob", "alice"), rows.map { it.accountLabel })
        assertEquals(42.5, rows.last().score!!, 0.0001); assertNull(rows.first().score); assertEquals("insufficient_context", rows.first().reviewReason)
        assertEquals(at, rows.last().scoredAt)
        val s = childState()!!
        assertEquals("valid", s.model); assertEquals("accepted", s.consent); assertFalse(s.paused); assertNull(s.pausedAt)
        assertTrue(s.active); assertEquals(2, s.scoredCount); assertEquals(1, s.unknownThreads); assertFalse(s.stale); assertTrue(s.receivedAt > 0)
    }
    @Test fun aReportCreatesNoEvidenceNotificationOrStatistics() {
        var notified = 0
        val before = GuardEngine.getParentStatistics(ctx).dailyTotals().sum()
        deliver(report(), { notified++ })
        assertEquals(0, count("evidence")); assertEquals(0, notified); assertTrue(GuardEngine.getParentAlerts(ctx).isEmpty())
        assertEquals(before, GuardEngine.getParentStatistics(ctx).dailyTotals().sum())
    }
    @Test fun everyInvalidVariantIsDroppedWhole() {
        val now = System.currentTimeMillis()
        val variants = mutableMapOf<String, JSONObject.() -> Unit>(
            "extra top field" to { put("text", "hello") },
            "extra state field" to { getJSONObject("state").put("note", "x") },
            "extra row field" to { getJSONArray("conversations").getJSONObject(0).put("text", "x") },
            "missing state field" to { getJSONObject("state").remove("unknown_threads") },
            "missing row field" to { getJSONArray("conversations").getJSONObject(0).remove("scored_at_ms") },
            "wrong type" to { put("type", "risk_report") },
            "wrong scope" to { put("scope", "other") },
            "bad command id" to { put("command_id", "nope") },
            "score too high" to { getJSONArray("conversations").getJSONObject(0).put("score", 100.5) },
            "score negative" to { getJSONArray("conversations").getJSONObject(0).put("score", -1) },
            "score is text" to { getJSONArray("conversations").getJSONObject(0).put("score", "42") },
            "null score without reason" to { getJSONArray("conversations").getJSONObject(0).put("score", JSONObject.NULL) },
            "score and reason" to { getJSONArray("conversations").getJSONObject(0).put("review_reason", "insufficient_context") },
            "unknown reason" to { getJSONArray("conversations").getJSONObject(0).put("score", JSONObject.NULL).put("review_reason", "because") },
            "empty label" to { getJSONArray("conversations").getJSONObject(0).put("account_label", " ") },
            "long label" to { getJSONArray("conversations").getJSONObject(0).put("account_label", "x".repeat(65)) },
            "sent before the replay horizon" to { put("sent_at_ms", now - RiskLimits.REPORT_HORIZON_MS - 60_000) },
            "active missing" to { getJSONObject("state").remove("active") },
            "active not boolean" to { getJSONObject("state").put("active", "yes") },
            "bad model" to { getJSONObject("state").put("model", "other") },
            "bad consent" to { getJSONObject("state").put("consent", "yes") },
            "paused without time" to { getJSONObject("state").put("paused", true) },
            "bad policy id" to { getJSONObject("state").put("policy_id", "1") },
            "negative count" to { getJSONObject("state").put("scored_count", -1) },
            "sent far in future" to { put("sent_at_ms", now + 3 * day) },
            "rows as object" to { put("conversations", JSONObject()) },
            "too many rows" to { put("conversations", JSONArray((0..200).map { row("c$it", 1.0, now - 1000) })) },
            "duplicate labels" to { put("conversations", JSONArray(listOf(row("a", 1.0, now - 1000), row("A", 2.0, now - 1000)))) }
        )
        for ((name, change) in variants) {
            val payload = report(); payload.change()
            deliver(payload)
            assertTrue("$name stored rows", scores().isEmpty()); assertNull("$name stored state", childState())
        }
        assertEquals("only the notice that a record's date does not fit", listOf(ChildRecords.DATE_SENDER to ChildRecords.DATE_TEXT), GuardEngine.getParentAlerts(ctx).map { it.getString("sender") to it.getString("text") })
        assertEquals(1, count("evidence"))
        // The same shape, valid, is accepted (a negative control for the table above).
        deliver(report()); assertEquals(1, scores().size)
        // Exactly 200 rows are allowed.
        deliver(report((0 until 200).map { row("c$it", 1.0, now - 1000) })); assertEquals(201, scores().size)
    }
    @Test fun aChildCannotSendRecordsAsTheParentAndTheParentIgnoresThemAsChild() {
        // The receiver is parent-only.
        GuardEngine.setRole(ctx, "child")
        val payload = report()
        val wrapped = JSONObject().put("type", "alert").put("event_id", "control:" + payload.getString("command_id")).put("relay_control", true).put("envelope", payload)
        val line = JSONObject().put("event", "message").put("id", UUID.randomUUID().toString()).put("message", GuardEngine.encryptPayload(token, wrapped.toString()))
        assertEquals(RelayConsumption.REJECTED, GuardEngine.processIncomingRelayLine(ctx, line.toString(), "child", null))
        assertEquals(0, count("risk_scores"))
    }
    @Test fun upsertKeepsTheNewestAndStateKeepsTheNewestReport() {
        val now = System.currentTimeMillis()
        deliver(report(listOf(row("alice", 10.0, now - 5000)), sentAt = now - 4000))
        deliver(report(listOf(row("Alice", 30.0, now - 3000)), sentAt = now - 2000, state = state("mismatch")))
        assertEquals(30.0, scores().single().score!!, 0.0001); assertEquals("mismatch", childState()!!.model)
        deliver(report(listOf(row("alice", 99.0, now - 11 * 60_000)), sentAt = now - 10 * 60_000, state = state("missing")))   // an older report arriving late
        assertEquals(30.0, scores().single().score!!, 0.0001)   // scores keep the newest scored_at
        assertEquals("mismatch", childState()!!.model)          // state follows the send time, not arrival order
    }
    @Test fun firstReachingFiftyNotifiesOncePerFourteenDaysWithoutNamesOrScores() {
        val now = System.currentTimeMillis()
        val seen = mutableListOf<JSONObject>()
        deliver(report(listOf(row("alice", 49.0, now - 9000))), { seen.add(it) }); assertTrue(seen.isEmpty())
        deliver(report(listOf(row("alice", 50.0, now - 8000))), { seen.add(it) }); assertEquals(1, seen.size)
        deliver(report(listOf(row("alice", 80.0, now - 7000))), { seen.add(it) }); assertEquals(1, seen.size)
        deliver(report(listOf(row("alice", 20.0, now - 6000))), { seen.add(it) })
        deliver(report(listOf(row("alice", 60.0, now - 5000))), { seen.add(it) }); assertEquals(1, seen.size)
        deliver(report(listOf(row("bob", 75.0, now - 4000))), { seen.add(it) }); assertEquals(2, seen.size)
        for (n in seen) {
            val flat = n.toString()
            assertFalse(flat.contains("alice")); assertFalse(flat.contains("bob")); assertEquals("", n.getString("text")); assertEquals("", n.getString("sender"))
            assertEquals("scores_threshold", n.getString("reason"))
        }
        assertEquals(0, count("evidence"))
        // 14 days later the same conversation may notify again.
        deliver(report(listOf(row("alice", 70.0, now + 15 * day - 1000)), sentAt = now + 15 * day), { seen.add(it) }, ); assertEquals(2, seen.count { it.getString("reason") == "scores_threshold" })
        // That report is dated too far ahead, so the parent is told about the date and nothing else.
        assertEquals(listOf(ChildRecords.DATE_SENDER to ChildRecords.DATE_TEXT), seen.filter { it.getString("reason") != "scores_threshold" }.map { it.getString("sender") to it.getString("text") })
    }
    @Test fun theParentCannotEnableWithoutAValidModelReportButCanAlwaysDisable() {
        GuardEngine.relayPublicKey(ctx)
        assertFalse(GuardEngine.sendScoresModePolicy(ctx, true)); assertNull(GuardEngine.scoresModePolicy(ctx))
        deliver(report(state = state("missing"))); assertFalse(GuardEngine.sendScoresModePolicy(ctx, true))
        deliver(report(sentAt = System.currentTimeMillis() + 1000, state = state("valid")))
        assertTrue(GuardEngine.sendScoresModePolicy(ctx, true))
        val first = GuardEngine.scoresModePolicy(ctx)!!
        assertTrue(first.enabled)
        val queued = FamilyEvidence(ctx).use { it.due(scope, Long.MAX_VALUE, "parent") }
        val commands = queued.mapNotNull { GuardEngine.decryptPayload(token, it.wire)?.optJSONObject("envelope") }.map { JSONObject(it.getString("payload")) }
        val policy = commands.single { it.optString("type") == "scores_mode_policy" }
        assertEquals(first.policyId, policy.getString("policy_id")); assertTrue(policy.getBoolean("enabled")); assertEquals(scope, policy.getString("scope"))
        assertTrue(GuardEngine.sendScoresModePolicy(ctx, false))
        assertFalse(GuardEngine.scoresModePolicy(ctx)!!.enabled); assertNotEquals(first.policyId, GuardEngine.scoresModePolicy(ctx)!!.policyId)
    }
    @Test fun theMethodIsSignedStoredAndAMethodChangeIsANewPolicy() {
        GuardEngine.relayPublicKey(ctx)
        deliver(report(state = state("valid")))
        assertTrue(GuardEngine.sendScoresModePolicy(ctx, true)); val capture = GuardEngine.scoresModePolicy(ctx)!!
        assertEquals("capture", capture.method); assertFalse("an absent method means capture", queuedPolicies().single().has("method"))
        assertTrue("this parent accepts content-free tags", queuedPolicies().single().getBoolean("accepts_tags"))
        assertTrue(GuardEngine.sendScoresModePolicy(ctx, true, "upload")); val upload = GuardEngine.scoresModePolicy(ctx)!!
        assertEquals("upload", upload.method); assertNotEquals(capture.policyId, upload.policyId)
        assertEquals("upload", queuedPolicies().single { it.getString("policy_id") == upload.policyId }.getString("method"))
        assertTrue(GuardEngine.sendScoresModePolicy(ctx, true, "upload")); assertEquals("the same method resends the same policy", upload.policyId, GuardEngine.scoresModePolicy(ctx)!!.policyId)
        assertTrue(GuardEngine.resendScoresModePolicy(ctx)); assertEquals("upload", queuedPolicies().last { it.getString("policy_id") == upload.policyId }.getString("method"))
        assertTrue(GuardEngine.sendScoresModePolicy(ctx, true, "capture")); assertNotEquals(upload.policyId, GuardEngine.scoresModePolicy(ctx)!!.policyId)
        assertEquals("capture", GuardEngine.scoresModePolicy(ctx)!!.method)
        val before = GuardEngine.scoresModePolicy(ctx)!!.policyId
        assertFalse("an unknown method is refused", GuardEngine.sendScoresModePolicy(ctx, true, "scrape")); assertEquals(before, GuardEngine.scoresModePolicy(ctx)!!.policyId)
    }
    @Test fun aReportIsStaleAfterSeventyTwoHours() {
        deliver(report())
        assertFalse(childState()!!.stale)
        FamilyEvidence(ctx).use { it.writableDatabase.execSQL("UPDATE risk_state SET received_at=?", arrayOf(System.currentTimeMillis() - 73 * 3_600_000L)) }
        assertTrue(childState()!!.stale)
    }
    @Test fun labelsAndScoresAreSealedInTheDatabase() {
        deliver(report(listOf(row("secretlabel", 61.375, System.currentTimeMillis() - 1000))))
        FamilyEvidence(ctx).use { db -> db.readableDatabase.rawQuery("SELECT label,result,label_index FROM risk_scores", null).use { c ->
            assertTrue(c.moveToFirst()); for (i in 0..2) assertFalse(c.getString(i).contains("secretlabel"))
            // Sealed text is "igv1:" plus random base64, which can contain "61" by chance. A clear result (a JSON object or a
            // number) is ruled out by the prefix and by characters base64 never has.
            val sealed = c.getString(1)
            assertTrue(sealed.startsWith("igv1:")); assertTrue(sealed.none { it in "{\".}" })
        } }
        val file = ctx.getDatabasePath("family_evidence.db").readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(file.contains("secretlabel")); assertFalse(file.contains("61.375"))
    }

    // ---------- deletion rules ----------
    @Test fun scoresExpireOnTheRetentionClockCountedFromScoredAt() {
        val now = System.currentTimeMillis()
        FamilyEvidence(ctx).use { it.setRetentionDays(scope, 7) }
        deliver(report(listOf(row("old", 10.0, now - 6 * day), row("new", 20.0, now - 1000))))
        assertEquals(2, scores().size)
        FamilyEvidence(ctx).use { db ->
            assertEquals(listOf("new"), db.riskScores(scope, now + 2 * day).map { it.accountLabel })   // readers enforce expiry on their own
            db.pruneExpired(scope, now + 2 * day)
            assertEquals(1, count("risk_scores")); assertEquals("new", db.riskScores(scope, now).single().accountLabel)
            db.pruneExpired(scope, now + 8 * day)
            assertEquals(0, count("risk_scores")); assertEquals(0, count("risk_state"))
        }
    }
    @Test fun maintenanceFindsScopesThatHoldOnlyScores() {
        val now = System.currentTimeMillis()
        FamilyEvidence(ctx).use { it.setRetentionDays(scope, 1) }
        deliver(report(listOf(row("old", 10.0, now - 2 * day))))
        FamilyEvidence(ctx).use { it.writableDatabase.execSQL("UPDATE risk_scores SET scored_at=?", arrayOf(now - 2 * day)) }
        ArchiveMaintenance.pruneAll(ctx, now); assertEquals(0, count("risk_scores"))
    }
    @Test fun deleteArchiveRotateAndOtherArchivesFollowTheArchive() {
        val now = System.currentTimeMillis()
        deliver(report(listOf(row("alice", 33.0, now - 1000))))
        FamilyEvidence(ctx).use { db ->
            db.rotate(scope, "moved") { it }
            assertTrue(db.riskScores(scope).isEmpty()); assertNull(db.scoresModeState(scope))
            assertEquals("alice", db.riskScores("moved").single().accountLabel); assertEquals(33.0, db.riskScores("moved").single().score!!, 0.0001)
            assertEquals("valid", db.scoresModeState("moved")!!.model)
            assertTrue(db.otherArchiveCount(scope) > 0)
            db.deleteOtherArchives(scope)
            assertTrue(db.riskScores("moved").isEmpty()); assertNull(db.scoresModeState("moved")); assertEquals(0, db.otherArchiveCount(scope))
        }
        deliver(report(listOf(row("alice", 33.0, now - 500))))
        FamilyEvidence(ctx).use { db -> db.deleteArchive(scope); assertTrue(db.riskScores(scope).isEmpty()); assertNull(db.scoresModeState(scope)) }
        assertEquals(0, count("risk_scores")); assertEquals(0, count("risk_state"))
    }
    @Test fun scoresAlreadyReceivedStayAfterTheChildWithdraws() {
        deliver(report(listOf(row("alice", 33.0, System.currentTimeMillis() - 1000))))
        val withdrawn = state().put("consent", "withdrawn")
        deliver(report(emptyList(), sentAt = System.currentTimeMillis() + 10, state = withdrawn))
        assertEquals(1, scores().size); assertEquals("withdrawn", childState()!!.consent)
    }
    @Test fun aReplayedReportChangesNothing() {
        val now = System.currentTimeMillis(); var notified = 0
        val first = report(listOf(row("alice", 80.0, now - 2000)), sentAt = now - 1000)
        deliver(first, { notified++ }); assertEquals(1, notified)
        FamilyEvidence(ctx).use { it.writableDatabase.execSQL("UPDATE risk_state SET received_at=?", arrayOf(now - 73 * 3_600_000L)) }
        assertTrue(childState()!!.stale)
        deliver(JSONObject(first.toString()), { notified++ })      // the same report again
        assertTrue("a replay must not clear staleness", childState()!!.stale); assertEquals(1, notified)
        // ...nor bring back rows the parent deleted.
        FamilyEvidence(ctx).use { it.deleteArchive(scope) }
        deliver(JSONObject(first.toString()), { notified++ })
        assertTrue(scores().isEmpty()); assertNull(childState()); assertEquals(1, notified)
        val later = System.currentTimeMillis() + 60_000
        deliver(report(listOf(row("alice", 80.0, later)), sentAt = later), { notified++ }); assertEquals(1, scores().size)
        assertEquals("a notified label does not notify again after deletion", 1, notified)
    }
    @Test fun anOldReportReplayedAfterManyNewerOnesChangesNothing() {
        val first = report(listOf(row("alice", 20.0, System.currentTimeMillis() - 5000)), sentAt = System.currentTimeMillis() - 4000); deliver(first)
        repeat(100) { deliver(report(listOf(row("alice", 20.0 + it % 5, System.currentTimeMillis() - 3000 + it)), sentAt = System.currentTimeMillis())) }
        val before = scores().single(); val received = childState()!!.receivedAt
        deliver(JSONObject(first.toString()))
        assertEquals(before, scores().single()); assertEquals(received, childState()!!.receivedAt)
        assertEquals(101, count("risk_replay"))
        // Ids are pruned after 30 days.
        FamilyEvidence(ctx).use { it.pruneExpired(scope, System.currentTimeMillis() + 31 * day) }
        assertEquals(0, count("risk_replay"))
    }
    @Test fun aChildClockAheadDoesNotBlockLaterStates() {
        val now = System.currentTimeMillis()
        deliver(report(sentAt = now + 20 * 3_600_000L, state = state("valid")))
        val paused = state("valid").put("paused", true).put("paused_at_ms", now)
        deliver(report(sentAt = now, state = paused))
        assertTrue(childState()!!.paused)
        deliver(report(sentAt = now + 1, state = state("valid").put("consent", "withdrawn")))
        assertEquals("withdrawn", childState()!!.consent)
        assertTrue(childState()!!.sentAt <= System.currentTimeMillis())   // the far-future clock is clamped for display
    }
    @Test fun aChildClockThatMovedBackKeepsRowsAndOrderingAndTheReplayHorizonHolds() {
        val now = System.currentTimeMillis()
        // B6: scored before the clock moved back, sent after: the row is kept, its time clamped to the send time.
        assertEquals(RelayConsumption.CONSUMED, deliver(report(listOf(row("alice", 42.0, now + 60_000)), sentAt = now)))
        assertEquals(now, scores().single().scoredAt); assertEquals("valid", childState()!!.model)
        // A small step back (inside the slack) still applies the state.
        deliver(report(listOf(row("bob", 10.0, now - 3 * 60_000)), sentAt = now - 2 * 60_000, state = state("mismatch")))
        assertEquals("mismatch", childState()!!.model); assertEquals(2, scores().size)
        // Further back: rows are still stored, the state is not applied, and the slack cannot be chained (stored time never drops).
        deliver(report(listOf(row("carol", 11.0, now - 7 * 60_000)), sentAt = now - 6 * 60_000, state = state("missing")))
        assertEquals("mismatch", childState()!!.model); assertEquals(3, scores().size)
        assertEquals(now, childState()!!.sentAt)
        // Replay horizon: just inside is accepted, just outside is refused whole.
        val received = childState()!!.receivedAt
        deliver(report(listOf(row("dave", 12.0, now - RiskLimits.REPORT_HORIZON_MS - 120_000)), sentAt = now - RiskLimits.REPORT_HORIZON_MS - 60_000))
        assertEquals(3, scores().size); assertEquals(received, childState()!!.receivedAt)
        deliver(report(listOf(row("dave", 12.0, now - RiskLimits.REPORT_HORIZON_MS + 60_000)), sentAt = now - RiskLimits.REPORT_HORIZON_MS + 120_000))
        assertEquals(4, scores().size)
        // A horizon-old report's id outlives the horizon: ids are kept REPLAY_KEEP_MS by arrival.
        assertTrue(RiskLimits.REPORT_HORIZON_MS + RiskLimits.REPORT_FUTURE_MS <= RiskLimits.REPLAY_KEEP_MS)
    }
    @Test fun enablingTwiceResendsTheSamePolicyIdAndDisablingThenEnablingMakesANewOne() {
        GuardEngine.relayPublicKey(ctx)
        deliver(report(state = state("valid")))
        assertTrue(GuardEngine.sendScoresModePolicy(ctx, true)); val id = GuardEngine.scoresModePolicy(ctx)!!.policyId
        assertTrue(GuardEngine.sendScoresModePolicy(ctx, true)); assertEquals(id, GuardEngine.scoresModePolicy(ctx)!!.policyId)
        assertTrue(GuardEngine.sendScoresModePolicy(ctx, false)); assertNotEquals(id, GuardEngine.scoresModePolicy(ctx)!!.policyId)
        assertTrue(GuardEngine.sendScoresModePolicy(ctx, true)); assertNotEquals(id, GuardEngine.scoresModePolicy(ctx)!!.policyId)
    }
    @Test fun schemaIsVersionEleven() {
        FamilyEvidence(ctx).use { assertEquals(17, it.readableDatabase.version) }
    }

    // ---------- second review ----------
    private fun queuedPolicies(): List<JSONObject> = FamilyEvidence(ctx).use { it.due(scope, Long.MAX_VALUE, "parent") }
        .mapNotNull { GuardEngine.decryptPayload(token, it.wire)?.optJSONObject("envelope") }.map { JSONObject(it.getString("payload")) }.filter { it.optString("type") == "scores_mode_policy" }
    @Test fun aReportThatShowsAnUnappliedPolicyTriggersOneRepostPerHourWithTheSameId() {
        GuardEngine.relayPublicKey(ctx)
        deliver(report(state = state("valid")))
        assertTrue(GuardEngine.sendScoresModePolicy(ctx, true)); val id = GuardEngine.scoresModePolicy(ctx)!!.policyId
        val sent = queuedPolicies().size
        // The child reports another (or no) policy: re-post the current one with a new signature and time.
        deliver(report(state = state("valid").put("policy_id", JSONObject.NULL).put("consent", "none")))
        val after = queuedPolicies()
        assertEquals(sent + 1, after.size)
        assertTrue(after.all { it.getString("policy_id") == id && it.getBoolean("enabled") })
        assertTrue(after.map { it.getString("command_id") }.toSet().size == after.size)
        deliver(report(state = state("valid").put("policy_id", UUID.randomUUID().toString())))
        assertEquals("rate limited to once an hour", sent + 1, queuedPolicies().size)
        // A child that holds the current policy triggers nothing.
        FamilyEvidence(ctx).use { it.writableDatabase.execSQL("DELETE FROM outbox") }
        prefs.edit().putLong("scores_policy_repost_ms", 0).commit()
        deliver(report(state = state("valid").put("policy_id", id)).put("order", 1))
        assertEquals(0, queuedPolicies().size)
        // Manual send again keeps the id.
        assertTrue(GuardEngine.resendScoresModePolicy(ctx)); assertEquals(id, GuardEngine.scoresModePolicy(ctx)!!.policyId); assertEquals(id, queuedPolicies().single().getString("policy_id"))
    }
    @Test fun aStoredScoreRaisesItsNoticeAlsoWhenThePolicyCannotBeSentAgain() {
        GuardEngine.relayPublicKey(ctx)
        deliver(report(state = state("valid"))); assertTrue(GuardEngine.sendScoresModePolicy(ctx, true))
        // The child shows another policy, so the current one is due again; the phone's storage fails at that moment.
        val raw = ctx.getSharedPreferences("ig_guard_prefs", Context.MODE_PRIVATE); val seen = mutableListOf<JSONObject>()
        val due = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == "scores_policy_repost_ms") TestKeyStore.failReads = true }
        val payload = report(listOf(row("bob", 90.0, System.currentTimeMillis() - 1000)))
        raw.registerOnSharedPreferenceChangeListener(due)
        val first = try { deliver(payload) { seen.add(it) } } finally { raw.unregisterOnSharedPreferenceChangeListener(due); TestKeyStore.failReads = false }
        assertEquals("sending it again failed", RelayConsumption.RETRY, first); assertEquals(90.0, scores().single { it.accountLabel == "bob" }.score!!, 0.0001)
        assertEquals(RelayConsumption.CONSUMED, deliver(payload) { seen.add(it) })
        assertEquals(listOf("scores_threshold"), seen.map { it.getString("reason") })
    }
    @Test fun aSwitchOffThatTheChildMissedIsRepostedAsOffWithTheSameId() {
        GuardEngine.relayPublicKey(ctx)
        deliver(report(state = state("valid")))
        assertTrue(GuardEngine.sendScoresModePolicy(ctx, true)); assertTrue(GuardEngine.sendScoresModePolicy(ctx, false))
        val off = GuardEngine.scoresModePolicy(ctx)!!; assertFalse(off.enabled)
        FamilyEvidence(ctx).use { it.writableDatabase.execSQL("DELETE FROM outbox") }
        prefs.edit().putLong("scores_policy_repost_ms", 0).commit()
        deliver(report(state = state("valid").put("policy_id", UUID.randomUUID().toString()).put("consent", "accepted")))
        val re = queuedPolicies().single(); assertEquals(off.policyId, re.getString("policy_id")); assertFalse(re.getBoolean("enabled"))
        // Once the child shows the switched-off policy and no consent nothing more is sent.
        FamilyEvidence(ctx).use { it.writableDatabase.execSQL("DELETE FROM outbox") }
        prefs.edit().putLong("scores_policy_repost_ms", 0).commit()
        deliver(report(state = state("valid").put("policy_id", off.policyId).put("consent", "none")))
        assertEquals(0, queuedPolicies().size)
    }
    @Test fun aPolicyThatCannotBeQueuedIsNotReportedAsSent() {
        GuardEngine.relayPublicKey(ctx)
        deliver(report(state = state("valid")))
        TestKeyStore.failEcSigning = true
        try {
            assertFalse(GuardEngine.sendScoresModePolicy(ctx, true)); assertNull(GuardEngine.scoresModePolicy(ctx))
        } finally { TestKeyStore.failEcSigning = false }
        assertTrue(GuardEngine.sendScoresModePolicy(ctx, true))
    }
    @Test fun aDeletedScoreIsNotResurrectedByAResendButNewerScoresAreAccepted() {
        val now = System.currentTimeMillis()
        deliver(report(listOf(row("alice", 70.0, now - 5000)), sentAt = now - 4000)); assertEquals(1, scores().size)
        FamilyEvidence(ctx).use { it.deleteArchive(scope) }
        deliver(report(listOf(row("alice", 70.0, now - 5000)), sentAt = now))   // the child's resend of the same score
        assertTrue(scores().isEmpty())
        val later = System.currentTimeMillis() + 60_000
        deliver(report(listOf(row("alice", 30.0, later)), sentAt = later)); assertEquals(30.0, scores().single().score!!, 0.001)
    }
    @Test fun retentionPrunedRowsAreTombstonedAndTombstonesExpireAfterThirtyDaysAndRotate() {
        val now = System.currentTimeMillis()
        FamilyEvidence(ctx).use { it.setRetentionDays(scope, 7) }
        deliver(report(listOf(row("alice", 60.0, now - 1000)), sentAt = now))
        FamilyEvidence(ctx).use { db ->
            db.pruneExpired(scope, now + 8 * day); assertEquals(0, count("risk_scores")); assertEquals(1, count("risk_tombstones"))
            db.rotate(scope, "moved") { it }
            // The index belongs to the old key: one time without a name takes over.
            assertEquals(0, count("risk_tombstones"))
            db.readableDatabase.rawQuery("SELECT scope,up_to FROM risk_deleted", null).use { c -> assertTrue(c.moveToFirst()); assertEquals("moved", c.getString(0)); assertEquals(now + 1 * day, c.getLong(1)) }
            db.pruneExpired("moved", now + 62 * day); assertEquals(0, count("risk_deleted"))
        }
    }
    @Test fun aRowNotifiedWithinFourteenDaysDoesNotNotifyAgainEvenAfterDeletion() {
        val now = System.currentTimeMillis(); var notified = 0
        deliver(report(listOf(row("alice", 80.0, now - 3000)), sentAt = now), { notified++ }); assertEquals(1, notified)
        FamilyEvidence(ctx).use { it.deleteArchive(scope) }
        val later = now + 60_000
        deliver(report(listOf(row("alice", 90.0, later)), sentAt = later), { notified++ }); assertEquals(1, notified)
        // After the 14-day window it may notify again.
        FamilyEvidence(ctx).use { it.writableDatabase.execSQL("UPDATE risk_scores SET first_reached_50=first_reached_50-?", arrayOf(15 * day)) }
        val again = later + 60_000
        deliver(report(listOf(row("alice", 90.0, again)), sentAt = again), { notified++ }); assertEquals(2, notified)
    }

    private fun tagged(label: String, at: Long, vararg tags: String) = row(label, 70.0, at).put("tags", JSONArray(tags.toList()))
    @Test fun aRowWithKnownTagsIsStoredWithThemAndARowWithoutTagsHasNone() {
        val at = System.currentTimeMillis() - 5000
        assertEquals(RelayConsumption.CONSUMED, deliver(report(listOf(tagged("alice", at, "secrecy", "meet_up"), row("bob", 20.0, at + 1)))))
        val rows = scores().associateBy { it.accountLabel }
        assertEquals(setOf("secrecy", "meet_up"), rows.getValue("alice").tags)
        assertEquals(emptySet<String>(), rows.getValue("bob").tags)
    }
    @Test fun aRowWithBadTagsIsDroppedWhole() {
        val at = System.currentTimeMillis() - 5000
        val variants = listOf(
            tagged("alice", at, "secrecy", "grooming"),
            tagged("alice", at, "secrecy", "secrecy"),
            tagged("alice", at, *(RiskTags.IDS + "secrecy").toTypedArray()),
            row("alice", 70.0, at).put("tags", "secrecy"),
            row("alice", 70.0, at).put("tags", JSONArray(listOf(1))),
        )
        for (variant in variants) assertNull(variant.toString(), ScoresReportCodec.parse(report(listOf(variant)), scope, System.currentTimeMillis()))
        assertNotNull(ScoresReportCodec.parse(report(listOf(tagged("alice", at, *RiskTags.IDS.toTypedArray()))), scope, System.currentTimeMillis()))
    }
    @Test fun anUpgradeFromVersion12KeepsScoreRowsAndAddsTags() {
        val at = System.currentTimeMillis() - 5000
        deliver(report(listOf(row("alice", 42.0, at))))
        FamilyEvidence(ctx).use { db ->
            val sql = db.writableDatabase
            sql.execSQL("ALTER TABLE risk_scores RENAME TO risk_scores_new")
            sql.execSQL("CREATE TABLE risk_scores(scope TEXT NOT NULL,label_index TEXT NOT NULL,label TEXT NOT NULL,result TEXT NOT NULL,scored_at INTEGER NOT NULL,first_reached_50 INTEGER,PRIMARY KEY(scope,label_index))")
            sql.execSQL("INSERT INTO risk_scores SELECT scope,label_index,label,result,scored_at,first_reached_50 FROM risk_scores_new")
            sql.execSQL("DROP TABLE risk_scores_new"); sql.version = 12
        }
        FamilyEvidence(ctx).use { assertEquals(17, it.readableDatabase.version) }
        assertEquals(listOf("alice" to 42.0), scores().map { it.accountLabel to it.score })
        deliver(report(listOf(tagged("alice", at + 1, "image_request"))))
        assertEquals(setOf("image_request"), scores().single().tags)
    }
    private fun storedTags(scope: String) = FamilyEvidence(ctx).use { db -> db.readableDatabase.rawQuery("SELECT tags FROM risk_scores WHERE scope=? ORDER BY scored_at", arrayOf(scope)).use { c ->
        buildList { while (c.moveToNext()) add(if (c.isNull(0)) null else c.getString(0)) }
    } }
    @Test fun labelsSurviveTwoKeyChanges() {
        val at = System.currentTimeMillis() - 5000
        deliver(report(listOf(tagged("alice", at, "secrecy", "meet_up"), row("bob", 20.0, at + 1))))
        FamilyEvidence(ctx).use { db ->
            db.rotate(scope, "second") { it }; db.rotate("second", "third") { it }
            val rows = db.riskScores("third").associateBy { it.accountLabel }
            assertEquals(setOf("alice", "bob"), rows.keys)
            assertEquals(70.0, rows.getValue("alice").score!!, 0.0001)
            assertEquals(setOf("secrecy", "meet_up"), rows.getValue("alice").tags); assertEquals(emptySet<String>(), rows.getValue("bob").tags)
        }
    }
    @Test fun labelsLeftSealedForAnEarlierFamilyCostOnlyTheLabelsAndTheNextKeyChangeWorks() {
        val at = System.currentTimeMillis() - 5000
        deliver(report(listOf(tagged("alice", at, "secrecy"), tagged("bob", at + 1, "meet_up"))))
        val earlier = storedTags(scope).first()!!
        FamilyEvidence(ctx).use { db ->
            db.rotate(scope, "second") { it }
            // What a key change in an older version left behind: the row moved, its labels still sealed for the family before.
            db.writableDatabase.execSQL("UPDATE risk_scores SET tags=? WHERE scored_at=?", arrayOf(earlier, at))
            fun check(where: String) {
                val rows = db.riskScores(where).associateBy { it.accountLabel }
                assertEquals(setOf("alice", "bob"), rows.keys); assertEquals(70.0, rows.getValue("alice").score!!, 0.0001)
                assertEquals(emptySet<String>(), rows.getValue("alice").tags); assertEquals(setOf("meet_up"), rows.getValue("bob").tags)
            }
            check("second"); db.rotate("second", "third") { it }; check("third")
        }
        assertNull("the unreadable labels are not carried along", storedTags("third").first())
    }
    @Test fun aDamagedNameOrScoreStillFailsVisibly() {
        for (damage in listOf("result=label", "label=result")) {
            reset()
            deliver(report(listOf(tagged("alice", System.currentTimeMillis() - 5000, "secrecy"))))
            FamilyEvidence(ctx).use { db ->
                db.writableDatabase.execSQL("UPDATE risk_scores SET $damage")
                assertThrows(damage, SecurityException::class.java) { db.riskScores(scope) }
                assertThrows(damage, SecurityException::class.java) { db.rotate(scope, "second") { it } }
            }
        }
    }

    // ---------------- the number of a report ----------------
    private val hours = 3_600_000L
    private fun numbered(order: Long, score: Double, at: Long = System.currentTimeMillis() - 1000, scored: Int = 2, label: String = "alice") =
        report(listOf(row(label, score, at)), at + 1000, state().put("scored_count", scored)).apply { if (order > 0) put("order", order) }
    private fun arrives(report: JSONObject) { assertEquals(RelayConsumption.CONSUMED, deliver(report)) }
    private fun alice() = scores().single { it.accountLabel == "alice" }.score!!

    /** The child's clock was 20 hours ahead for the first report and is right for the second; the first one arrives last. */
    @Test fun anOlderReportThatArrivesLateReplacesNoNewerScoreAndNoNewerState() {
        val ahead = System.currentTimeMillis() + 20 * hours
        arrives(numbered(2, 90.0, scored = 2)); arrives(numbered(1, 20.0, ahead, scored = 7))
        assertEquals("the newer score stays", 90.0, alice(), 0.0001); assertEquals("and the newer state", 2, childState()!!.scoredCount)
        arrives(numbered(0, 10.0, ahead, scored = 8))
        assertEquals("one without a number is older than any with one", 90.0, alice(), 0.0001); assertEquals(2, childState()!!.scoredCount)
        // What only the older report holds is still taken.
        arrives(numbered(1, 60.0, label = "bob")); assertEquals(setOf("alice", "bob"), scores().map { it.accountLabel }.toSet())
    }
    @Test fun aNewerReportCountsWhateverItsDatesSay() {
        val ahead = System.currentTimeMillis() + 20 * hours
        arrives(numbered(0, 20.0, ahead, scored = 7)); arrives(numbered(1, 90.0, System.currentTimeMillis() - 2 * hours, scored = 2))
        assertEquals("the first one with a number", 90.0, alice(), 0.0001); assertEquals(2, childState()!!.scoredCount)
        arrives(numbered(2, 30.0, System.currentTimeMillis() - 5 * hours, scored = 3))
        assertEquals("a clock set back", 30.0, alice(), 0.0001); assertEquals(3, childState()!!.scoredCount)
    }
    @Test fun aDeletedScoreIsNotBroughtBackByAnOlderReport() {
        val ahead = System.currentTimeMillis() + 20 * hours
        arrives(numbered(2, 90.0)); FamilyEvidence(ctx).use { it.deleteArchive(scope) }; assertEquals(0, scores().size)
        arrives(numbered(1, 20.0, ahead)); assertEquals("made before the deletion", 0, scores().size)
        Thread.sleep(5); arrives(numbered(3, 40.0, System.currentTimeMillis())); assertEquals(40.0, alice(), 0.0001)
    }
    @Test fun theNumbersStayWithTheScoresWhenTheFamilyKeyChanges() {
        val ahead = System.currentTimeMillis() + 20 * hours
        arrives(numbered(2, 90.0)); GuardEngine.setFamilyToken(ctx, UUID.randomUUID().toString(), preserveFamilyHistory = true)
        arrives(numbered(1, 20.0, ahead, scored = 7)); assertEquals(90.0, alice(), 0.0001); assertEquals(2, childState()!!.scoredCount)
        FamilyEvidence(ctx).use { it.deleteArchive(scope) }; GuardEngine.setFamilyToken(ctx, UUID.randomUUID().toString(), preserveFamilyHistory = true)
        arrives(numbered(1, 20.0, ahead)); assertEquals("nor after a deletion", 0, scores().size)
    }
    /** As [arrives], from the phone that is paired now. */
    private fun from(child: FamilySecurity.SigningIdentity, report: JSONObject) {
        val line = JSONObject().put("event", "message").put("id", UUID.randomUUID().toString()).put("message", GuardEngine.encryptPayload(token, PairedChild.signed(ctx, report.put("scope", scope), child).toString()))
        assertEquals(RelayConsumption.CONSUMED, GuardEngine.processIncomingRelayLine(ctx, line.toString(), "parent", null))
    }
    /** Stored while the parent's own clock shows [at]. */
    private fun storedAt(at: Long, report: JSONObject) = FamilyEvidence(ctx).use { it.storeScoresReport(scope, ScoresReportCodec.parse(report, scope, at)!!, at) }
    private fun offline(run: () -> Unit) { CloudRelay.endpoint = "http://localhost:1/"; try { run() } finally { CloudRelay.disconnect(); CloudRelay.endpoint = BuildConfig.RELAY_BASE_URL } }

    /** Another child phone counts from 1 again, whatever the parent's clock showed when the reports of the earlier one came. */
    @Test fun aReplacementPhoneIsHeardAtOnce() = offline {
        val now = System.currentTimeMillis()
        PairedChild.accept(ctx, PairedChild.key, now - hours); from(PairedChild.key, numbered(499, 30.0, now - 120_000)); storedAt(now + 2 * day, numbered(500, 20.0, now - 60_000, scored = 7))
        PairedChild.accept(ctx, PairedChild.replacement)
        from(PairedChild.replacement, numbered(1, 90.0, scored = 2)); assertEquals(90.0, alice(), 0.0001); assertEquals(2, childState()!!.scoredCount)
        from(PairedChild.replacement, numbered(3, 70.0, scored = 3)); from(PairedChild.replacement, numbered(2, 10.0, now + 20 * hours, scored = 4))
        assertEquals("its own numbers count", 70.0, alice(), 0.0001); assertEquals(3, childState()!!.scoredCount)
    }
    @Test fun aParentClockThatWentBackAfterThePairingLetsNoOlderReportWin() = offline {
        val now = System.currentTimeMillis(); PairedChild.accept(ctx, PairedChild.key, now + 5 * hours)
        from(PairedChild.key, numbered(10, 90.0, now)); from(PairedChild.key, numbered(7, 20.0, now + 3 * hours)); assertEquals(90.0, alice(), 0.0001)
    }
    @Test fun thePhoneThatAnUndonePairingBringsBackGoesOnCounting() = offline {
        val now = System.currentTimeMillis(); PairedChild.accept(ctx, PairedChild.key); from(PairedChild.key, numbered(500, 50.0, scored = 5))
        PairedChild.accept(ctx, PairedChild.replacement); assertTrue(GuardEngine.expireUnconfirmedChildPairing(ctx, force = true))
        from(PairedChild.key, numbered(499, 20.0, now + 20 * hours, scored = 4)); assertEquals(50.0, alice(), 0.0001); assertEquals(5, childState()!!.scoredCount)
        from(PairedChild.key, numbered(501, 90.0, now - 2 * hours, scored = 6)); assertEquals(90.0, alice(), 0.0001); assertEquals(6, childState()!!.scoredCount)
    }
    /** From 6.2, or from another phone: the numbers say nothing, so the dates decide as they did in 6.2. */
    @Test fun aNumberDecidesNothingAgainstAScoreOfUnknownOrigin() {
        val now = System.currentTimeMillis(); arrives(numbered(0, 50.0, now - hours))
        FamilyEvidence(ctx).use { db -> for (t in listOf("risk_scores", "risk_replay")) db.writableDatabase.execSQL("UPDATE $t SET report_from='',report_order=0") }
        arrives(numbered(1, 20.0, now - 2 * hours)); assertEquals(50.0, alice(), 0.0001)
        arrives(numbered(2, 90.0, now)); assertEquals(90.0, alice(), 0.0001)
    }
    @Test fun afterADeletionAnOlderReportSetsNoOldState() {
        arrives(numbered(2, 90.0, scored = 2)); FamilyEvidence(ctx).use { it.deleteArchive(scope) }; assertNull(childState())
        arrives(numbered(1, 20.0, scored = 7)); assertNull("made before the one that was already here", childState())
        arrives(numbered(3, 20.0, scored = 3)); assertEquals(3, childState()!!.scoredCount)
    }
    @Test fun aParentClockThatWentBackBringsNoDeletedScoreBack() {
        val now = System.currentTimeMillis(); GuardEngine.relayPublicKey(ctx); PairedChild.pin(ctx)
        storedAt(now + 5 * hours, numbered(6, 90.0, now + 4 * hours)); FamilyEvidence(ctx).use { it.deleteArchive(scope) }
        arrives(numbered(5, 80.0, now + 3 * hours)); assertEquals(0, scores().size)
        arrives(numbered(7, 90.0, now + 4 * hours)); assertEquals("nor the same score in a newer report", 0, scores().size)
    }
    /** The score was on its way, or the parent's phone was off, while the chat's old score expired. */
    @Test fun anExpiredScoreHidesNoLaterOne() {
        for (n in listOf(0L, 1L)) {
            val now = System.currentTimeMillis(); PairedChild.pin(ctx); FamilyEvidence(ctx).use { it.deleteArchive(scope); it.setRetentionDays(scope, 7); it.writableDatabase.execSQL("DELETE FROM risk_tombstones") }
            storedAt(now - 8 * day, numbered(n, 20.0, now - 8 * day)); FamilyEvidence(ctx).use { it.pruneExpired(scope, now) }; assertEquals(0, count("risk_scores"))
            // A report without the chat came in between.
            arrives(numbered(n * 3, 5.0, label = "bob")); arrives(numbered(n * 2, 85.0, now - hours)); assertEquals("number $n", 85.0, alice(), 0.0001)
            FamilyEvidence(ctx).use { it.deleteArchive(scope); it.writableDatabase.execSQL("DELETE FROM risk_replay") }
        }
    }
    @Test fun anExpiredScoreThatWasDatedAheadDoesNotComeBack() {
        val now = System.currentTimeMillis(); PairedChild.pin(ctx); FamilyEvidence(ctx).use { it.setRetentionDays(scope, 1) }
        val then = now - day - hours; storedAt(then, numbered(0, 60.0, then + 20 * hours)); FamilyEvidence(ctx).use { it.pruneExpired(scope, now) }; assertEquals(0, count("risk_scores"))
        arrives(numbered(0, 60.0, then + 20 * hours).put("sent_at_ms", now)); assertEquals(0, scores().size)
    }
    /** The parent's phone was updated first: the child's earlier version took the policy and did not see the new field. */
    @Test fun aChildWhoseReportsHaveNoNumberIsToldAgainUntilTheyHaveOne() {
        GuardEngine.relayPublicKey(ctx); deliver(report()); assertTrue(GuardEngine.sendScoresModePolicy(ctx, true)); val policy = GuardEngine.scoresModePolicy(ctx)!!
        fun sentAfter(order: Long): Int { FamilyEvidence(ctx).use { it.writableDatabase.execSQL("DELETE FROM outbox") }; arrives(numbered(order, 5.0).apply { getJSONObject("state").put("policy_id", policy.policyId) }); return queuedPolicies().count { it.getBoolean("accepts_order") } }
        assertEquals(1, sentAfter(0)); assertEquals("not with every report", 0, sentAfter(0)); assertEquals("the parent chose nothing new", policy.sentAt, GuardEngine.scoresModePolicy(ctx)!!.sentAt)
        prefs.edit().putLong("scores_policy_repost_ms", System.currentTimeMillis() - 11 * hours).commit(); assertEquals(0, sentAfter(0))
        prefs.edit().putLong("scores_policy_repost_ms", System.currentTimeMillis() - 13 * hours).commit(); assertEquals(1, sentAfter(0))
        prefs.edit().putLong("scores_policy_repost_ms", 0).commit(); assertEquals("its reports have numbers", 0, sentAfter(1))
    }
    @Test fun aNumberThatIsNoneIsRefusedWithTheWholeReport() {
        for (bad in listOf<Any>(0, -1, "1", 1.5, JSONObject.NULL, true)) { deliver(numbered(0, 90.0).put("order", bad)); assertEquals("$bad", 0, scores().size) }
    }
}
