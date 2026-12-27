package app.family.igguard

import android.app.ActivityManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Scores-only family mode (docs/superpowers/specs/2026-11-19-automatic-on-phone-scoring-design.md).
 *
 * Child phone: model file, mode state (parent policy, child consent, pause), an encrypted store of recent direct-thread
 * messages, batch scoring, and a content-free `scores_mode_report`. Parent phone: policy sender (in MainActivity.kt),
 * strict report reader and score tables (FamilyEvidence.kt). Message text never leaves the child's phone in this mode.
 */
internal object RiskLimits {
    /** Kept per chat until 14 days old. Older ones beyond it are dropped and the chat is reported as partly read. */
    const val MESSAGES = 600
    const val DAYS = 14L
    const val STALE_REPORT_MS = 72L * 3_600_000L
    const val FALLBACK_MS = 48L * 3_600_000L
    const val MAX_REPORT_ROWS = 200
    const val MAX_LABEL = 64
    /** Parent: report ids are kept this long (by arrival) to refuse replays. */
    const val REPLAY_KEEP_MS = 30L * 86_400_000L
    /** Parent: how far ahead of the parent's clock a report's send time may be. */
    const val REPORT_FUTURE_MS = 86_400_000L
    /** Parent: a report sent earlier than this before arrival is refused. With the future allowance it ends inside [REPLAY_KEEP_MS], so its id is still kept. */
    const val REPORT_HORIZON_MS = REPLAY_KEEP_MS - REPORT_FUTURE_MS
    /** Parent: a report's state still applies when sent up to this much before the stored one (clock correction, skew between phones). */
    const val STATE_ORDER_SLACK_MS = 5L * 60_000L
}

/** Parent copy of one conversation score. Rows come newest first. [score] is 0..100, or null with a [reviewReason]. */
/** [screenOnly]: every message came from the screen, so the phone cannot tell whether the chat is a group. */
data class RiskScoreRow(val accountLabel: String, val score: Double?, val reviewReason: String?, val scoredAt: Long, val tags: Set<String> = emptySet(), val screenOnly: Boolean = false)

/**
 * The child's last reported state. [model] is valid|missing|mismatch|unsupported_device|engine_unavailable, [consent] is none|accepted|withdrawn.
 * [stale] is true when no report has arrived for 72 hours.
 */
data class ScoresModeState(
    val policyId: String?, val model: String, val consent: String, val paused: Boolean, val pausedAt: Long?,
    val lastRun: Long?, val scoredCount: Int, val unknownThreads: Int, val sentAt: Long, val receivedAt: Long, val stale: Boolean,
    /** The child's analysis was actually able to run when it reported (false: agreed but not running, e.g. full capture not confirmed). */
    val active: Boolean = false,
    /** Chats with messages the child's phone did not analyse; 0 also from a child app that does not report it. */
    val partlyRead: Int = 0
)

/** How the child's chats reach the analysis: `capture` (notifications and screen, today's behaviour) or `upload` (the teen imports Instagram's own export). */
internal object ScoresMethod {
    const val CAPTURE = "capture"
    const val UPLOAD = "upload"
    fun valid(method: Any?) = method == CAPTURE || method == UPLOAD
}

/** What the parent last asked for. [method] is `capture` when the command carried none. */
data class ScoresModePolicy(val policyId: String, val enabled: Boolean, val sentAt: Long, val method: String = ScoresMethod.CAPTURE)

internal data class RiskReportRow(val thread: String, val label: String, val score: Double?, val reason: String?, val scoredAt: Long, val changed: Boolean = false, val tags: Set<String> = emptySet(), val screenOnly: Boolean = false, val sent: RiskReportRow? = null) {
    fun signature() = "$score|$reason|$scoredAt"
    /** [signature], and which marks went with the row: t its labels, s that it was read from the screen only. */
    fun signature(withTags: Boolean, asScreenOnly: Boolean) = signature() + "|" + (if (withTags) "t" else "") + (if (asScreenOnly) "s" else "")
    fun isSent(stored: String) = stored.split('|').take(3).joinToString("|") == signature()
    /** The row as it was last marked sent, read from the [stored] signature; null if it never was. Rows sent by earlier versions carry no marks: this row's own count. */
    fun asSent(stored: String, tags: List<Pair<Long, String>>): RiskReportRow? {
        val part = stored.removePrefix("!").split('|'); val at = part.getOrNull(2)?.toLongOrNull() ?: return null; val marks = part.getOrNull(3)
        return copy(score = part[0].toDoubleOrNull(), reason = part[1].takeIf { it != "null" }, scoredAt = at,
            tags = if (marks?.contains('t') == false) emptySet() else tags.filter { it.first <= at }.map { it.second }.toSet(), screenOnly = marks?.contains('s') ?: screenOnly)
    }
}

/** Child-side snapshot for the settings and status screens. */
internal data class RiskChildStatus(
    val modelState: String, val policyEnabled: Boolean, val consent: String, val paused: Boolean, val pausedAt: Long?,
    val active: Boolean, val lastRun: Long?, val scoredCount: Int, val needsReview: Int, val unknownThreads: Int, val pendingPolicy: Boolean,
    /** The method the parent asks for, and the one the child agreed to (null before any agreement). */
    val method: String = ScoresMethod.CAPTURE, val agreedMethod: String? = null,
    /** Chats with messages that were not analysed: for good, or left for the next run. */
    val partlyRead: Int = 0
)

internal enum class RiskImportResult { OK, WRONG_FILE, NOT_ENOUGH_SPACE, IO_ERROR, UNSUPPORTED_DEVICE }

internal enum class RiskModelState(val wire: String) {
    MISSING("missing"), INSTALLED("valid"), MISMATCH("mismatch"), UNSUPPORTED_DEVICE("unsupported_device"),
    /** The phone is supported but the analysis library could not be loaded (cleared by an app update). */
    ENGINE_UNAVAILABLE("engine_unavailable")
}

/** The model file under filesDir/risk. Only a file with the exact size and SHA-256 is ever kept. */
internal object RiskModelStore {
    internal data class Expectation(val bytes: Long, val sha256: String)
    /** Test hook: unit tests install a tiny file. Production never changes it. */
    @Volatile internal var expectation = Expectation(RiskModelSpec.FILE_BYTES, RiskModelSpec.FILE_SHA256)
    /** Test hook for the memory gate. */
    @Volatile internal var memoryProbe: (Context) -> Long = { ctx ->
        val info = ActivityManager.MemoryInfo()
        ctx.getSystemService(ActivityManager::class.java)?.getMemoryInfo(info)
        info.totalMem
    }
    /** Test hook for the CPU gate: the native library is built for arm64-v8a only. */
    @Volatile internal var abiProbe: () -> Boolean = { Build.SUPPORTED_ABIS.contains("arm64-v8a") }
    private const val NATIVE_UNAVAILABLE = "risk_native_unavailable_for"
    private val importing = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Phones sold as 6 GB report about 5.8 GB; measured on a 2018 phone with 5.8 GB, scoring peaked at about 1.7 GB of app memory and completed. */
    const val MIN_MEMORY_BYTES = 5L * 1024 * 1024 * 1024
    private const val SPACE_MARGIN = 32L * 1024 * 1024
    private const val VERIFY_FAILED = "risk_model_verify_failed"
    /** Times in a row that the file could not be read for its check. */
    private const val READ_FAILURES = "risk_model_read_failures"
    private const val MAX_READ_FAILURES = 3
    /** Set when a parent removed the model (password-gated): the included copy is then never installed on its own. */
    private const val REMOVED_BY_PARENT = "risk_model_removed_by_parent"
    /** The [installKey] of an app install whose automatic install of the included copy failed for good (wrong asset) or was cancelled. */
    private const val AUTO_BLOCKED = "risk_bundled_auto_blocked"
    /** Test hook: free space of the volume holding the model. */
    @Volatile internal var freeSpaceProbe: (File) -> Long = { it.usableSpace }
    /** Where a locally built package keeps the model (tools/package_with_model.py): assets/risk/<file name>. */
    fun bundledAssetPath() = "risk/${RiskModelSpec.FILE_NAME}"
    /** Test seam: how the installed file is opened for its check. */
    @Volatile internal var fileOpener: (File) -> InputStream = { it.inputStream() }
    /** Test hook: opens the included copy, or returns null when this app has none. */
    @Volatile internal var bundledOpener: (Context) -> InputStream? = { ctx ->
        try { ctx.applicationContext.assets.open(bundledAssetPath(), android.content.res.AssetManager.ACCESS_STREAMING) } catch (_: IOException) { null }
    }
    /** The app was packaged with the model: the asset exists. Opening it reads nothing. */
    fun bundledModelPresent(ctx: Context): Boolean = try { bundledOpener(ctx)?.use { true } ?: false } catch (_: IOException) { false } catch (_: RuntimeException) { false }
    /** Free space required before a copy starts: the model plus a margin. */
    fun spaceNeeded(bytes: Long = expectation.bytes): Long = bytes + SPACE_MARGIN
    fun freeSpace(ctx: Context): Long = freeSpaceProbe(ctx.applicationContext.filesDir)
    fun removedByParent(ctx: Context): Boolean = prefs(ctx).getBoolean(REMOVED_BY_PARENT, false)
    fun autoBlocked(ctx: Context): Boolean = prefs(ctx).getString(AUTO_BLOCKED, "") == installKey(ctx)
    fun blockAuto(ctx: Context) { prefs(ctx).edit().putString(AUTO_BLOCKED, installKey(ctx)).commit() }

    private fun prefs(ctx: Context) = LocalVault.preferences(ctx)
    /** Enough memory, an arm64 CPU, and a native library that has not failed to load in this app version. */
    fun supported(ctx: Context): Boolean = abiProbe() && memoryProbe(ctx.applicationContext) >= MIN_MEMORY_BYTES
    /** Identifies this installation of this build: a new version code or an app update gives a new key. */
    internal fun installKey(ctx: Context): String {
        val updated = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime } catch (_: Exception) { 0L }
        return "${BuildConfig.VERSION_CODE}:$updated"
    }
    fun engineUnavailable(ctx: Context): Boolean = prefs(ctx).getString(NATIVE_UNAVAILABLE, "") == installKey(ctx)
    /** The library is missing or cannot load: report engine_unavailable until the app is updated. */
    fun markNativeUnavailable(ctx: Context) { prefs(ctx).edit().putString(NATIVE_UNAVAILABLE, installKey(ctx)).commit() }
    /** Deletes a `.part` file left by an interrupted import (not while an import is running). */
    fun cleanStale(ctx: Context) {
        if (!importing.get()) File(directory(ctx), RiskModelSpec.FILE_NAME + ".part").delete()
    }
    fun directory(ctx: Context) = File(ctx.applicationContext.filesDir, "risk")
    fun file(ctx: Context) = File(directory(ctx), RiskModelSpec.FILE_NAME)

    fun state(ctx: Context): RiskModelState {
        if (!supported(ctx)) return RiskModelState.UNSUPPORTED_DEVICE
        if (engineUnavailable(ctx)) return RiskModelState.ENGINE_UNAVAILABLE
        val f = file(ctx)
        if (!f.isFile) return RiskModelState.MISSING
        return if (f.length() != expectation.bytes || prefs(ctx).getBoolean(VERIFY_FAILED, false)) RiskModelState.MISMATCH else RiskModelState.INSTALLED
    }

    /** Full re-hash. A failure is remembered so [state] reports a mismatch until a good file is imported. */
    fun verify(ctx: Context): Boolean {
        val f = file(ctx)
        val ok = try {
            f.isFile && fileOpener(f).use { RiskModelFile.sha256(it) }.let { (bytes, sha) -> bytes == expectation.bytes && sha == expectation.sha256 }
        } catch (_: IOException) {
            // A read can fail once for a passing reason: only repeated failures in a row count as a damaged file.
            val failures = prefs(ctx).getInt(READ_FAILURES, 0) + 1
            prefs(ctx).edit().putInt(READ_FAILURES, failures).putBoolean(VERIFY_FAILED, failures >= MAX_READ_FAILURES).commit()
            return false
        }
        prefs(ctx).edit().remove(READ_FAILURES).putBoolean(VERIFY_FAILED, !ok).commit()
        return ok
    }

    /** Imports from a stream the caller already holds (the file picker); see [installModel]. */
    fun importModel(
        ctx: Context, input: InputStream, onProgress: (Long) -> Unit = {},
        expectedBytes: Long = RiskModelSpec.FILE_BYTES, expectedSha: String = RiskModelSpec.FILE_SHA256
    ): RiskImportResult = installModel(ctx, { input }, onProgress, expectedBytes, expectedSha)

    /**
     * Streams the source to a `.part` file while hashing, and renames it only on an exact size and SHA-256 match. The source
     * is opened (and closed) here, after the space check, so nothing is opened when there is no room. Used by the file picker
     * and by the copy of the model included in the app. The `expected*` parameters exist for tests; production callers use the defaults.
     */
    fun installModel(
        ctx: Context, source: () -> InputStream, onProgress: (Long) -> Unit = {},
        expectedBytes: Long = RiskModelSpec.FILE_BYTES, expectedSha: String = RiskModelSpec.FILE_SHA256
    ): RiskImportResult {
        if (!supported(ctx)) return RiskImportResult.UNSUPPORTED_DEVICE
        val dir = directory(ctx)
        val part = File(dir, RiskModelSpec.FILE_NAME + ".part")
        var done = false
        importing.set(true)
        try {
            part.delete()   // a stale partial file must not count against the free space
            if (!dir.isDirectory && !dir.mkdirs()) return RiskImportResult.IO_ERROR
            if (freeSpaceProbe(dir) - SPACE_MARGIN < expectedBytes) return RiskImportResult.NOT_ENOUGH_SPACE
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(1 shl 16)
            var total = 0L
            source().use { input ->
                FileOutputStream(part).use { out ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > expectedBytes) return RiskImportResult.WRONG_FILE
                        digest.update(buffer, 0, n)
                        out.write(buffer, 0, n)
                        onProgress(total)
                    }
                    out.fd.sync()
                }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            if (total != expectedBytes || sha != expectedSha) return RiskImportResult.WRONG_FILE
            val target = file(ctx)
            if (!part.renameTo(target)) {
                target.delete()
                if (!part.renameTo(target)) return RiskImportResult.IO_ERROR
            }
            prefs(ctx).edit().remove(VERIFY_FAILED).remove(READ_FAILURES).remove(REMOVED_BY_PARENT).remove(AUTO_BLOCKED).commit()
            done = true
            return RiskImportResult.OK
        } catch (e: IOException) {
            return if (e.message?.contains("ENOSPC") == true || e.message?.contains("No space", true) == true) RiskImportResult.NOT_ENOUGH_SPACE else RiskImportResult.IO_ERROR
        } catch (_: RuntimeException) {
            return RiskImportResult.IO_ERROR
        } finally {
            if (!done) part.delete()
            importing.set(false)
        }
    }

    /** Deletes the file and wipes the scoring store. */
    fun remove(ctx: Context) {
        file(ctx).delete()
        File(directory(ctx), RiskModelSpec.FILE_NAME + ".part").delete()
        prefs(ctx).edit().remove(VERIFY_FAILED).putBoolean(REMOVED_BY_PARENT, true).commit()
        RiskLocal.wipeData(ctx)
    }
}

