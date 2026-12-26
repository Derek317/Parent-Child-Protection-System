package app.family.igguard

import android.app.Application
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** How long a phone keeps what it could not deliver: 7 days on the child phone, 3 days for the parent's commands. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ChildQueueLifetimeTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val day = 86_400_000L
    @Before fun reset() { LocalVault.preferences(ctx).edit().clear().commit(); ctx.deleteDatabase("family_evidence.db") }

    @Test fun anAlertOutlivesARelayOutageOfSixDaysAndAParentCommandKeepsThreeDays() {
        FamilyEvidence(ctx).use { db ->
            db.enqueueBatch("f", listOf("alert:0" to "cipher"), true)
            db.enqueueBatch("f", listOf("control:c:0" to "cipher"), false, "parent", "control")
            val now = System.currentTimeMillis()
            db.pruneExpired("f", now + 3 * day)
            assertTrue("the alert still waits", db.hasQueuedEvent("f", "alert")); assertFalse("the command is over", db.hasQueuedEvent("f", "control:c"))
            db.pruneExpired("f", now + 7 * day - 60_000L); assertTrue(db.hasQueuedEvent("f", "alert"))
            db.pruneExpired("f", now + 7 * day); assertFalse(db.hasQueuedEvent("f", "alert"))
        }
    }

    @Test fun discardingStillDeletesEverythingAtOnce() {
        FamilyEvidence(ctx).use { db ->
            db.enqueueBatch("f", listOf("alert:0" to "cipher", "alert:1" to "cipher"), true); db.enqueueBatch("f", listOf("chat:0" to "cipher"), true, kind = "data")
            db.discardPending("f")
            assertEquals(0, db.pendingCount("f")); assertTrue(db.due("f", Long.MAX_VALUE).isEmpty())
            db.enqueue("f", "alert:0", "cipher"); assertEquals("a discarded record does not come back", 0, db.pendingCount("f"))
        }
    }

    /** A row queued before the update keeps the 3 days it was queued under, and its age is still right. */
    @Test fun aRowQueuedBeforeTheUpdateKeepsItsDeadlineAndItsAge() {
        val queued = System.currentTimeMillis() - day
        FamilyEvidence(ctx).use { db ->
            db.enqueueBatch("f", listOf("old:0" to "cipher"), true)
            val sql = db.writableDatabase
            sql.execSQL("DROP TABLE outbox_lifetimes")
            sql.execSQL("CREATE TABLE outbox_lifetimes(scope TEXT NOT NULL,id TEXT NOT NULL,expires INTEGER NOT NULL,blocked INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(scope,id))")
            sql.execSQL("INSERT INTO outbox_lifetimes(scope,id,expires) VALUES('f','old',?)", arrayOf(queued + 3 * day))
            sql.version = 13
        }
        FamilyEvidence(ctx).use { db ->
            assertEquals(queued, db.enqueuedAt("f", "old")); assertEquals(1 to queued, db.receiptWaiting("f", emptySet()))
            val before = System.currentTimeMillis(); db.enqueueBatch("f", listOf("new:0" to "cipher"), true)
            assertTrue(db.enqueuedAt("f", "new")!! in before..System.currentTimeMillis())
            db.rotate("f", "g") { it }
            assertEquals("a key change keeps both", 2 to queued, db.receiptWaiting("g", emptySet())); assertTrue(db.enqueuedAt("g", "new")!! >= before)
            db.pruneExpired("g", queued + 3 * day); assertFalse(db.hasQueuedEvent("g", "old")); assertTrue(db.hasQueuedEvent("g", "new"))
        }
    }

    /** A record the child still sends is one the parent still accepts. */
    @Test fun theParentAcceptsARecordThatWaitedOnTheChildPhoneAndThenAtTheRelay() {
        val root = java.io.File(requireNotNull(System.getProperty("igguard.protocol.vector"))).parentFile.resolve("../..").canonicalFile
        val queue = requireNotNull(Regex("""CHILD_PENDING_TTL=(\d+)\*DAY\b""").find(root.resolve("FamilyEvidence.kt").readText())).groupValues[1].toLong()
        val relay = requireNotNull(Regex("(?m)^const TTL = (\\d+) \\* 24 \\* 60 \\* 60 \\* 1000;").find(root.resolve("relay/src/worker.js").readText())).groupValues[1].toLong()
        assertTrue("$queue + $relay days", FamilySecurity.CONTENT_RECORD_WINDOW_MS >= (queue + relay + 1) * day)
    }
}
