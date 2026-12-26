package app.family.igguard

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Which chats are groups, and what happens to a chat that is left out: one rule for capture and import, and nothing is dropped silently. Invented chats only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ScoresGroupRuleTest : UploadTestBase() {
    private val hour = 3_600_000L
    private val teen = "Sam Teen"
    private fun note(chat: String, body: String, author: String, kind: String, ago: Long, direction: String = "incoming") =
        CapturedText(chat, body, direction, author, "", "notification", System.currentTimeMillis() - ago, "$chat:$body:$ago", false, kind)
    private fun screen(chat: String, body: String) = CapturedText(chat, body, "incoming", "", "", "visible_dm", 0L, "", false, "unknown", true)
    private fun capture(vararg t: CapturedText) = GuardEngine.captureMessages(ctx, t.toList())
    private fun run(scorer: FakeScorer = FakeScorer()) = RiskBatch.run(ctx, { scorer }, { false })
    private fun rows() = FamilyEvidence(ctx).use { it.riskReportRows(scope, System.currentTimeMillis()) }
    private fun chat(people: List<String>, vararg messages: Triple<String, String, Int>) = JSONObject()
        .put("participants", JSONArray(people.map { JSONObject().put("name", it) }))
        .put("messages", JSONArray(messages.map { (s, t, ago) -> JSONObject().put("sender_name", s).put("timestamp_ms", System.currentTimeMillis() - ago * hour).put("content", t) }))
    private fun zip(vararg entries: Pair<String, JSONObject>): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { z -> for ((name, json) in entries) { z.putNextEntry(ZipEntry("inbox/$name/message_1.json")); z.write(json.toString().toByteArray()); z.closeEntry() } }
    }.toByteArray()
    private fun import(bytes: ByteArray) = InstagramImport.run(ctx, ByteArrayInputStream(bytes))
    private val normal = "bea_1" to chat(listOf("Bea Friend", teen), Triple("Bea Friend", "hello", 1), Triple(teen, "hi Bea", 2))
    private val second = "cal_2" to chat(listOf("Cal Pal", teen), Triple("Cal Pal", "ready?", 3), Triple(teen, "yes", 4))
    private fun lastReport() = outbox().filter { it.optBoolean("relay_control") }.map { it.getJSONObject("envelope") }.last { it.optString("type") == "scores_mode_report" }
    private fun reported() = lastReport().getJSONArray("conversations").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }

    @Test fun aGroupWithTheTitleOfAPrivateChatDoesNotEndThatChatsAnalysis() {
        activate(ScoresMethod.CAPTURE)
        capture(note("Bea", "first words", "Bea", "direct", 9000)); run()
        assertEquals(100.0, rows().single().score!!, 0.001)
        capture(note("Bea", "group words", "Mallory", "group", 8000))
        assertEquals("the group is counted", 1, RiskLocal.status(ctx).unknownThreads)
        assertEquals("the private chat keeps its score and its messages", 100.0, rows().single().score!!, 0.001); assertEquals(1, count("risk_store"))
        capture(note("Bea", "second words", "Bea", "direct", 7000))
        val next = FakeScorer(); assertEquals("and is still analysed", 1, run(next).scored)
        assertTrue(next.prompts.single().let { it.contains("second words") && !it.contains("group words") })
        // On the screen nothing tells the two apart, so what is read there stays out.
        capture(screen("Bea", "seen on the screen")); assertEquals(2, count("risk_store")); assertEquals(0, run().scored)
    }
    @Test fun aScreenReadUnderAGroupsTitleIsNeverStoredAlsoWhenAPrivateChatHasThatName() {
        activate(ScoresMethod.CAPTURE); val day = 24 * hour; val start = System.currentTimeMillis()
        fun keep(c: CapturedText, now: Long) = FamilyEvidence(ctx).use { RiskLocal.captureContentFree(ctx, it, scope, ConversationCapture.record(if (c.source == "notification") c.copy(messageTime = now - hour) else c, now, false, false), true, now) }
        fun setAside(now: Long) = FamilyEvidence(ctx).use { it.riskExcluded(scope, "bea", now) }
        capture(note("Bea", "group words", "Mallory", "group", 9000)); assertTrue(setAside(start))
        // Each screen read keeps the chat set aside for another 14 days.
        keep(screen("Bea", "on the screen"), start + 13 * day); assertTrue(setAside(start + 26 * day))
        val later = start + 45 * day; ArchiveMaintenance.pruneAll(ctx, later); assertFalse(setAside(later))
        keep(note("Bea", "private words", "Bea", "direct", 0), later); assertEquals("a notification tells whose words they are", 1, count("risk_store"))
        assertFalse("the private chat itself is not set aside", setAside(later))
        keep(screen("Bea", "group words on the screen"), later); assertEquals(1, count("risk_store")); assertTrue(setAside(later))
        // An alert from that screen names neither chat; under a title that only a group has, it says so.
        fun alert() = outbox().last { it.optBoolean("content_free") }.getString("sender")
        capture(note("Bea", "hello again", "Bea", "direct", 5000)); val kept = count("risk_store")
        capture(screen("Bea", "send nudes now")); assertEquals("not stored", kept, count("risk_store")); assertEquals(RiskLocal.UNCONFIRMED_NAME, alert())
        assertEquals("the alerts-only route agrees", RiskLocal.UNCONFIRMED_NAME, RiskLocal.screenAlertName(ctx, "Bea"))
        capture(note("Club", "group words", "Mallory", "group", 4000)); capture(screen("Club", "send nudes too")); assertEquals(RiskLocal.GROUP_NAME, alert()); assertEquals(RiskLocal.GROUP_NAME, RiskLocal.screenAlertName(ctx, "Club"))
    }
    @Test fun aChatOnTheScreenThatNoNotificationHasNamedYetGetsANeutralName() {
        activate(ScoresMethod.CAPTURE); capture(screen("Invented Club 7", "send nudes"))
        assertEquals(RiskLocal.UNCONFIRMED_NAME, outbox().last { it.optBoolean("content_free") }.getString("sender")); assertFalse(outbox().toString().contains("Invented Club"))
        FamilyEvidence(ctx).use { it.noteRiskDirect(scope, "bea", System.currentTimeMillis()) }
        capture(screen("bea", "send nudes please")); assertEquals("bea", outbox().last { it.optBoolean("content_free") }.getString("sender"))
    }
    @Test fun anImportIsNotDeletedByAnEarlierDeletionThatStillWaited() {
        activate(ScoresMethod.UPLOAD); prefs.edit().putBoolean("scores_wipe_pending", true).commit()
        val now = System.currentTimeMillis()
        val file = zip(normal)
        assertEquals(ImportResult.OK, import(file).result); assertTrue(count("risk_store") > 0); assertTrue(RiskLocal.lastImport(ctx) >= now); assertFalse(RiskLocal.wipePending(ctx))
    }
    @Test fun aGroupsTitleIsRememberedPastTheCleanUpAndANewPairing() {
        GuardEngine.setRole(ctx, "unconfigured"); QrPairing.pairChild(ctx); val old = scope; val far = System.currentTimeMillis() + 400L * 24 * hour
        FamilyEvidence(ctx).use { it.noteGroupTitle("form 3 trip"); it.markCaptured(old, "an ordinary message") }
        ArchiveMaintenance.pruneAll(ctx, far); FamilyEvidence(ctx).use { assertTrue(it.isGroupTitle("form 3 trip")); assertFalse(it.captured(old, "an ordinary message")); it.markCaptured(old, "another message") }
        QrPairing.pairChild(ctx, password = QrPairing.PASSWORD); assertNotEquals(old, scope)
        FamilyEvidence(ctx).use { assertTrue("at once", it.isGroupTitle("form 3 trip")) }
        ArchiveMaintenance.pruneAll(ctx); FamilyEvidence(ctx).use { assertTrue(it.isGroupTitle("form 3 trip")); assertFalse(it.captured(old, "another message")) }
    }
    @Test fun onlyTheNewestGroupTitlesAreRemembered() = FamilyEvidence(ctx).use { db ->
        val now = System.currentTimeMillis(); db.noteGroupTitle("first"); val sql = db.writableDatabase
        sql.execSQL("UPDATE capture_seen SET stored_at=?", arrayOf(now - 1000L * 24 * hour)); sql.beginTransaction()
        for (n in 1 until FamilyEvidence.GROUP_TITLES_KEPT) sql.execSQL("INSERT INTO capture_seen(scope,id,stored_at) SELECT scope,?,? FROM capture_seen LIMIT 1", arrayOf("group:$n", now - n)); sql.setTransactionSuccessful(); sql.endTransaction()
        assertEquals(FamilyEvidence.GROUP_TITLES_KEPT, count("capture_seen"))
        db.noteGroupTitle("newest"); assertEquals(FamilyEvidence.GROUP_TITLES_KEPT, count("capture_seen")); assertTrue(db.isGroupTitle("newest")); assertFalse(db.isGroupTitle("first"))
    }
    @Test fun aPlainGroupIsStillSetAsideWithEverythingKeptUnderItsTitle() {
        activate(ScoresMethod.CAPTURE)
        capture(screen("Club", "read before the group was known")); assertEquals(1, count("risk_store"))
        capture(note("Club", "group words", "Mallory", "group", 8000))
        assertEquals(0, count("risk_store")); assertEquals(1, RiskLocal.status(ctx).unknownThreads); assertEquals(0, run().scored)
    }
    @Test fun aChatThatCannotBeToldApartIsNamedForReviewAndNoneOfItsTextIsKept() {
        activate(ScoresMethod.UPLOAD)
        val twin = "twin_3" to chat(listOf(teen, teen), Triple(teen, "PRIVATE words", 5), Triple(teen, "more PRIVATE words", 6))
        val twinCase = "twin_4" to chat(listOf(" sam teen ", teen), Triple(" sam teen ", "PRIVATE too", 5))
        val r = import(zip(normal, second, twin, twinCase))
        assertEquals(ImportResult.OK, r.result); assertEquals(2, r.conversations); assertEquals("no group", 0, r.groups); assertEquals(2, r.unclear)
        assertEquals("only the two clear chats are stored", 4, count("risk_store"))
        run()
        val review = reported().filter { it.isNull("score") }
        assertEquals(listOf(teen.lowercase()), review.map { it.getString("account_label").trim().lowercase() }.distinct()); assertEquals("insufficient_context", review.first().getString("review_reason"))
        assertFalse(outbox().any { it.toString().contains("PRIVATE") })
        // The teen is told as well, and a repeat adds no row.
        val (_, body) = ScoresChildCopy.exportResult(r)
        assertTrue(body, body.contains("另有 2 個對話沒有分析") && body.contains("需要檢視"))
        val english = UiSupport.english { ScoresChildCopy.exportResult(r).second }; assertTrue(english, english.contains("2 more chats were not analysed") && english.contains("needs review"))
        val before = rows().size; import(zip(normal, second, twin, twinCase)); assertEquals(before, rows().size)
    }
    @Test fun aNameOfOnlyASignIsStillAPersonAndStaysInTheReport() {
        activate(ScoresMethod.UPLOAD)
        val r = import(zip(normal, second, "odd_5" to chat(listOf("@", teen), Triple("@", "send me a pic", 5), Triple(teen, "no", 6))))
        assertEquals(3, r.conversations); run()
        assertEquals(3, reported().size)
        assertNotNull(ScoresReportCodec.parse(lastReport(), scope, System.currentTimeMillis()))
    }
    @Test fun anAccountWithoutANameIsCountedAsAPerson() {
        activate(ScoresMethod.UPLOAD)
        // Three listed people, one of them nameless: a group. Two, one nameless: a private chat that is analysed under a fixed label.
        val group = "g_6" to chat(listOf("", "Bea Friend", teen), Triple("Bea Friend", "hello", 5), Triple(teen, "hi", 6))
        val gone = "gone_7" to chat(listOf("", teen), Triple("", "send me a pic", 5), Triple(teen, "no", 6))
        val r = import(zip(normal, second, group, gone))
        assertEquals(1, r.groups); assertEquals(3, r.conversations); run()
        val labels = reported().map { it.getString("account_label") }
        assertEquals(3, labels.size); assertTrue(labels.toString(), labels.any { it.contains("no name") })
        assertNotNull(ScoresReportCodec.parse(lastReport(), scope, System.currentTimeMillis()))
    }
    @Test fun aSilentThirdPersonMakesAGroupWhichBothSidesAreToldAbout() {
        activate(ScoresMethod.UPLOAD)
        val r = import(zip(normal, second, "quiet_8" to chat(listOf("Bea Friend", "Silent Third", teen), Triple("Bea Friend", "PRIVATE plan", 5), Triple(teen, "ok", 6))))
        assertEquals(1, r.groups); assertEquals(2, r.conversations); assertEquals(1, RiskLocal.status(ctx).unknownThreads)
        assertTrue(ScoresChildCopy.exportResult(r).second.contains("略過群組聊天 1 個")); assertTrue(UiSupport.english { ScoresChildCopy.exportResult(r).second }.contains("1 group chats skipped"))
        run(); assertEquals(1, lastReport().getJSONObject("state").getInt("unknown_threads")); assertFalse(outbox().any { it.toString().contains("PRIVATE") })
        // The parent page says what the count means.
        val text = ScoresUi.unknownText(1)
        assertTrue(text, text.contains("群組聊天完全不會被分析") && text.contains("避開分析") && text.contains("請和孩子談一談"))
    }
    @Test fun twoLongNamesThatAreCutToTheSameTextAreOneRowAndTheReportIsAccepted() {
        activate(ScoresMethod.UPLOAD)
        val stem = "x".repeat(RiskLimits.MAX_LABEL - 1)
        // The cut falls inside the emoji, and the two emoji differ in their first half.
        val a = stem + "\uD83D\uDE00"; val b = stem + "\uD83E\uDD23"
        import(zip(normal, second, "a_9" to chat(listOf(a, teen), Triple(a, "send me a pic", 5)), "b_10" to chat(listOf(b, teen), Triple(b, "hello", 6))))
        run()
        val labels = reported().map { it.getString("account_label") }
        assertEquals(3, labels.size); assertTrue(labels.contains(stem)); assertTrue(labels.none { it.last().isHighSurrogate() })
        assertNotNull("the parent takes the whole report", ScoresReportCodec.parse(lastReport(), scope, System.currentTimeMillis()))
    }
}
