package app.family.igguard

import android.app.Notification
import android.app.NotificationManager
import android.app.Person
import android.graphics.Rect
import android.os.Looper
import android.service.notification.StatusBarNotification
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

/** The child's private time: nothing from messages is read, stored, analysed or sent during it, and nothing from it is collected afterwards. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ScreenCaptureConnectionTest.RootShadow::class])
class PrivateTimeTest : UploadTestBase() {
    private val minute = 60_000L
    private var wall = System.currentTimeMillis()
    private var mono = 5_000_000L
    private var boot = "7"
    @Before fun more() {
        Lang.choose(ctx, "zh")
        shadowOf(ctx).grantPermissions("android.permission.POST_NOTIFICATIONS"); ctx.resources.displayMetrics.apply { widthPixels = 1000; heightPixels = 2000 }
        GuardEngine.wallClock = { wall }; GuardEngine.monotonicClock = { mono }; GuardEngine.bootMarker = { boot }
    }
    @After fun off() {
        ScreenCaptureConnectionTest.RootShadow.root = null; CloudRelay.disconnect(); CloudRelay.endpoint = BuildConfig.RELAY_BASE_URL
        GuardEngine.wallClock = { System.currentTimeMillis() }; GuardEngine.monotonicClock = { android.os.SystemClock.elapsedRealtime() }; GuardEngine.bootMarker = { "-1" }
    }
    private fun advance(ms: Long) { wall += ms; mono += ms }
    private fun alertsOnly() { prefs.edit().remove("capture_local_ack_id").commit(); assertFalse(GuardEngine.fullCaptureEnabled(ctx)) }

    private fun post(id: Int, vararg messages: Pair<String, Long>, postedAt: Long = wall) {
        val style = Notification.MessagingStyle(Person.Builder().setName("child").build()).setConversationTitle("stranger")
        for ((text, at) in messages) style.addMessage(text, at, Person.Builder().setName("stranger").build())
        deliver(id, Notification.Builder(ctx, "test").setSmallIcon(android.R.drawable.ic_lock_idle_lock).setStyle(style).build(), postedAt)
    }
    private fun deliver(id: Int, n: Notification, postedAt: Long) {
        val c = Robolectric.buildService(IgNotificationListener::class.java).create()
        try { c.get().onNotificationPosted(StatusBarNotification("com.instagram.android", "com.instagram.android", id, null, 0, 0, 0, n, android.os.UserHandle.getUserHandleForUid(0), postedAt)) } finally { c.destroy() }
    }
    private fun node(text: String, rect: Rect, editable: Boolean = false, hint: String = "") = AccessibilityNodeInfo.obtain().apply {
        this.text = text; setBoundsInScreen(rect); isVisibleToUser = true; isEditable = editable; hintText = hint }
    /** One look at a conversation with [messages], newest last. [more]: the list can still scroll down. */
    private fun screen(vararg messages: String, more: Boolean = false, peer: String = "outsider") {
        val root = node("", Rect(0, 0, 1000, 2000)).apply { packageName = "com.instagram.android" }
        val list = node("", Rect(0, 170, 1000, 1690)).apply { isScrollable = true
            addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD); if (more) addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD) }
        messages.forEachIndexed { i, m -> val top = 1600 - (messages.size - i) * 90; shadowOf(list).addChild(node(m, Rect(30, top, 420, top + 60))) }
        listOf(node(peer, Rect(80, 80, 400, 160)).apply { viewIdResourceName = "com.instagram.android:id/action_bar_title" },
            list, node("", Rect(30, 1700, 970, 1780), true, "Message...")).forEach { shadowOf(root).addChild(it) }
        ScreenCaptureConnectionTest.RootShadow.root = root
        val c = Robolectric.buildService(IgAccessibilityService::class.java).create()
        try {
            c.get().onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply { packageName = "com.instagram.android" })
            shadowOf(Looper.getMainLooper()).idleFor(1500, TimeUnit.MILLISECONDS)
        } finally { c.destroy() }
    }
    private fun messages() = outbox().filter { it.optString("type") == "captured_message" || it.optString("reason") in RiskLocal.messageReasons }.map { it.optString("text") }

    // ---------------- nothing is read during it ----------------
    @Test fun nothingIsTakenFromNotificationsOrTheScreenAndCheckInsContinue() {
        for (full in listOf(true, false)) {
            resetChild(); more(); if (!full) alertsOnly()
            GuardEngine.setPrivateTime(ctx, 15 * minute, byCode = true)
            prefs.edit().putLong("next_heartbeat_at_ms", 1L).commit()
            post(1, "private words" to wall); screen("private screen"); screen("private screen", "more private")
            GuardEngine.sendAlertFromChild(ctx, "stranger_message", "stranger", "private words", bypassDedupe = true)
            assertEquals("full=$full", emptyList<String>(), messages()); assertEquals(0, count("capture_windows")); assertEquals(0, count("capture_seen"))
            assertEquals("the status check-in goes on", 1, heartbeats().size)
        }
    }
    @Test fun nothingIsStoredOrAnalysedInScoresOnlyMode() {
        activate(ScoresMethod.CAPTURE); GuardEngine.setPrivateTime(ctx, 15 * minute)
        post(1, "private words" to wall); screen("private screen"); assertEquals(0, count("risk_store"))
        assertEquals(RiskBatch.Outcome.INACTIVE, RiskBatch.run(ctx, { error("no analysis in private time") }) { false }.outcome)
        assertTrue("the next run waits", RiskScoringSchedule.fallbackLatency(ctx) >= 14 * minute)
        advance(16 * minute); assertNotEquals(RiskBatch.Outcome.INACTIVE, RiskBatch.run(ctx, { error("unused") }) { false }.outcome)
    }

    // ---------------- nothing from it is collected later ----------------
    @Test fun laterNotificationsLeaveOutWhatWasWrittenInIt() {
        for (full in listOf(true, false)) {
            resetChild(); more(); if (!full) alertsOnly()
            prefs.edit().putLong("notif_read_from_ms", wall - 60 * minute).putLong("notif_connected_at_ms", wall - 11 * minute).commit() // notification access was on before
            val before = wall - 10 * minute; GuardEngine.setPrivateTime(ctx, 15 * minute); val during = wall + 5 * minute; advance(20 * minute)
            post(1, "from before" to before, "written in private" to during, "written after" to wall)
            assertEquals("full=$full", listOf("from before", "written after"), messages())
            // Without a time of its own: by when its notification was made.
            val plain = Notification.Builder(ctx, "test").setSmallIcon(android.R.drawable.ic_lock_idle_lock).setContentTitle("stranger").setContentText("untimed in private").setWhen(during).build()
            deliver(2, plain, wall); assertEquals(2, messages().size)
            deliver(3, plain.clone().apply { `when` = wall; extras.putCharSequence(Notification.EXTRA_TEXT, "untimed after") }, wall); assertEquals("untimed after", messages().last())
        }
    }
    @Test fun aClockSetBackAfterwardsDoesNotOpenItAgain() {
        GuardEngine.setPrivateTime(ctx, 15 * minute); val during = wall + 5 * minute; advance(20 * minute)
        wall -= 3 * 60 * minute // the clock was three hours ahead and is right now: the times move with it
        assertTrue(PrivateTime.covers(ctx, during - 3 * 60 * minute)); assertFalse(PrivateTime.covers(ctx, wall))
        boot = "8"; mono = 30_000L; assertFalse(PrivateTime.covers(ctx, wall + minute))
    }
    @Test fun aRestartEndsItAndItCoversOnlyTheTimeUntilThen() {
        GuardEngine.setPrivateTime(ctx, 15 * minute); val during = wall + 2 * minute; wall += 6 * minute; boot = "8"; mono = 60_000L
        assertFalse(GuardEngine.isTemporarilyUnlocked(ctx)); assertTrue(PrivateTime.covers(ctx, during)); assertFalse(PrivateTime.covers(ctx, wall + minute))
    }
    private fun restart() { boot = "8"; mono = 30_000L; wall += minute }
    @Test fun aClockSetBackDuringItKeepsTheWholeTimeAfterARestart() {
        val back = 3 * 60 * minute; val start = wall
        GuardEngine.setPrivateTime(ctx, 15 * minute); advance(5 * minute); wall -= back; advance(5 * minute); GuardEngine.setPrivateTime(ctx, 0L); advance(minute); restart()
        for (m in listOf(0, 2, 9)) assertTrue("minute $m", PrivateTime.covers(ctx, start - back + m * minute)); assertFalse(PrivateTime.covers(ctx, wall + 2 * minute))
    }
    @Test fun aClockSetBackJustBeforeARestartStillLeavesAFullLengthOut() {
        GuardEngine.setPrivateTime(ctx, 15 * minute); advance(5 * minute); wall -= 3 * 60 * minute; restart()
        for (m in listOf(1, 3, 5)) assertTrue("$m minutes before the restart", PrivateTime.covers(ctx, wall - 30_000L - m * minute))
    }
    @Test fun aClockCorrectedAfterItIsRememberedAcrossARestart() {
        val back = 3 * 60 * minute; val during = wall + 5 * minute
        GuardEngine.setPrivateTime(ctx, 15 * minute); advance(20 * minute); assertFalse(GuardEngine.isTemporarilyUnlocked(ctx))
        wall -= back; GuardEngine.checkAndSendChildHeartbeatIfDue(ctx); advance(minute); restart()
        assertTrue(PrivateTime.covers(ctx, during - back)); assertFalse(PrivateTime.covers(ctx, during))
    }
    @Test fun everyPrivateTimeCountsHoweverManyThereWere() {
        val first = wall; repeat(65) { GuardEngine.grantTemporaryUnlock(ctx, 3 * minute); advance(10 * minute); GuardEngine.isTemporarilyUnlocked(ctx) }
        assertEquals(65, PrivateTime.ranges(ctx).size); assertTrue(PrivateTime.covers(ctx, first + minute))
    }
    /** Only the last one's end sends what waited; an earlier one leaves no timer behind. */
    @Test fun aNewOneReplacesTheTimerOfTheEarlierOne() {
        fun timer() = GuardEngine::class.java.getDeclaredField("privateTimeWake").apply { isAccessible = true }.get(GuardEngine) as java.util.concurrent.ScheduledFuture<*>
        GuardEngine.setPrivateTime(ctx, 15 * minute); val first = timer(); GuardEngine.setPrivateTime(ctx, 3 * minute)
        assertTrue(first.isCancelled); assertFalse(timer().isCancelled); assertTrue(timer().getDelay(TimeUnit.MILLISECONDS) in 170_000L..180_500L)
    }
    /** [GuardEngine.grantTemporaryUnlock] queues no notice, so no delivery thread can notice the end first. */
    @Test fun oneThatStartsWhileTheEndOfAnotherIsNoticedGoesOn() {
        GuardEngine.grantTemporaryUnlock(ctx, minute); advance(2 * minute); var once = true; val me = Thread.currentThread()
        GuardEngine.monotonicClock = { if (once && Thread.currentThread() === me) { once = false; GuardEngine.grantTemporaryUnlock(ctx, 15 * minute) }; mono }
        assertTrue(GuardEngine.isTemporarilyUnlocked(ctx)); assertTrue(GuardEngine.getUnlockRemainingSeconds(ctx) > 14 * 60)
    }
    /** A photo without words, shown with the text of an earlier message. */
    @Test fun anEntryWithoutWordsDoesNotBorrowOtherText() {
        for (full in listOf(true, false)) {
            resetChild(); more(); if (!full) alertsOnly()
            GuardEngine.setPrivateTime(ctx, 15 * minute); advance(20 * minute)
            deliver(1, Notification.Builder(ctx, "test").setSmallIcon(android.R.drawable.ic_lock_idle_lock).setStyle(Notification.MessagingStyle(Person.Builder().setName("child").build())
                .setConversationTitle("stranger").addMessage("", wall, Person.Builder().setName("stranger").build())).build().apply { extras.putCharSequence(Notification.EXTRA_TEXT, "private words") }, wall)
            assertEquals("full=$full", emptyList<String>(), messages())
            post(2, "with words" to wall); assertEquals("full=$full", listOf("with words"), messages())
        }
    }
    /** Made before it and changed since, without a time of its own. */
    @Test fun textThatMayBeFromItIsLeftOut() {
        val leaked = listOf(true, false).filter { full ->
            resetChild(); more(); if (!full) alertsOnly()
            val before = wall - 5 * minute; GuardEngine.setPrivateTime(ctx, 15 * minute); advance(20 * minute)
            deliver(1, Notification.Builder(ctx, "test").setSmallIcon(android.R.drawable.ic_lock_idle_lock).setContentTitle("stranger").setContentText("private or not").setWhen(before).build(), wall)
            messages().isNotEmpty()
        }
        assertEquals("full capture, alerts only", emptyList<Boolean>(), leaked)
    }
    @Test fun aLongScreenIsRememberedByItsNewestMessages() {
        GuardEngine.setPrivateTime(ctx, 15 * minute); advance(20 * minute); val key = ConversationCapture.key("", "outsider", "unknown")
        fun look(range: IntRange) = GuardEngine.captureMessages(ctx, range.map { CapturedText("outsider", "message $it", "incoming", "outsider", "", "visible_dm") }, key, atEnd = true).size
        fun last() = FamilyEvidence(ctx).use { it.captureWindowState(scope, key).tokens }.last()
        assertEquals("a starting point", 0, look(1..3)); assertEquals(125, look(1..128)); val newest = last()
        assertEquals("nothing twice", 1, look(120..129)); assertNotEquals(newest, last()); assertEquals(0, look(119..128)); assertEquals(newest, last())
    }
    @Test fun endingItByHandLetsLaterMessagesThrough() {
        GuardEngine.setPrivateTime(ctx, 15 * minute); val during = wall + 2 * minute; advance(5 * minute); GuardEngine.setPrivateTime(ctx, 0L)
        advance(2 * minute); post(1, "written in private" to during, "written after" to wall); assertEquals(listOf("written after"), messages())
    }
    /** Messages on screen carry no time: after a private time the newest screen is only a starting point. */
    @Test fun theScreenAfterwardsIsOnlyAStartingPoint() {
        for (full in listOf(true, false)) {
            resetChild(); more(); if (!full) alertsOnly()
            screen("a1", "a2", "a3"); val before = messages(); assertTrue(before.isNotEmpty())
            GuardEngine.setPrivateTime(ctx, 15 * minute); advance(16 * minute)
            screen("private one", "private two", "private three", more = true); assertEquals("scrolled up: not even a starting point, full=$full", before, messages())
            screen("private two", "private three", "p4", "p5"); assertEquals(before, messages())
            screen("private three", "p4", "p5", "new one"); assertEquals("what stands below it is new", before + "new one", messages())
            screen("private one", "private two", "private three", "p4", more = true); assertEquals("scrolling back takes nothing", before + "new one", messages())
            screen("p5", "new one", "new two"); assertEquals("and a screen that does not join up well enough neither", before + "new one", messages())
            screen("p4", "p5", "new one", "new two", "new three"); assertEquals("new three", messages().last())
            assertTrue(messages().none { it.startsWith("p") })
        }
    }
    @Test fun anImportLeavesOutWhatWasWrittenInItAndWaitsForItsEnd() {
        activate(ScoresMethod.UPLOAD)
        GuardEngine.setPrivateTime(ctx, 15 * minute); val during = wall + 5 * minute
        assertFalse("no import meanwhile", InstagramImport.allowed(ctx)); advance(20 * minute); assertTrue(InstagramImport.allowed(ctx))
        val file = JSONObject().put("participants", org.json.JSONArray().put(JSONObject().put("name", "me")).put(JSONObject().put("name", "friend"))).put("title", "friend").put("thread_path", "inbox/friend_12345")
            .put("messages", org.json.JSONArray().put(message("friend", "written after", wall)).put(message("friend", "written in private", during)).put(message("me", "from before", wall - 60 * minute)))
        val done = InstagramImport.run(ctx, ByteArrayInputStream(file.toString().toByteArray()), now = wall)
        assertEquals(ImportResult.OK, done.result); assertEquals(2, count("risk_store"))
        file.put("messages", org.json.JSONArray().put(message("friend", "written in private", during)).put(message("me", "also in private", during + minute)))
        assertEquals("a chat of private time only is not even counted", 0, InstagramImport.run(ctx, ByteArrayInputStream(file.toString().toByteArray()), now = wall).conversations); assertEquals(2, count("risk_store"))
    }
    /** On the page a second private time can start while one runs: the page then shows the end of the second, and so do all readers.
     *  Starts the 15 minutes with a code and, a minute apart, the 3 with the password, in both orders; [later] runs at minute 18 with what was written after them. */
    private fun twoOnThePage(later: (String, List<Int>, (Int) -> Long) -> Unit) {
        for (codeFirst in listOf(true, false)) {
            resetChild(); more(); val order = "15 minutes first=$codeFirst"; val start = wall
            prefs.edit().putLong("notif_read_from_ms", wall - 60 * minute).putLong("notif_connected_at_ms", wall - 11 * minute).putString("parent_password_verifier", FamilySecurity.passwordVerifier(QrPairing.PASSWORD)).commit()
            onThePage(codeFirst); advance(minute); onThePage(!codeFirst)
            assertEquals(order, if (codeFirst) 3 * 60 else 15 * 60, GuardEngine.getUnlockRemainingSeconds(ctx).toInt())
            advance(17 * minute); assertFalse(GuardEngine.isTemporarilyUnlocked(ctx)); later(order, if (codeFirst) listOf(8, 18) else listOf(18)) { start + it * minute }
        }
    }
    @Test fun aSecondOneDecidesWhenItEndsForNotifications() = twoOnThePage { order, after, at ->
        post(1, *listOf(2, 8, 18).map { "minute $it" to at(it) }.toTypedArray()); assertEquals(order, after.map { "minute $it" }, messages())
    }
    @Test fun aSecondOneDecidesWhenItEndsForAnImport() = twoOnThePage { order, after, at ->
        activate(ScoresMethod.UPLOAD)
        val file = JSONObject().put("participants", org.json.JSONArray().put(JSONObject().put("name", "me")).put(JSONObject().put("name", "friend"))).put("title", "friend").put("thread_path", "inbox/friend_12345")
            .put("messages", org.json.JSONArray().put(message("friend", "minute 18", at(18))).put(message("me", "minute 8", at(8))).put(message("friend", "minute 2", at(2))))
        assertEquals(ImportResult.OK, InstagramImport.run(ctx, ByteArrayInputStream(file.toString().toByteArray()), now = wall).result); assertEquals(order, after.size, count("risk_store"))
    }
    private fun onThePage(byCode: Boolean) {
        if (byCode) prefs.edit().putString("synced_15m_code", "234567").putLong("synced_15m_exp", wall + 15 * minute).putLong("synced_15m_rt", mono + 15 * minute).putLong("synced_15m_start_rt", mono).putString("synced_15m_boot", boot).commit()
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get(); val before = PrivateTime.count(ctx)
        try {
            MainActivity::class.java.getDeclaredMethod("navigateTo", String::class.java).apply { isAccessible = true }.invoke(a, "unlock"); shadowOf(Looper.getMainLooper()).idle()
            val views = UiSupport.all(a.window.decorView); views.filterIsInstance<EditText>().first().setText(if (byCode) "234567" else QrPairing.PASSWORD)
            views.filterIsInstance<Button>().first { it.text.toString() == "驗證並開始私人時間" }.performClick()
            waitFor { PrivateTime.count(ctx) > before && !GuardEngine.passwordCheckRunning.get() }
        } finally { c.pause().stop().destroy() }
    }
    private fun message(from: String, text: String, at: Long) = JSONObject().put("sender_name", from).put("timestamp_ms", at).put("content", text)

    // ---------------- what waits, and what is told ----------------
    @Test @Config(sdk = [28]) fun recordsMadeBeforeItWaitUntilItsEnd() {
        prefs.edit().clear().commit(); GuardEngine.setRole(ctx, "unconfigured"); val r = QrPairing.pairChild(ctx)
        val relay = FakeRelay(); relay.server.start(); CloudRelay.endpoint = relay.url
        try {
            val room = synchronized(relay) { relay.room(FamilyRelay.room(prefs.getString("parent_command_public_key", "")!!, scope)).apply { registered = true; childKey = r.childKey.trimEnd('=') } }
            waitFor { CloudRelay.retryNow(ctx); synchronized(relay) { room.sockets.containsKey("child") } }
            // What was queued before waits, and however much it is, it does not stand in the way of the check-in.
            GuardEngine.setPrivateTime(ctx, 15 * minute)
            fun wire(record: JSONObject) = GuardEngine.encryptPayload(token, record.toString())
            val before = wire(JSONObject().put("type", "alert").put("event_id", "before-1").put("reason", "stranger_message").put("text", "from before"))
            FamilyEvidence(ctx).use { db ->
                db.enqueue(scope, "before-1:0", before); repeat(40) { db.enqueue(scope, "before-more-$it:0", wire(JSONObject().put("type", "captured_message"))) }
            }
            GuardEngine.sendAlertFromChild(ctx, "heartbeat_ok", "x", "running", bypassDedupe = true, eventId = "beat-1")
            fun sent() = synchronized(relay) { room.published.map { it.second.substringBeforeLast(':') } }
            waitFor { GuardEngine.retryPendingAlerts(ctx, force = true); "beat-1" in sent() }
            assertFalse("handed to the connection just before it began", CloudRelay.publishBlocking(ctx, token, "before-1:0", before, "urgent").accepted)
            Thread.sleep(500); assertFalse(sent().toString(), sent().any { it.startsWith("before-") })
            advance(16 * minute); waitFor { GuardEngine.retryPendingAlerts(ctx, force = true); "before-1" in sent() }
        } finally { CloudRelay.disconnect(); relay.server.shutdown() }
    }
    /** It begins while a message waits for the connection: the message stays without counting as failed, and what may go goes at once. */
    @Test @Config(sdk = [28]) fun aMessageHeldBackAtTheLastMomentDelaysNothingElse() {
        prefs.edit().clear().commit(); GuardEngine.setRole(ctx, "unconfigured"); QrPairing.pairChild(ctx); CloudRelay.disconnect()
        val published = java.util.concurrent.CopyOnWriteArrayList<String>(); val sockets = java.util.concurrent.CopyOnWriteArrayList<okhttp3.WebSocket>()
        val server = okhttp3.mockwebserver.MockWebServer()
        server.enqueue(okhttp3.mockwebserver.MockResponse().withWebSocketUpgrade(object : okhttp3.WebSocketListener() {
            override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) { sockets += webSocket }
            override fun onClosing(webSocket: okhttp3.WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
            override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                val p = JSONObject(text); if (p.optString("type") != "publish") return
                published += p.getString("id").substringBeforeLast(':')
                webSocket.send(JSONObject().put("type", "accepted").put("id", p.getString("id")).put("mode", "buffered").toString())
            }
        }))
        server.start(); CloudRelay.endpoint = server.url("/").toString()
        try {
            FamilyEvidence(ctx).use { it.discardPending(scope)
                it.enqueue(scope, "words-1:0", GuardEngine.encryptPayload(token, JSONObject().put("type", "alert").put("event_id", "words-1").put("reason", "stranger_message").put("text", "from before").toString()), kind = "urgent") }
            GuardEngine.sendAlertFromChild(ctx, "tamper_attempt", "x", "a notice", bypassDedupe = true, eventId = "notice-1")
            waitFor { sockets.isNotEmpty() }; Thread.sleep(500)
            GuardEngine.setPrivateTime(ctx, 15 * minute); sockets.single().send("{\"type\":\"ready\",\"protocol\":1}")
            val start = System.currentTimeMillis(); waitFor { "notice-1" in published }
            assertTrue("without a wait", System.currentTimeMillis() - start < 15_000L); assertFalse("words-1" in published)
            assertEquals("its next try is not put off", listOf("words-1:0"), FamilyEvidence(ctx).use { db -> db.due(scope, System.currentTimeMillis()).map { it.id }.filter { it.startsWith("words") } })
        } finally { CloudRelay.disconnect(); server.shutdown() }
    }
    /** Longer than the 30 seconds the app waits after a first connection that failed. */
    private fun waitFor(done: () -> Boolean) { val end = System.currentTimeMillis() + 90_000; while (System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idle(); if (done()) return; Thread.sleep(50) }; fail("timed out") }

    private fun page(section: String): List<String> {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get()
        try {
            MainActivity::class.java.getDeclaredMethod("navigateTo", String::class.java).apply { isAccessible = true }.invoke(a, section); shadowOf(Looper.getMainLooper()).idle()
            return UiSupport.all(a.window.decorView).filterIsInstance<TextView>().map { it.text.toString() }
        } finally { c.pause().stop().destroy() }
    }
    private fun notice() = shadowOf(ctx.getSystemService(NotificationManager::class.java)).getNotification(7001).extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    @Test fun theChildSeesUntilWhenOnEveryPlace() {
        GuardEngine.setPrivateTime(ctx, 15 * minute, byCode = true); val until = GuardEngine.clockTime(wall + 15 * minute)
        assertTrue(notice(), notice().contains(until)); assertTrue(page("overview").any { it == "私人時間至 $until" }); assertTrue(page("unlock").any { it.startsWith("私人時間至 $until") })
        advance(16 * minute); assertFalse(GuardEngine.isTemporarilyUnlocked(ctx)); assertFalse("the notice goes back by itself", notice().contains("私人時間"))
        assertTrue(page("overview").none { it.startsWith("私人時間至") })
    }
    @Test @Config(sdk = [28]) fun theParentIsToldWhenItStartsAndEndsWithoutContent() {
        fun last() = outbox().last { it.optString("reason") == "unlock_used" }
        GuardEngine.setPrivateTime(ctx, 3 * minute); val started = last(); advance(minute); GuardEngine.setPrivateTime(ctx, 0L); val ended = last()
        assertEquals(started.getLong("private_until_ms"), wall + 2 * minute); assertEquals(wall, ended.getLong("private_until_ms"))
        for (code in listOf(true, false)) { GuardEngine.setPrivateTime(ctx, 15 * minute, byCode = code); assertTrue(last().getString("text").contains(if (code) "臨時碼" else "家長主密碼")) }
        val long = JSONObject(last().toString()).put("ts_ms", wall)
        // The parent phone.
        prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db"); GuardEngine.forgetParentIdentityCache(); GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD)
        fun take(record: JSONObject) = assertEquals(RelayConsumption.CONSUMED, GuardEngine.processIncomingRelayLine(ctx, JSONObject().put("event", "message").put("id", UUID.randomUUID().toString())
            .put("message", GuardEngine.encryptPayload(token, PairedChild.signed(ctx, record).toString())).toString(), "parent", null))
        take(long); assertEquals(long.getLong("private_until_ms"), GuardEngine.childPrivateUntil(ctx)); val shown = GuardEngine.clockTime(long.getLong("private_until_ms"))
        assertTrue(page("overview").any { it.contains("私人時間，至 $shown") })
        val claimed = JSONObject(long.toString()).put("event_id", UUID.randomUUID().toString()).put("private_until_ms", wall + 9_000_000L)
        take(claimed); assertTrue("never longer than a private time can be", GuardEngine.childPrivateUntil(ctx) <= wall + 15 * minute)
        advance(16 * minute); assertEquals(0L, GuardEngine.childPrivateUntil(ctx)); assertTrue(page("overview").none { it.contains("私人時間，至") })
    }
    /** The code starts it once; the relay delivering the same command again does not bring the code back. */
    @Test @Config(sdk = [28]) fun aUsedCodeCannotStartItAgain() {
        prefs.edit().clear().commit(); GuardEngine.setRole(ctx, "unconfigured"); val identity = FamilySecurity.newSigningIdentity(); QrPairing.pairChild(ctx, identity)
        val command = FamilySecurity.signCommand(JSONObject().put("type", "unlock_code").put("scope", scope).put("code", "234567").put("exp", wall + 15 * minute)
            .put("command_id", UUID.randomUUID().toString()).put("ts_ms", System.currentTimeMillis()), identity.privateKey)
        fun deliver() = GuardEngine.processIncomingRelayLine(ctx, JSONObject().put("event", "message").put("id", UUID.randomUUID().toString()).put("message", GuardEngine.encryptPayload(token, command.toString())).toString(), "child", null)
        deliver(); assertTrue(GuardEngine.redeem15MinUnlockCode(ctx, "234567")); GuardEngine.setPrivateTime(ctx, 15 * minute, byCode = true)
        val left = GuardEngine.getUnlockRemainingSeconds(ctx); advance(5 * minute); assertEquals(RelayConsumption.CONSUMED, deliver())
        assertFalse(GuardEngine.redeem15MinUnlockCode(ctx, "234567")); assertTrue(GuardEngine.getUnlockRemainingSeconds(ctx) < left)
    }
}
