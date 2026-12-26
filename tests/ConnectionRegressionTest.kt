package app.family.igguard

import android.app.Application
import android.app.Notification
import android.app.Person
import android.content.Context
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.net.*
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
class ConnectionRegressionTest {
    private val ctx:Application get()=RuntimeEnvironment.getApplication()
    private val prefs get()=LocalVault.preferences(ctx)
    private var original:ProxySelector?=null
    @Before fun reset(){
        ctx.deleteDatabase("family_evidence.db");prefs.edit().clear().commit()
        GuardEngine.setFamilyToken(ctx,UUID.randomUUID().toString());GuardEngine.setRole(ctx,"child")
        // The invented messages are older than this moment's pairing, where reading would start.
        prefs.edit().putLong("next_heartbeat_at_ms",System.currentTimeMillis()+3_600_000L).remove("notif_read_from_ms").commit()
        original=ProxySelector.getDefault()
        ProxySelector.setDefault(object:ProxySelector(){
            override fun select(u:URI)=if(u.host=="ntfy.sh")listOf(Proxy(Proxy.Type.HTTP,InetSocketAddress("127.0.0.1",9)))else original?.select(u)?:listOf(Proxy.NO_PROXY)
            override fun connectFailed(u:URI,a:SocketAddress,e:IOException){}
        })
    }
    @After fun cleanup(){ProxySelector.setDefault(original)}
    private fun posted(sender:String="outsider",title:String="Alex Chan",conversation:String="outsider",pkg:String="com.instagram.android",messages:List<String> = listOf("hello from the other person"),times:List<Long>? = null):StatusBarNotification {
        val style=Notification.MessagingStyle(Person.Builder().setName("You").build())
        val at=System.currentTimeMillis()
        messages.forEachIndexed{i,text->style.addMessage(text,times?.get(i)?:(at-(messages.size-i)*1000L),Person.Builder().setName(sender).build())}
        val n=Notification.Builder(ctx,"test").setSmallIcon(android.R.drawable.ic_lock_idle_lock).setStyle(style).build()
        n.extras.putCharSequence(Notification.EXTRA_TITLE,title)
        n.extras.putCharSequence(Notification.EXTRA_CONVERSATION_TITLE,conversation)
        return StatusBarNotification(pkg,pkg,1,null,0,0,0,n,android.os.UserHandle.getUserHandleForUid(0),System.currentTimeMillis())
    }
    private fun queued():List<JSONObject> = FamilyEvidence(ctx).use{db->
        db.due(GuardEngine.getChannelTopic(ctx),Long.MAX_VALUE).mapNotNull{GuardEngine.decryptPayload(GuardEngine.getOrCreateFamilyToken(ctx),it.wire)}
    }
    private fun all(v:View):List<View> = listOf(v)+if(v is ViewGroup)(0 until v.childCount).flatMap{all(v.getChildAt(it))}else emptyList()
    @Test fun conversationHeaderCannotPoisonChildIdentityAndSuppressIncomingMessage(){
        val c=Robolectric.buildService(IgNotificationListener::class.java).create()
        try {
            c.get().onNotificationPosted(posted())
            assertFalse("A conversation title is the peer, not the child",GuardEngine.isChildSelfHandle(ctx,"outsider"))
            assertTrue(queued().any{it.optString("sender")=="outsider" && it.optString("reason")=="stranger_message"})
        }finally{c.destroy()}
    }
    @Test fun aNotificationFromAnotherAppDoesNoWork(){
        val originalClock=GuardEngine.monotonicClock
        val c=Robolectric.buildService(IgNotificationListener::class.java).create()
        try {
            GuardEngine.checkAndSendChildHeartbeatIfDue(ctx)
            val before=prefs.getLong("clock_last_rt",0L)
            GuardEngine.monotonicClock={before+60_000L}
            c.get().onNotificationPosted(posted(pkg="com.android.chrome"))
            assertEquals(before,prefs.getLong("clock_last_rt",0L))
        }finally{GuardEngine.monotonicClock=originalClock;c.destroy()}
    }
    @Test fun aKeywordMessageBehindANewerMessageStillAlerts(){
        val c=Robolectric.buildService(IgNotificationListener::class.java).create()
        try {
            val n=posted(messages=listOf("send me a pic","hi"))
            c.get().onNotificationPosted(n)
            val alerts=queued().filter{it.optString("sender")=="outsider"}.map{it.optString("reason")}
            assertTrue(alerts.toString(),"sexual_or_grooming_content" in alerts)
            c.get().onNotificationPosted(n)
            assertEquals("The same messages posted again are already handled",alerts.size,queued().count{it.optString("sender")=="outsider"})
        }finally{c.destroy()}
    }
    @Test fun messagesOlderThanTheListenerConnectionAreNotJudgedAgainButTheNewestIs(){
        val c=Robolectric.buildService(IgNotificationListener::class.java).create()
        try {
            val now=System.currentTimeMillis()
            // First access half an hour ago, seen working until now, then a new connection.
            GuardEngine.wallClock={now-1_800_000L};c.get().onListenerConnected();GuardEngine.wallClock={System.currentTimeMillis()}
            c.get().onListenerDisconnected();c.get().onListenerConnected()
            c.get().onNotificationPosted(posted(sender="stale",messages=listOf("send me a pic","hi"),times=listOf(now-3_600_000L,now)))
            assertFalse("a message from before the connection was handled earlier",queued().any{it.optString("sender")=="stale" && it.optString("reason")=="sexual_or_grooming_content"})
            c.get().onNotificationPosted(posted(sender="fresh",messages=listOf("send me a pic","hi"),times=listOf(now-60_000L,now)))
            assertTrue(queued().any{it.optString("sender")=="fresh" && it.optString("reason")=="sexual_or_grooming_content"})
        }finally{GuardEngine.wallClock={System.currentTimeMillis()};c.destroy()}
    }
    @Test fun oldUnverifiedAutoDetectedIdentityDoesNotKeepSuppressingPeerAfterUpgrade(){
        prefs.edit().putString("child_self_handle","outsider").commit()
        val c=Robolectric.buildService(IgNotificationListener::class.java).create()
        try {
            c.get().onNotificationPosted(posted(conversation="Alex Chan"))
            assertFalse(GuardEngine.isChildSelfHandle(ctx,"outsider"))
            assertTrue(queued().any{it.optString("sender")=="outsider"})
        }finally{c.destroy()}
    }
    @Test fun fullCaptureNeverTakesTheChildHandleFromATitlePrefixAndKeepsThePeerIncoming(){
        val id=UUID.randomUUID().toString()
        prefs.edit().putString("parent_command_public_key",FamilySecurity.newSigningIdentity().publicKey)
            .putString("capture_policy_id",id).putString("capture_local_ack_id",id).commit()
        val c=Robolectric.buildService(IgNotificationListener::class.java).create()
        try {
            c.get().onNotificationPosted(posted(title="[child_account] Alex Chan"))
            assertEquals("A title prefix is text a sender's name can imitate","",GuardEngine.getChildSelfHandle(ctx))
            assertEquals("incoming",queued().single{it.optString("type")=="captured_message"}.getString("direction"))
        }finally{c.destroy()}
    }
    @Test fun manualConnectionButtonQueuesExplicitTestInsteadOfOnlyRoutineHeartbeat(){
        val c=Robolectric.buildActivity(MainActivity::class.java).setup();val a=c.get()
        try {
            MainActivity::class.java.getDeclaredMethod("navigateTo",String::class.java).apply{isAccessible=true}.invoke(a,"permissions")
            all(a.window.decorView).filterIsInstance<Button>().single{it.text.toString()=="立即發送測試及心跳回報"}.performClick()
            assertTrue("The parent needs a distinct test confirmation",queued().any{it.optString("reason")=="test_alert"})
        }finally{c.destroy()}
    }
    @Test fun afterAStopTheTestButtonSaysThatSendingIsStoppedAndNothingIsQueued(){
        fun press():Pair<Int,String> {
            ShadowToast.reset()
            val c=Robolectric.buildActivity(MainActivity::class.java).setup();val a=c.get()
            try {
                MainActivity::class.java.getDeclaredMethod("navigateTo",String::class.java).apply{isAccessible=true}.invoke(a,"permissions")
                all(a.window.decorView).filterIsInstance<Button>().single{it.text.toString()=="立即發送測試及心跳回報"}.performClick()
                return ShadowToast.shownToastCount() to ShadowToast.getTextOfLatestToast()
            }finally{c.destroy()}
        }
        GuardEngine.withdrawCollection(ctx)
        assertEquals(1 to if(GuardEngine.captureServicesAvailable)"擷取與待傳送已停止" else "分析與待傳送已停止",press())
        assertTrue(queued().none{it.optString("reason")=="test_alert"})
        GuardEngine.resumeCollection(ctx)
        assertEquals("測試已加入傳送佇列，等候中繼站及家長手機確認。",press().second);assertTrue(queued().any{it.optString("reason")=="test_alert"})
    }
    @Test fun encryptedManualTestUpdatesParentConnectionWithoutIncreasingRiskCounts(){
        GuardEngine.setRole(ctx,"parent")
        val record=JSONObject().put("type","alert").put("event_id",UUID.randomUUID().toString())
            .put("reason","test_alert").put("sender","子女手機連線測試").put("text","synthetic test confirmation").put("ts_ms",System.currentTimeMillis())
        val line=JSONObject().put("event","message").put("id",UUID.randomUUID().toString())
            .put("message",GuardEngine.encryptPayload(GuardEngine.getOrCreateFamilyToken(ctx),PairedChild.signed(ctx,record).toString()))
        var confirmations=0
        GuardEngine.processIncomingRelayLine(ctx,line.toString(),"parent",{confirmations++})
        assertTrue("A received test is also proof the child can reach this parent",GuardEngine.hasChildHeartbeat(ctx))
        assertEquals(1,confirmations)
        assertEquals(0,GuardEngine.getParentStatistics(ctx).dailyTotals().sum())
        FamilyEvidence(ctx).use { db ->
            assertEquals(1,db.messages(GuardEngine.getChannelTopic(ctx),EvidenceQuery(filter="any",section="device")).size)
            assertTrue(db.conversations(GuardEngine.getChannelTopic(ctx),EvidenceQuery(section="review")).isEmpty())
        }
    }
    @Test fun backgroundControlPollCannotOverwriteTheLastUploadResult(){
        GuardEngine.cpLastHttpStatus="中繼站已接收 · 等待家長手機確認"
        GuardEngine.pollChannelOnce(ctx)
        assertEquals("中繼站已接收 · 等待家長手機確認",GuardEngine.cpLastHttpStatus)
    }
    @Test fun failedUploadRecordsADiagnosticWithoutExposingMessageText(){
        val done=CountDownLatch(1)
        GuardEngine.sendAlertFromChild(ctx,"test_alert","test device","private synthetic body",onComplete={_,_->done.countDown()})
        assertTrue(done.await(5,TimeUnit.SECONDS))
        val diagnostics=GuardEngine.getCheckpointLogs(ctx)
        assertTrue("A failed publish needs its own transport checkpoint",diagnostics.contains("CP3-ERR"))
        assertFalse(diagnostics.contains("private synthetic body"))
    }
}
