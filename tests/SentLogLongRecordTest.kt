package app.family.igguard

import android.app.Application
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.PublicKey
import java.security.cert.Certificate
import java.util.UUID

/** Child phone: a record too long for one frame leaves in parts, and the Sent log names what the whole record was. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SentLogLongRecordTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val scope get() = GuardEngine.getChannelTopic(ctx)

    @Before fun reset() {
        prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db")
        TestKeyStore.privateKeys.clear(); TestKeyStore.certificates.clear()
    }
    @After fun done() { TestKeyStore.chainFor = null }

    /** As long as the certificates of a phone with hardware attestation. */
    private fun longCertificate(public: PublicKey) = object : Certificate("X.509") {
        override fun getPublicKey(): PublicKey = public
        override fun getEncoded() = ByteArray(1500) { it.toByte() }
        override fun verify(key: PublicKey?) = throw UnsupportedOperationException()
        override fun verify(key: PublicKey?, provider: String?) = throw UnsupportedOperationException()
        override fun toString() = "Invented certificate"
    }
    private fun pair() { QrPairing.pairChild(ctx, FamilySecurity.newSigningIdentity()) }
    private fun clearQueue() = FamilyEvidence(ctx).use { it.discardPending(scope) }
    private fun longTrustedList() = prefs.edit().putString("trusted_csv", (1..150).joinToString(",") { "invented_contact_$it" }).commit()
    private fun waiting() = FamilyEvidence(ctx).use { it.due(scope, Long.MAX_VALUE) }
    private fun accept(frames: List<PendingEvidence>) = frames.forEach { GuardEngine.recordRelayAcceptance(ctx, scope, it) }
    /** What the log says once the relay has every frame. The records must be long ones. */
    private fun logged(): List<String> {
        val frames = waiting(); assertTrue("in parts", frames.groupBy { it.id.substringBeforeLast(':') }.values.all { it.size > 1 })
        accept(frames.dropLast(1)); accept(frames.takeLast(1)); accept(waiting())
        return kinds()
    }
    private fun kinds() = FamilyEvidence(ctx).use { it.sentLog(scope) }.map { it.kind }

    @Test fun theFirstRecordAfterPairingIsNotCalledAMessage() {
        TestKeyStore.chainFor = { public -> Array(3) { longCertificate(public) } }
        pair(); assertEquals(listOf("alert"), logged())
    }
    @Test fun aCheckInWithALongTrustedListIsACheckIn() {
        pair(); clearQueue(); longTrustedList()
        GuardEngine.sendAlertFromChild(ctx, "heartbeat_ok", "子女手機定時回報", "status", bypassDedupe = true)
        assertEquals(listOf("heartbeat"), logged())
    }
    @Test fun aLongAlertWithoutMessageTextIsAnAlertAlsoWhenItsPartsArriveOutOfOrder() {
        pair(); clearQueue(); longTrustedList()
        GuardEngine.sendAlertFromChild(ctx, "stranger_message", "invented_peer", "", bypassDedupe = true)
        val frames = waiting(); assertTrue(frames.size > 2); accept(frames.reversed()); assertEquals(listOf("alert"), kinds())
    }
    @Test fun aLongMessageIsStillCalledAMessage() {
        pair(); clearQueue()
        prefs.edit().putString("capture_policy_id", UUID.randomUUID().toString()).commit(); assertTrue(GuardEngine.confirmFullCapture(ctx, textWording = true)); clearQueue()
        assertEquals(1, GuardEngine.captureMessages(ctx, listOf(CapturedText("invented_peer", "invented words ".repeat(120), "incoming", author = "invented_peer", sourceKey = "k1"))).size)
        assertEquals(listOf("message"), logged())
    }
    @Test fun aRecordWhosePartsCannotBeReadAnyMoreIsListedWithoutAGuess() {
        pair(); clearQueue(); longTrustedList()
        GuardEngine.sendAlertFromChild(ctx, "heartbeat_ok", "子女手機定時回報", "status", bypassDedupe = true)
        val frames = waiting(); accept(frames.dropLast(1))
        FamilyEvidence(ctx).use { it.acknowledge(scope, frames.first().id) }
        accept(frames.takeLast(1)); assertEquals(listOf("unknown"), kinds())
    }
    /** A family paired before parent commands were signed gets no receipts: nothing waits once the relay has the record. */
    @Test fun aLongCheckInWithoutReceiptsIsNamedToo() {
        GuardEngine.setFamilyToken(ctx, UUID.randomUUID().toString()); GuardEngine.setRole(ctx, "child"); longTrustedList(); clearQueue()
        assertFalse(GuardEngine.hasSecureParentCommands(ctx))
        GuardEngine.sendAlertFromChild(ctx, "heartbeat_ok", "子女手機定時回報", "status", bypassDedupe = true)
        assertTrue(waiting().none { it.waitForReceipt }); assertEquals(listOf("heartbeat"), logged()); assertTrue(waiting().isEmpty())
    }
}
