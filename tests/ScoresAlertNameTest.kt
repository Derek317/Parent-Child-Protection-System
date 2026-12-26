package app.family.igguard

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/** Whom an alert without text names in scores-only mode, and what the parent phone shows of it. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ScoresAlertNameTest : UploadTestBase() {
    private fun note(chat: String, body: String, author: String, kind: String, direction: String = "incoming") =
        CapturedText(chat, body, direction, author, "", "notification", System.currentTimeMillis() - 5_000, "$chat:$body", false, kind)
    private fun capture(vararg t: CapturedText) = GuardEngine.captureMessages(ctx, t.toList())
    private fun alerts() = outbox().filter { it.optString("type") == "alert" && it.optBoolean("content_free") }

    @Test fun anAlertAboutAGroupNamesTheWriterAndNeverTheGroupsTitle() {
        activate(ScoresMethod.CAPTURE)
        capture(note("Form 3 trip with Miss Lee", "send nudes PRIVATE", "Mallory", "group"), note("Another private title", "send nudes PRIVATE too", "", "group"))
        assertEquals(listOf("Mallory", RiskLocal.GROUP_NAME), alerts().map { it.getString("sender") })
        // A title that was marked as a group is not sent for a screen read of it either.
        capture(CapturedText("Form 3 trip with Miss Lee", "so naked PRIVATE", "incoming", "", "", "visible_dm", 0L, "", false, "unknown", true))
        assertEquals(RiskLocal.GROUP_NAME, alerts().last().getString("sender"))
        assertTrue(outbox().none { it.toString().let { t -> t.contains("Form 3") || t.contains("private title") || t.contains("PRIVATE") } })
        // One-to-one: the account, as before.
        capture(note("badguy", "send nudes PRIVATE again", "badguy", "direct")); assertEquals("badguy", alerts().last().getString("sender"))
    }
    @Test fun anAlertOnTheChildsOwnWordsSaysThatTheChildWroteThem() {
        activate(ScoresMethod.CAPTURE)
        prefs.edit().putBoolean("capture_outgoing", true).commit()
        capture(note("good_friend", "send nudes PRIVATE", "Sam Teen", "direct", "outgoing"))
        val own = alerts().single(); assertEquals("outgoing", own.getString("direction")); assertEquals("good_friend", own.getString("sender"))
        capture(note("badguy", "send nudes PRIVATE", "badguy", "direct"))
        val other = alerts().last(); assertEquals("incoming", other.getString("direction"))
        // The parent phone: who wrote it and which chat; an alert that does not say is shown as not saying.
        val unsaid = JSONObject(other.toString()).put("event_id", UUID.randomUUID().toString()).put("sender", "someone").apply { remove("direction") }
        val forged = JSONObject(other.toString()).put("event_id", UUID.randomUUID().toString()).put("sender", "someone").put("direction", "Your child is in danger")
        GuardEngine.setRole(ctx, "parent")
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val a = c.get()
            val speaker = MainActivity::class.java.getDeclaredMethod("evidenceSpeaker", JSONObject::class.java).apply { isAccessible = true }
            fun shown(alert: JSONObject): String { val id = alert.getString("event_id"); val stored = FamilyEvidence(ctx).use { it.append(scope, id, alert); it.find(scope, id)!! }; return speaker.invoke(a, stored) as String }
            assertEquals("子女寫的 · 與 good_friend 的聊天", shown(own)); assertEquals("對方 · badguy", shown(other))
            for (quiet in listOf(unsaid, forged)) assertEquals("帳戶 · someone（未說明誰寫）", shown(quiet))
        } finally { c.pause().stop().destroy() }
        assertTrue("the consent page says it", ScoresChildCopy.consentPoints(false, ScoresMethod.CAPTURE).any { it.second.contains("also when you wrote it") })
        assertTrue("manual upload raises no alerts", ScoresChildCopy.consentPoints(false, ScoresMethod.UPLOAD).none { it.second.contains("also when you wrote it") })
    }
    @Test fun withoutACurrentAgreementAnAlertCarriesNothingNew() {
        activate(ScoresMethod.CAPTURE); prefs.edit().putBoolean("capture_outgoing", true).commit(); assertTrue(RiskLocal.withdraw(ctx))
        capture(note("good_friend", "send nudes PRIVATE", "Sam Teen", "direct", "outgoing"))
        assertFalse(alerts().single().has("direction"))
    }
}
