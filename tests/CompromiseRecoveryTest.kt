package app.family.igguard

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
class CompromiseRecoveryTest {
    private val ctx:Application get()=RuntimeEnvironment.getApplication()
    @Before fun reset(){LocalVault.preferences(ctx).edit().clear().commit();ctx.deleteDatabase("family_evidence.db");GuardEngine.setRole(ctx,"parent")}
    private fun recover():String {
        val method=GuardEngine::class.java.getDeclaredMethod("createFreshFamilyForRecovery",android.content.Context::class.java)
        return method.invoke(GuardEngine,ctx) as String
    }
    @Test fun freshRecoveryDoesNotSendNewSecretsThroughOldChannelAndKeepsLocalArchive(){
        val old=GuardEngine.getOrCreateFamilyToken(ctx);val scope=GuardEngine.getChannelTopic(ctx)
        val oldPublic=GuardEngine.relayPublicKey(ctx)
        FamilyEvidence(ctx).use{db->
            db.append(scope,"old-record",JSONObject().put("type","alert").put("text","retained old family record").put("reason","stranger_message").put("ts_ms",System.currentTimeMillis()))
            db.enqueue(scope,"pending:0",GuardEngine.encryptPayload(old,"{\"private\":true}"),role="parent",kind="control")
        }
        val fresh=recover()
        assertNotEquals(old,fresh);assertNotEquals(oldPublic,GuardEngine.relayPublicKey(ctx))
        assertEquals("parent",GuardEngine.getRole(ctx))
        FamilyEvidence(ctx).use{db->assertEquals(0,db.pendingCount(scope));assertNotNull(db.find(scope,"old-record"));assertEquals(0,db.pendingCount(GuardEngine.getChannelTopic(ctx)))}
        assertFalse(LocalVault.preferences(ctx).contains("pending_rotation_json"))
        assertFalse(LocalVault.preferences(ctx).contains("parent_signing_private"))
    }
    @Test fun roomsOfTheOldSigningKeyAreForgottenWithIt(){
        GuardEngine.getOrCreateFamilyToken(ctx)
        val prefs=LocalVault.preferences(ctx);prefs.edit().putStringSet("replaced_family_rooms",setOf("1:${java.util.UUID.randomUUID()}")).commit()
        recover();assertFalse(prefs.contains("replaced_family_rooms"))
    }
    @Test fun theRemovedPasswordIsNotAcceptedAsTheNewOne(){
        GuardEngine.getOrCreateFamilyToken(ctx);GuardEngine.setPin(ctx,"FirstPass928!x");recover()
        assertThrows(IllegalArgumentException::class.java){GuardEngine.setPin(ctx,"FirstPass928!x")}
        assertTrue(GuardEngine.newPasswordNeeded(ctx))
        GuardEngine.setPin(ctx,"OtherPass417!y");assertFalse(GuardEngine.newPasswordNeeded(ctx))
        assertFalse("nothing of the old password is kept",LocalVault.preferences(ctx).contains("retired_password_verifier"))
    }
    @Test fun interruptedRecoveryReplaysBeforeAndAfterKeyActivationWithoutLosingArchive(){
        for(activated in listOf(false,true)) {
            reset()
            val old=GuardEngine.getOrCreateFamilyToken(ctx);val scope=GuardEngine.getChannelTopic(ctx)
            FamilyEvidence(ctx).use{db->
                db.append(scope,"before-crash",JSONObject().put("type","alert").put("reason","stranger_message").put("text","old archive").put("ts_ms",System.currentTimeMillis()))
                db.enqueue(scope,"old-pending:0","old cipher")
            }
            val staged=FamilySecurity.stageFreshParentIdentity(ctx)
            val fresh=java.util.UUID.randomUUID().toString()
            val journal=JSONObject().put("old_token",old).put("new_token",fresh)
                .put("signing_ref",staged.privateKey).put("public_key",staged.publicKey)
            assertTrue(LocalVault.preferences(ctx).edit().putString("fresh_family_recovery_json",journal.toString()).commit())
            if(activated)FamilySecurity.activateParentIdentity(ctx,staged)
            // The next ordinary lookup must finish the interrupted transaction, then stay idempotent.
            assertEquals(fresh,GuardEngine.getOrCreateFamilyToken(ctx))
            assertEquals(staged.publicKey,GuardEngine.relayPublicKey(ctx))
            assertEquals(fresh,GuardEngine.getOrCreateFamilyToken(ctx))
            assertFalse(LocalVault.preferences(ctx).contains("fresh_family_recovery_json"))
            FamilyEvidence(ctx).use{db->assertNotNull(db.find(scope,"before-crash"));assertEquals(0,db.pendingCount(scope))}
        }
    }
    @Test fun failedFreshKeyGenerationRetainsWorkingOldFamily(){
        val old=GuardEngine.getOrCreateFamilyToken(ctx);val oldPublic=GuardEngine.relayPublicKey(ctx)
        TestKeyStore.failEcGeneration=true
        try {recover();fail("Expected failure")}catch(_:java.lang.reflect.InvocationTargetException){}finally{TestKeyStore.failEcGeneration=false}
        assertEquals(old,GuardEngine.getOrCreateFamilyToken(ctx));assertEquals(oldPublic,GuardEngine.relayPublicKey(ctx))
    }

