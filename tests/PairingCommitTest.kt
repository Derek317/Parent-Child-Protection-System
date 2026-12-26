package app.family.igguard

import android.app.Application
import android.app.Dialog
import android.app.KeyguardManager
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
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
import java.util.Base64
import java.util.UUID
import app.family.igguard.Pairing.CancelReason
import app.family.igguard.ChildPairingState as CS
import app.family.igguard.ParentPairingState as PS

/** The QR code fixes the parent phone's one-time key, so the six digits depend on nothing either side can still choose; plus how a pairing ends. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PairingCommitTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val now = System.currentTimeMillis()
    private val identity = FamilySecurity.newSigningIdentity()
    @Before fun reset() {
        prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db")
        TestKeyStore.privateKeys.clear(); TestKeyStore.certificates.clear(); ParentUiAuthFixture.autoApprove = true
        GuardEngine.forgetLivePairingsForTest(); Lang.choose(ctx, "zh")
        shadowOf(ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).setIsDeviceSecure(true)
        CloudRelay.endpoint = "http://localhost:9/"
    }
    @After fun restore() { Lang.choose(ctx, "zh"); CloudRelay.endpoint = BuildConfig.RELAY_BASE_URL }
    private fun all(v: View): List<View> = listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else emptyList()
    private fun call(a: MainActivity, name: String, vararg args: Any?): Any? =
        MainActivity::class.java.declaredMethods.first { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(a, *args)
    private fun field(a: MainActivity, name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun childMachine() = ChildPairing({ FamilySecurity.createChildSigningKey(ctx) }, { FamilySecurity.deleteChildSigningKey(ctx, it) }, QrPairing.palette)
    private fun reply(start: ChildPairing.Start, ep: String): JSONObject {
        val m1 = JSONObject(start.hello.getString("child_signed")); val id = UUID.randomUUID().toString()
        return Pairing.commandRecord(FamilySecurity.signCommand(JSONObject().put("type", "pair_reply").put("scope", start.rendezvous.scope).put("command_id", id)
            .put("ts_ms", now + 1_000).put("k_hash", Pairing.sha256Hex(m1.getString("k"))).put("ec_hash", Pairing.sha256Hex(m1.getString("ec"))).put("ep", ep), identity.privateKey), id)
    }

    @Test fun onlyTheKeyTheCodeCommittedToShowsDigits() {
        val own = PairingCrypto.newEphemeralKeyPair(); val ep = PairingCrypto.publicKeyText(own.public)
        val key = FamilySecurity.canonicalKeyText(identity.publicKey)!!
        val qr = PairingCrypto.buildPairingQr(PairingCrypto.pairingSecret(key, ep), key, now + 60_000)
        // Signed by the very key in the code, right hashes, right room: a later choice of one-time key is still refused.
        val refused = childMachine(); val s = refused.start(qr, "Pixel 7", now)!!
        assertFalse(refused.onReply(reply(s, PairingCrypto.publicKeyText(PairingCrypto.newEphemeralKeyPair().public)), now + 1_000))
        assertEquals(CS.Cancelled(CancelReason.UPDATE_NEEDED), refused.state)
        assertNull("nothing to confirm", refused.confirm(now + 2_000)); assertFalse(refused.holdsSecrets)
        assertTrue("its key is deleted", TestKeyStore.privateKeys.keys.none { it.startsWith("ig_guard.child_signing") })
        // A code whose S is only random (older parent phones) is refused the same way, not accepted with a warning.
        val old = childMachine(); val o = old.start(PairingCrypto.buildPairingQr(PairingCrypto.newPairingSecret(), key, now + 60_000), "Pixel 7", now)!!
        assertFalse(old.onReply(reply(o, ep), now + 1_000)); assertEquals(CS.Cancelled(CancelReason.UPDATE_NEEDED), old.state)
        val right = childMachine(); val r = right.start(qr, "Pixel 7", now)!!
        assertTrue(right.onReply(reply(r, ep), now + 1_000)); assertTrue(right.state is CS.ShowingDigits)
    }

    @Test fun everyCodeHasItsOwnKeyAndNothingIsLeftAfterTheEnd() {
        val a = QrPairing.bareParent(identity); val b = QrPairing.bareParent(identity)
        assertNotEquals(a.start(identity.publicKey, now).qrText.split('.')[1], b.start(identity.publicKey, now).qrText.split('.')[1])
        assertTrue(a.holdsSecrets); a.cancel(); assertFalse(a.holdsSecrets)
        b.expire(now + PairingCrypto.QR_LIFETIME_MS); assertFalse(b.holdsSecrets)
    }

    @Test fun aChildPhoneWithoutTheCheckIsToldToUpdateAndNeverGetsAReply() {
        val p = QrPairing.bareParent(identity); val start = p.start(identity.publicKey, now)
        val key = FamilySecurity.canonicalKeyText(identity.publicKey)!!
        val child = FamilySecurity.newSigningIdentity(); val k = FamilySecurity.canonicalKeyText(child.publicKey)!!; val id = UUID.randomUUID().toString()
        val m1 = JSONObject().put("type", "pair_hello").put("scope", start.rendezvous.scope).put("command_id", id).put("ts_ms", now)
            .put("k", k).put("ec", PairingCrypto.publicKeyText(PairingCrypto.newEphemeralKeyPair().public)).put("model", "Pixel 7").toString()
        val hello = JSONObject().put("type", "alert").put("event_id", "control:$id").put("child_signed", m1)
            .put("child_sig", Base64.getUrlEncoder().encodeToString(FamilySecurity.signBytes(FamilySecurity.childRecordSignedBytes(m1, key, k), child.privateKey)))
        assertNull(p.onHello(hello, now + 1_000)); assertEquals(PS.Cancelled(CancelReason.UPDATE_NEEDED), p.state)
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try { assertTrue((call(c.get(), "parentCancelText", CancelReason.UPDATE_NEEDED) as String).contains("子女手機更新 Convoy") && UiSupport.english { call(c.get(), "parentCancelText", CancelReason.UPDATE_NEEDED) as String }.contains("Update Convoy on the child phone")) }
        finally { c.pause().stop().destroy() }
    }

    @Test fun threeWrongEntriesEndThePairingAndReportTheRoomTheChildMayWaitIn() {
        val p = QrPairing.bareParent(identity); val child = childMachine(); var left: String? = null; p.onAbandoned = { left = it }
        val start = p.start(identity.publicKey, now)
        assertTrue(child.onReply(p.onHello(child.start(start.qrText, "Pixel 7", now)!!.hello, now)!!, now))
        val right = (child.state as CS.ShowingDigits).digits; val family = child.confirm(now)!!
        listOf("000000", "000001", "000002", "000003").filter { it != right }.take(3).forEach { assertNull(left); assertFalse(p.digitsEntered(it)) }
        assertEquals(PS.Cancelled(CancelReason.WRONG_DIGITS), p.state); assertEquals(family.token, left)
        assertFalse("too late", p.digitsEntered(right))
        // Before M2 there is no such room, and after Accept it is in use.
        left = null; QrPairing.bareParent(identity).apply { onAbandoned = { left = it }; start(identity.publicKey, now); cancel() }; assertNull(left)
    }

    @Test fun withoutAConnectionTheParentIsToldSoWithinHalfAMinute() {
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD)
        var t = now; val link = ParentPairingLink(ctx, {}, FakeRooms().opener, { t }); link.begin()
        t = now + ParentPairingLink.CONNECT_WAIT_MS - 1; link.tick(); assertFalse(link.ended)
        t = now + ParentPairingLink.CONNECT_WAIT_MS; link.tick()
        assertTrue(link.ended); assertEquals(ParentPairingLink.Relay.UNREACHABLE, link.relay)
        // Connected in time: the code stays for its full life and then says that it expired.
        val rooms = FakeRooms(); t = now; val ok = ParentPairingLink(ctx, {}, rooms.opener, { t }); ok.begin(); rooms.rooms[0].ready()
        t = now + PairingCrypto.QR_LIFETIME_MS - 1; ok.tick(); assertNotNull(ok.qrText)
        t = now + PairingCrypto.QR_LIFETIME_MS; ok.tick(); assertEquals(ParentPairingLink.Relay.READY, ok.relay); assertEquals(PS.Cancelled(CancelReason.EXPIRED), ok.machine.state)
    }

    @Test fun theClockIsNamedWhenItCanBeTheCause() {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get()
        try {
            val key = FamilySecurity.canonicalKeyText(identity.publicKey)!!
            fun scanned(): String { call(a, "onQrScanned", PairingCrypto.buildPairingQr(PairingCrypto.newPairingSecret(), key, now - 1_000)); return field(a, "scanProblem").get(a) as String }
            fun cancelled() = call(a, "parentCancelText", CancelReason.BAD_MESSAGE) as String
            assertTrue(scanned().contains("日期和時間")); assertTrue(UiSupport.english { scanned() }.contains("date and time on this phone"))
            assertTrue(cancelled().contains("兩部手機的日期和時間")); assertTrue(UiSupport.english { cancelled() }.contains("date and time on both phones"))
        } finally { c.pause().stop().destroy() }
    }

    /** The real sheet with a fake relay, up to the digits typed correctly. */
    private fun ready(a: MainActivity): Triple<Dialog, ParentPairingLink, FakeRooms> {
        call(a, "showParentPairingSheet"); val dialog = field(a, "activeSheet").get(a) as Dialog
        val body = all(dialog.window!!.decorView).first { it.tag == "pairing_connecting" || it.tag == "pairing_stopped" }.parent
        (field(a, "parentPairing").get(a) as ParentPairingLink).cancel()
        val rooms = FakeRooms(); var link: ParentPairingLink? = null
        link = ParentPairingLink(a, { link?.let { if (field(a, "parentPairing").get(a) === it) call(a, "fillParentPairing", body, dialog, it, call(a, "currentTheme")) } }, rooms.opener)
        field(a, "parentPairing").set(a, link); link.begin(); rooms.rooms[0].ready()
        val child = childMachine(); rooms.rooms[0].deliver(child.start(link.qrText!!, "Pixel 7", System.currentTimeMillis())!!.hello)
        assertTrue(child.onReply(rooms.rooms[0].records().single(), System.currentTimeMillis()))
        val box = all(dialog.window!!.decorView).filterIsInstance<EditText>().single { it.tag == "pairing_digits" }
        assertEquals(if (Lang.english) "6 digits" else "6 位數字", box.hint.toString())
        assertTrue(link.enterDigits((child.state as CS.ShowingDigits).digits))
        return Triple(dialog, link, rooms)
    }

    /** Android 9: the check after Accept is a separate screen, so the sheet closes behind it. */
    @Test fun aCancelledCheckAfterAcceptEndsThePairingWhenNothingIsOnScreen() {
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD); Lang.choose(ctx, "en")
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get()
        fun result(ok: Boolean) = MainActivity::class.java.getDeclaredMethod("onActivityResult", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, android.content.Intent::class.java)
            .apply { isAccessible = true }.invoke(a, 9031, if (ok) android.app.Activity.RESULT_OK else android.app.Activity.RESULT_CANCELED, null)
        try {
            val (dialog, link, rooms) = ready(a)
            all(dialog.window!!.decorView).filterIsInstance<Button>().single { it.tag == "pairing_accept" }.performClick(); idle()
            result(false); assertFalse("the sheet is still open: only the check was cancelled", link.ended); assertTrue(dialog.isShowing)
            all(dialog.window!!.decorView).filterIsInstance<Button>().single { it.tag == "pairing_accept" }.performClick(); idle()
            ParentUiAuthFixture.autoApprove = false
            c.pause(); idle(); assertFalse(dialog.isShowing); assertFalse("still waiting for the check", link.ended)
            result(false); c.resume(); idle()
            assertEquals(PS.Cancelled(CancelReason.USER_CANCEL), link.machine.state); assertTrue(rooms.rooms[0].closed)
            assertNull(GuardEngine.pinnedChildKey(ctx))
        } finally { c.stop().destroy() }
    }

    @Config(qualifiers = "w640dp-h360dp-land-mdpi")
    @Test fun theCodeFitsASidewaysPhone() {
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD)
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get()
        try {
            call(a, "showParentPairingSheet"); val dialog = field(a, "activeSheet").get(a) as Dialog
            val body = all(dialog.window!!.decorView).first { it.tag == "pairing_connecting" || it.tag == "pairing_stopped" }.parent
            val rooms = FakeRooms(); var link: ParentPairingLink? = null
            link = ParentPairingLink(a, { link?.let { call(a, "fillParentPairing", body, dialog, it, call(a, "currentTheme")) } }, rooms.opener)
            field(a, "parentPairing").set(a, link); link.begin(); rooms.rooms[0].ready()
            val side = all(dialog.window!!.decorView).single { it.tag == "pairing_qr" }.layoutParams.height
            assertTrue("code $side of 360", side in 180..(360 * 82 / 100 - 40))
            assertTrue(all(dialog.window!!.decorView).filterIsInstance<TextView>().any { it.tag == "pairing_countdown" })
        } finally { c.pause().stop().destroy() }
    }
}
