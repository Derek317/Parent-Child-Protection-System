package app.family.igguard

import android.app.Notification
import android.app.NotificationManager
import android.app.Person
import android.content.Context
import android.os.Looper
import android.widget.Button
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.UUID

/** Child phone: what may leave after a stop or while the monitoring notice is off, what is told, and what is kept how long. Invented names and texts only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AlertsPrivacyTest : UploadTestBase() {
    private val nm get() = ctx.getSystemService(NotificationManager::class.java)
    private val day = 86_400_000L
    private var relay: FakeRelay? = null
    @Before fun more() {
        GuardEngine.captureServicesAvailable = true
        shadowOf(ctx).grantPermissions("android.permission.POST_NOTIFICATIONS")
        CloudRelay.disconnect(); CloudRelay.endpoint = "http://127.0.0.1:9/"; Lang.choose(ctx, "en")
    }
    @After fun less() {
        CloudRelay.disconnect(); CloudRelay.endpoint = BuildConfig.RELAY_BASE_URL; relay?.server?.shutdown(); Lang.choose(ctx, "auto")
        GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES; GuardEngine.monotonicClock = { android.os.SystemClock.elapsedRealtime() }; GuardEngine.bootMarker = { "-1" }
    }
    private fun main() = shadowOf(Looper.getMainLooper()).idle()
    private fun settle(ms: Long) { val until = System.currentTimeMillis() + ms; while (System.currentTimeMillis() < until) { main(); Thread.sleep(25) } }
    private fun waitUntil(what: String, cond: () -> Boolean) { val until = System.currentTimeMillis() + 40_000; while (System.currentTimeMillis() < until) { main(); if (try { cond() } catch (_: android.database.sqlite.SQLiteDatabaseLockedException) { false }) return; Thread.sleep(25) }; fail("timed out: $what") }
    private var n = 0
    private fun msg(text: String) = CapturedText("invented_friend", text, "incoming", "invented_friend", "", "notification", System.currentTimeMillis() - 60_000 + ++n, "k$n", false, "direct")
    private fun capture(text: String) = GuardEngine.captureMessages(ctx, listOf(msg(text)))
    private fun captured() = outbox().filter { it.optString("type") == "captured_message" }
    private fun room() = relay!!.room(FamilyRelay.room(GuardEngine.relayPublicKey(ctx), scope))
    private fun arrived(): List<JSONObject> { val tk = token; return synchronized(relay!!) { room().inbox.getValue("parent").values.toList() }.mapNotNull { GuardEngine.decryptPayload(tk, it) } }
    private fun texts() = arrived().filter { it.optString("type") == "captured_message" }.map { it.getString("text") }
    private fun notices() = arrived().count { it.optString("sender") == "Capture Control" }
    private fun idleWorker() = waitUntil("delivery worker idle") { !(GuardEngine::class.java.getDeclaredField("deliveryInFlight").apply { isAccessible = true }.get(GuardEngine) as java.util.concurrent.atomic.AtomicBoolean).get() }
    private fun online() {
        relay = FakeRelay().also { it.server.start() }; CloudRelay.disconnect(); CloudRelay.endpoint = relay!!.url; room().registered = true
        ctx.getSharedPreferences("ig_guard_prefs", Context.MODE_PRIVATE).let { p -> p.edit().apply { p.all.keys.filter { it.startsWith("relay_cooldown_") }.forEach { remove(it) } }.commit() }
    }
    private fun retryTimeReached() = waitUntil("the database is free") { FamilyEvidence(ctx).use { it.writableDatabase.execSQL("UPDATE outbox SET retry_at=0") }; true }
    private fun stop(discard: Boolean): Boolean { var told = false; val t = Thread { told = GuardEngine.withdrawCollection(ctx, discard, 6_000L) }; t.start(); waitUntil("stopped") { !t.isAlive }; settle(400); assertFalse(GuardEngine.collectionAllowed(ctx)); return told }
    private fun backlog(size: Int = 5) { for (i in 1..size) capture("invented backlog $i"); idleWorker(); online(); retryTimeReached() }

    @Test fun stopAndDiscardSendsTheNoticeAndNothingElse() {
        backlog()
        assertTrue(stop(true))
        assertEquals(emptyList<String>(), texts()); assertEquals(1, notices()); assertTrue(captured().isEmpty())
    }
    @Test fun stopAndKeepSendsTheNoticeAndHoldsTheRestOnThePhone() {
        backlog()
        assertTrue(stop(false))
        assertEquals(emptyList<String>(), texts()); assertEquals(1, notices()); assertEquals(5, captured().size)
        // Whatever the connection does later, no queued record may leave a stopped phone.
        assertEquals(emptyList<PendingEvidence>(), FamilyEvidence(ctx).use { it.due(scope, Long.MAX_VALUE, hold = GuardEngine.outboxHold(ctx)) })
        val id = FamilyEvidence(ctx).use { it.due(scope, Long.MAX_VALUE).first().id }
        assertFalse(FamilyEvidence(ctx).use { it.pendingEvent(scope, id, GuardEngine.outboxHold(ctx)) })
    }
    @Test fun aStopIsKeptBeforeTheWaitAndFinishedAfterARestart() {
        capture("invented queued"); idleWorker(); online(); relay!!.holdPublishes = true
        val t = Thread { GuardEngine.withdrawCollection(ctx, true, 3_000L) }; t.start()
        waitUntil("kept while the parent is told") { prefs.contains("collection_stop_pending") }; assertTrue(t.isAlive); assertFalse(prefs.getBoolean("collection_withdrawn", false))
        waitUntil("stopped") { !t.isAlive }; assertFalse(prefs.contains("collection_stop_pending"))
        // The process ended during the wait: only the mark is left.
        GuardEngine.resumeCollection(ctx); GuardEngine.sendAlertFromChild(ctx, "stranger_message", "invented_peer", "queued", bypassDedupe = true); assertTrue(outbox().isNotEmpty())
        prefs.edit().putString("collection_stop_pending", "discard").commit(); assertFalse(GuardEngine.collectionAllowed(ctx)); assertTrue(GuardEngine.captureStoppedHere(ctx))
        ArchiveMaintenance.backgroundTick(ctx); assertTrue(prefs.getBoolean("collection_withdrawn", false)); assertFalse(prefs.contains("collection_stop_pending")); assertTrue(outbox().isEmpty())
    }
    @Test fun aLongNoticeLeavesDuringPrivateTimeAndALongMessageAlertWaits() {
        prefs.edit().putString("trusted_csv", (1..150).joinToString(",") { "invented_contact_$it" }).commit()
        GuardEngine.sendAlertFromChild(ctx, "stranger_message", "invented_peer", "waits", bypassDedupe = true, eventId = "msg"); GuardEngine.sendAlertFromChild(ctx, "tamper_attempt", "Clock Guard", "goes", bypassDedupe = true, eventId = "note")
        val all = FamilyEvidence(ctx).use { it.due(scope, Long.MAX_VALUE) }; assertTrue(all.count { it.id.startsWith("note:") } > 1); assertTrue(all.count { it.id.startsWith("msg:") } > 1)
        GuardEngine.grantTemporaryUnlock(ctx, 60_000L)
        for (f in all) assertEquals(f.id, f.id.startsWith("msg:"), GuardEngine.waitsForPrivateTime(ctx, scope, f))
        assertTrue(FamilyEvidence(ctx).use { it.due(scope, Long.MAX_VALUE, hold = GuardEngine.outboxHold(ctx)) }.let { d -> d.isNotEmpty() && d.none { it.id.startsWith("msg:") } })
    }
    @Test fun aReleasedChildLeavesNoPrivateTimeBehindAndAHeldOneKeepsItsDateNotice() {
        prefs.edit().putLong("private_until_ms", GuardEngine.wallClock() + 60_000L).commit(); assertTrue(GuardEngine.childPrivateUntil(ctx) > 0L)
        GuardEngine::class.java.getDeclaredMethod("markChildRemotelyReset", Context::class.java).apply { isAccessible = true }.invoke(GuardEngine, ctx); assertEquals(0L, GuardEngine.childPrivateUntil(ctx))
        assertTrue("child_date_notice_ms" in GuardEngine::class.java.getDeclaredField("heldChildKeys").apply { isAccessible = true }.get(GuardEngine) as List<*>)
    }
    @Test fun nothingIsCapturedOrQueuedWhileTheNoticeIsOnItsWay() {
        online(); relay!!.holdPublishes = true
        val t = Thread { GuardEngine.withdrawCollection(ctx, true, 3_000L) }; t.start()
        waitUntil("the notice is queued") { outbox().any { it.optString("sender") == "Capture Control" } }
        assertTrue(capture("invented late words").isEmpty())
        GuardEngine.sendAlertFromChild(ctx, "stranger_message", "invented_friend", "invented late words", bypassDedupe = true)
        assertEquals(1, outbox().size)
        waitUntil("stopped") { !t.isAlive }
    }
    @Test fun theStopNoticeDoesNotWaitWithAnOlderRecord() {
        capture("invented one"); idleWorker(); online()
        assertTrue(stop(true)); assertEquals(1, notices()); assertEquals(emptyList<String>(), texts())
    }
    @Test fun aStopWithoutAConnectionSaysTheParentWasNotToldAndTheNextOneTriesAgain() {
        idleWorker(); assertFalse(stop(true))
        online(); GuardEngine.resumeCollection(ctx); settle(300)
        assertTrue("an undelivered notice does not use up the hour", stop(true)); assertEquals(1, notices())
        GuardEngine.resumeCollection(ctx); settle(300)
        assertFalse("one delivered notice per hour", stop(true)); assertEquals(1, notices())
    }
    @Test fun theTeenIsAskedToTellTheParentWhenTheNoticeDidNotGetThrough() {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get()
        try {
            MainActivity::class.java.declaredMethods.first { it.name == "showCapturePrivacy" }.apply { isAccessible = true }.invoke(a, UiSupport.theme(a))
            UiSupport.all(ShadowDialog.getLatestDialog().window!!.decorView).filterIsInstance<Button>().first { it.text.toString() == "Stop capture and sending, and discard queued content" }.performClick()
            waitUntil("stopped") { !GuardEngine.collectionAllowed(ctx) }; settle(300)
            assertTrue(UiSupport.everything(ShadowDialog.getLatestDialog().window!!.decorView).any { it.contains("Your parent could not be told") })
        } finally { c.pause().stop().destroy() }
    }

    private fun reportRows() = arrived().filter { it.optBoolean("relay_control") }.map { it.getJSONObject("envelope") }.filter { it.optString("type") == "scores_mode_report" }.sumOf { it.getJSONArray("conversations").length() }
    @Test fun withTheMonitoringNoticeOffScoresWaitAndTheHeartbeatStillLeaves() {
        activate(ScoresMethod.UPLOAD); idleWorker(); val now = System.currentTimeMillis()
        FamilyEvidence(ctx).use { db ->
            assertTrue(db.storeRiskMessage(scope, "m1", "invented_friend", "invented_friend", "incoming", "x", now, now, 0, now))
            val (thread, seq) = db.riskDueThreads(scope).single(); assertTrue(db.saveRiskResult(scope, thread, seq, 80.0, null, now))
        }
        assertTrue(RiskReporter.send(ctx)); idleWorker()
        shadowOf(nm).setNotificationsEnabled(false); online(); retryTimeReached()
        GuardEngine.checkAndSendChildHeartbeatIfDue(ctx, force = true)
        waitUntil("heartbeat at the relay") { arrived().any { it.optString("reason") == "heartbeat_ok" } }; idleWorker(); settle(300)
        assertEquals(0, reportRows())
        shadowOf(nm).setNotificationsEnabled(true); retryTimeReached(); GuardEngine.retryPendingAlerts(ctx)
        waitUntil("the score after the notice is back") { reportRows() == 1 }
    }
    @Test fun withTheMonitoringNoticeOffMessageTextWaits() {
        capture("invented queued text"); idleWorker(); shadowOf(nm).setNotificationsEnabled(false); online(); retryTimeReached()
        GuardEngine.retryPendingAlerts(ctx); idleWorker(); settle(500); assertEquals(emptyList<String>(), texts()); assertEquals(1, captured().size)
        shadowOf(nm).setNotificationsEnabled(true); GuardEngine.retryPendingAlerts(ctx); waitUntil("text once the notice is back") { texts() == listOf("invented queued text") }
    }
    @Test fun theTeenIsToldAboutAKeywordMessageInTwoWayCaptureAsWell() {
        fun told() = shadowOf(nm).allNotifications.count { it.channelId == TeenNotice.CHANNEL }
        capture("invented hello"); assertEquals(0, told())
        capture("send nudes invented"); assertEquals(1, told())
    }

    @Test fun theSentLogEndsAfterThirtyDaysAlsoOnAStoppedPhone() {
        val now = System.currentTimeMillis()
        FamilyEvidence(ctx).use { it.logSent(scope, "heartbeat", now - 1000); it.logSent(scope, "alert", now - 31 * day); assertEquals(1, it.sentLog(scope).size) }
        GuardEngine.withdrawCollection(ctx, true); ArchiveMaintenance.pruneAll(ctx, now + 45 * day); assertEquals(0, count("sent_log"))
    }
    @Test fun handledMessageIdsAreKeptAHundredAndEightyDaysFromTheLastSightingAndNotForAnotherFamily() {
        val now = System.currentTimeMillis()
        FamilyEvidence(ctx).use { db -> assertTrue(db.markCaptured(scope, "old", now)); assertTrue(db.markCaptured(scope, "seen-again", now)); assertFalse(db.markCaptured(scope, "seen-again", now + 100 * day)) }
        ArchiveMaintenance.pruneAll(ctx, now + 179 * day); assertEquals(2, count("capture_seen"))
        ArchiveMaintenance.pruneAll(ctx, now + 181 * day)
        FamilyEvidence(ctx).use { db -> assertFalse(db.captured(scope, "old")); assertTrue(db.captured(scope, "seen-again", now + 181 * day)) }
        GuardEngine.setFamilyToken(ctx, UUID.randomUUID().toString()); ArchiveMaintenance.pruneAll(ctx, now); assertEquals(0, count("capture_seen"))
    }
    @Test fun aDateThatRunsAheadDuringTheDailyCleanUpDoesNotExpireWaitingRecords() {
        var mono = 1_000_000L; GuardEngine.monotonicClock = { mono }; GuardEngine.bootMarker = { "7" }
        val now = System.currentTimeMillis(); capture("invented waiting words"); idleWorker()
        ArchiveMaintenance.dailyPrune(ctx, now); mono += day
        ArchiveMaintenance.dailyPrune(ctx, now + 5 * day); assertEquals("four days more than the phone was on", 1, captured().size)
        mono += 4 * day; ArchiveMaintenance.dailyPrune(ctx, now + 9 * day); assertEquals("a steady clock: the 72 hours apply", 0, captured().size)
    }

    private fun shown() = nm.activeNotifications.any { it.id == 7001 }
    @Test fun theBackgroundRunPutsTheMonitoringNoticeBack() {
        for (capture in listOf(true, false)) {
            GuardEngine.captureServicesAvailable = capture; GuardEngine.refreshMonitoringDisclosure(ctx); assertTrue(shown())
            nm.cancelAll(); assertFalse(shown()); ArchiveMaintenance.backgroundTick(ctx); assertTrue(shown())
        }
    }

    @Test fun aNewUrgentRecordDoesNotWaitOnceTheRelayIsBack() {
        fun row(id: String) = FamilyEvidence(ctx).use { db -> db.readableDatabase.rawQuery("SELECT retry_at FROM outbox WHERE event_id=?", arrayOf(id)).use { it.moveToFirst(); it.getLong(0) } }
        val now = System.currentTimeMillis()
        FamilyEvidence(ctx).use { db ->
            db.enqueue(scope, "old:0", "x"); repeat(9) { db.writableDatabase.execSQL("UPDATE outbox SET retry_at=0"); db.failed(scope, "old:0", now) }
            db.enqueue(scope, "new:0", "x"); assertTrue(row("new") > now)
            db.relayReachable(scope); assertEquals(0L, row("old")); assertEquals(0L, row("new"))
            // One the relay refused for good keeps its own wait and passes it on to nobody.
            db.acknowledge(scope, "old:0"); db.acknowledge(scope, "new:0"); db.enqueue(scope, "refused:0", "x"); db.refusedAsExpired(scope, "refused:0", now); db.relayReachable(scope)
            assertTrue(row("refused") > now); db.enqueue(scope, "later:0", "x"); assertEquals(0L, row("later"))
        }
    }

    @Test fun theWaitEndsWhenTheRelayAnswers() {
        capture("invented first"); idleWorker(); online()   // the first try met no relay
        val later = System.currentTimeMillis() + 15 * 60_000L; FamilyEvidence(ctx).use { it.writableDatabase.execSQL("UPDATE outbox SET attempts=9,retry_at=?,relay_kind='urgent'", arrayOf<Any>(later)) }
        capture("send me a pic"); assertTrue("nothing is due yet", FamilyEvidence(ctx).use { it.due(scope, System.currentTimeMillis()) }.isEmpty())
        GuardEngine.pollChannelOnce(ctx); waitUntil("both records arrive") { texts().toSet() == setOf("invented first", "send me a pic") }
    }

    // ---- parent phone ----
    private fun report(label: String, scoredAt: Long) = ParsedScoresReport(UUID.randomUUID().toString(), System.currentTimeMillis(),
        ChildScoresState(null, "valid", "accepted", false, null, null, 1, 0, true), listOf(ScoresReportRow(label, 70.0, null, scoredAt)))
    private fun labels(where: String) = FamilyEvidence(ctx).use { db -> db.readableDatabase.rawQuery("SELECT label FROM risk_tombstones$where", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } } }
    @Test fun aDeletedOrExpiredScoreLeavesNoAccountNameBehindAndStaysDeletedAfterAKeyChange() {
        val now = System.currentTimeMillis()
        FamilyEvidence(ctx).use { db ->
            db.storeScoresReport("p", report("invented.friend", now - 1000), now); db.deleteArchive("p")
            assertTrue("a mark without the name or the score", labels("").single().matches(Regex("[^ ]{20,}")) && listOf("invented", "70.0").none { it in labels("").single() })
            db.rotate("p", "q") { it }; assertEquals("no chat is told apart", listOf(1), listOf(count("risk_tombstones WHERE label_index=''")))
            db.storeScoresReport("q", report("invented.friend", now - 1000), now); assertEquals(0, db.riskScores("q").size)
            val later = System.currentTimeMillis() + 60_000
            db.storeScoresReport("q", report("invented.friend", later), later); assertEquals(1, db.riskScores("q").size)
            // Expiry refuses only what is older than the storage time, not what was scored since.
            db.setRetentionDays("e", 7); db.storeScoresReport("e", report("invented.other", now - 8 * day), now - 8 * day); db.pruneExpired("e", now)
            assertEquals(listOf(""), labels(" WHERE scope='e'")); db.rotate("e", "f") { it }
            db.storeScoresReport("f", report("invented.third", now - 3 * day), now); assertEquals(1, db.riskScores("f").size)
        }
    }
    @Test fun anUpgradeRemovesTheNamesOfEarlierDeletionsAndKeepsTheQueue() {
        val now = System.currentTimeMillis()
        FamilyEvidence(ctx).use { db ->
            db.enqueue("p", "a:0", "x", content = false)
            db.writableDatabase.execSQL("INSERT INTO risk_tombstones(scope,label_index,label,deleted_at) VALUES('p','i','sealed name',$now)"); db.writableDatabase.version = 13
        }
        FamilyEvidence(ctx).use { db ->
            assertEquals(17, db.readableDatabase.version); assertEquals(listOf(""), labels("")); assertEquals(1, count("outbox"))
            db.rotate("p", "q") { it }; db.storeScoresReport("q", report("invented.friend", now - 1000), now); assertEquals(0, db.riskScores("q").size)
        }
    }
    @Test fun aDatabaseOfAnyEarlierVersionGetsTheSameColumns() {
        fun columns(db: FamilyEvidence, t: String) = db.readableDatabase.rawQuery("PRAGMA table_info($t)", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }
        val added = listOf("outbox" to "content", "capture_seen" to "stored_at", "risk_tombstones" to "up_to")
        for (from in 13..15) {
            ctx.deleteDatabase("family_evidence.db")
            FamilyEvidence(ctx).use { db ->
                db.enqueue("p", "a:0", "x"); val sql = db.writableDatabase
                for ((t, column) in added) {   // the table as it was before the column
                    val create = sql.rawQuery("SELECT sql FROM sqlite_master WHERE name='$t'", null).use { it.moveToFirst(); it.getString(0) }
                    val old = columns(db, t).filter { it != column }.joinToString(",")
                    sql.execSQL("ALTER TABLE $t RENAME TO was_$t"); sql.execSQL(create.replace(Regex(",\\s*$column [^,)]*"), "")); sql.execSQL("INSERT INTO $t($old) SELECT $old FROM was_$t"); sql.execSQL("DROP TABLE was_$t")
                    assertFalse(column in columns(db, t))
                }
                sql.execSQL("DROP TABLE risk_deleted")
                // What versions 14 and 15 of other branches add, if this one does not have it already.
                if (from >= 14 && "analysed" !in columns(db, "risk_store")) sql.execSQL("ALTER TABLE risk_store ADD COLUMN analysed INTEGER NOT NULL DEFAULT 0")
                if (from >= 15 && "queued" !in columns(db, "outbox_lifetimes")) sql.execSQL("ALTER TABLE outbox_lifetimes ADD COLUMN queued INTEGER")
                sql.version = from
            }
            FamilyEvidence(ctx).use { db ->
                assertEquals(17, db.readableDatabase.version); for ((t, column) in added) assertEquals("$from $t", 1, columns(db, t).count { it == column })
                assertEquals("$from", 1, db.due("p", Long.MAX_VALUE).size); assertEquals(0, db.due("p", Long.MAX_VALUE, hold = OutboxHold()).size)   // an older row counts as content
                db.enqueue("p", "b:0", "y", content = false); assertEquals(1, db.due("p", Long.MAX_VALUE, hold = OutboxHold()).size); assertEquals(0, count("risk_deleted"))
            }
        }
    }
}
