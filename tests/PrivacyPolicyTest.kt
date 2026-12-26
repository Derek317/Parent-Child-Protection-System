package app.family.igguard

import android.app.NotificationManager
import android.content.Context
import android.view.View
import android.view.WindowManager
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PrivacyPolicyTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val consent get() = ctx.getSharedPreferences("ig_guard_consent", Context.MODE_PRIVATE)
    @Before fun reset() { LocalVault.preferences(ctx).edit().clear().commit(); ParentUiAuthFixture.autoApprove = true }
    @After fun restore() { Lang.choose(ctx, "auto") }

    /** Opens the policy from the view tagged [tag]; the whole text must show, on a protected window, with nothing started. */
    private fun open(a: MainActivity, tag: String) {
        UiSupport.all(a.findViewById<View>(android.R.id.content).findViewWithTag<View>(tag)).first { it.isClickable }.performClick()
        val window = ShadowDialog.getLatestDialog().window!!
        assertEquals(AppConsent.policy(ctx), window.decorView.findViewWithTag<android.widget.TextView>("privacy_policy_text").text.toString())
        assertNotEquals(0, window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        assertNull("no browser", org.robolectric.Shadows.shadowOf(a).nextStartedActivity)
        ShadowDialog.getLatestDialog().dismiss()
    }

    @Test fun theBundledPolicyIsThisEditionsDocument() {
        val name = if (BuildConfig.CAPTURE_SERVICES) "ig-guard-privacy-policy.md" else "convoy-play-privacy-policy.md"
        val document = listOf("docs", "../docs").map { File(it, name) }.first { it.exists() }
        assertArrayEquals(document.readBytes(), ctx.assets.open(AppConsent.POLICY_ASSET).use { it.readBytes() })
    }
    @Test fun theFirstConsentPageShowsThePolicyAndReadingItAcceptsNothing() {
        consent.edit().clear().commit()
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            open(c.get(), "consent_privacy_policy")
            assertTrue(consent.all.isEmpty()); assertFalse(AppConsent.hasAccepted(ctx))
            val page = c.get().findViewById<View>(android.R.id.content)
            assertFalse(page.findViewWithTag<View>("consent_accept").isEnabled)
            for (box in AppConsent.acknowledgments) assertFalse(page.findViewWithTag<android.widget.CheckBox>(box).isChecked)
        } finally { c.pause().stop().destroy() }
    }
    @Test fun settingsOfBothRolesShowThePolicyAndTheReceiptStays() {
        for (role in listOf("child", "parent")) {
            GuardEngine.setRole(ctx, role)
            val before = consent.all.toMap()
            val c = Robolectric.buildActivity(MainActivity::class.java).setup()
            try {
                UiSupport.nav(c.get(), "settings"); open(c.get(), "privacy_policy")
            } finally { c.pause().stop().destroy() }
            assertEquals(before, consent.all.toMap())
        }
    }
    @Test fun theParentsNotificationChannelsFollowTheAppLanguage() {
        GuardEngine.setRole(ctx, "parent")
        for ((choice, names) in listOf("en" to setOf("Parent background connection", "Child safety alerts (urgent)"), "zh" to setOf("家長手機背景連線", "子女安全提醒（緊急）"))) {
            Lang.choose(ctx, choice)
            val s = Robolectric.buildService(ParentAlertService::class.java).create().startCommand(0, 1)
            val shown = ctx.getSystemService(NotificationManager::class.java).notificationChannels.map { it.name.toString() }
            assertTrue("$shown", shown.containsAll(names)); s.destroy()
        }
    }
}
