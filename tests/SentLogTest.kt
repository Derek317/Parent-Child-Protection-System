package app.family.igguard

import android.app.Application
import android.os.Looper
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SentLogTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val scope get() = GuardEngine.getChannelTopic(ctx)
    private val day = 86_400_000L
    private val marker = "SECRET-WORDS-MARKER"

    @Before fun reset() {
        prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db")
        TestKeyStore.privateKeys.clear(); TestKeyStore.certificates.clear()
    }

    private fun pairedChild() = QrPairing.pairChild(ctx, FamilySecurity.newSigningIdentity())
    private fun clearQueue() = FamilyEvidence(ctx).use { it.discardPending(scope) }
    private fun relayAcceptsEverything(role: String = "child") {
        for (frame in FamilyEvidence(ctx).use { it.due(scope, Long.MAX_VALUE, role) }) GuardEngine.recordRelayAcceptance(ctx, scope, frame)
    }
    private fun log(limit: Int = 50) = FamilyEvidence(ctx).use { it.sentLog(scope, limit) }
    private fun queueScoresReport() = assertTrue(RiskReporter.send(ctx))
    private fun count(table: String) = FamilyEvidence(ctx).use { db -> db.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use { it.moveToFirst(); it.getInt(0) } }
    private fun openSentLog(): List<String> {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        UiSupport.nav(activity.get(), "settings"); shadowOf(Looper.getMainLooper()).idle()
        val row = UiSupport.all(activity.get().window.decorView).first { it.tag == "sent_log_row" }
        (row as android.view.ViewGroup).getChildAt(0).performClick(); shadowOf(Looper.getMainLooper()).idle()
        assertTrue(UiSupport.all(ShadowDialog.getLatestDialog().window!!.decorView).any { it.tag == "sent_log" })
        return UiSupport.everything(ShadowDialog.getLatestDialog().window!!.decorView)
    }

    @Test fun anAcceptedHeartbeatScoreReportAndContentFreeAlertGiveThreeEntriesOfTheRightKinds() {
        pairedChild()
        RiskLocal.receivePolicy(ctx, UUID.randomUUID().toString(), true); assertTrue(RiskLocal.accept(ctx)); clearQueue()
        GuardEngine.sendAlertFromChild(ctx, "heartbeat_ok", "子女手機定時回報", "status", bypassDedupe = true)
        GuardEngine.sendAlertFromChild(ctx, "stranger_message", "peer", marker, bypassDedupe = true)
        queueScoresReport()
        assertEquals(emptyList<SentEntry>(), log())
        relayAcceptsEverything()
        assertEquals(listOf("alert", "heartbeat", "score_report"), log().map { it.kind }.sorted())
    }

    /** A key update moves the waiting report to the new room; it is still a report of scores and names, not a settings sync. */
    @Test fun aScoreReportThatWaitsDuringAKeyUpdateIsStillLoggedAsOne() {
        pairedChild()
        RiskLocal.receivePolicy(ctx, UUID.randomUUID().toString(), true); assertTrue(RiskLocal.accept(ctx)); clearQueue()
        queueScoresReport()
        GuardEngine.setFamilyToken(ctx, UUID.randomUUID().toString(), preserveFamilyHistory = true)
        relayAcceptsEverything()
        assertEquals(listOf("score_report"), log().map { it.kind })
    }

    @Test fun aResentFrameThatWaitsForAReceiptIsLoggedOnce() {
        pairedChild(); clearQueue()
        GuardEngine.sendAlertFromChild(ctx, "heartbeat_ok", "子女手機定時回報", "status", bypassDedupe = true)
        relayAcceptsEverything(); relayAcceptsEverything()
        assertEquals(listOf("heartbeat"), log().map { it.kind })
    }

    @Test fun aCapturedMessageWithTextIsLoggedAsAMessage() {
        pairedChild(); clearQueue()
        prefs.edit().putString("capture_policy_id", UUID.randomUUID().toString()).commit()
        assertTrue(GuardEngine.confirmFullCapture(ctx,textWording=true))
        assertEquals(1, GuardEngine.captureMessages(ctx, listOf(CapturedText("stranger", marker, "incoming", author = "stranger", sourceKey = "k1"))).size)
        relayAcceptsEverything()
        assertEquals(listOf("control", "message"), log().map { it.kind }.sorted())
    }

    @Test fun nothingIsLoggedOnAParentPhone() {
        GuardEngine.setRole(ctx, "parent"); GuardEngine.getOrCreateFamilyToken(ctx)
        FamilyEvidence(ctx).use { it.enqueueBatch(scope, listOf("control:one:0" to "wire"), role = "parent", kind = "control") }
        relayAcceptsEverything("parent")
        assertEquals(0, count("outbox"))
        assertEquals(emptyList<SentEntry>(), log())
    }

    @Test fun theLogKeepsTheNewest200EntriesPerScope() {
        val base = System.currentTimeMillis() - 1000
        FamilyEvidence(ctx).use { db ->
            for (n in 1..205) db.logSent("a", "heartbeat", base + n)
            db.logSent("b", "alert", base)
            assertEquals(200, db.sentLog("a", 1000).size)
            assertEquals(base + 205, db.sentLog("a", 1000).first().sentAt)
            assertEquals(base + 6, db.sentLog("a", 1000).last().sentAt)
            assertEquals(1, db.sentLog("b").size)
        }
    }

    @Test fun theNightlyPruneDeletesEntriesOlderThan30Days() {
        val now = System.currentTimeMillis()
        FamilyEvidence(ctx).use { db ->
            db.logSent("a", "heartbeat", now - 31 * day); db.logSent("a", "alert", now - 29 * day)
            db.pruneExpired("a", now)
            assertEquals(listOf("alert"), db.sentLog("a").map { it.kind })
        }
    }

    @Test fun theNewestEntryComesFirstAndTheDefaultLimitIs50() {
        FamilyEvidence(ctx).use { db ->
            for (n in 1..60) db.logSent("a", if (n == 60) "alert" else "heartbeat", System.currentTimeMillis() - 1000 + n)
            assertEquals(50, db.sentLog("a").size)
            assertEquals("alert", db.sentLog("a").first().kind)
        }
    }

    @Test fun anUpgradeFromVersion11KeepsEveryRowAndCreatesTheTable() {
        val now = System.currentTimeMillis()
        FamilyEvidence(ctx).use { db ->
            db.storeRiskMessage("a", "m1", "k", "friend", "incoming", "x", now, 1, 1, now)
            db.writableDatabase.execSQL("INSERT INTO seen(scope,id,stored_at) VALUES('a','old',1)")
            db.enqueue("a", "e1:0", "wire")
            val sql = db.writableDatabase; sql.execSQL("DROP TABLE sent_log"); sql.version = 11
        }
        FamilyEvidence(ctx).use { db ->
            assertEquals(16, db.readableDatabase.version)
            assertEquals(1, count("risk_store")); assertEquals(1, count("seen")); assertEquals(1, count("outbox"))
            db.logSent("a", "alert", now)
            assertEquals(listOf("alert"), db.sentLog("a").map { it.kind })
        }
    }

    @Test fun aFamilyPurgeClearsTheLog() {
        pairedChild()
        FamilyEvidence(ctx).use { val now = System.currentTimeMillis(); it.logSent(scope, "alert", now); it.logSent("other", "alert", now) }
        RiskLocal.resetFamily(ctx)
        assertEquals(emptyList<SentEntry>(), log())
        assertEquals(1, FamilyEvidence(ctx).use { it.sentLog("other").size })
        FamilyEvidence(ctx).use { it.deleteArchive("other"); assertEquals(0, it.sentLog("other").size) }
    }

    @Test fun theSentLogPageShowsOneLinePerEntryAndNoMessageText() {
        pairedChild()
        RiskLocal.receivePolicy(ctx, UUID.randomUUID().toString(), true); assertTrue(RiskLocal.accept(ctx)); clearQueue()
        GuardEngine.sendAlertFromChild(ctx, "heartbeat_ok", "子女手機定時回報", "status", bypassDedupe = true)
        GuardEngine.sendAlertFromChild(ctx, "stranger_message", "peer", marker, bypassDedupe = true)
        queueScoresReport()
        relayAcceptsEverything()
        val everything = openSentLog()
        val lines = everything.filter { Regex("^\\d\\d-\\d\\d \\d\\d:\\d\\d ").containsMatchIn(it) }
        assertEquals(lines.toString(), 3, lines.size)
        assertTrue(lines.any { it.contains("定時狀態回報") }); assertTrue(lines.any { it.contains("分數報告") }); assertTrue(lines.any { it.contains("不含文字的警示") })
        assertFalse(everything.any { it.contains(marker) })
    }

    @Test fun theSentLogPageShowsEveryKeptEntry() {
        pairedChild(); val now = System.currentTimeMillis()
        FamilyEvidence(ctx).use { db -> db.clearSentLog(scope); db.logSent(scope, "score_report", now - 260 * 3_600_000L); for (i in 249 downTo 1) db.logSent(scope, "heartbeat", now - i * 3_600_000L) }
        val kept = log(1000).size; assertEquals(FamilyEvidence.SENT_LOG_CAP, kept)
        assertEquals(kept, openSentLog().count { Regex("^\\d\\d-\\d\\d \\d\\d:\\d\\d ").containsMatchIn(it) })
    }

    @Test fun theSentLogPageSaysWhenNothingWasSent() {
        pairedChild()
        assertTrue(openSentLog().any { it.contains("尚未傳送任何記錄") })
    }
}
