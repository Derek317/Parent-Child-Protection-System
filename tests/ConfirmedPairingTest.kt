package app.family.igguard

import android.app.job.JobParameters
import android.content.Context
import android.os.Looper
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import java.util.UUID
import java.util.concurrent.TimeUnit

/** An accepted pairing is undone after 10 minutes only when the parent phone has read what waits at the relay: the child phone may have confirmed in time. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [SecurityMaintenanceTest.FinishShadow::class])
class ConfirmedPairingTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val finished get() = SecurityMaintenanceTest.FinishShadow.finished
    private val kid = FamilySecurity.newSigningIdentity(); private val minute = 60_000L
    private var relay: FakeRelay? = null

    @Before fun reset() {
        ParentUiAuthFixture.autoApprove = true
        prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db")
        ctx.getSharedPreferences("ig_guard_consent", Context.MODE_PRIVATE).edit().clear().commit(); AppConsent.accept(ctx, AppConsent.acknowledgments)
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD)
        // A Windows PC cannot replace the identity marker file while the key is first made; with the key there, the next call writes it once.
        try { GuardEngine.relayPublicKey(ctx) } catch (_: SecurityException) { ctx.noBackupFilesDir.listFiles()?.forEach { it.delete() } }
        CloudRelay.disconnect(); GuardEngine.parentRelayReadySince = 0L; finished.clear()
        GuardEngine.READ_READY_MS = 600L; GuardEngine.READ_QUIET_MS = 400L; ParentAlertService.JOB_WAIT_MS = 20_000L
    }
    @After fun stop() {
        CloudRelay.disconnect(); relay?.server?.shutdown(); CloudRelay.endpoint = BuildConfig.RELAY_BASE_URL
        GuardEngine.READ_READY_MS = 10_000L; GuardEngine.READ_QUIET_MS = 5_000L; ParentAlertService.JOB_WAIT_MS = 60_000L
    }
    private fun startRelay() = FakeRelay().also { relay = it; it.server.start(); CloudRelay.endpoint = it.url }
    private fun noNetwork() { CloudRelay.endpoint = "http://localhost:1/"; ParentAlertService.JOB_WAIT_MS = 800L }
    private fun until(what: String, seconds: Long = 30, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (!condition()) { assertTrue(what, System.nanoTime() < end); shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(20) }
    }
    private fun runJob(id: Int = ArchiveMaintenance.PARENT_POLL_ID) {
        finished.clear(); val job = Robolectric.buildService(ArchiveMaintenanceJob::class.java).create()
        val params = Shadow.newInstanceOf(JobParameters::class.java).also { ReflectionHelpers.setField(it, "jobId", id) }
        try { assertTrue(job.get().onStartJob(params)); until("the job finishes") { finished.isNotEmpty() } } finally { job.destroy() }
    }
    /** What accepting [kid] stored, [minutes] ago. */
    private fun accepted(minutes: Long) = prefs.edit().putString("pinned_child_key", FamilySecurity.canonicalKeyText(kid.publicKey)).putBoolean("family_qr_only", true)
        .putLong("child_pairing_pending_ms", System.currentTimeMillis() - minutes * minute).commit()
    private fun roomOf(token: String) = relay!!.room(FamilyRelay.room(GuardEngine.relayPublicKey(ctx), GuardEngine.getChannelTopicForToken(token)))
    /** The child phone confirmed: its first signed report waits at the relay. */
    private fun confirmationWaits() {
        val id = UUID.randomUUID().toString(); val token = GuardEngine.getOrCreateFamilyToken(ctx)
        val report = JSONObject().put("type", "alert").put("event_id", id).put("capture_source", "app_or_visible_screen").put("reason", "pairing_verified")
            .put("sender", "Pixel 7").put("text", "x").put("ts_ms", System.currentTimeMillis() - 5 * minute).put("time", "x").put("trusted_csv", "").put("child_self_handle", "")
        val frame = ChildRecords.wrapForParent(report.toString(), id, GuardEngine.relayPublicKey(ctx), kid.publicKey, { FamilySecurity.signBytes(it, kid.privateKey) }, true)
        synchronized(relay!!) { roomOf(token).inbox.getValue("parent")["p2" + (id + id).replace("-", "").take(64)] = GuardEngine.encryptPayload(token, frame.toString()) }
    }
    private fun paired() { assertFalse(GuardEngine.childPairingFailed(ctx)); assertEquals(GuardEngine.ChildTrust.VERIFIED, GuardEngine.childTrust(ctx)) }

    @Test fun aConfirmationThatWaitsAtTheRelayCompletesThePairingHoweverLate() {
        startRelay(); accepted(30); confirmationWaits()
        runJob(); paired()
    }
    @Test fun theDailyJobDeletesARoomThatTheRelayDidNotDeleteWhenThePairingWasUndone() {
        val relay = startRelay(); accepted(1); val room = roomOf(GuardEngine.getOrCreateFamilyToken(ctx)); GuardEngine.forgetLivePairingsForTest()
        relay.deleteAnswer = 503; assertTrue(GuardEngine.expireUnconfirmedChildPairing(ctx, force = true))
        until("it was tried") { relay.deletes.get() == 1 }; Thread.sleep(500); assertFalse(room.retired)
        relay.deleteAnswer = null; runJob(0); until("the room is deleted") { synchronized(relay) { room.retired } }
    }
    @Test fun theServiceReadsItFirstToo() {
        startRelay(); accepted(30); confirmationWaits()
        val service = Robolectric.buildService(ParentAlertService::class.java).create().startCommand(0, 1)
        try {
            until("the report is read") { !GuardEngine.childPairingPending(ctx) }; paired()
            Thread.sleep(GuardEngine.READ_READY_MS); shadowOf(Looper.getMainLooper()).idleFor(61, TimeUnit.SECONDS); paired()
        } finally { service.destroy() }
    }
    @Test fun offlineThePairingStaysPendingInTheBackgroundAndOnTheScreen() {
        noNetwork(); accepted(30)
        runJob(); assertTrue("the job", GuardEngine.childPairingPending(ctx))
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try { UiSupport.nav(c.get(), "overview"); idle(); assertTrue("the overview", GuardEngine.childPairingPending(ctx)) } finally { c.pause().stop().destroy() }
        // An earlier child phone would be the paired one again: that waits for the same answer.
        prefs.edit().putString("held_families_json", JSONArray().put(JSONObject().put("token", UUID.randomUUID().toString()).put("prefs", JSONObject())).toString()).commit()
        val d = Robolectric.buildActivity(MainActivity::class.java).setup()
        try { UiSupport.nav(d.get(), "overview"); awaitArchiveMove(); assertTrue("with an earlier child phone", GuardEngine.childPairingPending(ctx)) } finally { d.pause().stop().destroy() }
    }
    /** A connection from before the 10 minutes ended may be dead while it still looks ready. */
    @Test fun aConnectionFromBeforeTheEndOfTheWaitIsReplacedFirst() {
        startRelay(); accepted(1)
        val service = Robolectric.buildService(ParentAlertService::class.java).create().startCommand(0, 1)
        try {
            until("connected") { GuardEngine.parentRelayReadySince != 0L }; Thread.sleep(700)
            GuardEngine.parentRelayReadySince = System.currentTimeMillis() - 29 * minute; accepted(30); confirmationWaits()
            runJob(); paired()
        } finally { service.destroy() }
    }

    @Test fun whenNothingWaitsThePairingIsUndoneInTheSameRun() {
        startRelay(); accepted(30); val token = GuardEngine.getOrCreateFamilyToken(ctx)
        runJob()
        assertTrue(GuardEngine.childPairingFailed(ctx)); assertNull(GuardEngine.pinnedChildKey(ctx)); until("its room is deleted") { synchronized(relay!!) { roomOf(token).retired } }
    }
    @Test fun insideTheTenMinutesNothingIsUndone() { startRelay(); accepted(9); runJob(); assertTrue(GuardEngine.childPairingPending(ctx)) }
    @Test fun theServiceBringsTheEarlierChildPhoneBackAfterReading() {
        startRelay(); accepted(30); val earlier = UUID.randomUUID().toString(); val before = FamilySecurity.canonicalKeyText(FamilySecurity.newSigningIdentity().publicKey)
        prefs.edit().putString("held_families_json", JSONArray().put(JSONObject().put("token", earlier).put("prefs", JSONObject().put("pinned_child_key", before))).toString()).commit()
        val service = Robolectric.buildService(ParentAlertService::class.java).create().startCommand(0, 1)
        try {
            shadowOf(Looper.getMainLooper()).idle(); assertTrue("not before the connection", GuardEngine.childPairingPending(ctx))
            until("connected") { GuardEngine.parentRelayReadySince != 0L }; Thread.sleep(GuardEngine.READ_READY_MS + 200)
            shadowOf(Looper.getMainLooper()).idleFor(61, TimeUnit.SECONDS); awaitArchiveMove()
            assertEquals(earlier, GuardEngine.getOrCreateFamilyToken(ctx)); assertEquals(before, GuardEngine.pinnedChildKey(ctx)); assertTrue(GuardEngine.previousChildRestored(ctx))
        } finally { service.destroy() }
    }

    /** The child phone waits 10 minutes from its own confirmation, which can end later: what completes the pairing must not leave this phone after the wait, just before it undoes it. */
    @Test fun theLastPairingRecordIsNotSentAfterTheTenMinutes() {
        noNetwork(); val now = System.currentTimeMillis()
        fun accept(at: Long): String {
            val identity = FamilySecurity.loadOrCreateParentIdentity(ctx, null, GuardEngine.relayPublicKey(ctx)); val next = UUID.randomUUID().toString(); val id = UUID.randomUUID().toString()
            val command = JSONObject().put("type", "pair_complete").put("scope", GuardEngine.getChannelTopicForToken(next)).put("command_id", id).put("ts_ms", now)
                .put("new_pin", FamilySecurity.passwordVerifier(QrPairing.PASSWORD)).put("k_hash", Pairing.sha256Hex(kid.publicKey))
            val result = ParentPairing.Result(kid.publicKey, next, "", "Pixel 7", Pairing.rendezvous(next, identity.publicKey), Pairing.commandRecord(FamilySecurity.signCommand(command, identity.privateKey), id), ByteArray(32))
            assertNotNull(GuardEngine.completeParentPairing(ctx, result, at)); return next
        }
        fun waiting(token: String) = FamilyEvidence(ctx).use { it.due(GuardEngine.getChannelTopicForToken(token), Long.MAX_VALUE, "parent") }.size
        assertEquals("inside the 10 minutes it waits to be sent", 1, waiting(accept(now)))
        val late = accept(now - 11 * minute); assertEquals(0, waiting(late)); assertTrue(GuardEngine.childPairingPending(ctx))
        CloudRelay.disconnect(); startRelay(); ParentAlertService.JOB_WAIT_MS = 20_000L
        val file = ctx.getSharedPreferences("ig_guard_prefs", Context.MODE_PRIVATE); val editor = file.edit(); file.all.keys.filter { it.startsWith("relay_cooldown_") }.forEach { editor.remove(it) }; editor.commit()
        runJob()
        assertTrue(synchronized(relay!!) { relay!!.rooms.values.none { it.published.isNotEmpty() } }); assertTrue(GuardEngine.childPairingFailed(ctx))
    }
}
