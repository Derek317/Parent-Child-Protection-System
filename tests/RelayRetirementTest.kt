package app.family.igguard

import android.app.Application
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
class RelayRetirementTest {
    private val ctx:Application get()=RuntimeEnvironment.getApplication()
    @Before fun reset(){LocalVault.preferences(ctx).edit().clear().commit();GuardEngine.setRole(ctx,"parent");Lang.choose(ctx,"zh")}
    private var lastMessage=""
    private fun retire(url:String):Boolean {
        val method=CloudRelay::class.java.getDeclaredMethod("retireRoom",android.content.Context::class.java,String::class.java,kotlin.jvm.functions.Function2::class.java)
        val latch=CountDownLatch(1);var accepted=false
        val callback:(Boolean,String)->Unit={ok,message->accepted=ok;lastMessage=message;latch.countDown()}
        method.invoke(CloudRelay,ctx,url,callback)
        assertTrue("retirement callback",latch.await(15,TimeUnit.SECONDS))
        return accepted
    }
    @Test fun erasureUsesAuthenticatedDeleteAndDoesNotPublishReplacementSecrets(){
        MockWebServer().use{server->
            server.enqueue(MockResponse().setResponseCode(204));server.start()
            val token=GuardEngine.getOrCreateFamilyToken(ctx)
            assertTrue(retire(server.url("/").toString().trimEnd('/')))
            val request=server.takeRequest(3,TimeUnit.SECONDS)!!
            assertEquals("DELETE",request.method);assertTrue(request.path!!.startsWith("/v1/rooms/"))
            assertTrue(request.getHeader("Authorization")!!.startsWith("IGGuard "))
            assertEquals(0L,request.bodySize)
            assertFalse(request.headers.toString().contains(token))
            val auth=org.json.JSONObject(String(java.util.Base64.getUrlDecoder().decode(request.getHeader("Authorization")!!.removePrefix("IGGuard "))))
            val proof=listOf("igguard-relay-delete-v1","parent",auth.getString("room"),auth.getString("scope"),auth.getLong("ts_ms").toString(),auth.getString("nonce"),auth.getString("capability_hash")).joinToString("\n")
            val key=java.security.KeyFactory.getInstance("EC").generatePublic(java.security.spec.X509EncodedKeySpec(java.util.Base64.getUrlDecoder().decode(auth.getString("public_key"))))
            assertTrue("signed for deletion, not for a login",java.security.Signature.getInstance("SHA256withECDSA").run{initVerify(key);update(proof.toByteArray());verify(java.util.Base64.getUrlDecoder().decode(auth.getString("signature")))})
        }
    }
    @Test fun failedErasureDoesNotPretendSuccessOrChangeFamily(){
        // 401: a relay from before deletion proofs. The family stays usable, so the parent can still pair again.
        for(status in listOf(503,401))MockWebServer().use{server->server.enqueue(MockResponse().setResponseCode(status));server.start()
            val token=GuardEngine.getOrCreateFamilyToken(ctx)
            assertFalse(retire(server.url("/").toString().trimEnd('/')))
            assertEquals(token,GuardEngine.getOrCreateFamilyToken(ctx))
        }
    }
    @Test fun aRelayThatCannotDeleteRoomsIsDescribedPlainlyWithoutAnHttpCode(){
        MockWebServer().use{server->server.enqueue(MockResponse().setResponseCode(426));server.start()
            assertFalse(retire(server.url("/").toString().trimEnd('/')))
            assertFalse("no HTTP code for the parent",lastMessage.contains("HTTP"))
            assertTrue(lastMessage.contains("不能刪除房間")&&lastMessage.contains("保留"))
            assertFalse("not described as a connection problem",lastMessage.contains("連線"))
        }
    }
    /** A slow room deletion (up to 15 s each, several at app start) must not hold the single relay thread that sends and receives. */
    @Test fun aHeldRoomDeletionDoesNotBlockTheRelayThread(){
        val arrived=CountDownLatch(1);val release=CountDownLatch(1)
        MockWebServer().use{server->
            server.dispatcher=object:okhttp3.mockwebserver.Dispatcher(){
                override fun dispatch(request:okhttp3.mockwebserver.RecordedRequest):MockResponse{arrived.countDown();release.await(20,TimeUnit.SECONDS);return MockResponse().setResponseCode(204)}
            }
            server.start()
            val done=CountDownLatch(1)
            try {
                CloudRelay.retireRoom(ctx,server.url("/").toString().trimEnd('/')){_,_->done.countDown()}
                assertTrue("DELETE in flight",arrived.await(5,TimeUnit.SECONDS))
                val relay=CloudRelay::class.java.getDeclaredField("executor").apply{isAccessible=true}.get(CloudRelay) as java.util.concurrent.ScheduledExecutorService
                // Every send and receive is a task on this executor (publish, incoming, reconnect).
                relay.submit{}.get(2,TimeUnit.SECONDS)
            } finally {release.countDown()}
            assertTrue("retirement still completes",done.await(15,TimeUnit.SECONDS))
        }
    }
    @Test fun otherFailuresSayPlainlyThatTheRelayDidNotConfirm(){
        MockWebServer().use{server->server.enqueue(MockResponse().setResponseCode(503));server.start()
            assertFalse(retire(server.url("/").toString().trimEnd('/')))
            assertEquals("中繼未確認刪除；目前配對保留。",lastMessage)
        }
    }
}
