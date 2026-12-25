package app.family.igguard

import android.app.Application
import android.os.Looper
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
import org.robolectric.shadows.ShadowDialog
import java.util.UUID

/** A child who stopped capture and sending still receives the parent's release and key update, and sends no record while doing so. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class StoppedChildReleaseTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val token get() = GuardEngine.getOrCreateFamilyToken(ctx)
    private val parent = FamilySecurity.newSigningIdentity()
    private lateinit var relay: FakeRelay
    private lateinit var room: FakeRelay.Room
    @Before fun reset() {
        prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db"); Lang.choose(ctx, "zh")
        relay = FakeRelay(); relay.server.start(); CloudRelay.endpoint = relay.url; CloudRelay.STOPPED_CHECK_MS = 0L
        val r = QrPairing.pairChild(ctx, parent)
        room = synchronized(relay) { relay.room(FamilyRelay.room(parent.publicKey, GuardEngine.getChannelTopic(ctx))).apply { registered = true; childKey = r.childKey.trimEnd('=') } }
        GuardEngine.withdrawCollection(ctx); assertTrue(GuardEngine.captureStoppedHere(ctx)); CloudRelay.disconnect()
        synchronized(relay) { room.published.clear() }
    }
    @After fun stop() { CloudRelay.disconnect(); idle(); CloudRelay.endpoint = BuildConfig.RELAY_BASE_URL; CloudRelay.STOPPED_CHECK_MS = 14 * 60_000L; CloudRelay.STOPPED_OPEN_MS = 30_000L; relay.server.shutdown() }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun waitFor(what: String, done: () -> Boolean) { val end = System.currentTimeMillis() + 30_000; while (System.currentTimeMillis() < end) { idle(); if (done()) return; Thread.sleep(50) }; fail("timed out: $what") }
    private fun command(type: String, more: JSONObject.() -> Unit = {}) = FamilySecurity.signCommand(JSONObject().put("type", type).put("scope", GuardEngine.getChannelTopic(ctx))
        .put("command_id", UUID.randomUUID().toString()).put("ts_ms", System.currentTimeMillis()).apply(more), parent.privateKey)
    private fun holds(command: JSONObject, order: Int = 0) = synchronized(relay) { room.inbox.getValue("child")["c0" + "%064x".format(order)] = GuardEngine.encryptPayload(token, command.toString()) }
    private fun waiting() = synchronized(relay) { room.inbox.getValue("child").size }
    private fun sent() = synchronized(relay) { relay.rooms.values.flatMap { it.published }.filter { it.first == "child" } }

    @Test fun theReleaseArrivesAlsoBehindManyOtherCommandsAndNothingIsSent() {
        // Something waits on this phone from before: it must not leave with the check.
        for (n in 0..9) holds(command("sync_trusted") { put("trusted_csv", "friend_$n") }, n)
        holds(command("remote_reset_child") { put("new_token", UUID.randomUUID().toString()).put("new_pin", FamilySecurity.passwordVerifier(QrPairing.PASSWORD)) }, 50)
        ArchiveMaintenance.backgroundTick(ctx)
        waitFor("the release") { GuardEngine.getRole(ctx) == "unconfigured" }
        assertEquals("", prefs.getString("trusted_csv", "")); assertEquals(emptyList<Any>(), sent())
    }
    @Test fun theKeyUpdateWithANewPasswordArrivesAndCaptureStaysStopped() {
        val next = UUID.randomUUID().toString()
        holds(command("key_rotated") { put("new_token", next).put("new_pin", FamilySecurity.passwordVerifier("ChosenAfter417!")) })
        GuardEngine.pollChannelOnce(ctx); waitFor("the key update") { token == next }
        assertTrue(GuardEngine.verifyParentPassword(ctx, "ChosenAfter417!")); assertTrue(GuardEngine.captureStoppedHere(ctx)); assertFalse(GuardEngine.transferAllowed(ctx)); assertEquals(emptyList<Any>(), sent())
    }
    @Test fun otherCommandsStayOnTheRelayUntilTheChildStartsAgain() {
        holds(command("sync_trusted") { put("trusted_csv", "friend_one") })
        GuardEngine.pollChannelOnce(ctx); waitFor("a connection") { synchronized(relay) { room.sockets["child"] != null } }; Thread.sleep(500); idle()
        assertEquals(1, waiting()); assertEquals("", prefs.getString("trusted_csv", ""))
        GuardEngine.sendAlertFromChild(ctx, "heartbeat_ok", "x", "running", bypassDedupe = true); assertEquals(emptyList<Any>(), sent())
        GuardEngine.resumeCollection(ctx); GuardEngine.pollChannelOnce(ctx); waitFor("the friend list") { prefs.getString("trusted_csv", "") == "friend_one" }
    }
    @Test fun theConnectionIsShortAndNotRepeatedAtOnce() {
        CloudRelay.STOPPED_CHECK_MS = 14 * 60_000L; CloudRelay.STOPPED_OPEN_MS = 300L
        GuardEngine.pollChannelOnce(ctx); waitFor("a connection") { relay.server.requestCount == 1 }
        waitFor("its end") { synchronized(relay) { room.sockets["child"] == null } }
        repeat(3) { GuardEngine.pollChannelOnce(ctx) }; Thread.sleep(700); idle(); assertEquals(1, relay.server.requestCount)
    }
    @Test fun theStopPageAndTheNoticeSaySo() {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get()
        try {
            val theme = MainActivity::class.java.declaredMethods.first { it.name == "themeColors" && it.parameterCount == 1 }.apply { isAccessible = true }.invoke(a, true)
            MainActivity::class.java.declaredMethods.first { it.name == "showCapturePrivacy" }.apply { isAccessible = true }.invoke(a, theme); idle()
            assertTrue(UiSupport.all(ShadowDialog.getLatestDialog().window!!.decorView).any { it.tag == "stopped_checks" })
            val notice = shadowOf(ctx.getSystemService(android.app.NotificationManager::class.java)).getNotification(7001)
            assertTrue(notice.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString().contains("解除配對"))
        } finally { c.pause().stop().destroy() }
    }
}
