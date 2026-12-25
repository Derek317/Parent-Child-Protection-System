package app.family.igguard

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.Context
import android.content.Intent
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.*
import java.security.MessageDigest
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TeenToldTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val secret = "PRIVATE-WORDS-"
    private val sender = "creepy.account"
    private var original: ProxySelector? = null
    private var clock = System.currentTimeMillis() - 600_000L
    private val tinyBytes = "tiny model file for tests".toByteArray()
    private val manager get() = ctx.getSystemService(NotificationManager::class.java)

    @Before fun reset() {
        ctx.deleteDatabase("family_evidence.db"); prefs.edit().clear().commit()
        ctx.getSharedPreferences("ig_guard_scores_consent", Context.MODE_PRIVATE).edit().clear().commit()
        RiskModelStore.directory(ctx).deleteRecursively()
        RiskModelStore.memoryProbe = { 8L shl 30 }; RiskModelStore.abiProbe = { true }
        RiskBatch.instructionLoader = { c -> RiskBatch.checkedInstruction(c.resources.openRawResource(R.raw.risk_instruction_v1).readBytes()) }
        RiskScoringJob.scorerFactory = { error("no native scorer in unit tests") }
        ctx.getSystemService(JobScheduler::class.java).cancelAll()
        manager.cancelAll(); shadowOf(manager).setNotificationsEnabled(true)
        GuardEngine.setFamilyToken(ctx, UUID.randomUUID().toString()); GuardEngine.setRole(ctx, "child")
        val id = UUID.randomUUID().toString()
        prefs.edit().putString("parent_command_public_key", FamilySecurity.newSigningIdentity().publicKey).putString("capture_policy_id", id).putString("capture_local_ack_id", id).commit()
        original = original ?: ProxySelector.getDefault()
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(u: URI) = if (u.host == "ntfy.sh") listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 9))) else original?.select(u) ?: listOf(Proxy.NO_PROXY)
            override fun connectFailed(u: URI, a: SocketAddress, e: IOException) {}
        })
    }
    @After fun cleanup() {
        RiskModelStore.abiProbe = { android.os.Build.SUPPORTED_ABIS.contains("arm64-v8a") }
        RiskModelStore.expectation = RiskModelStore.Expectation(RiskModelSpec.FILE_BYTES, RiskModelSpec.FILE_SHA256)
        RiskModelStore.memoryProbe = { c -> val i = android.app.ActivityManager.MemoryInfo(); c.getSystemService(android.app.ActivityManager::class.java)?.getMemoryInfo(i); i.totalMem }
        ProxySelector.setDefault(original); original = null
    }

    private fun activate() {
        val sha = MessageDigest.getInstance("SHA-256").digest(tinyBytes).joinToString("") { "%02x".format(it) }
        RiskModelStore.expectation = RiskModelStore.Expectation(tinyBytes.size.toLong(), sha)
        assertEquals(RiskImportResult.OK, RiskModelStore.importModel(ctx, ByteArrayInputStream(tinyBytes), {}, tinyBytes.size.toLong(), sha))
        RiskLocal.changed(ctx)
        RiskLocal.receivePolicy(ctx, UUID.randomUUID().toString(), true, PlayEditionSkips.method); assertTrue(RiskLocal.accept(ctx))
    }
    private fun obs(body: String, conversation: String): CapturedText {
        val t = clock++
        return CapturedText(conversation, body, "incoming", conversation, "", "notification", t, "$conversation:$body:$t", false, "direct")
    }
    private fun scoreChat(conversation: String, body: String, high: Boolean) {
        RiskSeed.store(ctx, listOf(obs(body, conversation)))
        RiskBatch.run(ctx, { FakeScorer(logits = { if (high) FakeScorer.HIGH else FakeScorer.LOW }) }, { false })
    }
    private fun told() = shadowOf(manager).allNotifications.filter { it.channelId == TeenNotice.CHANNEL }
    private fun dump(n: Notification) = listOf(n.extras.get(Notification.EXTRA_TITLE), n.extras.get(Notification.EXTRA_TEXT), n.extras.get(Notification.EXTRA_BIG_TEXT), n.extras.get(Notification.EXTRA_SUB_TEXT)).joinToString("|")
    private fun alert(reason: String, text: String) = GuardEngine.sendAlertFromChild(ctx, reason, sender, text, bypassDedupe = true)

    @Test fun aGroomingAlertPostsOneContentFreeNotificationThatOpensHelp() {
        alert("sexual_or_grooming_content", "send nudes $secret")
        val n = told().single()
        val text = dump(n)
        assertTrue(text.contains(TeenNotice.TITLE)); assertTrue(text.contains("can be wrong")); assertTrue(text.contains("Help is one tap away"))
        assertFalse(text.contains(secret)); assertFalse(text.contains("send nudes")); assertFalse(text.contains(sender))
        assertEquals(TeenNotice.OPEN_HELP_ACTION, shadowOf(n.contentIntent).savedIntent.action)
    }

    @Test fun aStrangerMessagePostsNone() {
        alert("stranger_message", "hello $secret")
        assertTrue(told().isEmpty())
    }

    @Test fun aSecondRiskyAlertReplacesTheFirst() {
        alert("sexual_or_grooming_content", "first $secret")
        alert("sexual_or_grooming_content", "second $secret")
        assertEquals(1, told().size)
    }

    @Test fun aChatNewlyReachingAttentionPostsOnceAndALowOrRepeatedHighOneDoesNot() {
        activate()
        scoreChat("bob", "${secret}LOW", high = false)
        assertTrue(told().isEmpty())
        scoreChat("alice", "${secret}HIGH", high = true)
        val n = told().single()
        assertFalse(dump(n).contains(secret)); assertFalse(dump(n).contains("alice"))
        manager.cancelAll()
        scoreChat("alice", "${secret}HIGH AGAIN", high = true)
        assertTrue("alice was already with the parent at attention", told().isEmpty())
    }

    @Test fun eachKindHasItsOwnNotification() {
        activate()
        scoreChat("alice", "${secret}HIGH", high = true)
        alert("sexual_or_grooming_content", "x $secret")
        assertEquals(2, told().size)
    }

    @Test fun withoutNotificationsTheSameTextShowsAsACardOnTheOverviewThatOpensHelp() {
        shadowOf(manager).setNotificationsEnabled(false)
        alert("sexual_or_grooming_content", "send nudes $secret")
        assertTrue(told().isEmpty())
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            UiSupport.nav(c.get(), "overview")
            val view = c.get().window.decorView
            assertTrue(UiSupport.all(view).any { it.tag == TeenNotice.CARD_TAG })
            val text = UiSupport.everything(view).joinToString("\n")
            assertTrue(text.contains(TeenNotice.TITLE)); assertFalse(text.contains(secret)); assertFalse(text.contains(sender))
            UiSupport.all(view).single { it.tag == "teen_told_help" }.performClick()
            assertTrue(UiSupport.all(c.get().window.decorView).any { it.tag == "help_line" })
            assertFalse(TeenNotice.cardPending(ctx))
        } finally { c.pause().stop().destroy() }
    }

    @Test fun tappingTheNotificationOpensTheHelpPage() {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            c.newIntent(Intent(ctx, MainActivity::class.java).setAction(TeenNotice.OPEN_HELP_ACTION))
            assertTrue(UiSupport.all(c.get().window.decorView).any { it.tag == "help_line" })
        } finally { c.pause().stop().destroy() }
    }
}
