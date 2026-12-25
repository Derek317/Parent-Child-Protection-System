package app.family.igguard

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

/** The two phones' clocks differ: what a report proves, and who is told. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PhoneClockDifferenceTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val token get() = GuardEngine.getOrCreateFamilyToken(ctx)
    private val scope get() = GuardEngine.getChannelTopic(ctx)
    private val kid = FamilySecurity.newSigningIdentity()
    private val minute = 60_000L
    private val hour = 60 * minute
    private val day = 24 * hour
    private val seen get() = prefs.getLong("parent_last_child_hb_ms", 0L)

    private fun anchor(value: Long?) = GuardEngine::class.java.getDeclaredField("relayAnchorMs").apply { isAccessible = true }.set(GuardEngine, value)
    @Before fun reset() {
        CloudRelay.disconnect(); prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db"); FamilyRelay.clockOffsetMs = 0L; anchor(null)
        TestKeyStore.privateKeys.clear(); TestKeyStore.certificates.clear(); GuardEngine.parentRelayReadySince = 0L
    }
    @After fun stop() { CloudRelay.disconnect(); anchor(null); FamilyRelay.clockOffsetMs = 0L }

    private fun parent() {
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD); token
        prefs.edit().putString("pinned_child_key", FamilySecurity.canonicalKeyText(kid.publicKey)).putBoolean("family_qr_only", true).commit()
    }
    private fun report(ts: Long, receipt: Long?, text: String = "x", sender: String = "子女手機定時回報") = JSONObject().put("type", "alert").put("event_id", UUID.randomUUID().toString())
        .put("capture_source", "app_or_visible_screen").put("reason", if (sender == "子女手機定時回報") "heartbeat_ok" else "test_alert").put("sender", sender).put("text", text)
        .put("ts_ms", ts).put("time", "x").apply { if (receipt != null) put("receipt_at", DeliveryHealth.receiptField(receipt)) }
    private fun deliver(r: JSONObject) = GuardEngine.processIncomingRelayLine(ctx, JSONObject().put("event", "message").put("id", UUID.randomUUID().toString()).put("message",
        GuardEngine.encryptPayload(token, ChildRecords.wrapForParent(r.toString(), r.getString("event_id"), GuardEngine.relayPublicKey(ctx), kid.publicKey, { FamilySecurity.signBytes(it, kid.privateKey) }, true).toString())).toString(), "parent", null)
    private fun near(expected: Long, actual: Long) = assertTrue("${(actual - expected) / 1000} s off", kotlin.math.abs(expected - actual) < 45_000L)
    private fun dateNotices() = GuardEngine.getParentAlerts(ctx).filter { it.optString("sender") == ChildRecords.DATE_SENDER }

    @Test fun aChildWhoseClockIsHoursSlowIsNotReportedMissing() {
        parent(); val now = System.currentTimeMillis()
        assertEquals(RelayConsumption.CONSUMED, deliver(report(now - 3 * hour, now - 60 * minute)))
        near(now, seen); assertFalse(GuardEngine.isChildHeartbeatOverdue(ctx))
    }

    @Test fun aReportHeldBackCountsOnlyForTheTimeOfItsReceipt() {
        parent(); val now = System.currentTimeMillis()
        // Signed by a phone 10 hours fast, kept back for 9 of them: its own date still says "now".
        assertEquals(RelayConsumption.CONSUMED, deliver(report(now + hour, now - 9 * hour)))
        near(now - 9 * hour + 100 * minute, seen); assertTrue(GuardEngine.isChildHeartbeatOverdue(ctx))
        assertTrue(GuardEngine.shouldFireHeartbeatMissingAlert(ctx))
        // The same without any receipt yet, and a record of another kind dated ahead: neither proves the present.
        deliver(report(now + 2 * hour, 0L)); deliver(report(now + 3 * hour, null, sender = "Pixel")); assertTrue(GuardEngine.isChildHeartbeatOverdue(ctx))
        // A receipt time that has not come yet proves nothing either.
        deliver(report(now + 4 * hour, now + hour)); assertTrue(GuardEngine.isChildHeartbeatOverdue(ctx))
        // A current receipt does, and arms the alert again.
        prefs.edit().putLong(DeliveryHealth.ECHO_MS, now - 9 * hour).commit()
        deliver(report(now + 10 * hour, now - 50 * minute)); near(now, seen); assertFalse(prefs.getBoolean("parent_hb_missing_alerted", true))
    }

    @Test fun aChildWithARightClockCountsAsBefore() {
        parent(); val now = System.currentTimeMillis()
        deliver(report(now - 30_000L, 0L)); near(now, seen)                       // no receipt yet
        prefs.edit().remove("parent_last_child_hb_ms").commit()
        deliver(report(now - 20_000L, now - 8 * hour)); near(now, seen)             // the parent phone was off for 8 hours
    }

    @Test fun aChildThatSendsNoReceiptTimeKeepsTheEarlierRule() {
        parent(); val now = System.currentTimeMillis()
        deliver(report(now + 3 * hour, null)); near(now, seen)
    }

    @Test fun theNewestStatusIsShownWhateverTheChildsClockSaid() {
        parent(); val now = System.currentTimeMillis(); fun status() = prefs.getString("parent_child_report_text", null)
        deliver(report(now + 5 * hour, now - 3 * hour, "first"))
        deliver(report(now - 60_000L, now - 2 * hour, "second")); assertEquals("the child's clock was corrected in between", "second", status())
        deliver(report(now + 4 * hour, now - 3 * hour, "late")); assertEquals("an earlier one that arrives late", "second", status())
        deliver(report(now - 30_000L, now - 2 * hour, "third")); assertEquals("third", status())
    }

    @Test fun theChildSendsBackTheTimeOfTheNewestReceipt() {
        val identity = FamilySecurity.newSigningIdentity(); QrPairing.pairChild(ctx, identity)
        fun field() = GuardEngine.deliveryHealthFields(ctx, UUID.randomUUID().toString(), System.currentTimeMillis()).getString("receipt_at")
        fun receipt(at: Long, by: FamilySecurity.SigningIdentity = identity) { val id = UUID.randomUUID().toString()
            val c = JSONObject().put("type", "alert_receipt").put("scope", scope).put("command_id", id).put("ts_ms", at).put("event_id", UUID.randomUUID().toString()).put("outcome", "stored")
            GuardEngine.processIncomingRelayLine(ctx, JSONObject().put("event", "message").put("id", UUID.randomUUID().toString())
                .put("message", GuardEngine.encryptPayload(token, Pairing.commandRecord(FamilySecurity.signCommand(c, by.privateKey), id).toString())).toString(), "child", null) }
        assertEquals("0000000000000", field())
        val now = System.currentTimeMillis()
        receipt(now - hour); assertEquals("${now - hour}", field())
        receipt(now - 2 * hour); assertEquals("an older one changes nothing", "${now - hour}", field())
        receipt(now, FamilySecurity.newSigningIdentity()); assertEquals("only the parent's", "${now - hour}", field())
        QrPairing.pairChild(ctx, identity, password = QrPairing.PASSWORD); assertEquals("a new pairing starts empty", "0000000000000", field())
    }

    // ---------------- a date more than a day off ----------------
    @Test fun aReportRefusedForItsDateTellsTheParentOnceAnHour() {
        parent(); val now = System.currentTimeMillis()
        assertEquals(RelayConsumption.REJECTED, deliver(report(now + 2 * day, 0L))); assertEquals(1, dateNotices().size)
        assertFalse("nothing of the record is repeated", dateNotices().single().toString().contains("子女手機定時回報"))
        assertFalse("not a sign of life", GuardEngine.hasChildHeartbeat(ctx))
        assertEquals(RelayConsumption.REJECTED, deliver(report(now - 40 * day, 0L))); assertEquals("once an hour", 1, dateNotices().size)
        prefs.edit().putLong("child_date_notice_ms", now - hour - 1).commit()
        assertEquals(RelayConsumption.REJECTED, deliver(report(now - 40 * day, 0L))); assertEquals("far behind too", 2, dateNotices().size)
    }

    @Test fun aRecordThatOnlyCameLateRaisesNoDateNotice() {
        parent(); val now = System.currentTimeMillis()
        assertEquals("five days without a relay", RelayConsumption.CONSUMED, deliver(report(now - 5 * day, now - 5 * day)))
        assertEquals("a week on the phone and a week at the relay", RelayConsumption.CONSUMED, deliver(report(now - 14 * day - hour, 0L)))
        assertTrue(dateNotices().isEmpty())
        assertEquals(RelayConsumption.REJECTED, deliver(report(now - 15 * day - 1, 0L)))
        assertEquals("one that is refused for its age does not vanish without a sign", 1, dateNotices().size)
    }

    private fun childHome(): Boolean {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try { return c.get().window.decorView.findViewWithTag<android.view.View>("child_clock_off") != null } finally { c.pause().stop().destroy() }
    }
    @Test fun theChildPhoneSaysThatItsOwnDateIsWrong() {
        AppConsent.accept(ctx, AppConsent.acknowledgments); QrPairing.pairChild(ctx)
        GuardEngine.relayTimeSeen(System.currentTimeMillis()); assertFalse(childHome())
        GuardEngine.relayTimeSeen(System.currentTimeMillis() - 2 * day); assertTrue(childHome())
        GuardEngine.relayTimeSeen(System.currentTimeMillis()); assertFalse("gone once the date is right", childHome())
        anchor(null); prefs.edit().putLong("relay_clock_offset_ms", -3 * hour).commit(); assertTrue("after a restart", childHome())
    }
}
