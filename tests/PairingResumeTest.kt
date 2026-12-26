package app.family.igguard

import android.app.Application
import android.widget.Button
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
import org.robolectric.shadows.ShadowDialog

/** A child who stopped capture earlier: joining a family starts it again only after the join page said so and Join was pressed there. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PairingResumeTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    @Before fun reset() { prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db"); GuardEngine.forgetLivePairingsForTest(); Lang.choose(ctx, "zh") }
    private fun stoppedAndLeft() { QrPairing.pairChild(ctx); GuardEngine.withdrawCollection(ctx); GuardEngine.setRole(ctx, "unconfigured"); assertTrue(GuardEngine.captureStoppedHere(ctx)) }
    private fun reasons() = FamilyEvidence(ctx).use { it.due(GuardEngine.getChannelTopic(ctx), Long.MAX_VALUE, "child") }
        .mapNotNull { GuardEngine.decryptPayload(GuardEngine.getOrCreateFamilyToken(ctx), it.wire)?.optString("child_signed")?.takeIf(String::isNotEmpty) }.map { JSONObject(it).optString("reason") }

    @Test fun anEarlierStopIsNotUndoneWithoutAgreement() {
        stoppedAndLeft()
        val identity = FamilySecurity.newSigningIdentity(); val key = FamilySecurity.createChildSigningKey(ctx)
        val result = ChildPairing.Result(java.util.UUID.randomUUID().toString(), FamilySecurity.passwordVerifier(QrPairing.PASSWORD), identity.publicKey, key.alias, key.publicKey)
        assertFalse(GuardEngine.completeChildPairing(ctx, result))
        assertEquals("unconfigured", GuardEngine.getRole(ctx)); assertTrue(GuardEngine.captureStoppedHere(ctx))
    }
    @Test fun withAgreementTheFirstReportReachesTheParent() {
        stoppedAndLeft(); QrPairing.pairChild(ctx, resumeAgreed = true)
        assertTrue(GuardEngine.collectionAllowed(ctx)); assertTrue(reasons().toString(), "pairing_verified" in reasons())
    }
    @Test fun theJoinPageSaysThatJoiningStartsItAgain() {
        val parent = FamilySecurity.newSigningIdentity()
        for (stopped in listOf(false, true)) {
            reset(); if (stopped) stoppedAndLeft()
            val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get()
            try {
                fun call(name: String, vararg args: Any?) = MainActivity::class.java.declaredMethods.first { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(a, *args)
                call("showChildPairingSheet"); call("onQrScanned", QrPairing.bareParent(parent).start(parent.publicKey, System.currentTimeMillis()).qrText); shadowOf(android.os.Looper.getMainLooper()).idle()
                val views = UiSupport.all(ShadowDialog.getLatestDialog().window!!.decorView)
                assertEquals(stopped, views.any { it.tag == "join_restarts" })
                assertEquals(if (stopped) "重新開始並加入 · Start again and join" else "加入此家庭 · Join this family", (views.first { it.tag == "join_family" } as Button).text.toString())
            } finally { c.pause().stop().destroy() }
        }
    }
}
