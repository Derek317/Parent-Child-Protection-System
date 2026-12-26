package app.family.igguard

import android.app.Application
import android.app.Dialog
import android.app.KeyguardManager
import android.content.Context
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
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
import java.util.UUID

/** The parent master password: only a verifier is stored, it can be changed for the same family, and no autofill service may keep it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MasterPasswordTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val old = "ParentPrivate928!"
    private val next = "ChosenAfter417!"
    @Before fun reset() {
        prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db"); Lang.choose(ctx, "zh")
        TestKeyStore.privateKeys.clear(); TestKeyStore.certificates.clear(); GuardEngine.forgetParentIdentityCache(); ParentUiAuthFixture.autoApprove = true
        shadowOf(ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).setIsDeviceSecure(true)
        GuardEngine.setFamilyToken(ctx, UUID.randomUUID().toString()); GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, old)
    }
    private fun works(password: String) = GuardEngine.verifyParentPassword(ctx, password)
    private fun report() = JSONObject().put("type", "alert").put("event_id", UUID.randomUUID().toString()).put("reason", "heartbeat_ok").put("sender", "x").put("text", "running").put("ts_ms", System.currentTimeMillis())
    private fun deliver(role: String, wire: String) = GuardEngine.processIncomingRelayLine(ctx, JSONObject().put("event", "message").put("id", UUID.randomUUID().toString()).put("message", wire).toString(), role, null)

    // ---------------- storage ----------------
    @Test fun onlyAVerifierIsStoredAndNothingInventsAPassword() {
        assertTrue(works(old)); assertFalse(works(next)); assertNull(GuardEngine.readableMasterPassword(ctx))
        for (value in prefs.all.values) assertFalse(value.toString().contains(old))
        prefs.edit().remove("parent_share_verifier").commit()
        assertTrue("a parent phone without a password asks for one", GuardEngine.newPasswordNeeded(ctx))
        assertThrows(IllegalStateException::class.java) { GuardEngine.parentPasswordVerifier(ctx) }
        assertFalse(works("")); assertFalse(prefs.contains("parent_master_password"))
    }
    @Test fun aReadablePasswordOfAnEarlierVersionStaysUntilWrittenDownAndKeepsWorking() {
        prefs.edit().remove("parent_share_verifier").putString("parent_master_password", old).commit()
        assertEquals(old, GuardEngine.readableMasterPassword(ctx)); assertFalse(GuardEngine.newPasswordNeeded(ctx)); assertTrue(works(old))
        GuardEngine.prepareMasterPasswordVerifier(ctx)
        assertTrue("computed at app start, so no later step waits for it", FamilySecurity.verifiesPassword(old, prefs.getString("parent_share_verifier", null)!!))
        val verifier = GuardEngine.parentPasswordVerifier(ctx)
        GuardEngine.forgetReadableMasterPassword(ctx)
        assertNull(GuardEngine.readableMasterPassword(ctx)); assertFalse(prefs.contains("parent_master_password"))
        assertEquals("the child phone's copy still fits", verifier, GuardEngine.parentPasswordVerifier(ctx)); assertTrue(works(old))
    }

    // ---------------- a new password for the same family ----------------
    @Test fun aNewPasswordReachesThePairedChildWithTheKeyUpdate() {
        PairedChild.pin(ctx); val parentKey = GuardEngine.relayPublicKey(ctx); val oldVerifier = GuardEngine.parentPasswordVerifier(ctx)
        val token = GuardEngine.getOrCreateFamilyToken(ctx); val scope = GuardEngine.getChannelTopic(ctx)
        assertEquals(GuardEngine.PasswordChange.SAME, GuardEngine.changeMasterPassword(ctx, old))
        assertThrows(IllegalArgumentException::class.java) { GuardEngine.changeMasterPassword(ctx, "short1") }
        assertEquals(GuardEngine.PasswordChange.SENT, GuardEngine.changeMasterPassword(ctx, next))
        assertTrue(works(next)); assertFalse(works(old)); assertTrue(GuardEngine.passwordChangePending(ctx))
        // The queued command carries this password: another change must wait, and sending again keeps it.
        assertEquals(GuardEngine.PasswordChange.BUSY, GuardEngine.changeMasterPassword(ctx, "ThirdChoice553!"))
        GuardEngine.rotateKeyAndNotifyChild(ctx, false); assertTrue(works(next)); assertTrue(GuardEngine.passwordChangePending(ctx))
        val frames = FamilyEvidence(ctx).use { it.due(scope, Long.MAX_VALUE, "parent") }
        for (frame in frames) GuardEngine.recordRelayAcceptance(ctx, scope, frame)
        val moved = GuardEngine.getOrCreateFamilyToken(ctx); assertNotEquals(token, moved)
        assertTrue("the relay took it, the child phone has not reported yet", GuardEngine.passwordChangePending(ctx))
        assertEquals(RelayConsumption.CONSUMED, deliver("parent", GuardEngine.encryptPayload(moved, PairedChild.signed(ctx, report()).toString())))
        assertFalse(GuardEngine.passwordChangePending(ctx)); assertTrue(works(next))
        // The child phone's side of the same command.
        GuardEngine.setFamilyToken(ctx, token); GuardEngine.setRole(ctx, "child")
        prefs.edit().putString("parent_command_public_key", parentKey).putString("parent_password_verifier", oldVerifier).commit(); assertTrue(works(old))
        for (frame in frames) assertEquals(RelayConsumption.CONSUMED, deliver("child", frame.wire))
        assertEquals(moved, GuardEngine.getOrCreateFamilyToken(ctx)); assertTrue(works(next)); assertFalse(works(old))
    }
    @Test fun aChangeThatCannotBeSentLeavesTheOldPassword() {
        PairedChild.pin(ctx); GuardEngine.relayPublicKey(ctx)
        TestKeyStore.privateKeys.clear() // the signing key is gone: the command cannot be signed
        assertEquals(GuardEngine.PasswordChange.NOT_SENT, GuardEngine.changeMasterPassword(ctx, next))
        assertTrue(works(old)); assertFalse(works(next)); assertFalse(GuardEngine.passwordChangePending(ctx))
    }
    @Test fun withoutAPairedChildItIsOnlyStoredHereAndAPendingPairingWaits() {
        assertEquals(GuardEngine.PasswordChange.DONE, GuardEngine.changeMasterPassword(ctx, next)); assertTrue(works(next)); assertFalse(GuardEngine.passwordChangePending(ctx))
        prefs.edit().putLong("child_pairing_pending_ms", System.currentTimeMillis()).commit()
        assertEquals(GuardEngine.PasswordChange.BUSY, GuardEngine.changeMasterPassword(ctx, old)); assertTrue(works(next))
    }

    // ---------------- screens ----------------
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun call(a: MainActivity, name: String, vararg args: Any?) = MainActivity::class.java.declaredMethods.first { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(a, *args)
    private fun answer(a: MainActivity) { idle(); MainActivity::class.java.getDeclaredMethod("onActivityResult", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, android.content.Intent::class.java).apply { isAccessible = true }.invoke(a, 9031, android.app.Activity.RESULT_OK, null); idle() }
    private fun views(d: Dialog = ShadowDialog.getLatestDialog()) = UiSupport.all(d.window!!.decorView)
    private fun waitFor(what: String, done: () -> Boolean) { repeat(200) { idle(); if (done()) return; Thread.sleep(50) }; fail("timed out: $what") }
    private fun withApp(body: (MainActivity) -> Unit) { val c = Robolectric.buildActivity(MainActivity::class.java).setup(); try { body(c.get()) } finally { c.pause().stop().destroy() } }
    private fun keySheet(a: MainActivity) { call(a, "navigateTo", "settings"); idle(); UiSupport.all(a.window.decorView).first { it.isClickable && it.contentDescription?.toString()?.startsWith("家長主密碼與金鑰") == true }.performClick(); idle() }

    @Test fun theKeySheetChangesThePasswordAndSaysThatTheChildPhoneStillHasTheOldOne() {
        PairedChild.pin(ctx); GuardEngine.relayPublicKey(ctx)
        withApp { a ->
            keySheet(a); assertTrue(views().filterIsInstance<Button>().none { it.text.contains("查看") })
            views().first { it.tag == "change_password" }.performClick(); answer(a)
            assertTrue(views().any { it.tag == "change_parent_password" })
            val field = views().filterIsInstance<EditText>().single(); val save = views().filterIsInstance<Button>().single { it.text.startsWith("儲存新密碼") }
            field.setText(old); save.performClick(); waitFor("the refusal") { save.isEnabled && views().filterIsInstance<TextView>().any { it.text.contains("這是目前的密碼") } }
            field.setText(next); save.performClick(); waitFor("the change") { GuardEngine.passwordChangePending(ctx) && !GuardEngine.passwordCheckRunning.get() }
            assertTrue(works(next)); keySheet(a)
            assertTrue(views().any { it.tag == "password_change_pending" })
        }
    }
    @Test fun whileMessagesAreStoredForAnalysisTheChangeSaysThatTheyAreDeleted() {
        PairedChild.pin(ctx); GuardEngine.relayPublicKey(ctx)
        withApp { a ->
            for (on in listOf(true, false)) {
                assertTrue(RiskLocal.saveParentPolicy(ctx, UUID.randomUUID().toString(), on, System.currentTimeMillis()))
                keySheet(a); views().first { it.tag == "change_password" }.performClick(); answer(a)
                val said = views().filterIsInstance<TextView>().any { it.text.toString() == ScoresUi.KEY_UPDATE_BODY }
                assertTrue(views().any { it.tag == "change_parent_password" }); assertEquals("mode on=$on", on, said); ShadowDialog.getLatestDialog().dismiss(); idle()
            }
        }
    }
    @Test fun aGeneratedPasswordCanBeReadAndWrittenDownButNotCopied() {
        prefs.edit().clear().commit()
        withApp { a ->
            call(a, "navigateTo", "parent_setup"); idle(); fun page() = UiSupport.all(a.window.decorView)
            val shown = page().first { it.tag == "new_password_shown" } as TextView; assertEquals(View.GONE, shown.visibility)
            page().filterIsInstance<Button>().single { it.text.toString() == "產生高強度密碼" }.performClick()
            val made = page().filterIsInstance<EditText>().single().text.toString()
            assertTrue(GuardEngine.isStrongPasswordValid(made)); assertEquals(View.VISIBLE, shown.visibility); assertEquals(made, shown.text.toString()); assertFalse(shown.isTextSelectable)
            assertTrue(page().first { it.tag == "write_password_down" }.isShown)
            (page().first { it.tag == "show_new_password" } as CheckBox).isChecked = false; assertEquals("", shown.text.toString())
        }
    }
    @Test fun aReadablePasswordIsShownOnceMoreAndThenRemoved() {
        prefs.edit().putString("parent_master_password", old).commit()
        withApp { a ->
            call(a, "navigateTo", "overview"); idle()
            val card = UiSupport.all(a.window.decorView).first { it.tag == "password_to_note" }
            UiSupport.all(card).filterIsInstance<Button>().single().performClick(); answer(a)
            val dialog = ShadowDialog.getLatestDialog() as android.app.AlertDialog
            assertTrue(views(dialog).filterIsInstance<TextView>().any { it.text.toString() == old })
            assertTrue("later keeps it", GuardEngine.readableMasterPassword(ctx) == old)
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
            waitFor("the removal") { GuardEngine.readableMasterPassword(ctx) == null }
            waitFor("the card goes") { UiSupport.all(a.window.decorView).none { it.tag == "password_to_note" } }
            assertTrue(works(old))
        }
    }
    /** A family from before QR pairing: its password was in a chat invitation, so a new one comes before the QR code. */
    @Test fun aPasswordFromAChatInvitationIsReplacedBeforeTheQrCode() {
        prefs.edit().putString("parent_master_password", old).putLong("parent_last_child_hb_ms", System.currentTimeMillis()).commit()
        fun pairing(a: MainActivity) = MainActivity::class.java.getDeclaredField("parentPairing").apply { isAccessible = true }.get(a)
        withApp { a ->
            call(a, "navigateTo", "overview"); idle()
            assertTrue(UiSupport.all(a.window.decorView).none { it.tag == "password_to_note" }); assertTrue(UiSupport.all(a.window.decorView).any { it.tag == "child_not_verified" })
            call(a, "showParentPairingSheet"); assertNull(pairing(a))
            assertTrue(views().any { it.tag == "new_parent_password" }); assertEquals("the child phone still asks for it", old, (views().first { it.tag == "old_password_shown" } as TextView).text.toString())
            views().filterIsInstance<EditText>().single().setText(next); views().filterIsInstance<Button>().single { it.text.startsWith("儲存新密碼") }.performClick()
            waitFor("the QR sheet") { pairing(a) != null }; assertTrue(works(next)); assertNull(GuardEngine.readableMasterPassword(ctx))
        }
    }

    // ---------------- typed on the child phone ----------------
    @Test fun noPasswordFieldIsOfferedToAutofill() {
        fun passwords(root: List<View>) = root.filterIsInstance<EditText>().filter { it.inputType and InputType.TYPE_MASK_VARIATION == InputType.TYPE_TEXT_VARIATION_PASSWORD }
        fun check(where: String, fields: List<EditText>) { assertTrue(where, fields.isNotEmpty()); for (f in fields) assertEquals(where, View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS, f.importantForAutofill) }
        GuardEngine.setRole(ctx, "unconfigured"); prefs.edit().clear().commit(); QrPairing.pairChild(ctx)
        val parent = FamilySecurity.newSigningIdentity(); val qr = QrPairing.bareParent(parent).start(parent.publicKey, System.currentTimeMillis()).qrText
        withApp { a ->
            call(a, "navigateTo", "unlock"); idle(); check("unlock", passwords(UiSupport.all(a.window.decorView)))
            call(a, "navigateTo", "role"); call(a, "selectEntryRole", "parent"); call(a, "continueEntryRole"); idle(); check("role change", passwords(views())); assertTrue(views().any { it.tag == "role_password" })
            call(a, "showChildPairingSheet"); call(a, "onQrScanned", qr); idle(); check("joining another family", passwords(views())); assertTrue(views().any { it.tag == "repair_password" })
        }
    }
}
