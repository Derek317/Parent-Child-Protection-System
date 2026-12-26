package app.family.igguard

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.util.UUID

/** The parent's key update reaches the child phone whole: a move that was interrupted is finished later with the new password and the import notice. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class KeyUpdateInterruptedTest : UploadTestBase() {
    private val parent = FamilySecurity.newSigningIdentity()
    private val newPassword = "AnotherPrivate731!"

    /** The parent's signed command, as the relay hands it over. */
    private fun update(next: String): RelayConsumption {
        val command = JSONObject().put("type", "key_rotated").put("scope", scope).put("command_id", UUID.randomUUID().toString()).put("ts_ms", System.currentTimeMillis())
            .put("new_token", next).put("new_pin", FamilySecurity.passwordVerifier(newPassword))
        return GuardEngine.processIncomingRelayLine(ctx, JSONObject().put("event", "message").put("id", UUID.randomUUID().toString())
            .put("message", GuardEngine.encryptPayload(token, FamilySecurity.signCommand(command, parent.privateKey).toString())).toString(), "child", null)
    }
    /** A waiting row that cannot be read stops the move half-way; the next use of the key finishes it. */
    private fun interruptedUpdate() {
        val old = scope; val next = UUID.randomUUID().toString()
        FamilyEvidence(ctx).use { it.enqueue(old, "broken:0", "unreadable") }
        assertEquals(RelayConsumption.RETRY, update(next)); assertTrue(prefs.contains("evidence_transition_json"))
        FamilyEvidence(ctx).use { it.acknowledge(old, "broken:0") }
        assertEquals("the move is finished, and the command is never read again", next, token); assertFalse(prefs.contains("evidence_transition_json"))
    }
    private fun imported() {
        val messages = JSONArray((1..4).map { JSONObject().put("sender_name", if (it % 2 == 0) "Bea Friend" else "Sam Teen").put("timestamp_ms", System.currentTimeMillis() - it * 3_600_000L).put("content", "invented $it") })
        val export = JSONObject().put("participants", JSONArray(listOf("Bea Friend", "Sam Teen").map { JSONObject().put("name", it) })).put("messages", messages)
        assertEquals(ImportResult.OK, InstagramImport.run(ctx, ByteArrayInputStream(export.toString().toByteArray())).result)
    }
    private fun known(command: () -> Unit) {
        prefs.edit().putString("parent_command_public_key", parent.publicKey).putString("parent_password_verifier", FamilySecurity.passwordVerifier(QrPairing.PASSWORD)).commit()
        assertTrue(GuardEngine.verifyParentPassword(ctx, QrPairing.PASSWORD)); command()
    }

    @Test fun anInterruptedKeyUpdateStillBringsTheNewPassword() = known {
        prefs.edit().putString("parent_master_password", "older").putString("parent_share_verifier", "older").commit()
        interruptedUpdate()
        assertTrue("the new master password works", GuardEngine.verifyParentPassword(ctx, newPassword))
        assertFalse("the old one no longer does", GuardEngine.verifyParentPassword(ctx, QrPairing.PASSWORD))
        for (key in listOf("parent_master_password", "parent_share_verifier")) assertFalse(key, prefs.contains(key))
    }
    @Test fun aKeyUpdateWithoutInterruptionBringsItToo() = known {
        val next = UUID.randomUUID().toString()
        assertEquals(RelayConsumption.CONSUMED, update(next)); assertEquals(next, token)
        assertTrue(GuardEngine.verifyParentPassword(ctx, newPassword)); assertFalse(GuardEngine.verifyParentPassword(ctx, QrPairing.PASSWORD))
        assertFalse("nothing had been imported", RiskLocal.importLost(ctx))
    }
    @Test fun anInterruptedKeyUpdateStillSaysThatTheImportMustBeDoneAgain() {
        activate(ScoresMethod.UPLOAD); imported()
        known { interruptedUpdate() }
        assertEquals("what was imported is gone", 0, count("risk_store")); assertTrue(RiskLocal.importLost(ctx))
    }
}
