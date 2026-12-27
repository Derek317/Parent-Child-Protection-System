package app.family.igguard

import android.app.NotificationManager
import android.database.sqlite.SQLiteDatabase
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One relay connection: how much it takes in, when it stays up, and what it does with records it cannot use yet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RelayConnectionTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val token get() = GuardEngine.getOrCreateFamilyToken(ctx)
    private val scope get() = GuardEngine.getChannelTopic(ctx)
    private lateinit var parent: FamilySecurity.SigningIdentity
    private val relay = FakeRelay()

    @Before fun reset() {
        CloudRelay.disconnect(); prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db"); FamilyRelay.clockOffsetMs = 0L
        ctx.getSharedPreferences("ig_guard_prefs", 0).edit().clear().commit()
        TestKeyStore.privateKeys.clear(); TestKeyStore.certificates.clear()
        AppConsent.accept(ctx, AppConsent.acknowledgments)
        parent = FamilySecurity.newSigningIdentity()
    }
    @After fun stop() {
        GuardEngine.cancelOutboxRetryWake(); CloudRelay.disconnect(); CloudRelay.EARLY_COMMAND_RETRY_MS = 5_000L; FamilyRelay.clockOffsetMs = 0L
        CloudRelay.endpoint = BuildConfig.RELAY_BASE_URL; try { relay.server.shutdown() } catch (_: Exception) {}
        waitUntil(60_000L, "the delivery worker ended") { !delivering() }   // it must not reach into the next test
    }
    private fun child() {
        GuardEngine.setFamilyToken(ctx, UUID.randomUUID().toString()); GuardEngine.setRole(ctx, "child")
        prefs.edit().putString("parent_command_public_key", parent.publicKey).commit()
    }
    private fun startRelay(): FakeRelay.Room { relay.server.start(); CloudRelay.endpoint = relay.url; return relay.room(FamilyRelay.room(GuardEngine.relayPublicKey(ctx), scope)).also { it.registered = true } }
    private fun waitUntil(ms: Long = 8_000L, what: String = "", done: () -> Boolean) { val end = System.nanoTime() + ms * 1_000_000; while (!done()) { assertTrue("timed out: $what", System.nanoTime() < end); Thread.sleep(20) } }
    private fun connection(url: String) = CloudRelay.Connection(ctx, GuardEngine.captureRelaySession(ctx), token, url)
    private fun command(type: String, ahead: Long) = JSONObject().put("type", type).put("scope", scope).put("command_id", UUID.randomUUID().toString()).put("ts_ms", System.currentTimeMillis() + ahead)
    private fun record(c: JSONObject) = Pairing.commandRecord(FamilySecurity.signCommand(c, parent.privateKey), c.getString("command_id"))
    private fun deliver(frame: JSONObject, role: String = "child") = GuardEngine.processIncomingRelayLine(ctx, JSONObject().put("event", "message")
        .put("id", UUID.randomUUID().toString()).put("message", GuardEngine.encryptPayload(token, frame.toString())).toString(), role, null)

    // ---------------- size ----------------
    /** What the app's connection does when the relay answers its login with [send]; [compress]: the relay switches compression on by itself. */
    private fun answered(compress: Boolean, send: (WebSocket) -> Unit): Pair<String?, Boolean> {
        child(); val server = MockWebServer(); val dropped = CountDownLatch(1)
        val answer = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = send(webSocket)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { dropped.countDown() }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { dropped.countDown() }
        })
        if (compress) answer.setHeader("Sec-WebSocket-Extensions", "permessage-deflate")
        server.enqueue(answer); server.start()
        val connection = connection(server.url("/").toString()); connection.start()
        try { return server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("Sec-WebSocket-Extensions") to dropped.await(5, TimeUnit.SECONDS).also { Thread.sleep(700) } } // the status is written just after the drop
        finally { connection.close(); try { server.shutdown() } catch (_: java.io.IOException) {} }
    }
    private val unverified = "中繼資料未能驗證"
    @Test fun compressionIsNeitherOfferedNorAccepted() {
        val (offered, dropped) = answered(true) { it.send("a".repeat(12_000_000)) }
        assertNull(offered); assertTrue("the connection ends", dropped)
        assertFalse("the message was never handed over: ${GuardEngine.cpLastPollStatus}", GuardEngine.cpLastPollStatus.contains(unverified))
    }
    @Test fun aMessageFarOverTheLimitEndsTheConnectionBeforeItIsAssembled() {
        val (_, dropped) = answered(false) { it.send("a".repeat(12_000_000)) }
        assertTrue(dropped); assertFalse(GuardEngine.cpLastPollStatus, GuardEngine.cpLastPollStatus.contains(unverified))
    }
    @Test fun theLimitCountsAcrossFramesAndStartsAgainAfterEachMessage() {
        val source = Buffer(); val limit = CloudRelay.IncomingLimit(source); val sink = Buffer()
        repeat(100) { source.write(ByteArray(8_200)); limit.read(sink, 8_200); limit.messageDone() }
        val part = ByteArray(1_000)
        repeat(65) { source.write(part); limit.read(sink, 1_000) }
        source.write(part); assertThrows(java.io.IOException::class.java) { limit.read(sink, 1_000) }
    }
    /** Hundreds of full-size messages in a row, as a full mailbox sends them, pass on one connection. */
    @Test fun aLongRunOfOrdinaryMessagesPasses() {
        child(); val server = MockWebServer(); val taken = CountDownLatch(300)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("{\"type\":\"ready\",\"protocol\":1}")
                repeat(300) { webSocket.send(JSONObject().put("type", "peer").put("online", true).put("pad", "x".repeat(8_000)).toString()) }
            }
            override fun onMessage(webSocket: WebSocket, text: String) { if (JSONObject(text).optString("type") == "replay") taken.countDown() }
        })); server.start()
        val connection = connection(server.url("/").toString()); connection.start()
        try { assertTrue("${taken.count} missing", taken.await(20, TimeUnit.SECONDS)); assertEquals(1, server.requestCount) } finally { connection.close(); try { server.shutdown() } catch (_: java.io.IOException) {} }
    }

    // ---------------- clocks ----------------
    @Test fun aStoredCommandDatedAheadNeitherCutsTheConnectionNorIsLost() {
        child(); val room = startRelay(); CloudRelay.EARLY_COMMAND_RETRY_MS = 1_500L
        val early = record(command("sync_trusted", 10 * 60_000L).put("trusted_csv", "friend_one"))
        room.inbox.getValue("child")["c0" + "a".repeat(64)] = GuardEngine.encryptPayload(token, early.toString())
        CloudRelay.connect(ctx); waitUntil(what = "command delivered") { room.inFlight.values.any { it.isNotEmpty() } }; Thread.sleep(300)
        for (n in 1..3) assertTrue("alert $n goes out at once", CloudRelay.publishBlocking(ctx, token, "alert$n:0", queued("alert$n"), "urgent").accepted)
        assertEquals("on the same connection", 1, relay.server.requestCount)
        assertEquals("the command still waits at the relay", 1, room.inbox.getValue("child").size)
        waitUntil(what = "fetched again") { relay.server.requestCount >= 2 }
        assertTrue("sending goes on", CloudRelay.publishBlocking(ctx, token, "later:0", queued("later"), "urgent").accepted)
    }
    private fun queued(id: String): String = GuardEngine.encryptPayload(token, "{\"type\":\"alert\"}").also { wire -> FamilyEvidence(ctx).use { it.enqueueBatch(scope, listOf("$id:0" to wire), true) } }

    @Test fun aReceiptCountsAtOnceOnAPhoneWhoseClockIsSlow() {
        child(); queued("alert"); queued("other")
        fun receipt(event: String, ahead: Long) = record(command("alert_receipt", ahead).put("event_id", event).put("outcome", "stored"))
        val first = receipt("alert", 3 * 3_600_000L)
        assertEquals(RelayConsumption.CONSUMED, deliver(first)); FamilyEvidence(ctx).use { assertFalse(it.hasQueuedEvent(scope, "alert")) }
        queued("alert"); assertEquals("a repeat has no effect", RelayConsumption.CONSUMED, deliver(first)); FamilyEvidence(ctx).use { assertTrue(it.hasQueuedEvent(scope, "alert")) }
        assertEquals("more than a day ahead stays refused", RelayConsumption.REJECTED, deliver(receipt("other", 25 * 3_600_000L)))
        assertEquals("another command still waits", RelayConsumption.CLOCK_BEHIND, deliver(record(command("sync_trusted", 600_000L).put("trusted_csv", "x"))))
    }

    @Test fun aParentPhoneSignsNoLoginForADayFarAhead() {
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD)
        fun signedFor() = JSONObject(String(java.util.Base64.getUrlDecoder().decode(GuardEngine.relayAuthorization(ctx, token).removePrefix("IGGuard ")))).getLong("ts_ms") - System.currentTimeMillis()
        assertFalse(GuardEngine.noteRelayClock(ctx, System.currentTimeMillis() + 180 * 86_400_000L)); assertTrue("${signedFor()}", signedFor() in -5_000L..5_000L)
        prefs.edit().putLong("relay_clock_offset_ms", 180 * 86_400_000L).commit(); assertTrue("one stored by an earlier version", signedFor() in -5_000L..5_000L)
        assertTrue("an ordinary difference is still corrected", GuardEngine.noteRelayClock(ctx, System.currentTimeMillis() + 3 * 3_600_000L)); assertTrue(signedFor() in 3 * 3_600_000L - 5_000L..3 * 3_600_000L + 5_000L)
    }

    // ---------------- sending ----------------
    @Test fun aReturningParentHurriesAnUnconfirmedAlertAtMostOnceAMinute() {
        CloudRelay::class.java.getDeclaredField("hurriedNano").apply { isAccessible = true }.set(CloudRelay, null)
        child(); val room = startRelay(); queued("alert"); queued("new")
        FamilyEvidence(ctx).use { db -> val now = System.currentTimeMillis(); repeat(6) { db.relayAccepted(scope, "alert:0", now) }; db.relayAccepted(scope, "new:0", now) }
        CloudRelay.connect(ctx); waitUntil(what = "connected") { room.sockets["child"] != null }; Thread.sleep(300); assertTrue(room.published.isEmpty())
        fun online() = room.sockets.getValue("child").send("{\"type\":\"peer\",\"online\":true}")
        online(); waitUntil(what = "sent again") { room.published.isNotEmpty() }; Thread.sleep(300)
        assertEquals("not the one still in its first wait", listOf("child" to "alert:0"), room.published)
        online(); Thread.sleep(600); assertEquals(1, room.published.size)
    }

    private fun delivering() = (GuardEngine::class.java.getDeclaredField("deliveryInFlight").apply { isAccessible = true }.get(GuardEngine) as java.util.concurrent.atomic.AtomicBoolean).get()
    /** The live connection found the store locked at least once. */
    private fun metLock(): Boolean { val live = CloudRelay::class.java.getDeclaredField("active").apply { isAccessible = true }.get(CloudRelay) ?: return false
        return live.javaClass.getDeclaredField("lockedTries").apply { isAccessible = true }.getInt(live) > 0 }
    @Config(sdk = [34]) // on 28 SQLite waits longer than this lock
    @Test fun aStoreThatIsLockedForSecondsDoesNotDropTheConnection() {
        child(); shadowOf(ctx).grantPermissions("android.permission.POST_NOTIFICATIONS") // a message leaves only while the notice can show
        val room = startRelay(); val wire = queued("alert")
        CloudRelay.connect(ctx); waitUntil(60_000L, "the first delivery is over") { synchronized(relay) { room.published.isNotEmpty() } && !delivering() }
        GuardEngine.cancelOutboxRetryWake(); synchronized(relay) { room.published.clear() }
        val held = CountDownLatch(1); val path = ctx.getDatabasePath("family_evidence.db").path
        // Until the connection has met the lock, whatever SQLite's own wait is. One thread takes and releases it: a transaction belongs to its thread.
        val release = Thread { SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { it.beginTransaction(); held.countDown(); try { waitUntil(60_000L, "the lock was met") { metLock() } } finally { it.endTransaction() } } }.apply { start() }
        assertTrue(held.await(5, TimeUnit.SECONDS))
        val result = CloudRelay.publishBlocking(ctx, token, "alert:0", wire, "urgent"); release.join()
        assertTrue(result.message, result.accepted); assertEquals("one connection", 1, relay.server.requestCount)
    }

    @Config(sdk = [34]) // without the permission the monitoring notice cannot show, so messages are held
    @Test fun aHeldRecordIsReportedAsKeptAndOnlyAMissingOneAsGone() {
        child(); val room = startRelay(); val wire = queued("alert")
        CloudRelay.connect(ctx); waitUntil(what = "connected") { room.sockets["child"] != null }
        val held = CloudRelay.publishBlocking(ctx, token, "alert:0", wire, "urgent")
        assertFalse(held.accepted); assertTrue(held.message, held.waiting && held.message.contains("記錄保留"))
        val gone = CloudRelay.publishBlocking(ctx, token, "gone:0", wire, "urgent")
        assertFalse(gone.accepted || gone.waiting); assertTrue(gone.message, gone.message.contains("已到期或已移除"))
        assertTrue(synchronized(relay) { room.published.none { it.second == "alert:0" } }); FamilyEvidence(ctx).use { assertTrue(it.hasQueuedEvent(scope, "alert")) }
    }

    /** Whether private time is running could not be read when a record's turn came. */
    @Test fun aRecordWaitsWhilePrivateTimeCannotBeChecked() {
        child(); val room = startRelay(); val wires = listOf("one", "two").associateWith { queued(it) }
        CloudRelay.connect(ctx); waitUntil(what = "connected") { room.sockets["child"] != null }; Thread.sleep(500)
        GuardEngine.cancelOutboxRetryWake(); synchronized(relay) { room.published.clear() }; val boot = GuardEngine.bootMarker
        try {
            for ((id, error) in listOf("one" to android.database.sqlite.SQLiteDatabaseLockedException("busy"), "two" to IllegalStateException("unreadable"))) {
                GuardEngine.grantTemporaryUnlock(ctx, 60_000L); prefs.edit().putLong("unlock_until_ms", 1L).commit() // over, but not yet noticed
                val failures = java.util.concurrent.atomic.AtomicInteger(1); val start = System.nanoTime()
                GuardEngine.bootMarker = { if (failures.getAndDecrement() > 0) throw error; boot(it) }
                val result = CloudRelay.publishBlocking(ctx, token, "$id:0", wires.getValue(id), "urgent"); GuardEngine.bootMarker = boot
                assertTrue("answered at once", System.nanoTime() - start < 10_000_000_000L)
                assertEquals("$id: ${result.message}", id == "one", result.accepted); assertEquals(id == "one", synchronized(relay) { room.published.any { it.second == "$id:0" } })
            }
        } finally { GuardEngine.bootMarker = boot }
    }

    @Test fun whoeverReconnectsTheParentItsAlertsAreShown() {
        GuardEngine.setFamilyToken(ctx, UUID.randomUUID().toString()); GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD)
        val room = startRelay(); CloudRelay.connect(ctx); waitUntil(what = "connected") { room.sockets["parent"] != null }
        fun alert(n: Int) = room.sockets.getValue("parent").send(GuardEngine.encryptPayload(token, PairedChild.signed(ctx, JSONObject().put("type", "alert").put("event_id", "e$n").put("reason", "sexual_or_grooming_content")
            .put("sender", "stranger_$n").put("text", "invented").put("ts_ms", System.currentTimeMillis()).put("time", "t")).toString()).let { wire ->
            JSONObject().put("type", "message").put("id", "p2" + "$n".repeat(64)).put("wire", wire).put("digest", AlertFrames.digest(wire.toByteArray())).put("delivery_id", UUID.randomUUID().toString()).put("buffered", false).toString() })
        fun shown() = shadowOf(ctx.getSystemService(NotificationManager::class.java)).activeNotifications.count { it.tag != null }
        alert(1); waitUntil(what = "stored") { GuardEngine.getParentAlerts(ctx).size == 1 }; waitUntil(what = "shown") { shown() == 1 }
        CloudRelay.disconnect(); Thread.sleep(300); CloudRelay.connect(ctx); waitUntil(what = "connected again") { relay.server.requestCount == 2 && room.sockets["parent"] != null }
        alert(2); waitUntil(what = "shown after a reconnection") { shown() == 2 }
        GuardEngine.setRole(ctx, "unconfigured"); Thread.sleep(300)
        assertNull("nothing is shown for a phone that left the parent role", CloudRelay::class.java.getDeclaredField("parentAlert").apply { isAccessible = true }.get(CloudRelay))
    }

    // ---------------- unreadable records ----------------
    @Test fun aRecordNestedTooDeeplyIsTakenOffTheRelayAndTheNextOneArrives() {
        GuardEngine.setFamilyToken(ctx, UUID.randomUUID().toString()); GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD)
        PairedChild.pin(ctx); val raw = "[".repeat(60_000).toByteArray(); val digest = AlertFrames.digest(raw); val count = (raw.size + 1023) / 1024
        var last: Any? = null
        // A stack as small as a phone's, so the depth matters.
        Thread(null, {
            for (n in 0 until count) last = try { deliver(JSONObject().put("type", "alert_fragment").put("event_id", "deep").put("part", n).put("parts", count).put("digest", digest)
                .put("data", android.util.Base64.encodeToString(raw.copyOfRange(n * 1024, minOf(raw.size, (n + 1) * 1024)), android.util.Base64.NO_WRAP)), "parent") } catch (e: Throwable) { e }
        }, "small-stack", 512 * 1024L).apply { start(); join() }
        assertEquals(RelayConsumption.REJECTED, last)
        assertEquals(RelayConsumption.CONSUMED, deliver(PairedChild.signed(ctx, JSONObject().put("type", "alert").put("event_id", "good").put("reason", "test_alert").put("sender", "s").put("text", "x").put("ts_ms", System.currentTimeMillis()).put("time", "t")), "parent"))
        assertEquals(listOf("test_alert"), GuardEngine.getParentAlerts(ctx).map { it.optString("reason") }.filter { it != "tamper_attempt" })
    }
}
