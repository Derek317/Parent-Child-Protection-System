package app.family.igguard

import android.app.Notification
import android.app.NotificationManager
import android.widget.Button
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.UUID

/** What the child agreed to is what applies, also after the mode ends or the phone is paired again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AgreementTest : UploadTestBase() {
    private val nm get() = ctx.getSystemService(NotificationManager::class.java)
    private fun titles() = shadowOf(nm).allNotifications.map { it.extras.getCharSequence(Notification.EXTRA_TITLE).toString() }
    @Before fun english() { Lang.choose(ctx, "en"); GuardEngine.captureServicesAvailable = true }
    @After fun back() { Lang.choose(ctx, "auto"); GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES }
    private fun confirmOnTheSheet(beforeTap: () -> Unit = {}): String {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            MainActivity::class.java.declaredMethods.first { it.name == "showFullCaptureNotice" }.apply { isAccessible = true }.invoke(c.get(), UiSupport.theme(c.get()))
            val sheet = ShadowDialog.getLatestDialog().window!!.decorView; val text = UiSupport.texts(sheet).joinToString("\n")
            beforeTap()
            UiSupport.all(sheet).filterIsInstance<Button>().single { it.text.toString() == "I understand, turn on two-way capture" }.performClick()
            return text
        } finally { c.pause().stop().destroy() }
    }
    private fun outgoing() = GuardEngine.captureMessages(ctx, listOf(CapturedText("invented_friend", "invented own words", "outgoing", "me", "", "notification", System.currentTimeMillis(), UUID.randomUUID().toString(), false, "direct")))
    private fun scoresModeWithoutTwoWay() {
        prefs.edit().remove("capture_local_ack_id").commit(); installModel()
        RiskLocal.receivePolicy(ctx, UUID.randomUUID().toString(), true, ScoresMethod.CAPTURE); assertTrue(RiskLocal.accept(ctx)); assertFalse(GuardEngine.fullCaptureEnabled(ctx))
    }

    @Test fun aConfirmationOfTheScoresOnlyWordingEndsWithTheMode() {
        scoresModeWithoutTwoWay()
        assertTrue(confirmOnTheSheet().contains("it does not send message text to your parent")); assertTrue(GuardEngine.fullCaptureEnabled(ctx))
        switchOff()
        assertFalse("the normal wording was never confirmed", GuardEngine.fullCaptureEnabled(ctx)); assertTrue(outgoing().isEmpty())
        assertFalse(confirmOnTheSheet().contains("it does not send message text to your parent")); assertTrue(GuardEngine.fullCaptureEnabled(ctx))
    }
    @Test fun aConfirmationOfTheNormalWordingOutlivesTheMode() {
        prefs.edit().remove("capture_local_ack_id").commit(); confirmOnTheSheet(); assertTrue(GuardEngine.fullCaptureEnabled(ctx))
        activate(ScoresMethod.CAPTURE); switchOff(); assertTrue(GuardEngine.fullCaptureEnabled(ctx))
    }
    @Test fun theModeEndingWhileItsSheetIsOpenRefusesThatConfirmation() {
        scoresModeWithoutTwoWay(); confirmOnTheSheet { switchOff() }; assertFalse(GuardEngine.fullCaptureEnabled(ctx))
    }

    private fun pairedAgain(method: String?, leaveFirst: Boolean) {
        if (method != null) activate(method)
        if (leaveFirst) GuardEngine.setRole(ctx, "unconfigured")
        prefs.edit().putString("parent_password_verifier", FamilySecurity.passwordVerifier(QrPairing.PASSWORD)).commit()
        QrPairing.pairChild(ctx, password = if (leaveFirst) null else QrPairing.PASSWORD)
        assertFalse(RiskLocal.contentFree(ctx)); assertFalse("an earlier confirmation never carries over", GuardEngine.fullCaptureEnabled(ctx)); assertTrue(outgoing().isEmpty())
    }
    @Test fun pairingAgainAfterManualUploadHoldsCaptureAndTellsTheChild() {
        for (leave in listOf(false, true)) {
            resetChild(); nm.cancelAll(); pairedAgain(ScoresMethod.UPLOAD, leave)
            assertTrue(RiskLocal.captureHeld(ctx)); assertEquals("off", RiskLocal.pendingChangeNotice(ctx)); assertTrue(titles().toString(), titles().any { it.contains("ended with the new pairing") })
        }
    }
    @Test fun pairingAgainAfterScoresOnlyCaptureTellsTheChild() {
        pairedAgain(ScoresMethod.CAPTURE, false)
        assertFalse(RiskLocal.captureHeld(ctx)); assertEquals("off", RiskLocal.pendingChangeNotice(ctx)); assertTrue(titles().any { it.contains("ended with the new pairing") })
    }
    @Test fun aHeldCaptureStaysHeldAfterPairingAgain() {
        activate(ScoresMethod.UPLOAD); switchOff(); assertTrue(RiskLocal.captureHeld(ctx)); pairedAgain(null, true); assertTrue(RiskLocal.captureHeld(ctx))
    }
    @Test fun aPhoneWithoutAnAgreementIsToldNothing() {
        pairedAgain(null, false); assertFalse(RiskLocal.captureHeld(ctx)); assertNull(RiskLocal.pendingChangeNotice(ctx)); assertTrue(titles().none { it.contains("ended with the new pairing") })
    }

    /** The parent's setting reaches a newly paired child with its first verified record. */
    private fun firstRecord(enabled: Boolean): List<String> {
        TestKeyStore.privateKeys.clear(); TestKeyStore.certificates.clear(); GuardEngine.setRole(ctx, "unconfigured"); val parent = FamilySecurity.newSigningIdentity()
        val r = QrPairing.pairChild(ctx, parent); GuardEngine.sendAlertFromChild(ctx, "test_alert", "child", "invented", bypassDedupe = true)
        val wires = FamilyEvidence(ctx).use { db -> db.readableDatabase.rawQuery("SELECT wire FROM outbox WHERE scope=? ORDER BY rowid", arrayOf(scope)).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } } }
        prefs.edit().putString("parent_signing_private", parent.privateKey).putString("parent_signing_public", parent.publicKey).putString("pinned_child_key", FamilySecurity.canonicalKeyText(r.childKey))
            .putLong("child_pairing_pending_ms", System.currentTimeMillis()).putString("parent_master_password", QrPairing.PASSWORD).remove("parent_password_verifier").commit()
        GuardEngine.forgetParentIdentityCache(); GuardEngine.setRole(ctx, "parent"); assertEquals(parent.publicKey, GuardEngine.relayPublicKey(ctx))
        RiskLocal.saveParentPolicy(ctx, "policy-kept", enabled, System.currentTimeMillis(), ScoresMethod.UPLOAD)
        for (wire in wires) assertEquals(RelayConsumption.CONSUMED, GuardEngine.processIncomingRelayLine(ctx, JSONObject().put("event", "message").put("id", UUID.randomUUID().toString()).put("message", wire).toString(), "parent", null))
        assertFalse(GuardEngine.childPairingPending(ctx))
        return FamilyEvidence(ctx).use { it.due(scope, Long.MAX_VALUE, "parent") }.mapNotNull { GuardEngine.decryptPayload(token, it.wire)?.optJSONObject("envelope") }
            .map { JSONObject(it.getString("payload")) }.filter { it.optString("type") == "scores_mode_policy" }.map { it.getString("policy_id") + ":" + it.optString("method") }
    }
    @Test fun theParentSendsItsScoresSettingOnceToANewChild() = assertEquals(listOf("policy-kept:upload"), firstRecord(true))
    @Test fun aSettingThatIsOffIsNotSent() = assertEquals(emptyList<String>(), firstRecord(false))
}