/** [UPLOAD]: the child agreed to manual upload, so nothing from Instagram's notifications or screen is stored, scored, forwarded or alerted on. */
internal enum class RiskCapture { NORMAL, CONTENT_FREE, ACTIVE, UPLOAD }

/**
 * Child-side mode state and the API the child screens use. Gating:
 * - contentFree: Terms accepted, child role, parent policy enabled, and the child has accepted (or withdrawn).
 *   From then on no message text is queued for the parent, until the parent's policy is switched off.
 * - active: contentFree + accepted + not paused + collection allowed + full capture + valid model on a supported phone.
 *   Only then is anything stored or scored.
 */
internal object RiskLocal {
    /** Bump when the consent wording changes: a child who agreed to older wording is asked again. */
    private const val WORDING_VERSION = "2026-12-25-scores-v5"
    private const val RECEIPT_PURPOSE = "scores_consent_receipt"
    private const val POLICY_ID = "scores_policy_id"
    private const val POLICY_ENABLED = "scores_policy_enabled"
    private const val POLICY_METHOD = "scores_policy_method"
    private const val PARENT_ACCEPTS_TAGS = "scores_parent_accepts_tags"
    private const val PARENT_ACCEPTS_SCREEN_ONLY = "scores_parent_accepts_screen_only"
    private const val PARENT_TEXT_FREE = "parent_text_free"
    private const val PARENT_ACCEPTS_PARTLY_READ = "scores_parent_accepts_partly_read"
    /** Child: the parent orders reports by their number. Stays on until the family ends, so that a report without one is always an older one. */
    private const val PARENT_ACCEPTS_ORDER = "scores_parent_accepts_order"
    private const val PAUSED_AT = "scores_paused_at_ms"
    private const val LAST_RUN = "scores_last_run_ms"
    private const val LAST_SCORED = "scores_last_scored"
    private const val LAST_REVIEW = "scores_last_review"
    private const val BASELINE = "scores_baseline_ms"
    private const val WIPE_PENDING = "scores_wipe_pending"
    private const val LAST_FAILURE = "scores_last_failure_ms"
    private const val CHANGE_NOTICE = "scores_change_notice"
    /** Set when the parent switches the mode off after the child had agreed to manual upload: capture stays off until the child agrees to it. */
    private const val CAPTURE_HELD = "scores_capture_held"
    /** The family ended while the child's agreement was in force ("off"), or while nothing may be read ("held"): the next pairing says so and holds again. */
    private const val ENDED_BY_PAIRING = "scores_ended_by_pairing"
    private const val RECONSENT_WIPED = "scores_reconsent_wiped"
    private const val RECONSENT_NOTICE_ID = 7006
    internal const val REPORT_DUE = "scores_report_due"
    private const val PARENT_POLICY_ID = "scores_parent_policy_id"
    private const val PARENT_POLICY_ENABLED = "scores_parent_policy_enabled"
    private const val PARENT_POLICY_METHOD = "scores_parent_policy_method"
    private const val PARENT_POLICY_AT = "scores_parent_policy_at_ms"
    private const val POLICY_REPOST = "scores_policy_repost_ms"
    /** Time of the last import of a whole Instagram .zip, nothing else about it. Wiped with the store. */
    private const val LAST_IMPORT = "scores_last_import_ms"
    private const val IMPORTED = "scores_imported"
    /** Child: when the parent's last request for a fresh export was shown, nothing else about it. Kept for the 20-hour limit until the store is wiped. */
    private const val IMPORT_REQUEST = "scores_import_request_ms"
    /** Child: that request's card was closed by the child's "OK" or a successful import. Wiped with the store. */
    private const val IMPORT_REQUEST_DONE = "scores_import_request_done"
    /** Child: a family key change deleted what was imported; cleared by the next import. */
    private const val IMPORT_LOST = "scores_import_lost"
    /** Parent: the policy id for which this app version has told the child what it can read ([PARENT_READS]). */
    private const val PARENT_FLAGS_SENT = "scores_parent_flags_sent"
    private const val PARENT_READS = "tags,partly_read,order"
    /** Parent: the policy id for which "your child needs to agree again" was already notified. */
    private const val PARENT_RECONSENT_TOLD = "scores_parent_reconsent_told"
    /** Parent: when this phone last sent such a request. */
    private const val PARENT_IMPORT_REQUEST = "scores_parent_import_request_ms"
    /** Everything the parent's side of the mode keeps in the settings; removed when the phone stops being a parent phone. */
    val PARENT_KEYS = listOf(PARENT_POLICY_ID, PARENT_POLICY_ENABLED, PARENT_POLICY_METHOD, PARENT_POLICY_AT, POLICY_REPOST, PARENT_FLAGS_SENT, PARENT_RECONSENT_TOLD, PARENT_IMPORT_REQUEST)
    const val REQUEST_PARENT_GAP_MS = 24L * 3_600_000L
    /** The child's own limit, so a modified parent build cannot nag. */
    const val REQUEST_CHILD_GAP_MS = 20L * 3_600_000L
    const val REMIND_AFTER_MS = 7L * 86_400_000L
    const val OPEN_UPLOAD_ACTION = "app.family.igguard.OPEN_UPLOAD"
    internal val messageReasons = setOf("stranger_message", "sexual_or_grooming_content", "flagged_contact_follow_up")

    private fun prefs(ctx: Context) = LocalVault.preferences(ctx)
    private fun receiptPrefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("ig_guard_scores_consent", Context.MODE_PRIVATE)

    // ---------------- gates ----------------
    fun policyId(ctx: Context): String = prefs(ctx).getString(POLICY_ID, "") ?: ""
    fun policyEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(POLICY_ENABLED, false) && policyId(ctx).isNotEmpty()
    /** The method the parent's current policy asks for. It takes effect only once the child has agreed to it: see [agreedMethod]. */
    fun parentAcceptsTags(ctx: Context): Boolean = prefs(ctx).getBoolean(PARENT_ACCEPTS_TAGS, false)
    fun parentAcceptsScreenOnly(ctx: Context): Boolean = prefs(ctx).getBoolean(PARENT_ACCEPTS_SCREEN_ONLY, false)
    fun parentAcceptsPartlyRead(ctx: Context): Boolean = prefs(ctx).getBoolean(PARENT_ACCEPTS_PARTLY_READ, false)
    fun parentAcceptsOrder(ctx: Context): Boolean = prefs(ctx).getBoolean(PARENT_ACCEPTS_ORDER, false)
    fun policyMethod(ctx: Context): String = prefs(ctx).getString(POLICY_METHOD, null)?.takeIf { ScoresMethod.valid(it) } ?: ScoresMethod.CAPTURE
    fun pausedAt(ctx: Context): Long = prefs(ctx).getLong(PAUSED_AT, 0L)
    fun paused(ctx: Context): Boolean = pausedAt(ctx) > 0

    private fun receipt(ctx: Context): JSONObject? {
        val sealed = receiptPrefs(ctx).getString("receipt", null) ?: return null
        return try { JSONObject(LocalVault.open(ctx.applicationContext, RECEIPT_PURPOSE, sealed, remember = true)) } catch (_: Exception) { null }
    }

    /**
     * none | accepted | withdrawn | reconsent. A receipt, once written, outlives new policy ids: the child stays content-free
     * (accepted or withdrawn) until a policy with enabled=false arrives and clears it. An unreadable receipt blocks
     * (reads as withdrawn), never as none.
     */
    fun consentState(ctx: Context): String {
        if (!receiptPrefs(ctx).contains("receipt")) return "none"
        val json = receipt(ctx) ?: return "withdrawn"
        if (json.optLong("withdrawn_at") > 0) return "withdrawn"
        // Agreement to older wording does not count ("reconsent"): ask again (pending), while alerts stay content-free in the meantime.
        return if (json.optString("version") == WORDING_VERSION) "accepted" else "reconsent"
    }

    /**
     * The method the child agreed to (a receipt without one means capture), or null with no readable receipt. This, not the parent's
     * latest request, is what the phone does: a method change waits for the child's agreement.
     */
    fun agreedMethod(ctx: Context): String? {
        val r = receipt(ctx) ?: return null
        return r.optString("method").takeIf { ScoresMethod.valid(it) } ?: ScoresMethod.CAPTURE
    }

    /** The child agreed and the parent has since asked for another method. */
    private fun methodChangePending(ctx: Context): Boolean = consentState(ctx) == "accepted" && agreedMethod(ctx) != policyMethod(ctx)

    /** The policy id this phone has answered: the receipt's while a method change is waiting for agreement, so the parent sees "waiting". */
    fun answeredPolicyId(ctx: Context): String = if (methodChangePending(ctx)) receipt(ctx)?.optString("policy_id").orEmpty() else policyId(ctx)

    /** Any receipt, whatever its wording version, keeps the phone content-free until the parent switches the mode off. */
    fun contentFree(ctx: Context): Boolean = AppConsent.hasAccepted(ctx) && GuardEngine.isChildMode(ctx) && policyEnabled(ctx) && receiptPrefs(ctx).contains("receipt")

    fun active(ctx: Context): Boolean =
        AppConsent.hasAccepted(ctx) && GuardEngine.isChildMode(ctx) && GuardEngine.collectionAllowed(ctx) && GuardEngine.monitoringNoticeAllowed(ctx) &&
            // Manual upload reads nothing from Instagram, so the confirmed two-way capture scope does not apply to it.
            (GuardEngine.fullCaptureEnabled(ctx) || agreedMethod(ctx) == ScoresMethod.UPLOAD) && policyEnabled(ctx) && consentState(ctx) == "accepted" && !paused(ctx) && RiskModelStore.state(ctx) == RiskModelState.INSTALLED

    /**
     * Old wording was agreed to, or the receipt is present but unreadable (the screens say the stored messages are gone): nothing may stay stored.
     * Wipes the store once, at the first chance, not at daily maintenance. The flag is cleared by the next agreement.
     */
    fun enforceWording(ctx: Context) {
        if (wipePending(ctx)) wipeData(ctx, tries = 1)   // an earlier deletion that failed, whatever the state is now
        val state = consentState(ctx)
        if ((state != "reconsent" && state != "withdrawn") || prefs(ctx).getBoolean(RECONSENT_WIPED, false)) return
        if (state == "withdrawn" && receipt(ctx) != null) return   // a readable withdrawal wiped the store itself
        wipeData(ctx)
        if (prefs(ctx).getBoolean(WIPE_PENDING, false)) return   // not deleted yet: tried again at the next chance, and nothing says otherwise
        prefs(ctx).edit().putBoolean(RECONSENT_WIPED, true).commit()
        // Once per wording: analysis stands still until the child decides, so it must not wait to be noticed.
        if (state == "reconsent" && pendingPolicy(ctx)) try { notifyChild(ctx, RECONSENT_NOTICE_ID, android.app.NotificationManager.IMPORTANCE_DEFAULT, ScoresChildCopy.RECONSENT_NOTICE_TITLE, ScoresChildCopy.RECONSENT_NOTICE_TEXT) } catch (_: RuntimeException) { /* The card in the app is the record. */ }
        changed(ctx)
    }

    fun captureMode(ctx: Context): RiskCapture {
        enforceWording(ctx)
        return captureModeNow(ctx)
    }
    internal fun captureModeNow(ctx: Context): RiskCapture =
        if (held(ctx)) RiskCapture.UPLOAD else if (!contentFree(ctx)) RiskCapture.NORMAL else if (readsNothing(ctx)) RiskCapture.UPLOAD
        else if (active(ctx)) RiskCapture.ACTIVE else RiskCapture.CONTENT_FREE

    /** The child agreed to manual upload and the mode is on: the notification listener and the screen service read nothing. */
    fun uploadOnly(ctx: Context): Boolean = held(ctx) || uploadMethodOn(ctx)

