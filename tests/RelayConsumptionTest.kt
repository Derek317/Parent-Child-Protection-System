package app.family.igguard

import android.app.Application
import android.content.Context
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
class RelayConsumptionTest {
    private val ctx:Application get()=RuntimeEnvironment.getApplication()
    @Before fun reset(){ctx.deleteDatabase("family_evidence.db");LocalVault.preferences(ctx).edit().clear().commit();GuardEngine.setFamilyToken(ctx,UUID.randomUUID().toString());GuardEngine.setRole(ctx,"parent")}
    private fun alert()=JSONObject().put("type","alert").put("event_id",UUID.randomUUID().toString()).put("reason","stranger_message").put("sender","contact").put("text","complete record").put("ts_ms",System.currentTimeMillis()).put("receipt_requested",true)
    private fun outer(payload:JSONObject)=JSONObject().put("event","message").put("id",UUID.randomUUID().toString()).put("message",GuardEngine.encryptPayload(GuardEngine.getOrCreateFamilyToken(ctx),payload.toString())).toString()

    @Test fun onlyDurablyStoredEvidenceIsConsumedAndGivenASignedReceipt() {
        val payload=alert()
        assertEquals(RelayConsumption.CONSUMED,GuardEngine.processIncomingRelayLine(ctx,outer(PairedChild.signed(ctx,payload)),"parent",null))
        FamilyEvidence(ctx).use { db ->
            assertNotNull(db.find(GuardEngine.getChannelTopic(ctx),payload.getString("event_id")))
            assertTrue(db.due(GuardEngine.getChannelTopic(ctx),Long.MAX_VALUE,"parent").any{it.kind=="receipt"})
        }
    }
    /** The relay gives every delivery a fresh id: a record delivered twice is handled once by its own barrier, and no list of
     *  delivery ids is kept (an upgraded install's old list is dropped). */
    @Test fun aRedeliveryUnderANewRelayIdIsHandledOnceAndNoDeliveryIdsAreKept() {
        val prefs=LocalVault.preferences(ctx)
        prefs.edit().putStringSet("seen_msg_ids",setOf("left-by-an-older-build")).commit()
        val payload=alert()
        assertEquals(RelayConsumption.CONSUMED,GuardEngine.processIncomingRelayLine(ctx,outer(PairedChild.signed(ctx,payload)),"parent",null))
        assertEquals(RelayConsumption.CONSUMED,GuardEngine.processIncomingRelayLine(ctx,outer(PairedChild.signed(ctx,payload)),"parent",null))
        assertEquals(1,GuardEngine.getParentAlerts(ctx).count{it.optString("event_id")==payload.getString("event_id")})
        assertFalse(prefs.contains("seen_msg_ids"))
    }
    @Test fun aRealLocalStorageFailureLeavesCloudConsumptionRetryableWithoutReceipt() {
        FamilyEvidence(ctx).use{it.writableDatabase.execSQL("DROP TABLE evidence")}
        assertEquals(RelayConsumption.RETRY,GuardEngine.processIncomingRelayLine(ctx,outer(PairedChild.signed(ctx,alert())),"parent",null))
        FamilyEvidence(ctx).use{assertTrue(it.due(GuardEngine.getChannelTopic(ctx),Long.MAX_VALUE,"parent").isEmpty())}
    }
    /** The step after the alert was stored fails: the relay delivers it again, and then it is no longer new here. */
    @Test fun aStoredAlertRaisesItsNotificationOnceWhateverFailsAfterwards() {
        val raw=ctx.getSharedPreferences("ig_guard_prefs",Context.MODE_PRIVATE)
        val nm=ctx.getSystemService(android.app.NotificationManager::class.java);val show=ParentAlertService.alerts(ctx)!!
        for(reason in listOf("sexual_or_grooming_content","test_alert")) {
            nm.cancelAll();var shown=0;val payload=alert().put("reason",reason)
            val stored=android.content.SharedPreferences.OnSharedPreferenceChangeListener{_,key->if(key=="weekly_stats_json")TestKeyStore.failReads=true}
            raw.registerOnSharedPreferenceChangeListener(stored)
            val first=try{GuardEngine.processIncomingRelayLine(ctx,outer(PairedChild.signed(ctx,payload)),"parent",{shown++;show(it)})}
                finally{raw.unregisterOnSharedPreferenceChangeListener(stored);TestKeyStore.failReads=false}
            assertEquals("the later step failed",RelayConsumption.RETRY,first)
            assertNotNull(FamilyEvidence(ctx).use{it.find(GuardEngine.getChannelTopic(ctx),payload.getString("event_id"))})
            assertEquals(RelayConsumption.CONSUMED,GuardEngine.processIncomingRelayLine(ctx,outer(PairedChild.signed(ctx,payload)),"parent",{shown++;show(it)}))
            assertEquals(reason,1,shown);assertEquals(reason,1,nm.activeNotifications.size)
        }
    }
    /** The alert is stored, but the settings file with the statistics cannot be written. */
    @Test fun aStoredAlertRaisesItsNotificationAlsoWhenTheStatisticsCannotBeWritten() {
        val raw=ctx.getSharedPreferences("ig_guard_prefs",Context.MODE_PRIVATE)
        val nm=ctx.getSystemService(android.app.NotificationManager::class.java);val show=ParentAlertService.alerts(ctx)!!
        var shown=0;val payload=alert().put("reason","sexual_or_grooming_content");val line=outer(PairedChild.signed(ctx,payload))
        val folder=java.io.File(ctx.dataDir,"shared_prefs");val away=java.io.File(ctx.dataDir,"shared_prefs_away")
        assertTrue(folder.renameTo(away));assertTrue(folder.createNewFile())
        val first=try{assertFalse("nothing can be written",raw.edit().putInt("invented",1).commit());GuardEngine.processIncomingRelayLine(ctx,line,"parent",{shown++;show(it)})}
            finally{assertTrue(folder.delete());assertTrue(away.renameTo(folder))}
        assertEquals("the statistics failed",RelayConsumption.RETRY,first)
        assertNotNull(FamilyEvidence(ctx).use{it.find(GuardEngine.getChannelTopic(ctx),payload.getString("event_id"))})
        assertEquals(RelayConsumption.CONSUMED,GuardEngine.processIncomingRelayLine(ctx,outer(PairedChild.signed(ctx,payload)),"parent",{shown++;show(it)}))
        assertEquals("notifications raised",1,shown);assertEquals(1,nm.activeNotifications.size)
        assertEquals("counted once",1L,GuardEngine.getParentStatistics(ctx).dailyTotals().sum())
    }
    @Test fun wrongFamilyCiphertextIsRejectedAndDurablePartialFragmentsCanBeConsumed() {
        val bad=JSONObject().put("event","message").put("id","wrong-family").put("message",GuardEngine.encryptPayload(UUID.randomUUID().toString(),alert().toString()))
        assertEquals(RelayConsumption.REJECTED,GuardEngine.processIncomingRelayLine(ctx,bad.toString(),"parent",null))
        val long=alert().put("text","long message ".repeat(1000))
        val fragments=AlertFrames.split(PairedChild.signed(ctx,long))
        assertTrue(fragments.size>1)
        assertEquals(RelayConsumption.CONSUMED,GuardEngine.processIncomingRelayLine(ctx,outer(fragments.first()),"parent",null))
        FamilyEvidence(ctx).use{assertEquals(1,it.incompleteCount(GuardEngine.getChannelTopic(ctx)))}
    }
    @Test fun longSignedParentCommandsReassembleWithoutBecomingEvidenceOrLosingAuthority() {
        val parent=FamilySecurity.newSigningIdentity()
        GuardEngine.setRole(ctx,"child")
        LocalVault.preferences(ctx).edit().putString("parent_command_public_key",parent.publicKey).commit()
        val id=UUID.randomUUID().toString();val scope=GuardEngine.getChannelTopic(ctx)
        val contacts=(0..299).map{"friend_$it"}
        val command=JSONObject().put("type","sync_trusted").put("scope",scope).put("command_id",id).put("ts_ms",System.currentTimeMillis()).put("trusted_csv",contacts.joinToString(","))
        val wrapped=JSONObject().put("type","alert").put("event_id","control:$id").put("relay_control",true).put("envelope",FamilySecurity.signCommand(command,parent.privateKey))
        val parts=AlertFrames.split(wrapped);assertTrue(parts.size>1)
        for(part in parts.reversed())assertEquals(RelayConsumption.CONSUMED,GuardEngine.processIncomingRelayLine(ctx,outer(part),"child",null))
        assertEquals(contacts.toSet(),GuardEngine.getTrustedHandles(ctx))
        FamilyEvidence(ctx).use{assertEquals(0,it.incompleteCount(scope));assertTrue(it.messages(scope,EvidenceQuery(filter="any")).isEmpty())}
    }
}
