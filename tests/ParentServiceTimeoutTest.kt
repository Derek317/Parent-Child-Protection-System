package app.family.igguard

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Looper
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowService
import org.robolectric.util.ReflectionHelpers
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [SecurityMaintenanceTest.FinishShadow::class])
class ParentServiceTimeoutTest {
    /** Android refusing a foreground start. */
    @Implements(Service::class)
    class RefusedStart : ShadowService() {
        @Implementation(minSdk = 29) override fun startForeground(id: Int, notification: Notification?, type: Int) { throw IllegalStateException("refused") }
    }
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val jobs get() = ctx.getSystemService(JobScheduler::class.java)
    private val notifications get() = ctx.getSystemService(NotificationManager::class.java)
    private val finished get() = SecurityMaintenanceTest.FinishShadow.finished
    private val kid = FamilySecurity.newSigningIdentity()
    private var relay: FakeRelay? = null

    @Before fun reset() {
        ParentUiAuthFixture.autoApprove = true
        prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db")
        ctx.getSharedPreferences("ig_guard_consent", Context.MODE_PRIVATE).edit().clear().commit()
        AppConsent.accept(ctx, AppConsent.acknowledgments)
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, "ParentPrivate928!")
        // A Windows PC cannot replace the identity marker file while the key is first made; with the key there, the next call writes it once.
        try { GuardEngine.relayPublicKey(ctx) } catch (_: SecurityException) { ctx.noBackupFilesDir.listFiles()?.forEach { it.delete() } }
        CloudRelay.disconnect(); GuardEngine.parentRelayReadySince = 0L; finished.clear()
        GuardEngine.READ_READY_MS = 600L; GuardEngine.READ_QUIET_MS = 400L; ParentAlertService.JOB_WAIT_MS = 20_000L
    }

    @After fun stop() {
        CloudRelay.disconnect(); relay?.server?.shutdown(); CloudRelay.endpoint = BuildConfig.RELAY_BASE_URL
        GuardEngine.READ_READY_MS = 10_000L; GuardEngine.READ_QUIET_MS = 5_000L; GuardEngine.READ_BUSY_MS = 10 * 60_000L; ParentAlertService.JOB_WAIT_MS = 60_000L
    }

    // ---------------- helpers ----------------
    private fun startRelay() = FakeRelay().also { relay = it; it.server.start(); CloudRelay.endpoint = it.url }
    private fun noNetwork() { CloudRelay.endpoint = "http://localhost:1/"; ParentAlertService.JOB_WAIT_MS = 800L }
    /** The connection back-off of an earlier failure is not what these tests are about. */
    private fun forgetBackOff() {
        val file = ctx.getSharedPreferences("ig_guard_prefs", Context.MODE_PRIVATE); val editor = file.edit()
        file.all.keys.filter { it.startsWith("relay_cooldown_") }.forEach { editor.remove(it) }; editor.commit()
    }
    private fun lastReport(minutesAgo: Long) = GuardEngine.recordChildHeartbeatOnParent(ctx, "old heartbeat", System.currentTimeMillis() - minutesAgo * 60_000L)
    private fun missingAlerts() = GuardEngine.getParentAlerts(ctx).count { it.optString("reason") == "tamper_attempt" }
    private fun shown() = shadowOf(notifications).allNotifications.filter { it.tickerText == null && it.extras.getCharSequence(Notification.EXTRA_TITLE) != null }
    private fun words(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TITLE).toString() + "\n" + n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
    private fun ownPhoneNotices() = shown().filter { words(it).contains("This phone cannot reach") }
    private fun params() = Shadow.newInstanceOf(JobParameters::class.java).also { ReflectionHelpers.setField(it, "jobId", ArchiveMaintenance.PARENT_POLL_ID) }
    private fun until(what: String, seconds: Long = 30, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (!condition()) { assertTrue(what, System.nanoTime() < end); shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(20) }
    }
    /** One run of the background job, up to jobFinished. */
    private fun runJob() = runJobOnce {}
    private fun runJobOnce(ownWork: () -> Unit) {
        finished.clear()
        val job = Robolectric.buildService(ArchiveMaintenanceJob::class.java).create()
        try { assertTrue(job.get().onStartJob(params())); ownWork(); until("the job finishes") { finished.isNotEmpty() } } finally { job.destroy() }
        assertEquals(listOf(ArchiveMaintenance.PARENT_POLL_ID), finished.toList())
    }
    /** A signed status report of the paired child, waiting at the relay. */
    private fun waitingReport(relay: FakeRelay, minutesAgo: Long) {
        prefs.edit().putString("pinned_child_key", FamilySecurity.canonicalKeyText(kid.publicKey)).putBoolean("family_qr_only", true).commit()
        val id = UUID.randomUUID().toString(); val token = GuardEngine.getOrCreateFamilyToken(ctx)
        val report = JSONObject().put("type", "alert").put("event_id", id).put("capture_source", "app_or_visible_screen").put("reason", "heartbeat_ok")
            .put("sender", "子女手機定時回報").put("text", "裝置 運作中").put("ts_ms", System.currentTimeMillis() - minutesAgo * 60_000L).put("time", "x")
            .put("trusted_csv", "").put("child_self_handle", "").put("waiting", "00").put("oldest_min", "0000").put("expired", "0")
        val frame = ChildRecords.wrapForParent(report.toString(), id, GuardEngine.relayPublicKey(ctx), kid.publicKey, { FamilySecurity.signBytes(it, kid.privateKey) }, true)
        val room = relay.room(FamilyRelay.room(GuardEngine.relayPublicKey(ctx), GuardEngine.getChannelTopic(ctx)))
        synchronized(relay) { room.inbox.getValue("parent")["p2" + (id + id).replace("-", "").take(64)] = GuardEngine.encryptPayload(token, frame.toString()) }
    }

    // ---------------- the job stays scheduled ----------------
    @Test fun theDataSyncTimeoutStopsTheServiceTellsTheParentAndLeavesThe15MinuteJobPolling() {
        val service = Robolectric.buildService(ParentAlertService::class.java).create().startCommand(0, 1)
        service.get().onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
        assertTrue(shadowOf(service.get()).isForegroundStopped)
        val job = jobs.getPendingJob(ArchiveMaintenance.PARENT_POLL_ID)!!
        assertEquals(ArchiveMaintenanceJob::class.java.name, job.service.className)
        assertTrue(job.isPeriodic); assertEquals(15 * 60_000L, job.intervalMillis); assertTrue(job.isPersisted)
        val notice = shadowOf(notifications).allNotifications.single(); val words = words(notice)
        assertTrue(words, words.startsWith("Convoy · ") && words.contains("延遲數小時") && words.contains("by hours while the phone is idle"))
        assertTrue("Traditional Chinese first", words.indexOf("延遲數小時") < words.indexOf("by hours"))
        assertFalse("no promise in minutes", words.contains("分鐘") || words.contains("minute"))
        assertEquals("ig_guard_alerts", notice.channelId)
        service.destroy()
        ArchiveMaintenance.schedule(ctx)
        assertNotNull("routine scheduling keeps the parent's poll", jobs.getPendingJob(ArchiveMaintenance.PARENT_POLL_ID))
        GuardEngine.setRole(ctx, "child"); ArchiveMaintenance.schedule(ctx)
        assertNull(jobs.getPendingJob(ArchiveMaintenance.PARENT_POLL_ID))
    }

    @Test fun aParentPhoneKeepsAPersistedPollFromTheFirstSchedulingOn() {
        jobs.cancelAll(); ArchiveMaintenance.schedule(ctx)
        val job = jobs.getPendingJob(ArchiveMaintenance.PARENT_POLL_ID)
        assertNotNull(job); assertTrue(job!!.isPersisted); assertTrue(job.isPeriodic)
        ArchiveMaintenance.schedule(ctx)
        assertSame("scheduling again does not postpone it", job, jobs.getPendingJob(ArchiveMaintenance.PARENT_POLL_ID))
        assertEquals(android.app.job.JobInfo.NETWORK_TYPE_ANY, job.networkType)
        // The job of an earlier version has no network condition: it is replaced.
        jobs.schedule(android.app.job.JobInfo.Builder(ArchiveMaintenance.PARENT_POLL_ID, job.service).setPeriodic(15 * 60_000L).setPersisted(true).build())
        ArchiveMaintenance.schedule(ctx); assertEquals(android.app.job.JobInfo.NETWORK_TYPE_ANY, jobs.getPendingJob(ArchiveMaintenance.PARENT_POLL_ID)!!.networkType)
    }

    @Test fun openingTheAppStartsTheServiceAndTheJobStaysScheduledBesideIt() {
        jobs.cancelAll()
        val app = Robolectric.buildActivity(MainActivity::class.java).setup()
        assertEquals(ParentAlertService::class.java.name, shadowOf(ctx).nextStartedService.component!!.className)
        app.pause().stop().destroy()
        val service = Robolectric.buildService(ParentAlertService::class.java).create().startCommand(0, 1)
        assertNotNull("only the job survives a restart of the phone", jobs.getPendingJob(ArchiveMaintenance.PARENT_POLL_ID))
        service.destroy()
    }

    @Test @Config(shadows = [RefusedStart::class]) fun aRefusedForegroundStartStopsTheServiceQuietlyAndTheJobStays() {
        ArchiveMaintenance.schedule(ctx)
        val service = Robolectric.buildService(ParentAlertService::class.java).create()
        assertEquals(Service.START_NOT_STICKY, service.get().onStartCommand(null, 0, 1))
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
        assertNotNull(jobs.getPendingJob(ArchiveMaintenance.PARENT_POLL_ID))
        service.destroy()
    }

    // ---------------- the check runs after reading ----------------
    @Test fun theJobAloneReportsASilentChildOnceWithinOneRun() {
        startRelay(); lastReport(101)
        runJob()
        assertEquals(1, missingAlerts()); assertTrue(ownPhoneNotices().isEmpty())
        runJob()
        assertEquals("not again in the next run", 1, missingAlerts())
    }

    @Test fun reportsWaitingAtTheRelayAreReadBeforeTheCheck() {
        val relay = startRelay(); lastReport(9 * 60)
        for (hour in 8 downTo 1) waitingReport(relay, hour * 60L)
        waitingReport(relay, 5)
        runJob()
        assertFalse("the waiting reports were read", GuardEngine.isChildHeartbeatOverdue(ctx))
        assertEquals(0, missingAlerts())
        assertTrue(ownPhoneNotices().isEmpty())
    }

    @Test fun theServiceReadsTheWaitingReportsFirstToo() {
        val relay = startRelay(); lastReport(9 * 60); waitingReport(relay, 5)
        val service = Robolectric.buildService(ParentAlertService::class.java).create().startCommand(0, 1)
        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("not before the connection", 0, missingAlerts())
            until("the report is read") { !GuardEngine.isChildHeartbeatOverdue(ctx) }
            Thread.sleep(GuardEngine.READ_READY_MS); shadowOf(Looper.getMainLooper()).idleFor(61, TimeUnit.SECONDS)
            assertEquals(0, missingAlerts())
        } finally { service.destroy() }
    }

    /** A connection from before the report was due may be dead while it still looks ready: only a new one proves that nothing waits. */
    @Test fun aConnectionOlderThanTheMissingReportIsReplacedBeforeTheCheck() {
        val relay = startRelay(); GuardEngine.READ_BUSY_MS = 600L
        val service = Robolectric.buildService(ParentAlertService::class.java).create().startCommand(0, 1)
        try {
            until("connected") { GuardEngine.parentRelayReadySince != 0L }
            Thread.sleep(700)
            GuardEngine.parentRelayReadySince = System.currentTimeMillis() - 3 * 60 * 60_000L
            lastReport(101); waitingReport(relay, 5)
            runJob()
            assertFalse(GuardEngine.isChildHeartbeatOverdue(ctx)); assertEquals(0, missingAlerts())
        } finally { service.destroy() }
    }

    @Test fun aStreamThatNeverGoesQuietCannotHoldTheAlertBack() {
        startRelay(); lastReport(101); GuardEngine.READ_QUIET_MS = 600_000L; GuardEngine.READ_BUSY_MS = 1_200L
        runJob()
        assertEquals(1, missingAlerts())
    }

    @Test fun aBusyDatabaseDelaysTheAlertInsteadOfUsingItUp() {
        startRelay(); lastReport(101); runJobOnce {
            val busy = FamilyEvidence(ctx); val db = busy.writableDatabase
            db.beginTransaction()
            try { until("the check meets the busy database") { prefs.getBoolean("parent_hb_missing_alerted", false) }; Thread.sleep(4_000) }
            finally { db.endTransaction(); busy.close() }
        }
        assertEquals(1, missingAlerts())
    }

    // ---------------- this phone is the one without a connection ----------------
    @Test fun withoutAConnectionTheJobSaysThatThisPhoneIsOfflineOncePerOutage() {
        noNetwork(); lastReport(101)
        runJob()
        assertEquals("nothing is said about the child", 0, missingAlerts())
        assertTrue(GuardEngine.getParentAlerts(ctx).isEmpty())
        val text = words(ownPhoneNotices().single())
        assertTrue(text, text.contains("這部手機暫時未能連接") && text.indexOf("這部手機") < text.indexOf("so reports from the child phone may be waiting"))
        assertEquals(1, shown().size)
        notifications.cancelAll(); forgetBackOff(); runJob()
        assertTrue("once per outage", shown().isEmpty())
        // Connected again: the marker goes, and the child that is really silent is reported.
        val relay = startRelay(); forgetBackOff(); ParentAlertService.JOB_WAIT_MS = 20_000L; runJob()
        assertEquals(1, missingAlerts())
        // The next outage is told again, and its notice goes with it.
        relay.server.shutdown(); this.relay = null; noNetwork(); forgetBackOff(); runJob()
        assertEquals(1, ownPhoneNotices().size)
        startRelay(); forgetBackOff(); ParentAlertService.JOB_WAIT_MS = 20_000L; runJob()
        assertTrue("cleared when connected", ownPhoneNotices().isEmpty())
        assertEquals("still one", 1, missingAlerts())
    }

    @Test fun offlineWithoutAnOverdueReportSaysNothing() {
        noNetwork(); lastReport(30)
        runJob()
        assertTrue(shown().isEmpty()); assertEquals(0, missingAlerts())
    }

    @Test fun theServiceWaitsAboutTenMinutesBeforeSayingItCannotConnect() {
        noNetwork(); lastReport(101)
        val service = Robolectric.buildService(ParentAlertService::class.java).create().startCommand(0, 1)
        try {
            shadowOf(Looper.getMainLooper()).idleFor(9, TimeUnit.MINUTES)
            assertTrue(ownPhoneNotices().isEmpty())
            shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.MINUTES)
            assertEquals(1, ownPhoneNotices().size); assertEquals(0, missingAlerts())
        } finally { service.destroy() }
    }

    @Test fun besideTheServiceTheJobLeavesTheOfflineNoticeToIt() {
        noNetwork(); lastReport(101)
        val service = Robolectric.buildService(ParentAlertService::class.java).create().startCommand(0, 1)
        try { runJob(); assertTrue("a short outage", ownPhoneNotices().isEmpty()) } finally { service.destroy() }
    }

    @Test fun aReportThatBecomesOverdueDuringTheRunIsStillCheckedInThatRun() {
        startRelay(); GuardEngine.READ_READY_MS = 2_500L
        GuardEngine.recordChildHeartbeatOnParent(ctx, "old heartbeat", System.currentTimeMillis() - 100 * 60_000L + 2_000L)
        runJobOnce { until("connected before the report is overdue") { GuardEngine.parentRelayReadySince != 0L }; assertFalse(GuardEngine.isChildHeartbeatOverdue(ctx)) }
        assertEquals(1, missingAlerts())
    }

    // ---------------- the job always ends ----------------
    @Test fun theJobEndsWhenTheRelayNeverAnswers() {
        val silent = MockWebServer(); silent.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)); silent.start()
        try {
            CloudRelay.endpoint = silent.url("/").toString(); ParentAlertService.JOB_WAIT_MS = 1_000L; lastReport(101)
            val began = System.nanoTime(); runJob()
            assertTrue("it waited for the relay", System.nanoTime() - began >= 900_000_000L)
            assertEquals(0, missingAlerts()); assertEquals(1, ownPhoneNotices().size)
        } finally { silent.shutdown() }
    }

    @Test fun aStoppedJobEndsItsWorkerAtOnceAndSaysNothing() {
        noNetwork(); ParentAlertService.JOB_WAIT_MS = 60_000L; lastReport(101)
        fun workers() = Thread.getAllStackTraces().keys.filter { it.name == "Archive maintenance" && it.isAlive }
        until("no earlier worker") { workers().isEmpty() }
        val job = Robolectric.buildService(ArchiveMaintenanceJob::class.java).create()
        try {
            val params = params(); assertTrue(job.get().onStartJob(params)); Thread.sleep(300)
            assertEquals("still waiting for the relay", 1, workers().size)
            assertTrue(job.get().onStopJob(params))
            until("the worker ends", 5) { workers().isEmpty() }
        } finally { job.destroy() }
        assertTrue(finished.isEmpty()); assertTrue(shown().isEmpty()); assertEquals(0, missingAlerts())
    }

    // ---------------- both at once ----------------
    @Test fun twoChecksAtTheSameMomentGiveOneAlert() {
        repeat(60) { round ->
            prefs.edit().putBoolean("parent_hb_missing_alerted", false).putLong("parent_last_child_hb_ms", System.currentTimeMillis() - 101 * 60_000L).commit()
            val start = CyclicBarrier(4); val fired = AtomicInteger()
            List(4) { Thread { start.await(); if (GuardEngine.shouldFireHeartbeatMissingAlert(ctx)) fired.incrementAndGet() }.apply { start() } }.forEach { it.join() }
            assertEquals("round $round", 1, fired.get())
        }
    }

    @Test fun theServiceAndTheJobTogetherReportASilentChildOnce() {
        startRelay(); lastReport(101)
        val service = Robolectric.buildService(ParentAlertService::class.java).create().startCommand(0, 1)
        val job = Robolectric.buildService(ArchiveMaintenanceJob::class.java).create()
        try {
            assertTrue(job.get().onStartJob(params()))
            until("the job finishes") { shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.SECONDS); finished.isNotEmpty() }
            shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.MINUTES)
            assertEquals(1, missingAlerts())
        } finally { job.destroy(); service.destroy() }
    }
}