    /** The policy is on and reads nothing from Instagram (agreed upload, or an unreadable receipt). Only then is Notification access off no tampering; a mere hold is not. */
    fun uploadMethodOn(ctx: Context): Boolean = contentFree(ctx) && readsNothing(ctx)

    /** Capture is held off (behaves as the upload method) until the child agrees on the card; survives restarts, cleared by [resetFamily] and by a normal consent in [accept]. */
    private fun held(ctx: Context): Boolean = prefs(ctx).getBoolean(CAPTURE_HELD, false)
    /** The teen still has to answer whether reading may start again. The Play edition cannot read, so it never asks; its gate stays shut. */
    fun captureHeld(ctx: Context): Boolean = GuardEngine.captureServicesAvailable && held(ctx)
    fun releaseCaptureHold(ctx: Context) { prefs(ctx).edit().remove(CAPTURE_HELD).commit(); changed(ctx) }

    /** Only meaningful once [contentFree] holds, i.e. a receipt is present: no agreed method then means the receipt cannot be read, which must fail closed (read nothing) rather than re-enable capture. */
    private fun readsNothing(ctx: Context): Boolean = agreedMethod(ctx).let { it == null || it == ScoresMethod.UPLOAD }

    /** Alerts about a message or a contact, as opposed to the phone's own state. */
    fun aboutAContact(reason: String): Boolean = reason in messageReasons
    /** Reasons whose alert text is message content; in content-free mode their text is dropped. */
    fun scrubsText(ctx: Context, reason: String): Boolean = reason in messageReasons && (contentFree(ctx) || parentTextFree(ctx))
    /** Child: the parent phone said in a signed command that its edition takes no message text in. Holds until the family ends. */
    fun parentTextFree(ctx: Context): Boolean = prefs(ctx).getBoolean(PARENT_TEXT_FREE, false)
    fun setParentTextFree(ctx: Context) { prefs(ctx).edit().putBoolean(PARENT_TEXT_FREE, true).commit() }

    // ---------------- capture hooks (called from GuardEngine.captureMessages) ----------------
    /** The thread identity: the conversation label alone (no account, no kind), so every route to one conversation shares it. */
    fun threadLabel(r: JSONObject): String = threadLabel(r.optString("conversation_label"))
    private fun threadLabel(label: String): String = nameKey(label).ifEmpty { label.trim() }   // a name of only "@" is still a name
    /** The titles a conversation goes by. A notification without a message list may show "title: writer" as one text, for both the chat and the author. */
    fun groupTitles(conversation: String, author: String): List<String> = threadLabel(conversation).let { label ->
        listOf(label, if (label == nameKey(author)) label.lastIndexOfAny(charArrayOf(':', '\uFF1A')).let { if (it > 0) label.take(it).trim() else label } else label).filter { it.isNotEmpty() }.distinct()
    }
    private fun groupTitles(r: JSONObject) = groupTitles(r.optString("conversation_label"), r.optString("author"))
    /** Set aside as a group in the last 14 days, or said to be one at any time. Also when notifications call that name one-to-one: a screen does not tell the two chats apart, and the group's messages must not count in the private chat's score. */
    private fun knownGroup(db: FamilyEvidence, scope: String, r: JSONObject, now: Long) = groupTitles(r).any { db.isGroupTitle(it) || db.riskExcluded(scope, it, now) }
    private fun nameKey(name: String) = name.trim().removePrefix("@").lowercase(Locale.ROOT)

