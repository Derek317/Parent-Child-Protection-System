package app.family.igguard

import android.app.Application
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Parent phone: a scores report signed before a key update names the earlier family key, and arrives under the new one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ScoresAfterKeyUpdateTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val scope get() = GuardEngine.getChannelTopic(ctx)
    private val token get() = GuardEngine.getOrCreateFamilyToken(ctx)
    private val notified = mutableListOf<String>()

    @Before fun reset() {
        ctx.deleteDatabase("family_evidence.db"); LocalVault.preferences(ctx).edit().clear().commit()
        TestKeyStore.privateKeys.clear(); TestKeyStore.certificates.clear()
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, "KeyUpdate928!"); PairedChild.pin(ctx)
    }

    /** The real key update: the parent moves to the new key when the relay has taken the command. */
    private fun updateKey() {
        val old = token; val from = scope; val done = CountDownLatch(1)
        val next = GuardEngine.rotateKeyAndNotifyChild(ctx, false) { done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        for (frame in FamilyEvidence(ctx).use { it.due(from, Long.MAX_VALUE, "parent") }) GuardEngine.recordRelayAcceptance(ctx, from, frame)
        assertEquals(next, token); assertNotEquals(old, token)
    }
    private fun report(named: String, label: String = "invented_a", score: Double = 90.0): JSONObject {
        val now = System.currentTimeMillis()
        val state = JSONObject().put("policy_id", UUID.randomUUID().toString()).put("model", "valid").put("consent", "accepted").put("active", true).put("paused", false)
            .put("paused_at_ms", JSONObject.NULL).put("last_run_ms", now).put("scored_count", 1).put("unknown_threads", 0)
        val row = JSONObject().put("account_label", label).put("score", score).put("review_reason", JSONObject.NULL).put("scored_at_ms", now - 1000)
        return PairedChild.signed(ctx, JSONObject().put("type", "scores_mode_report").put("sent_at_ms", now).put("state", state).put("conversations", JSONArray(listOf(row)))
            .put("scope", named).put("command_id", UUID.randomUUID().toString()).put("receipt_requested", true))
    }
    private fun deliver(record: JSONObject) = assertEquals(RelayConsumption.CONSUMED, GuardEngine.processIncomingRelayLine(ctx, JSONObject().put("event", "message").put("id", UUID.randomUUID().toString())
        .put("message", GuardEngine.encryptPayload(token, record.toString())).toString(), "parent", { notified += it.getString("reason") }))
    private fun labels() = FamilyEvidence(ctx).use { it.riskScores(scope) }.map { it.accountLabel }
    private fun receipts() = FamilyEvidence(ctx).use { it.due(scope, Long.MAX_VALUE, "parent") }.mapNotNull { GuardEngine.decryptPayload(token, it.wire)?.optJSONObject("envelope") }
        .map { JSONObject(it.getString("payload")) }.filter { it.optString("type") == "alert_receipt" }.map { it.getString("event_id") to it.getString("outcome") }

    @Test fun aReportSignedBeforeAKeyUpdateIsStoredToldAndConfirmed() {
        val waiting = report(scope); updateKey()
        deliver(waiting)
        assertEquals(listOf("invented_a"), labels()); assertEquals(listOf("scores_threshold"), notified)
        assertEquals(listOf(waiting.getString("event_id") to "stored"), receipts())
        // The child phone sends it again until the receipt arrives: that changes nothing more.
        deliver(waiting); assertEquals(1, labels().size); assertEquals(1, notified.size)
    }
    @Test fun itIsStillAcceptedAfterASecondKeyUpdate() {
        val waiting = report(scope); updateKey(); updateSecondKey()
        deliver(waiting); assertEquals(listOf("invented_a"), labels())
    }
    /** The first update ends with the child's first record under the new key. */
    private fun updateSecondKey() { LocalVault.preferences(ctx).edit().remove("pending_rotation_json").commit(); updateKey() }
    @Test fun aReportStoredBeforeTheKeyUpdateIsNotStoredTwice() {
        val first = report(scope); deliver(first); assertEquals(1, notified.size)
        FamilyEvidence(ctx).use { it.deleteArchive(scope) }; assertTrue(labels().isEmpty())
        updateKey(); deliver(first)
        assertTrue("a report already taken in stays deleted", labels().isEmpty()); assertEquals(1, notified.size)
    }
    @Test fun aReportThatNamesAnyOtherFamilyIsRefused() {
        updateKey()
        deliver(report(GuardEngine.getChannelTopicForToken(UUID.randomUUID().toString()))); deliver(report("other"))
        assertTrue(labels().isEmpty()); assertTrue(notified.isEmpty()); assertTrue(receipts().isEmpty())
        deliver(report(scope, "invented_b")); assertEquals(listOf("invented_b"), labels())
    }
}
