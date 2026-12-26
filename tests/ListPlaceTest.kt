package app.family.igguard

import android.content.BroadcastReceiver
import android.content.Intent
import android.os.Looper
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit

/** The two lists whose rows come from the background keep the reader's place, and are not longer than a screen can bear. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ListPlaceTest {
    private val ctx get() = ShotSupport.ctx
    @Before fun reset() { ParentUiAuthFixture.autoApprove = true; ShotSupport.parentReset() }
    @After fun restore() { ParentUiAuthFixture.autoApprove = true; Lang.choose(ctx, "auto") }

    private fun field(a: MainActivity, name: String): Any? = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(a)
    private fun scroll(a: MainActivity) = field(a, "scrollView") as ScrollView
    private fun render(a: MainActivity) { MainActivity::class.java.getDeclaredMethod("renderUi", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(a, false) }
    private fun idle(ms: Long = 300) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
    private fun settle(a: MainActivity) { idle(300); for (tag in listOf("evidence_loading", "scores_loading")) UiSupport.views(a, tag); idle(600) }
    private fun <T> on(section: String, block: (MainActivity) -> T): T {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try { UiSupport.nav(c.get(), section); settle(c.get()); return block(c.get()) } finally { c.pause().stop().destroy() }
    }
    private fun messages(n: Int) { for (i in 1..n) {
        val now = System.currentTimeMillis() - i * 60_000L
        GuardEngine.recordParentAlert(ctx, ConversationCapture.record(CapturedText("test_user_$i", "hello $i", "incoming", "test_user_$i", "child", messageTime = now), now, false, false).put("event_id", "ev-$i"), "ev-$i")
    } }
    private fun scores(n: Int) {
        val now = System.currentTimeMillis(); ShotSupport.enable()
        for (part in (1..n).chunked(200)) ShotSupport.report(rows = part.map { ScoresReportRow("test_account_$it", (it % 100).toDouble(), null, now - it * 1000L) })
    }
    /** Scrolls down, does [trigger] and gives the place before and after. */
    private fun place(a: MainActivity, trigger: (MainActivity) -> Unit): Pair<Int, Int> {
        val view = scroll(a); view.scrollTo(0, view.getChildAt(0).height - view.height - 100)
        val before = view.scrollY; assertTrue("long enough to scroll: $before", before > 500)
        trigger(a); settle(a)
        return before to scroll(a).scrollY
    }
    private val news = { a: MainActivity -> (field(a, "refreshReceiver") as BroadcastReceiver).onReceive(a, Intent(GuardEngine.ACTION_UI_REFRESH)) }

    @Test fun aRedrawKeepsThePlaceInTheAlertsList() {
        messages(25)
        for (trigger in listOf<(MainActivity) -> Unit>({ render(it) }, news)) on("alerts") { a -> val (before, after) = place(a, trigger); assertEquals(before, after) }
    }
    @Test fun aRedrawKeepsThePlaceInTheScoresList() {
        scores(45)
        for (trigger in listOf<(MainActivity) -> Unit>({ render(it) }, news)) on("scores") { a -> val (before, after) = place(a, trigger); assertEquals(before, after) }
    }
    @Test fun twoRedrawsInARowKeepThePlaceToo() {
        messages(25)
        on("alerts") { a -> val (before, after) = place(a) { render(it); render(it) }; assertEquals(before, after) }
    }
    @Test fun anotherListStartsAtTheTop() {
        messages(25); scores(45)
        on("alerts") { a -> assertEquals("another section", 0, place(a) { UiSupport.nav(it, "scores") }.second) }
        on("alerts") { a ->
            val tab = { x: MainActivity -> UiSupport.all(UiSupport.current(x)).filterIsInstance<TextView>().first { it.text.toString() == "裝置與傳送" }.performClick(); Unit }
            assertEquals("another tab", 0, place(a, tab).second)
        }
        on("alerts") { a -> assertEquals("one conversation", 0, place(a) { x -> UiSupport.all(UiSupport.current(x)).first { it.tag == "evidence_contact_test_user_1" }.performClick() }.second) }
    }
    @Test fun thePlaceIsForgottenWhenThePageLocks() {
        messages(25)
        on("alerts") { a ->
            place(a) { render(it) }
            MainActivity::class.java.getDeclaredMethod("renderParentLock").apply { isAccessible = true }.invoke(a)
            assertEquals("", field(a, "shownList")); assertNull(field(a, "pendingScroll"))
        }
    }
    @Test fun typingInTheSearchKeepsTheBoxAndStillSearches() {
        messages(12)
        on("alerts") { a ->
            fun box() = UiSupport.all(UiSupport.current(a)).single { it.tag == "evidence_search" } as EditText
            fun rows() = UiSupport.all(UiSupport.current(a)).mapNotNull { it.tag?.toString() }.filter { it.startsWith("evidence_contact_") }
            val field = box(); field.requestFocus(); assertEquals(12, rows().size)
            val keyboard = field.onCreateInputConnection(EditorInfo())!!
            keyboard.setComposingText("user_1", 1); idle(400); settle(a)
            assertSame("the box a keyboard is composing in", field, box()); assertTrue(field.isAttachedToWindow)
            assertEquals(0, BaseInputConnection.getComposingSpanStart(field.text)); assertEquals(6, BaseInputConnection.getComposingSpanEnd(field.text))
            assertEquals("the rows follow what is typed", setOf("evidence_contact_test_user_1", "evidence_contact_test_user_10", "evidence_contact_test_user_11", "evidence_contact_test_user_12"), rows().toSet())
            keyboard.commitText("user_12", 1); idle(400); settle(a)
            assertSame(field, box()); assertEquals(listOf("evidence_contact_test_user_12"), rows())
        }
    }
    @Test fun aSearchStillWaitingWhenThePageChangesDoesNothingToTheNewPage() {
        messages(3)
        on("alerts") { a ->
            (UiSupport.all(UiSupport.current(a)).single { it.tag == "evidence_search" } as EditText).setText("user_1")
            render(a); MainActivity::class.java.getDeclaredField("evidencePage").apply { isAccessible = true }.setInt(a, 1)
            idle(400); assertEquals("the page the parent is on now", 1, field(a, "evidencePage"))
        }
    }
    @Test fun aListThatCouldNotBeReadForgetsThePlace() {
        messages(25)
        on("alerts") { a ->
            place(a) { render(it) }
            FamilyEvidence(ctx).use { it.writableDatabase.execSQL("ALTER TABLE evidence RENAME COLUMN conversation_label TO moved_away") }
            render(a); settle(a)
            assertTrue(UiSupport.texts(UiSupport.current(a)).any { it.contains("未能讀取本機記錄") }); assertNull(field(a, "pendingScroll"))
        }
    }
    @Test fun theScoresListShowsTheFiftyHighestAndSaysHowManyFollow() {
        scores(120)
        on("scores") { a ->
            fun rows() = UiSupport.all(UiSupport.current(a)).filter { it.tag == "score_row" }
            fun more() = UiSupport.all(UiSupport.current(a)).filter { it.tag == "scores_show_more" }.map { it as TextView }.singleOrNull()
            fun lowest() = rows().minOf { r -> UiSupport.texts(r).firstNotNullOf { Regex("^(\\d+) / 100").find(it)?.groupValues?.get(1)?.toInt() } }
            assertEquals(50, rows().size); assertEquals("顯示更多 · 尚有 70 個對話", more()!!.text.toString())
            val all = (1..120).map { it % 100 }.sortedDescending(); assertEquals("nothing higher is left out", all[49], lowest())
            assertTrue("the summary counts every chat", UiSupport.texts(UiSupport.current(a)).any { it.contains("${all.count { it >= 50 }} 個對話") })
            more()!!.performClick(); settle(a); assertEquals(100, rows().size); assertEquals("顯示更多 · 尚有 20 個對話", more()!!.text.toString())
            more()!!.performClick(); settle(a); assertEquals(120, rows().size); assertNull(more())
            UiSupport.nav(a, "overview"); settle(a); UiSupport.nav(a, "scores"); settle(a); assertEquals("a new visit starts short again", 50, rows().size)
        }
    }
}
