package app.family.igguard

import android.content.Context
import android.widget.TextView
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** What the child phone says about itself: its status report, its details sheet and its consent page say only what holds in this edition. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class HonestStatusTextTest : UploadTestBase() {
    @After fun restore() { GuardEngine.captureServicesAvailable = BuildConfig.CAPTURE_SERVICES; Lang.choose(ctx, "auto") }

    private fun details(): String {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            UiSupport.nav(c.get(), "overview")
            UiSupport.all(c.get().window.decorView).single { it is TextView && it.text.toString() == L("裝置及家庭詳情", "Device and family details") }.performClick()
            return UiSupport.texts(ShadowDialog.getLatestDialog().window!!.decorView).joinToString("\n")
        } finally { c.pause().stop().destroy() }
    }

    @Test fun theStatusReportNamesTheTwoAccessesOnlyWhereTheAppHasThem() {
        for (full in listOf(true, false)) {
            FamilyEvidence(ctx).use { it.writableDatabase.delete("outbox", null, null) }
            GuardEngine.captureServicesAvailable = full
            GuardEngine.checkAndSendChildHeartbeatIfDue(ctx, force = true)
            val text = heartbeats().single().getString("text")
            assertTrue(text, text.startsWith("裝置 ") && text.contains("Convoy 運作中") && text.contains("下次回報約"))
            for (access in listOf("通知讀取", "畫面保護")) assertEquals("$access: $text", full, text.contains(access))
        }
    }
    @Test fun flaggedContactsAreShownOnlyWhenAnOlderVersionLeftSome() {
        Lang.choose(ctx, "zh")
        assertFalse(details(), details().contains("已標記聯絡人"))
        prefs.edit().putString("flagged_offenders_csv", "old_entry").commit()
        assertTrue(details(), details().contains("已標記聯絡人：@old_entry"))
        Lang.choose(ctx, "en")
        assertTrue(details(), details().contains("Flagged contacts: @old_entry"))
    }
    @Test fun thePlayConsentPageSaysWhatStillGoesOutAfterAWithdrawalAndListsTheStatusFields() {
        GuardEngine.captureServicesAvailable = false
        ctx.getSharedPreferences("ig_guard_consent", Context.MODE_PRIVATE).edit().clear().commit()
        Lang.choose(ctx, "en")
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        val page = try { UiSupport.texts(c.get().findViewById(android.R.id.content)).joinToString("\n") } finally { c.pause().stop().destroy() }
        for (part in listOf("Scores already worked out (they contain no message text) may still be sent", "keeps checking in without message content",
            "whether the model is ready", "when the last analysis ran", "how many chats were analysed", "how many records wait for your parent", "since when")) assertTrue(part, page.contains(part))
        assertFalse(page.contains("the app stops analysing and sending"))
    }
}
