package app.family.igguard

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.NotificationManager
import android.content.ComponentName
import android.view.accessibility.AccessibilityManager
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** Setup asks for the notification permission, and a phone without it says that it is paused on both sides. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NoticePermissionTest : UploadTestBase() {
    private val post = "android.permission.POST_NOTIFICATIONS"
    private val nm get() = ctx.getSystemService(NotificationManager::class.java)
    private fun allow(on: Boolean) { if (on) shadowOf(ctx).grantPermissions(post) else shadowOf(ctx).denyPermissions(post); shadowOf(nm).setNotificationsEnabled(on) }
    private fun asked(a: MainActivity) = shadowOf(a).lastRequestedPermission?.requestedPermissions?.toList()
    private fun call(a: MainActivity, name: String) = MainActivity::class.java.declaredMethods.first { it.name == name && it.parameterCount == 0 }.apply { isAccessible = true }.invoke(a)
    private fun header(a: MainActivity) = (MainActivity::class.java.getDeclaredField("statusText").apply { isAccessible = true }.get(a) as android.widget.TextView).text.toString()
    private fun tags(a: MainActivity) = UiSupport.all(UiSupport.current(a)).mapNotNull { it.tag as? String }
    private fun screen(block: (MainActivity) -> Unit) { val c = Robolectric.buildActivity(MainActivity::class.java).setup(); try { idle(); block(c.get()) } finally { c.pause().stop().destroy() } }
    private fun pauseAlerts() = outbox().filter { it.optString("text") == GuardEngine.NOTICE_PAUSE_ALERT }
    @Before fun english() { TestKeyStore.privateKeys.clear(); TestKeyStore.certificates.clear(); TestKeyStore.failEcGeneration = false; Lang.choose(ctx, "en"); allow(false); GuardEngine.captureServicesAvailable = true }
    @After fun back() { Lang.choose(ctx, "auto"); GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES; GuardEngine.cpNotifConnected = false; GuardEngine.cpAccConnected = false }

    @Test fun pairingAsksOnceAndNeverOpensAndroidSettingsByItself() {
        GuardEngine.setRole(ctx, "unconfigured")
        screen { a ->
            assertNull(asked(a))
            assertTrue(GuardEngine.applyPairing(ctx, FamilySecurity.Invite("00112233445566778899aabbccddeeff", FamilySecurity.passwordVerifier(QrPairing.PASSWORD), FamilySecurity.newSigningIdentity().publicKey)))
            call(a, "finishPairing"); idle()
            assertEquals(listOf(post), asked(a))
            val settings = generateSequence { shadowOf(a).nextStartedActivity }.toList(); call(a, "askForNoticePermissionOnce")
            assertNull("asked before: only a tap opens settings", shadowOf(a).nextStartedActivity); assertTrue(settings.none { it.action == android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS })
        }
    }
    @Test fun anUpdatedChildPhoneIsAskedWhenConvoyOpens() = screen { a -> assertEquals(listOf(post), asked(a)) }
    @Test fun aPhoneThatMayShowTheNoticeIsNotAsked() { allow(true); screen { a -> assertNull(asked(a)) } }
    @Test fun withoutTheNoticeTheChildScreenSaysPausedAndTheParentIsNotToldThatProtectionIsOn() {
        prefs.edit().putBoolean("sent_setup_ok", false).commit()
        shadowOf(nm).setNotificationListenerAccessGranted(ComponentName(ctx, IgNotificationListener::class.java), true)
        val info = AccessibilityServiceInfo(); ReflectionHelpers.setField(info, "mComponentName", ComponentName(ctx, IgAccessibilityService::class.java))
        shadowOf(ctx.getSystemService(AccessibilityManager::class.java)).setEnabledAccessibilityServiceList(listOf(info))
        GuardEngine.cpNotifConnected = true; GuardEngine.cpAccConnected = true
        screen { a ->
            UiSupport.nav(a, "overview"); idle()
            assertTrue("child_notice_paused" in tags(a)); assertTrue("child_allow_notice" in tags(a))
            assertFalse(UiSupport.texts(UiSupport.current(a)).contains("Your protection is ready"))
            assertTrue(header(a), header(a).startsWith(GuardEngine.NOTICE_OFF_STATUS))
            assertTrue(outbox().none { it.optString("reason") == "pairing_verified" })
        }
        allow(true)
        screen { a ->
            UiSupport.nav(a, "overview"); idle()
            assertFalse("child_notice_paused" in tags(a)); assertTrue(UiSupport.texts(UiSupport.current(a)).contains("Your protection is ready"))
            assertEquals(1, outbox().count { it.optString("reason") == "pairing_verified" })
        }
    }
    /** The ten minutes in which the child may still answer Android's question have passed. */
    private fun afterTheGrace() { ArchiveMaintenance.backgroundTick(ctx); prefs.edit().putLong("notice_pause_since_ms", System.currentTimeMillis() - 11 * 60_000L).commit() }
    private fun answer(a: MainActivity, granted: Boolean) { allow(granted)
        a.onRequestPermissionsResult(101, arrayOf(post), intArrayOf(if (granted) android.content.pm.PackageManager.PERMISSION_GRANTED else android.content.pm.PackageManager.PERMISSION_DENIED)) }
    @Test fun theParentIsNotAlertedWhileAndroidsQuestionIsStillOpen() = screen { a ->
        assertEquals(listOf(post), asked(a)); repeat(2) { ArchiveMaintenance.backgroundTick(ctx) }
        a.onRequestPermissionsResult(101, emptyArray(), IntArray(0)); idle()   // interrupted, not answered
        assertTrue(pauseAlerts().isEmpty()); assertTrue(outbox().none { it.optString("text").endsWith(GuardEngine.NOTICE_OFF_MARK) })
        answer(a, true); ArchiveMaintenance.backgroundTick(ctx); assertTrue("allowed: never an alert", pauseAlerts().isEmpty())
    }
    @Test fun anAnswerIsReportedAtOnce() = screen { a ->
        answer(a, false); assertEquals(1, pauseAlerts().size); assertEquals(1, outbox().count { it.optString("text").endsWith(GuardEngine.NOTICE_OFF_MARK) })
        answer(a, true); assertFalse("the clearing report is sent without the background job", outbox().last { it.optString("text").contains("Convoy 運作中") }.getString("text").endsWith(GuardEngine.NOTICE_OFF_MARK))
        assertEquals(1, pauseAlerts().size)
    }
    @Test fun theParentGetsOneAlertPerPauseAndAHeartbeatOnEachChange() {
        afterTheGrace(); assertTrue(pauseAlerts().isEmpty()); repeat(3) { ArchiveMaintenance.backgroundTick(ctx) }
        val alert = pauseAlerts().single(); assertEquals("tamper_attempt", alert.getString("reason"))
        fun marked() = outbox().filter { it.optString("text").contains("Convoy 運作中") }.map { it.getString("text").endsWith(GuardEngine.NOTICE_OFF_MARK) }
        assertEquals(listOf(true), marked())
        allow(true); repeat(2) { ArchiveMaintenance.backgroundTick(ctx) }
        assertEquals(1, pauseAlerts().size); assertEquals(listOf(true, false), marked())
        allow(false); afterTheGrace(); ArchiveMaintenance.backgroundTick(ctx); assertEquals(2, pauseAlerts().size)
    }
    @Test fun aPhoneThatStoppedCollectionStaysSilent() {
        GuardEngine.withdrawCollection(ctx); val before = outbox().size
        ArchiveMaintenance.backgroundTick(ctx); assertEquals(before, outbox().size)
    }
    @Test fun theParentReadsTheNoticeMarkOnlyAtTheEndAndNeverShowsItRaw() {
        val now = System.currentTimeMillis()
        for ((i, mark) in listOf(GuardEngine.NOTICE_OFF_MARK, GuardEngine.NOTICE_OFF_UPLOAD_MARK, GuardEngine.NOTICE_OFF_MARK + GuardEngine.CAPTURE_HELD_MARK).withIndex()) {
            GuardEngine.recordChildHeartbeatOnParent(ctx, "summary$mark", now - 1000 + i)
            assertTrue(GuardEngine.isChildPausedByNotice(ctx)); assertTrue(GuardEngine.getLastChildHeartbeatInfo(ctx).endsWith("summary"))
        }
        GuardEngine.recordChildHeartbeatOnParent(ctx, GuardEngine.NOTICE_OFF_MARK + " summary", now - 10); assertFalse(GuardEngine.isChildPausedByNotice(ctx))
    }
}
