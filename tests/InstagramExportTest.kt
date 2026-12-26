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

/** The Instagram export parser. Invented chats only; the parser has no Android UI and no storage. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class InstagramExportTest {
    private val now = System.currentTimeMillis()
    private val hour = 3_600_000L
    private val teen = "Alex Teen"
    private val friend = "Bea Friend"

    /** (sender, text, hours ago), newest first as Instagram writes them. */
    private data class M(val sender: String, val text: String, val hoursAgo: Int)
    private val chat = listOf(M(friend, "see you tomorrow", 1), M(teen, "ok, bring the notes", 2), M(friend, "did you finish the maths?", 3), M(teen, "hi Bea", 4))

    private fun latin1(s: String) = String(s.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)
    private fun jsonOf(messages: List<M>, participants: List<String> = listOf(friend, teen), extra: (M, JSONObject) -> Unit = { _, _ -> }): String {
        val array = JSONArray()
        for (m in messages) array.put(JSONObject().put("sender_name", latin1(m.sender)).put("timestamp_ms", now - m.hoursAgo * hour).put("content", latin1(m.text)).also { extra(m, it) })
        return JSONObject().put("participants", JSONArray(participants.map { JSONObject().put("name", latin1(it)) })).put("messages", array).put("title", "x").toString()
    }
    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> for ((name, bytes) in entries) { z.putNextEntry(ZipEntry(name)); z.write(bytes); z.closeEntry() } }
        return out.toByteArray()
    }
    private fun parse(bytes: ByteArray, child: String? = null, limits: ExportLimits = ExportLimits()) = InstagramExport.parse(ByteArrayInputStream(bytes), child, limits)
    private fun parse(text: String, child: String? = null) = parse(text.toByteArray(Charsets.UTF_8), child)
    private fun pairs(c: ExportConversation) = c.messages.map { it.outgoing to it.text }

    @Test fun aSampleGivesItsMessagesOldestFirst() {
        val p = parse(jsonOf(chat))   // no child name: the first-listed participant is the other person
        assertEquals(ImportResult.OK, p.result); assertEquals(0, p.groups)
        val c = p.conversations.single()
        assertEquals(friend, c.label)
        assertEquals(listOf(true to "hi Bea", false to "did you finish the maths?", true to "ok, bring the notes", false to "see you tomorrow"), pairs(c))
        assertTrue(c.messages.zipWithNext().all { (a, b) -> a.ts < b.ts })
    }

    @Test fun jsonPlaceholdersAndMojibake() {
        val messages = listOf(M(friend, "caf\u00e9 \u4f60\u597d \uD83D\uDE00", 1), M(teen, "x", 2), M(friend, "SHARED-CAPTION", 3), M(teen, "x", 4), M(friend, "x", 5), M(teen, "x", 6))
        val json = jsonOf(messages) { m, o ->
            when (m.hoursAgo) {
                2 -> o.remove("content").also { o.put("photos", JSONArray().put(JSONObject().put("uri", "a.jpg"))) }
                3 -> o.put("share", JSONObject().put("link", "https://example.invalid/x").put("share_text", "SHARED-CAPTION"))
                4 -> o.remove("content").also { o.put("videos", JSONArray().put(JSONObject().put("uri", "a.mp4"))) }
                5 -> o.remove("content").also { o.put("audio_files", JSONArray().put(JSONObject().put("uri", "a.mp4"))) }
                6 -> o.put("content", latin1("reply")).put("reactions", JSONArray().put(JSONObject().put("reaction", "REACTION-TEXT").put("actor", "Bea")))
            }
        }
        val c = parse(json).conversations.single()
        assertEquals(listOf(true to "reply", false to "[voice note]", true to "[video]", false to "[link]", true to "[photo]", false to "caf\u00e9 \u4f60\u597d \uD83D\uDE00"), pairs(c))
        assertFalse(c.messages.joinToString("|") { it.text }.let { it.contains("SHARED-CAPTION") || it.contains("REACTION-TEXT") })
        assertEquals(friend, c.label)
        // Text that is not mojibake stays as it is (it is not valid UTF-8 once re-read as bytes).
        assertEquals("caf\u00e9", InstagramExport.fixMojibake("caf\u00e9")); assertEquals("\u4f60\u597d", InstagramExport.fixMojibake("\u4f60\u597d")); assertEquals("plain", InstagramExport.fixMojibake("plain"))
        assertEquals("\u00c3(", InstagramExport.fixMojibake("\u00c3("))
    }

    @Test fun deeplyNestedJsonIsMalformedNotACrash() {
        val deep = "{\"messages\":" + "[".repeat(100_000) + "]".repeat(100_000) + "}"
        assertEquals(ImportResult.MALFORMED, parse(deep).result)
        assertEquals(ImportResult.MALFORMED, parse("{\"a\":" + "{\"a\":".repeat(100_000) + "1" + "}".repeat(100_001)).result)
    }

    @Test fun jsonOrdersByItsOwnTimestampsWhateverTheFileOrder() {
        val shuffled = listOf(chat[2], chat[0], chat[3], chat[1])
        val c = parse(jsonOf(shuffled)).conversations.single()
        assertEquals(listOf("hi Bea", "did you finish the maths?", "ok, bring the notes", "see you tomorrow"), c.messages.map { it.text })
    }

    @Test fun aZipWithSeveralConversationsFindsTheTeenAsTheCommonParticipantAndSkipsGroups() {
        val other = listOf(M("Cy Pal", "lunch?", 1), M(teen, "yes", 2))
        val group = listOf(M("Cy Pal", "hello all", 1), M(friend, "hi", 2), M(teen, "hey", 3))
        val bytes = zip(
            "your_instagram_activity/messages/inbox/bea_1/message_1.json" to jsonOf(chat).toByteArray(),
            "your_instagram_activity/messages/inbox/cy_2/message_1.json" to jsonOf(other, listOf("Cy Pal", teen)).toByteArray(),
            "your_instagram_activity/messages/inbox/club_3/message_1.json" to jsonOf(group, listOf("Cy Pal", friend, teen)).toByteArray(),
            "your_instagram_activity/messages/inbox/club_3/message_2.json" to jsonOf(group.take(1), listOf("Cy Pal", friend, teen)).toByteArray(),
            "media/photos/1.jpg" to ByteArray(500) { 7 }, "readme.txt" to "hi".toByteArray())
        val p = parse(bytes)
        assertEquals(ImportResult.OK, p.result); assertEquals(1, p.groups)
        assertEquals(setOf(friend, "Cy Pal"), p.conversations.map { it.label }.toSet())
        assertEquals(listOf(true to "yes", false to "lunch?"), pairs(p.conversations.single { it.label == "Cy Pal" }))
        assertEquals(true, p.conversations.single { it.label == friend }.messages.first().outgoing)
    }

    @Test fun messageFilesOfOneConversationAreMergedNewestFileFirst() {
        val newer = listOf(M(friend, "newest", 1), M(teen, "newer", 2))
        val older = listOf(M(friend, "older", 30), M(teen, "oldest", 31))
        val other = listOf(M("Cy Pal", "lunch?", 3), M(teen, "yes", 4))
        // The old file is listed first in the zip, as a real archive may order it.
        val p = parse(zip("inbox/bea/message_2.json" to jsonOf(older).toByteArray(), "inbox/bea/message_1.json" to jsonOf(newer).toByteArray(), "inbox/cy/message_1.json" to jsonOf(other, listOf("Cy Pal", teen)).toByteArray()))
        assertEquals(listOf("oldest", "older", "newer", "newest"), p.conversations.single { it.label == friend }.messages.map { it.text })
    }

    @Test fun aFileWithoutMessageFilesHoldsNothing() {
        assertEquals(ImportResult.NOTHING_FOUND, parse(zip("notes.txt" to "x".toByteArray())).result)
        assertEquals(ImportResult.NOTHING_FOUND, parse(zip()).result)
    }

    @Test fun theTeenRuleForASingleFile() {
        // A stored name that matches decides (case and a leading @ do not matter).
        assertEquals(true, parse(jsonOf(chat), child = "@ALEX TEEN").conversations.single().messages.first().outgoing)
        assertEquals(friend, parse(jsonOf(chat), child = " alex teen ").conversations.single().label)
        assertEquals("the stored name decides who is who", teen, parse(jsonOf(chat), child = friend).conversations.single().label)
        // A stored name that names nobody in the file (a handle is not the display name) falls back to the participant list.
        assertEquals(friend, parse(jsonOf(chat), child = "someone.else").conversations.single().label)
        // No stored name: the first-listed participant is the other person.
        assertEquals(friend, parse(jsonOf(chat, listOf(friend, teen))).conversations.single().label)
        assertEquals(teen, parse(jsonOf(chat, listOf(teen, friend))).conversations.single().label)
        // Without a participant list nothing tells the two writers apart, so nothing is guessed.
        assertEquals(ImportResult.TEEN_UNKNOWN, parse(jsonOf(chat, emptyList())).result)
    }

    @Test fun unsafeEntryNamesAreRefusedWhetherOrNotTheyAreRead() {
        val ok = jsonOf(chat).toByteArray()
        for (name in listOf("../evil/message_1.json", "inbox/../../message_1.json", "/abs/message_1.json", "\\abs\\message_1.json", "C:/x/message_1.json", "inbox/D:\\x\\message_1.json", "media/..hidden.jpg", "a/b/../c.txt")) {
            val bytes = zip("inbox/bea/message_1.json" to ok, name to "x".toByteArray())
            assertEquals(name, ImportResult.UNSAFE_ENTRY, parse(bytes).result)
        }
    }

    @Test fun limitsAreEnforcedWhileReading() {
        val ok = jsonOf(chat).toByteArray()
        val small = ExportLimits(maxEntries = 3, maxEntryBytes = 2_000, maxMessageBytes = 3_000, maxInflatedBytes = 50_000)
        assertEquals(ImportResult.TOO_MANY_ENTRIES, parse(zip("a/message_1.json" to ok, "b.txt" to ByteArray(1), "c.txt" to ByteArray(1), "d.txt" to ByteArray(1)), limits = small).result)
        assertEquals(ImportResult.TOO_LARGE, parse(zip("a/message_1.json" to ByteArray(2_001) { ' '.code.toByte() }), limits = small).result)
        assertEquals("a bomb: tiny when compressed, large when read", ImportResult.TOO_LARGE, parse(zip("media/big.bin" to ByteArray(60_000)), limits = small).result)
        val chatBytes = jsonOf(chat).toByteArray().size
        assertEquals(ImportResult.TOO_LARGE, parse(zip("a/message_1.json" to ok, "b/message_1.json" to ok), limits = ExportLimits(maxMessageBytes = chatBytes.toLong() + 10L)).result)
        // A single file is bounded too.
        assertEquals(ImportResult.TOO_LARGE, parse(ByteArray(2_001) { ' '.code.toByte() } + "{}".toByteArray(), limits = small).result)
        assertEquals(ImportResult.OK, parse(zip("a/message_1.json" to ok, "b.txt" to ByteArray(1)), child = teen, limits = small.copy(maxEntries = 2, maxEntryBytes = 100_000, maxMessageBytes = 100_000)).result)
    }

    @Test fun messagesOlderThanTheWindowAreDroppedWhileReadingAndOnlyWhatIsKeptCountsAgainstTheTotal() {
        val since = now - 14 * 24 * hour
        val old = jsonOf(chat.map { it.copy(hoursAgo = it.hoursAgo + 24 * 20) }).toByteArray()
        val recent = jsonOf(listOf(M("Cy Pal", "lunch?", 1), M(teen, "yes", 2)), listOf("Cy Pal", teen)).toByteArray()
        val bytes = zip("a/message_1.json" to old, "b/message_1.json" to recent)
        val limits = ExportLimits(maxMessageBytes = recent.size + 100L)
        assertEquals("without a window every file counts, as before", ImportResult.TOO_LARGE, parse(bytes, limits = limits).result)
        val p = InstagramExport.parse(ByteArrayInputStream(bytes), null, limits, since)
        assertEquals(ImportResult.OK, p.result)
        val bea = p.conversations.single { it.label == friend }
        assertTrue(bea.old); assertTrue(bea.messages.isEmpty())
        assertEquals(listOf(true to "yes", false to "lunch?"), pairs(p.conversations.single { it.label == "Cy Pal" }))
        // An old file still counts the names it keeps.
        val crowd = jsonOf((1..200).map { M("sender with a long name number $it", "hi", 24 * 20 + it) }, emptyList()).toByteArray()
        assertEquals(ImportResult.TOO_LARGE, InstagramExport.parse(ByteArrayInputStream(zip("c/message_1.json" to crowd)), null, ExportLimits(maxMessageBytes = 3_000), since).result)
    }

    @Test fun aConversationIsKeyedByTheThreadNumberAtTheEndOfItsFolder() {
        fun keyOf(folder: String) = parse(zip("$folder/message_1.json" to jsonOf(chat).toByteArray())).conversations.single().key
        assertEquals("thread:1234567890", keyOf("your_instagram_activity/messages/inbox/beafriend_1234567890"))
        assertEquals("another name and layout, same number", "thread:1234567890", keyOf("messages/inbox/someone_else_1234567890"))
        assertEquals("a non-Latin name before the number", "thread:456", keyOf("inbox/陳小明_456"))
        assertEquals("nothing before the number", "thread:789", keyOf("inbox/_789"))
        assertEquals("no number: the folder's name", "folder:beafriend", keyOf("inbox/BeaFriend"))
        assertEquals("folder:bea_friend_x1", keyOf("inbox/bea_friend_x1"))
        assertEquals("a lone file: the other person's name", "bea friend", parse(jsonOf(chat)).conversations.single().key)
    }

    @Test fun malformedFilesFailPlainly() {
        assertEquals(ImportResult.MALFORMED, parse("{ not json").result)
        assertEquals(ImportResult.MALFORMED, parse("{\"participants\": []}").result)
        assertEquals(ImportResult.MALFORMED, parse("just words").result)
        assertEquals(ImportResult.MALFORMED, parse(byteArrayOf(0x7b, 0xC3.toByte(), 0x28, 0x7d)).result)
        assertEquals(ImportResult.MALFORMED, parse(zip("a/message_1.json" to jsonOf(chat).toByteArray(), "b/message_1.json" to "{ broken".toByteArray())).result)
        val truncated = zip("a/message_1.json" to jsonOf(chat).toByteArray()).copyOf(60)
        assertNotEquals(ImportResult.OK, parse(truncated).result)
        assertEquals(ImportResult.MALFORMED, parse("").result)
    }

    @Test fun zipWithNonUtf8EntryNameIsMalformed() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out, java.nio.charset.Charset.forName("GBK")).use { z -> z.putNextEntry(ZipEntry("聊天/message_1.json")); z.write(jsonOf(chat).toByteArray()); z.closeEntry() }
        val bytes = out.toByteArray()
        assertEquals("general-purpose flag bit 11 (UTF-8 names) is clear", 0, bytes[7].toInt() and 0x08)
        assertEquals(ImportResult.MALFORMED, parse(bytes).result)
    }

    private fun parsePrivate(file: String, vararg hoursAgo: Int) = InstagramExport.parse(ByteArrayInputStream(file.toByteArray()), null, private = hoursAgo.map { now - it * hour - 1_000L..now - it * hour + 1_000L })
    @Test fun aGroupWithOnlyPrivateMessagesIsNotMentioned() {
        val people = listOf("Cy Pal", friend, teen); val club = jsonOf(listOf(M("Cy Pal", "one", 1), M(friend, "two", 2), M(teen, "three", 3)), people)
        val all = parsePrivate(club, 1, 2, 3); assertEquals(ImportResult.OK, all.result); assertEquals(0, all.groups); assertEquals(0, all.conversations.size + all.unclear.size)
        val said = ScoresChildCopy.exportResult(ImportSummary(all.result, groups = all.groups)).second; assertTrue(said, said.contains("沒有可以分析的訊息")); assertFalse(said, said.contains("一對一") || said.contains("私人"))
        assertEquals("one message is left", 1, parsePrivate(club, 1, 2).groups)
        val unlisted = jsonOf(listOf(M("Cy Pal", "one", 1), M(friend, "two", 2), M(teen, "three", 3)))
        assertEquals("a private message still shows that it is a group", 1, parsePrivate(unlisted, 1).groups); assertEquals(0, parsePrivate(unlisted, 1, 2, 3).groups)
        assertEquals("nor is a chat that nobody can assign", 0, parsePrivate(jsonOf(listOf(M(friend, "one", 1)), listOf(friend, friend)), 1).unclear.size)
    }
    @Test fun aPrivateMessageWithoutAWriterDoesNotCountAsMissing() {
        val file = jsonOf(chat + M("", "no name", 9))
        assertTrue(parsePrivate(file, 8).conversations.single().cut); assertFalse(parsePrivate(file, 9).conversations.single().cut)
    }
}
