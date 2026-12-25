package app.family.igguard

import android.app.Application
import android.app.job.JobScheduler
import android.content.Context
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.*
import java.security.MessageDigest
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ParentViewTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val scope get() = GuardEngine.getChannelTopic(ctx)
    private val secret = "PRIVATE-WORDS-"
    private var original: ProxySelector? = null
    private var clock = System.currentTimeMillis() - 600_000L
    private val tinyBytes = "tiny model file for tests".toByteArray()

    @Before fun reset() {
        ctx.deleteDatabase("family_evidence.db"); prefs.edit().clear().commit()
        ctx.getSharedPreferences("ig_guard_scores_consent", Context.MODE_PRIVATE).edit().clear().commit()
        RiskModelStore.directory(ctx).deleteRecursively()
        RiskModelStore.memoryProbe = { 8L shl 30 }; RiskModelStore.abiProbe = { true }
        RiskBatch.instructionLoader = { c -> RiskBatch.checkedInstruction(c.resources.openRawResource(R.raw.risk_instruction_v1).readBytes()) }
        RiskScoringJob.scorerFactory = { error("no native scorer in unit tests") }
        ctx.getSystemService(JobScheduler::class.java).cancelAll()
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
    private fun lastReport(): ParsedScoresReport {
        val token = GuardEngine.getOrCreateFamilyToken(ctx)
        val wires = FamilyEvidence(ctx).use { db -> db.readableDatabase.rawQuery("SELECT wire FROM outbox WHERE scope=?", arrayOf(scope)).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } } }
        val envelope = wires.mapNotNull { GuardEngine.decryptPayload(token, it) }.filter { it.optBoolean("relay_control") }.map { it.getJSONObject("envelope") }
            .filter { it.optString("type") == "scores_mode_report" }.maxByOrNull { it.getLong("sent_at_ms") }!!
        return ScoresReportCodec.parse(envelope, scope, System.currentTimeMillis())!!
    }
    private fun rowTexts(c: ActivityController<MainActivity>) = UiSupport.all(c.get().window.decorView).filter { it.tag == "score_row" }.map { UiSupport.texts(it) }
    private fun childWithTwoScoredChats(): ParsedScoresReport {
        activate()
        RiskSeed.store(ctx, listOf(obs("${secret}HIGHCHAT", "alice"), obs("${secret}LOWCHAT", "bob")))
        RiskBatch.run(ctx, { FakeScorer(logits = { p -> if (p.contains("HIGHCHAT")) FakeScorer.HIGH else FakeScorer.LOW }) }, { false })
        return lastReport()
    }
    private fun rowsOf(report: ParsedScoresReport) = report.conversations.map { RiskScoreRow(it.label, it.score, it.reviewReason, it.scoredAt) }
    private fun expected(report: ParsedScoresReport) = ScoresUi.parentView(rowsOf(report)).map { listOf(it.band, it.scoreText, "${it.label} · ${it.day}") }

    @Test fun theChildPageListsWhatTheReportEncodesAndTheParentPageShowsTheSameRows() {
        val report = childWithTwoScoredChats()
        assertEquals(2, report.conversations.size)
        val want = expected(report)
        assertEquals("alice", ScoresUi.parentView(rowsOf(report)).first().label)

        val child = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            UiSupport.nav(child.get(), "parent_view")
            assertEquals(want, rowTexts(child))
            val everything = UiSupport.everything(child.get().window.decorView)
            assertTrue(everything.any { it.contains("account names and risk labels, never message text") && it.contains("帳戶名稱和風險標籤，不會收到訊息文字") })
            for (text in everything) assertFalse("message text on the page: $text", text.contains(secret) || text.contains("HIGHCHAT") || text.contains("LOWCHAT"))
        } finally { child.pause().stop().destroy() }

        GuardEngine.setRole(ctx, "parent")
        val now = System.currentTimeMillis()
        FamilyEvidence(ctx).use { it.storeScoresReport(scope, ParsedScoresReport(UUID.randomUUID().toString(), now - 2000, ChildScoresState(null, "valid", "accepted", false, null, now - 100, 0, 0, true), emptyList()), now) }
        assertTrue(GuardEngine.sendScoresModePolicy(ctx, true))
        val state = ChildScoresState(GuardEngine.scoresModePolicy(ctx)!!.policyId, "valid", "accepted", false, null, now - 100, 2, 0, true)
        FamilyEvidence(ctx).use { it.storeScoresReport(scope, ParsedScoresReport(UUID.randomUUID().toString(), now - 1000, state, report.conversations), now) }
        val parent = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            UiSupport.nav(parent.get(), "scores"); UiSupport.views(parent.get(), "scores_loading")
            assertEquals(want, rowTexts(parent))
        } finally { parent.pause().stop().destroy() }
    }

    @Test fun theChildPageShowsTagLabelsOnlyWhenTheyAreSent() {
        fun tagsOnPage(): List<String> {
            val child = Robolectric.buildActivity(MainActivity::class.java).setup()
            try {
                UiSupport.nav(child.get(), "parent_view")
                return UiSupport.all(child.get().window.decorView).filter { it.tag == "score_tag" }.map { (it as android.widget.TextView).text.toString() }
            } finally { child.pause().stop().destroy() }
        }
        activate()
        RiskSeed.store(ctx, listOf(obs("send me a pic $secret", "alice")))
        RiskBatch.run(ctx, { FakeScorer() }, { false })
        assertEquals(emptyList<String>(), tagsOnPage())

        RiskLocal.receivePolicy(ctx, RiskLocal.policyId(ctx), true, PlayEditionSkips.method, acceptsTags = true)
        RiskSeed.store(ctx, listOf(obs("hi $secret", "alice")))
        RiskBatch.run(ctx, { FakeScorer() }, { false })
        assertEquals(setOf("image_request"), lastReport().conversations.single().tags)
        assertEquals(listOf("索取相片 · asks for photos"), tagsOnPage())
    }

    @Test fun beforeAnythingWasReportedThePageSaysSo() {
        activate()
        val child = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            UiSupport.nav(child.get(), "parent_view")
            assertTrue(rowTexts(child).isEmpty())
            assertTrue(UiSupport.all(child.get().window.decorView).any { it.tag == "parent_view_empty" })
        } finally { child.pause().stop().destroy() }
    }

    @Test fun theStatusCardOpensThePage() {
        activate()
        val child = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            UiSupport.nav(child.get(), "overview")
            UiSupport.all(child.get().window.decorView).single { it.tag == "scores_parent_view_open" }.performClick()
            assertTrue(UiSupport.all(child.get().window.decorView).any { it.tag == "parent_view_note" })
        } finally { child.pause().stop().destroy() }
    }
}
