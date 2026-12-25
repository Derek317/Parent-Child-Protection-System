package app.family.igguard

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.View
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A new family key re-encrypts the whole archive: never on the thread that draws, and never with that thread waiting for it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ArchiveMoveTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val token get() = GuardEngine.getOrCreateFamilyToken(ctx)
    @Before fun reset() {
        ParentUiAuthFixture.autoApprove = true; prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db"); Lang.choose(ctx, "zh")
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD); PairedChild.pin(ctx)
        FamilyEvidence(ctx).use { it.append(GuardEngine.getChannelTopic(ctx), "e1", JSONObject().put("type", "alert").put("event_id", "e1").put("ts_ms", System.currentTimeMillis()).put("reason", "stranger_message").put("sender", "someone").put("text", "kept words")) }
    }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun later(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
    private fun shows(a: MainActivity, tag: String) = UiSupport.all(a.window.decorView).any { it.tag == tag }
    private fun words() = GuardEngine.getParentAlerts(ctx).map { it.optString("text") }

    /** The other thread holds the lock of the whole engine for up to 20 seconds: every way into the screen must return at once meanwhile. */
    @Test fun theScreenStaysFreeWhileTheArchiveMoves() {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get(); idle(); assertFalse(shows(a, "moving_archive"))
        val lock = GuardEngine::class.java.getDeclaredField("pollLock").apply { isAccessible = true }.get(GuardEngine)!!
        val held = CountDownLatch(1); val release = CountDownLatch(1); var ended: Boolean? = null
        try {
            GuardEngine.moveArchive({ synchronized(lock) { held.countDown(); release.await(20, TimeUnit.SECONDS) } }) { ended = it }
            assertTrue(held.await(5, TimeUnit.SECONDS)); val began = System.nanoTime()
            later(6_000); assertTrue("it says what is going on", shows(a, "moving_archive")); assertFalse(shows(a, "parent_privacy_lock"))
            ctx.sendBroadcast(Intent(GuardEngine.ACTION_UI_REFRESH).setPackage(ctx.packageName)); later(1_000)
            c.newIntent(Intent("app.family.igguard.OPEN_EVIDENCE").setData(android.net.Uri.parse("igguard://evidence/a/b"))); later(1_000)
            c.pause().stop(); later(1_000); c.restart().start().resume(); later(1_000); assertTrue(shows(a, "moving_archive"))
            val service = Robolectric.buildService(ParentAlertService::class.java).create(); service.get().onStartCommand(null, 0, 1); later(61_000); service.destroy()
            val second = Robolectric.buildActivity(MainActivity::class.java).setup(); later(1_000); assertTrue(shows(second.get(), "moving_archive")); second.pause().stop().destroy()
            assertTrue("nothing waited for the move", TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - began) < 15)
            assertEquals(1L, release.count); assertTrue(GuardEngine.archiveMoving)
        } finally { release.countDown() }
        awaitArchiveMove(); later(1_000); assertEquals(true, ended); assertFalse(shows(a, "moving_archive"))
        c.pause().stop().destroy()
    }
    @Test fun aMoveCutOffByTheSystemIsFinishedOffTheMainThreadAtTheNextStart() {
        val old = token; val next = UUID.randomUUID().toString()
        prefs.edit().putString("evidence_transition_json", JSONObject().put("old_token", old).put("new_token", next).put("prefs", JSONObject()).toString()).commit()
        MainActivity::class.java.getDeclaredField("archiveMoveTried").apply { isAccessible = true }.set(null, false)
        val c = Robolectric.buildActivity(MainActivity::class.java).create(); val a = c.get(); assertTrue(shows(a, "moving_archive"))
        assertTrue("on a thread of its own", GuardEngine.archiveMoving)
        awaitArchiveMove(); assertFalse(prefs.contains("evidence_transition_json")); assertEquals(next, token); assertEquals(listOf("kept words"), words())
        c.destroy()
    }
    @Test fun aFailedMoveChangesNothingAndDoesNotRunInACircle() {
        val before = token
        GuardEngine.moveArchive<Boolean>({ error("cannot") }) { assertNull(it) }; awaitArchiveMove(); assertFalse(GuardEngine.archiveMoving); assertEquals(before, token); assertEquals(listOf("kept words"), words())
        var again = 0; GuardEngine.moveArchive({ Thread.sleep(100); true }) { again++ }; GuardEngine.moveArchive({ true }) { again += 10 }; awaitArchiveMove(); assertEquals("one at a time", 1, again)
    }
}
