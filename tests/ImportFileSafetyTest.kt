package app.family.igguard

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** What an import does with a file it did not ask for: only JSON is read, reading is bounded in size and time, and it can be cancelled. Invented chats only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ImportFileSafetyTest : UploadTestBase() {
    private val teen = "Sam Teen"; private val friend = "Bea Friend"
    private val uri = Uri.parse("content://igguard.test/export.json")
    private val realRunner = InstagramImport.runner; private val realClock = InstagramImport.clock
    @After fun restore() { InstagramImport.cancel(); InstagramImport.dismiss(); InstagramImport.runner = realRunner; InstagramImport.clock = realClock }

    private fun message(text: String?, extra: JSONObject.() -> Unit = {}) = JSONObject().put("sender_name", friend).put("timestamp_ms", System.currentTimeMillis() - 3_600_000L).also { if (text != null) it.put("content", text) }.apply(extra)
    private fun export(vararg messages: JSONObject) = JSONObject().put("participants", JSONArray(listOf(friend, teen).map { JSONObject().put("name", it) })).put("messages", JSONArray(messages.toList())).toString().toByteArray()
    private fun texts(vararg messages: JSONObject) = InstagramExport.parse(ByteArrayInputStream(export(*messages)), null).conversations.single().messages.map { it.text }
    private fun zip(vararg entries: Pair<String, ByteArray>) = ByteArrayOutputStream().also { out -> ZipOutputStream(out).use { z -> for ((n, b) in entries) { z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } } }.toByteArray()
    /** A file that never ends, and counts what was read of it. */
    private class Endless(private val head: ByteArray, private val fill: Byte) : InputStream() {
        var read = 0L
        override fun read(): Int = (if (read < head.size) head[read.toInt()] else fill).toInt().and(0xff).also { read++ }
    }

    @Test fun anHtmlExportIsRefusedInEveryFormAndTheTeenIsToldHowToGetTheRightOne() {
        activate(ScoresMethod.UPLOAD)
        val page = "<html><body><div><h2>$friend</h2><div>hello</div></div></body></html>".toByteArray()
        val cases = mapOf("a single page" to page, "with a byte order mark and spaces" to "\uFEFF \n\t<!DOCTYPE html>".toByteArray() + page,
            "a zip of pages" to zip("your_instagram_activity/messages/inbox/bea_1/message_1.html" to page), "pages beside JSON" to zip("inbox/bea_1/message_1.json" to export(message("hi")), "inbox/cal_2/message_1.html" to page),
            "a page named .json" to zip("inbox/bea_1/message_1.json" to page), "capital letters" to zip("inbox/bea_1/MESSAGE_1.HTML" to page))
        for ((name, bytes) in cases) {
            assertEquals(name, ImportResult.HTML_FORMAT, InstagramImport.run(ctx, ByteArrayInputStream(bytes)).result); assertEquals(name, 0, count("risk_store"))
        }
        fun result() = ScoresChildCopy.exportResult(ImportSummary(ImportResult.HTML_FORMAT))
        for ((said, needles) in listOf(result() to listOf("JSON", "格式", "沒有儲存任何內容"), UiSupport.english { result() } to listOf("JSON", "Format", "Nothing was stored"))) {
            assertTrue(said.first.contains("HTML")); for (words in needles) assertTrue(words, said.second.contains(words))
        }
        assertTrue("the guide says so before the download", ScoresChildCopy.EXPORT_GUIDE_STEPS.any { it.contains("JSON") && it.contains("HTML") })
        assertTrue("other pages in the zip do not matter", InstagramExport.parse(ByteArrayInputStream(zip("start_here.html" to page, "inbox/bea_1/message_1.json" to export(message("hi")))), null).result == ImportResult.OK)
    }
    @Test fun aZipThatDoesNotShowWhoTheTeenIsAsksForAJsonExportAgain() {
        activate(ScoresMethod.UPLOAD)
        val unlisted = JSONObject().put("messages", JSONArray(listOf(friend, teen).map { JSONObject().put("sender_name", it).put("timestamp_ms", System.currentTimeMillis() - 3_600_000L).put("content", "hi") })).toString().toByteArray()
        val r = InstagramImport.run(ctx, ByteArrayInputStream(zip("inbox/chat/message_1.json" to unlisted)))
        assertEquals(ImportResult.TEEN_UNKNOWN, r.result); assertEquals(0, count("risk_store"))
        val body = ScoresChildCopy.exportResult(r).second; assertTrue(body, body.contains("再向 Instagram 要求匯出一次") && body.contains("JSON")); val english = UiSupport.english { ScoresChildCopy.exportResult(r).second }; assertTrue(english, english.contains("Ask Instagram for the export again") && english.contains("JSON") && !english.contains("single HTML file")); assertFalse(body.contains("single HTML file"))
    }
    @Test fun aHugeHtmlFileIsRefusedFromItsFirstCharacters() {
        val file = Endless("<html><ul>".toByteArray(), ' '.code.toByte())
        assertEquals(ImportResult.HTML_FORMAT, InstagramExport.parse(file, null).result)
        assertTrue("read ${file.read}", file.read < 10_000)
        // Hidden behind more spaces than that, it is still bounded by the size of one message file.
        val padded = Endless(ByteArray(100) { ' '.code.toByte() }, '<'.code.toByte())
        assertEquals(ImportResult.TOO_LARGE, InstagramExport.parse(padded, null, ExportLimits(maxEntryBytes = 50_000)).result); assertTrue(padded.read < 200_000)
    }
    @Test fun theSendersOwnWordsBesideALinkAShareOrMediaAreKept() {
        fun share(text: String?, link: String, caption: String? = null) = message(text) { put("share", JSONObject().put("link", link).also { if (caption != null) it.put("share_text", caption) }) }
        assertEquals("meet me here [link] at 8", texts(share("meet me here https://example.invalid/a?b=c at 8", "https://example.invalid/a?b=c")).single())
        assertEquals("[link] don't tell your mum", texts(share("don't tell your mum", "https://example.invalid/a")).single())
        assertEquals("someone else's caption stays out", "[link] look at this", texts(share("CAPTION OF A STRANGER look at this", "https://example.invalid/a", "CAPTION OF A STRANGER")).single())
        assertEquals("[link]", texts(share("CAPTION", "https://example.invalid/a", "CAPTION")).single())
        assertEquals("[link]", texts(share("Bea Friend sent an attachment.", "https://example.invalid/a")).single()); assertEquals("[link]", texts(share(null, "https://example.invalid/a")).single())
        assertEquals("只有你同我 [link] 唔好同人講", texts(share("只有你同我 www.example.invalid/x 唔好同人講", "https://example.invalid/x")).single())
        for ((list, mark) in listOf("photos" to "[photo]", "videos" to "[video]", "audio_files" to "[voice note]")) {
            assertEquals("$mark just between us", texts(message("just between us") { put(list, JSONArray().put(JSONObject().put("uri", "a"))) }).single())
            assertEquals(mark, texts(message(null) { put(list, JSONArray().put(JSONObject().put("uri", "a"))) }).single())
        }
    }
    @Test fun aMessageWithoutATimeOrWriterIsNotSilentlyLeftOut() {
        activate(ScoresMethod.UPLOAD)
        val undated = JSONObject().put("sender_name", friend).put("content", "when?")
        assertEquals(ImportResult.OK, InstagramImport.run(ctx, ByteArrayInputStream(export(message("dated"), undated))).result)
        assertEquals(1, count("risk_store")); assertEquals(1, RiskLocal.status(ctx).partlyRead)
    }
    @Test fun anImportThatTakesTooLongEndsByItself() {
        activate(ScoresMethod.UPLOAD)
        var now = 0L; InstagramImport.clock = { now }; InstagramImport.runner = { it.run() }
        shadowOf(ctx.contentResolver).registerInputStream(uri, object : java.io.FilterInputStream(ByteArrayInputStream(export(message("slow words")))) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, 1).also { now += 60_000L }
        })
        assertTrue(InstagramImport.start(ctx, uri))
        assertFalse(InstagramImport.running); assertEquals(ImportResult.TIMED_OUT, InstagramImport.last!!.result); assertEquals(0, count("risk_store"))
        assertTrue(ScoresChildCopy.exportResult(InstagramImport.last!!).second.contains("沒有儲存任何內容")); assertTrue(UiSupport.english { ScoresChildCopy.exportResult(InstagramImport.last!!).second }.contains("Nothing was stored"))
    }
    @Test fun anImportWhoseFileNeverAnswersEndsAfterFifteenMinutes() {
        activate(ScoresMethod.UPLOAD)
        val reading = CountDownLatch(1); val release = CountDownLatch(1); val done = CountDownLatch(1)
        InstagramImport.runner = { r -> Thread { r.run(); done.countDown() }.start() }
        shadowOf(ctx.contentResolver).registerInputStream(uri, object : java.io.FilterInputStream(ByteArrayInputStream(export(message("late words")))) {
            override fun read(b: ByteArray, off: Int, len: Int): Int { reading.countDown(); release.await(60, TimeUnit.SECONDS); return super.read(b, off, len) }
        })
        assertTrue(InstagramImport.start(ctx, uri)); assertTrue(reading.await(20, TimeUnit.SECONDS))
        val main = shadowOf(android.os.Looper.getMainLooper())
        main.idleFor(java.time.Duration.ofMillis(InstagramImport.MAX_MS - 60_000L)); assertTrue(InstagramImport.running)
        main.idleFor(java.time.Duration.ofMinutes(2)); assertFalse(InstagramImport.running); assertEquals(ImportResult.TIMED_OUT, InstagramImport.last!!.result)
        release.countDown(); assertTrue(done.await(20, TimeUnit.SECONDS)); assertEquals(0, count("risk_store")); assertEquals(ImportResult.TIMED_OUT, InstagramImport.last!!.result)
    }
    @Test fun aBigImportIsTidiedOncePerChatAndKeepsTheSameMessages() {
        activate(ScoresMethod.UPLOAD); val now = System.currentTimeMillis()
        fun batch(from: Int) = export(*Array(RiskLimits.MESSAGES) { i -> message("words ${from + i}") { put("timestamp_ms", now - 10 * 86_400_000L + (from + i) * 60_000L) } })
        assertEquals(ImportResult.OK, InstagramImport.run(ctx, ByteArrayInputStream(batch(0))).result); assertEquals(RiskLimits.MESSAGES, count("risk_store"))
        // How many messages the chat holds while the second file is stored: the limit is applied at its end, not after each row.
        FamilyEvidence(ctx).use { it.writableDatabase.run { execSQL("CREATE TABLE peak(n INTEGER)"); execSQL("CREATE TRIGGER watch AFTER INSERT ON risk_store BEGIN INSERT INTO peak SELECT COUNT(*) FROM risk_store; END") } }
        assertEquals(ImportResult.OK, InstagramImport.run(ctx, ByteArrayInputStream(batch(RiskLimits.MESSAGES))).result)
        assertEquals(2 * RiskLimits.MESSAGES, FamilyEvidence(ctx).use { db -> db.readableDatabase.rawQuery("SELECT MAX(n) FROM peak", null).use { it.moveToFirst(); it.getInt(0) } })
        assertEquals(RiskLimits.MESSAGES, count("risk_store")); assertEquals("the older ones left unread are counted", 1, RiskLocal.status(ctx).partlyRead)
    }
    @Test fun theTeenCanCancelAnImportWhoseFileNeverAnswers() {
        activate(ScoresMethod.UPLOAD)
        val reading = CountDownLatch(1); val release = CountDownLatch(1); val done = CountDownLatch(1)
        InstagramImport.runner = { r -> Thread { r.run(); done.countDown() }.start() }
        shadowOf(ctx.contentResolver).registerInputStream(uri, object : java.io.FilterInputStream(ByteArrayInputStream(export(message("late words")))) {
            override fun read(b: ByteArray, off: Int, len: Int): Int { reading.countDown(); release.await(20, TimeUnit.SECONDS); return super.read(b, off, len) }
        })
        assertTrue(InstagramImport.start(ctx, uri)); assertTrue(reading.await(20, TimeUnit.SECONDS))
        val c = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            UiSupport.nav(c.get(), "overview"); shadowOf(android.os.Looper.getMainLooper()).idle()
            UiSupport.all(c.get().window.decorView).last { it.tag == "scores_export_cancel" }.performClick()
            assertFalse(InstagramImport.running); assertEquals(ImportResult.CANCELLED, InstagramImport.last!!.result)
        } finally { c.pause().stop().destroy() }
        release.countDown(); assertTrue(done.await(20, TimeUnit.SECONDS))
        assertEquals("a file that answers after the cancel stores nothing", 0, count("risk_store")); assertEquals(ImportResult.CANCELLED, InstagramImport.last!!.result)
        assertFalse("nothing to cancel", InstagramImport.cancel())
    }
}
