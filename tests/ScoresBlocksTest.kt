package app.family.igguard

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Every new message of a chat is analysed, in blocks the model was checked with, and what is left out is said on both phones. Invented chats only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ScoresBlocksTest : UploadTestBase() {
    private var clock = System.currentTimeMillis() - 5 * 3_600_000L
    /** Stores new messages of a one-to-one chat as an import does; works in both editions. */
    private fun capture(bodies: List<String>, chat: String = "friend") = FamilyEvidence(ctx).use { db ->
        for (body in bodies) { val t = clock; clock += 1000; assertTrue(db.storeRiskMessage(scope, "$chat:$t", chat, chat, "incoming", body, t, t, 0, System.currentTimeMillis())) }
    }
    private fun run(scorer: FakeScorer = FakeScorer(logits = { FakeScorer.LOW })) = RiskBatch.run(ctx, { scorer }, { false })
    private fun rows() = FamilyEvidence(ctx).use { it.riskReportRows(scope, System.currentTimeMillis()) }
    private fun due() = FamilyEvidence(ctx).use { it.riskDueThreads(scope).size }
    private fun partly() = RiskLocal.status(ctx).partlyRead
    private fun state() = outbox().filter { it.optBoolean("relay_control") }.map { it.getJSONObject("envelope") }.last { it.optString("type") == "scores_mode_report" }.getJSONObject("state")
    private fun chatWindow(prompt: String) = prompt.substringAfterLast("Chat window:\n").substringBefore("\n\nAnswer").lines()

    @Test fun theBlocksOfAChatCoverEveryUnreadMessageAndNeverHoldMoreThanTheModelWasCheckedWith() {
        for (size in listOf(1, 5, 29, 30, 31, 45, 59, 60, 61, 100, 599, 600)) for (readBefore in setOf(0, 1, size / 2, size - 1)) {
            val unread = MutableList(size) { it >= readBefore }
            var blocks = 0
            while (true) {
                val block = RiskBlocks.next(unread) ?: break
                assertTrue("$size/$readBefore $block", block.first >= 0 && block.last < size && block.count() <= RiskModelSpec.WINDOW)
                assertTrue("a block is as full as the chat allows", block.count() == minOf(size, RiskModelSpec.WINDOW))
                assertTrue("each block reads something new", block.any { unread[it] })
                for (i in block) unread[i] = false
                blocks++
            }
            assertTrue("$size/$readBefore: all read", unread.none { it })
            assertTrue("$size/$readBefore took $blocks", blocks <= 1 + size / (RiskModelSpec.WINDOW - RiskBlocks.OVERLAP))
        }
        assertNull(RiskBlocks.next(emptyList())); assertNull(RiskBlocks.next(listOf(false, false)))
    }
    @Test fun aRiskyMessageFarBackAmongNewOnesDecidesTheScoreAndItsLabel() {
        activate(ScoresMethod.UPLOAD)
        capture(listOf("just the 2 of us, send me a pic") + (1..69).map { "ordinary words $it" })
        val scorer = FakeScorer(logits = { if (it.contains("send me a pic")) FakeScorer.HIGH else FakeScorer.LOW })
        run(scorer)
        assertEquals(100.0, rows().single().score!!, 0.001); assertEquals(setOf("image_request"), rows().single().tags)
        assertTrue(scorer.prompts.all { chatWindow(it).size <= RiskModelSpec.WINDOW })
        assertTrue((1..69).all { n -> scorer.prompts.any { p -> chatWindow(p).any { it == "other: ordinary words $n" } } })
        assertEquals("everything was read", 0, partly()); assertEquals(0, due())
        // A repeat run reads nothing again; one new message is read together with what came before it.
        assertEquals(0, run().scored)
        capture(listOf("one more")); val next = FakeScorer(); run(next)
        assertEquals(1, next.prompts.size); assertEquals(30, chatWindow(next.prompts.single()).size); assertEquals("other: one more", chatWindow(next.prompts.single()).last())
    }
    @Test fun aRequestSplitOverTwoBlocksIsSeenTogetherOnce() {
        activate(ScoresMethod.UPLOAD)
        capture((1..60).map { "words $it." })
        val scorer = FakeScorer(); run(scorer)
        for (edge in 1..59) assertTrue("words $edge and the next", scorer.prompts.any { p -> chatWindow(p).let { it.contains("other: words $edge.") && it.contains("other: words ${edge + 1}.") } })
    }
    @Test fun oneRunIsLimitedEveryChatGetsItsNewestBlockAndTheRestWaitsOpenly() {
        activate(ScoresMethod.UPLOAD)
        // Every block of the first chat but its newest is "further"; the limit is reached inside it.
        val long = RiskLimits.MESSAGES
        for (n in 1..3) capture((1..long).map { "chat $n words $it." }, "chat $n")
        capture(listOf("a short one"), "quiet")
        val scorer = FakeScorer(logits = { FakeScorer.LOW }); run(scorer)
        assertEquals("one newest block each, then the shared limit", 4 + RiskBlocks.PER_RUN, scorer.prompts.size)
        assertEquals(4, rows().size); assertEquals(3, due())
        assertEquals("the chats that still wait are counted", 3, partly())
        run(); assertEquals("the next run goes on where this one stopped", 0, due())
        assertEquals("nothing is left out any more", 0, partly())
    }
    @Test fun messagesTooLongForOneBlockGetBlocksOfTheirOwn() {
        activate(ScoresMethod.UPLOAD)
        capture((1..12).map { "number $it. " + "填".repeat(300) })
        val base = RiskPrompt.render(RiskBatch.instructionLoader(ctx)!!, emptyList()).length
        val scorer = FakeScorer(logits = { if (it.length > base + 1200) throw RiskContextTooLong() else FakeScorer.LOW })
        run(scorer)
        val read = scorer.prompts.filter { it.length <= base + 1200 }
        for (n in 1..12) assertTrue("message $n was read whole", read.any { p -> chatWindow(p).any { it == "other: number $n. " + "填".repeat(300) } })
        assertEquals(0, partly()); assertEquals(0, due())
    }
    @Test fun aMessageTheModelCannotReadAtAllIsCountedAndDoesNotHideTheOthers() {
        activate(ScoresMethod.UPLOAD)
        capture(listOf("send me a pic now", "ok " + "x".repeat(3_900), "bye"))
        val base = RiskPrompt.render(RiskBatch.instructionLoader(ctx)!!, emptyList()).length
        val scorer = FakeScorer(logits = { if (it.length > base + 1200) throw RiskContextTooLong() else if (it.contains("send me a pic now")) FakeScorer.HIGH else FakeScorer.LOW })
        run(scorer)
        assertEquals("the older message still got its score", 100.0, rows().single().score!!, 0.001)
        assertEquals("the chat was read only in part", 1, partly()); assertEquals("and is not tried for ever", 0, due())
    }
    @Test fun messagesThatExpireUnreadAreCounted() {
        activate(ScoresMethod.UPLOAD)
        val now = System.currentTimeMillis(); val day = 86_400_000L
        FamilyEvidence(ctx).use { db ->
            db.storeRiskMessage(scope, "a", "k", "friend", "incoming", "never read", now - 13 * day, now - 13 * day, 0, now)
            db.pruneExpired(scope, now + 2 * day)
            assertEquals(1, db.riskPartialCount(scope, now + 2 * day))
            assertEquals("the note expires as the messages do", 0, db.riskPartialCount(scope, now + 17 * day))
        }
    }
    @Test fun bothPhonesSayHowManyChatsWereReadOnlyInPart() {
        activate(ScoresMethod.UPLOAD)
        // The parent has not said that it reads the number: it is left out, so an older parent phone still takes the report.
        for (n in 1..3) capture((1..RiskLimits.MESSAGES).map { "chat $n words $it." }, "chat $n")
        run(); assertEquals(3, partly()); assertFalse(state().has("partly_read"))
        RiskLocal.receivePolicy(ctx, RiskLocal.policyId(ctx), true, ScoresMethod.UPLOAD, acceptsTags = true, acceptsPartlyRead = true)
        assertTrue(RiskReporter.send(ctx)); assertEquals(3, state().getInt("partly_read"))
        val report = outbox().filter { it.optBoolean("relay_control") }.map { it.getJSONObject("envelope") }.last { it.optString("type") == "scores_mode_report" }
        assertEquals(3, ScoresReportCodec.parse(report, scope, System.currentTimeMillis())!!.state.partlyRead)
        // The child's own page.
        val c = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            UiSupport.nav(c.get(), "overview"); org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            val line = UiSupport.all(c.get().window.decorView).filterIsInstance<android.widget.TextView>().single { it.tag == "scores_partly_read" }.text.toString()
            assertTrue(line, line.contains("3") && line.contains("有部分訊息未分析"))
        } finally { c.pause().stop().destroy() }
        UiSupport.english { ScoresChildCopy.partlyRead(3)!! }.let { assertTrue(it, it.contains("3") && it.contains("messages not analysed")) }
        assertNull(ScoresUi.partlyReadText(0)); assertNull(ScoresChildCopy.partlyRead(0))
        assertTrue(ScoresUi.partlyReadText(2)!!.let { it.contains("2") && it.contains("部分訊息") })
    }
}