    private val background = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "Risk report").apply { isDaemon = true } }
    /** Test hook: waits for report work started after an exclusion. */
    internal fun awaitBackground() { background.submit {}.get() }

    /** Test hook: keeps the follow-up send from running so a test can look at the state between purge and resend. */
    @Volatile internal var deferFollowUp = false

    /**
     * After a thread was set aside as a group: inside the capture's own transaction every queued, undelivered scores report is
     * deleted (any of them may name the thread; one that waited through a key update only if it does) and a "report due" flag is persisted, so a stale report cannot be sent even if the
     * process dies; a fresh report follows on its own thread (it waits for the capture's lock) or at the next heartbeat or start.
     * A score already delivered to the parent stays there under the archive's normal deletion rules.
     */
    private fun afterExclusion(ctx: Context, db: FamilyEvidence, titles: List<String>, sender: String = "") {
        val app = ctx.applicationContext; val topic = GuardEngine.getChannelTopic(app)
        // An untitled group goes by its sender's name; in a report from before the key update that name is their private chat.
        RiskReporter.purgeQueued(app, topic, db) { d, event -> RiskReporter.names(app, topic, d, event, titles - nameKey(sender)) }
        prefs(app).edit().putBoolean(REPORT_DUE, true).commit()
        if (!deferFollowUp) background.execute { sendIfDue(app) }
    }

    /** Under the child's agreement, in the caller's transaction. An untitled group is titled by its sender's name: what a notification calls `direct` under that name is still kept. */
    fun setGroupAside(ctx: Context, db: FamilyEvidence, scope: String, titles: List<String>, now: Long, sender: String) {
        if (titles.count { db.excludeRiskThread(scope, it, now) } > 0) afterExclusion(ctx, db, titles, sender)
    }

    /** Sends the report that an exclusion or upgrade made due (the flag clears when it was queued). */
    fun sendIfDue(ctx: Context) {
        if (!prefs(ctx).getBoolean(REPORT_DUE, false)) return
        try { if (RiskReporter.send(ctx)) prefs(ctx).edit().remove(REPORT_DUE).commit() } catch (e: Exception) { Log.w("IGGuard", "Scores report failed: ${e.javaClass.simpleName}") }
    }

    /**
     * Marks the record seen; keeps it when [store]. True when the record is new. Never lets a store failure lose the alert.
     * While the child's agreement is current (also when paused) the thread's kind and incoming authors are tracked by blind index
     * only, no text: kind `group` sets the thread aside; kind `unknown` (screen reads, whose incoming messages carry no author)
     * is one-to-one until a second distinct incoming author shows; kind `direct` is one-to-one. A thread is identified by its
     * label alone, so a group seen by notification is also set aside when the same title is read from the screen. A group with the
     * title of a one-to-one chat does not end that chat's analysis: what a notification calls `direct` is always kept.
     */
    fun captureContentFree(ctx: Context, db: FamilyEvidence, scope: String, r: JSONObject, store: Boolean, now: Long): Boolean {
        if (!db.markCaptured(scope, r.getString("event_id"))) return false
        try {
            if (consentState(ctx) != "accepted") return true
            val label = threadLabel(r)
            if (label.isEmpty()) return true
            val kind = r.optString("conversation_kind", "unknown")
            val direction = r.optString("direction")
            if (kind == "group") {
                setGroupAside(ctx, db, scope, groupTitles(r), now, r.optString("author"))
                return true
            }
            // Only group and unknown records keep a marker alive; a direct record never does, so a wrong marker can lapse.
            if (kind == "direct") db.noteRiskDirect(scope, label, now)
            else if (knownGroup(db, scope, r, now)) { db.noteRiskUnknown(scope, label, now); return true }
            if (kind == "unknown" && direction == "incoming") {
                val author = nameKey(r.optString("author"))
                // The child's own handle is not "another person".
                if (author.isNotEmpty() && !GuardEngine.isChildSelfHandle(ctx, author) && db.noteRiskAuthor(scope, label, author, now) > 1) {
                    if (db.excludeRiskThread(scope, label, now)) afterExclusion(ctx, db, listOf(label))
                    return true
                }
            }
            if (store && direction in setOf("incoming", "outgoing")) db.storeRiskMessage(scope, r.getString("event_id"), label,
                r.optString("conversation_label"), direction, r.getString("text").replace("\u0000", ""), r.optLong("ts_ms"),
                if (r.has("screen_anchor_ms")) r.getLong("screen_anchor_ms") else r.optLong("ts_ms"),
                if (r.has("screen_order")) r.getLong("screen_order") else r.optLong("capture_order"), now, r.optString("capture_source"))
        } catch (_: Exception) { Log.w("IGGuard", "Scoring store could not keep a message") }
        return true
    }

    val GROUP_NAME get() = L("群組聊天 · group chat", "group chat")

    /** Child, alerts only: whom an alert about the open chat names. A screen does not show whether a chat is a group; in scores-only mode its header goes out only when a notification said it is one-to-one. */
    fun screenAlertName(ctx: Context, header: String): String {
        if (!contentFree(ctx)) return header
        val scope = GuardEngine.getChannelTopic(ctx); val now = System.currentTimeMillis()
        return FamilyEvidence(ctx).use { db ->
            val name = nameKey(header); val direct = db.riskDirect(scope, name, now); val group = db.isGroupTitle(name) || db.riskExcluded(scope, name, now)
            if (direct && !group) header else if (group && !direct) GROUP_NAME else UNCONFIRMED_NAME
        }
    }
    val UNCONFIRMED_NAME get() = L("未能確認的聊天 · unconfirmed chat", "unconfirmed chat")

    /**
     * Whom a content-free alert names: the person who wrote, when known, else the chat. Never the title of a known group: members
     * choose it, it can name other people, and the parent would read it as one account.
     */
    internal fun alertName(ctx: Context, db: FamilyEvidence, scope: String, r: JSONObject, agreed: Boolean): String {
        val kind = r.optString("conversation_kind", "unknown"); val now = System.currentTimeMillis()
        val group = kind == "group" || kind != "direct" && knownGroup(db, scope, r, now)
        val author = r.optString("author").trim()
        // The writer's name is part of the current agreement. An author that holds the title came from the notification's own title.
        if (agreed && r.optString("direction") == "incoming" && nameKey(author).isNotEmpty() && !GuardEngine.isChildSelfHandle(ctx, nameKey(author)) &&
            !(group && groupTitles(r).any { it in nameKey(author) })) return author
        // A private chat goes by the same name: which of the two is open on the screen is not known.
        val direct = db.riskDirect(scope, threadLabel(r), now)
        // A screen does not show whether a chat is a group: its header goes out only when a notification said it is one-to-one, as in [screenAlertName].
        val unclear = kind == "unknown" && r.optString("source_context") == "visible_dm" && !direct
        return if (group && kind != "group" && direct || !group && unclear) UNCONFIRMED_NAME else if (group) GROUP_NAME else r.optString("conversation_label").ifBlank { "unknown" }
    }

    /**
     * Sends a category-only alert (no text) for each record, under the name [alertName] gave it; the text is also dropped inside sendAlertFromChild. It says which side
     * wrote the message, so the other person is not taken for the writer of the child's words; only under the agreement that says so.
     */
    fun sendContentFreeAlerts(ctx: Context, records: List<Pair<JSONObject, String>>, session: Triple<String, String, Int>?) {
        if (records.isEmpty()) return
        val agreed = consentState(ctx) == "accepted"
        for ((r, name) in records) GuardEngine.sendAlertFromChild(ctx, r.getString("reason"), name, "",
            bypassDedupe = true, fromNotification = r.optString("capture_source") == "notification", expectedSession = session,
            extra = JSONObject().apply {
                r.optString("direction").takeIf { agreed && it in setOf("incoming", "outgoing") }?.let { put("direction", it) }
                if (r.optBoolean("plain_notification")) put("plain_notification", true)
            })
    }

    // ---------------- wipes ----------------
    /**
     * Empties the message store, results and unknown-thread counters. Scores reports already queued are kept: they hold
     * no message text and the parent has not received them yet; only [resetFamily] deletes them. A failed wipe leaves a
     * persisted flag that the daily maintenance retries.
     */
    fun wipeData(ctx: Context, tries: Int = 8) {
        prefs(ctx).edit().putBoolean(WIPE_PENDING, true).commit()
        wipeStore(ctx, tries)
    }

    /** Another thread can hold the database for a moment: wait briefly on a lock before leaving it to the daily retry. */
    private fun retrying(what: String, tries: Int = 8, step: () -> Unit) {
        for (attempt in 1..tries) {
            try { step(); return }
            catch (e: android.database.sqlite.SQLiteDatabaseLockedException) {
                if (attempt == tries) Log.w("IGGuard", "Scoring $what wipe failed: database stayed locked") else Thread.sleep(40L * attempt)
            } catch (e: Exception) { Log.w("IGGuard", "Scoring $what wipe failed: ${e.javaClass.simpleName}"); return }
        }
    }

    /** Store and results only: queued reports (such as the "model is valid" state) are left alone. */
    fun wipePending(ctx: Context): Boolean = prefs(ctx).getBoolean(WIPE_PENDING, false)
    private fun wipeStore(ctx: Context, tries: Int = 8) = retrying("store", tries) {
        FamilyEvidence(ctx).use { it.wipeRisk() }
        prefs(ctx).edit().remove(LAST_SCORED).remove(LAST_REVIEW).remove(LAST_IMPORT).remove(IMPORTED).remove(IMPORT_REQUEST).remove(IMPORT_REQUEST_DONE).remove(WIPE_PENDING).remove(RiskBatch.IN_FLIGHT).remove(RiskBatch.IN_FLIGHT_SUSPECT).remove(RiskBatch.THREW_ONCE).remove(RiskReporter.TOLD).commit()
    }

    /** Leaving the child role, a new family, or a remote reset: data plus all mode state and the consent receipt. */
    fun resetFamily(ctx: Context) {
        // Not contentFree(): the child role may already be gone here. A second reset finds nothing in force and keeps the first mark.
        val agreed = policyEnabled(ctx) && receiptPrefs(ctx).contains("receipt")
        val ended = if (held(ctx) || agreed && readsNothing(ctx)) "held" else if (agreed) "off" else null
        if (ended != null) prefs(ctx).edit().putString(ENDED_BY_PAIRING, ended).commit()
        wipeData(ctx)
        if (GuardEngine.isChildMode(ctx)) GuardEngine.skipMissedNotifications(ctx)   // nothing that arrived before goes to another family
        // The family ended: its queued reports could never be delivered. The chat text is already gone, so a failure here leaves nothing private behind.
        retrying("report") { RiskReporter.purgeQueued(ctx, GuardEngine.getChannelTopic(ctx)) }
        retrying("sent log") { FamilyEvidence(ctx).use { it.clearSentLog(GuardEngine.getChannelTopic(ctx)) } }
        prefs(ctx).edit().remove(POLICY_ID).remove(POLICY_ENABLED).remove(POLICY_METHOD).remove(PARENT_ACCEPTS_TAGS).remove(PARENT_ACCEPTS_PARTLY_READ).remove(PARENT_ACCEPTS_SCREEN_ONLY).remove(PARENT_ACCEPTS_ORDER).remove(PARENT_TEXT_FREE).remove(PAUSED_AT).remove(LAST_RUN).remove(BASELINE)
            .remove(PARENT_POLICY_ID).remove(PARENT_POLICY_ENABLED).remove(PARENT_POLICY_METHOD).remove(PARENT_POLICY_AT).remove(CHANGE_NOTICE).remove(CAPTURE_HELD).remove(POLICY_REPOST).remove(PARENT_IMPORT_REQUEST).remove(IMPORT_LOST).remove(PARENT_FLAGS_SENT).remove(PARENT_RECONSENT_TOLD)
            .remove(RiskReporter.LAST_REPORT).commit()   // the next family is told the state at once
        receiptPrefs(ctx).edit().clear().commit()
        try { RiskScoringSchedule.sync(ctx) } catch (_: RuntimeException) {}
    }

    /**
     * Daily safety net: the store survives only while the mode is on and the child has agreed. A failed earlier wipe is
     * retried in full; otherwise only the store is emptied and queued reports are never purged here.
     */
    fun maintain(ctx: Context) {
        if (prefs(ctx).getBoolean(WIPE_PENDING, false)) wipeData(ctx)
        else if (!GuardEngine.isChildMode(ctx) || !policyEnabled(ctx) || consentState(ctx) != "accepted") wipeStore(ctx)
    }

    // ---------------- child actions ----------------
    fun modelState(ctx: Context): RiskModelState = RiskModelStore.state(ctx)
    fun importModel(ctx: Context, input: InputStream, onProgress: (Long) -> Unit = {}): RiskImportResult =
        RiskModelStore.importModel(ctx, input, onProgress).also { if (it == RiskImportResult.OK) changed(ctx) }
    /** Copies the model included in the app (see [RiskModelStore.bundledOpener]) with the same checks as [importModel]. No password: the copy is pinned by size and hash. */
    fun installBundledModel(ctx: Context, source: () -> InputStream, onProgress: (Long) -> Unit = {}): RiskImportResult {
        // A damaged file is of no use and would take the room the new copy needs.
        if (RiskModelStore.state(ctx) == RiskModelState.MISMATCH) RiskModelStore.file(ctx).delete()
        return RiskModelStore.installModel(ctx, source, onProgress, RiskModelStore.expectation.bytes, RiskModelStore.expectation.sha256).also { if (it == RiskImportResult.OK) changed(ctx) }
    }
    /** Parent-password gated by the caller. Afterwards the included copy is not installed again until a parent asks. */
    fun removeModel(ctx: Context) { RiskModelStore.remove(ctx); changed(ctx) }

    /**
     * The consent page is due: the policy is on and the child has not agreed to it, either never, or withdrew and the
     * parent has since switched the mode on again (a new policy id). Meanwhile alerts stay content-free after a withdrawal.
     */
    fun pendingPolicy(ctx: Context): Boolean {
        if (!AppConsent.hasAccepted(ctx) || !GuardEngine.isChildMode(ctx) || !policyEnabled(ctx)) return false
        return when (consentState(ctx)) {
            "none", "reconsent" -> true
            "withdrawn" -> receipt(ctx)?.let { it.optString("policy_id") != policyId(ctx) } ?: false
            else -> methodChangePending(ctx)
        }
    }

    /**
     * A signed parent policy arrived (called from processIncomingRelayLine). Only a policy with enabled=false ends
     * content-free mode: it deletes the store, the pause and the consent receipt. A new id while enabled keeps an
     * accepted consent (no gap); after a withdrawal it makes [pendingPolicy] true again.
     */
    fun receivePolicy(ctx: Context, id: String, enabled: Boolean, method: String = ScoresMethod.CAPTURE, acceptsTags: Boolean = false, acceptsPartlyRead: Boolean = false, acceptsScreenOnly: Boolean = false, acceptsOrder: Boolean = false) {
        require(ScoresMethod.valid(method))
        val readsMore = acceptsTags && !parentAcceptsTags(ctx) || acceptsPartlyRead && !parentAcceptsPartlyRead(ctx) || acceptsScreenOnly && !parentAcceptsScreenOnly(ctx) || acceptsOrder && !parentAcceptsOrder(ctx)
        prefs(ctx).edit().putBoolean(PARENT_ACCEPTS_TAGS, acceptsTags).putBoolean(PARENT_ACCEPTS_PARTLY_READ, acceptsPartlyRead).putBoolean(PARENT_ACCEPTS_SCREEN_ONLY, acceptsScreenOnly).putBoolean(PARENT_ACCEPTS_ORDER, acceptsOrder || parentAcceptsOrder(ctx)).commit()
        val wasEnabled = prefs(ctx).getBoolean(POLICY_ENABLED, false)
        // An updated parent phone can read more than it could when the scores were sent: send them again, now complete.
        if (readsMore) FamilyEvidence(ctx).use { it.resetRiskSent(GuardEngine.getChannelTopic(ctx)) }
        if (policyId(ctx) == id && wasEnabled == enabled) { if (readsMore && enabled) changed(ctx); return }
        val editor = prefs(ctx).edit().putString(POLICY_ID, id).putBoolean(POLICY_ENABLED, enabled).putString(POLICY_METHOD, method)
        // Manual upload was agreed: switching the mode off must not hand Instagram back to capture without the child agreeing (read before the receipt is cleared).
        // A receipt that is present but unreadable (agreedMethod is null) counts as upload: only a readable capture receipt, or no receipt, releases capture.
        val hold = !enabled && receiptPrefs(ctx).contains("receipt") && agreedMethod(ctx) != ScoresMethod.CAPTURE
        if (hold) editor.putBoolean(CAPTURE_HELD, true)
        if (!enabled) {
            // A two-way confirmation given on the scores-only sheet never covered message text: the normal sheet has to ask again.
            if (!prefs(ctx).getBoolean(GuardEngine.CAPTURE_ACK_TEXT, false)) editor.remove("capture_local_ack_id")
            editor.remove(PAUSED_AT).commit()
            receiptPrefs(ctx).edit().clear().commit()
            wipeData(ctx)
            if (wasEnabled) {
                prefs(ctx).edit().putString(CHANGE_NOTICE, "off").commit()
                postSwitchOffNotice(ctx, hold || captureHeld(ctx))
            }
        } else editor.commit()
        changed(ctx)
    }

    /**
     * Child: called when a new pairing is stored. An agreement that ended with the old pairing ends as openly as when the parent
     * switches the mode off. The new parent phone gets the state at once: it can switch the mode on only when it knows it.
     */
    fun applyEndedByPairing(ctx: Context) {
        val ended = prefs(ctx).getString(ENDED_BY_PAIRING, null) ?: return dailyReport(ctx)
        val editor = prefs(ctx).edit().remove(ENDED_BY_PAIRING).putString(CHANGE_NOTICE, "off")
        if (ended == "held") editor.putBoolean(CAPTURE_HELD, true)
        editor.commit()
        postSwitchOffNotice(ctx, ended == "held", newPairing = true)
        changed(ctx)
    }

    /** "on" after the child agreed, "off" after the parent switched the mode off, until [acknowledgeChangeNotice]. */
    fun pendingChangeNotice(ctx: Context): String? = prefs(ctx).getString(CHANGE_NOTICE, null)?.takeIf { it == "on" || it == "off" }
    fun acknowledgeChangeNotice(ctx: Context) { prefs(ctx).edit().remove(CHANGE_NOTICE).commit() }

    /** One notification at the moment the parent's switch-off applies, on the monitoring-disclosure channel. */
    private fun postSwitchOffNotice(ctx: Context, held: Boolean, newPairing: Boolean = false) {
        try {
            val manager = ctx.getSystemService(android.app.NotificationManager::class.java) ?: return
            manager.createNotificationChannel(android.app.NotificationChannel("child_disclosure", L("子女模式監察提示", "Child mode monitoring notice"), android.app.NotificationManager.IMPORTANCE_LOW))
            if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED) return
            val open = android.app.PendingIntent.getActivity(ctx, 7002, Intent(ctx, MainActivity::class.java), android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
            val text = if (!GuardEngine.captureServicesAvailable) ScoresChildCopy.changeOffPlay(wipePending(ctx)) else if (held) L("你之前選擇手動上載，Convoy 不會讀取 Instagram 的通知或對話畫面，除非你在 App 內同意。\nYou chose manual upload, so Convoy reads no Instagram notifications or conversation screens unless you agree in the app.", "You chose manual upload, so Convoy reads no Instagram notifications or conversation screens unless you agree in the app.")
                else L("先前的模式再次適用：如已啟用完整擷取，訊息會再傳送給家長。\nThe earlier mode applies again: if full capture is on, messages are sent to your parent again.", "The earlier mode applies again: if full capture is on, messages are sent to your parent again.")
            val notice = android.app.Notification.Builder(ctx, "child_disclosure").setSmallIcon(GuardEngine.notificationIcon(ctx)).setColor(GuardEngine.NOTIFICATION_COLOR)
                .setContentTitle(if (newPairing) L("Convoy · 重新配對後，「只傳分數」模式已結束", "Convoy · Scores-only mode ended with the new pairing") else L("Convoy · 家長已關閉「只傳分數」模式", "Convoy · Your parent turned off scores-only mode"))
                .setContentText(text.replace("\n", " "))
                .setStyle(android.app.Notification.BigTextStyle().bigText(text))
                .setContentIntent(open).setAutoCancel(true).build()
            manager.notify(7002, notice)
        } catch (_: RuntimeException) { /* The notice is best effort; the persisted change flag is the record. */ }
    }

    /** Only a [whole] .zip is a fresh import: after a single message file the reminder and the parent's request stay. */
    fun recordImport(ctx: Context, now: Long = System.currentTimeMillis(), whole: Boolean = true) {
        val editor = prefs(ctx).edit().putBoolean(IMPORTED, true)
        if (whole) editor.putLong(LAST_IMPORT, now).putBoolean(IMPORT_REQUEST_DONE, true).remove(IMPORT_LOST)
        editor.commit()
    }
    /** Something was imported, a single file too, since the store was last wiped. */
    fun hasImported(ctx: Context): Boolean = prefs(ctx).getBoolean(IMPORTED, false) || lastImport(ctx) > 0
    /** Child: a family key update, which deletes the store, means that the child must import again. */
    fun keyChangeLosesImport(ctx: Context): Boolean = hasImported(ctx) && uploadMethodOn(ctx) && consentState(ctx) == "accepted"
    /** Before the deletion: afterwards an interruption would leave nothing that tells an import was there. */
    fun noteImportLost(ctx: Context) {
        check(prefs(ctx).edit().putBoolean(IMPORT_LOST, true).commit())
        InstagramImport.last = null
    }
    fun tellImportLost(ctx: Context) {
        try { notifyUpload(ctx, ScoresChildCopy.KEY_CHANGED_TITLE, ScoresChildCopy.KEY_CHANGED_TEXT) } catch (_: RuntimeException) { /* The card is the record; the notice is best effort. */ }
    }
    fun importLost(ctx: Context): Boolean = prefs(ctx).getBoolean(IMPORT_LOST, false)
    fun lastImport(ctx: Context): Long = prefs(ctx).getLong(LAST_IMPORT, 0L)

    /** Upload agreed and analysis on (not paused, not withdrawn), and no import of a whole .zip for 7 days (counted from the agreement if none yet). */
    fun importReminderDue(ctx: Context, now: Long = System.currentTimeMillis()): Boolean {
        if (!InstagramImport.allowed(ctx)) return false
        val since = lastImport(ctx).takeIf { it > 0 } ?: prefs(ctx).getLong(BASELINE, 0L)
        return since > 0 && now - since > REMIND_AFTER_MS
    }

    /** Called from the daily maintenance job, so at most once a day. Content-free; posted only where notifications are already allowed. */
    fun remindImportIfDue(ctx: Context, now: Long = System.currentTimeMillis()) {
        try { if (importReminderDue(ctx, now)) notifyUpload(ctx, ScoresChildCopy.REMINDER_TITLE, ScoresChildCopy.REMINDER_TEXT) }
        catch (_: RuntimeException) { /* A reminder is best effort. */ }
    }

    /** The weekly reminder, the parent's request and "import again" share id 7003, so a newer one replaces the older. */
    private fun notifyUpload(ctx: Context, title: String, text: String) = notifyChild(ctx, 7003, android.app.NotificationManager.IMPORTANCE_LOW, title, text)

    /** One content-free notice that opens the analysis cards, where the child agrees or imports. */
    private fun notifyChild(ctx: Context, id: Int, importance: Int, title: String, text: String) {
        val manager = ctx.getSystemService(android.app.NotificationManager::class.java) ?: return
        val channel = if (importance == android.app.NotificationManager.IMPORTANCE_LOW) "child_disclosure" else "child_scores_agreement"
        manager.createNotificationChannel(android.app.NotificationChannel(channel, if (channel == "child_disclosure") L("子女模式監察提示", "Child mode monitoring notice") else L("AI 風險分析需要你的決定 · AI risk analysis needs your decision", "AI risk analysis needs your decision"), importance))
        if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val open = android.app.PendingIntent.getActivity(ctx, id, Intent(ctx, MainActivity::class.java).setAction(OPEN_UPLOAD_ACTION), android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
        val notice = android.app.Notification.Builder(ctx, channel).setSmallIcon(GuardEngine.notificationIcon(ctx)).setColor(GuardEngine.NOTIFICATION_COLOR)
            .setContentTitle(title)
            .setContentText(text.replace("\n", " "))
            .setStyle(android.app.Notification.BigTextStyle().bigText(text))
            .setContentIntent(open).setAutoCancel(true).build()
        manager.notify(id, notice)
    }

    fun importRequestAt(ctx: Context): Long = prefs(ctx).getLong(IMPORT_REQUEST, 0L)
    /** The card shows until it is closed (OK or a successful import), and only while an import could actually run. */
    fun importRequestPending(ctx: Context): Boolean =
        importRequestAt(ctx) > 0 && !prefs(ctx).getBoolean(IMPORT_REQUEST_DONE, false) && InstagramImport.allowed(ctx)

    /**
     * A signed "import_request" from the parent (processIncomingRelayLine, under the session lock). Only the child role, and only
     * while an import is allowed (upload agreed, analysis on, not paused, not withdrawn); within 20 hours of the last one shown it is
     * ignored, also after the child's "OK" or an import. Otherwise nothing is stored or shown. Only the time (and whether its card
     * was closed) is kept; nothing is sent back to the parent.
     */
    fun receiveImportRequest(ctx: Context, now: Long = System.currentTimeMillis()): Boolean {
        if (!GuardEngine.isChildMode(ctx) || !InstagramImport.allowed(ctx)) return false
        val last = importRequestAt(ctx)
        // A last time ahead of the clock also counts as recent: when in doubt, do not show it again.
        if (last > 0 && now - last < REQUEST_CHILD_GAP_MS) return false
        if (!prefs(ctx).edit().putLong(IMPORT_REQUEST, now).remove(IMPORT_REQUEST_DONE).commit()) return false
        try { notifyUpload(ctx, ScoresChildCopy.REQUEST_TITLE, ScoresChildCopy.REQUEST_TEXT) } catch (_: RuntimeException) { /* The card is the record; the notice is best effort. */ }
        try { ctx.sendBroadcast(Intent(GuardEngine.ACTION_UI_REFRESH).setPackage(ctx.packageName)) } catch (_: RuntimeException) {}
        return true
    }
    /** The child's "OK" on the card. Closes the card only: the time stays, so the 20-hour limit still holds. Nothing is sent to the parent. */
    fun dismissImportRequest(ctx: Context): Boolean = prefs(ctx).edit().putBoolean(IMPORT_REQUEST_DONE, true).commit()

    fun discardTextPending(ctx: Context) {
        val token = GuardEngine.getOrCreateFamilyToken(ctx)
        FamilyEvidence(ctx).use { db -> db.discardPendingMatching(GuardEngine.getChannelTopic(ctx)) { wire -> carriesText(token, wire) } }
    }

    private fun carriesText(token: String, wire: String): Boolean {
        val outer = GuardEngine.decryptPayload(token, wire) ?: return true
        val json = (outer.opt("child_signed") as? String)?.let { try { JSONObject(it) } catch (_: Exception) { return true } } ?: outer
        return when (json.optString("type")) {
            "captured_message", "alert_fragment" -> true
            "alert" -> !json.optBoolean("relay_control") && json.optString("reason") in messageReasons && json.optString("text").isNotEmpty()
            else -> false
        }
    }

    /**
     * The child agrees to the policy [shownPolicyId] and method [shownMethod] the consent page showed; false (nothing written) if either is no longer the pending one. Queued records that carry message text are discarded so none reaches the parent.
     * Runs under the session lock on the caller's thread: a few small SQLite statements, one sealed preference and a
     * locally queued report (no network I/O), so it is short enough for a button handler; the return value is synchronous.
     */
    fun accept(ctx: Context, shownPolicyId: String, shownMethod: String): Boolean = GuardEngine.withSessionLock {
        if (!pendingPolicy(ctx)) return@withSessionLock false
        enforceWording(ctx)   // nothing kept under older wording is carried into the new agreement
        // The child agrees to what the page showed: a policy or method that changed since is not agreed to.
        if (policyId(ctx) != shownPolicyId || policyMethod(ctx) != shownMethod) return@withSessionLock false
        val now = System.currentTimeMillis()
        val method = policyMethod(ctx)
        // Text kept for the earlier method must not mix with the new one's: a method change deletes it (queued score reports stay).
        if (prefs(ctx).getBoolean(WIPE_PENDING, false) || agreedMethod(ctx)?.let { it != method } == true) {
            wipeData(ctx)
            if (prefs(ctx).getBoolean(WIPE_PENDING, false)) return@withSessionLock false   // no new agreement over text that should be gone
        }
        val receipt = JSONObject().put("version", WORDING_VERSION).put("policy_id", policyId(ctx)).put("method", method).put("accepted_at", now).put("withdrawn_at", 0L)
        LocalVault.preferences(ctx)
        if (!receiptPrefs(ctx).edit().putString("receipt", LocalVault.seal(ctx, RECEIPT_PURPOSE, receipt.toString())).commit()) return@withSessionLock false
        // Only queued records that can carry message text go; tamper, unlock, pairing, heartbeat and control records stay.
        discardTextPending(ctx)
        prefs(ctx).edit().putString(CHANGE_NOTICE, "on").remove(RECONSENT_WIPED).remove(CAPTURE_HELD).commit()
        prefs(ctx).edit().remove(PAUSED_AT).putLong(BASELINE, now).commit()
        ctx.getSystemService(android.app.NotificationManager::class.java)?.cancel(RECONSENT_NOTICE_ID)
        changed(ctx)
        true
    }

    /** Deletes the stored chat text (queued score reports stay) and tells the parent. Alerts stay text-free until the parent switches the mode off. */
    fun withdraw(ctx: Context): Boolean = GuardEngine.withSessionLock {
        if (consentState(ctx) != "accepted" && consentState(ctx) != "reconsent") return@withSessionLock false
        val sealed = receiptPrefs(ctx).getString("receipt", null) ?: return@withSessionLock false
        val receipt = JSONObject(LocalVault.open(ctx, RECEIPT_PURPOSE, sealed)).put("withdrawn_at", System.currentTimeMillis())
        if (!receiptPrefs(ctx).edit().putString("receipt", LocalVault.seal(ctx, RECEIPT_PURPOSE, receipt.toString())).commit()) return@withSessionLock false
        prefs(ctx).edit().remove(PAUSED_AT).commit()
        wipeData(ctx)
        changed(ctx)
        true
    }

    /** Takes effect at once: no more storing or scoring. A scorer call already running cannot be interrupted; its result is discarded. */
    fun pause(ctx: Context): Boolean = GuardEngine.withSessionLock {
        if (consentState(ctx) != "accepted" || paused(ctx)) return@withSessionLock false
        prefs(ctx).edit().putLong(PAUSED_AT, System.currentTimeMillis()).commit()
        changed(ctx)
        true
    }

    fun resume(ctx: Context): Boolean = GuardEngine.withSessionLock {
        if (consentState(ctx) != "accepted" || !paused(ctx)) return@withSessionLock false
        prefs(ctx).edit().remove(PAUSED_AT).commit()
        changed(ctx)
        true
    }

    fun status(ctx: Context): RiskChildStatus {
        val scope = GuardEngine.getChannelTopic(ctx)
        val (unknown, review, partly) = try {
            FamilyEvidence(ctx).use { db ->
                val now = System.currentTimeMillis()
                Triple(db.riskUnknownCount(scope, now), db.riskReportRows(scope, now).count { it.score == null }, db.riskPartialCount(scope, now))
            }
        } catch (_: Exception) { Triple(0, 0, 0) }
        val last = prefs(ctx).getLong(LAST_RUN, 0L)
        return RiskChildStatus(RiskModelStore.state(ctx).wire, policyEnabled(ctx), consentState(ctx), paused(ctx), pausedAt(ctx).takeIf { it > 0 },
            active(ctx), last.takeIf { it > 0 }, prefs(ctx).getInt(LAST_SCORED, 0), review, unknown, pendingPolicy(ctx), policyMethod(ctx), agreedMethod(ctx), partly)
    }

    fun lastRun(ctx: Context): Long = prefs(ctx).getLong(LAST_RUN, 0L)
    /** The time the 48-hour charging-only fallback counts from: the last completed run, else when the child agreed. */
    fun runBaseline(ctx: Context): Long = lastRun(ctx).takeIf { it > 0 } ?: prefs(ctx).getLong(BASELINE, 0L).takeIf { it > 0 } ?: System.currentTimeMillis()
    fun recordRun(ctx: Context, scored: Int, now: Long = System.currentTimeMillis()) {
        prefs(ctx).edit().putLong(LAST_RUN, now).putInt(LAST_SCORED, scored).commit()
    }
    fun scoredCount(ctx: Context): Int = prefs(ctx).getInt(LAST_SCORED, 0)
    /** A run that could not start or finish: the fallback job waits at least six hours before trying again. */
    fun recordFailure(ctx: Context, now: Long = System.currentTimeMillis()) { prefs(ctx).edit().putLong(LAST_FAILURE, now).commit() }
    fun lastFailure(ctx: Context): Long = prefs(ctx).getLong(LAST_FAILURE, 0L)

    /** A state change the parent must hear about, and the job schedule may need to follow. Never throws. */
    fun changed(ctx: Context) {
        try { RiskScoringSchedule.sync(ctx) } catch (_: RuntimeException) { Log.w("IGGuard", "Scoring job could not be scheduled") }
        try { RiskReporter.send(ctx) } catch (e: Exception) { Log.w("IGGuard", "Scores report failed: ${e.javaClass.simpleName}") }
        try { GuardEngine.refreshMonitoringDisclosure(ctx) } catch (_: RuntimeException) {}
        try { ctx.sendBroadcast(Intent(GuardEngine.ACTION_UI_REFRESH).setPackage(ctx.packageName)) } catch (_: RuntimeException) {}
    }

    /** Called from the child's heartbeat: a state-only report at least once a day, which also keeps the parent's view fresh. */
    fun dailyReport(ctx: Context, now: Long = System.currentTimeMillis()) {
        if (!GuardEngine.isChildMode(ctx)) return
        if (prefs(ctx).getBoolean(REPORT_DUE, false)) { sendIfDue(ctx); return }
        if (now - prefs(ctx).getLong(RiskReporter.LAST_REPORT, 0L) < RiskReporter.FULL_RESEND_MS) return
        // State only, whatever the mode, once a model file is present or a policy has ever been received.
        if (!RiskModelStore.file(ctx).isFile && policyId(ctx).isEmpty()) return
        try { RiskReporter.send(ctx, now) } catch (e: Exception) { Log.w("IGGuard", "Scores report failed: ${e.javaClass.simpleName}") }
    }

    /**
     * The always-visible line for the child's ongoing notification. [base] is the existing capture text, kept only
     * while message text can still reach the parent (the mode is off or the child has not agreed yet).
     */
    fun disclosure(ctx: Context, base: String): String {
        if (GuardEngine.isChildMode(ctx) && captureHeld(ctx)) return ScoresChildCopy.HELD_STATUS   // before anything that says capture runs
        if (!GuardEngine.isChildMode(ctx) || !policyEnabled(ctx)) return base
        val consent = consentState(ctx)
        return when {
            pendingPolicy(ctx) && !contentFree(ctx) -> L("AI 風險分析：等待你同意，尚未開始。$base", "AI risk analysis: waiting for your agreement, not started yet. $base")
            uploadOnly(ctx) && consent == "accepted" && !paused(ctx) -> L("AI 風險分析（手動上載）：本 App 不讀取 Instagram 的通知或畫面，只分析你匯入的檔案；家長只收到風險分數。", "AI risk analysis (manual upload): this app reads nothing from Instagram notifications or screens; it only analyses the file you import. Your parent receives risk scores only.")
            pendingPolicy(ctx) -> L("AI 風險分析：等待你再次同意 · 警報不含訊息內容。", "AI risk analysis: waiting for you to agree again · Alerts contain no message content.")
            consent == "withdrawn" -> L("你已撤回 AI 風險分析 · 警報不含訊息內容。", "You withdrew from AI risk analysis · Alerts contain no message content.")
            consent == "none" -> base
            paused(ctx) -> L("AI 風險分析已暫停 · 不儲存也不分析訊息；警報不含訊息內容。", "AI risk analysis is paused · Messages are not stored or analysed; alerts contain no message content.")
            active(ctx) -> L("AI 風險分析已開啟 · 訊息只在此手機分析，家長只收到風險分數，看不到訊息內容。", "AI risk analysis is on · Messages are analysed only on this phone; your parent receives only risk scores and cannot see message content.")
            else -> L("AI 風險分析已開啟，但此手機暫時未能執行 · 警報不含訊息內容。", "AI risk analysis is on, but this phone cannot run it for now · Alerts contain no message content.")
        }
    }

    // ---------------- parent policy bookkeeping ----------------
    fun parentPolicy(ctx: Context): ScoresModePolicy? {
        val id = prefs(ctx).getString(PARENT_POLICY_ID, "") ?: ""
        return if (id.isEmpty()) null else ScoresModePolicy(id, prefs(ctx).getBoolean(PARENT_POLICY_ENABLED, false), prefs(ctx).getLong(PARENT_POLICY_AT, 0L),
            prefs(ctx).getString(PARENT_POLICY_METHOD, null)?.takeIf { ScoresMethod.valid(it) } ?: ScoresMethod.CAPTURE)
    }
    /** Parent: true (and recorded) at most once an hour, or [every], for the automatic re-post of an unapplied policy. */
    fun repostDue(ctx: Context, now: Long = System.currentTimeMillis(), every: Long = 3_600_000L): Boolean {
        if (now - prefs(ctx).getLong(POLICY_REPOST, 0L) < every) return false
        return prefs(ctx).edit().putLong(POLICY_REPOST, now).commit()
    }
    /** Parent: the child agreed to the current policy, but this app version never sent it: the child does not know that this phone reads labels. */
    fun parentFlagsUnsent(ctx: Context, state: ChildScoresState): Boolean = parentPolicy(ctx)?.let {
        it.enabled && state.consent == "accepted" && state.policyId == it.policyId && prefs(ctx).getString(PARENT_FLAGS_SENT, "") != "${it.policyId}|$PARENT_READS" } ?: false
    /** Parent: this report has no number, so the child's phone does not know that this one reads it: it was updated later, or the policy that said so was lost. */
    fun orderUnknownToChild(ctx: Context, report: ParsedScoresReport): Boolean = report.order == 0L && parentPolicy(ctx)?.let { it.enabled && report.state.policyId == it.policyId } ?: false
    /** Parent: true (and recorded) once per policy, when the child's phone first says that the child has to agree again. */
    fun reconsentNoticeDue(ctx: Context, state: ChildScoresState): Boolean {
        val policy = parentPolicy(ctx)?.takeIf { it.enabled && state.consent == "reconsent" && state.policyId == it.policyId } ?: return false
        return prefs(ctx).getString(PARENT_RECONSENT_TOLD, "") != policy.policyId && prefs(ctx).edit().putString(PARENT_RECONSENT_TOLD, policy.policyId).commit()
    }
    fun saveParentPolicy(ctx: Context, id: String, enabled: Boolean, at: Long, method: String = ScoresMethod.CAPTURE): Boolean =
        prefs(ctx).edit().putString(PARENT_FLAGS_SENT, "$id|$PARENT_READS").putString(PARENT_POLICY_ID, id).putBoolean(PARENT_POLICY_ENABLED, enabled).putString(PARENT_POLICY_METHOD, method).putLong(PARENT_POLICY_AT, at).commit()
    fun parentImportRequestAt(ctx: Context): Long = prefs(ctx).getLong(PARENT_IMPORT_REQUEST, 0L)
    fun saveParentImportRequest(ctx: Context, at: Long): Boolean = prefs(ctx).edit().putLong(PARENT_IMPORT_REQUEST, at).commit()
}

