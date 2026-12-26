package app.family.igguard

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

/** While no report has confirmed a key update, the child phone may still be in the old relay room: that room stays, however long it takes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class KeyUpdateRoomTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val later = FamilySecurity.RELAYED_COMMAND_LIFETIME_MS + 60_000L
    private lateinit var relay: FakeRelay

    @Before fun reset() {
        prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db")
        TestKeyStore.privateKeys.clear(); TestKeyStore.certificates.clear()
        relay = FakeRelay(); relay.server.start(); CloudRelay.endpoint = relay.url
        GuardEngine.forgetLivePairingsForTest()
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD)
    }
    @After fun stop() { CloudRelay.disconnect(); idle(); CloudRelay.endpoint = BuildConfig.RELAY_BASE_URL; relay.server.shutdown() }

    private fun until(what: String, condition: () -> Boolean) { val end = System.currentTimeMillis() + 45_000; while (!condition()) { assertTrue(what, System.currentTimeMillis() < end); idle(); Thread.sleep(50) } }
    private fun settle() { val end = System.currentTimeMillis() + 1_000; while (System.currentTimeMillis() < end) { idle(); Thread.sleep(50) } }
    private fun roomOf(token: String) = relay.room(FamilyRelay.room(GuardEngine.relayPublicKey(ctx), GuardEngine.getChannelTopicForToken(token)))
    private fun retired(token: String) = synchronized(relay) { roomOf(token).retired }
    private fun replaced() = prefs.getStringSet("replaced_family_rooms", emptySet()).orEmpty().map { it.substringAfter(':') }.toSet()

    @Test fun theOldRoomStaysUntilAReportConfirmsTheKeyUpdate() {
        val old = GuardEngine.getOrCreateFamilyToken(ctx)
        prefs.edit().putString("pinned_child_key", FamilySecurity.canonicalKeyText(FamilySecurity.newSigningIdentity().publicKey)).commit()
        CloudRelay.connect(ctx)
        val next = GuardEngine.rotateKeyAndNotifyChild(ctx, false)
        until("the relay has the key update") { GuardEngine.getOrCreateFamilyToken(ctx) == next }
        assertEquals(setOf(old), replaced())
        GuardEngine.retireReplacedRooms(ctx, System.currentTimeMillis() + later); settle()
        assertFalse("the update can still be sent again to that room", retired(old)); assertEquals(setOf(old), replaced())
        // The child phone's first report in the new room ends the update.
        prefs.edit().remove("pending_rotation_json").commit()
        GuardEngine.retireReplacedRooms(ctx, System.currentTimeMillis() + later)
        until("then it is deleted") { retired(old) && replaced().isEmpty() }
        assertFalse(retired(next))
    }

    /** A new pairing that waits for its first report can still be undone, and then the earlier child phone's update goes on. */
    @Test fun theRoomOfAHeldFamilysKeyUpdateStaysToo() {
        val held = UUID.randomUUID().toString(); val before = UUID.randomUUID().toString(); val other = UUID.randomUUID().toString(); val now = System.currentTimeMillis()
        val update = JSONObject().put("old_token", before).put("new_token", held).toString()
        fun hold(update: Any) = prefs.edit().putString("held_families_json", JSONArray().put(JSONObject().put("token", held).put("prefs", JSONObject().put("pending_rotation_json", update))).toString()).commit()
        prefs.edit().putStringSet("replaced_family_rooms", setOf("${now - later}:$before", "${now - later}:$other")).commit()
        hold(update); GuardEngine.retireReplacedRooms(ctx, now)
        until("a room that nothing uses is deleted") { retired(other) }; settle()
        assertFalse(retired(before)); assertEquals(setOf(before), replaced())
        hold(JSONObject.NULL); GuardEngine.retireReplacedRooms(ctx, now)
        until("no update: deleted") { retired(before) }
    }
}
