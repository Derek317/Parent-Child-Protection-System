package app.family.igguard

import android.app.Application
import android.app.AlertDialog
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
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
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowDialog

/** A child phone that leaves its family says so when the parent phone may not have been told, and promises nothing it does not do. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LeavingNoticeTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private var relay: FakeRelay? = null
    @Before fun reset() {
        prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db"); GuardEngine.forgetLivePairingsForTest(); Lang.choose(ctx, "zh"); ShadowAlertDialog.reset()
        CloudRelay.endpoint = "http://localhost:1/"
    }
    @After fun stop() { CloudRelay.disconnect(); CloudRelay.endpoint = BuildConfig.RELAY_BASE_URL; relay?.server?.shutdown(); Lang.choose(ctx, "auto") }
    private fun call(a: MainActivity, name: String, vararg args: Any?) = MainActivity::class.java.declaredMethods.first { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(a, *args)
    private fun sheet(): View = ShadowDialog.getLatestDialog().window!!.decorView
    private fun shownAlert(): AlertDialog? = ShadowAlertDialog.getLatestAlertDialog()?.takeIf { it.isShowing }

    /** Leaves the family through the role page; the texts of the password sheet while it works, and the message shown afterwards. */
    private fun leave(): Pair<Set<String>, String?> {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get(); val said = mutableSetOf<String>()
        try {
            call(a, "navigateTo", "role"); call(a, "selectEntryRole", "parent"); call(a, "continueEntryRole")
            val sheet = sheet()
            UiSupport.all(sheet).filterIsInstance<EditText>().first { it.tag == "role_password" }.setText(QrPairing.PASSWORD)
            UiSupport.all(sheet).filterIsInstance<Button>().first { it.text.toString() == "驗證並繼續" }.performClick()
            val end = System.currentTimeMillis() + 30_000
            while (GuardEngine.getRole(ctx) == "child") { assertTrue("the role changes", System.currentTimeMillis() < end); idle(); said += UiSupport.texts(sheet); Thread.sleep(20) }
            idle()
            return said to shownAlert()?.let { shadowOf(it).message.toString() }
        } finally { c.pause().stop().destroy() }
    }

    @Test fun afterAStopTheTeenIsAskedToTellTheParent() {
        QrPairing.pairChild(ctx); GuardEngine.withdrawCollection(ctx)
        val (said, message) = leave()
        assertNotNull("a message is on the screen", message)
        assertTrue(message, message!!.contains("可能未獲通知") && message.contains("自行告訴"))
        assertFalse("no notice is being sent", said.any { it.contains("正在通知家長手機") })
    }
    @Test fun withoutAConnectionTheTeenIsAskedToTellTheParentToo() {
        QrPairing.pairChild(ctx)
        val message = leave().second
        assertNotNull("a message is on the screen", message); assertTrue(message, message!!.contains("可能未獲通知"))
    }
    @Test fun whenTheRelayTookTheNoticeNothingMoreIsSaid() {
        relay = FakeRelay().also { it.server.start(); CloudRelay.endpoint = it.url }
        val key = QrPairing.pairChild(ctx).childKey
        val room = relay!!.room(FamilyRelay.room(prefs.getString("parent_command_public_key", null)!!, GuardEngine.getChannelTopic(ctx)))
        synchronized(relay!!) { room.registered = true; room.childKey = key.trimEnd('=') }
        val (said, message) = leave()
        assertNull(message); assertTrue(said.toString(), said.any { it.contains("正在通知家長手機") })
    }

    private fun joinPage(): String {
        val parent = FamilySecurity.newSigningIdentity(); val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get()
        try {
            call(a, "showChildPairingSheet"); call(a, "onQrScanned", QrPairing.bareParent(parent).start(parent.publicKey, System.currentTimeMillis()).qrText); idle()
            assertTrue(UiSupport.all(sheet()).any { it.tag == "repair_password" })
            return UiSupport.all(sheet()).filterIsInstance<TextView>().joinToString("\n") { it.text }
        } finally { c.pause().stop().destroy() }
    }
    @Test fun theJoinPageSaysWhetherTheEarlierParentPhoneCanBeTold() {
        QrPairing.pairChild(ctx)
        joinPage().let { assertTrue(it, it.contains("會先嘗試通知原本的家長手機")); assertFalse(it, it.contains("不會通知原本的家長手機")) }
        GuardEngine.withdrawCollection(ctx)
        joinPage().let { assertTrue(it, it.contains("不會通知原本的家長手機") && it.contains("自行告訴")); assertFalse(it, it.contains("嘗試通知")) }
        Lang.choose(ctx, "en")
        joinPage().let { assertTrue(it, it.contains("will not be told") && it.contains("yourself")) }
    }
}
