package app.family.igguard

import android.app.Application
import android.app.Notification
import android.app.job.JobScheduler
import android.app.Person
import android.content.Context
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.*
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The Instagram import into the child's store, and the order of messages in the prompt. Invented chats only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class InstagramImportTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val scope get() = GuardEngine.getChannelTopic(ctx)
    private val token get() = GuardEngine.getOrCreateFamilyToken(ctx)
    private var original: ProxySelector? = null
    private val secret = "PRIVATE-WORDS-"
    private val hour = 3_600_000L
    /** A valid Instagram handle, so the stored child name can be set to it; the export carries it as the display name here. */
    private val teen = "alex_teen"
    private val friend = "Bea Friend"
    private val tinyBytes = "tiny model file for tests".toByteArray()

    @Before fun reset() {
        TestKeyStore.failReads = false
        ctx.deleteDatabase("family_evidence.db"); prefs.edit().clear().commit()
        ctx.getSharedPreferences("ig_guard_scores_consent", Context.MODE_PRIVATE).edit().clear().commit()
        RiskModelStore.directory(ctx).deleteRecursively()
        RiskModelStore.expectation = RiskModelStore.Expectation(RiskModelSpec.FILE_BYTES, RiskModelSpec.FILE_SHA256)
        RiskModelStore.memoryProbe = { 8L shl 30 }; RiskModelStore.abiProbe = { true }
        RiskBatch.instructionLoader = { c -> RiskBatch.checkedInstruction(c.resources.openRawResource(R.raw.risk_instruction_v1).readBytes()) }
        RiskScoringJob.scorerFactory = { error("no native scorer in unit tests") }
        ctx.getSystemService(JobScheduler::class.java).cancelAll()
        GuardEngine.setFamilyToken(ctx, UUID.randomUUID().toString()); GuardEngine.setRole(ctx, "child")
        val authority = FamilySecurity.newSigningIdentity(); val id = UUID.randomUUID().toString()
        prefs.edit().putString("parent_command_public_key", authority.publicKey).putString("capture_policy_id", id).putString("capture_local_ack_id", id).commit()
        original = original ?: ProxySelector.getDefault()
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(u: URI) = if (u.host == "ntfy.sh") listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 9))) else original?.select(u) ?: listOf(Proxy.NO_PROXY)
            override fun connectFailed(u: URI, a: SocketAddress, e: IOException) {}
        })
        ShadowLog.clear()
    }
    @After fun cleanup() {
        RiskModelStore.abiProbe = { android.os.Build.SUPPORTED_ABIS.contains("arm64-v8a") }
        ProxySelector.setDefault(original); original = null
        RiskModelStore.expectation = RiskModelStore.Expectation(RiskModelSpec.FILE_BYTES, RiskModelSpec.FILE_SHA256)
        RiskModelStore.memoryProbe = { c -> val i = android.app.ActivityManager.MemoryInfo(); c.getSystemService(android.app.ActivityManager::class.java)?.getMemoryInfo(i); i.totalMem }
    }

    // ---------- helpers ----------
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun installModel(): Boolean {
        RiskModelStore.expectation = RiskModelStore.Expectation(tinyBytes.size.toLong(), sha(tinyBytes))
        val ok = RiskModelStore.importModel(ctx, ByteArrayInputStream(tinyBytes), {}, tinyBytes.size.toLong(), sha(tinyBytes)) == RiskImportResult.OK
        if (ok) RiskLocal.changed(ctx)
        return ok
    }
    private fun activate(method: String) {
        assertTrue(installModel()); RiskLocal.receivePolicy(ctx, UUID.randomUUID().toString(), true, method)
        assertTrue(RiskLocal.accept(ctx)); assertTrue(RiskLocal.active(ctx)); assertEquals(method, RiskLocal.agreedMethod(ctx))
    }
    private fun count(table: String) = FamilyEvidence(ctx).use { db -> db.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use { it.moveToFirst(); it.getInt(0) } }
    private fun outbox(): List<JSONObject> {
        val wires = FamilyEvidence(ctx).use { db -> db.readableDatabase.rawQuery("SELECT wire FROM outbox WHERE scope=?", arrayOf(scope)).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } } }
        return wires.mapNotNull { GuardEngine.decryptPayload(token, it) }
    }
    /** Everything queued that is not a scores report. */
    private fun nonReportRecords() = outbox().filter { !(it.optBoolean("relay_control") && it.optJSONObject("envelope")?.optString("type") == "scores_mode_report") }
    private fun stored(limit: Int = 100): List<String> = FamilyEvidence(ctx).use { db -> db.riskDueThreads(scope).flatMap { db.riskThreadMessages(scope, it.first, limit).map { m -> "${m.speaker}: ${m.text}" } } }
    private fun runBatch(scorer: FakeScorer = FakeScorer()) = RiskBatch.run(ctx, { scorer }, { false })

    private data class M(val sender: String, val text: String, val hoursAgo: Int)
    private val chat = listOf(M(friend, "see you tomorrow", 1), M(teen, "ok, bring the notes", 2), M(friend, "did you finish the maths?", 3), M(teen, "hi Bea", 4))
    private fun json(messages: List<M>, participants: List<String> = listOf(friend, teen), now: Long = System.currentTimeMillis()) = JSONObject()
        .put("participants", JSONArray(participants.map { JSONObject().put("name", it) }))
        .put("messages", JSONArray(messages.map { JSONObject().put("sender_name", it.sender).put("timestamp_ms", now - it.hoursAgo * hour).put("content", it.text) })).toString()
    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> for ((name, bytes) in entries) { z.putNextEntry(ZipEntry(name)); z.write(bytes); z.closeEntry() } }
        return out.toByteArray()
    }
    private fun import(bytes: ByteArray, limits: ExportLimits = ExportLimits()) = InstagramImport.run(ctx, ByteArrayInputStream(bytes), limits)

    private fun posted(text: String, sender: String = "outsider"): StatusBarNotification {
        val style = Notification.MessagingStyle(Person.Builder().setName("You").build()).addMessage(text, System.currentTimeMillis(), Person.Builder().setName(sender).build())
        val n = Notification.Builder(ctx, "test").setSmallIcon(android.R.drawable.ic_lock_idle_lock).setStyle(style).build()
        n.extras.putCharSequence(Notification.EXTRA_TITLE, "Alex Chan"); n.extras.putCharSequence(Notification.EXTRA_CONVERSATION_TITLE, sender)
        return StatusBarNotification("com.instagram.android", "com.instagram.android", 1, null, 0, 0, 0, n, android.os.UserHandle.getUserHandleForUid(0), System.currentTimeMillis())
    }
    private fun note(label: String, body: String, direction: String, ago: Long, key: String = "$label:$body:$ago") =
        CapturedText(label, body, direction, if (direction == "incoming") label else "子女", "", "notification", System.currentTimeMillis() - ago, key, false, "direct")
    private fun screen(body: String, direction: String, conversation: String = "Pal") =
        CapturedText(conversation, body, direction, if (direction == "outgoing") "子女" else "", "", "visible_dm", 0L, "", false, "unknown", true)

    // ---------- the import ----------
    @Test fun anErrorInTheImportOrModelCopyThreadEndsInAFailureNotAStuckScreen() {
        // Bug-review B-6: an Error (not an Exception) left `running` true, so the card said "Reading the file..." for ever.
        val importRunner = InstagramImport.runner; val modelRunner = ModelImportJob.runner; val importer = ModelImportJob.importer
        try {
            InstagramImport.runner = { it.run() }; ModelImportJob.runner = { it.run() }
            val export = android.net.Uri.parse("content://igguard.test/export.zip")
            org.robolectric.Shadows.shadowOf(ctx.contentResolver).registerInputStream(export, object : java.io.InputStream() {
                override fun read(): Int = throw StackOverflowError()
                override fun close() = throw StackOverflowError()
            })
            assertTrue(InstagramImport.start(ctx, export))
            assertFalse(InstagramImport.running); assertEquals(ImportResult.IO_ERROR, InstagramImport.last?.result)
            val model = android.net.Uri.parse("content://igguard.test/model.gguf")
            org.robolectric.Shadows.shadowOf(ctx.contentResolver).registerInputStream(model, ByteArrayInputStream(tinyBytes))
            ModelImportJob.importer = { _, _, _ -> throw OutOfMemoryError() }
            assertTrue(ModelImportJob.start(ctx, model))
            assertFalse(ModelImportJob.running); assertEquals(RiskImportResult.IO_ERROR, ModelImportJob.result)
        } finally {
            InstagramImport.runner = importRunner; ModelImportJob.runner = modelRunner; ModelImportJob.importer = importer
            InstagramImport.cancel(); InstagramImport.dismiss(); ModelImportJob.running = false; ModelImportJob.dismissResult()
        }
    }
    @Test fun onlyContentUrisAreImportedAndAFileUriIsRefusedBeforeAnythingIsOpened() {
        val runner = InstagramImport.runner; var scheduled = false
        try {
            InstagramImport.runner = { scheduled = true }
            val own = android.net.Uri.fromFile(java.io.File(ctx.filesDir, "family_evidence.db"))
            assertEquals("file", own.scheme)
            assertFalse(InstagramImport.start(ctx, own))
            assertFalse("no import thread is started for a file uri", scheduled)
            assertFalse(InstagramImport.running); assertEquals(ImportResult.IO_ERROR, InstagramImport.last?.result)
            InstagramImport.dismiss()
            assertTrue(InstagramImport.start(ctx, android.net.Uri.parse("content://igguard.test/export.zip"))); assertTrue(scheduled)
        } finally { InstagramImport.runner = runner; InstagramImport.cancel(); InstagramImport.dismiss() }
    }
    @Test fun anImportStoresItsMessagesOldestFirst() {
        activate(ScoresMethod.UPLOAD); GuardEngine.setChildSelfHandle(ctx, teen)
        val r = import(json(chat).toByteArray())
        assertEquals(ImportResult.OK, r.result); assertEquals(4, r.messages); assertEquals(1, r.conversations)
        assertEquals(listOf("child: hi Bea", "other: did you finish the maths?", "child: ok, bring the notes", "other: see you tomorrow"), stored())
        assertTrue("nothing scored yet", rows().isEmpty())
        assertEquals(1, runBatch().scored)
    }
    @Test fun anImportedThreadIsScoredAndReportedLikeACapturedOne() {
        activate(ScoresMethod.UPLOAD)
        assertEquals(ImportResult.OK, import(json(chat).toByteArray()).result)
        val scorer = FakeScorer(); val r = runBatch(scorer)
        assertEquals(1, r.scored); assertEquals(1, scorer.prompts.size)
        val report = outbox().filter { it.optBoolean("relay_control") }.map { it.getJSONObject("envelope") }.filter { it.optString("type") == "scores_mode_report" }.maxByOrNull { it.getLong("sent_at_ms") }!!
        assertEquals(friend, report.getJSONArray("conversations").getJSONObject(0).getString("account_label"))
        assertFalse(outbox().any { it.toString().contains("hi Bea") })
    }
    @Test fun importingTheSameExportAgainDoesNotDuplicate() {
        activate(ScoresMethod.UPLOAD)
        val fixed = System.currentTimeMillis()
        val bytes = zip("inbox/bea/message_1.json" to json(chat, now = fixed).toByteArray(), "inbox/cy/message_1.json" to json(listOf(M("Cy Pal", "lunch?", 1), M(teen, "yes", 2)), listOf("Cy Pal", teen), now = fixed).toByteArray())
        val first = import(bytes); assertEquals(ImportResult.OK, first.result); assertEquals(6, first.messages)
        val rows = count("risk_store"); val seq = stored()
        val again = import(bytes); assertEquals(ImportResult.OK, again.result); assertEquals(0, again.messages)
        assertEquals(rows, count("risk_store")); assertEquals(seq, stored())
        // One conversation's file on its own has no folder to name it: it is keyed by the name, apart from the zip's, and a repeat of it stores nothing.
        assertEquals(4, import(json(chat, now = fixed).toByteArray()).messages)
        assertEquals(0, import(json(chat, now = fixed).toByteArray()).messages)
    }
    @Test fun twoAccountsWithTheSameNameAreTwoConversations() {
        activate(ScoresMethod.UPLOAD)
        val first = json(listOf(M("Sam", "from the first sam", 1), M(teen, "hi first", 2)), listOf("Sam", teen))
        val second = json(listOf(M("Sam", "from the second sam", 3), M(teen, "hi second", 4)), listOf("Sam", teen))
        val r = import(zip("inbox/sam_111/message_1.json" to first.toByteArray(), "inbox/sam_222/message_1.json" to second.toByteArray()))
        assertEquals(ImportResult.OK, r.result); assertEquals(2, r.conversations); assertEquals(4, r.messages)
        assertEquals(2, FamilyEvidence(ctx).use { it.riskDueThreads(scope).size })
        val scorer = FakeScorer(); assertEquals(2, runBatch(scorer).scored)
        assertTrue("each prompt holds one account's chat", scorer.prompts.none { it.contains("first sam") && it.contains("second sam") })
        val report = outbox().filter { it.optBoolean("relay_control") }.map { it.getJSONObject("envelope") }.filter { it.optString("type") == "scores_mode_report" }.maxByOrNull { it.getLong("sent_at_ms") }!!
        assertEquals("the parent sees the name once", 1, report.getJSONArray("conversations").length())
    }
    @Test fun afterAnOverlappingImportTheHighestScoreIsKeptAndNothingIsAnalysedTwice() {
        activate(ScoresMethod.UPLOAD)
        val fixed = System.currentTimeMillis()
        fun export(vararg extra: M) = zip("inbox/sam_111/message_1.json" to json(extra.toList() + listOf(M("Sam", "hello", 5), M(teen, "hi", 6)), listOf("Sam", teen), fixed).toByteArray())
        /** Scores the one due thread with [score], as the scoring run does. */
        fun score(score: Double?) = FamilyEvidence(ctx).use { db -> val (thread, seq) = db.riskDueThreads(scope).single(); assertTrue(db.saveRiskResult(scope, thread, seq, score, if (score == null) "insufficient_context" else null, System.currentTimeMillis())) }
        assertEquals(2, import(export()).messages); score(80.0)
        assertEquals(1, import(export(M("Sam", "a", 4))).messages); score(20.0)
        assertEquals("a lower new score does not replace a higher one", listOf("Sam" to 80.0), rows())
        assertEquals(1, import(export(M("Sam", "b", 3), M("Sam", "a", 4))).messages); score(90.0)
        assertEquals(listOf("Sam" to 90.0), rows())
        assertEquals(1, import(export(M("Sam", "c", 2), M("Sam", "b", 3), M("Sam", "a", 4))).messages); score(null)
        assertEquals("an attempt without a score does not erase one", listOf("Sam" to 90.0), rows())
        assertEquals(0, import(export(M("Sam", "c", 2), M("Sam", "b", 3), M("Sam", "a", 4))).messages)
        assertEquals("a repeat brings nothing to analyse", 0, FamilyEvidence(ctx).use { it.riskDueThreads(scope).size })
    }
    @Test fun aConversationIsKeyedByItsThreadNumberSoANewNameIsTheSameThread() {
        activate(ScoresMethod.UPLOAD)
        val fixed = System.currentTimeMillis()
        val first = json(listOf(M("Sam", "hello", 2), M(teen, "hi", 3)), listOf("Sam", teen), fixed)
        assertEquals(2, import(zip("inbox/sam_111/message_1.json" to first.toByteArray())).messages)
        assertEquals(1, runBatch().scored); assertEquals(100.0, rows().single().second!!, 0.01)
        // Sam renamed the account and the next export is overlapping: one thread, the old messages once.
        val renamed = json(listOf(M("Samuel", "new name, same me", 1), M("Samuel", "hello", 2), M(teen, "hi", 3)), listOf("Samuel", teen), fixed)
        val r = import(zip("inbox/samuel_111/message_1.json" to renamed.toByteArray()))
        assertEquals(ImportResult.OK, r.result); assertEquals(1, r.messages); assertEquals(3, count("risk_store"))
        assertEquals(listOf("other: hello", "child: hi", "other: new name, same me").sorted(), stored().sorted())
        assertEquals("until it is scored again the old score stands", listOf("Sam" to 100.0), rows())
        // Scored again lower: the higher score is kept, the new one joins it, under the new name.
        assertEquals(1, runBatch(FakeScorer({ FakeScorer.LOW })).scored); assertEquals(2, count("risk_results"))
        assertEquals(listOf("Samuel" to 100.0), rows())
        // The same export again changes nothing.
        assertEquals(0, import(zip("inbox/samuel_111/message_1.json" to renamed.toByteArray())).messages)
        assertEquals(0, runBatch().scored); assertEquals(listOf("Samuel" to 100.0), rows())
    }
    /** The child's report rows: (label, score rounded). */
    private fun rows() = FamilyEvidence(ctx).use { it.riskReportRows(scope, System.currentTimeMillis()) }.map { it.label to it.score?.let { s -> Math.round(s).toDouble() } }
    @Test fun aFailureBeforeTheImportCommitsStoresNothing() {
        activate(ScoresMethod.UPLOAD)
        InstagramImport.beforeCommit = { throw IllegalStateException("invented failure") }
        try { assertEquals(ImportResult.IO_ERROR, import(json(chat).toByteArray()).result) } finally { InstagramImport.beforeCommit = {} }
        assertEquals(0, count("risk_store"))
        assertEquals(4, import(json(chat).toByteArray()).messages)
    }
    @Test fun oldMessageFilesAreDroppedWhileReadingAndDoNotCountAgainstTheTotal() {
        activate(ScoresMethod.UPLOAD)
        val recent = json(chat).toByteArray()
        val olderBea = json((1..40).map { M(if (it % 2 == 0) teen else friend, "older words number $it", 24 * 20 + it) }).toByteArray()
        val oldCy = json((1..40).map { M(if (it % 2 == 0) teen else "Cy Pal", "old words number $it", 24 * 30 + it) }, listOf("Cy Pal", teen)).toByteArray()
        val limits = ExportLimits(maxMessageBytes = recent.size + 100L)
        val r = import(zip("inbox/bea/message_1.json" to recent, "inbox/bea/message_2.json" to olderBea, "inbox/cy/message_1.json" to oldCy), limits = limits)
        assertEquals(ImportResult.OK, r.result); assertEquals(1, r.conversations); assertEquals(4, r.messages); assertEquals(0, r.groups)
        assertTrue(stored().none { it.contains("old") })
        // Recent files still count in full: the cap is still a cap.
        val recentCy = json(listOf(M("Cy Pal", "lunch?", 1), M(teen, "yes", 2)), listOf("Cy Pal", teen)).toByteArray()
        assertEquals(ImportResult.TOO_LARGE, import(zip("inbox/bea/message_1.json" to recent, "inbox/cy/message_1.json" to recentCy), limits = ExportLimits(maxMessageBytes = recent.size + 10L)).result)
    }
    @Test fun anExportWhoseChatsAreAllOlderThanTheLimitSaysSoAndStoresNothing() {
        activate(ScoresMethod.UPLOAD)
        val old = listOf(M(friend, "ancient", 24 * 15), M(teen, "also ancient", 24 * 16))
        val r = import(json(old).toByteArray())
        assertEquals(ImportResult.TOO_OLD, r.result); assertEquals(0, r.messages); assertEquals(0, count("risk_store"))
        val (title, body) = ScoresChildCopy.exportResult(r)
        assertTrue(title, title.contains("14"))
        assertFalse("not blamed on the file's content", body.contains("沒有一對一對話") || body.contains("no one-to-one chats"))
        // A file that really has only groups keeps its own wording.
        val club = listOf(M("Cy Pal", "hello all", 1), M(friend, "hi", 2), M(teen, "hey", 3))
        val groups = import(json(club, listOf("Cy Pal", friend, teen)).toByteArray())
        assertEquals(ImportResult.OK, groups.result); assertEquals(0, groups.conversations)
    }
    @Test fun groupThreadsAreSkippedAndCountedAsWithCapture() {
        activate(ScoresMethod.UPLOAD)
        val club = listOf(M("Cy Pal", "hello all", 1), M(friend, "hi", 2), M(teen, "hey", 3))
        val r = import(zip("inbox/bea/message_1.json" to json(chat).toByteArray(), "inbox/club/message_1.json" to json(club, listOf("Cy Pal", friend, teen)).toByteArray()))
        assertEquals(ImportResult.OK, r.result); assertEquals(1, r.groups); assertEquals(1, r.conversations)
        assertEquals(4, count("risk_store")); assertEquals(1, RiskLocal.status(ctx).unknownThreads)
        assertTrue(stored().none { it.contains("hello all") })
        import(zip("inbox/bea/message_1.json" to json(chat).toByteArray(), "inbox/club/message_1.json" to json(club, listOf("Cy Pal", friend, teen)).toByteArray()))
        assertEquals("a repeat does not count the group twice", 1, RiskLocal.status(ctx).unknownThreads)
    }
    @Test fun theLimitsOfTheStoreApplyToImportedMessages() {
        activate(ScoresMethod.UPLOAD)
        val many = (1..RiskLimits.MESSAGES + 40).map { M(if (it % 2 == 0) teen else friend, "message number $it.", it) }   // number 1 is the newest
        val old = listOf(M(friend, "ancient", 24 * 15), M(teen, "also ancient", 24 * 16))
        val now = System.currentTimeMillis()
        fun file(messages: List<M>) = JSONObject(json(messages, now = now)).also { o ->   // one message a minute, so that all are recent
            val a = o.getJSONArray("messages"); for (i in 0 until a.length()) if (messages[i].hoursAgo <= many.size) a.getJSONObject(i).put("timestamp_ms", now - messages[i].hoursAgo * 60_000L)
        }.toString().toByteArray()
        assertEquals(ImportResult.OK, import(file(many)).result)
        val texts = stored(RiskLimits.MESSAGES + 100)
        assertEquals(RiskLimits.MESSAGES, count("risk_store")); assertEquals(RiskLimits.MESSAGES, texts.size)
        assertTrue("the newest are kept, oldest first", texts.first().endsWith("message number ${RiskLimits.MESSAGES}.") && texts.last().endsWith("message number 1."))
        assertEquals("what did not fit is not silent", 1, FamilyEvidence(ctx).use { it.riskPartialCount(scope, now) })
        FamilyEvidence(ctx).use { it.wipeRisk() }
        assertEquals(ImportResult.OK, import(json(chat + old, now = now).toByteArray()).result)
        assertEquals(4, count("risk_store")); assertTrue(stored().none { it.contains("ancient") })
        assertEquals("messages past the 14 days are the stated limit, not a gap", 0, FamilyEvidence(ctx).use { it.riskPartialCount(scope, now) })
    }
    @Test fun badFilesStoreNothing() {
        activate(ScoresMethod.UPLOAD)
        val ok = json(chat).toByteArray()
        val cases = mapOf(
            "oversized" to (zip("a/message_1.json" to ByteArray(3_000) { ' '.code.toByte() }) to ExportLimits(maxEntryBytes = 2_000)),
            "too many entries" to (zip("a/message_1.json" to ok, "b.txt" to ByteArray(1), "c.txt" to ByteArray(1)) to ExportLimits(maxEntries = 2)),
            "total too large" to (zip("a/message_1.json" to ok, "b/message_1.json" to ok) to ExportLimits(maxMessageBytes = ok.size + 5L)),
            "traversal" to (zip("a/message_1.json" to ok, "../x/message_1.json" to ok) to ExportLimits()),
            "absolute" to (zip("a/message_1.json" to ok, "/x/message_1.json" to ok) to ExportLimits()),
            "drive letter" to (zip("a/message_1.json" to ok, "C:/x/message_1.json" to ok) to ExportLimits()),
            "malformed" to (zip("a/message_1.json" to ok, "b/message_1.json" to "{ broken".toByteArray()) to ExportLimits()),
            "not an export" to ("just some words".toByteArray() to ExportLimits()))
        val expected = mapOf("oversized" to ImportResult.TOO_LARGE, "too many entries" to ImportResult.TOO_MANY_ENTRIES, "total too large" to ImportResult.TOO_LARGE, "traversal" to ImportResult.UNSAFE_ENTRY,
            "absolute" to ImportResult.UNSAFE_ENTRY, "drive letter" to ImportResult.UNSAFE_ENTRY, "malformed" to ImportResult.MALFORMED, "not an export" to ImportResult.MALFORMED)
        for ((name, pair) in cases) {
            val r = import(pair.first, pair.second)
            assertEquals(name, expected[name], r.result); assertEquals(name, 0, r.messages)
            assertEquals(name, 0, count("risk_store")); assertEquals(name, 0, count("risk_unknown"))
        }
        // Two writers and no list of people: nothing tells who the teen is.
        assertEquals(ImportResult.TEEN_UNKNOWN, import(json(chat, emptyList()).toByteArray()).result); assertEquals(0, count("risk_store"))
    }
    @Test fun anImportIsRefusedUnlessTheChildAgreedToUploadAndNothingIsPaused() {
        val bytes = json(chat).toByteArray()
        assertEquals(ImportResult.NOT_ALLOWED, import(bytes).result)                          // nothing agreed
        if (BuildConfig.CAPTURE_SERVICES) { activate(ScoresMethod.CAPTURE); assertEquals(ImportResult.NOT_ALLOWED, import(bytes).result); assertFalse(InstagramImport.allowed(ctx)) } else assertTrue(installModel())
        RiskLocal.receivePolicy(ctx, UUID.randomUUID().toString(), true, ScoresMethod.UPLOAD)
        assertEquals("a requested method is not an agreed one", ImportResult.NOT_ALLOWED, import(bytes).result)
        assertTrue(RiskLocal.accept(ctx)); assertTrue(InstagramImport.allowed(ctx))
        assertTrue(RiskLocal.pause(ctx)); assertEquals(ImportResult.NOT_ALLOWED, import(bytes).result)
        assertTrue(RiskLocal.resume(ctx)); assertEquals(ImportResult.OK, import(bytes).result)
        assertTrue(RiskLocal.withdraw(ctx)); assertEquals(ImportResult.NOT_ALLOWED, import(bytes).result); assertEquals(0, count("risk_store"))
        assertEquals(0, count("risk_store"))
    }
    @Test fun anImportThatLosesPermissionWhileParsingStoresNothing() {
        val bytes = json(chat).toByteArray()
        val changes = listOf<Pair<String, () -> Unit>>("withdrawn" to { assertTrue(RiskLocal.withdraw(ctx)) }, "paused" to { assertTrue(RiskLocal.pause(ctx)) },
            "method changed" to { RiskLocal.receivePolicy(ctx, UUID.randomUUID().toString(), true, ScoresMethod.CAPTURE); assertTrue(RiskLocal.accept(ctx)) },
            "switched off" to { RiskLocal.receivePolicy(ctx, UUID.randomUUID().toString(), false) })
        for ((name, change) in changes) {
            reset(); activate(ScoresMethod.UPLOAD)
            // The change lands after allowed() was checked, in the middle of reading the file.
            val input = object : java.io.FilterInputStream(ByteArrayInputStream(bytes)) {
                var done = false
                override fun read(b: ByteArray, off: Int, len: Int): Int { if (!done) { done = true; change() }; return super.read(b, off, len) }
            }
            assertEquals(name, ImportResult.NOT_ALLOWED, InstagramImport.run(ctx, input).result)
            assertEquals(name, 0, count("risk_store"))
        }
    }
    @Test fun theSessionLockIsFreeWhileImportedMessagesAreSealed() {
        activate(ScoresMethod.UPLOAD); GuardEngine.setChildSelfHandle(ctx, teen)
        val sessionLock = GuardEngine::class.java.getDeclaredField("pollLock").apply { isAccessible = true }.get(null)
        val sealed = java.util.concurrent.atomic.AtomicInteger(); val underLock = java.util.concurrent.atomic.AtomicInteger()
        val importer = Thread.currentThread()
        TestKeyStore.onLoad = {
            if (Thread.currentThread() === importer && Thread.currentThread().stackTrace.any { it.className == FamilyEvidence::class.java.name && it.methodName in setOf("storeRiskMessage", "sealRiskMessage") }) {
                sealed.incrementAndGet(); if (Thread.holdsLock(sessionLock)) underLock.incrementAndGet()
            }
        }
        try {
            assertEquals(ImportResult.OK, import(json(chat).toByteArray()).result)
            assertTrue("the import never sealed a message", sealed.get() > 0)
            assertEquals("Keystore loads made under the session lock while sealing", 0, underLock.get())
            assertEquals(4, count("risk_store"))
        } finally { TestKeyStore.onLoad = {} }
    }
    @Test fun importedTextIsNeverLoggedAndNeverQueuedForTheRelay() {
        activate(ScoresMethod.UPLOAD)
        val messages = listOf(M(friend, "$secret one", 1), M(teen, "$secret two", 2))
        assertEquals(ImportResult.OK, import(json(messages).toByteArray()).result)
        assertEquals(ImportResult.MALFORMED, import("{ $secret".toByteArray()).result)
        assertTrue(ShadowLog.getLogs().none { (it.msg ?: "").contains(secret) || (it.msg ?: "").contains(friend) })
        assertTrue(outbox().none { it.toString().contains(secret) })
        runBatch(); assertTrue(outbox().none { it.toString().contains(secret) || it.toString().contains("PRIVATE") })
    }

    // ---------- order of messages in the prompt ----------
    private fun promptOrder(prompt: String, vararg texts: String): List<Int> = texts.map { prompt.indexOf(it).also { i -> assertTrue("missing $it", i >= 0) } }
    @Test fun thePromptListsAnImportedConversationOldestFirst() {
        activate(ScoresMethod.UPLOAD)
        val shuffled = listOf(chat[2], chat[0], chat[3], chat[1])   // the file order does not matter, the timestamps do
        assertEquals(ImportResult.OK, import(json(shuffled).toByteArray()).result)
        val scorer = FakeScorer(); assertEquals(1, runBatch(scorer).scored)
        val p = scorer.prompts.single()
        val at = promptOrder(p, "child: hi Bea", "other: did you finish the maths?", "child: ok, bring the notes", "other: see you tomorrow")
        assertEquals(at.sorted(), at)
    }
    @Test fun thePromptListsACapturedConversationOldestFirst() {
        activate(ScoresMethod.CAPTURE)
        // The newest message is read first and the oldest last, as when several notifications arrive together.
        GuardEngine.captureMessages(ctx, listOf(note("Pal", "fourth message", "incoming", 1000), note("Pal", "third message", "outgoing", 2000)))
        GuardEngine.captureMessages(ctx, listOf(note("Pal", "second message", "incoming", 3000), note("Pal", "first message", "outgoing", 4000)))
        val scorer = FakeScorer(); assertEquals(1, runBatch(scorer).scored)
        val at = promptOrder(scorer.prompts.single(), "first message", "second message", "third message", "fourth message")
        assertEquals(at.sorted(), at)
    }
}
