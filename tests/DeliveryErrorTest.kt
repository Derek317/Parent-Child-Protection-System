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
import org.robolectric.annotation.SQLiteMode

/** Several short-lived helpers use the queue at once: the one that writes must not wait for one that is still opening. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ConcurrentQueueTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    @Test fun twelveWritersAllSucceed() {
        ctx.deleteDatabase("family_evidence.db")
        val start = java.util.concurrent.CountDownLatch(1); val pool = java.util.concurrent.Executors.newFixedThreadPool(12)
        try {
            val tasks = (0 until 12).map { i -> pool.submit { start.await(); FamilyEvidence(ctx).use { it.enqueue("f", "event-$i:0", "cipher") } } }
            start.countDown(); tasks.forEach { it.get(20, java.util.concurrent.TimeUnit.SECONDS) }
            FamilyEvidence(ctx).use { assertEquals(12, it.pendingCount("f")) }
        } finally { pool.shutdownNow() }
    }
}

/** A database error while sending is retried and never ends delivery. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DeliveryErrorTest : UploadTestBase() {
    private lateinit var relay: FakeRelay
    @Before fun fast() { CloudRelay.disconnect(); relay = FakeRelay(); relay.server.start(); CloudRelay.endpoint = relay.url; GuardEngine.DELIVERY_ERROR_RETRY_MS = 300L }
    @After fun slow() { GuardEngine.DELIVERY_ERROR_RETRY_MS = 30_000L; GuardEngine.cancelOutboxRetryWake(); CloudRelay.disconnect(); CloudRelay.endpoint = BuildConfig.RELAY_BASE_URL; relay.server.shutdown() }
    private fun waitFor(condition: () -> Boolean): Boolean { val end = System.nanoTime() + 20_000_000_000L; while (System.nanoTime() < end) { if (condition()) return true; Thread.sleep(25) }; return condition() }
    private fun sql(text: String) = FamilyEvidence(ctx).use { it.writableDatabase.execSQL(text) }
    private fun recovers(table: String) {
        GuardEngine.setRole(ctx, "unconfigured"); val r = QrPairing.pairChild(ctx); val room = relay.room(FamilyRelay.room(GuardEngine.relayPublicKey(ctx), scope))
        synchronized(relay) { room.registered = true; room.childKey = r.childKey.trimEnd('=') }
        CloudRelay.disconnect(); Thread.sleep(300); synchronized(relay) { room.published.clear() }
        GuardEngine.sendAlertFromChild(ctx, "test_alert", "queue test", "invented text", bypassDedupe = true); waitFor { synchronized(relay) { room.published.size } > 0 }
        val sent = synchronized(relay) { room.published.size }; assertTrue(sent > 0)
        FamilyEvidence(ctx).use { it.enqueue(scope, "later:0", GuardEngine.encryptPayload(token, JSONObject().put("type", "alert").put("event_id", "later").toString())) }
        sql("ALTER TABLE $table RENAME TO kept_away")
        try { GuardEngine.retryPendingAlerts(ctx); Thread.sleep(200) } finally { sql("ALTER TABLE kept_away RENAME TO $table") }
        assertTrue("nothing asks again, the queue does it itself", waitFor { synchronized(relay) { room.published.size } > sent })
    }
    /** The worker's own reads fail. */
    @Test fun theWorkerTriesAgain() = recovers("outbox_lifetimes")
    /** The step before the worker fails already. */
    @Test fun thePreparationTriesAgain() = recovers("outbox")
}
