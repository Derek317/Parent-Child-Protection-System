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
import java.util.concurrent.TimeUnit

/** Child phone: a record that meets a database which another thread keeps busy is stored afterwards, once. Invented names and texts only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BusyDatabaseTest : UploadTestBase() {
    private val waits = GuardEngine.LOCKED_RETRY_MS
    @Before fun more() { GuardEngine.captureServicesAvailable = true; org.robolectric.Shadows.shadowOf(ctx).grantPermissions("android.permission.POST_NOTIFICATIONS"); GuardEngine.LOCKED_RETRY_MS = LongArray(1_000) { 100L } }   // on a slow machine the tries must outlast each test
    @After fun less() { settle(); GuardEngine.LOCKED_RETRY_MS = waits; GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES }
    /** Background work of the app may be writing at this moment: its end is waited for. */
    private fun <T> once(open: () -> T): T { val until = System.currentTimeMillis() + 60_000; while (true) try { return open() } catch (e: android.database.sqlite.SQLiteException) { if (System.currentTimeMillis() > until) throw e; Thread.sleep(25) } }
    /** [work] runs while another connection holds the database, [forReading] too, which is given back afterwards. */
    private fun <T> busy(forReading: Boolean = false, work: () -> T): T {
        // A delivery that reads the locked database keeps the session lock while Android tries for two minutes: it ends first.
        val delivering = GuardEngine::class.java.getDeclaredField("deliveryInFlight").apply { isAccessible = true }.get(GuardEngine) as java.util.concurrent.atomic.AtomicBoolean
        val until = System.currentTimeMillis() + 60_000; while (delivering.get()) { assertTrue("still delivering", System.currentTimeMillis() < until); Thread.sleep(25) }
        val held = CountDownLatch(1); val free = CountDownLatch(1); once { FamilyEvidence(ctx).use { it.writableDatabase } }
        val t = Thread {
            SQLiteDatabase.openDatabase(ctx.getDatabasePath("family_evidence.db").path, null, SQLiteDatabase.OPEN_READWRITE).use { db -> if (forReading) once { db.rawQuery("PRAGMA journal_mode=DELETE", null).use { it.moveToFirst(); check(it.getString(0) == "delete") } }; once { db.beginTransaction() }; held.countDown(); free.await(); db.endTransaction() }
        }.apply { start() }
        assertTrue(held.await(90, TimeUnit.SECONDS)); try { return work() } finally { free.countDown(); t.join() }
    }
    private fun waiting() = (GuardEngine::class.java.getDeclaredField("lateWrites").apply { isAccessible = true }.get(GuardEngine) as Map<*, *>).let { synchronized(it) { it.size } }
    private fun settle() { val until = System.currentTimeMillis() + 120_000; while (waiting() > 0) { assertTrue("still waiting", System.currentTimeMillis() < until); Thread.sleep(25) } }
    private fun rows(reason: String) = outbox().filter { it.optString("reason") == reason }
    private fun text(t: String) = outbox().filter { it.optString("text") == t }
    private fun note(t: String) = CapturedText("invented_friend", t, "incoming", "invented_friend", "", "notification", System.currentTimeMillis() - 5_000, "key-$t", false, "direct")
    private fun screen(vararg t: String) = GuardEngine.captureMessages(ctx, t.map { CapturedText("invented_friend", it, "incoming", source = "visible_dm") }, ConversationCapture.key("", "invented_friend"))

    @Test fun anAlertIsQueuedOnceWhenTheDatabaseIsFree() {
        assertTrue("it is not lost", busy { GuardEngine.sendAlertFromChild(ctx, "tamper_attempt", "Clock Guard", "invented", bypassDedupe = true, eventId = "late-1") })
        settle(); assertEquals(listOf("late-1"), rows("tamper_attempt").map { it.getString("event_id") })
    }
    @Test @Config(sdk = [28]) fun aDueCheckInIsSentWithoutTheCountsItCouldNotRead() {
        GuardEngine.setRole(ctx, "unconfigured"); QrPairing.pairChild(ctx); GuardEngine.LOCKED_RETRY_MS = LongArray(1_000) { 5_000L }
        fun checkIns() = outbox().mapNotNull { it.optString("child_signed").takeIf(String::isNotEmpty)?.let(::JSONObject) }.filter { it.optString("sender") == GuardEngine.HEARTBEAT_SENDER }
        prefs.edit().putLong(DeliveryHealth.RECEIPT_AT_MS, 1_700_000_000_000L).putLong("next_heartbeat_at_ms", System.currentTimeMillis() - 1_000).commit()
        busy(forReading = true) { GuardEngine.checkAndSendChildHeartbeatIfDue(ctx) }
        // A second one while the first may still wait to be stored.
        GuardEngine.checkAndSendChildHeartbeatIfDue(ctx, force = true); assertTrue(checkIns().any { it.optString("waiting") == "01" })
        settle(); val (unread, read) = checkIns().partition { it.getString("waiting") == "--" }; val first = unread.single()
        assertNull("not known is not the same as nothing waits", DeliveryHealth.parse(first))
        fun length(r: JSONObject) = r.toString().length - r.getString("text").length
        assertEquals("its size does not show it", length(read.single()), length(first))
        assertTrue(first.getString("edition") in setOf("play", "full")); assertEquals(1_700_000_000_000L, DeliveryHealth.receipt(first))
        GuardEngine.checkAndSendChildHeartbeatIfDue(ctx, force = true)
        assertEquals("only the pairing record is counted, no check-in", listOf("01", "01"), checkIns().filter { it.getString("waiting") != "--" }.map { it.getString("waiting") })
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
        busy { }; assertTrue(report { sent++; holder = Thread { busy { held.countDown(); free.await() } }.apply { start() }; assertTrue(held.await(90, TimeUnit.SECONDS)); true })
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
            GuardEngine.withdrawCollection(ctx, discardPending = false); assertFalse(GuardEngine.collectionAllowed(ctx))   // kept, so that anything stored after the stop would show
        }
        settle(); assertTrue(rows("stranger_message").isEmpty()); assertTrue(text("late note").isEmpty())
    }
    @Test fun aPrivateTimeThatBeganMeanwhileHoldsWhatWaitedAndTakesNothingOfItsOwn() {
        busy {
            GuardEngine.sendAlertFromChild(ctx, "stranger_message", "invented_peer", "waiting words", bypassDedupe = true)
            GuardEngine.reportOnce(ctx, "sig", Long.MAX_VALUE) { GuardEngine.sendAlertFromChild(ctx, "stranger_message", "invented_peer", "waiting report", bypassDedupe = true) }
            GuardEngine.captureMessages(ctx, listOf(note("waiting note"))); screen("waiting screen")
            GuardEngine.sendAlertFromChild(ctx, "tamper_attempt", "Clock Guard", "invented", bypassDedupe = true, eventId = "late-2")
            GuardEngine.grantTemporaryUnlock(ctx, 900_000L)
            GuardEngine.sendAlertFromChild(ctx, "stranger_message", "invented_peer", "private words", bypassDedupe = true); GuardEngine.captureMessages(ctx, listOf(note("private note"))); screen("waiting screen", "private screen")
            GuardEngine.reportOnce(ctx, "sig2", Long.MAX_VALUE) { GuardEngine.sendAlertFromChild(ctx, "stranger_message", "invented_peer", "private report", bypassDedupe = true) }
        }
        settle(); val expected = listOf("waiting note", "waiting report", "waiting screen", "waiting words"); fun texts() = outbox().map { it.optString("text") }.filter { it.startsWith("waiting") || it.startsWith("private") }.sorted()
        assertEquals(expected, texts()); assertEquals(1, rows("tamper_attempt").count { it.getString("event_id") == "late-2" })
        fun leaves() = FamilyEvidence(ctx).use { db -> db.due(scope, Long.MAX_VALUE / 2, "child", 100, GuardEngine.outboxHold(ctx)) }.size
        // What a contact wrote stays in the queue until the private time is over.
        val during = leaves(); GuardEngine.grantTemporaryUnlock(ctx, 0L); assertEquals(expected.size, leaves() - during)
        screen("waiting screen", "private screen"); assertEquals("not collected afterwards either", expected, texts())
    }
    @Test fun nothingWaitingGoesToAnotherFamily() {
        busy { GuardEngine.sendAlertFromChild(ctx, "stranger_message", "invented_peer", "old family", bypassDedupe = true); GuardEngine.captureMessages(ctx, listOf(note("old note")))
            val lock = GuardEngine::class.java.getDeclaredField("pollLock").apply { isAccessible = true }.get(GuardEngine)   // as every real change of family does
            synchronized(lock) { (GuardEngine::class.java.getDeclaredField("relayGeneration").apply { isAccessible = true }).let { it.setInt(GuardEngine, it.getInt(GuardEngine) + 1) } } }
        settle(); assertTrue(text("old family").isEmpty()); assertTrue(text("old note").isEmpty())
    }
    @Test fun collectionDoesNotStartAgainBeforeTheStoredMessagesAreCleared() {
        val now = System.currentTimeMillis(); fun stored() = FamilyEvidence(ctx).use { db -> db.readableDatabase.rawQuery("SELECT COUNT(*) FROM risk_store", null).use { it.moveToFirst(); it.getInt(0) } }
        FamilyEvidence(ctx).use { it.storeRiskMessage(scope, "m1", "k", "invented_friend", "incoming", "x", now, 1, 1, now) }; assertEquals(1, stored())
        GuardEngine.LOCKED_RETRY_MS = longArrayOf(60_000L)
        busy {
            GuardEngine.withdrawCollection(ctx, true); assertTrue(RiskLocal.wipePending(ctx))
            try { GuardEngine.resumeCollection(ctx); fail("resumed too early") } catch (_: android.database.sqlite.SQLiteDatabaseLockedException) {}
            assertFalse(GuardEngine.collectionAllowed(ctx))
        }
        GuardEngine.resumeCollection(ctx); assertTrue(GuardEngine.collectionAllowed(ctx)); assertFalse(RiskLocal.wipePending(ctx)); assertEquals(0, stored())
        (GuardEngine::class.java.getDeclaredField("lateWrites").apply { isAccessible = true }.get(GuardEngine) as MutableMap<*, *>).let { synchronized(it) { it.clear() } }
    }
    @Test fun theStoreOpensAlthoughItsCleaningCannotRunYet() {
        FamilyEvidence(ctx).use { it.writableDatabase.execSQL("INSERT INTO archive_maintenance VALUES(1)") }
        fun marks(db: FamilyEvidence) = db.writableDatabase.rawQuery("SELECT COUNT(*) FROM archive_maintenance", null).use { it.moveToFirst(); it.getInt(0) }
        SQLiteDatabase.openDatabase(ctx.getDatabasePath("family_evidence.db").path, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING).use { reader ->
            reader.beginTransactionNonExclusive()
            try { FamilyEvidence(ctx).use { assertEquals("kept for a later open", 1, marks(it)) } } finally { reader.endTransaction() }
        }
        FamilyEvidence(ctx).use { assertEquals("not at every open", 1, marks(it)) }; org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(11))
        FamilyEvidence(ctx).use { assertEquals(0, marks(it)) }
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
        busy { }   // a running delivery ends first: it needs the session lock that the report holds below
        GuardEngine.reportOnce(ctx, "sig", Long.MAX_VALUE) { id ->
            holder = Thread { busy { held.countDown(); free.await() } }.apply { start() }; assertTrue(held.await(90, TimeUnit.SECONDS))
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
    /** As a signed command of the parent does it: under the session lock. */
    private fun mode(on: Boolean) = GuardEngine.withSessionLock { prefs.edit().putBoolean("scores_policy_enabled", on).commit() }
    @Test fun aReportThatWaitsWhileTheModeEndsIsNotSent() {
        activate(ScoresMethod.CAPTURE); val held = CountDownLatch(1); var sent = 0
        val t = Thread { GuardEngine.withSessionLock { held.countDown(); Thread.sleep(1_000); mode(false) } }.apply { start() }
        held.await(); assertFalse(GuardEngine.reportOnce(ctx, "sig", Long.MAX_VALUE) { sent++; true }); t.join(); assertEquals(0, sent)
        assertTrue("the next look reports it", GuardEngine.reportOnce(ctx, "sig", Long.MAX_VALUE) { sent++; true }); assertEquals(1, sent)
    }
    @Test fun whatWaitsWhileScoresOnlyModeEndsIsNotSentWithItsText() {
        activate(ScoresMethod.CAPTURE); assertTrue(RiskLocal.contentFree(ctx))
        busy {
            GuardEngine.captureMessages(ctx, listOf(note("read without text")))
            GuardEngine.reportOnce(ctx, "sig", Long.MAX_VALUE) { GuardEngine.sendAlertFromChild(ctx, "stranger_message", "invented_peer", "reported without text", bypassDedupe = true) }
            mode(false); assertFalse(RiskLocal.contentFree(ctx)); assertEquals(2, waiting())
        }
        settle(); assertFalse(outbox().toString().contains("without text")); assertTrue(rows("stranger_message").isEmpty())
        GuardEngine.captureMessages(ctx, listOf(note("read afterwards")))
        assertEquals("the earlier mode works again", 1, text("read afterwards").size)
    }
    @Test fun whatWaitsWhileScoresOnlyModeBeginsIsNotAnalysed() {
        activate(ScoresMethod.CAPTURE); prefs.edit().putBoolean("scores_policy_enabled", false).commit(); assertFalse(RiskLocal.contentFree(ctx))
        busy { GuardEngine.captureMessages(ctx, listOf(note("read before the mode"))); mode(true); assertTrue(RiskLocal.active(ctx)); assertEquals(1, waiting()) }
        settle(); assertEquals(0, count("risk_store")); assertFalse(outbox().toString().contains("read before the mode"))
        GuardEngine.captureMessages(ctx, listOf(note("read in the mode"))); assertEquals(1, count("risk_store"))
    }
    @Test fun aScreenMessageKeepsTheTimeOfReading() {
        val before = System.currentTimeMillis(); var read = 0L
        busy {
            screen("seen now"); GuardEngine.reportOnce(ctx, "sig", Long.MAX_VALUE) { GuardEngine.sendAlertFromChild(ctx, "stranger_message", "invented_peer", "seen too", bypassDedupe = true) }
            read = System.currentTimeMillis(); Thread.sleep(1_500)
        }
        settle(); assertTrue("an alert too", text("seen too").single().getLong("ts_ms") in before..read); assertTrue(text("seen now").single().getLong("ts_ms") in before..read)
    }
    @Test fun theTriesEndWhenTheDatabaseStaysBusy() {
        GuardEngine.LOCKED_RETRY_MS = longArrayOf(100L, 100L, 100L); var told: Boolean? = null
        busy { GuardEngine.sendAlertFromChild(ctx, "tamper_attempt", "Clock Guard", "invented", bypassDedupe = true) { ok, _ -> told = ok }; settle() }
        assertEquals(false, told); assertTrue(rows("tamper_attempt").isEmpty())
    }
}