/** Message text on its way into a prompt. */
internal object RiskMessages {
    /**
     * Cleans untrusted message text before it is stored or prompted: NUL bytes are removed, and anything that could
     * be read as a ChatML, think or tool token (`<|`, `<think>`, `<tool_call>`, `<tool_response>` and their closing forms) gets a zero-width space after its `<`.
     * This is a deliberate deviation from the research harness, which only ever saw ordinary invented chats; it is
     * applied here, in the mapping from stored message to [RiskMessage], so [RiskPrompt] stays byte-identical to the harness.
     */
    fun sanitize(text: String): String = text.replace("\u0000", "").replace(Regex("<(?=\\||/?(?:think|tool_call|tool_response)>)"), "<\u200B")
}

/** Builds and queues `scores_mode_report`. Carries a score, an account label and times, never message text. */
internal object RiskReporter {
    const val FULL_RESEND_MS = 24L * 3_600_000L
    private const val IDS = "scores_report_ids"
    internal const val LAST_REPORT = "scores_last_report_ms"
    /** Child: blind indexes of the chats at 50 or above that the child was already told about. */
    internal const val TOLD = "scores_told_threads"
    /** A chat whose other person has no usable name still gets its row. */
    internal const val NO_NAME = "（沒有名稱 · no name）"
    /** QR-paired child: report id -> the (thread, signature) rows it carried, until the parent's receipt for it (or a purge). */
    private const val AWAITING = "scores_report_awaiting"
    /** QR-paired child: when the first scores report went out after a send that found none still waiting. */
    private const val UNCONFIRMED = "scores_unconfirmed_since_ms"
    /** Child: the number of the last report. Never goes back while the app is installed, whatever the clock does. */
    private const val ORDER = "scores_report_order"
    private fun prefs(ctx: Context) = LocalVault.preferences(ctx)
    private fun nextOrder(ctx: Context): Long = (prefs(ctx).getLong(ORDER, 0L) + 1).also { check(prefs(ctx).edit().putLong(ORDER, it).commit()) }

