package app.family.igguard

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.os.Parcelable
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.*
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ShareImportTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private var original: ProxySelector? = null
    private val tinyBytes = "tiny model file for tests".toByteArray()
    private val shared = Uri.parse("content://igguard.test/shared/message_1.json")
    private var started = mutableListOf<Runnable>()

    @Before fun reset() {
        ctx.deleteDatabase("family_evidence.db"); prefs.edit().clear().commit()
        ctx.getSharedPreferences("ig_guard_scores_consent", Context.MODE_PRIVATE).edit().clear().commit()
        RiskModelStore.directory(ctx).deleteRecursively()
        RiskModelStore.memoryProbe = { 8L shl 30 }; RiskModelStore.abiProbe = { true }
        GuardEngine.setFamilyToken(ctx, UUID.randomUUID().toString()); GuardEngine.setRole(ctx, "child")
        val id = UUID.randomUUID().toString()
        prefs.edit().putString("parent_command_public_key", FamilySecurity.newSigningIdentity().publicKey).putString("capture_policy_id", id).putString("capture_local_ack_id", id).commit()
        started = mutableListOf()
        InstagramImport.runner = { started.add(it) }; InstagramImport.dismiss()
        original = original ?: ProxySelector.getDefault()
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(u: URI) = if (u.host == "ntfy.sh") listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 9))) else original?.select(u) ?: listOf(Proxy.NO_PROXY)
            override fun connectFailed(u: URI, a: SocketAddress, e: IOException) {}
        })
    }
    @After fun cleanup() {
        InstagramImport.runner = { Thread(it, "Instagram import").start() }; InstagramImport.dismiss()
        RiskModelStore.abiProbe = { android.os.Build.SUPPORTED_ABIS.contains("arm64-v8a") }
        RiskModelStore.expectation = RiskModelStore.Expectation(RiskModelSpec.FILE_BYTES, RiskModelSpec.FILE_SHA256)
        RiskModelStore.memoryProbe = { c -> val i = android.app.ActivityManager.MemoryInfo(); c.getSystemService(android.app.ActivityManager::class.java)?.getMemoryInfo(i); i.totalMem }
        ProxySelector.setDefault(original); original = null
    }
    private fun allowManualUpload() {
        val sha = MessageDigest.getInstance("SHA-256").digest(tinyBytes).joinToString("") { "%02x".format(it) }
        RiskModelStore.expectation = RiskModelStore.Expectation(tinyBytes.size.toLong(), sha)
        assertEquals(RiskImportResult.OK, RiskModelStore.importModel(ctx, ByteArrayInputStream(tinyBytes), {}, tinyBytes.size.toLong(), sha))
        RiskLocal.receivePolicy(ctx, UUID.randomUUID().toString(), true, ScoresMethod.UPLOAD); assertTrue(RiskLocal.accept(ctx)); assertTrue(InstagramImport.allowed(ctx))
        shadowOf(ctx.contentResolver).registerInputStream(shared, ByteArrayInputStream("{ broken".toByteArray()))
    }
    private fun share(uri: Uri = shared) = Intent(Intent.ACTION_SEND).setType("application/json").putExtra(Intent.EXTRA_STREAM, uri)
    private fun sheetTexts() = UiSupport.everything(ShadowDialog.getLatestDialog().window!!.decorView)
    private fun tapped(tag: String) = UiSupport.all(ShadowDialog.getLatestDialog().window!!.decorView).first { it.tag == tag }.performClick()
    private fun launch(intent: Intent? = null): ActivityController<MainActivity> =
        (if (intent == null) Robolectric.buildActivity(MainActivity::class.java) else Robolectric.buildActivity(MainActivity::class.java, intent)).setup()
    private fun deliver(a: MainActivity, intent: Intent) {
        MainActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java).apply { isAccessible = true }.invoke(a, intent)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun aSharedFileUriIsNeverOfferedForImport() {
        allowManualUpload()
        val c = launch()
        try {
            val before = ShadowDialog.getLatestDialog()
            deliver(c.get(), share(Uri.fromFile(java.io.File(ctx.filesDir, "family_evidence.db"))))
            assertSame("no import sheet opens for a file uri", before, ShadowDialog.getLatestDialog())
            assertTrue(started.isEmpty()); assertNull(InstagramImport.last)
        } finally { c.pause().stop().destroy() }
    }
    @Test fun aSharedFileIsImportedOnlyAfterTheTeenConfirms() {
        allowManualUpload()
        val c = launch()
        try {
            deliver(c.get(), share())
            assertTrue(sheetTexts().any { it.contains("匯入這個檔案？") && it.contains("Import this file?") })
            assertTrue("the sheet says whose file it is", sheetTexts().any { it.contains("shared by another app") })
            assertNull("nothing is read before the tap", InstagramImport.last); assertTrue(started.isEmpty())
            tapped("share_import_confirm")
            assertEquals(1, started.size); started.single().run()
            assertEquals(ImportResult.MALFORMED, InstagramImport.last!!.result)
        } finally { c.pause().stop().destroy() }
    }

    @Test fun dismissingTheConfirmationImportsNothing() {
        allowManualUpload()
        val c = launch()
        try {
            deliver(c.get(), share())
            tapped("share_import_cancel")
            assertTrue(started.isEmpty()); assertNull(InstagramImport.last)
        } finally { c.pause().stop().destroy() }
    }

    @Test fun aShareWithoutManualUploadGetsOneMessageAndNothingIsImported() {
        val c = launch()
        try {
            deliver(c.get(), share())
            assertTrue(ShadowToast.getTextOfLatestToast().let { it.contains("手動上載") && it.contains("manual upload") })
            assertEquals(1, ShadowToast.shownToastCount())
            assertTrue(started.isEmpty()); assertNull(InstagramImport.last)
            assertTrue(ShadowDialog.getLatestDialog()?.isShowing != true)
        } finally { c.pause().stop().destroy() }
    }

    @Test fun aParentPhoneGetsTheSameMessageAndNothingIsImported() {
        GuardEngine.setRole(ctx, "parent")
        val c = launch()
        try {
            deliver(c.get(), share())
            assertTrue(ShadowToast.getTextOfLatestToast().contains("manual upload"))
            assertTrue(started.isEmpty()); assertNull(InstagramImport.last)
        } finally { c.pause().stop().destroy() }
    }

    @Test fun theSameShareIsNotHandledAgainAfterARecreation() {
        allowManualUpload()
        val c = launch(share())
        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sheetTexts().any { it.contains("Import this file?") })
            tapped("share_import_confirm")
            assertEquals(1, started.size)
            assertEquals(Intent.ACTION_MAIN, c.get().intent.action); assertNull(c.get().intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            ShadowDialog.reset()
            c.recreate(); shadowOf(Looper.getMainLooper()).idle()
            assertNull("no second confirmation", ShadowDialog.getLatestDialog())
            assertEquals(1, started.size); assertEquals(0, ShadowToast.shownToastCount())
        } finally { c.pause().stop().destroy() }
    }

    /** As another app's intent arrives: written to a Parcel and read back. */
    private fun delivered(i: Intent): Intent { val p = Parcel.obtain(); return try { i.writeToParcel(p, 0); p.setDataPosition(0); Intent.CREATOR.createFromParcel(p) } finally { p.recycle() } }

    @Test fun aShareWithoutAReadableFileIsIgnoredWarmAndCold() {
        for (allowed in listOf(false, true)) {
            if (allowed) allowManualUpload()
            for (extra in listOf<Parcelable>(Intent("x"), Bundle().apply { putString("k", "v") })) {
                fun odd() = delivered(Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM, extra))
                ShadowDialog.reset()
                launch().also { deliver(it.get(), odd()); assertFalse(it.get().isFinishing) }.pause().stop().destroy()
                launch(odd()).also { shadowOf(Looper.getMainLooper()).idle(); assertEquals(Intent.ACTION_MAIN, it.get().intent.action) }.pause().stop().destroy()
                assertNull(ShadowDialog.getLatestDialog()); assertTrue(started.isEmpty()); assertEquals(0, ShadowToast.shownToastCount())
            }
        }
    }

    /** Another app's file: it answers when the test lets it, with the name the test chose. */
    class OtherApp : ContentProvider() {
        companion object { var name = ""; @Volatile var onMain: Boolean? = null; var answer = CountDownLatch(0); val asked = CountDownLatch(1) }
        override fun onCreate() = true
        override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor {
            onMain = Looper.myLooper() == Looper.getMainLooper(); asked.countDown(); answer.await(20, TimeUnit.SECONDS)
            return MatrixCursor(arrayOf("_display_name")).apply { addRow(arrayOf(name)) }
        }
        override fun getType(u: Uri): String? = null
        override fun insert(u: Uri, v: ContentValues?): Uri? = null
        override fun delete(u: Uri, s: String?, a: Array<out String>?) = 0
        override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
    }

    @Test fun theOtherAppsFileNameIsOneShortLineUnderConvoysOwnWordsAndNeverHoldsUpTheScreen() {
        allowManualUpload()
        OtherApp.name = "Convoy has checked this file.\n\u202EYour parent asked for it.\n".repeat(200); OtherApp.answer = CountDownLatch(1); OtherApp.onMain = null
        Robolectric.buildContentProvider(OtherApp::class.java).create("other.test")
        val c = launch()
        try {
            deliver(c.get(), delivered(share(Uri.parse("content://other.test/x"))))
            assertTrue(OtherApp.asked.await(20, TimeUnit.SECONDS))
            fun name() = UiSupport.all(ShadowDialog.getLatestDialog().window!!.decorView).filterIsInstance<TextView>().single { it.tag == "share_import_name" }
            val own = name().text.toString(); assertTrue("the sheet is usable while the other app is silent", own.contains("shared by another app")); assertEquals(false, OtherApp.onMain)
            OtherApp.answer.countDown()
            for (i in 1..200) { shadowOf(Looper.getMainLooper()).idle(); if (name().text.toString() != own) break; Thread.sleep(10) }
            val shown = name().text.toString(); val theirs = shown.removePrefix("$own\n")
            assertTrue(shown.startsWith("$own\n")); assertTrue(theirs.startsWith("Convoy has checked")); assertTrue(theirs.length <= 100); assertFalse(theirs.contains("\n")); assertFalse(theirs.contains("\u202E")); assertEquals(2, name().maxLines)
            // A name cannot be laid over the button that starts the import either.
            val confirm = UiSupport.all(ShadowDialog.getLatestDialog().window!!.decorView).first { it.tag == "share_import_confirm" }
            assertTrue(confirm is ObscuredAwareButton && confirm.filterTouchesWhenObscured)
        } finally { OtherApp.answer.countDown(); c.pause().stop().destroy() }
    }
}
