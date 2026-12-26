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

/** Whatever the reason of a refusal, the parent phone tells the relay to drop the record, so it does not come back or hold up the next one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RefusedRecordTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val relay = FakeRelay()

    @Before fun reset() {
        CloudRelay.disconnect(); LocalVault.preferences(ctx).edit().clear().commit(); ctx.deleteDatabase("family_evidence.db"); FamilyRelay.clockOffsetMs = 0L
        TestKeyStore.privateKeys.clear(); TestKeyStore.certificates.clear(); AppConsent.accept(ctx, AppConsent.acknowledgments)
        GuardEngine.setFamilyToken(ctx, UUID.randomUUID().toString()); GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD); PairedChild.pin(ctx)
        relay.server.start(); CloudRelay.endpoint = relay.url
    }
    @After fun stop() { CloudRelay.disconnect(); CloudRelay.endpoint = BuildConfig.RELAY_BASE_URL; try { relay.server.shutdown() } catch (_: java.io.IOException) {} }

    @Test fun refusedRecordsAreTakenOffTheRelayAndTheNextOneArrives() {
        val room = relay.room(FamilyRelay.room(GuardEngine.relayPublicKey(ctx), GuardEngine.getChannelTopic(ctx))).also { it.registered = true }
        fun alert(id: String, at: Long = System.currentTimeMillis()) = JSONObject().put("type", "alert").put("event_id", id).put("reason", "stranger_message").put("sender", "stranger_x")
            .put("text", "invented").put("ts_ms", at).put("time", "t")
        val records = listOf(alert("unsigned"), PairedChild.signed(ctx, alert("old", 1L)), PairedChild.signed(ctx, alert("good")))
        synchronized(relay) { records.forEachIndexed { n, r -> room.inbox.getValue("parent")["p2" + "%064x".format(n)] = GuardEngine.encryptPayload(GuardEngine.getOrCreateFamilyToken(ctx), r.toString()) } }
        CloudRelay.connect(ctx)
        val end = System.nanoTime() + 10_000_000_000L
        while (synchronized(relay) { room.inbox.getValue("parent").isNotEmpty() }) { assertTrue("all taken", System.nanoTime() < end); Thread.sleep(20) }
        assertEquals(listOf("good"), GuardEngine.getParentAlerts(ctx).filter { it.optString("sender") == "stranger_x" }.map { it.optString("event_id") })
    }
}