    // ---- the new master password comes before any new pairing ----
    private val prefs get()=LocalVault.preferences(ctx)
    private val noted="NotedParent928!"
    private val chosen="ChosenAfter417!"
    private fun recovered() {GuardEngine.setPin(ctx,noted);recover()}
    private fun interrupted(activated:Boolean) {
        GuardEngine.setPin(ctx,noted)
        val staged=FamilySecurity.stageFreshParentIdentity(ctx)
        val journal=JSONObject().put("old_token",GuardEngine.getOrCreateFamilyToken(ctx)).put("new_token",java.util.UUID.randomUUID().toString())
            .put("signing_ref",staged.privateKey).put("public_key",staged.publicKey)
        assertTrue(prefs.edit().putString("fresh_family_recovery_json",journal.toString()).commit())
        if(activated)FamilySecurity.activateParentIdentity(ctx,staged)
    }
    @Test fun aRecoveryFinishedByAnotherThreadIsNotRepeatedOverTheNewPassword(){
        GuardEngine.setPin(ctx,noted);interrupted(false)
        val lock=GuardEngine::class.java.getDeclaredField("pollLock").apply{isAccessible=true}.get(GuardEngine)!!
        val other=Thread{GuardEngine.parentKeyMigrationPending(ctx)}
        synchronized(lock){
            other.start();val until=System.currentTimeMillis()+30_000
            while(other.state!=Thread.State.BLOCKED && other.isAlive){assertTrue("the other thread waits",System.currentTimeMillis()<until);Thread.sleep(10)}
            assertTrue("nothing is changed without the lock",prefs.contains("fresh_family_recovery_json"))
            GuardEngine.getOrCreateFamilyToken(ctx);GuardEngine.setPin(ctx,chosen)
        }
        other.join(30_000);assertFalse(other.isAlive);assertFalse(GuardEngine.newPasswordNeeded(ctx));assertTrue(prefs.contains("parent_share_verifier"))
    }
    private fun <T> withApp(body:(MainActivity)->T):T {
        ParentUiAuthFixture.autoApprove=true
        shadowOf(ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).setIsDeviceSecure(true)
        val c=Robolectric.buildActivity(MainActivity::class.java).setup()
        try{return body(c.get())}finally{c.pause().stop().destroy()}
    }
    private fun call(a:MainActivity,name:String,vararg args:Any?){MainActivity::class.java.declaredMethods.first{it.name==name && it.parameterCount==args.size}.apply{isAccessible=true}.invoke(a,*args)}
    private fun answer(a:MainActivity){
        idle();MainActivity::class.java.getDeclaredMethod("onActivityResult",Int::class.javaPrimitiveType,Int::class.javaPrimitiveType,Intent::class.java).apply{isAccessible=true}.invoke(a,9031,Activity.RESULT_OK,null);idle()
    }
    private fun pairing(a:MainActivity)=MainActivity::class.java.getDeclaredField("parentPairing").apply{isAccessible=true}.get(a)
    private fun views(d:Dialog)=UiSupport.all(d.window!!.decorView)
    private fun prompt():Dialog? = ShadowDialog.getShownDialogs().lastOrNull{d->d.isShowing && views(d).any{it.tag=="new_parent_password"}}
    private fun save(d:Dialog,password:String){views(d).filterIsInstance<EditText>().single().setText(password);views(d).filterIsInstance<Button>().single{it.text.startsWith("儲存新密碼")}.performClick()}
    private fun waitFor(what:String,done:()->Boolean){repeat(150){idle();if(done())return;Thread.sleep(100)};fail("timed out: $what")}
    private fun assertChosen(){assertTrue(GuardEngine.verifyParentPassword(ctx,chosen));assertNull("no readable copy",GuardEngine.readableMasterPassword(ctx))}
    private fun assertNoPassword(){for(key in listOf("parent_master_password","parent_share_verifier","parent_password_verifier"))assertFalse(key,prefs.contains(key))}

