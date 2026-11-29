package app.family.igguard

import android.app.Notification
import android.app.NotificationManager
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.content.Context
import android.content.pm.ServiceInfo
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ParentServiceTimeoutTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val jobs get() = ctx.getSystemService(JobScheduler::class.java)

    @Before fun reset() {
        ParentUiAuthFixture.autoApprove = true
        LocalVault.preferences(ctx).edit().clear().commit(); ctx.deleteDatabase("family_evidence.db")
        ctx.getSharedPreferences("ig_guard_consent", Context.MODE_PRIVATE).edit().clear().commit()
        AppConsent.accept(ctx, AppConsent.acknowledgments)
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, "ParentPrivate928!")
    }

    @Test fun theDataSyncTimeoutStopsTheServiceTellsTheParentAndLeavesThe15MinuteJobPolling() {
        val service = Robolectric.buildService(ParentAlertService::class.java).create().startCommand(0, 1)
        assertNull(jobs.getPendingJob(ArchiveMaintenance.PARENT_POLL_ID))
        service.get().onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
        assertTrue(shadowOf(service.get()).isForegroundStopped)
        val job = jobs.getPendingJob(ArchiveMaintenance.PARENT_POLL_ID)!!
        assertEquals(ArchiveMaintenanceJob::class.java.name, job.service.className)
        assertTrue(job.isPeriodic); assertEquals(15 * 60_000L, job.intervalMillis); assertTrue(job.isPersisted)
        val notice = shadowOf(ctx.getSystemService(NotificationManager::class.java)).allNotifications.single()
        val words = notice.extras.getCharSequence(Notification.EXTRA_TITLE).toString() + notice.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
        assertTrue(words, words.startsWith("Convoy · ") && words.contains("15 分鐘") && words.contains("15 minutes"))
        assertTrue("Traditional Chinese first", words.indexOf("15 分鐘") < words.indexOf("15 minutes"))
        service.destroy()
        ArchiveMaintenance.schedule(ctx)
        assertNotNull("routine scheduling keeps the parent's poll", jobs.getPendingJob(ArchiveMaintenance.PARENT_POLL_ID))
        GuardEngine.setRole(ctx, "child"); ArchiveMaintenance.schedule(ctx)
        assertNull(jobs.getPendingJob(ArchiveMaintenance.PARENT_POLL_ID))
    }

    @Test fun theJobRunsTheParentRelayCheckWhileTheServiceIsStopped() {
        GuardEngine.recordChildHeartbeatOnParent(ctx, "old heartbeat", System.currentTimeMillis() - 101 * 60_000L)
        val job = Robolectric.buildService(ArchiveMaintenanceJob::class.java).create()
        try {
            val params = Shadow.newInstanceOf(JobParameters::class.java); ReflectionHelpers.setField(params, "jobId", ArchiveMaintenance.PARENT_POLL_ID)
            assertTrue(job.get().onStartJob(params))
            val deadline = System.nanoTime() + 10_000_000_000L
            while (GuardEngine.getParentAlerts(ctx).none { it.optString("reason") == "tamper_attempt" } && System.nanoTime() < deadline) Thread.sleep(25)
        } finally { job.destroy() }
        assertTrue(GuardEngine.getParentAlerts(ctx).any { it.optString("reason") == "tamper_attempt" })
    }

    @Test fun openingTheAppStartsTheServiceAgainAndTheServiceRetiresTheJob() {
        ArchiveMaintenance.scheduleParentPoll(ctx)
        val app = Robolectric.buildActivity(MainActivity::class.java).setup()
        assertEquals(ParentAlertService::class.java.name, shadowOf(ctx).nextStartedService.component!!.className)
        app.pause().stop().destroy()
        val service = Robolectric.buildService(ParentAlertService::class.java).create().startCommand(0, 1)
        assertNull(jobs.getPendingJob(ArchiveMaintenance.PARENT_POLL_ID))
        service.destroy()
    }
}