    fun stateJson(ctx: Context, unknownThreads: Int, partlyRead: Int): JSONObject {
        val paused = RiskLocal.pausedAt(ctx).takeIf { it > 0 }
        val last = RiskLocal.lastRun(ctx).takeIf { it > 0 }
        return JSONObject().put("policy_id", RiskLocal.answeredPolicyId(ctx).ifEmpty { null } ?: JSONObject.NULL)
            .put("model", RiskModelStore.state(ctx).wire).put("consent", RiskLocal.consentState(ctx)).put("active", RiskLocal.active(ctx))
            .put("paused", paused != null).put("paused_at_ms", paused ?: JSONObject.NULL).put("last_run_ms", last ?: JSONObject.NULL)
            .put("scored_count", RiskLocal.scoredCount(ctx)).put("unknown_threads", unknownThreads)
            .apply { if (RiskLocal.parentAcceptsPartlyRead(ctx)) put("partly_read", partlyRead) }
    }

    internal data class Merged(val row: RiskReportRow, val members: List<RiskReportRow>, val changed: Boolean)
    /** The name as sent, cut in one place so that names equal after the cut are one row. */
    private fun sentLabel(label: String) = cutText(label, RiskLimits.MAX_LABEL).takeIf { it.trim().removePrefix("@").isNotBlank() } ?: NO_NAME
    private fun key(label: String) = sentLabel(label).trim().removePrefix("@").lowercase()

    /** One row per normalised label: highest score; with none scored, the review reason of the latest; the latest time. */
    internal fun merge(rows: List<RiskReportRow>): List<Merged> = rows.groupBy { key(it.label) }.values.map { group ->
        val best = group.mapNotNull { it.score }.maxOrNull()
        val latest = group.maxByOrNull { it.scoredAt }!!
        Merged(RiskReportRow("", sentLabel(latest.label), best, if (best != null) null else latest.reason, latest.scoredAt, tags = group.flatMap { it.tags }.toSet(), screenOnly = group.all { it.screenOnly }), group, group.any { it.changed })
    }.sortedBy { it.row.scoredAt }

    /** Entries "scope|id" (older entries also carry a send time, ignored). */
    private fun tracked(ctx: Context): List<Pair<String, String>> = try {
        val array = JSONArray(prefs(ctx).getString(IDS, "[]") ?: "[]")
        (0 until array.length()).map { val p = array.getString(it).split('|'); p[0] to p.getOrElse(1) { "" } }
    } catch (_: Exception) { emptyList() }
    private fun awaiting(ctx: Context): JSONObject = try { JSONObject(prefs(ctx).getString(AWAITING, "{}") ?: "{}") } catch (_: Exception) { JSONObject() }

    /**
     * QR-paired child, on the parent's verified `alert_receipt` for [eventId]: marks sent exactly the rows that report carried, with
     * the signatures they had then (a row changed since stays due). The entry is used once, so a replayed receipt changes nothing.
     */
    fun confirmed(ctx: Context, scope: String, eventId: String) {
        val all = awaiting(ctx); val rows = all.remove(eventId.removePrefix("control:")) as? JSONArray ?: return
        FamilyEvidence(ctx).use { db -> db.markRiskSent(scope, (0 until rows.length()).map { rows.getJSONArray(it).let { r -> r.getString(0) to r.getString(1) } }) }
        prefs(ctx).edit().putString(AWAITING, all.toString()).commit()
    }

    /** The rows as last marked sent (QR-paired: confirmed by the parent's phone), also while newer results for them wait. */
    fun reported(ctx: Context, now: Long = System.currentTimeMillis()): List<RiskScoreRow> =
        asParentReads(ctx, rows(ctx, now).mapNotNull { it.sent })
    /** QR-paired child: a report is due that says more than the parent's phone last confirmed. Rows that only go out again do not count. */
    fun unconfirmed(ctx: Context, now: Long = System.currentTimeMillis()): Boolean =
        GuardEngine.childQrPaired(ctx) && rows(ctx, now).let { rows -> rows.any { it.changed } && asParentReads(ctx, rows) != asParentReads(ctx, rows.mapNotNull { it.sent }) }
    private fun rows(ctx: Context, now: Long) = FamilyEvidence(ctx).use { it.riskReportRows(GuardEngine.getChannelTopic(ctx), now) }
    private fun asParentReads(ctx: Context, rows: List<RiskReportRow>) = merge(rows).map { RiskScoreRow(it.row.label, it.row.score, it.row.reason, it.row.scoredAt, sentTags(ctx, it.row), sentScreenOnly(ctx, it.row)) }
    private fun sentTags(ctx: Context, row: RiskReportRow): Set<String> = if (RiskLocal.parentAcceptsTags(ctx)) row.tags else emptySet()
    private fun sentScreenOnly(ctx: Context, row: RiskReportRow) = row.screenOnly && RiskLocal.parentAcceptsScreenOnly(ctx)

    /** Event ids of the scores reports this phone queued (they may already be delivered). A key update moves a waiting report to the new scope under the same id. */
    fun queuedEventIds(ctx: Context): List<String> = tracked(ctx).map { "control:${it.second}" }
    private fun anyWaiting(ctx: Context, scope: String, db: FamilyEvidence) = queuedEventIds(ctx).any { db.hasQueuedEvent(scope, it) }
    /** For the heartbeat: since when this family's scores reports have waited without a break, or null while none waits. */
    fun unconfirmedSince(ctx: Context, scope: String, db: FamilyEvidence): Long? = prefs(ctx).getLong(UNCONFIRMED, 0L).takeIf { it > 0L && anyWaiting(ctx, scope, db) }

    /**
     * Deletes scores reports that are still waiting in the outbox. True if any was found. The key update deletes the results behind a
     * report that waited through it, so that report cannot be made again: it goes only if [moved] says so, and stays tracked otherwise.
     */
    fun purgeQueued(ctx: Context, scope: String, within: FamilyEvidence? = null, moved: (FamilyEvidence, String) -> Boolean = { _, _ -> true }): Boolean {
        val entries = tracked(ctx)
        if (entries.isEmpty()) return false
        var found = false
        val kept = mutableListOf<String>()
        fun purge(db: FamilyEvidence) {
            for ((entryScope, id) in entries) {
                val event = "control:$id"
                if (entryScope != scope && db.hasQueuedEvent(scope, event) && !moved(db, event)) { kept += "$entryScope|$id"; continue }
                for (at in setOf(entryScope, scope)) if (db.hasQueuedEvent(at, event)) { db.acknowledgeEvent(at, event); found = true }
            }
        }
        if (within != null) purge(within) else FamilyEvidence(ctx).use { purge(it) }
        prefs(ctx).edit().putString(IDS, JSONArray(kept).toString()).remove(AWAITING).commit()
        return found
    }
    /** A waiting report names one of [titles], or cannot be read. shortcut: it goes whole, with its other chats; rebuild it without that row if this proves too much. */
    fun names(ctx: Context, scope: String, db: FamilyEvidence, event: String, titles: List<String>): Boolean =
        GuardEngine.queuedReportLabels(ctx, scope, db, event)?.let { labels -> titles.map(::key).let { t -> labels.any { key(it) in t } } } ?: true

    private fun track(ctx: Context, scope: String, id: String) {
        val kept = tracked(ctx).takeLast(63).map { "${it.first}|${it.second}" } + "$scope|$id"
        prefs(ctx).edit().putString(IDS, JSONArray(kept).toString()).commit()
    }

    /**
     * Sends the state plus every conversation row that changed since it was last sent (200 per record). Rows go out only
     * while consent is `accepted`; otherwise the record is state-only. The whole build-and-queue runs under the session
     * lock, so rows cannot be queued after a withdrawal. A newer report replaces an older one still queued, except one that
     * waited through a key update; rows are resent in full only after such an undelivered report was purged. A QR-paired child marks
     * rows sent only on the parent's receipt for the report that carried them ([confirmed]); until then they go out again. True if all records were queued.
     */
    private fun attention(score: Double?) = score != null && ScoresUi.whole(score) >= ScoresUi.NEEDS_ATTENTION_FROM
    private fun told(ctx: Context): Set<String> = prefs(ctx).getStringSet(TOLD, emptySet()).orEmpty()

