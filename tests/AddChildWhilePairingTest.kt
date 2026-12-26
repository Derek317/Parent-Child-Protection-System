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

    @Test fun addingAChildFirstCancelsThePairingThatWaits() {
        val parent = ParentPairingLink(ctx, {}).also { p -> links += { p.cancel() } }; var stored: ChildPairing.Result? = null
        val child = ChildPairingLink(ctx, {}, { stored = it }).also { c -> links += { c.cancel() } }
        parent.begin(); until("the QR code") { parent.qrText != null }; assertTrue(child.join(parent.qrText!!))
        until("the digits") { child.machine.state is CS.ShowingDigits }; until("typed") { parent.enterDigits((child.machine.state as CS.ShowingDigits).digits) }
        assertTrue(parent.accept())
        val waiting = GuardEngine.getOrCreateFamilyToken(ctx); val room = relay.room(FamilyRelay.room(GuardEngine.relayPublicKey(ctx), GuardEngine.getChannelTopicForToken(waiting)))
        until("the relay holds what that phone needs to finish") { synchronized(relay) { room.published.isNotEmpty() } }

        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get()
        try {
            tapAddAChild(a)
            assertNotNull("it is said first", question())
            val text = shadowOf(question()!!).message.toString(); assertTrue(text, text.contains("取消") && text.contains("重新配對"))
            question()!!.getButton(DialogInterface.BUTTON_NEGATIVE).performClick(); idle()
            assertTrue("nothing changed", GuardEngine.childPairingPending(ctx))
            tapAddAChild(a); question()!!.getButton(DialogInterface.BUTTON_POSITIVE).performClick(); idle()
            assertTrue("not before the fresh authentication", GuardEngine.childPairingPending(ctx)); assertFalse(synchronized(relay) { room.retired })
            authenticated(a)
            assertFalse(GuardEngine.childPairingPending(ctx)); assertNull(GuardEngine.pinnedChildKey(ctx)); assertTrue(GuardEngine.childPairingCancelled(ctx))
            until("the relay room of the waiting pairing is deleted") { synchronized(relay) { room.retired } }
            assertTrue("the QR sheet opens", (field(a, "activeSheet") as Dialog).isShowing)
            // The first phone confirms now: it stops instead of joining a family that no parent phone reads.
            child.confirm(); until("the first phone stops") { child.machine.state is CS.Cancelled }
            assertNull(stored)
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
