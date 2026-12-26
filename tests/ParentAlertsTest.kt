package app.family.igguard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.view.View
import android.widget.TextView
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.UUID

/** Parent phone: alerts are readable in this phone's language, are not lost in the notification list, and a switched-off notification is named. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ParentAlertsTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val nm get() = ctx.getSystemService(NotificationManager::class.java)
    private val scope get() = GuardEngine.getChannelTopic(ctx)
    private val cjk = Regex("[\\u4e00-\\u9fff]")
    @Before fun reset() {
        ParentUiAuthFixture.autoApprove = true
        prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db"); nm.cancelAll()
        AppConsent.accept(ctx, AppConsent.acknowledgments); Lang.choose(ctx, "en")
        shadowOf(ctx).grantPermissions("android.permission.POST_NOTIFICATIONS")
        GuardEngine.cpLastCaptureStatus = ""; GuardEngine.cpLastHttpStatus = ""; GuardEngine.cpLastPollStatus = ""; GuardEngine.cpParentStreamState = ""   // another class may have left its own
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD)
        nm.createNotificationChannel(NotificationChannel("ig_guard_alerts", "x", NotificationManager.IMPORTANCE_HIGH))
    }
    @After fun done() { Lang.choose(ctx, "auto"); nm.cancelAll(); GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES }

    private fun alert(reason: String, sender: String, text: String, id: String = UUID.randomUUID().toString()) =
        JSONObject().put("type", "alert").put("event_id", id).put("reason", reason).put("sender", sender).put("text", text).put("ts_ms", System.currentTimeMillis()).put("time", "10:00")
    private fun <T> on(page: String, block: (MainActivity) -> T): T {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try { UiSupport.nav(c.get(), page); UiSupport.views(c.get(), "evidence_loading"); return block(c.get()) } finally { c.pause().stop().destroy() }
    }
    private fun shown(a: MainActivity): List<View> = UiSupport.all(UiSupport.current(a))
    private fun texts(a: MainActivity) = UiSupport.everything(UiSupport.current(a))
    private fun details(a: MainActivity, id: String): List<String> {
        val row = FamilyEvidence(ctx).use { it.find(scope, id) }!!
        MainActivity::class.java.getDeclaredMethod("showAlertDetails", JSONObject::class.java, UiSupport.theme(a).javaClass).apply { isAccessible = true }.invoke(a, row, UiSupport.theme(a))
        return UiSupport.texts(ShadowDialog.getLatestDialog().window!!.decorView)
    }
    private fun section(a: MainActivity, title: String) { shown(a).filterIsInstance<TextView>().single { it.text.toString() == title }.performClick(); UiSupport.views(a, "evidence_loading") }

    // ---- language ----
    private val marks = listOf(GuardEngine.NOTICE_OFF_MARK, GuardEngine.NOTICE_OFF_UPLOAD_MARK, GuardEngine.CAPTURE_HELD_MARK, GuardEngine.NOTICE_OFF_MARK + GuardEngine.CAPTURE_HELD_MARK)
    private val checkIns = listOf("裝置 Pixel 8 IG Guard 運作中 (通知讀取: ON ✅ | 畫面保護: 選用) • 下次隨機回報約 61 分鐘後",
        "裝置 Pixel 8 IG Guard 運作中（通知讀取：已關閉 · 畫面保護：已開啟）· 下次回報約 61 分鐘後（時間隨機）", "裝置 Pixel 8 Convoy 運作中（通知讀取：已開啟 · 畫面保護：選用）· 下次回報約 61 分鐘後（時間隨機）",
        "裝置 Pixel 8 Convoy 運作中（手動上載版本，不讀取 Instagram）· 下次回報約 61 分鐘後（時間隨機）")
    /** What the released versions and this one write: sender, text, and what must stay in every language. */
    private val written = listOf(
        Triple("Capture Control", "子女已在此手機停止擷取與傳送。之後不會再有新的提醒送到家長手機。", ""),
        Triple("Capture Control", "子女已在此手機停止分析與傳送。之後不會再有新的分數或提醒送到家長手機。", ""),
        Triple("Brute-Force Protection", "子女手機連續 5 次輸入錯誤解鎖碼/密碼，已鎖定密碼輸入 10 分鐘！", "10"),
        Triple("Clock Guard", "子女手機的系統時間被往回調整約 4321 分鐘。這可能令此手機拒收家長的已簽署指令，請當面查看。", "4321"),
        Triple("Deep-Link Guard", "有程式在子女手機開啟了家庭配對邀請。更換家庭需要家長主密碼；每小時最多通知一次。", ""),
        Triple("Re-pair Guard", "子女手機已用家長主密碼確認，改為配對另一個家庭。若這不是你操作的，請盡快查看。", ""),
        Triple("Role Guard", "子女手機已用家長主密碼確認，離開目前的家庭，回到未設定狀態。", ""),
        Triple("Account Guard", "子女手機記錄的 Instagram 帳號已變更。", "Instagram"),
        Triple("Monitoring Notice", GuardEngine.NOTICE_PAUSE_ALERT, "Convoy"),
        Triple("🚨 子女手機離線/解除安裝警告", "已超過 100 分鐘未收到子女手機嘅定時心跳回報！子女可能已熄機、斷網或解除安裝 IG Guard。", "100"),
        Triple("子女手機離線/解除安裝警告", "已超過 100 分鐘未收到子女手機的定時心跳回報！子女可能已熄機、斷網或解除安裝 Convoy。", "100"),
        Triple("Pixel 8", "子女手機已用 QR 碼完成配對。", "QR"), Triple("Pixel 8", "子女手機主動發送加密連線測試。", ""),
        Triple("@kid", "子女手機已使用 6 位臨時解鎖碼解鎖 15 分鐘", "15"),
        Triple("@kid", "子女以臨時碼開始了 15 分鐘私人時間，至 21:45。期間子女手機不讀取、分析或傳送訊息，之後也不會補回。", "15"),
        Triple("@kid", "子女以家長主密碼開始了 3 分鐘私人時間，至 21:45。期間子女手機不讀取、分析或傳送訊息，之後也不會補回。", "21:45"),
        Triple(ChildRecords.DATE_SENDER, ChildRecords.DATE_TEXT_ZH, ""), Triple(ChildRecords.DATE_SENDER, ChildRecords.DATE_TEXT_EN, ""),
        Triple(ChildRecords.TAMPER_SENDER, GuardEngine.ENDED_PAIRING_TEXT_ZH, ""), Triple(ChildRecords.TAMPER_SENDER, GuardEngine.ENDED_PAIRING_TEXT_EN, ""),
        Triple("Pixel 8", "子女手機 (Pixel 8) 已開啟 IG 私訊保護！系統將自動偵測並同步子女 IG 帳號。", "Pixel 8"),
    ) + listOf("💓 子女手機定時回報", "子女手機定時回報").flatMap { s -> checkIns.flatMap { c -> (marks + "").map { Triple(s, c + it, "61") } } } +
        listOf(Triple(ChildRecords.TAMPER_SENDER, ChildRecords.TAMPER_TEXT_ZH, ""), Triple(ChildRecords.TAMPER_SENDER, ChildRecords.TAMPER_TEXT_EN, ""),
            Triple(DeliveryHealth.NOTICE_SENDER, DeliveryHealth.NOTICE_TEXT_ZH, ""), Triple(DeliveryHealth.NOTICE_SENDER, DeliveryHealth.NOTICE_TEXT_EN, ""))

    @Test fun whatPhonesReportAboutThemselvesIsShownInTheParentsLanguage() {
        for ((sender, text, keep) in written) {
            val row = alert("tamper_attempt", sender, text)
            Lang.choose(ctx, "en")
            assertFalse(text + " -> " + AlertText.text(row), cjk.containsMatchIn(AlertText.text(row) + AlertText.sender(row))); assertTrue(AlertText.text(row).contains(keep)); assertTrue(AlertText.text(row).length > 20)
            if (text.startsWith("子女以臨時碼")) assertTrue(AlertText.text(row).contains("temporary code"))
            Lang.choose(ctx, "zh")
            assertTrue(AlertText.text(row), cjk.containsMatchIn(AlertText.text(row))); assertTrue(AlertText.text(row).contains(keep))
        }
        Lang.choose(ctx, "en")
        assertTrue(AlertText.status(checkIns[0]).contains("notification access: on")); assertTrue(AlertText.status(checkIns[1]).contains("notification access: off")); assertTrue(AlertText.status(checkIns[1]).contains("screen protection: on"))
        assertTrue(AlertText.status(checkIns[2] + GuardEngine.CAPTURE_HELD_MARK).endsWith("capture is paused"))
    }
    @Test fun whatAPersonWroteAndUnknownTextStayAsTheyCame() {
        for (reason in listOf("stranger_message", "sexual_or_grooming_content", "flagged_contact_follow_up")) {
            val row = alert(reason, "Clock Guard", written[2].second); assertEquals(written[2].second, AlertText.text(row)); assertEquals("Clock Guard", AlertText.sender(row))
        }
        val captured = alert("tamper_attempt", "Clock Guard", written[2].second).put("type", "captured_message"); assertEquals(written[2].second, AlertText.text(captured))
        val later = alert("tamper_attempt", "Some Later Guard", "日後版本的新句子 7"); assertEquals("日後版本的新句子 7", AlertText.text(later)); assertEquals("Some Later Guard", AlertText.sender(later))
    }
    /** The texts this version sends must be in the list above, so that a new or changed one cannot be forgotten. */
    @Test fun everyTextThisVersionSendsIsKnown() {
        val root = java.io.File(java.io.File(System.getProperty("igguard.protocol.vector")!!).parentFile, "../..").canonicalFile
        val source = java.io.File(root, "MainActivity.kt").readText()
        /** Every text in [code], each branch of it, also the branches inside ${"$"}{...}; any other value there becomes 5. */
        fun literals(code: String): List<String> {
            val found = mutableListOf<String>(); var i = 0
            while (i < code.length) {
                if (code[i++] != '"') continue
                var s = listOf("")
                while (i < code.length && code[i] != '"') {
                    if (code.startsWith("${"$"}{", i)) { var depth = 0; val from = ++i; do { if (code[i] == '{') depth++ else if (code[i] == '}') depth--; i++ } while (depth > 0); val inner = literals(code.substring(from, i)).ifEmpty { listOf("5") }; s = s.flatMap { start -> inner.map { start + it } } }
                    else if (code[i] == '\\') { val c = if (code[i + 1] == 'n') '\n' else code[i + 1]; s = s.map { it + c }; i += 2 } else { val c = code[i++]; s = s.map { it + c } }
                }
                i++; found += s
            }
            return found
        }
        /** The texts of a value that is declared shortly before [at], or as a constant. */
        fun named(id: String, at: Int): List<String> = (Regex("val $id = ([^\n]*)").findAll(source.substring(maxOf(0, at - 2500), at)).lastOrNull() ?: Regex("const val $id = ([^\n]*)").find(source))
            ?.let { literals(it.groupValues[1]) }.orEmpty().filter { cjk.containsMatchIn(it) }
        fun whole(text: String, at: Int): List<String> { val m = Regex("\\$([a-zA-Z]+)").find(text) ?: return listOf(text)
            return named(m.groupValues[1], at).ifEmpty { listOf("5") }.flatMap { whole(text.replaceRange(m.range, it), at) } }
        val calls = Regex("(?<!fun )(?:sendAlertFromChild|noticeToParent)\\(").findAll(source).flatMap { m ->
            var depth = 0; var end = m.range.last
            do { if (source[end] == '(') depth++ else if (source[end] == ')') depth--; end++ } while (depth > 0)
            val code = source.substring(m.range.first, end); val at = m.range.first
            (literals(code).filter { cjk.containsMatchIn(it) } + Regex("[a-zA-Z_]+").findAll(code).flatMap { named(it.value, at) }).flatMap { whole(it, at) }
        }.toSet()
        assertTrue(calls.toString(), calls.size >= 16); assertTrue(calls.toString(), calls.any { it.contains("手動上載版本") } && calls.any { it.contains("提早結束私人時間") } && calls.any { it.contains("分鐘私人時間") })
        Lang.choose(ctx, "en")
        fun shown(text: String) = AlertText.status(text).takeUnless { cjk.containsMatchIn(it) } ?: AlertText.sender(alert("tamper_attempt", text, ""))
        for (text in calls) assertFalse(text + " -> " + shown(text), cjk.containsMatchIn(shown(text)))
    }
    @Test fun anEnglishParentPhoneShowsNoChineseForReportsOfThePhones() {
        GuardEngine.recordChildHeartbeatOnParent(ctx, checkIns[2] + GuardEngine.NOTICE_OFF_MARK, System.currentTimeMillis() - 101 * 60_000L)
        val s = Robolectric.buildService(ParentAlertService::class.java).create().startCommand(0, 1); s.destroy()
        assertTrue(GuardEngine.isChildPausedByNotice(ctx))
        for ((i, w) in written.withIndex()) GuardEngine.recordParentAlert(ctx, alert("tamper_attempt", w.first, w.second, "w$i"), "w$i")
        on("overview") { a -> assertEquals(emptyList<String>(), texts(a).filter { cjk.containsMatchIn(it) }); assertTrue(texts(a).any { it.contains("Convoy is running on Pixel 8") }) }
        on("alerts") { a ->
            section(a, "Device and sending"); assertTrue(texts(a).any { it.contains("in a row on the child phone") || it.contains("Convoy is running") })
            assertEquals(emptyList<String>(), texts(a).filter { cjk.containsMatchIn(it) })
            val sheet = details(a, "w2"); assertTrue(sheet.any { it.contains("set back by about 4321 minutes") }); assertTrue(sheet.none { cjk.containsMatchIn(it) })
        }
        on("settings") { a -> shown(a).last { it.isClickable && UiSupport.texts(it).contains("Connection and diagnostics") }.performClick()
            assertTrue(UiSupport.texts(ShadowDialog.getLatestDialog().window!!.decorView).none { cjk.containsMatchIn(it) }) }
    }
    @Test fun anAlertUnderTheChildsOwnNameSaysWhyItHasNoText() {
        GuardEngine.recordParentAlert(ctx, alert("sexual_or_grooming_content", "Same Name", "", "s1").put("same_name", true), "s1")
        on("alerts") { a -> assertTrue(details(a, "s1").any { it.contains("under your child's own name") }) }
    }

    // ---- notifications ----
    private fun fire(row: JSONObject) { GuardEngine.recordParentAlert(ctx, row, row.getString("event_id")); val s = Robolectric.buildService(ParentAlertService::class.java); with(ParentAlertService) { s.get().fireNativeParentNotification(row) } }
    private fun posted() = nm.activeNotifications.filter { it.id == 100 }
    private fun sounds(n: Notification) = n.flags and Notification.FLAG_ONLY_ALERT_ONCE == 0
    private fun body(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
    @Test fun repeatsShareOneNotificationWithACountAndAKeywordIsHeardEveryTime() {
        repeat(60) { fire(alert("tamper_attempt", GuardEngine.HEARTBEAT_SENDER, checkIns[1])) }
        val same = posted().single().notification; assertTrue(body(same), body(same).contains("60 alerts")); assertFalse("the same state again is silent", sounds(same))
        repeat(3) { fire(alert("sexual_or_grooming_content", "invented_x", "invented words $it")) }
        val keyword = posted().single { body(it.notification).contains("keyword") }.notification
        assertTrue(sounds(keyword)); assertTrue(body(keyword).contains("3 alerts")); assertEquals(2, posted().size)
        fire(alert("sexual_or_grooming_content", "invented_y", "z")); fire(alert("stranger_message", "invented_x", "z")); fire(alert("tamper_attempt", "Clock Guard", written[2].second)); assertEquals("another sender or reason", 5, posted().size)
        fire(alert("stranger_message", "invented_x", "again")); assertEquals(5, posted().size)
        for (n in posted()) { val all = n.tag + n.notification.extras.toString() + n.notification.publicVersion.extras.toString(); assertFalse(all, all.contains("invented")); assertEquals(Notification.VISIBILITY_PRIVATE, n.notification.visibility) }
    }
    @Test fun aFullNotificationListMakesRoomForAKeywordAlert() {
        repeat(5) { fire(alert("sexual_or_grooming_content", "invented_k$it", "z")) }
        repeat(60) { fire(alert("stranger_message", "invented_$it", "hello")) }
        assertTrue("${posted().size}", posted().size <= 30); assertEquals("the urgent ones stay", 5, posted().count { body(it.notification).contains("keyword") })
        fire(alert("sexual_or_grooming_content", "invented_z", "z")); assertEquals(6, posted().count { body(it.notification).contains("keyword") }); assertTrue(posted().size <= 30)
    }
    @Test fun readingTheListClearsWhatItShowsAndNothingElse() {
        fire(alert("sexual_or_grooming_content", "invented_x", "z")); fire(alert("tamper_attempt", "Clock Guard", written[2].second))
        nm.notify("other:tag", 100, Notification.Builder(ctx, "ig_guard_alerts").setSmallIcon(android.R.drawable.ic_lock_idle_lock).build())
        on("overview") { }; assertEquals(3, posted().size)
        on("alerts") { a -> assertEquals(listOf("device"), posted().mapNotNull { it.notification.extras.getString("ig_list") }); section(a, "Device and sending"); assertEquals(listOf("other:tag"), posted().map { it.tag }) }
    }
    @Test fun aLockedAppClearsNothing() {
        fire(alert("sexual_or_grooming_content", "invented_x", "z")); ParentUiAuthFixture.autoApprove = false
        try { val c = Robolectric.buildActivity(MainActivity::class.java).setup(); UiSupport.nav(c.get(), "alerts"); assertEquals(1, posted().size); c.pause().stop().destroy() } finally { ParentUiAuthFixture.autoApprove = true }
    }

    // ---- switched-off notifications ----
    private fun named() = on("overview") { a -> shown(a).any { it.tag == "parent_alerts_blocked" } } to on("settings") { a -> texts(a).any { it.contains("Off: new alerts do not pop up") } }
    @Test fun theParentIsToldWhenAlertsCannotPopUp() {
        assertEquals(false to false, named())
        nm.deleteNotificationChannel("ig_guard_alerts"); assertFalse("no channel before the service ran", GuardEngine.parentAlertsBlocked(ctx))
        nm.createNotificationChannel(NotificationChannel("ig_guard_alerts", "x", NotificationManager.IMPORTANCE_NONE)); assertEquals("channel", true to true, named())
        nm.createNotificationChannel(NotificationChannel("ig_guard_alerts", "x", NotificationManager.IMPORTANCE_HIGH))
        nm.deleteNotificationChannel("ig_guard_alerts"); shadowOf(ctx).denyPermissions("android.permission.POST_NOTIFICATIONS"); assertEquals("permission", true to true, named())
    }
    @Test @Config(sdk = [28]) fun theSameOnOlderAndroidVersions() {
        shadowOf(nm).setNotificationsEnabled(false); assertEquals(true to true, named())
        shadowOf(nm).setNotificationsEnabled(true); assertEquals(false to false, named())
    }
    @Test fun theTrustedListSaysThatOnlyShownNamesAreCompared() { on("family") { a -> assertTrue(shown(a).any { it.tag == "trusted_names_note" }) } }
}