    fun send(ctx: Context, now: Long = System.currentTimeMillis()): Boolean = GuardEngine.withSessionLock {
        val app = ctx.applicationContext
        var reached = false
        if (!GuardEngine.transferAllowed(app) || !GuardEngine.isChildMode(app)) return@withSessionLock false
        val scope = GuardEngine.getChannelTopic(app)
        FamilyEvidence(app).use { db ->
            // The child is told once per chat that reaches 50, however often its row is sent, and again only after it was below 50.
            val high = db.riskReportRows(scope, now).filter { attention(it.score) }.map { it.thread }.toSet()
            val told = told(app).intersect(high)
            // A replacement does not restart the age the heartbeat reports: it runs from the first report sent while none waited.
            if (GuardEngine.childQrPaired(app) && !anyWaiting(app, scope, db)) prefs(app).edit().putLong(UNCONFIRMED, now).commit()
            // An older queued report is replaced only by one that carries rows again. With no rows to carry (after a wipe, or
            // without consent) it stays queued, so the scores it holds still reach the parent.
            val replacing = RiskLocal.consentState(app) == "accepted" && db.riskReportRows(scope, now).isNotEmpty()
            val discarded = (replacing && purgeQueued(app, scope, db) { _, _ -> false }) || prefs(app).getBoolean(RiskLocal.REPORT_DUE, false)
            if (discarded) db.resetRiskSent(scope)
            val merged = if (RiskLocal.consentState(app) == "accepted" && GuardEngine.monitoringNoticeAllowed(app)) merge(db.riskReportRows(scope, now)).filter { it.changed } else emptyList()
            val unknown = db.riskUnknownCount(scope, now)
            reached = merged.any { attention(it.row.score) && it.members.none { m -> m.thread in told } }
            val partly = db.riskPartialCount(scope, now)
            for (chunk in merged.chunked(RiskLimits.MAX_REPORT_ROWS).ifEmpty { listOf(emptyList()) }) {
                val conversations = JSONArray()
                for (m in chunk) conversations.put(JSONObject().put("account_label", m.row.label)
                    .put("score", m.row.score ?: JSONObject.NULL).put("review_reason", m.row.reason ?: JSONObject.NULL).put("scored_at_ms", m.row.scoredAt)
                    .apply { sentTags(app, m.row).takeIf { it.isNotEmpty() }?.let { put("tags", JSONArray(RiskTags.IDS.filter(it::contains))) }
                        if (sentScreenOnly(app, m.row)) put("screen_only", true) })
                val payload = JSONObject().put("type", "scores_mode_report").put("sent_at_ms", now).put("state", stateJson(app, unknown, partly)).put("conversations", conversations)
                    .apply { if (RiskLocal.parentAcceptsOrder(app)) put("order", nextOrder(app)) }
                val id = GuardEngine.queueScoresReport(app, payload) ?: return@withSessionLock false
                track(app, scope, id)
                val sent = chunk.flatMap { m -> m.members.map { it.thread to it.signature(RiskLocal.parentAcceptsTags(app), sentScreenOnly(app, m.row)) } }
                if (!GuardEngine.childQrPaired(app)) db.markRiskSent(scope, sent)
                else if (sent.isNotEmpty()) prefs(app).edit().putString(AWAITING, awaiting(app).put(id, JSONArray(sent.map { JSONArray(listOf(it.first, it.second)) })).toString()).commit()
            }
            prefs(app).edit().putStringSet(TOLD, told + merged.flatMap { it.members }.map { it.thread }.filter { it in high }).commit()
        }
        prefs(app).edit().putLong(LAST_REPORT, now).commit()
        if (reached) TeenNotice.tell(app, TeenNotice.Kind.SCORES)
        true
    }
}

/** Parent-side strict reader. Anything that is not exactly the documented shape is dropped whole. */
internal data class ScoresReportRow(val label: String, val score: Double?, val reviewReason: String?, val scoredAt: Long, val tags: Set<String> = emptySet(), val screenOnly: Boolean = false)
internal data class ChildScoresState(
    val policyId: String?, val model: String, val consent: String, val paused: Boolean, val pausedAt: Long?,
    val lastRun: Long?, val scoredCount: Int, val unknownThreads: Int, val active: Boolean, val partlyRead: Int = 0
)
internal data class ParsedScoresReport(val commandId: String, val sentAt: Long, val state: ChildScoresState, val conversations: List<ScoresReportRow>, val order: Long = 0L)   // order 0: a report without a number

internal object ScoresReportCodec {
    private val models = setOf("valid", "missing", "mismatch", "unsupported_device", "engine_unavailable")
    // "reconsent": the child agreed to older wording and is asked again. A parent that does not know a value drops the whole
    // report (nothing is stored, nothing crashes) and keeps showing its last state until it goes stale after 72 hours.
    private val consents = setOf("none", "accepted", "withdrawn", "reconsent")
    private val reasons = setOf("insufficient_context", "context_too_long")

    private fun keys(o: JSONObject) = o.keys().asSequence().toSet()
    private fun long(v: Any?): Long = when (v) { is Int -> v.toLong(); is Long -> v; else -> error("not an integer") }
    private fun nullableLong(v: Any?): Long? = if (v == JSONObject.NULL) null else long(v).also { require(it > 0) }
    private fun tags(array: JSONArray): Set<String> {
        val tags = (0 until array.length()).map { array.get(it) as String }
        require(tags.all { it in RiskTags.IDS } && tags.toSet().size == tags.size)
        return tags.toSet()
    }

    /** [scope] is this family's channel topic; the transport adds it and `command_id` to the payload. */
    fun parse(json: JSONObject, scope: String, now: Long): ParsedScoresReport? = try {
        require(keys(json) - "order" == setOf("type", "sent_at_ms", "state", "conversations", "scope", "command_id"))
        require(json.get("type") == "scores_mode_report" && json.get("scope") == scope)
        UUID.fromString(json.getString("command_id"))
        val sentAt = long(json.get("sent_at_ms"))
        // Older than the horizon: its id may already be forgotten, so it could be a replay. Refused whole.
        require(sentAt > 0 && sentAt <= now + RiskLimits.REPORT_FUTURE_MS && sentAt >= now - RiskLimits.REPORT_HORIZON_MS)
        val state = json.get("state") as JSONObject
        require(keys(state) - "partly_read" == setOf("policy_id", "model", "consent", "active", "paused", "paused_at_ms", "last_run_ms", "scored_count", "unknown_threads"))
        val policy = state.get("policy_id").let { if (it == JSONObject.NULL) null else (it as String).also { id -> require(UUID.fromString(id).toString() == id) } }
        val model = state.get("model") as String
        val consent = state.get("consent") as String
        require(model in models && consent in consents)
        val active = state.get("active") as Boolean
        val paused = state.get("paused") as Boolean
        val pausedAt = nullableLong(state.get("paused_at_ms"))
        require(paused == (pausedAt != null))
        val lastRun = nullableLong(state.get("last_run_ms"))
        val scored = long(state.get("scored_count")).also { require(it in 0..100_000) }.toInt()
        val unknown = long(state.get("unknown_threads")).also { require(it in 0..100_000) }.toInt()
        val partly = if (state.has("partly_read")) long(state.get("partly_read")).also { require(it in 0..100_000) }.toInt() else 0
        val order = if (json.has("order")) long(json.get("order")).also { require(it > 0) } else 0L
        val array = json.get("conversations") as JSONArray
        require(array.length() <= RiskLimits.MAX_REPORT_ROWS)
        val seen = mutableSetOf<String>()
        val rows = (0 until array.length()).map { i ->
            val o = array.get(i) as JSONObject
            require(keys(o) - setOf("tags", "screen_only") == setOf("account_label", "score", "review_reason", "scored_at_ms"))
            val label = o.get("account_label") as String
            require(label.isNotBlank() && label.length <= RiskLimits.MAX_LABEL && seen.add(label.trim().removePrefix("@").lowercase()))
            val scoreValue = o.get("score")
            val score = if (scoreValue == JSONObject.NULL) null else (scoreValue as Number).toDouble().also { require(it.isFinite() && it in 0.0..100.0) }
            val reasonValue = o.get("review_reason")
            val reason = if (reasonValue == JSONObject.NULL) null else (reasonValue as String).also { require(it in reasons) }
            require((score == null) == (reason != null))
            val at = long(o.get("scored_at_ms"))
            require(at > 0)
            // A child clock that moved back between scoring and sending: clamp, as the state's time is clamped, rather than
            // drop rows the child has already marked as sent.
            ScoresReportRow(label.trim(), score, reason, minOf(at, sentAt), if (o.has("tags")) tags(o.get("tags") as JSONArray) else emptySet(), o.has("screen_only") && o.get("screen_only") as Boolean)
        }
        ParsedScoresReport(json.getString("command_id"), sentAt, ChildScoresState(policy, model, consent, paused, pausedAt, lastRun, scored, unknown, active, partly), rows, order)
    } catch (_: Exception) { null }
}

/** One scoring run over the threads with new messages. The scorer call is not interruptible; pause, stop and session checks run between blocks. */
internal object RiskBatch {
    enum class Outcome { COMPLETED, STOPPED, SESSION_CHANGED, INACTIVE, MODEL_MISMATCH, INSTRUCTION_MISMATCH, FAILED }
    data class Result(val outcome: Outcome, val scored: Int = 0, val needsReview: Int = 0, val failedThreads: Int = 0, val limited: Boolean = false)

    /** Returns the instruction text only if its SHA-256 is the pinned one. */
    internal fun checkedInstruction(bytes: ByteArray): String? {
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return if (sha == RiskModelSpec.INSTRUCTION_SHA256) bytes.toString(Charsets.UTF_8) else null
    }
    /** Test hook: where the instruction comes from. */
    @Volatile internal var instructionLoader: (Context) -> String? = { ctx -> checkedInstruction(ctx.resources.openRawResource(R.raw.risk_instruction_v1).use { it.readBytes() }) }

    private fun failed(app: Context, outcome: Outcome): Result { RiskLocal.recordFailure(app); return Result(outcome) }
    /** Content-free marker (scope, blind thread index, sequence, earlier deaths) of the scorer call in progress. */
    internal const val IN_FLIGHT = "risk_scoring_in_flight"
    /** The last call left in flight once (same fields, deaths = 1): scored again; a second death on the same thread and sequence marks it. */
    internal const val IN_FLIGHT_SUSPECT = "risk_scoring_in_flight_suspect"
    /** Deaths in a row on the same scope, thread and sequence before the thread is stored as "needs review" and skipped. */
    internal const val DEATHS_TO_MARK = 2
    /** The longest part of [block] that fits: whole; else without the messages after its newest unread one. That one is never cut. */
    private fun fit(scorer: RiskScorer, instruction: String, block: List<StoredRiskMessage>): Pair<FittedScore, List<StoredRiskMessage>> {
        val newest = block.indexOfLast { it.unread }
        fun score(part: List<StoredRiskMessage>, keep: Int) = RiskFit.score(scorer, instruction, part.map { it.message }, keep).let { it to part.takeLast(it.whole) }
        if (newest < block.lastIndex) try { return score(block, block.size - newest) } catch (_: RiskContextTooLong) {}
        return score(block.take(newest + 1), 1)
    }
    private fun sameCall(a: JSONObject, scope: String, thread: String, seq: Long) =
        a.optString("scope") == scope && a.optString("thread") == thread && a.optLong("seq", -1L) == seq
    /** Content-free {"scope", "threads": {blind thread index: sequence}} of threads whose scorer call threw once at that sequence. */
    internal const val THREW_ONCE = "risk_scoring_threw_once"

