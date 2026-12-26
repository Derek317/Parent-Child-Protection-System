package app.family.igguard

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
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

/** S7: an unconfigured phone that still holds parent secrets can remove them in place, after a fresh device authentication. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
class LeftoverParentDataTest {
    private val ctx:Application get()=RuntimeEnvironment.getApplication()
    private val prefs get()=LocalVault.preferences(ctx)
    @Before fun setUp() {
        prefs.edit().clear().commit();ctx.deleteDatabase("family_evidence.db")
        shadowOf(ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).setIsDeviceSecure(true)
        GuardEngine.setRole(ctx,"parent");GuardEngine.setPin(ctx,"ParentPrivate928!");GuardEngine.relayPublicKey(ctx)
        GuardEngine.setRole(ctx,"unconfigured")
    }
    private fun all(v:View):List<View> = listOf(v)+if(v is ViewGroup)(0 until v.childCount).flatMap{all(v.getChildAt(it))}else emptyList()
    private fun answer(a:MainActivity,ok:Boolean){
        MainActivity::class.java.getDeclaredMethod("onActivityResult",Int::class.javaPrimitiveType,Int::class.javaPrimitiveType,Intent::class.java).apply{isAccessible=true}.invoke(a,9031,if(ok)Activity.RESULT_OK else Activity.RESULT_CANCELED,null)
    }
    private fun idle()=shadowOf(Looper.getMainLooper()).idle()
    private fun foreign()=FamilySecurity.Invite(UUID.randomUUID().toString(),FamilySecurity.passwordVerifier("OtherParent928!"),FamilySecurity.newSigningIdentity().publicKey)
    @Test fun leftoverParentDataCanBeRemovedInPlaceOnlyAfterFreshAuthentication() {
        assertEquals(GuardEngine.PairingBlock.PARENT_DATA_PRESENT,GuardEngine.pairingBlock(ctx))
        assertFalse(GuardEngine.applyPairing(ctx,foreign()))
        val c=Robolectric.buildActivity(MainActivity::class.java).setup();val a=c.get()
        try {
            val row=all(a.window.decorView).first{it.isClickable && it.contentDescription?.toString()?.startsWith("移除此手機上的家長資料")==true}
            row.performClick();idle()
            while(shadowOf(a).nextStartedActivityForResult!=null){}
            (ShadowDialog.getLatestDialog() as android.app.AlertDialog).getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick();idle()
            assertEquals("a device authentication must be requested",9031,shadowOf(a).nextStartedActivityForResult?.requestCode)
            assertTrue("nothing is removed before authentication",GuardEngine.parentSecretsPresent(ctx))
            answer(a,false);assertTrue(GuardEngine.parentSecretsPresent(ctx))
            row.performClick();idle()
            (ShadowDialog.getLatestDialog() as android.app.AlertDialog).getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick();idle()
            answer(a,true)
            assertFalse(GuardEngine.parentSecretsPresent(ctx));assertNull(GuardEngine.pairingBlock(ctx))
            assertEquals("unconfigured",GuardEngine.getRole(ctx))
            assertTrue(GuardEngine.applyPairing(ctx,foreign()))
        } finally {c.pause().stop().destroy()}
    }
    private fun usedParent() {
        GuardEngine.setRole(ctx,"parent");PairedChild.pin(ctx)
        prefs.edit().putBoolean("family_qr_only",true).putString("trusted_csv","friend_one").putString("child_self_handle","kid").putString("parent_last_child_hb_text","last report")
            .putLong("parent_last_child_hb_ms",System.currentTimeMillis()).putString("weekly_stats_json","{}").putLong("relay_cooldown_parent_room1",5L).putLong("relay_cooldown_parent_room1_set",5L).commit()
        FamilyEvidence(ctx).use{db->for(scope in listOf(GuardEngine.getChannelTopic(ctx),"an_earlier_family"))
            db.append(scope,UUID.randomUUID().toString(),org.json.JSONObject().put("type","alert").put("reason","stranger_message").put("sender","s").put("text","kept words").put("ts_ms",System.currentTimeMillis()))}
    }
    private fun rows(table:String)=FamilyEvidence(ctx).use{db->db.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table",null).use{it.moveToFirst();it.getInt(0)}}
    private fun parentData()=listOf("parent_share_verifier","parent_signing_public","pinned_child_key","family_qr_only","trusted_csv","child_self_handle","parent_last_child_hb_text","parent_last_child_hb_ms",
        "relay_cooldown_parent_room1","relay_cooldown_parent_room1_set").filter{prefs.contains(it)}
    /** The key store refuses only the deletion of the signing key. */
    @Test fun aFailedLeaveKeepsEverythingAndIsReported() {
        usedParent();val before=parentData()
        TestKeyStore.failDeletes=true
        val ok=try{GuardEngine.leaveParentRole(ctx,deleteRecords=true)}finally{TestKeyStore.failDeletes=false}
        assertFalse("reported, not thrown to the UI",ok)
        assertEquals("parent",GuardEngine.getRole(ctx));assertEquals("nothing is gone before the key is",before,parentData());assertEquals(10,before.size)
        assertTrue(GuardEngine.verifyParentPassword(ctx,"ParentPrivate928!"));assertNotNull(GuardEngine.pinnedChildKey(ctx));assertTrue(GuardEngine.familyQrOnly(ctx))
        assertEquals("the records too",2,rows("evidence"))
        assertTrue("and it can be repeated",GuardEngine.leaveParentRole(ctx));assertEquals("unconfigured",GuardEngine.getRole(ctx))
    }
    /** The key was deleted, then the app was killed before the settings went: the next try finishes it. */
    @Test fun aLeaveInterruptedAfterTheKeyWasDeletedCanBeFinished() {
        usedParent();FamilySecurity.deleteParentIdentity(ctx)
        assertTrue(GuardEngine.leaveParentRole(ctx));assertEquals("unconfigured",GuardEngine.getRole(ctx));assertEquals(emptyList<String>(),parentData())
        assertFalse(GuardEngine.parentSecretsPresent(ctx))
    }
    @Test fun leavingRemovesWhatIsKnownAboutTheChildAndKeepsTheRecordsUnlessChosen() {
        usedParent()
        assertTrue(GuardEngine.leaveParentRole(ctx));assertEquals(emptyList<String>(),parentData())
        assertEquals("records stay by default",2,rows("evidence"));assertTrue(prefs.contains("weekly_stats_json"))
        usedParent();val seen=rows("seen")
        assertTrue(GuardEngine.leaveParentRole(ctx,deleteRecords=true));assertEquals(emptyList<String>(),parentData())
        assertEquals("every family's records go",0,rows("evidence"));assertEquals(0,rows("outbox"))
        assertFalse(prefs.contains("weekly_stats_json"));assertFalse(prefs.contains("family_uuid_token"))
        assertEquals("marks against old records stay",seen,rows("seen"))
    }
    @Test fun leavingRemovesTheModeTheCodeTheMarksAndThisFamilysNotices() {
        val settings=listOf("scores_parent_policy_id","scores_parent_policy_enabled","scores_parent_policy_method","scores_parent_policy_at_ms","scores_policy_repost_ms","scores_parent_flags_sent",
            "scores_parent_reconsent_told","scores_parent_import_request_ms","trusted_sent_ms","synced_15m_code","synced_15m_exp","control_state_json","seen_msg_ids")
        val manager=ctx.getSystemService(android.app.NotificationManager::class.java)
        val notice=android.app.Notification.Builder(ctx,"ig_guard_alerts").setSmallIcon(android.R.drawable.ic_dialog_info).build()
        for(delete in listOf(false,true)) {
            usedParent();prefs.edit().apply{for(key in settings)putString(key,"x")}.commit()
            manager.notify(GuardEngine.getChannelTopic(ctx)+":event",100,notice);manager.notify("another_family:event",100,notice);manager.notify(2,notice)
            assertTrue(GuardEngine.leaveParentRole(ctx,delete));assertEquals(emptyList<String>(),settings.filter{prefs.contains(it)})
            assertEquals(listOf("another_family:event"),manager.activeNotifications.map{it.tag});assertEquals("names the kept records",!delete,prefs.contains("family_uuid_token"))
        }
    }
    @Test fun removingLeftoverDataOffersToDeleteTheRecordsAndIsOffByDefault() {
        usedParent();GuardEngine.setRole(ctx,"unconfigured")
        val c=Robolectric.buildActivity(MainActivity::class.java).setup();val a=c.get()
        try {
            for(choose in listOf(false,true)) {
                if(choose){usedParent();GuardEngine.setPin(ctx,"ParentPrivate928!");GuardEngine.setRole(ctx,"unconfigured");MainActivity::class.java.getDeclaredMethod("navigateTo",String::class.java).apply{isAccessible=true}.invoke(a,"role")}
                all(a.window.decorView).first{it.isClickable && it.contentDescription?.toString()?.startsWith("移除此手機上的家長資料")==true}.performClick();idle()
                val dialog=ShadowDialog.getLatestDialog() as android.app.AlertDialog
                val box=all(dialog.window!!.decorView).filterIsInstance<android.widget.CheckBox>().single{it.tag=="delete_records"}
                assertFalse("off by default",box.isChecked);box.isChecked=choose
                dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick();idle();answer(a,true)
                assertFalse(GuardEngine.parentSecretsPresent(ctx));assertEquals("records deleted=$choose",choose,rows("evidence")==0)
            }
        } finally {c.pause().stop().destroy()}
    }

    @Test fun withoutAScreenLockTheLeftoverRemovalExplainsInsteadOfShowingADeadLockScreen() {
        shadowOf(ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).setIsDeviceSecure(false)
        val c=Robolectric.buildActivity(MainActivity::class.java).setup();val a=c.get()
        try {
            all(a.window.decorView).first{it.isClickable && it.contentDescription?.toString()?.startsWith("移除此手機上的家長資料")==true}.performClick();idle()
            (ShadowDialog.getLatestDialog() as android.app.AlertDialog).getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick();idle()
            assertFalse("no parent lock screen on an unconfigured phone",all(a.window.decorView).any{it.tag=="parent_privacy_lock"})
            val texts=ShadowDialog.getShownDialogs().filter{it.isShowing}.flatMap{d->all(d.window!!.decorView).filterIsInstance<android.widget.TextView>().map{it.text.toString()}}
            assertTrue(texts.any{it.contains("螢幕鎖")})
            assertTrue(ShadowDialog.getShownDialogs().any{d->d.isShowing && all(d.window!!.decorView).filterIsInstance<android.widget.Button>().any{it.text.toString()=="開啟安全設定"}})
            assertTrue("data is untouched",GuardEngine.parentSecretsPresent(ctx))
            assertTrue("still on the role screen",all(a.window.decorView).any{it.tag=="entry_parent"})
        } finally {c.pause().stop().destroy()}
    }
}
