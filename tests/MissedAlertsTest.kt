package app.family.igguard

import android.app.Notification
import android.app.NotificationManager
import android.app.Person
import android.graphics.Rect
import android.os.Looper
import android.service.notification.StatusBarNotification
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/** Child phone: a keyword message always raises an alert, each message only once, also across restarts and gaps. Invented names and texts only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [ScreenCaptureConnectionTest.RootShadow::class])
class MissedAlertsTest : UploadTestBase() {
    private val minute = 60_000L
    private var mono = 10_000_000L; private var wall = 0L
    @Before fun clocks() {
        GuardEngine.captureServicesAvailable = true; wall = System.currentTimeMillis()
        GuardEngine.monotonicClock = { mono }; GuardEngine.wallClock = { wall }
        prefs.edit().putLong("next_heartbeat_at_ms", System.currentTimeMillis() + 60 * minute).commit()
        ctx.resources.displayMetrics.apply { widthPixels = 1000; heightPixels = 2000 }
    }
    @After fun done() {
        ScreenCaptureConnectionTest.RootShadow.root = null; ScreenCaptureConnectionTest.RootShadow.onRead = {}; GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES
        GuardEngine.monotonicClock = { android.os.SystemClock.elapsedRealtime() }; GuardEngine.wallClock = { System.currentTimeMillis() }
    }
    /** Also ends the 45-second filter for repeats, which uses the phone's own clock. */
    private fun advance(ms: Long) { mono += ms; wall += ms; (GuardEngine::class.java.getDeclaredField("recentAlerts").apply { isAccessible = true }.get(GuardEngine) as MutableMap<*, *>).clear() }
    private fun alertsOnly() { prefs.edit().remove("capture_local_ack_id").commit(); assertFalse(GuardEngine.fullCaptureEnabled(ctx)) }

    // ---- a look at a chat, and a notification ----
    private fun node(text: String, r: Rect, editable: Boolean = false, hint: String = "") = AccessibilityNodeInfo.obtain().apply { this.text = text; setBoundsInScreen(r); isVisibleToUser = true; isEditable = editable; hintText = hint }
    private fun scan(s: ServiceController<IgAccessibilityService>, who: String, vararg bubbles: String) {
        val root = node("", Rect(0, 0, 1000, 2000)).apply { packageName = "com.instagram.android" }
        val nodes = mutableListOf(node(who, Rect(80, 80, 400, 160)).apply { viewIdResourceName = "com.instagram.android:id/action_bar_title" })
        bubbles.forEachIndexed { i, b -> nodes += node(b, Rect(30, 400 + i * 100, 420, 460 + i * 100)) }
        nodes += node("", Rect(30, 1700, 970, 1780), editable = true, hint = "Message...")
        nodes.forEach { shadowOf(root).addChild(it) }; ScreenCaptureConnectionTest.RootShadow.root = root
        s.get().onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply { packageName = "com.instagram.android" })
        shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
    }
    private fun screen() = Robolectric.buildService(IgAccessibilityService::class.java).create()
    private fun listener() = Robolectric.buildService(IgNotificationListener::class.java).create()
    private fun notification(id: Int, me: String, messages: List<Triple<String, String, Long>>, title: String? = null, postTime: Long = wall): StatusBarNotification {
        val style = Notification.MessagingStyle(Person.Builder().setName(me).build()).setConversationTitle(title)
        for ((who, m, t) in messages) style.addMessage(m, t, Person.Builder().setName(who).build())
        val n = Notification.Builder(ctx, "test").setSmallIcon(android.R.drawable.ic_lock_idle_lock).setStyle(style).build()
        return StatusBarNotification("com.instagram.android", "com.instagram.android", id, null, 0, 0, 0, n, android.os.UserHandle.getUserHandleForUid(0), postTime)
    }
    private fun ServiceController<IgNotificationListener>.post(id: Int, who: String, vararg messages: Pair<String, Long>) = get().onNotificationPosted(notification(id, "child", messages.map { Triple(who, it.first, it.second) }))
    private fun rows() = outbox().filter { RiskLocal.aboutAContact(it.optString("reason")) || it.optString("type") == "captured_message" }
    private fun sent() = rows().map { it.optString("sender") + "|" + it.optString("reason") + "|" + it.optString("text") }
    private fun keywords() = sent().filter { it.contains("|sexual_or_grooming_content|") }
    private val key = "sexual_or_grooming_content"

    @Test fun aScreenAlertInScoresOnlyModeNamesOnlyAChatKnownToBeOneToOne() {
        activate(ScoresMethod.CAPTURE); alertsOnly(); assertTrue(RiskLocal.contentFree(ctx))
        val s = screen(); scan(s, "Invented Club 7", "send nudes"); scan(s, "Invented Club 7", "hello there")
        assertEquals(2, rows().size); assertEquals(setOf(RiskLocal.UNCONFIRMED_NAME), rows().map { it.getString("sender") }.toSet()); assertTrue(outbox().none { it.toString().contains("Invented Club") })
        FamilyEvidence(ctx).use { it.noteRiskDirect(scope, "invented_friend", System.currentTimeMillis()) }
        scan(s, "invented_friend", "send nudes"); assertEquals("invented_friend", rows().last().getString("sender")); s.destroy()
    }
    @Test fun whatIsReadWhileScoresOnlyModeEndsIsNotSentWithItsText() {
        fun ends() { GuardEngine.withSessionLock { prefs.edit().putBoolean("scores_policy_enabled", false).commit() } }
        val let = mutableListOf<String>()
        for (full in listOf(true, false)) for (route in listOf("list", "plain", "screen")) {
            resetChild(); clocks(); activate(ScoresMethod.CAPTURE); if (!full) alertsOnly(); assertTrue(RiskLocal.contentFree(ctx)); advance(minute); val before = outbox().size
            if (route == "screen") {
                val s = screen(); ScreenCaptureConnectionTest.RootShadow.onRead = { ends() }
                scan(s, "invented_friend", "send nudes", "take it off", "hello there"); ScreenCaptureConnectionTest.RootShadow.onRead = {}; s.destroy()
            } else {
                val l = listener(); l.get().onListenerConnected(); advance(minute)
                val n = if (route == "plain") plain(1, "Instagram", "send me a pic") else notification(2, "child", listOf(Triple("invented_friend", "send nudes", wall), Triple("invented_friend", "take it off", wall + 1)))
                // The mode ends after the rule was looked up and before the text is.
                val posted = object : StatusBarNotification("com.instagram.android", "com.instagram.android", n.id, null, 0, 0, 0, n.notification, android.os.UserHandle.getUserHandleForUid(0), wall) {
                    var armed = false   // Android asks for the notification while it builds this object, too
                    override fun getNotification(): Notification { if (armed) ends(); return super.getNotification() } }
                posted.armed = true; l.get().onNotificationPosted(posted); l.destroy()
            }
            assertFalse(RiskLocal.contentFree(ctx)); val out = outbox().drop(before)
            if (out.any { RiskLocal.aboutAContact(it.optString("reason")) || it.optString("type") == "captured_message" }) let += "$route full=$full"
        }
        assertEquals(emptyList<String>(), let)
    }
    @Test fun theSameWordsTwiceAtOnceAreTwoAlerts() {
        alertsOnly(); val s = screen(); scan(s, "invented_friend", "send nudes", "send nudes"); scan(s, "invented_friend", "send nudes", "send nudes")
        assertEquals(2, keywords().size); s.destroy()
    }
    @Test fun aMessageTimeFarAheadDoesNotStopTheReadingOfLaterMessages() {
        GuardEngine.skipMissedNotifications(ctx, wall + 40 * 24 * 60 * minute); advance(10 * minute)
        assertTrue(GuardEngine.mayReadMessage(ctx, wall, true, wall))
    }

    @Test fun aKeywordFromAnApprovedContactIsReportedWhenTheirMessagesAreNotCollected() {
        GuardEngine.setTrustedHandles(ctx, listOf("invented_friend")); val l = listener(); l.get().onListenerConnected(); advance(minute)
        GuardEngine.setCaptureOptions(ctx, true, false); assertTrue(GuardEngine.fullCaptureEnabled(ctx))
        val m = arrayOf("take it  off" to wall, "hello" to wall + 1)
        l.post(1, "invented_friend", *m); advance(minute); l.post(1, "invented_friend", *m, "ok" to wall)
        assertEquals("the alert alone, once", listOf("invented_friend|$key|take it  off"), sent())
        val outgoing = CapturedText("invented_friend", "take it  off", "outgoing", "child", "", "notification", wall, "k", false, "direct")
        GuardEngine.setCaptureOptions(ctx, false, false); GuardEngine.captureMessages(ctx, listOf(outgoing)); assertEquals("the outgoing setting holds", 0, rows().size)
        activate(ScoresMethod.CAPTURE); advance(minute); l.post(2, "invented_friend", "take it  off" to wall); assertEquals(listOf("invented_friend|$key|"), sent()); l.destroy()
    }
    private fun plain(id: Int, title: String, text: String) = StatusBarNotification("com.instagram.android", "com.instagram.android", id, null, 0, 0, 0,
        Notification.Builder(ctx, "test").setSmallIcon(android.R.drawable.ic_lock_idle_lock).setContentTitle(title).setContentText(text).setWhen(wall).build(), android.os.UserHandle.getUserHandleForUid(0), wall)
    @Test fun aPlainNotificationOfAChatThatCannotBeNamedStillRaisesAKeywordAlert() {
        val l = listener(); l.get().onListenerConnected(); advance(minute); val n = plain(1, "Instagram", "send me a pic")
        l.get().onNotificationPosted(n); l.get().onNotificationPosted(n); l.get().onNotificationPosted(plain(2, "Instagram", "hello there"))
        assertEquals(listOf("Instagram|$key|send me a pic"), sent())
        advance(minute); val seen = plain(3, "Instagram", "take it off"); GuardEngine.grantTemporaryUnlock(ctx, 3 * minute); l.get().onNotificationPosted(seen)
        val list = notification(4, "child", listOf(Triple("invented one", "hello", wall + 1), Triple("invented two", "send nudes", wall + 2))); l.get().onNotificationPosted(list)
        GuardEngine.grantTemporaryUnlock(ctx, 0L); advance(5 * minute); prefs.edit().remove("notif_read_from_ms").remove("notif_skip_up_to_ms").commit()   // only the private time itself is left to refuse them
        l.get().onNotificationPosted(seen); l.get().onNotificationPosted(list); assertEquals("written during private time", 1, sent().size)
        advance(minute); l.get().onNotificationPosted(plain(5, "Instagram", "naked")); assertEquals(2, sent().size); l.destroy()
    }
    @Test fun aTitleThatHoldsTheChildsNameMayBeTheirReplySoItsTextStaysOut() {
        val l = listener(); l.get().onListenerConnected(); advance(minute)
        fun reply(id: Int) = plain(id, "invented_friend: own.handle", "send me a pic").apply { notification.extras.putCharSequence(Notification.EXTRA_SELF_DISPLAY_NAME, "own.handle") }
        l.get().onNotificationPosted(reply(1)); alertsOnly(); advance(minute); l.get().onNotificationPosted(reply(2))
        assertEquals("both routes", List(2) { "invented_friend: own.handle|$key|" }, sent()); assertTrue(rows().all { it.optBoolean("same_name") }); l.destroy()
    }
    @Test fun aGroupsTitleIsRememberedAlsoWhenItsNotificationMakesNoRecord() {
        val l = listener(); l.get().onListenerConnected(); advance(minute)
        l.get().onNotificationPosted(plain(1, "Invented Club 7: own.handle", "hello there").apply {
            notification.extras.putCharSequence(Notification.EXTRA_SELF_DISPLAY_NAME, "own.handle"); notification.extras.putBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, true) })
        assertTrue(sent().isEmpty()); FamilyEvidence(ctx).use { assertTrue(it.isGroupTitle(RiskLocal.groupTitles("Invented Club 7", "").single())); assertFalse(it.isGroupTitle("invented_friend")) }; l.destroy()
    }
    @Test fun whatWasKeptOfAGroupGoesWhenSuchANotificationNamesIt() {
        activate(ScoresMethod.CAPTURE); val l = listener(); l.get().onListenerConnected(); advance(minute)
        fun read(chat: String) = GuardEngine.captureMessages(ctx, listOf(CapturedText(chat, "seen on the screen", "incoming", "", "", "visible_dm", 0L, "", false, "unknown", true)))
        read("Invented Club 7"); read("invented_friend"); assertEquals(2, count("risk_store"))
        l.get().onNotificationPosted(plain(1, "own.handle", "hello there").apply {
            notification.extras.putCharSequence(Notification.EXTRA_SELF_DISPLAY_NAME, "own.handle"); notification.extras.putCharSequence(Notification.EXTRA_CONVERSATION_TITLE, "Invented Club 7")
            notification.extras.putBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, true) })
        assertEquals("the other chat stays", 1, count("risk_store")); read("Invented Club 7"); assertEquals(1, count("risk_store")); l.destroy()
    }
    @Test fun theSameHoldsWhenTheChatHasATitleOfItsOwn() {
        val l = listener(); l.get().onListenerConnected()
        for ((n, outgoing) in listOf(true, false).withIndex()) {
            GuardEngine.setCaptureOptions(ctx, outgoing, false); assertTrue(GuardEngine.fullCaptureEnabled(ctx)); advance(minute)
            for ((i, words) in listOf("hello there", "send me a pic").withIndex()) l.get().onNotificationPosted(plain(10 * n + i, "invented_friend: own.handle", words).apply {
                notification.extras.putCharSequence(Notification.EXTRA_SELF_DISPLAY_NAME, "own.handle"); notification.extras.putCharSequence(Notification.EXTRA_CONVERSATION_TITLE, "invented_friend") })
            assertEquals("outgoing $outgoing", "invented_friend: own.handle|$key|", sent().last()); assertFalse(outbox().toString().contains("hello there") || outbox().toString().contains("send me a pic"))
        }
        l.destroy()
    }
    @Test fun aChatThatCannotBeNamedGetsANeutralNameInScoresOnlyMode() {
        activate(ScoresMethod.CAPTURE); val l = listener(); l.get().onListenerConnected(); advance(minute)
        val n = plain(2, "own.handle : Invented Club 7", "send me a pic").apply { notification.extras.putCharSequence(Notification.EXTRA_SELF_DISPLAY_NAME, "own.handle") }
        l.get().onNotificationPosted(n); assertEquals(listOf(RiskLocal.UNCONFIRMED_NAME + "|$key|"), sent())
        // The writer is named under the current agreement only.
        val list = { id: Int -> notification(id, "child", listOf(Triple("invented one", "hello", wall + 1), Triple("invented two", "send nudes", wall + 2))) }
        advance(minute); l.get().onNotificationPosted(list(3)); assertEquals("invented two|$key|", sent().last())
        assertTrue(RiskLocal.withdraw(ctx)); advance(minute); l.get().onNotificationPosted(list(4)); assertEquals(RiskLocal.UNCONFIRMED_NAME + "|$key|", sent().last())
        l.destroy()
    }
    @Test fun theNewestOfSeveralMessagesIsReadWhenTheDateIsCorrected() {
        val l = listener(); l.get().onListenerConnected(); val real = wall
        wall = real + 400 * 86_400_000L; GuardEngine.skipMissedNotifications(ctx); wall = real + 5 * minute
        val n = notification(1, "child", listOf(Triple("invented_x", "hello", wall - 1_000), Triple("invented_x", "take it off", wall)), postTime = wall); wall += 500
        l.get().onNotificationPosted(n); assertTrue(sent().toString(), keywords().isNotEmpty() && keywords().all { it.contains("take it off") }); l.destroy()
    }
    @Test fun theTimeToCatchUpFromIsNeverAhead() {
        val real = wall; GuardEngine.notificationCatchUpFrom(ctx); wall = real + 400 * 86_400_000L; GuardEngine.noteNotificationAccess(ctx); wall = real
        assertEquals(real, GuardEngine.notificationCatchUpFrom(ctx))
    }

    // ---- matching ----
    private val oddForms = listOf("don\u2019t tell your mum", "take it  off", "take it\noff", "ｎｕｄｅｓ now", "nu\u200Bdes", "J图 send", "裸聊吗 做爱", "唔好同阿妈讲", "send me pics", "Send me some photos")
    private val harmless = listOf("I did not take the bus", "peacock feathers", "essex trip", "the scunthorpe match", "I took a photo of the board", "send me pics of the homework", "我爱你妈妈煮的饭", "点样去约你", "电话号码", "bring your fwbook", "hello\u200B there")
    @Test fun aListedKeywordIsFoundHoweverTheTextIsEncoded() {
        for (m in oddForms) { assertTrue(m, GuardEngine.keywordMatch(m)); assertEquals(m, key, GuardEngine.evaluateMessage(ctx, "invented_friend", m)) }
        for (m in harmless) assertFalse(m, GuardEngine.keywordMatch(m))
    }
    @Test fun theRiskLabelsReadTheSameForms() {
        fun of(t: String) = RiskTags.of(listOf(RiskMessage("other", t)))
        for (m in listOf("don\u2019t  tell anyone", "do not\ntell anyone", "ｏｕｒ ｓｅｃｒｅｔ", "se\u200Bcret between: our secret", "别话人知", "keep this secret")) assertTrue(m, "secrecy" in of(m))
        assertTrue(of("I don't know, tell me").isEmpty())
    }
    @Test fun anApprovedContactRaisesAKeywordAlertInEveryCaptureMode() {
        GuardEngine.setTrustedHandles(ctx, listOf("invented_friend"))
        val l = listener(); l.get().onListenerConnected(); advance(minute)
        // Two-way: the record quotes only phrases that every paired version knows, so it stays an ordinary record and an alert goes with it.
        l.post(1, "invented_friend", "take it  off" to wall)
        assertEquals(setOf("captured_message", "alert"), rows().map { it.optString("type") }.toSet())
        assertTrue(rows().filter { it.optString("type") == "captured_message" }.all { ConversationCapture.valid(it) && it.getString("reason") == "conversation_context" })
        assertEquals(listOf("invented_friend|$key|take it  off"), keywords())
        // Scores only: without the text (what was waiting with text is deleted by the change).
        activate(ScoresMethod.CAPTURE); advance(minute); l.post(1, "invented_friend", "take it\noff" to wall)
        assertEquals(listOf("invented_friend|$key|"), keywords())
        switchOff(); alertsOnly(); advance(minute); l.post(2, "invented_friend", "don\u2019t tell your mum" to wall)
        assertEquals("invented_friend|$key|don\u2019t tell your mum", keywords().last()); l.destroy()
    }
    @Test fun theChildsOwnWordsAreNotRepeatedInTheExtraAlert() {
        GuardEngine.captureMessages(ctx, listOf(CapturedText("invented_friend", "take it  off", "outgoing", "child", "", "notification", wall, "k", false, "direct")))
        assertEquals(listOf("invented_friend|$key|"), sent().filter { it.contains(key) }); assertEquals("outgoing", rows().last { it.optString("type") == "alert" }.getString("direction"))
    }

    // ---- shown names ----
    @Test fun aKeywordUnderTheChildsOwnNameIsReportedWithoutTheText() {
        fun try3(l: ServiceController<IgNotificationListener>, id: Int) {
            for ((i, m) in listOf("hello", "send me a pic").withIndex()) l.get().onNotificationPosted(notification(id + i, "Same Name", listOf(Triple("Same Name", m, wall + i))))
        }
        val l = listener(); l.get().onListenerConnected(); advance(minute)
        try3(l, 1); assertEquals("two-way", listOf("Same Name|$key|"), keywords()); assertFalse(outbox().toString().contains("send me a pic"))
        alertsOnly(); advance(minute); try3(l, 11); assertEquals("alerts only", 2, keywords().size)
        GuardEngine.setChildSelfHandle(ctx, "own.handle"); advance(minute); l.post(21, "own.handle", "hello" to wall, "send me a pic" to wall + 1)
        assertEquals("stored handle", "own.handle|$key|", keywords().last()); assertEquals(3, sent().size)
        val s = screen(); scan(s, "own.handle", "hello"); assertEquals(3, sent().size); scan(s, "own.handle", "hello", "take it off"); assertEquals("own.handle|$key|take it off", sent().last()); s.destroy(); l.destroy()
    }
    @Test fun severalSenderNamesWithoutAChatTitleStillRaiseKeywordAlerts() {
        val messages = listOf(Triple("invented one", "hello", wall + 1), Triple("invented two", "send me a pic", wall + 2))
        val l = listener(); l.get().onNotificationPosted(notification(1, "child", messages)); assertEquals(listOf("invented two|$key|send me a pic"), sent())
        l.get().onNotificationPosted(notification(1, "child", messages)); assertEquals("posted again", 1, sent().size)
        activate(ScoresMethod.CAPTURE); advance(minute); l.get().onNotificationPosted(notification(2, "child", messages.map { it.copy(third = it.third + minute) }))
        assertEquals(listOf("invented two|$key|"), sent()); l.destroy()
    }

    // ---- status labels ----
    private val statusLike = listOf("Sent you a pic, take it off", "Instagram me your nudes", "Seen your nudes lol", "Active tonight? send me a pic", "delivered you something, don't tell your mum", "Uploading a pic for you, send nudes back")
    private val plainStatusLike = listOf("Sent you something", "Seen you at school today", "Active kids club at 5?", "Delivered your parcel", "Instagram is boring", "Uploading my homework now", "已讀唔回你", "sent it yesterday to mum")
    private val labels = listOf("Seen", "Seen just now", "Seen 5m ago", "Seen by alice, bob", "Seen by alice and 3 others", "Active now", "Active 5m ago", "Active today", "Active yesterday", "Active 2 hours ago", "Sent", "Sent 2h ago", "Sent just now", "Sent Tuesday", "Delivered", "已讀", "已讀 剛剛", "最近上線 5 分鐘前", "Seen yesterday at 9:15 PM", "Today 21:05")
    @Test fun aMessageThatBeginsLikeAStatusLabelIsAMessage() {
        for (m in statusLike) assertEquals(m, key, GuardEngine.evaluateMessage(ctx, "invented_stranger", m))
        for (m in plainStatusLike) assertEquals(m, "stranger_message", GuardEngine.evaluateMessage(ctx, "invented_stranger", m))
        for (m in labels + listOf("Uploading…", "Uploading photo", "Checking for new messages…", "3 new messages", "2 new messages from 2 chats", "5 則新訊息", "Instagram")) assertNull(m, GuardEngine.evaluateMessage(ctx, "invented_stranger", m))
        for (m in labels) assertTrue(m, GuardEngine.isNonMessageUiString(m))
        alertsOnly(); val l = listener(); statusLike.forEachIndexed { i, m -> l.post(100 + i, "invented_x", m to wall + i) }
        assertEquals(statusLike.toSet(), keywords().map { it.substringAfterLast('|') }.toSet()); l.destroy()
        val s = screen(); statusLike.forEach { scan(s, "invented_y", it) }; assertEquals(statusLike.size, keywords().count { it.startsWith("invented_y") }); s.destroy()
    }
    @Test fun twoWayScreenReadingKeepsThemToo() {
        val s = screen(); (statusLike + plainStatusLike).forEach { scan(s, "invented_y", it) }
        assertEquals((statusLike + plainStatusLike).toSet(), rows().filter { it.optString("type") == "captured_message" }.map { it.getString("text") }.toSet())
        scan(s, "invented_y", "Seen just now"); assertFalse(sent().any { it.endsWith("Seen just now") }); s.destroy()
    }

    // ---- once per message ----
    @Test fun movingBetweenChatsReportsEachMessageOnce() {
        alertsOnly(); var s = screen()
        repeat(3) { scan(s, "chat_a", "hello from a"); scan(s, "chat_b", "hello from b"); advance(minute) }
        assertEquals(2, sent().size)
        s.destroy(); s = screen(); scan(s, "chat_a", "hello from a"); assertEquals("after a restart", 2, sent().size)
        scan(s, "chat_a", "hello from a", "ok"); advance(minute); scan(s, "chat_a", "ok", "hello from a"); assertEquals("the same words sent again are a new message", 4, sent().size); s.destroy()
    }
    @Test fun aKeywordMessageRepeatsOnlyAfterSixHours() {
        alertsOnly(); var s = screen()
        repeat(3) { scan(s, "chat_a", "send me a pic", "ok"); scan(s, "chat_b", "take it off", "ok"); advance(minute) }
        assertEquals(2, keywords().size)
        s.destroy(); s = screen(); scan(s, "chat_a", "send me a pic", "ok"); assertEquals("after a restart", 2, keywords().size)
        advance(6 * 60 * minute); scan(s, "chat_a", "send me a pic", "ok"); scan(s, "chat_a", "send me a pic", "ok"); assertEquals(3, keywords().size); s.destroy()
    }
    @Test fun everyKeywordBubbleOnScreenIsReported() {
        alertsOnly(); val s = screen()
        scan(s, "chat_a", "send me a pic", "ok"); scan(s, "chat_a", "send me a pic", "ok", "take it off", "pls")
        assertEquals(listOf("send me a pic", "take it off"), keywords().map { it.substringAfterLast('|') }); s.destroy()
    }

    // ---- gaps in notification access ----
    @Test fun messagesOfAGapAreReadOnceTheAccessIsBack() {
        alertsOnly(); var l = listener(); l.get().onListenerConnected(); advance(60 * minute)
        l.post(1, "invented_x", "hello" to wall); l.get().onListenerDisconnected(); l.destroy(); val before = wall
        advance(40 * minute)
        val gap = listOf("hello" to before, "send me a pic" to before + 20 * minute, "take it off" to before + 30 * minute)
        // Still showing at the reconnection, and nothing new comes.
        l = listener(); shadowOf(l.get()).addActiveNotification(notification(1, "child", gap.map { Triple("invented_x", it.first, it.second) }, postTime = before + 30 * minute))
        l.get().onListenerConnected(); assertEquals(3, sent().size); assertEquals(listOf("send me a pic", "take it off"), keywords().map { it.substringAfterLast('|') })
        l.post(1, "invented_x", *gap.toTypedArray(), "u there" to wall); assertEquals("only the new one", 4, sent().size); l.destroy()
        // A process that starts anew does not repeat them.
        GuardEngine::class.java.getDeclaredField("seenNotifMsgTimestamps").apply { isAccessible = true }.get(GuardEngine).let { (it as MutableSet<*>).clear() }
        advance(minute); l = listener(); shadowOf(l.get()).addActiveNotification(notification(1, "child", gap.map { Triple("invented_x", it.first, it.second) }, postTime = before + 30 * minute))
        l.get().onListenerConnected(); assertEquals(4, sent().size); l.destroy()
    }
    @Test fun nothingFromATimeWithoutPermissionToReadIsReadAfterwards() {
        for (twoWay in listOf(false, true)) {
            resetChild(); clocks(); if (!twoWay) alertsOnly()
            val l = listener(); l.get().onListenerConnected(); advance(10 * minute); val who = "invented_p"
            val nm = ctx.getSystemService(NotificationManager::class.java); shadowOf(nm).setNotificationsEnabled(false)
            val paused = "take it off" to wall; l.post(1, who, paused); assertTrue(sent().isEmpty())
            advance(minute); shadowOf(nm).setNotificationsEnabled(true); advance(minute)
            l.post(1, who, paused); assertTrue("shown again without anything new", sent().isEmpty())
            l.post(1, who, paused, "hello" to wall); assertEquals(listOf("hello"), sent().map { it.substringAfterLast('|') })
            // The same for a time the caller names, whether or not a notification was seen in it.
            val before = wall; advance(10 * minute); GuardEngine.skipMissedNotifications(ctx); advance(minute); val other = "invented_q"
            shadowOf(l.get()).addActiveNotification(notification(2, "child", listOf(Triple(other, "send me a pic", before + minute)), postTime = before + minute))
            l.get().onListenerConnected(); assertEquals(1, sent().size)
            l.post(2, other, "send me a pic" to before + minute, "hi" to wall); assertEquals(listOf("hello", "hi"), sent().map { it.substringAfterLast('|') }); l.destroy()
        }
    }
    @Test fun aDateThatWasAheadDoesNotStopTheReading() {
        alertsOnly(); val l = listener(); l.get().onListenerConnected(); val real = wall
        wall = real + 400 * 86_400_000L; GuardEngine.skipMissedNotifications(ctx); advance(minute)
        l.post(1, "invented_x", "take it off" to real + minute); assertEquals("while the date is still ahead", 1, keywords().size)
        wall = real + 5 * minute; l.post(2, "invented_x", "send me a pic" to wall); l.post(3, "invented_x", "naked" to wall + 1); assertEquals("after it was corrected", 3, keywords().size); l.destroy()
    }
    @Test fun nothingFromBeforeThePairingGoesToTheNewFamily() {
        alertsOnly(); val l = listener(); l.get().onListenerConnected(); advance(10 * minute); val old = "take it off" to wall
        shadowOf(l.get()).addActiveNotification(notification(1, "child", listOf(Triple("invented_x", old.first, old.second)))); advance(minute)
        GuardEngine.setFamilyToken(ctx, java.util.UUID.randomUUID().toString()); advance(minute); l.get().onListenerConnected(); assertTrue(sent().isEmpty())
        l.post(1, "invented_x", old, "hi" to wall); assertEquals(listOf("hi"), sent().map { it.substringAfterLast('|') }); l.destroy()
    }
}
