package app.family.igguard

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

/** The child's reports name its trusted list: when an update did not reach it, the parent phone sends the list again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TrustedListRepeatTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val token get() = GuardEngine.getOrCreateFamilyToken(ctx)
    private val scope get() = GuardEngine.getChannelTopic(ctx)
    private val kid = FamilySecurity.newSigningIdentity()

    @Before fun reset() {
        CloudRelay.disconnect(); prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db"); FamilyRelay.clockOffsetMs = 0L
        TestKeyStore.privateKeys.clear(); TestKeyStore.certificates.clear()
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD); token
        prefs.edit().putString("pinned_child_key", FamilySecurity.canonicalKeyText(kid.publicKey)).putBoolean("family_qr_only", true).commit()
        GuardEngine.setTrustedHandles(ctx, listOf("friend_two", "friend_one"))
    }
    @After fun stop() = CloudRelay.disconnect()

    private fun report(list: String?, by: FamilySecurity.SigningIdentity = kid) {
        val r = JSONObject().put("type", "alert").put("event_id", UUID.randomUUID().toString()).put("capture_source", "app_or_visible_screen").put("reason", "heartbeat_ok")
            .put("sender", "子女手機定時回報").put("text", "x").put("ts_ms", System.currentTimeMillis()).put("time", "x").apply { if (list != null) put("trusted_csv", list) }
        GuardEngine.processIncomingRelayLine(ctx, JSONObject().put("event", "message").put("id", UUID.randomUUID().toString()).put("message",
            GuardEngine.encryptPayload(token, ChildRecords.wrapForParent(r.toString(), r.getString("event_id"), GuardEngine.relayPublicKey(ctx), by.publicKey, { FamilySecurity.signBytes(it, by.privateKey) }, true).toString())).toString(), "parent", null)
    }
    /** The lists that wait for the child, as it reads them. */
    private fun lists() = FamilyEvidence(ctx).use { it.due(scope, Long.MAX_VALUE, "parent") }.mapNotNull { GuardEngine.decryptPayload(token, it.wire)?.optJSONObject("envelope") }
        .mapNotNull { FamilySecurity.readCommand(it, GuardEngine.relayPublicKey(ctx), scope, System.currentTimeMillis()) }.filter { it.optString("type") == "sync_trusted" }.map { it.getString("trusted_csv") }

    @Test fun aChildWithAnotherListGetsTheCurrentOneAtMostOnceAnHour() {
        report("friend_old"); assertEquals(listOf("friend_one,friend_two"), lists())
        report("friend_old"); assertEquals("once an hour", 1, lists().size)
        prefs.edit().putLong("trusted_sent_ms", System.currentTimeMillis() - 3_600_001L).commit()
        report(""); assertEquals(2, lists().size)
        prefs.edit().putLong("trusted_sent_ms", System.currentTimeMillis() + 86_400_000L).commit()
        report(""); assertEquals("a date set back does not stop it", 3, lists().size)
    }
    @Test fun anEmptiedListIsSentToo() {
        GuardEngine.setTrustedHandles(ctx, emptyList()); report("friend_one"); assertEquals(listOf(""), lists())
    }
    @Test fun theSameListAnUnknownOneAndAnotherPhonesRecordSendNothing() {
        report("friend_one,friend_two"); report(null); report("friend_old", FamilySecurity.newSigningIdentity()); assertEquals(emptyList<String>(), lists())
    }
}