    @Test fun afterRecoveryNoPasswordExistsAndNothingCreatesOneSilently() {
        recovered();assertNoPassword()
        for((name,use) in listOf<Pair<String,()->Unit>>("verifier" to {GuardEngine.parentPasswordVerifier(ctx)},
            "command" to {GuardEngine.rotateKeyAndNotifyChild(ctx,false)})) {
            assertThrows(name,IllegalStateException::class.java){use()};assertNoPassword()
        }
        assertEquals(GuardEngine.ReleaseOutcome.NOT_SENT,GuardEngine.releaseChildBeforeLeaving(ctx,100L));assertNoPassword()
        assertFalse("the old password is not kept",GuardEngine.verifyParentPassword(ctx,noted))
        GuardEngine.setPin(ctx,chosen)
        assertChosen();assertTrue(FamilySecurity.verifiesPassword(chosen,GuardEngine.parentPasswordVerifier(ctx)))
    }
    @Test fun addingAChildAfterRecoveryAsksForANewPasswordBeforeTheQrSheet() {
        recovered()
        withApp {a->
            call(a,"startParentPairing");answer(a)
            val first=prompt();assertNotNull("the prompt shows",first);assertNull("no pairing starts",pairing(a))
            assertTrue(first!!.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE!=0)
            val text=UiSupport.texts(first.window!!.decorView).joinToString("\n")
            assertTrue(text,text.contains("不能再用於新的配對"))
            for(weak in listOf("","Short928","password12345","NoDigitsHereAtAll")) {
                save(first,weak);idle()
                assertTrue(weak,first.isShowing);assertNull(weak,pairing(a));assertNoPassword()
            }
            first.dismiss();idle();assertNull("closing does not reach the pairing",pairing(a))
            call(a,"startParentPairing");answer(a);assertNotNull("asked again",prompt());assertNull(pairing(a))
        }
        withApp {a->   // the app was started again
            call(a,"showParentPairingSheet");val d=prompt();assertNotNull("asked after a restart",d);assertNull(pairing(a));assertNoPassword()
            views(d!!).filterIsInstance<Button>().single{it.text.toString()=="產生高強度密碼"}.performClick()
            assertTrue(GuardEngine.isStrongPasswordValid(views(d).filterIsInstance<EditText>().single().text.toString()));assertNoPassword()
            save(d,chosen);waitFor("the pairing sheet"){pairing(a)!=null}
            assertFalse(d.isShowing);assertChosen()
        }
    }
    @Test fun closingThePromptWhileItSavesDoesNotOpenThePairing() {
        recovered()
        withApp {a->
            call(a,"showParentPairingSheet");val d=prompt()!!
            save(d,chosen);d.dismiss();waitFor("saved"){!GuardEngine.passwordCheckRunning.get()};idle()
            assertNull(pairing(a));assertChosen()
        }
    }
    @Test fun anInterruptedRecoveryAlsoAsksForANewPassword() {
        for(activated in listOf(false,true)) {
            reset();interrupted(activated)
            withApp {a->
                assertNoPassword()
                call(a,"showParentPairingSheet");val d=prompt();assertNotNull("activated=$activated",d);assertNull(pairing(a))
                save(d!!,chosen);waitFor("the pairing sheet"){pairing(a)!=null};assertChosen()
            }
            // Set before anything finished the recovery: the new password must survive it.
            reset();interrupted(activated);GuardEngine.setPin(ctx,chosen)
            GuardEngine.getOrCreateFamilyToken(ctx);assertChosen()
        }
    }
    @Test fun thePasswordPageTheReleaseSheetAndCommandsLeadToThePrompt() {
        recovered()
        withApp {a->
            call(a,"sendParentCommand",false);answer(a);assertNotNull("command",prompt());assertNoPassword();prompt()!!.dismiss()
            call(a,"navigateTo","settings");idle()
            UiSupport.all(a.window.decorView).first{it.isClickable && it.contentDescription?.toString()?.startsWith("家長主密碼與金鑰")==true}.performClick()
            views(ShadowDialog.getLatestDialog()).filterIsInstance<Button>().single{it.text.toString()=="更改家長主密碼"}.performClick();answer(a)
            assertNotNull("password page",prompt());assertNoPassword();prompt()!!.dismiss()
            var proceeded=false
            call(a,"releaseChildSheet","t","i",false,{_:android.widget.LinearLayout->},{_:Boolean,_:Boolean->proceeded=true})
            val d=prompt();assertNotNull("release sheet",d);assertNoPassword()
            save(d!!,chosen);waitFor("the release sheet"){views(ShadowDialog.getLatestDialog()).any{it.tag=="password_not_shown"}}
            assertFalse(proceeded);assertNull(pairing(a))
        }
    }
    @Test fun theNewChildGetsTheChosenPassword() {
        val rooms=FakeRooms();fun open():Pair<ParentPairingLink,ChildPairing> {
            val link=ParentPairingLink(ctx,{},rooms.opener);link.begin();rooms.rooms.last().ready()
            val child=ChildPairing({FamilySecurity.createChildSigningKey(ctx)},{FamilySecurity.deleteChildSigningKey(ctx,it)},QrPairing.palette)
            rooms.rooms.last().deliver(child.start(link.qrText!!,"Pixel 7",System.currentTimeMillis())!!.hello)
            assertTrue(child.onReply(rooms.rooms.last().records().single(),System.currentTimeMillis()))
            assertTrue(link.enterDigits((child.state as ChildPairingState.ShowingDigits).digits))
            return link to child
        }
        recovered()
        val (early,_)=open()
        assertFalse("nothing is accepted without a chosen password",early.accept());assertNull(GuardEngine.pinnedChildKey(ctx));assertNoPassword()
        GuardEngine.setPin(ctx,chosen)
        val (link,child)=open();assertNotNull(child.confirm(System.currentTimeMillis()));assertTrue(link.accept())
        val token=GuardEngine.getOrCreateFamilyToken(ctx)
        val parts=FamilyEvidence(ctx).use{it.due(GuardEngine.getChannelTopic(ctx),Long.MAX_VALUE,"parent")}.map{GuardEngine.decryptPayload(token,it.wire)!!}.sortedBy{it.optInt("part")}
        val record=if(parts.size==1)parts.single() else JSONObject(String(parts.map{java.util.Base64.getDecoder().decode(it.getString("data"))}.reduce{x,y->x+y}))
        val stored=child.onComplete(record,System.currentTimeMillis())!!
        assertTrue(FamilySecurity.verifiesPassword(chosen,stored.passwordVerifier));assertFalse(FamilySecurity.verifiesPassword(noted,stored.passwordVerifier))
    }
}
