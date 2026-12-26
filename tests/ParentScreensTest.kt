package app.family.igguard

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.TimeUnit
import kotlin.math.pow

/** Parent pages: the lock page in landscape, Back, the last command's result, the alert sheet, the tabs and the switch. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ParentScreensTest {
    private val ctx get() = ShotSupport.ctx
    @Before fun reset() {
        ParentUiAuthFixture.autoApprove = true; RuntimeEnvironment.setFontScale(1f); ShotSupport.parentReset()
        shadowOf(ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).setIsDeviceSecure(true)
    }
    @After fun restore() { ParentUiAuthFixture.autoApprove = true; RuntimeEnvironment.setFontScale(1f); Lang.choose(ctx, "auto"); CloudRelay.disconnect(); CloudRelay.endpoint = BuildConfig.RELAY_BASE_URL }

    private fun field(a: MainActivity, name: String): Any? = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(a)
    private fun call(a: MainActivity, name: String, vararg args: Any?): Any? = MainActivity::class.java.declaredMethods.first { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(a, *args)
    private fun idle(ms: Long = 300) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
    private fun <T> app(block: (MainActivity) -> T): T { val c = Robolectric.buildActivity(MainActivity::class.java).setup(); try { idle(); return block(c.get()) } finally { c.pause().stop().destroy() } }
    private fun lay(view: View, w: Int, h: Int) { view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)); view.layout(0, 0, w, h) }

    // ---------------- lock page and storage-failure page ----------------
    @Test fun theUnlockButtonCanBeReachedInLandscapeWithLargeText() {
        ParentUiAuthFixture.autoApprove = false
        for (language in listOf("zh", "en")) for (scale in listOf(1f, 1.5f, 2f)) for ((w, h) in listOf(640 to 336, 800 to 336, 360 to 640)) {
            Lang.choose(ctx, language); RuntimeEnvironment.setFontScale(scale)
            for (page in listOf("lock", "storage")) app { a ->
                if (page == "storage") call(a, "showStorageFailure")
                val content = a.findViewById<ViewGroup>(android.R.id.content); lay(content, w, h)
                val scroll = UiSupport.all(content).first { it is ScrollView } as ScrollView
                val button = if (page == "lock") content.findViewWithTag<Button>("parent_authenticate") else UiSupport.all(content).filterIsInstance<Button>().first()
                val what = "$page $language $scale ${w}x$h"
                assertTrue("$what: whole button, ${button.height}", button.height >= button.layout.height + button.paddingTop + button.paddingBottom && button.height >= 48)
                val at = android.graphics.Rect(0, 0, button.width, button.height); scroll.offsetDescendantRectToMyCoords(button, at)
                scroll.scrollTo(0, at.bottom); val top = at.top - scroll.scrollY
                assertTrue("$what: can be scrolled into view, top $top", top >= 0 && at.bottom - scroll.scrollY <= scroll.height)
                if (page == "lock") { assertNotNull(content.findViewWithTag<View>("parent_privacy_lock")); if (scale == 1.5f && w == 640) ShotSupport.save(content, "ui-lock-landscape-$language", w, h) }
            }
        }
    }

    // ---------------- Back ----------------
    @Test fun backOnTheOverviewLeavesTheAppAndTheRolePageStaysInSettings() {
        for (role in listOf("parent", "child")) {
            GuardEngine.setRole(ctx, role)
            app { a ->
                UiSupport.nav(a, "overview"); idle(); call(a, "goBack")
                assertTrue(role, a.isFinishing); assertEquals("overview", field(a, "section"))
                assertTrue(shadowOf(ctx).nextStartedActivity.categories.contains(Intent.CATEGORY_HOME))
            }
        }
        GuardEngine.setRole(ctx, "parent")
        app { a ->
            UiSupport.nav(a, "settings"); idle()
            UiSupport.all(UiSupport.current(a)).first { it.isClickable && it.contentDescription?.startsWith("切換手機身份") == true }.performClick(); idle()
            assertEquals("role", field(a, "section"))
            call(a, "goBack"); idle(); assertEquals("back to where the phone already is", "overview", field(a, "section")); assertFalse(a.isFinishing)
        }
    }

    // ---------------- result of the last command ----------------
    private fun note(a: MainActivity) = UiSupport.all(UiSupport.current(a)).firstOrNull { it.tag == "parent_command_note" }?.let { UiSupport.texts(it).joinToString("\n") }
    private fun kept(): JSONObject? = GuardEngine.parentCommandNote(ctx)

    @Test @Config(sdk = [28]) fun aCommandThatFailedAfterTheParentLeftIsShownUntilItIsRead() {
        GuardEngine.setPin(ctx, "Kf7#mQ2vTz9wLp4x"); CloudRelay.disconnect(); CloudRelay.endpoint = "http://localhost:1/"
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get()
        try {
            UiSupport.nav(a, "overview"); idle(); assertNull(note(a))
            call(a, "sendParentCommand", true)
            a.let { MainActivity::class.java.getDeclaredMethod("onActivityResult", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Intent::class.java).apply { isAccessible = true }.invoke(it, 9031, Activity.RESULT_OK, null) }
            assertEquals("waiting", kept()!!.getString("result"))
            ParentUiAuthFixture.autoApprove = false; c.pause()
            for (i in 0..400) { idle(50); if (kept()!!.getString("result") != "waiting") break; Thread.sleep(50) }
            assertEquals("queued", kept()!!.getString("result")); assertEquals("no code, key or name", setOf("reset", "at", "result", "scope", "event"), kept()!!.keys().asSequence().toSet())
            c.resume(); idle()
            assertTrue("nothing before the unlock", UiSupport.all(a.window.decorView).any { it.tag == "parent_privacy_lock" } && UiSupport.texts(a.window.decorView).none { it.contains("尚未確認") })
            assertTrue(ShadowDialog.getShownDialogs().none { it.isShowing })
        } finally { c.pause().stop().destroy() }
        ParentUiAuthFixture.autoApprove = true
        app { x ->
            for (page in listOf("overview", "settings")) { UiSupport.nav(x, page); idle(); assertTrue(page, note(x)!!.let { it.contains("遠端重設子女手機") && it.contains("指令仍在佇列中，之後仍可能送出") && !it.contains("保留目前配對") }) }
            UiSupport.all(UiSupport.current(x)).single { it.tag == "parent_command_note_ok" }.performClick(); idle()
            assertNull(note(x)); assertNull(kept()); UiSupport.nav(x, "overview"); idle(); assertNull(note(x))
        }
    }
    @Test fun aLateAnswerReachesOnlyTheNoteOfThatCommand() {
        val at = GuardEngine.noteParentCommand(ctx, false, "waiting"); GuardEngine.clearParentCommandNote(ctx)   // the family was replaced, or the note was read
        GuardEngine.finishParentCommand(ctx, at, false); assertNull(kept())
        // The relay takes the queued command later: the note then says so.
        val scope = GuardEngine.getChannelTopic(ctx)
        LocalVault.preferences(ctx).edit().putString("parent_command_note", org.json.JSONObject().put("reset", false).put("at", at).put("result", "queued").put("scope", scope).put("event", "control:x").toString()).commit()
        fun frame(id: String) = PendingEvidence(id, "{}", waitForReceipt = false)
        GuardEngine.recordRelayAcceptance(ctx, scope, frame("control:other:0")); assertEquals("queued", kept()!!.getString("result"))
        GuardEngine.recordRelayAcceptance(ctx, scope, frame("control:x:0")); assertEquals("sent", kept()!!.getString("result"))
        GuardEngine.finishParentCommand(ctx, at, false); assertEquals("a late timeout does not undo it", "sent", kept()!!.getString("result"))
    }
    @Test fun theNoteSaysWhatIsKnownAndNoMore() {
        for ((result, zh, en) in listOf(Triple("sent", "指令已發送", "The command was sent."), Triple("waiting", "尚未收到中繼站的結果。", "No answer from the relay yet."), Triple("queued", "指令仍在佇列中，之後仍可能送出。", "Not confirmed yet. The command stays queued and may still be sent."), Triple("failed", "未能發送，保留目前配對。", "Could not send."))) for (reset in listOf(true, false)) {
            GuardEngine.noteParentCommand(ctx, reset, result)
            for (language in listOf("zh", "en")) { Lang.choose(ctx, language); app { a ->
                UiSupport.nav(a, "overview"); idle(); val text = note(a)!!
                assertTrue(text, text.contains(if (language == "zh") zh else en)); assertEquals(text, reset, text.contains(L("遠端重設", "Remote reset")))
                assertEquals("only a reset can take days", reset && result == "sent", text.contains(L("10 天", "10 days")))
            } }
        }
        GuardEngine.clearParentCommandNote(ctx); GuardEngine.setRole(ctx, "child"); GuardEngine.noteParentCommand(ctx, true, "sent"); assertNull("only a parent phone keeps one", kept())
    }

    @Test fun englishPagesShowTheChildReportInEnglish() {
        fun report(text: String) = LocalVault.preferences(ctx).edit().putLong("parent_last_child_hb_ms", System.currentTimeMillis()).putString("parent_last_child_hb_text", "2026-12-25 10:00:00 — $text").commit()
        Lang.choose(ctx, "en")
        for ((text, part) in listOf("裝置 Pixel Convoy 運作中（通知讀取：已開啟 · 畫面保護：選用）· 下次回報約 40 分鐘後（時間隨機） · 監察提示通知已關閉，分析及傳送已暫停" to "notification access: on",
            "裝置 Pixel Convoy 運作中（手動上載版本，不讀取 Instagram）· 下次回報約 40 分鐘後（時間隨機）" to "manual upload edition", "舊版的其他字句" to "status report received")) {
            report(text)
            for (page in listOf("overview", "alerts", "family", "settings", "scores")) app { a ->
                UiSupport.nav(a, page); idle(); for (tag in listOf("scores_loading", "evidence_loading")) UiSupport.views(a, tag)
                val shown = UiSupport.everything(UiSupport.current(a)) - setOf("中文")
                for (line in shown) assertFalse("$page: $line", line.any { it in '\u4E00'..'\u9FFF' })
                if (page == "overview") assertTrue(shown.joinToString("\n"), shown.any { it.contains(part) && it.contains("2026-12-25 10:00:00") })
            }
        }
        Lang.choose(ctx, "zh"); app { a -> UiSupport.nav(a, "overview"); idle(); assertTrue(UiSupport.everything(UiSupport.current(a)).any { it.contains("舊版的其他字句") }) }
    }

    // ---------------- alert sheet, tabs, switch ----------------
    private fun openAlert(a: MainActivity, sender: String): View {
        UiSupport.nav(a, "alerts"); UiSupport.views(a, "evidence_loading"); idle()
        UiSupport.all(UiSupport.current(a)).first { it.tag == "evidence_contact_$sender" }.performClick(); UiSupport.views(a, "evidence_loading"); idle()
        UiSupport.all(UiSupport.current(a)).first { it.isClickable && it.tag?.toString() == "evidence_ev-1" }.performClick(); idle()
        return ShadowDialog.getLatestDialog().window!!.decorView
    }
    @Test fun theAlertSheetShowsItsFollowUpStatusAndLevelButtonsAndPromisesNoUnblocking() {
        val now = System.currentTimeMillis()
        GuardEngine.recordParentAlert(ctx, ConversationCapture.record(CapturedText("test_user", "send nudes", "incoming", "test_user", "child", messageTime = now), now, false, false).put("event_id", "ev-1"), "ev-1")
        val scope = GuardEngine.getChannelTopic(ctx)
        for ((state, zh) in listOf("new" to "新記錄", "reviewed" to "已查看", "follow_up" to "待跟進")) app { a ->
            FamilyEvidence(ctx).use { it.review(scope, "ev-1", state) }
            val root = openAlert(a, "test_user")
            assertEquals("跟進狀態：$zh", (UiSupport.all(root).single { it.tag == "evidence_review_state" } as TextView).text.toString())
            ShotSupport.shootDialog("ui-alert-sheet-$state", 360, 900)
            val row = UiSupport.all(root).filterIsInstance<Button>().filter { it.text.startsWith("標記") }
            assertEquals(3, row.size); assertEquals("tops", 1, row.map { it.top }.toSet().size); assertEquals("bottoms", 1, row.map { it.bottom }.toSet().size)
            val buttons = UiSupport.all(root).filterIsInstance<Button>().map { it.text.toString() }
            assertTrue(buttons.toString(), "加入信任好友" in buttons && buttons.none { it.contains("封鎖") })
            val title = UiSupport.all(root).filterIsInstance<TextView>().first { it.textSize > 20f }
            assertTrue("the title keeps clear of the close button", (title.layoutParams as ViewGroup.MarginLayoutParams).marginEnd >= 8)
        }
    }
    @Test fun theEnglishTabsBreakOnlyBetweenWords() {
        Lang.choose(ctx, "en")
        for (w in listOf(360, 393, 412)) app { a ->
            UiSupport.nav(a, "alerts"); UiSupport.views(a, "evidence_loading"); idle(600); lay(field(a, "screenShell") as View, w, 1500)
            val tabs = UiSupport.all(UiSupport.current(a)).filterIsInstance<Button>().filter { it.text.toString() in listOf("Chats", "Needs follow-up", "Device and sending") }
            assertEquals(3, tabs.size)
            for (tab in tabs) for (line in 0 until tab.layout.lineCount - 1) { val end = tab.layout.getLineEnd(line); assertTrue("${tab.text} at $w", tab.text[end - 1] in " -") }
            if (w == 360) ShotSupport.shoot(a, "ui-alerts-en-light", 360, 640)
        }
    }
    @Test fun theScoresSwitchStandsOutInEveryState() {
        fun light(c: Int) = listOf(Color.red(c) to .2126, Color.green(c) to .7152, Color.blue(c) to .0722).sumOf { (v, k) -> (v / 255.0).let { if (it <= .03928) it / 12.92 else ((it + .055) / 1.055).pow(2.4) } * k }
        fun contrast(x: Int, y: Int) = (light(x) to light(y)).let { (p, q) -> (maxOf(p, q) + .05) / (minOf(p, q) + .05) }
        for (state in listOf("on", "off", "unusable")) for (bright in listOf(true, false)) {
            ShotSupport.parentReset(); GuardEngine.setBrightTheme(ctx, bright)
            if (state == "on") ShotSupport.enable() else if (state == "off") ShotSupport.report()
            app { a ->
                UiSupport.nav(a, "family"); idle(600)
                val shell = field(a, "screenShell") as View; lay(shell, 360, 2400)
                ShotSupport.save(shell, "ui-switch-$state-${if (bright) "light" else "dark"}", 360, 2400)
                val switch = UiSupport.all(UiSupport.current(a)).single { it.tag == "scores_mode_switch_view" } as android.widget.Switch
                assertEquals(state == "on", switch.isChecked); assertEquals(state != "unusable", switch.isEnabled)
                val line = switch.parent as View; val bitmap = Bitmap.createBitmap(line.width, line.height, Bitmap.Config.ARGB_8888); line.draw(Canvas(bitmap))
                val y = switch.top + switch.height / 2; val card = bitmap.getPixel(switch.left - 4, y)
                val across = (switch.left until switch.right).map { bitmap.getPixel(it, y) }
                val track = across.maxByOrNull { contrast(it, card) }!!
                assertTrue("$state bright=$bright track on card ${contrast(track, card)}", contrast(track, card) >= 3)
                val knob = across.maxByOrNull { contrast(it, track) }!!
                assertTrue("$state bright=$bright knob in track ${contrast(knob, track)}", contrast(knob, track) >= 3)
                val half = across.size / 2; fun solid(part: List<Int>) = part.count { contrast(it, track) < 1.2 }
                assertEquals("the knob is on the side of its state", state == "on", solid(across.take(half)) > solid(across.drop(half)))
            }
        }
    }
    /** A tab whose title needs two lines keeps its whole frame. */
    @Test fun tabsWithLongTitlesAreNotCutOff() {
        for (language in listOf("zh", "en")) { Lang.choose(ctx, language); app { a ->
            UiSupport.nav(a, "alerts"); UiSupport.views(a, "evidence_loading"); idle(); lay(field(a, "screenShell") as View, 360, 1500)
            val row = UiSupport.all(UiSupport.current(a)).filterIsInstance<Button>().first { it.text.toString() == L("需要跟進", "Needs follow-up") }.parent as ViewGroup
            for (i in 0 until row.childCount) { val each = row.getChildAt(i); assertTrue("$language $i: ${each.top}..${each.bottom} of ${row.height}", each.top == 0 && each.bottom == row.height) }
        } }
    }
}
