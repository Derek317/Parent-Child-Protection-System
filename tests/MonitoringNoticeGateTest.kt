package app.family.igguard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Person
import android.service.notification.StatusBarNotification
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MonitoringNoticeGateTest : UploadTestBase() {
    private val nm get() = ctx.getSystemService(NotificationManager::class.java)
    private fun post(id: Int, text: String) {
        val me = Person.Builder().setName("child").build()
        val style = Notification.MessagingStyle(me).setConversationTitle("stranger").addMessage(text, System.currentTimeMillis() + id, Person.Builder().setName("stranger").build())
        val n = Notification.Builder(ctx, "test").setSmallIcon(android.R.drawable.ic_lock_idle_lock).setStyle(style).build()
        val c = Robolectric.buildService(IgNotificationListener::class.java).create()
        try { c.get().onNotificationPosted(StatusBarNotification("com.instagram.android", "com.instagram.android", id, null, 0, 0, 0, n, android.os.UserHandle.getUserHandleForUid(0), System.currentTimeMillis())) } finally { c.destroy() }
    }
    private fun captured() = outbox().filter { it.optString("type") == "captured_message" }
    private fun alerts() = outbox().filter { it.optString("type") == "alert" && it.optString("reason") == "stranger_message" }
    private fun observation() = CapturedText("stranger", "hello there", "incoming", "stranger", "", "notification", System.currentTimeMillis(), "k1")

    @Test fun captureRunsWhileTheNoticeCanShow() {
        assertTrue(GuardEngine.monitoringNoticeAllowed(ctx))
        post(1, "hello there"); assertEquals(1, captured().size)
    }
    @Test fun appNotificationsOffStopsEveryCaptureEntryPoint() {
        shadowOf(nm).setNotificationsEnabled(false)
        assertFalse(GuardEngine.monitoringNoticeAllowed(ctx))
        post(2, "hello there")
        assertTrue(GuardEngine.captureMessages(ctx, listOf(observation())).isEmpty())
        assertTrue(captured().isEmpty())
    }
    @Test fun aBlockedNoticeChannelStopsCapture() {
        nm.createNotificationChannel(NotificationChannel("child_disclosure", "x", NotificationManager.IMPORTANCE_NONE))
        assertFalse(GuardEngine.monitoringNoticeAllowed(ctx))
        post(3, "hello there"); assertTrue(captured().isEmpty())
    }
    @Test fun alertOnlyModeIsGatedToo() {
        prefs.edit().remove("capture_local_ack_id").commit(); assertFalse(GuardEngine.fullCaptureEnabled(ctx))
        post(4, "first ordinary hello"); assertEquals(1, alerts().size)
        shadowOf(nm).setNotificationsEnabled(false)
        post(5, "second ordinary hello"); assertEquals(1, alerts().size)
    }
    @Test fun heartbeatsContinueAndTellTheParentWithoutContent() {
        GuardEngine.checkAndSendChildHeartbeatIfDue(ctx, force = true)
        assertFalse(heartbeats().single().getString("text").contains(GuardEngine.NOTICE_OFF_MARK))
        shadowOf(nm).setNotificationsEnabled(false)
        GuardEngine.checkAndSendChildHeartbeatIfDue(ctx, force = true)
        assertEquals(2, heartbeats().size)
        assertTrue(heartbeats().any { it.getString("text").contains(GuardEngine.noticeOffMark(ctx)) })
    }
    @Test fun manualUploadHeartbeatTellsTheParentAnalysisAndSendingArePaused() {
        activate(ScoresMethod.UPLOAD); shadowOf(nm).setNotificationsEnabled(false)
        GuardEngine.checkAndSendChildHeartbeatIfDue(ctx, force = true)
        val text = heartbeats().single().getString("text")
        assertTrue(text.contains(GuardEngine.NOTICE_OFF_UPLOAD_MARK)); assertFalse(text.contains("擷取"))
    }
    private val noExport = "{ broken".toByteArray()
    private fun importNow() = InstagramImport.run(ctx, java.io.ByteArrayInputStream(noExport), "message_1.json").result
    private fun pending() = ctx.getSystemService(android.app.job.JobScheduler::class.java).getPendingJob(RiskScoringSchedule.PRIMARY_ID)
    private fun scoreReports() = outbox().filter { it.optBoolean("relay_control") }.map { it.getJSONObject("envelope") }.filter { it.optString("type") == "scores_mode_report" }
    @Test fun manualUploadPausesImportScoringAndSendingWhileTheNoticeIsOffAndResumesByItself() {
        activate(ScoresMethod.UPLOAD)
        val now = System.currentTimeMillis()
        FamilyEvidence(ctx).use { db ->
            assertTrue(db.storeRiskMessage(scope, "m1", "k", "friend", "incoming", "x", now, now, 0, now))
            val (thread, seq) = db.riskDueThreads(scope).single()
            assertTrue(db.saveRiskResult(scope, thread, seq, 0.9, null, now, emptySet()))
        }
        RiskScoringSchedule.sync(ctx); assertNotNull(pending())
        assertNotEquals(ImportResult.NOT_ALLOWED, importNow())
        shadowOf(nm).setNotificationsEnabled(false)
        assertFalse(RiskLocal.active(ctx)); assertFalse(InstagramImport.allowed(ctx))
        assertEquals(ImportResult.NOT_ALLOWED, importNow())
        assertTrue(RiskReporter.send(ctx))
        assertTrue(scoreReports().last().getJSONArray("conversations").length() == 0)
        assertFalse(scoreReports().last().getJSONObject("state").getBoolean("active"))
        assertEquals(RiskBatch.Outcome.INACTIVE, RiskBatch.run(ctx, { error("no scorer") }, { false }).outcome)
        GuardEngine.checkAndSendChildHeartbeatIfDue(ctx, force = true)
        assertNull(pending())
        assertTrue(heartbeats().last().getString("text").contains(GuardEngine.NOTICE_OFF_UPLOAD_MARK))
        shadowOf(nm).setNotificationsEnabled(true)
        GuardEngine.checkAndSendChildHeartbeatIfDue(ctx, force = true)
        assertNotNull(pending()); assertTrue(InstagramImport.allowed(ctx))
        assertNotEquals(ImportResult.NOT_ALLOWED, importNow())
        assertFalse(heartbeats().last().getString("text").contains(GuardEngine.NOTICE_OFF_UPLOAD_MARK))
    }
    @Test fun aBlockedNoticeChannelPausesManualUploadToo() {
        activate(ScoresMethod.UPLOAD)
        nm.createNotificationChannel(NotificationChannel("child_disclosure", "x", NotificationManager.IMPORTANCE_NONE))
        assertEquals(ImportResult.NOT_ALLOWED, importNow())
    }
    @Test fun pausingResumingAndWithdrawingStillWorkWhileTheNoticeIsOff() {
        activate(ScoresMethod.UPLOAD); shadowOf(nm).setNotificationsEnabled(false)
        assertTrue(RiskLocal.pause(ctx)); assertTrue(RiskLocal.paused(ctx))
        assertTrue(RiskLocal.resume(ctx)); assertFalse(RiskLocal.paused(ctx))
        assertTrue(RiskLocal.withdraw(ctx)); assertEquals("withdrawn", RiskLocal.consentState(ctx))
    }
    @Test fun stoppingCollectionStillWorksWhileTheNoticeIsOff() {
        activate(ScoresMethod.UPLOAD); shadowOf(nm).setNotificationsEnabled(false)
        GuardEngine.withdrawCollection(ctx)
        assertFalse(GuardEngine.collectionAllowed(ctx))
    }
    private fun permissionTexts(page: String = "permissions"): List<String> {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try { UiSupport.nav(c.get(), page); return UiSupport.texts(UiSupport.current(c.get())) } finally { c.pause().stop().destroy() }
    }
    private fun checkNoticeRow(page: String) {
        assertFalse(permissionTexts(page).contains(GuardEngine.NOTICE_OFF_STATUS))
        shadowOf(nm).setNotificationsEnabled(false)
        assertTrue(permissionTexts(page).contains(GuardEngine.NOTICE_OFF_STATUS))
        shadowOf(nm).setNotificationsEnabled(true)
        activate(ScoresMethod.UPLOAD)
        assertFalse(permissionTexts(page).any { it.contains("分析及傳送已暫停") })
        shadowOf(nm).setNotificationsEnabled(false)
        val shown = permissionTexts(page)
        assertFalse(shown.contains(GuardEngine.NOTICE_OFF_STATUS))
        assertTrue(shown.contains(GuardEngine.noticeOffStatus(ctx))); assertFalse(shown.any { it.contains("擷取已暫停") })
    }
    @Test fun theNoticeRowTellsTheChildCaptureIsPaused() = checkNoticeRow("permissions")
    @Test fun theSettingsNoticeRowTellsTheChildCaptureIsPaused() = checkNoticeRow("settings")
}
