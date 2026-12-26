package app.family.igguard

import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.Button
import android.os.PersistableBundle

/** UI authorization only. Background reception never consults this state. */
class ParentAccessSession {
    private var granted: Triple<String,String,Int>? = null
    fun authenticated(session: Triple<String,String,Int>) { require(session.first == "parent"); granted = session }
    fun isUnlocked(session: Triple<String,String,Int>): Boolean = session.first == "parent" && granted == session
    fun lock() { granted = null }
}

/** Clear only our own still-current copy; never overwrite a later clipboard item. The copy itself carries its end, so this works after a restart of the app too. */
object SensitiveClipboard {
    private const val UNTIL = "igguard_clipboard_until"
    private const val HOLD_MS = 60_000L
    fun copy(ctx: Context, label: String, value: String) {
        val clipboard = ctx.applicationContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = ClipData.newPlainText(label, value)
        clip.description.extras = PersistableBundle().apply {
            putLong(UNTIL, SystemClock.elapsedRealtime() + HOLD_MS)
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        clipboard.setPrimaryClip(clip)
        clearExpired(ctx)
    }
    /** From Android 10 only the app in front may look at the clipboard: MainActivity calls this again whenever its window gets the focus. */
    fun clearExpired(ctx: Context) {
        val app = ctx.applicationContext
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        try {
            val until = clipboard.primaryClipDescription?.extras?.getLong(UNTIL, -1L) ?: return
            if (until < 0) return
            val left = until - SystemClock.elapsedRealtime()
            if (left in 1..HOLD_MS) Handler(Looper.getMainLooper()).postDelayed({ clearExpired(app) }, left)
            else if (Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
            else clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
        } catch (_: SecurityException) { /* Some Android versions forbid clipboard access in background. */ }
    }
}

/** Shown where a password is asked while another password check (QR join, unlock page, role sheet) is still running (GuardEngine.passwordCheckRunning). */
val PASSWORD_CHECK_BUSY get() = L("核對中… 請稍候再試 · Checking… please try again shortly", "Checking… please try again shortly")
val OBSCURED_TOUCH_MESSAGE get() = L("另一個 App 正在這個畫面上方顯示內容，為安全起見已忽略此次點按。請先關閉濾藍光、懸浮視窗或螢幕調色 App，再試一次。", "Another app is showing content over this screen, so this tap was ignored for safety. Please close any blue-light filter, floating window or screen-tint app, then try again.")

/** Android 10 and 11 report another app's window over any part of ours; from Android 12 MainActivity has such windows hidden instead. */
internal fun partlyCovered(event: MotionEvent, sdk: Int = Build.VERSION.SDK_INT): Boolean = sdk in 29..30 && event.flags and MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED != 0
/**
 * A security-critical confirmation: ignores touches while another window covers it and says why.
 * It also ignores clicks until it has settled on screen: a page fade (220 ms) or sheet slide-in (320 ms) leaves it unseen,
 * and a quick second tap meant for the previous screen must not land on it. [busy] reports a page fade or theme reveal still running.
 */
class ObscuredAwareButton(ctx: Context, private val busy: () -> Boolean = { false }, private val onFiltered: () -> Unit) : Button(ctx) {
    private var attachedAt = 0L
    init { filterTouchesWhenObscured = true }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); attachedAt = SystemClock.uptimeMillis() }
    private fun settled() = !ValueAnimator.areAnimatorsEnabled() || (SystemClock.uptimeMillis() - attachedAt >= SETTLE_MS && !busy())
    override fun performClick(): Boolean = settled() && super.performClick()
    private companion object { const val SETTLE_MS = 400L }
    override fun onFilterTouchEventForSecurity(event: MotionEvent): Boolean {
        val accepted = super.onFilterTouchEventForSecurity(event) && !partlyCovered(event)
        if (!accepted && event.actionMasked == MotionEvent.ACTION_DOWN) onFiltered()
        return accepted
    }
}
