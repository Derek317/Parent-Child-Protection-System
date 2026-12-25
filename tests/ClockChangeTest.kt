package app.family.igguard

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Modifier

/** System.currentTimeMillis() inside app classes = real time + [offsetMs]. Needs @Config(instrumentedPackages = ["app.family.igguard"]). */
internal object MovedClock {
    @Volatile private var offsetMs = 0L
    @Volatile private var running = false
    private var worker: Thread? = null
    val real get() = java.time.Instant.now().toEpochMilli()
    private val field by lazy {
        Class.forName("org.robolectric.shadows.ShadowPausedSystemClock").declaredFields.first {
            Modifier.isStatic(it.modifiers) && it.type == Long::class.javaPrimitiveType && !Modifier.isFinal(it.modifiers) && it.name.contains("current", true)
        }.apply { isAccessible = true }
    }
    private fun set() = field.setLong(null, real + offsetMs)
    fun start() {
        offsetMs = 0; set(); running = true
        worker = Thread { while (running) { set(); Thread.sleep(2) } }.apply { isDaemon = true; start() }
    }
    fun shift(ms: Long) { offsetMs = ms; set() }
    fun stop() { running = false; worker?.join(1000) }
}

/** Sending works normally after the phone's date is corrected. Real engine, relay client and queue; fake relay. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], instrumentedPackages = ["app.family.igguard"])
class ClockChangeTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val monthMs = 30 * 86_400_000L
    private var port = 0
    private var relay: FakeRelay? = null
    private lateinit var pair: ChildPairing.Result
    private val scope get() = GuardEngine.getChannelTopic(ctx)
    private val room get() = FamilyRelay.room(GuardEngine.relayPublicKey(ctx), scope)
    private val cooldownKey get() = "relay_cooldown_child_$room"

    @Before fun reset() {
        port = java.net.ServerSocket(0).use { it.localPort }
        CloudRelay.endpoint = "http://127.0.0.1:$port/"
        prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db")
        TestKeyStore.privateKeys.clear(); TestKeyStore.certificates.clear(); FamilyRelay.clockOffsetMs = 0L
        MovedClock.start()
        pair = QrPairing.pairChild(ctx, now = MovedClock.real)
        waitFor(20) { attempts().let { a -> a.isNotEmpty() && a.all { it > 0 } } }
        CloudRelay.disconnect(); Thread.sleep(500)
        FamilyEvidence(ctx).use { it.writableDatabase.execSQL("DELETE FROM outbox") }
        prefs.edit().remove(cooldownKey).commit()
    }
    @After fun stop() {
        CloudRelay.disconnect(); Thread.sleep(300); relay?.server?.shutdown(); MovedClock.stop(); CloudRelay.endpoint = BuildConfig.RELAY_BASE_URL
    }
    private fun attempts() = FamilyEvidence(ctx).use { db -> db.readableDatabase.rawQuery("SELECT attempts FROM outbox WHERE scope=?", arrayOf(scope)).use { c -> buildList { while (c.moveToNext()) add(c.getInt(0)) } } }
    private fun waitFor(seconds: Int, condition: () -> Boolean): Boolean {
        val end = MovedClock.real + seconds * 1000L
        while (MovedClock.real < end) { if (condition()) return true; Thread.sleep(50) }
        return condition()
    }
    private fun online() { relay = FakeRelay().also { it.room(room).apply { registered = true; childKey = pair.childKey.trimEnd('=') }; it.server.start(port) } }
    private fun published() = relay!!.let { synchronized(it) { it.room(room).published.size } }
    private fun alert() = GuardEngine.sendAlertFromChild(ctx, "test_alert", "clock test", "invented text", bypassDedupe = true)

    @Test fun aFailedSendUnderAFutureDateNeitherBlocksTheConnectionNorTheQueue() {
        MovedClock.shift(monthMs); alert()
        assertTrue("the send failed offline", waitFor(30) { attempts().any { it > 0 } && prefs.getLong(cooldownKey, 0L) > MovedClock.real + monthMs - 1000 })
        Thread.sleep(500); MovedClock.shift(0); online()
        Thread.sleep(6_000)   // longer than the first ordinary reconnect wait
        CloudRelay.disconnect(); Thread.sleep(300)   // the connection object of a new process
        alert(); GuardEngine.pollChannelOnce(ctx)
        assertTrue("both records leave", waitFor(40) { published() >= 2 })
    }
    @Test fun aSendUnderAFutureDateDoesNotStopTheNextOneOnALiveConnection() {
        online(); alert(); assertTrue(waitFor(20) { published() == 1 })
        MovedClock.shift(monthMs); alert(); assertTrue(waitFor(20) { published() >= 2 })
        MovedClock.shift(0); Thread.sleep(200)
        val before = published(); alert()
        assertTrue(waitFor(14) { published() > before })
    }
    @Test fun theRepeatFilterDoesNotWaitForAFalseDate() {
        MovedClock.shift(monthMs); assertTrue(GuardEngine.shouldSendAlert("clock-key", 30_000L)); assertFalse(GuardEngine.shouldSendAlert("clock-key", 30_000L))
        MovedClock.shift(0); assertTrue(GuardEngine.shouldSendAlert("clock-key", 30_000L))
    }
    @Test fun theQueueRepairLeavesRealWaitsAndLifetimesAlone() {
        val now = MovedClock.real
        FamilyEvidence(ctx).use { db ->
            db.enqueue(scope, "a:0", "cipher"); db.enqueue(scope, "b:0", "cipher")
            db.writableDatabase.execSQL("UPDATE outbox SET retry_at=? WHERE id='a:0'", arrayOf(now + 3_600_000L))
            db.writableDatabase.execSQL("UPDATE outbox SET retry_at=? WHERE id='b:0'", arrayOf(now + monthMs))
            fun lifetimes() = db.readableDatabase.rawQuery("SELECT GROUP_CONCAT(expires) FROM outbox_lifetimes", null).use { it.moveToFirst(); it.getString(0) }
            val before = lifetimes(); db.repairClock(scope, now)
            assertEquals(listOf("b:0"), db.due(scope, now).map { it.id }); assertEquals(before, lifetimes())
        }
    }
}
