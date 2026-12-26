package app.family.igguard

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.util.UUID

/** The parent's key update reaches the child phone whole: a move that was interrupted is finished later with the new password and the import notice. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class KeyUpdateInterruptedTest : UploadTestBase() {
    private val parent = FamilySecurity.newSigningIdentity()
    private val newPassword = "AnotherPrivate731!"
    private val manager get() = ctx.getSystemService(android.app.NotificationManager::class.java)
    private fun told() = shadowOf(manager).allNotifications.count { it.extras.getCharSequence("android.title").toString() == ScoresChildCopy.KEY_CHANGED_TITLE }
    @After fun forgetTheImport() = InstagramImport.dismiss()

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
        InstagramImport.last = InstagramImport.run(ctx, ByteArrayInputStream(export.toString().toByteArray())); assertEquals(ImportResult.OK, InstagramImport.last!!.result)
        manager.cancelAll()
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
        assertNull("the card does not also show the result of the import that is gone", InstagramImport.last)
        assertEquals("the teen is told", 1, told())
    }
    @Test fun theNoticeIsNotPostedWhileTheImportCouldNotBeDeleted() {
        fun failDeletes(on: Boolean) = FamilyEvidence(ctx).use { it.writableDatabase.execSQL(if (on) "CREATE TRIGGER keep_rows BEFORE DELETE ON risk_store BEGIN SELECT RAISE(ABORT,'forced'); END" else "DROP TRIGGER keep_rows") }
        activate(ScoresMethod.UPLOAD); imported()
        known {
            val next = UUID.randomUUID().toString(); failDeletes(true)
            FamilyEvidence(ctx).use { it.enqueue(scope, "broken:0", "unreadable") }
            assertEquals(RelayConsumption.RETRY, update(next)); assertTrue(count("risk_store") > 0)
            assertEquals("nothing says that it was deleted", 0, told())
            failDeletes(false); FamilyEvidence(ctx).use { db -> db.writableDatabase.execSQL("DELETE FROM outbox WHERE wire='unreadable'") }
            assertEquals(next, token); RiskLocal.maintain(ctx); assertEquals(0, count("risk_store")); assertTrue(RiskLocal.importLost(ctx))
        }
    }
    /** The process ends when the deletion is stored, before the new key is written down; the relay then hands the command over again. */
    @Test fun aKeyUpdateStoppedRightAfterTheDeletionStillSaysThatTheImportMustBeDoneAgain() {
        class Ended : Error()
        activate(ScoresMethod.UPLOAD); imported()
        known {
            val next = UUID.randomUUID().toString()
            val end = android.content.SharedPreferences.OnSharedPreferenceChangeListener { p, key -> if (key == "scores_imported" && !p.contains(key)) throw Ended() }
            assertTrue(prefs.contains("scores_imported")); prefs.registerOnSharedPreferenceChangeListener(end)
            try { update(next); fail("the process must end") } catch (_: Ended) {} finally { prefs.unregisterOnSharedPreferenceChangeListener(end) }
            assertEquals("what was imported is gone", 0, count("risk_store")); assertNotEquals(next, token)
            assertEquals(RelayConsumption.CONSUMED, update(next)); assertEquals(next, token)
            assertTrue(RiskLocal.importLost(ctx)); assertNull(InstagramImport.last)
        }
    }
}
