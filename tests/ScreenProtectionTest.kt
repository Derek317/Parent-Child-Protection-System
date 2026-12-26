package app.family.igguard

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Looper
import android.text.Selection
import android.text.Spannable
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowDialog
import java.time.Duration

/** What Convoy's screen protects against other apps, and what an interruption of the screen must not break. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScreenProtectionTest : UploadTestBase() {
    /** Android's rule since version 10: only the app in front sees the clipboard; writing and clearing stay possible. */
    @Implements(ClipboardManager::class) class FrontOnlyClipboard {
        companion object { var clip: ClipData? = null; var front = true }
        @Implementation fun setPrimaryClip(c: ClipData) { clip = c }
        @Implementation fun getPrimaryClip(): ClipData? = if (front) clip else null
        @Implementation fun getPrimaryClipDescription(): ClipDescription? = if (front) clip?.description else null
        @Implementation(minSdk = 28) fun clearPrimaryClip() { clip = null }
    }
    @Before fun reset() {
        ParentUiAuthFixture.autoApprove = true
        prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db"); Lang.choose(ctx, "zh")
        AppConsent.accept(ctx, AppConsent.acknowledgments); shadowOf(ctx).grantPermissions("android.permission.POST_NOTIFICATIONS", "android.permission.HIDE_OVERLAY_WINDOWS")
        FrontOnlyClipboard.clip = null; FrontOnlyClipboard.front = true
    }
    private fun parent() { GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD) }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun later(seconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds))
    private fun call(a: MainActivity, name: String, vararg args: Any?): Any? =
        MainActivity::class.java.declaredMethods.first { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(a, *args)
    private fun <T> on(page: String?, block: (MainActivity) -> T): T {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try { if (page != null) call(c.get(), "navigateTo", page); idle(); return block(c.get()) } finally { c.pause().stop().destroy() }
    }
    private fun page(a: MainActivity) = UiSupport.all(a.window.decorView)
    private fun sheet() = UiSupport.all(ShadowDialog.getLatestDialog().window!!.decorView)
    private fun button(views: List<View>, text: String) = views.filterIsInstance<Button>().single { it.text.toString() == text }

    // ---------------- the clipboard ----------------
    @Test @Config(sdk = [34], shadows = [FrontOnlyClipboard::class]) fun aCopyIsClearedWhenConvoyComesBackAndLaterCopiesStay() {
        parent(); val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get()
        try {
            SensitiveClipboard.copy(ctx, "x", "a message"); later(59); assertNotNull(FrontOnlyClipboard.clip); later(2); assertNull("in front: after a minute", FrontOnlyClipboard.clip)
            SensitiveClipboard.copy(ctx, "x", "a message"); FrontOnlyClipboard.front = false; later(120); assertNotNull(FrontOnlyClipboard.clip)
            FrontOnlyClipboard.front = true; a.onWindowFocusChanged(true); assertNull("cleared on return", FrontOnlyClipboard.clip)
            SensitiveClipboard.copy(ctx, "x", "a message"); FrontOnlyClipboard.front = false; later(120); FrontOnlyClipboard.clip = ClipData.newPlainText("other", "copied elsewhere")
            FrontOnlyClipboard.front = true; a.onWindowFocusChanged(true); assertEquals("copied elsewhere", FrontOnlyClipboard.clip!!.getItemAt(0).text)
        } finally { c.pause().stop().destroy() }
    }
    private fun details(a: MainActivity) {
        val scope = GuardEngine.getChannelTopic(ctx)
        FamilyEvidence(ctx).use { it.append(scope, "e1", JSONObject().put("type", "alert").put("event_id", "e1").put("ts_ms", System.currentTimeMillis()).put("reason", "stranger_message").put("sender", "some.person").put("text", "words of a message")) }
        call(a, "showAlertDetails", FamilyEvidence(ctx).use { it.messages(scope, EvidenceQuery(), limit = 1).first() }, call(a, "currentTheme"))
    }
    @Test fun copyingSelectedMessageTextUsesTheProtectedCopy() {
        parent(); on("overview") { a ->
            details(a); val text = sheet().filterIsInstance<TextView>().single { it.isTextSelectable && it.text.contains("words of a message") }
            Selection.setSelection(text.text as Spannable, text.text.indexOf("words"), text.text.indexOf("words") + 5); assertTrue(text.onTextContextMenuItem(android.R.id.copy))
            val clip = ctx.getSystemService(ClipboardManager::class.java)
            assertEquals("words", clip.primaryClip!!.getItemAt(0).text.toString()); assertTrue(clip.primaryClipDescription!!.extras.getBoolean("android.content.extra.IS_SENSITIVE"))
            later(61); assertFalse(clip.hasPrimaryClip())
        }
    }
    @Test fun anUnlockCodeCannotBeSelectedAndIsHiddenFromOtherAccessibilityServices() {
        parent(); on("family") { a ->
            page(a).single { it.contentDescription?.startsWith("15 分鐘私人時間") == true }.also { shadowOf(ctx.getSystemService(android.app.KeyguardManager::class.java)).setIsDeviceSecure(true) }.performClick(); idle()
            call(a, "completeParentAuthentication", true); idle()
            val code = sheet().filterIsInstance<TextView>().single { it.tag == "unlock_code" }
            assertTrue(code.text.matches(Regex("[2-9A-HJ-NP-Z]{6}"))); assertFalse(code.isTextSelectable); assertTrue(code.isAccessibilityDataSensitive)
        }
    }

    // ---------------- windows of other apps ----------------
    private fun touch(flag: Int, action: Int = MotionEvent.ACTION_DOWN): MotionEvent = MotionEvent.obtain(0, 0, action, 1, arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }),
        arrayOf(MotionEvent.PointerCoords().apply { x = 1f; y = 1f }), 0, 0, 1f, 1f, 0, 0, 0, flag)
    @Test fun otherAppsCannotDrawOverConvoy() {
        val hides = 0x00080000 // SYSTEM_FLAG_HIDE_NON_SYSTEM_OVERLAY_WINDOWS
        on(null) { a -> val flags = android.view.WindowManager.LayoutParams::class.java.getField("privateFlags").getInt(a.window.attributes); assertEquals(hides, flags and hides) }
        val requested = ctx.packageManager.getPackageInfo(ctx.packageName, android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions!!
        assertTrue("android.permission.HIDE_OVERLAY_WINDOWS" in requested)
    }
    @Test fun aPartlyCoveredScreenIsRefusedWhereItCannotBePrevented() {
        val partly = touch(MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
        assertTrue(partlyCovered(partly, 29)); assertTrue(partlyCovered(partly, 30)); assertFalse(partlyCovered(partly, 34)); assertFalse(partlyCovered(touch(0), 30))
        assertFalse(ObscuredAwareButton(ctx) {}.onFilterTouchEventForSecurity(touch(MotionEvent.FLAG_WINDOW_IS_OBSCURED)))
    }
    @Test fun stoppingTrustingSyncingAndImportingIgnoreCoveredTaps() {
        GuardEngine.setRole(ctx, "child")
        on("overview") { a ->
            call(a, "showCapturePrivacy", call(a, "currentTheme"))
            val what = if (BuildConfig.CAPTURE_SERVICES) "擷取" else "分析"
            for (stop in listOf("停止${what}及傳送，並捨棄待傳內容", "停止${what}及傳送，暫存待傳內容")) assertTrue(stop, button(sheet(), stop).filterTouchesWhenObscured)
        }
        reset(); parent()
        on("overview") { a -> details(a); assertTrue(button(sheet(), "加入信任好友").filterTouchesWhenObscured) }
        on("family") { a -> assertTrue(button(page(a), "儲存並加密同步").filterTouchesWhenObscured) }
        resetChild(); activate(ScoresMethod.UPLOAD)
        on(null) { a ->
            call(a, "handleSharedFile", Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, android.net.Uri.parse("content://somewhere/export.zip")))
            assertTrue((sheet().single { it.tag == "share_import_confirm" }).filterTouchesWhenObscured)
        }
    }

    // ---------------- the life of the screen ----------------
    @Test fun theScreenHasNoTaskNameToBorrowAndSurvivesFoldingAndSplitting() {
        val act = ctx.packageManager.getActivityInfo(ComponentName(ctx, MainActivity::class.java), 0)
        assertTrue("taskAffinity=${act.taskAffinity}", act.taskAffinity.isNullOrEmpty())
        val kept = ActivityInfo.CONFIG_ORIENTATION or ActivityInfo.CONFIG_SCREEN_SIZE or ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE or ActivityInfo.CONFIG_SCREEN_LAYOUT or
            ActivityInfo.CONFIG_KEYBOARD or ActivityInfo.CONFIG_KEYBOARD_HIDDEN or ActivityInfo.CONFIG_NAVIGATION
        assertEquals(kept, act.configChanges and kept)
        assertEquals("colours and sizes are only right after a rebuild", 0, act.configChanges and (ActivityInfo.CONFIG_UI_MODE or ActivityInfo.CONFIG_DENSITY))
    }
    @Test @Config(sdk = [28]) fun turningThePhoneKeepsThePairingAndFitsTheCodeAgain() {
        parent(); on(null) { a ->
            val metrics = a.resources.displayMetrics; metrics.widthPixels = 1080; metrics.heightPixels = 2000; metrics.density = 2f
            call(a, "showParentPairingSheet"); val rooms = FakeRooms(); val dialog = ShadowDialog.getLatestDialog()
            val body = MainActivity::class.java.getDeclaredField("activeSheet").apply { isAccessible = true }.get(a); assertSame(dialog, body)
            val link = ParentPairingLink(a, {}, rooms.opener); MainActivity::class.java.getDeclaredField("parentPairing").apply { isAccessible = true }.set(a, link)
            link.begin(); rooms.rooms[0].ready()
            val holder = UiSupport.all(dialog.window!!.decorView).filterIsInstance<android.widget.LinearLayout>().last()
            call(a, "fillParentPairing", holder, dialog, link, call(a, "currentTheme"))
            fun code() = UiSupport.all(dialog.window!!.decorView).single { it.tag == "pairing_qr" }
            assertEquals(600, code().layoutParams.height)
            metrics.widthPixels = 2000; metrics.heightPixels = 800; a.onConfigurationChanged(Configuration(a.resources.configuration)); idle()
            assertEquals((800 * .55f).toInt(), code().layoutParams.height); assertTrue(dialog.isShowing); assertTrue(link.machine.state is ParentPairingState.ShowingQr)
        }
    }
    @Test fun creatingAFamilyBehindAnotherAppStartsNoServiceUntilTheReturn() {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get()
        try {
            call(a, "navigateTo", "parent_setup"); idle()
            page(a).filterIsInstance<EditText>().single().setText(QrPairing.PASSWORD); button(page(a), "建立家庭").performClick()
            c.pause().stop(); shadowOf(ctx).clearStartedServices(); val end = System.currentTimeMillis() + 60_000
            while (GuardEngine.passwordCheckRunning.get() && System.currentTimeMillis() < end) { idle(); Thread.sleep(10) }
            idle(); assertEquals("parent", GuardEngine.getRole(ctx)); assertNull(shadowOf(ctx).nextStartedService)
            c.restart().start().resume(); idle(); assertEquals(ParentAlertService::class.java.name, shadowOf(ctx).nextStartedService?.component?.className)
        } finally { c.pause().stop().destroy() }
    }
    @Test fun aTappedNoticeShowsItsPageAndNotAnOpenSheet() {
        GuardEngine.setRole(ctx, "child")
        for ((action, section) in listOf(TeenNotice.OPEN_HELP_ACTION to "help", RiskLocal.OPEN_UPLOAD_ACTION to "overview")) {
            val c = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = c.get()
            try {
                call(a, "showCapturePrivacy", call(a, "currentTheme")); val open = ShadowDialog.getLatestDialog(); assertTrue(open.isShowing)
                c.newIntent(Intent(action)); idle(); assertFalse(open.isShowing)
                assertEquals(section, MainActivity::class.java.getDeclaredField("section").apply { isAccessible = true }.get(a))
            } finally { c.pause().stop().destroy() }
        }
    }
}
