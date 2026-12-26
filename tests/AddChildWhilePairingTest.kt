package app.family.igguard

import android.app.Application
import android.app.Dialog
import android.content.DialogInterface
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
import org.robolectric.shadows.ShadowAlertDialog
import java.util.UUID
import app.family.igguard.ChildPairingState as CS

/** "Add a child" while an accepted pairing still waits for its first report: said first, then that pairing is cancelled, so no phone stays in a family without a parent. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AddChildWhilePairingTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private lateinit var relay: FakeRelay
    private val links = mutableListOf<() -> Unit>()

    @Before fun reset() {
        prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db"); ShadowAlertDialog.reset()
        TestKeyStore.privateKeys.clear(); TestKeyStore.certificates.clear(); ParentUiAuthFixture.autoApprove = true
        relay = FakeRelay(); relay.server.start(); CloudRelay.endpoint = relay.url; CloudRelay.PAIRING_RETRY_MS = 300L
        GuardEngine.forgetLivePairingsForTest()
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD)
        shadowOf(ctx.getSystemService(android.content.Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).setIsDeviceSecure(true)
    }
    @After fun stop() {
        links.forEach { it() }; CloudRelay.disconnect(); idle()
        CloudRelay.endpoint = BuildConfig.RELAY_BASE_URL; CloudRelay.PAIRING_RETRY_MS = 15_000L; relay.server.shutdown()
    }
    private fun until(what: String, condition: () -> Boolean) { val end = System.currentTimeMillis() + 45_000; while (!condition()) { assertTrue(what, System.currentTimeMillis() < end); idle(); Thread.sleep(50) } }
    private fun field(a: MainActivity, name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(a)
    private fun authenticated(a: MainActivity) { MainActivity::class.java.getDeclaredMethod("completeParentAuthentication", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(a, true); awaitArchiveMove() }
    private fun tapAddAChild(a: MainActivity) {
        UiSupport.nav(a, "family"); idle(); ShadowAlertDialog.reset()
        UiSupport.all(UiSupport.current(a)).last { it.isClickable && UiSupport.texts(it).any { s -> s.contains("加入子女") } }.performClick(); idle()
    }
    private fun question() = ShadowAlertDialog.getLatestAlertDialog()?.takeIf { it.isShowing }

    /** A pairing that the parent accepted; its child phone has not confirmed yet. */
    private inner class Waiting(beforeAccept: () -> Unit = {}) {
        var stored: ChildPairing.Result? = null
        val child = ChildPairingLink(ctx, {}, { stored = it }).also { c -> links += { c.cancel() } }
        val room: FakeRelay.Room
        init {
            val parent = ParentPairingLink(ctx, {}).also { p -> links += { p.cancel() } }
            parent.begin(); until("the QR code") { parent.qrText != null }; assertTrue(child.join(parent.qrText!!))
            until("the digits") { child.machine.state is CS.ShowingDigits }; until("typed") { parent.enterDigits((child.machine.state as CS.ShowingDigits).digits) }
            beforeAccept(); assertTrue(parent.accept())
            val token = GuardEngine.getOrCreateFamilyToken(ctx); room = relay.room(FamilyRelay.room(GuardEngine.relayPublicKey(ctx), GuardEngine.getChannelTopicForToken(token)))
            until("the relay holds what that phone needs to finish") { synchronized(relay) { room.published.isNotEmpty() } }
        }
        fun retired() = synchronized(relay) { room.retired }
        fun confirmsLateAndStops() { child.confirm(); until("the first phone stops") { child.machine.state is CS.Cancelled }; assertNull(stored) }
    }
    /** "Add a child", agreed to and authenticated, while the relay deletes nothing. */
    private fun cancelledInVain(first: Waiting) {
        relay.deleteAnswer = 503
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get()
        try {
            val before = relay.deletes.get()
            tapAddAChild(a); question()!!.getButton(DialogInterface.BUTTON_POSITIVE).performClick(); idle(); authenticated(a)
            assertTrue(GuardEngine.childPairingCancelled(ctx)); until("the deletion was tried") { relay.deletes.get() > before }
        } finally { c.pause().stop().destroy() }
        until("nothing more is asked") { val n = relay.deletes.get(); Thread.sleep(500); n == relay.deletes.get() }
        assertFalse(first.retired()); relay.deleteAnswer = null
    }

    /** That phone finishes, and its first signed report arrives. */
    private fun firstReport(first: Waiting) {
        assertTrue(first.child.confirm()); until("paired") { first.stored != null }; val child = first.stored!!
        val record = JSONObject().put("type", "alert").put("event_id", UUID.randomUUID().toString()).put("capture_source", "app_or_visible_screen")
            .put("reason", "pairing_verified").put("sender", "Pixel 7").put("text", "x").put("ts_ms", System.currentTimeMillis()).put("time", "x").put("trusted_csv", "").put("child_self_handle", "")
        val frame = ChildRecords.wrapForParent(record.toString(), record.getString("event_id"), GuardEngine.relayPublicKey(ctx), child.childKey, { FamilySecurity.signChildBytes(it, child.childKeyAlias) }, true)
        assertEquals(RelayConsumption.CONSUMED, GuardEngine.processIncomingRelayLine(ctx, JSONObject().put("event", "message").put("id", UUID.randomUUID().toString())
            .put("message", GuardEngine.encryptPayload(child.token, frame.toString())).toString(), "parent", null))
    }

    @Test fun aRoomTheRelayDidNotDeleteGoesWhenTheNextPhoneIsPaired() {
        val first = Waiting(); cancelledInVain(first)
        // The child phones are other phones: their machines do not run in the parent's process.
        val second = Waiting { GuardEngine.forgetLivePairingsForTest() }
        until("the first room is deleted") { first.retired() }
        first.confirmsLateAndStops()
        assertFalse("the new pairing goes on", second.retired()); assertTrue(second.child.confirm()); until("the second phone is paired") { second.stored != null }
    }

    @Test fun aRoomTheRelayDidNotDeleteGoesAtTheNextStartAlsoWithoutAnotherPairing() {
        val first = Waiting(); cancelledInVain(first); GuardEngine.forgetLivePairingsForTest()
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try { until("the first room is deleted") { first.retired() } } finally { c.pause().stop().destroy() }
    }

    @Test fun aPhoneThatConfirmsDuringTheAuthenticationIsNotCancelledSilently() {
        val first = Waiting(); val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get()
        try {
            tapAddAChild(a); question()!!.getButton(DialogInterface.BUTTON_POSITIVE).performClick(); idle()
            // The screen lock prompt is open: that phone finishes, and its first signed report arrives.
            firstReport(first)
            ShadowAlertDialog.reset(); authenticated(a); idle()
            assertEquals("it stays paired", GuardEngine.ChildTrust.VERIFIED, GuardEngine.childTrust(ctx)); assertFalse(first.retired())
            assertNotNull("the parent is asked about the phone that is paired now", question())
            val title = shadowOf(question()!!).title.toString(); assertTrue(title, title.contains("取代目前的子女手機"))
        } finally { c.pause().stop().destroy() }
    }

    /** An undo that stopped half-way has noted the room for deletion, but then that phone confirms: its room is in use. */
    @Test fun aRoomNotedByAnUnfinishedUndoIsNotDeletedOnceItsPhoneHasConfirmed() {
        val first = Waiting(); val token = GuardEngine.getOrCreateFamilyToken(ctx)
        GuardEngine.rememberRendezvous(ctx, token); firstReport(first)
        assertFalse(GuardEngine.childPairingPending(ctx))
        // A key update makes it the old room, where the child phone still has to fetch the new key.
        CloudRelay.connect(ctx); val next = GuardEngine.rotateKeyAndNotifyChild(ctx, false)
        until("the relay has the key update") { GuardEngine.getOrCreateFamilyToken(ctx) == next }
        GuardEngine.forgetLivePairingsForTest(); GuardEngine.retireLeftoverRendezvous(ctx)
        val end = System.currentTimeMillis() + 1_500; while (System.currentTimeMillis() < end) { idle(); Thread.sleep(50) }
        assertFalse("the room is still needed", first.retired())
    }

    @Test fun addingAChildFirstCancelsThePairingThatWaits() {
        val first = Waiting()
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get()
        try {
            tapAddAChild(a)
            assertNotNull("it is said first", question())
            val text = shadowOf(question()!!).message.toString(); assertTrue(text, text.contains("取消") && text.contains("重新配對"))
            question()!!.getButton(DialogInterface.BUTTON_NEGATIVE).performClick(); idle()
            assertTrue("nothing changed", GuardEngine.childPairingPending(ctx))
            tapAddAChild(a); question()!!.getButton(DialogInterface.BUTTON_POSITIVE).performClick(); idle()
            assertTrue("not before the fresh authentication", GuardEngine.childPairingPending(ctx)); assertFalse(first.retired())
            authenticated(a)
            assertFalse(GuardEngine.childPairingPending(ctx)); assertNull(GuardEngine.pinnedChildKey(ctx)); assertTrue(GuardEngine.childPairingCancelled(ctx))
            until("the relay room of the waiting pairing is deleted") { first.retired() }
            assertTrue("the QR sheet opens", (field(a, "activeSheet") as Dialog).isShowing)
            // The first phone confirms now: it stops instead of joining a family that no parent phone reads.
            first.confirmsLateAndStops()
        } finally { c.pause().stop().destroy() }
    }

    @Test fun withoutAWaitingPairingTheQrCodeOpensAsBefore() {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get()
        try {
            tapAddAChild(a); assertNull(question()); authenticated(a)
            assertTrue((field(a, "activeSheet") as Dialog).isShowing); assertFalse(GuardEngine.childPairingFailed(ctx))
        } finally { c.pause().stop().destroy() }
    }
}
