package app.family.igguard

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch

/** Child phone: a record that meets a database which another thread keeps busy is stored afterwards, once. Invented names and texts only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BusyDatabaseTest : UploadTestBase() {
    private val waits = GuardEngine.LOCKED_RETRY_MS
    @Before fun more() { GuardEngine.captureServicesAvailable = true; org.robolectric.Shadows.shadowOf(ctx).grantPermissions("android.permission.POST_NOTIFICATIONS"); GuardEngine.LOCKED_RETRY_MS = longArrayOf(100L, 100L, 100L) }
    @After fun less() { settle(); GuardEngine.LOCKED_RETRY_MS = waits; GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES }
    /** [work] runs while another connection holds the database, which is given back afterwards. */
    private fun <T> busy(work: () -> T): T {
        val held = CountDownLatch(1); val free = CountDownLatch(1); FamilyEvidence(ctx).use { it.writableDatabase }
        val t = Thread {
            SQLiteDatabase.openDatabase(ctx.getDatabasePath("family_evidence.db").path, null, SQLiteDatabase.OPEN_READWRITE).use { db -> db.beginTransaction(); held.countDown(); free.await(); db.endTransaction() }
        }.apply { start() }
        held.await(); try { return work() } finally { free.countDown(); t.join() }
    }
    private fun waiting() = (GuardEngine::class.java.getDeclaredField("lateWrites").apply { isAccessible = true }.get(GuardEngine) as Map<*, *>).let { synchronized(it) { it.size } }
    private fun settle() { val until = System.currentTimeMillis() + 30_000; while (waiting() > 0) { assertTrue("still waiting", System.currentTimeMillis() < until); Thread.sleep(25) } }
    private fun rows(reason: String) = outbox().filter { it.optString("reason") == reason }
    private fun text(t: String) = outbox().filter { it.optString("text") == t }
    private fun note(t: String) = CapturedText("invented_friend", t, "incoming", "invented_friend", "", "notification", System.currentTimeMillis() - 5_000, "key-$t", false, "direct")
    private fun screen(vararg t: String) = GuardEngine.captureMessages(ctx, t.map { CapturedText("invented_friend", it, "incoming", source = "visible_dm") }, ConversationCapture.key("", "invented_friend"))

    @Test fun anAlertIsQueuedOnceWhenTheDatabaseIsFree() {
        assertTrue("it is not lost", busy { GuardEngine.sendAlertFromChild(ctx, "tamper_attempt", "Clock Guard", "invented", bypassDedupe = true, eventId = "late-1") })
        settle(); assertEquals(listOf("late-1"), rows("tamper_attempt").map { it.getString("event_id") })
    }
    @Test fun messagesFromANotificationAreKept() {
        busy { assertTrue(GuardEngine.captureMessages(ctx, listOf(note("invented one"), note("invented two"))).isEmpty()) }
        settle(); assertEquals(1, text("invented one").size); assertEquals(1, text("invented two").size)
        GuardEngine.captureMessages(ctx, listOf(note("invented one"))); assertEquals("seen again", 1, text("invented one").size)
    }
    @Test fun screenPicturesAreKeptInOrderAndOnce() {
        busy { screen("invented a", "invented b"); screen("invented b", "invented c") }
        settle(); assertEquals(listOf("invented a", "invented b", "invented c"), outbox().filter { it.optString("type") == "captured_message" }.sortedBy { it.getLong("capture_order") }.map { it.getString("text") })
    }
    @Test fun aReportedMessageRaisesOneAlertAlsoWhenOnlyTheNoteWasLate() {
        fun report() = GuardEngine.reportOnce(ctx, "sig", Long.MAX_VALUE) { GuardEngine.sendAlertFromChild(ctx, "stranger_message", "invented_peer", "hello", bypassDedupe = true) }
        busy { assertFalse(report()) }; settle(); assertEquals(1, rows("stranger_message").size); assertTrue(report()); assertEquals(1, rows("stranger_message").size)
    }
    @Test fun aNoteThatIsLateDoesNotRaiseASecondAlert() {
        val held = CountDownLatch(1); val free = CountDownLatch(1); var holder: Thread? = null; var sent = 0
        fun report(send: () -> Boolean) = GuardEngine.reportOnce(ctx, "sig", Long.MAX_VALUE) { send() }
        assertTrue(report { sent++; holder = Thread { busy { held.countDown(); free.await() } }.apply { start() }; held.await(); true })
        assertTrue("known without the database", report { sent++; true }); free.countDown(); holder!!.join(); settle()
        assertTrue("and in it afterwards", FamilyEvidence(ctx).use { it.reported(scope, "sig", GuardEngine.wallClock(), Long.MAX_VALUE) }); assertEquals(1, sent)
    }
    @Test fun aParentCommandNobodyWaitsForIsKept() {
        val key = FamilySecurity.newSigningIdentity(); TestKeyStore.privateKeys.clear(); TestKeyStore.certificates.clear()
        prefs.edit().putString("parent_signing_private", key.privateKey).putString("parent_signing_public", key.publicKey).commit(); GuardEngine.setRole(ctx, "parent"); busy { GuardEngine.syncTrustedFromParent(ctx) }; settle()
        assertEquals(1, outbox().count { it.optJSONObject("envelope")?.optString("payload").orEmpty().contains("sync_trusted") })
    }
    @Test fun nothingIsStoredLateAfterAStop() {
        busy {
            GuardEngine.sendAlertFromChild(ctx, "stranger_message", "invented_peer", "late words", bypassDedupe = true); GuardEngine.captureMessages(ctx, listOf(note("late note")))
            prefs.edit().putBoolean("collection_withdrawn", true).commit()
        }
        settle(); assertTrue(rows("stranger_message").isEmpty()); assertTrue(text("late note").isEmpty())
    }
    @Test fun aPrivateTimeThatBeganMeanwhileEndsTheWaitOfMessagesOnly() {
        busy {
            GuardEngine.sendAlertFromChild(ctx, "stranger_message", "invented_peer", "waiting words", bypassDedupe = true)
            GuardEngine.reportOnce(ctx, "sig", Long.MAX_VALUE) { GuardEngine.sendAlertFromChild(ctx, "stranger_message", "invented_peer", "waiting report", bypassDedupe = true) }
            GuardEngine.captureMessages(ctx, listOf(note("waiting note"))); screen("waiting screen")
            GuardEngine.sendAlertFromChild(ctx, "tamper_attempt", "Clock Guard", "invented", bypassDedupe = true, eventId = "late-2")
            GuardEngine.grantTemporaryUnlock(ctx, 900_000L); GuardEngine.grantTemporaryUnlock(ctx, 0L)
        }
        settle(); assertEquals(emptyList<String>(), outbox().map { it.optString("text") }.filter { it.startsWith("waiting") }); assertEquals(1, rows("tamper_attempt").count { it.getString("event_id") == "late-2" })
    }
    @Test fun aStopHoldsWhileTheDatabaseIsBusyAndTheClearingFollows() {
        GuardEngine.captureMessages(ctx, listOf(note("queued before"))); assertEquals(1, text("queued before").size)
        busy { GuardEngine.withdrawCollection(ctx, true); assertFalse(GuardEngine.collectionAllowed(ctx)); assertTrue(GuardEngine.stopCleanUpPending(ctx)) }
        settle(); assertTrue(text("queued before").isEmpty()); assertFalse(GuardEngine.stopCleanUpPending(ctx)); assertFalse(RiskLocal.wipePending(ctx)); assertFalse(GuardEngine.collectionAllowed(ctx))
    }
    @Test fun anAlertWithoutTextIsKeptWhenTheDatabaseIsBusyAfterItsMessageWasStored() {
        val r = JSONObject().put("reason", "stranger_message").put("direction", "incoming")
        busy { RiskLocal.sendContentFreeAlerts(ctx, listOf(r to "invented_peer"), null) }
        settle(); assertEquals(listOf("invented_peer"), rows("stranger_message").map { it.getString("sender") })
    }
    @Test fun anAlertThatNeverReachedTheQueueIsNotNotedAsReported() {
        GuardEngine.LOCKED_RETRY_MS = longArrayOf(100L, 100L); val held = CountDownLatch(1); val free = CountDownLatch(1); var holder: Thread? = null; var again = 0
        fun keys() = (GuardEngine::class.java.getDeclaredField("lateWrites").apply { isAccessible = true }.get(GuardEngine) as Map<*, *>).let { synchronized(it) { it.keys.map(Any?::toString) } }
        GuardEngine.reportOnce(ctx, "sig", Long.MAX_VALUE) { id ->
            holder = Thread { busy { held.countDown(); free.await() } }.apply { start() }; held.await()
            GuardEngine.sendAlertFromChild(ctx, "stranger_message", "invented_peer", "hello", bypassDedupe = true, eventId = id)
        }
        val until = System.currentTimeMillis() + 60_000; while (keys().any { it.startsWith("alert:") }) { assertTrue(System.currentTimeMillis() < until); Thread.sleep(5) }
        free.countDown(); holder!!.join(); settle(); assertTrue(rows("stranger_message").isEmpty())
        GuardEngine.reportOnce(ctx, "sig", Long.MAX_VALUE) { again++; true }; assertEquals("the next look reports it", 1, again)
    }
    @Test fun oneWriteThatFailsBadlyDoesNotStopTheOthers() {
        busy { GuardEngine.reportOnce(ctx, "bad", Long.MAX_VALUE) { throw StackOverflowError() }; GuardEngine.captureMessages(ctx, listOf(note("after it"))) }
        settle(); assertEquals(1, text("after it").size)
    }
    @Test fun theTriesEndWhenTheDatabaseStaysBusy() {
        var told: Boolean? = null
        busy { GuardEngine.sendAlertFromChild(ctx, "tamper_attempt", "Clock Guard", "invented", bypassDedupe = true) { ok, _ -> told = ok }; settle() }
        assertEquals(false, told); assertTrue(rows("tamper_attempt").isEmpty())
    }
}
