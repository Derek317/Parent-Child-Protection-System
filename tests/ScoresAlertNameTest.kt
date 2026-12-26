package app.family.igguard

import android.app.Notification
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

    @Test fun theParentReadsTheFixedNamesInItsOwnLanguageAndAContactsNameAsItIs() {
        fun shown(stored: String): List<String> = listOf(AlertText.sender(JSONObject().put("type", "alert").put("reason", "stranger_message").put("sender", stored)), ConversationCapture.displayLabel(stored, false),
            ScoresUi.parentView(listOf(RiskScoreRow(stored, 60.0, null, 1L))).single().label)
        fun sent(language: String) = run { Lang.choose(ctx, language); listOf(RiskLocal.GROUP_NAME, RiskLocal.UNCONFIRMED_NAME, RiskReporter.NO_NAME) }
        val names = mapOf("zh" to listOf("群組聊天", "未能確認的聊天", "（沒有名稱）"), "en" to listOf("group chat", "unconfirmed chat", "(no name)"))
        try {
            for (child in names.keys) { val stored = sent(child); for ((parent, expected) in names) { Lang.choose(ctx, parent)
                for ((name, want) in stored.zip(expected)) { assertEquals("$child to $parent", List(3) { want }, shown(name)); assertTrue(ScoresUi.rowDescription(RiskScoreRow(name, 60.0, null, 1L)).contains(want)) }
                assertEquals(List(3) { "Group chat fans" }, shown("Group chat fans")) } }
        } finally { Lang.choose(ctx, "auto") }
    }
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
    /** A notification as the listener gets it: flagged as a group, with or without a separate conversation title, and without a message list. */
    private fun post(title: String, header: String?, body: String, group: Boolean = true) {
        val n = Notification.Builder(ctx, "test").setSmallIcon(android.R.drawable.ic_lock_idle_lock).setContentTitle(title).setContentText(body).build()
        n.extras.putBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, group); if (header != null) n.extras.putString(Notification.EXTRA_CONVERSATION_TITLE, header)
        val service = Robolectric.buildService(IgNotificationListener::class.java).create()
        try { service.get().onNotificationPosted(android.service.notification.StatusBarNotification(GuardEngine.INSTAGRAM_PKG, GuardEngine.INSTAGRAM_PKG, body.hashCode(), null, 0, 0, 0, n, android.os.UserHandle.getUserHandleForUid(0), System.currentTimeMillis())) } finally { service.destroy() }
    }
    private fun screenRead(title: String, body: String) = capture(CapturedText(title, body, "incoming", "", "", "visible_dm", 0L, "", false, "unknown", true))
    @Test fun aGroupNoticeWithoutAMessageListNeverSendsItsTitleNorDoesALaterScreenRead() {
        for ((i, form) in listOf("Form 3 trip" to null, "Form 3 trip: Alice" to null, "Form 3 trip: Alice" to "Form 3 trip").withIndex()) {
            if (i > 0) resetChild()
            activate(ScoresMethod.CAPTURE)
            post(form.first, form.second, "send nudes PRIVATE"); assertEquals("$form", listOf(RiskLocal.GROUP_NAME), alerts().map { it.getString("sender") })
            assertTrue("$form: set aside", RiskLocal.status(ctx).unknownThreads > 0)
            // Months later the set-aside mark has lapsed; the title is still known to be a group's.
            FamilyEvidence(ctx).use { it.writableDatabase.execSQL("DELETE FROM risk_unknown") }
            screenRead("Form 3 trip", "so naked PRIVATE"); assertEquals("$form", RiskLocal.GROUP_NAME, alerts().last().getString("sender")); assertEquals(0, count("risk_store"))
            assertTrue("$form", outbox().none { it.toString().contains("Form 3") })
        }
    }
    @Test fun aTitleThatWasAGroupsBeforeScoresOnlyModeOrAKeyUpdateIsStillNotSent() {
        post("Form 3 trip", null, "hello PRIVATE")
        activate(ScoresMethod.CAPTURE); screenRead("Form 3 trip", "send nudes PRIVATE"); assertEquals(RiskLocal.GROUP_NAME, alerts().single().getString("sender"))
        GuardEngine.setFamilyToken(ctx, UUID.randomUUID().toString(), preserveFamilyHistory = true)
        screenRead("Form 3 trip", "so naked PRIVATE"); assertEquals(RiskLocal.GROUP_NAME, alerts().last().getString("sender"))
    }
    @Test fun withoutACurrentAgreementTheWriterInAGroupIsNotNamed() {
        activate(ScoresMethod.CAPTURE); assertTrue(RiskLocal.withdraw(ctx))
        capture(note("Form 3 trip", "send nudes PRIVATE", "Mallory", "group")); assertEquals(RiskLocal.GROUP_NAME, alerts().single().getString("sender"))
        screenRead("Form 3 trip", "so naked PRIVATE"); assertEquals(RiskLocal.GROUP_NAME, alerts().last().getString("sender"))
        capture(note("badguy", "send nudes PRIVATE too", "badguy", "direct")); assertEquals("badguy", alerts().last().getString("sender"))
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
            val extra = JSONObject(own.toString()).put("event_id", UUID.randomUUID().toString()).apply { remove("content_free") }
            assertEquals("子女寫的 · 與 good_friend 的聊天", shown(own)); assertEquals("without scores-only mode too", "子女寫的 · 與 good_friend 的聊天", shown(extra)); assertEquals("對方 · badguy", shown(other))
            for (quiet in listOf(unsaid, forged)) assertEquals("帳戶 · someone（未說明誰寫）", shown(quiet))
        } finally { c.pause().stop().destroy() }
        assertTrue("the consent page says it", ScoresChildCopy.consentPoints(false, ScoresMethod.CAPTURE).any { it.second.contains("also when you wrote it") })
        assertTrue(ScoresChildCopy.consentPoints(false, ScoresMethod.CAPTURE).any { it.second.contains("Its title is then sent as the account name") && it.second.contains("群組名稱會當作帳戶名稱傳送") })
        assertTrue("manual upload raises no alerts", ScoresChildCopy.consentPoints(false, ScoresMethod.UPLOAD).none { it.second.contains("also when you wrote it") })
    }
    @Test fun withoutACurrentAgreementAnAlertCarriesNothingNew() {
        activate(ScoresMethod.CAPTURE); prefs.edit().putBoolean("capture_outgoing", true).commit(); assertTrue(RiskLocal.withdraw(ctx))
        capture(note("good_friend", "send nudes PRIVATE", "Sam Teen", "direct", "outgoing"))
        assertFalse(alerts().single().has("direction"))
    }
}
