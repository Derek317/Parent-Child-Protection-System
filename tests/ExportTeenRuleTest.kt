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

/** Telling the teen from the other person in an export: one odd thread must not sink the file, and a handle that is not the display name must not stop the JSON list from deciding. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ExportTeenRuleTest {
    private val now = System.currentTimeMillis()
    private val hour = 3_600_000L
    private val teen = "Alex Teen"
    private fun json(participants: List<String>, vararg messages: Triple<String, String, Int>) = JSONObject()
        .put("participants", JSONArray(participants.map { JSONObject().put("name", it) }))
        .put("messages", JSONArray(messages.map { (s, t, ago) -> JSONObject().put("sender_name", s).put("timestamp_ms", now - ago * hour).put("content", t) })).toString()
    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> for ((name, text) in entries) { z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray()); z.closeEntry() } }
        return out.toByteArray()
    }
    private fun parse(bytes: ByteArray, child: String? = null) = InstagramExport.parse(ByteArrayInputStream(bytes), child, ExportLimits())

    @Test fun aThreadTheTeenNeverAnsweredIsAOneToOneChatOfIncomingMessages() {
        val export = zip(
            "inbox/bea_1/message_1.json" to json(listOf("Bea Friend", teen), Triple("Bea Friend", "hello", 1), Triple(teen, "hi Bea", 2)),
            "inbox/cal_2/message_1.json" to json(listOf("Cal Pal", teen), Triple("Cal Pal", "ready?", 3), Triple(teen, "yes", 4)),
            "inbox/stranger_3/message_1.json" to json(listOf("Some Stranger", teen), Triple("Some Stranger", "answer me", 4), Triple("Some Stranger", "hey you", 5)))
        val p = parse(export)
        assertEquals(ImportResult.OK, p.result); assertEquals(0, p.groups)
        assertEquals(setOf("Bea Friend", "Cal Pal", "Some Stranger"), p.conversations.map { it.label }.toSet())
        assertEquals(listOf(false to "hey you", false to "answer me"), p.conversations.single { it.label == "Some Stranger" }.messages.map { it.outgoing to it.text })
        assertTrue(p.conversations.filter { it.label != "Some Stranger" }.all { c -> c.messages.any { it.outgoing } })
    }
    @Test fun aGroupTheTeenNeverWroteInIsSkippedAndDoesNotHideTheTeen() {
        val export = zip(
            "inbox/bea_1/message_1.json" to json(listOf("Bea Friend", teen), Triple("Bea Friend", "hello", 1), Triple(teen, "hi Bea", 2)),
            "inbox/cal_2/message_1.json" to json(listOf("Cal Pal", teen), Triple("Cal Pal", "ready?", 3), Triple(teen, "yes", 4)),
            "inbox/club_3/message_1.json" to json(listOf("Bea Friend", "Cal Pal", teen), Triple("Bea Friend", "party at 8", 5), Triple("Cal Pal", "count me in", 6)))
        val p = parse(export)
        assertEquals(ImportResult.OK, p.result); assertEquals(1, p.groups)
        assertEquals(setOf("Bea Friend", "Cal Pal"), p.conversations.map { it.label }.toSet())
        assertTrue(p.conversations.all { c -> c.messages.any { it.outgoing } && c.messages.none { it.text == "party at 8" } })
    }
    @Test fun aGroupWhereOnlyOneOtherPersonWroteIsStillAGroup() {
        val export = zip(
            "inbox/bea_1/message_1.json" to json(listOf("Bea Friend", teen), Triple("Bea Friend", "hello", 1), Triple(teen, "hi Bea", 2)),
            "inbox/quiet_2/message_1.json" to json(listOf("Bea Friend", "Silent Third", teen), Triple("Bea Friend", "secret plan", 3), Triple(teen, "ok", 4)),
            // A list that is shorter than the people who wrote: the writers count too.
            "inbox/left_3/message_1.json" to json(listOf("Cal Pal", teen), Triple("Cal Pal", "bye", 5), Triple("Dee Mate", "see you", 6), Triple(teen, "bye", 7)))
        val p = parse(export)
        assertEquals(2, p.groups); assertEquals("Bea Friend", p.conversations.single().label)
        assertTrue(p.conversations.single().messages.none { it.text == "secret plan" })
    }
    @Test fun theFolderNamedAfterTheOtherPersonTellsTheTeen() {
        // The list names the teen first here; the folder still shows who the other person is.
        val p = parse(zip("inbox/annlee_1234567890/message_1.json" to json(listOf(teen, "Ann Lee"), Triple("Ann Lee", "call me", 1), Triple(teen, "yes", 2), Triple("Ann Lee", "you there?", 3))))
        val c = p.conversations.single()
        assertEquals("Ann Lee", c.label)
        assertEquals(listOf(false to "you there?", true to "yes", false to "call me"), c.messages.map { it.outgoing to it.text })
    }
    @Test fun aNameTheFolderCannotShowTakesTheTeenFromAnotherThread() {
        val bea = "inbox/beafriend_1/message_1.json" to json(listOf("Bea Friend", teen), Triple("Bea Friend", "hello", 1), Triple(teen, "hi Bea", 2))
        val chen = "inbox/chenxiaoming_2/message_1.json" to json(listOf(teen, "陳小明"), Triple("陳小明", "你好", 3), Triple(teen, "hi", 4))
        val p = parse(zip(chen, bea))
        assertEquals(ImportResult.OK, p.result)
        assertEquals(setOf("Bea Friend", "陳小明"), p.conversations.map { it.label }.toSet())
        assertEquals(listOf(true to "hi", false to "你好"), p.conversations.single { it.label == "陳小明" }.messages.map { it.outgoing to it.text })
    }
    @Test fun withNoFolderMatchingTheTeenIsTheOneInTheMostThreads() {
        val a = "inbox/chenxiaoming_1/message_1.json" to json(listOf(teen, "陳小明"), Triple("陳小明", "你好", 1), Triple(teen, "hi", 2))
        val b = "inbox/lihua_2/message_1.json" to json(listOf(teen, "李華"), Triple("李華", "早晨", 3), Triple(teen, "morning", 4))
        val p = parse(zip(a, b))
        assertEquals(ImportResult.OK, p.result); assertEquals(setOf("陳小明", "李華"), p.conversations.map { it.label }.toSet())
        assertTrue(p.conversations.all { c -> c.messages.single { it.outgoing }.text in setOf("hi", "morning") })
    }
    @Test fun aStoredHandleThatIsNotInTheFileFallsBackToTheParticipantList() {
        val text = json(listOf("Bea Friend", teen), Triple("Bea Friend", "hello", 1), Triple(teen, "hi", 2)).toByteArray()
        val p = parse(text, child = "alex.handle_99")
        assertEquals(ImportResult.OK, p.result); assertEquals("Bea Friend", p.conversations.single().label)
        assertEquals(true, p.conversations.single().messages.first().outgoing)
        // A name that is in the file still decides over the list.
        assertEquals("Bea Friend", parse(text, child = teen).conversations.single().label)
        assertEquals(teen, parse(text, child = "Bea Friend").conversations.single().label)
    }
}