    /**
     * Chats take turns, one block each ([RiskBlocks]), the newest messages first; a result covers only what the model was given
     * uncut, so everything else gets a block of its own, in this run or the next.
     * A block whose scorer call throws anything but [RiskContextTooLong] is not stored the first time (the failure may pass),
     * so the next run scores it again. If it throws again at the same sequence it is stored as "insufficient_context", so it is
     * not retried, and the chat counts as partly read. Either way the run goes on. A scorer that cannot be
     * opened (or a library that cannot load) fails the run: nothing is recorded and the failure time delays the next try.
     */
    fun run(ctx: Context, openScorer: (File) -> RiskScorer, shouldStop: () -> Boolean): Result {
        val app = ctx.applicationContext
        val session = GuardEngine.captureRelaySession(app)
        fun halt(): Outcome? = when {
            shouldStop() -> Outcome.STOPPED
            GuardEngine.captureRelaySession(app) != session -> Outcome.SESSION_CHANGED
            !RiskLocal.active(app) || GuardEngine.isTemporarilyUnlocked(app) -> Outcome.INACTIVE
            else -> null
        }
        halt()?.let { return Result(it) }
        val instruction = instructionLoader(app) ?: return failed(app, Outcome.INSTRUCTION_MISMATCH)
        val scope = GuardEngine.getChannelTopicForToken(session.second)
        val prefs = LocalVault.preferences(app)
        // Still set from the last run: the process died during that scorer call. One death proves nothing (reboot, flat battery,
        // force-stop, low-memory kill, the job killed after the charger was unplugged), so the thread is scored again and the
        // death is remembered. Only when the same thread at the same sequence dies in flight DEATHS_TO_MARK times in a row is it
        // stored as "needs review" (the parent sees that) and skipped; it is scored again as soon as it has new messages.
        prefs.getString(IN_FLIGHT, null)?.let { raw ->
            val edit = prefs.edit().remove(IN_FLIGHT).remove(IN_FLIGHT_SUSPECT)
            try {
                val marker = JSONObject(raw)
                if (marker.getString("scope") == scope) {
                    val deaths = marker.optInt("deaths", 0) + 1
                    if (deaths >= DEATHS_TO_MARK) {
                        Log.w("IGGuard", "A thread stopped scoring runs twice in a row; marked for review until new messages arrive")
                        val block = marker.getJSONArray("block").let { a -> (0 until a.length()).map { a.getLong(it) } }
                        FamilyEvidence(app).use { it.saveRiskResult(scope, marker.getString("thread"), marker.getLong("seq"), null, "insufficient_context", System.currentTimeMillis(), included = block, partial = true) }
                    } else edit.putString(IN_FLIGHT_SUSPECT, marker.put("deaths", deaths).toString())
                }
            } catch (_: Exception) { }
            edit.commit()
        }
        val suspect = prefs.getString(IN_FLIGHT_SUSPECT, null)?.let { try { JSONObject(it) } catch (_: Exception) { null } }
        val threwOnce = prefs.getString(THREW_ONCE, null)?.let { try { JSONObject(it).takeIf { o -> o.optString("scope") == scope }?.getJSONObject("threads") } catch (_: Exception) { null } } ?: JSONObject()
        fun saveThrewOnce() { prefs.edit().putString(THREW_ONCE, JSONObject().put("scope", scope).put("threads", threwOnce).toString()).commit() }
        val due = FamilyEvidence(app).use { it.riskDueThreads(scope) }
        var scored = 0
        var review = 0
        var failures = 0
        var limited = false
        var outcome = Outcome.COMPLETED
        if (due.isNotEmpty()) {
            if (!RiskModelStore.verify(app)) {
                RiskLocal.recordFailure(app)
                RiskReporter.send(app)
                return Result(Outcome.MODEL_MISMATCH)
            }
            var scorer: RiskScorer? = null
            try {
                scorer = openScorer(RiskModelStore.file(app))
                val queue = ArrayDeque(due.map { it.first })
                val seen = mutableSetOf<String>()
                var further = 0
                while (queue.isNotEmpty()) {
                    val before = halt()
                    if (before != null) { outcome = before; break }
                    val thread = queue.removeFirst()
                    val block = FamilyEvidence(app).use { it.riskBlock(scope, thread) }
                    val unread = block.filter { it.unread }.map { it.seq }
                    val seq = unread.lastOrNull() ?: continue
                    // Every chat gets its newest block; the older ones share a limit per run.
                    if (!seen.add(thread) && ++further > RiskBlocks.PER_RUN) { limited = true; break }
                    var included = unread
                    val tags = RiskTags.of(block.map { it.message })
                    var score: Double? = null
                    var reason: String? = null
                    var threw = false
                    // Written to disk before the call; only a process death leaves it behind. It carries the earlier death count only
                    // for the same thread and sequence, so deaths of different threads never add up.
                    val deaths = if (suspect != null && sameCall(suspect, scope, thread, seq)) suspect.optInt("deaths", 0) else 0
                    prefs.edit().putString(IN_FLIGHT, JSONObject().put("scope", scope).put("thread", thread).put("seq", seq).put("block", JSONArray(unread)).put("deaths", deaths).toString()).commit()
                    try {
                        val (fitted, whole) = fit(scorer, instruction, block)
                        included = whole.filter { it.unread }.map { it.seq }
                        score = RiskScoring.fromLogits(fitted.logits).reportScore
                        if (score == null) reason = "insufficient_context"
                    } catch (_: RiskContextTooLong) { reason = "context_too_long"; included = listOf(seq)
                    } catch (e: Exception) {
                        Log.w("IGGuard", "One thread could not be scored: ${e.javaClass.simpleName}")
                        reason = "insufficient_context"; failures++; threw = true
                    } finally {
                        // The call returned (scored, failed, or a cooperative stop): no death, so marker and count are cleared.
                        val e = prefs.edit().remove(IN_FLIGHT)
                        if (deaths > 0) e.remove(IN_FLIGHT_SUSPECT)
                        e.commit()
                    }
                    // A pause, withdrawal or session change during the (uninterruptible) scorer call discards the result.
                    val after = halt()
                    if (after == Outcome.STOPPED && !threw && GuardEngine.captureRelaySession(app) == session && RiskLocal.active(app) &&
                        FamilyEvidence(app).use { it.saveRiskResult(scope, thread, seq, score, reason, System.currentTimeMillis(), tags, included, partial = threw || reason == "context_too_long") }) {
                        scored++
                        if (score == null) review++
                    }
                    if (after != null) { outcome = after; break }
                    // A first throw at this sequence stores nothing, so a passing failure does not leave the thread unscored;
                    // a second throw in a row stores it, so a thread that always throws costs at most two calls per sequence.
                    if (threw && threwOnce.optLong(thread, -1L) != seq) { threwOnce.put(thread, seq); saveThrewOnce(); continue }
                    if (threwOnce.remove(thread) != null) saveThrewOnce()
                    if (FamilyEvidence(app).use { it.saveRiskResult(scope, thread, seq, score, reason, System.currentTimeMillis(), tags, included, partial = threw || reason == "context_too_long") }) {
                        scored++
                        if (score == null) review++
                        queue.addLast(thread)
                    }
                }
            } catch (e: Throwable) {
                // A missing or unloadable native library must never take the process down.
                Log.w("IGGuard", "Scoring run failed: ${e.javaClass.simpleName}")
                if (e is LinkageError) RiskModelStore.markNativeUnavailable(app)
                RiskLocal.recordFailure(app)
                outcome = Outcome.FAILED
            } finally {
                try { scorer?.close() } catch (_: Throwable) {}
            }
        }
        if (outcome == Outcome.SESSION_CHANGED || outcome == Outcome.INACTIVE) return Result(outcome, scored, review, failures)
        FamilyEvidence(app).use { it.setRiskBacklog(scope, System.currentTimeMillis()) }
        if (outcome == Outcome.COMPLETED) {
            val current = FamilyEvidence(app).use { db -> db.riskReportRows(scope, System.currentTimeMillis()).size }
            RiskLocal.recordRun(app, current)
        }
        try { if (outcome == Outcome.FAILED) RiskLocal.changed(app) else RiskReporter.send(app) } catch (e: Exception) { Log.w("IGGuard", "Scores report failed: ${e.javaClass.simpleName}") }
        return Result(outcome, scored, review, failures, limited && outcome == Outcome.COMPLETED)
    }
}

/** At most one batch at a time across the periodic and fallback jobs; stop requests only reach the job that is running. */
internal object RiskRunGuard {
    private val busy = AtomicBoolean(false)
    private val stop = AtomicBoolean(false)
    @Volatile private var runningJob = -1
    fun tryEnter(jobId: Int): Boolean { if (!busy.compareAndSet(false, true)) return false; runningJob = jobId; stop.set(false); return true }
    fun leave() { runningJob = -1; stop.set(false); busy.set(false) }
    /** True only if [jobId] is the job that is running. */
    fun requestStop(jobId: Int): Boolean { if (runningJob != jobId) return false; stop.set(true); return true }
    fun stopRequested() = stop.get()
    fun running() = busy.get()
}

/**
 * Two persisted jobs: a periodic one that needs idle + charging, and a one-shot fallback that needs charging only and
 * becomes eligible 48 hours after the last completed run (or after the child agreed, if none has run). After a failed
 * run the fallback waits at least six hours. A third, one-shot job ([AFTER_IMPORT_ID], charging only) follows a successful
 * import; [sync] cancels it with the other two.
 */
internal object RiskScoringSchedule {
    const val PRIMARY_ID = 0x49475253
    const val FALLBACK_ID = PRIMARY_ID + 1
    /** One-shot after a successful import: charging only, no idle, so the new chats are scored at the next charge. */
    const val AFTER_IMPORT_ID = PRIMARY_ID + 2
    const val PERIOD_MS = 6L * 3_600_000L

    private fun scheduler(ctx: Context) = ctx.applicationContext.getSystemService(JobScheduler::class.java)

    fun fallbackLatency(ctx: Context, now: Long = System.currentTimeMillis()): Long {
        val failure = RiskLocal.lastFailure(ctx).takeIf { it > 0 }?.let { it + PERIOD_MS - now } ?: 0L
        return maxOf(maxOf(0L, RiskLocal.runBaseline(ctx) + RiskLimits.FALLBACK_MS - now, failure), GuardEngine.getUnlockRemainingSeconds(ctx) * 1000L)
    }

    /** Schedules both jobs while [RiskLocal.active], cancels both otherwise. Safe to call often; pending jobs are kept. */
    fun sync(ctx: Context) {
        val app = ctx.applicationContext
        RiskModelStore.cleanStale(app)
        RiskLocal.enforceWording(app)
        RiskLocal.sendIfDue(app)
        val scheduler = scheduler(app) ?: return
        if (!RiskLocal.active(app)) { scheduler.cancel(PRIMARY_ID); scheduler.cancel(FALLBACK_ID); scheduler.cancel(AFTER_IMPORT_ID); return }
        val component = ComponentName(app, RiskScoringJob::class.java)
        if (scheduler.getPendingJob(PRIMARY_ID) == null) scheduler.schedule(JobInfo.Builder(PRIMARY_ID, component)
            .setRequiresCharging(true).setRequiresDeviceIdle(true).setPeriodic(PERIOD_MS).setPersisted(true).build())
        if (scheduler.getPendingJob(FALLBACK_ID) == null) scheduleFallback(app, scheduler, component)
    }

    /** After a run: restarts the 48-hour clock (or the six-hour back-off after a failure). */
    fun rearm(ctx: Context) {
        val app = ctx.applicationContext
        val scheduler = scheduler(app) ?: return
        scheduler.cancel(FALLBACK_ID)
        if (RiskLocal.active(app)) scheduleFallback(app, scheduler, ComponentName(app, RiskScoringJob::class.java))
    }

    /** After a successful import, or a run that reached its limit, while [RiskLocal.active]: replaces any pending one-shot. The run itself checks the same gates again. */
    fun afterImport(ctx: Context) {
        val app = ctx.applicationContext
        val scheduler = scheduler(app) ?: return
        if (!RiskLocal.active(app)) { scheduler.cancel(AFTER_IMPORT_ID); return }
        scheduler.schedule(JobInfo.Builder(AFTER_IMPORT_ID, ComponentName(app, RiskScoringJob::class.java)).setRequiresCharging(true).setPersisted(true).build())
    }

    private fun scheduleFallback(app: Context, scheduler: JobScheduler, component: ComponentName) {
        scheduler.schedule(JobInfo.Builder(FALLBACK_ID, component).setRequiresCharging(true)
            .setMinimumLatency(fallbackLatency(app)).setPersisted(true).build())
    }
}

class RiskScoringJob : JobService() {
    companion object {
        /** The one place that names the native scorer. */
        internal var scorerFactory: (File) -> RiskScorer = { RiskNative.open(it, minOf(4, Runtime.getRuntime().availableProcessors())) }
    }
    private val completion = Handler(Looper.getMainLooper())
    @Volatile private var ownedJob = -1
    @Volatile private var stoppedBySystem = false

    override fun onStartJob(params: JobParameters): Boolean {
        Lang.load(this)
        // The child's private time: nothing is analysed. The one-shot jobs come back on the default back-off, the periodic one by itself.
        if (GuardEngine.isTemporarilyUnlocked(this)) { completion.post { jobFinished(params, params.jobId != RiskScoringSchedule.PRIMARY_ID) }; return true }
        // The periodic and fallback jobs never run two batches at once; the second one simply ends.
        if (!RiskRunGuard.tryEnter(params.jobId)) {
            if (params.jobId != RiskScoringSchedule.AFTER_IMPORT_ID) return false
            // The import's one-shot is not lost to the running batch: retry it on the default exponential back-off (30 s, doubling).
            completion.post { jobFinished(params, true) }; return true
        }
        ownedJob = params.jobId; stoppedBySystem = false
        Thread({
            // Back on screen before anything is analysed or sent (a restart or a swipe removes it).
            try { GuardEngine.refreshMonitoringDisclosure(applicationContext) } catch (_: Exception) {}
            var limited = false
            try { limited = RiskBatch.run(applicationContext, scorerFactory) { RiskRunGuard.stopRequested() }.limited }
            catch (e: Throwable) {
                if (e is LinkageError) RiskModelStore.markNativeUnavailable(applicationContext)
                try { RiskLocal.recordFailure(applicationContext) } catch (_: Throwable) {}
            }
            try { RiskScoringSchedule.rearm(applicationContext) } catch (_: Throwable) {}
            RiskRunGuard.leave()
            // A private time that began during the run ended it, or the run reached its limit: the one-shot comes back, still only while charging.
            val oneShot = params.jobId == RiskScoringSchedule.AFTER_IMPORT_ID
            if (limited && !oneShot) try { RiskScoringSchedule.afterImport(applicationContext) } catch (_: Throwable) {}
            val again = oneShot && (limited || GuardEngine.isTemporarilyUnlocked(applicationContext))
            completion.post { if (!stoppedBySystem) jobFinished(params, again) }
        }, "Risk scoring").start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        if (params.jobId == ownedJob) { stoppedBySystem = true; RiskRunGuard.requestStop(params.jobId) }
        return params.jobId == RiskScoringSchedule.FALLBACK_ID || params.jobId == RiskScoringSchedule.AFTER_IMPORT_ID
    }

    override fun onDestroy() {
        if (ownedJob != -1) RiskRunGuard.requestStop(ownedJob)
        super.onDestroy()
    }
}
