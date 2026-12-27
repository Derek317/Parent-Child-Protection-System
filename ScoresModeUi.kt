package app.family.igguard

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Wording and pure logic for the scores-only family mode screens. No views live here: MainActivity builds them from
 * these models so the private theme helpers stay private. Nothing in this file reads or shows message text.
 */

/** What the parent's score page shows. The stale banner is not a page: it is a flag that can sit on any page with a child state. */
internal enum class ScoresPage { OFF, WAITING, RECONSENT, MODEL_MISSING, MODEL_WRONG, MODEL_UNSUPPORTED, ENGINE_UNAVAILABLE, PAUSED, WITHDRAWN, NOT_RUNNING, EMPTY, LIST, ERROR }

internal data class ScoresPageModel(
    val page: ScoresPage, val rows: List<RiskScoreRow>, val needAttention: Int, val needReview: Int,
    val state: ScoresModeState?, val noReportYet: Boolean = false,
    val stale: Boolean = false,
    /** Set on PAUSED when the model is also not valid: both facts are shown. */
    val alsoModelProblem: String? = null,
    /** The child has not answered the current policy for more than a moment: offer to send it again. */
    val offerResend: Boolean = false,
    /** The collection method of the parent's current policy. */
    val method: String = ScoresMethod.CAPTURE,
    /** When the current policy was sent. */
    val policySentAt: Long? = null
)

/**
 * Calls into the engine that the screens depend on. Production values call the engine; tests replace them to force a
 * refusal. Where the engine API is still being added the fallback is marked.
 */
internal object ScoresEngineBridge {
    var sendPolicy: (Context, Boolean, String) -> Boolean = { c, enabled, method -> GuardEngine.sendScoresModePolicy(c, enabled, method) }
    var resendPolicy: (Context) -> Boolean = { c -> GuardEngine.resendScoresModePolicy(c) }
    var requestImport: (Context) -> Boolean = { c -> GuardEngine.sendImportRequest(c) }
    var accept: (Context, String, String) -> Boolean = { c, id, method -> RiskLocal.accept(c, id, method) }
    var pause: (Context) -> Boolean = { RiskLocal.pause(it) }
    var resume: (Context) -> Boolean = { RiskLocal.resume(it) }
    var withdraw: (Context) -> Boolean = { RiskLocal.withdraw(it) }
    var pendingNotice: (Context) -> String? = { RiskLocal.pendingChangeNotice(it) }
    var acknowledgeNotice: (Context, String) -> Unit = { c, _ -> RiskLocal.acknowledgeChangeNotice(c) }
    /** Whether the child's phone says analysis is actually running; null when the report does not say. */
    var activeOf: (ScoresModeState) -> Boolean? = { it.active }
    fun reset() {
        sendPolicy = { c, enabled, method -> GuardEngine.sendScoresModePolicy(c, enabled, method) }
        resendPolicy = { c -> GuardEngine.resendScoresModePolicy(c) }
        requestImport = { c -> GuardEngine.sendImportRequest(c) }
        accept = { c, id, method -> RiskLocal.accept(c, id, method) }; pause = { RiskLocal.pause(it) }; resume = { RiskLocal.resume(it) }; withdraw = { RiskLocal.withdraw(it) }
        pendingNotice = { RiskLocal.pendingChangeNotice(it) }; acknowledgeNotice = { c, _ -> RiskLocal.acknowledgeChangeNotice(c) }
        activeOf = { it.active }
    }
}

internal data class ParentViewRow(val label: String, val band: String, val scoreText: String, val day: String, val tags: List<String>)

internal object ScoresUi {
    const val NEEDS_ATTENTION_FROM = 50
    const val OPEN_SCORES_ACTION = "app.family.igguard.OPEN_SCORES"

    /** Whole number shown to the parent. Rounded down so a score of 49.6 never reads as 50 while still in the lower band. */
    fun whole(score: Double): Int = Math.floor(score).toInt().coerceIn(0, 100)

    /** Highest score first; "needs review" rows after scored rows; newest first within equal scores. */
    fun sort(rows: List<RiskScoreRow>): List<RiskScoreRow> = rows.sortedWith(
        compareBy<RiskScoreRow> { if (it.score == null) 1 else 0 }
            .thenByDescending { it.score?.let(::whole) ?: 0 }
            .thenByDescending { it.scoredAt }
            .thenBy { it.accountLabel.lowercase(Locale.ROOT) }
    )

    fun band(row: RiskScoreRow): RiskBand? = row.score?.let { RiskBand.forScore(it) }

    fun parentView(rows: List<RiskScoreRow>): List<ParentViewRow> = sort(rows).map { ParentViewRow(AlertText.name(it.accountLabel), bandTitle(band(it)), scoreText(it), day(it.scoredAt), tagLabels(it)) }
    val SCREEN_ONLY get() = L("只從畫面讀取，未能確認是否一對一對話，可能是群組", "Read from the screen only: it is not confirmed that this is a one-to-one chat; it may be a group")
    fun tagLabels(row: RiskScoreRow): List<String> = RiskTags.IDS.filter { it in row.tags }.map(RiskTags::label) + (if (row.screenOnly) listOf(SCREEN_ONLY) else emptyList())

    const val RESEND_AFTER_MS = 60_000L

    /**
     * Order of precedence once the parent has the mode on: no answer for the current policy, no consent, withdrawn,
     * paused (a pause is never hidden by a model problem), a model problem, agreed-but-not-running, then scores.
     * [active] is the child's own report of whether analysis is running; null means the report does not say.
     */
    fun classify(policy: ScoresModePolicy?, state: ScoresModeState?, rows: List<RiskScoreRow>, now: Long = System.currentTimeMillis(), active: Boolean? = null): ScoresPageModel {
        val sorted = sort(rows)
        val attention = sorted.count { it.score != null && whole(it.score) >= NEEDS_ATTENTION_FROM }
        val review = sorted.count { it.score == null }
        fun model(page: ScoresPage, noReport: Boolean = false, also: String? = null, resend: Boolean = false) =
            ScoresPageModel(page, sorted, attention, review, state, noReport, state != null && state.stale && page != ScoresPage.OFF, also, resend, policy?.method ?: ScoresMethod.CAPTURE, policy?.sentAt)
        if (policy == null || !policy.enabled) return model(ScoresPage.OFF)
        // A report about an older policy says nothing about the current one: the child has not answered yet.
        if (state == null || state.policyId != policy.policyId) return model(ScoresPage.WAITING, noReport = true, resend = now - policy.sentAt > RESEND_AFTER_MS)
        return when {
            state.consent == "none" -> model(ScoresPage.WAITING)
            state.consent == "reconsent" -> model(ScoresPage.RECONSENT)
            state.consent == "withdrawn" -> model(ScoresPage.WITHDRAWN)
            state.paused -> model(ScoresPage.PAUSED, also = state.model.takeIf { it != "valid" })
            state.model == "unsupported_device" -> model(ScoresPage.MODEL_UNSUPPORTED)
            state.model == "engine_unavailable" -> model(ScoresPage.ENGINE_UNAVAILABLE)
            state.model == "mismatch" -> model(ScoresPage.MODEL_WRONG)
            state.model != "valid" -> model(ScoresPage.MODEL_MISSING)
            active == false -> model(ScoresPage.NOT_RUNNING)
            sorted.isEmpty() -> model(ScoresPage.EMPTY)
            else -> model(ScoresPage.LIST)
        }
    }

    fun modelWords(wire: String): String = when (wire) {
        "missing" -> L("尚未安裝模型檔", "the model file is not installed yet"); "mismatch" -> L("模型檔不正確", "the model file is not correct"); "unsupported_device" -> L("手機不支援這個功能", "the phone does not support this feature")
        "engine_unavailable" -> L("分析功能未能啟動", "the analysis part could not start"); else -> L("模型有問題", "there is a problem with the model")
    }
    fun hoursSince(ms: Long, now: Long = System.currentTimeMillis()): Long = ((now - ms) / 3_600_000L).coerceAtLeast(0)
    /** Heading above the list of scores. Null when there is nothing to list. */
    fun listHeading(m: ScoresPageModel): String? = if (m.rows.isEmpty()) null else when (m.page) {
        ScoresPage.LIST -> L("對話（分數由高至低）", "Chats (highest score first)")
        ScoresPage.PAUSED -> L("以下是暫停前收到的分數", "These are the scores received before the pause")
        ScoresPage.WITHDRAWN -> L("以下分數已不再更新（子女已撤回同意）", "These scores are no longer updated (your child withdrew agreement)")
        else -> L("以下分數已不再更新", "These scores are no longer updated")
    }
    /** One line for the overview row: the state, not a count, whenever scores are not currently being produced. */
    fun overviewSummary(m: ScoresPageModel): String {
        val base = when (m.page) {
            ScoresPage.OFF -> L("僅分數模式未開啟", "Scores-only mode is off")
            ScoresPage.WAITING -> L("等待子女同意", "Waiting for your child to agree")
            ScoresPage.RECONSENT -> L("子女需要再次同意", "Your child needs to agree again")
            ScoresPage.PAUSED -> L("子女已暫停分析", "Your child paused analysis")
            ScoresPage.WITHDRAWN -> L("子女已撤回同意", "Your child withdrew agreement")
            ScoresPage.NOT_RUNNING -> L("子女已同意，但分析沒有在運行", "Your child agreed, but analysis is not running")
            ScoresPage.MODEL_MISSING, ScoresPage.MODEL_WRONG, ScoresPage.MODEL_UNSUPPORTED, ScoresPage.ENGINE_UNAVAILABLE -> copy(m).title
            ScoresPage.EMPTY -> copy(m).title
            ScoresPage.ERROR -> L("未能讀取分數", "Could not read the scores")
            ScoresPage.LIST -> L("${m.needAttention} 個對話需要留意 · ${m.needReview} 個需要檢視", "${count(m.needAttention, "chat needs", "chats need")} attention · ${count(m.needReview, "needs", "need")} review")
        }
        if (!m.stale) return base
        val old = L("分數可能已過時 · 最後報告 ${m.state?.receivedAt?.let(::time) ?: ""}", "Scores may be out of date · last report ${m.state?.receivedAt?.let(::time) ?: ""}")
        return if (m.page == ScoresPage.LIST || m.page == ScoresPage.EMPTY) old else L("$base · 分數可能已過時", "$base · Scores may be out of date")
    }

    // ---------------- freshness (derived only from score times the parent already has) ----------------
    const val FRESH_DAYS = 9
    /** The newest score time on the list: a thread is scored again only when it has new messages, so this is the last analysis that found something new. */
    fun latestAnalysis(m: ScoresPageModel): Long? = m.rows.maxOfOrNull { it.scoredAt }
    fun latestAnalysisLine(ms: Long) = L("最近一次有新分數的分析：${day(ms)}\nLatest analysis with a new score: ${day(ms)}", "Latest analysis with a new score: ${day(ms)}")
    val OLD_ANALYSIS_HINT get() = L("已超過 $FRESH_DAYS 天沒有新的分數。在手動上載方式下，這可能只是子女最近沒有匯入新的 Instagram 資料；可以在方便時輕鬆地問一問。\nNo new scores for more than $FRESH_DAYS days. With manual upload this may simply mean your child has not imported a new Instagram file lately; you could ask lightly when it suits you.", "No new scores for more than $FRESH_DAYS days. With manual upload this may simply mean your child has not imported a new Instagram file lately; you could ask lightly when it suits you.")
    /** Only under manual upload, where a gap most likely means no import: under capture a quiet week is normal. Without any score yet, counted from the policy. */
    fun oldAnalysisHint(m: ScoresPageModel, now: Long = System.currentTimeMillis()): String? =
        (latestAnalysis(m) ?: m.policySentAt?.takeIf { m.page == ScoresPage.EMPTY })?.takeIf { m.method == ScoresMethod.UPLOAD && now - it > FRESH_DAYS * 86_400_000L }?.let { OLD_ANALYSIS_HINT }

    // ---------------- asking for a fresh export (manual upload; derived only from the parent's own request time and score times) ----------------
    val IMPORT_REQUEST get() = L("請子女更新 Instagram 資料 / Ask for a fresh Instagram export", "Ask for a fresh Instagram export")
    fun importRequestedAt(at: Long) = L("已於 ${time(at)} 提出 / Requested ${time(at)}", "Requested ${time(at)}")
    val IMPORT_REQUEST_QUEUED get() = L("請求已排入傳送佇列。你不會知道子女是否收到或閱讀。\nThe request is queued to send. You will not be told whether your child received or read it.", "The request is queued to send. You will not be told whether your child received or read it.")
    val IMPORT_REQUEST_FAILED get() = L("未能送出請求，請稍後重試。\nCould not send the request. Please try again later.", "Could not send the request. Please try again later.")
    const val NO_SCORE_SINCE_REQUEST_DAYS = 3
    val NO_SCORE_SINCE_REQUEST get() = L("提出請求後還沒有新的分數，這可能只是沒有新訊息。可以考慮和孩子談一談。\nNo new score since your request. This may simply mean there are no new messages; consider talking with your child.", "No new score since your request. This may simply mean there are no new messages; consider talking with your child.")
    /** The policy is on with manual upload and the child's report about it says agreed and not paused. A pause or withdrawal hides it. */
    fun importRequestOffered(m: ScoresPageModel): Boolean =
        m.method == ScoresMethod.UPLOAD && m.page != ScoresPage.OFF && m.page != ScoresPage.WAITING && m.state?.consent == "accepted" && !m.state.paused
    /** At most one request per 24 hours. A time ahead of the clock also counts as inside the window. */
    fun importRequestLocked(at: Long, now: Long = System.currentTimeMillis()): Boolean = at > 0 && now - at < RiskLocal.REQUEST_PARENT_GAP_MS
    /** The line under the locked button: when it was asked, when it can be asked again and the time left. Null when not locked. The time left is capped at 24 h for a clock moved back. */
    fun importRequestReset(at: Long, now: Long = System.currentTimeMillis()): String? {
        if (!importRequestLocked(at, now)) return null
        val again = at + RiskLocal.REQUEST_PARENT_GAP_MS
        val min = (again - now).coerceIn(0L, RiskLocal.REQUEST_PARENT_GAP_MS) / 60_000L
        val zh = when { min < 1 -> "不足 1 分鐘"; min < 60 -> "$min 分鐘"; else -> "${min / 60} 小時 ${min % 60} 分鐘" }
        val en = when { min < 1 -> "less than 1 minute"; min < 60 -> "$min min"; else -> "${min / 60} h ${min % 60} min" }
        return L("已於 ${time(at)} 提出。可於 ${time(again)} 再次提出，尚餘 $zh。\nRequested ${time(at)}. You can ask again at ${time(again)}, in $en.", "Requested ${time(at)}. You can ask again at ${time(again)}, in $en.")
    }
    fun noScoreSinceRequest(m: ScoresPageModel, at: Long, now: Long = System.currentTimeMillis()): Boolean =
        at > 0 && now - at > NO_SCORE_SINCE_REQUEST_DAYS * 86_400_000L && (latestAnalysis(m) ?: 0L) <= at

    // ---------------- dates ----------------
    fun day(ms: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(ms))
    fun spokenDay(ms: Long): String = if (Lang.english) SimpleDateFormat("d MMMM yyyy", Locale.ENGLISH).format(Date(ms)) else SimpleDateFormat("yyyy年M月d日", Locale.TRADITIONAL_CHINESE).format(Date(ms))
    fun time(ms: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(ms))
    fun spokenTime(ms: Long): String = if (Lang.english) SimpleDateFormat("d MMMM yyyy HH:mm", Locale.ENGLISH).format(Date(ms)) else SimpleDateFormat("yyyy年M月d日 HH:mm", Locale.TRADITIONAL_CHINESE).format(Date(ms))

    // ---------------- band presentation (icon and text always accompany colour) ----------------
    val REVIEW_TITLE get() = L("需要檢視 / Needs review", "Needs review")
    fun bandTitle(band: RiskBand?): String = band?.title ?: REVIEW_TITLE
    fun bandIcon(band: RiskBand?): String = when (band) {
        RiskBand.LOW -> "check-circle"
        RiskBand.POTENTIAL -> "info"
        RiskBand.MODERATE -> "bell-simple"
        RiskBand.HIGH -> "shield-warning"
        null -> "clock"
    }
    /** Name of the ThemeColors field used to tint the icon. Existing tokens only. */
    fun bandToken(band: RiskBand?): String = when (band) {
        RiskBand.LOW -> "accentSeafoam"
        RiskBand.POTENTIAL -> "warmHoney"
        RiskBand.MODERATE, RiskBand.HIGH -> "warmCoral"
        null -> "textSecondary"
    }
    fun reviewWords(reason: String?): String = when (reason) {
        "context_too_long" -> L("對話裡有一則訊息太長，模型未能處理，暫時沒有分數。", "A message in this chat is too long for the model to process, so there is no score for now.")
        RiskScoreRow.DELETED -> L("子女手機再次傳來你已刪除的分數，因此不再顯示。若有更高的分數，會照常顯示。", "The child's phone sent a score again that you deleted, so it is not shown. A higher score will be shown as usual.")
        else -> L("未能給出分數：模型未能肯定，內容可能不足以判斷，或匯入的檔案分不出對話中的兩個人。", "There is no score: the model could not be sure, there may not be enough to judge, or the imported file does not tell the two people in the chat apart.")
    }
    fun scoreText(row: RiskScoreRow): String = row.score?.let { "${whole(it)} / 100" } ?: reviewWords(row.reviewReason)
    fun rowDescription(row: RiskScoreRow): String {
        val where = L("對話對象 ${AlertText.name(row.accountLabel)}，日期 ${spokenDay(row.scoredAt)}", "Chat with ${AlertText.name(row.accountLabel)}, date ${spokenDay(row.scoredAt)}")
        return (row.score?.let { L("${bandTitle(band(row))}，分數 ${whole(it)}，滿分 100，$where", "${bandTitle(band(row))}, score ${whole(it)} out of 100. $where") }
            ?: L("需要檢視，${reviewWords(row.reviewReason)}$where", "Needs review. ${reviewWords(row.reviewReason)} $where")) + tagLabels(row).joinToString("") { L("，$it", ", $it") }
    }

    fun leadSentence(m: ScoresPageModel): String {
        val a = if (m.needAttention == 0) L("現時沒有對話的分數達 50 或以上。", "No chat has a score of 50 or above right now.") else L("現時有 ${m.needAttention} 個對話的分數在 50 或以上，值得留意。", "${count(m.needAttention, "chat has", "chats have")} a score of 50 or above and ${if (m.needAttention == 1) "is" else "are"} worth a look.")
        val b = if (m.needReview == 0) "" else L("另有 ${m.needReview} 個對話需要檢視（沒有顯示分數）。", "${count(m.needReview, "more chat needs", "more chats need")} review (no score is shown).")
        return if (b.isEmpty()) a else L(a + b, "$a $b")
    }

    // ---------------- parent wording ----------------
    const val MODEL_FILE = RiskModelSpec.FILE_NAME
    val BYTES_TEXT: String = String.format(Locale.ROOT, "%,d", RiskModelSpec.FILE_BYTES)
    val MODEL_SIZE_TEXT: String get() = L("$BYTES_TEXT 位元組（約 1.03 GB）", "$BYTES_TEXT bytes (about 1.03 GB)")
    val LIMITS_NOTICE get() = L("分數來自一個用虛構對話、經同意收集的少量真實誘騙對話、開發者自己的普通聊天及研究資料集 PAN-12 訓練及測試的模型，可能高估，也可能漏掉真正的風險，尤其無法可靠分辨成年人之間的性對話與誘騙。沒有證據顯示它能可靠偵測真正的誘騙。它是一個訊號，不是結論。", "Scores come from a model trained and tested on invented chats, a small number of real grooming chats collected with consent, the developer's own ordinary chats, and the PAN-12 research dataset. It can score too high, and it can miss real risk, especially because it cannot reliably tell sexual conversation between adults from grooming. It is not shown to detect real grooming reliably. It is a signal, not a conclusion.")
    /** What the fixed word patterns cover. The Play edition has labels but no keyword alerts. */
    val COVERAGE get() = if (!GuardEngine.captureServicesAvailable)
        L("風險標籤只涵蓋英文及繁體中文（包括廣東話）的字句；其他語言、特殊寫法、相片、影片和語音訊息都不會被偵測。", "Risk labels cover English and traditional Chinese (including Cantonese) wording only. Other languages, unusual spelling, photos, videos and voice notes are not detected.")
        else L("關鍵字提醒和風險標籤只涵蓋英文及繁體中文（包括廣東話）的字句；其他語言、特殊寫法、相片、影片和語音訊息都不會被偵測。", "Keyword alerts and risk labels cover English and traditional Chinese (including Cantonese) wording only. Other languages, unusual spelling, photos, videos and voice notes are not detected.")
    val NEXT_STEPS get() = bothOf("下一步：先和孩子好好談談。如果你認為孩子有即時危險，請致電 999（香港）。", "Next step: talk with your child first. If you think your child is in immediate danger, call 999 (Hong Kong).")
    val NO_MESSAGES get() = L("在這個模式下，你不會收到訊息內容。", "In this mode you do not receive message content.")
    /** Full edition: while the child has not agreed, what reached the parent before still does, so [NO_MESSAGES] would be untrue. */
    val UNTIL_CHILD_AGREES get() = L("子女同意之前，你收到的內容不變：如果你之前會收到訊息，現在仍會收到。", "Until your child agrees, what you receive does not change: if messages reached you before, they still do.")
    fun messagesNote(page: ScoresPage): String? = when (page) {
        ScoresPage.OFF -> null
        ScoresPage.WAITING -> if (GuardEngine.captureServicesAvailable) UNTIL_CHILD_AGREES else NO_MESSAGES   // the Play edition takes no message text in
        else -> NO_MESSAGES
    }
    fun unknownText(n: Int) = L("被視為群組聊天而沒有被分析的對話：$n 個。群組聊天完全不會被分析，所以有人可以在對話中加入另一個帳戶來避開分析。如有新的群組聊天，請和孩子談一談。", "Chats treated as group chats and not analysed: $n. Group chats are not analysed at all, so someone can avoid analysis by adding another account to a chat. Ask your child about new group chats.")
    /** Said whenever the child's phone left messages out, so that a low score is not read as "the whole chat was checked". */
    fun partlyReadText(n: Int): String? = if (n <= 0) null else L("有 $n 個對話只分析了部分訊息（訊息太多、太長，或仍在等候下一次分析）。這些對話的分數未必反映整個對話。", "In $n chats, some messages were not analysed (too many, too long, or still waiting for the next analysis). Their scores may not reflect the whole chat.")
    val UPLOAD_COVERAGE get() = L("只涵蓋子女匯入的檔案裡的對話。Convoy 無法知道檔案是否完整。", "Only chats in the file your child imported are covered. Convoy cannot tell whether the file is complete.")
    val KEY_UPDATE_TITLE get() = L("更新家庭金鑰？", "Update the family key?")
    val KEY_UPDATE_BODY get() = L("更新後，子女手機上為分析儲存的訊息會被刪除，未分析的不會有分數。如使用手動上載，子女需要再匯入一次。你已收到的分數會保留。", "The update deletes the messages stored for analysis on your child's phone, and any not analysed yet get no score. With manual upload your child has to import again. Scores you already received stay.")
    val KEY_UPDATE_CONFIRM get() = L("更新金鑰", "Update the key")
    fun staleBody(receivedAt: Long, now: Long = System.currentTimeMillis()) = L("已超過 ${hoursSince(receivedAt, now)} 小時沒有收到子女手機的報告。最後一次報告：${time(receivedAt)}。", "No report has arrived from your child's phone for more than ${hoursSince(receivedAt, now)} hours. Last report: ${time(receivedAt)}.")

    data class StateCopy(val title: String, val body: String, val next: String)
    fun copy(m: ScoresPageModel): StateCopy = when (m.page) {
        ScoresPage.OFF -> StateCopy(L("僅分數模式未開啟", "Scores-only mode is off"),
            if (!GuardEngine.captureServicesAvailable) L("開啟後，子女手機會在充電時，於手機上分析子女自己匯入的 Instagram 資料中的一對一對話；群組聊天不會被分析。你只會收到分數、對方的帳戶名稱、風險標籤和不含文字的通知，不會收到訊息內容。", "Once on, your child's phone analyses, while charging, the one-to-one chats in the Instagram export your child imports; group chats are not analysed. You receive only scores, the other account's name, risk labels and notices without text, never message content.") else
            L("開啟後，子女手機會在充電時於手機上分析一對一對話，你只會收到分數和不含文字的提醒，不會收到訊息內容。從畫面讀取的對話無法與群組聊天區分，所以孩子在這部手機上打開的群組聊天也可能被分析；已知是群組的對話不會被分析。", "Once on, your child's phone analyses one-to-one chats on the phone while it is charging. You receive only scores and alerts without text, never message content. Chats read from the screen cannot be told apart from group chats, so a group chat your child opens on this phone may be analysed too; a chat known to be a group is not analysed."),
            L("下一步：到「家庭」頁開啟僅分數模式。", "Next step: turn on scores-only mode on the \"Family\" page."))
        ScoresPage.WAITING -> StateCopy(L("等待子女同意", "Waiting for your child to agree"),
            if (m.noReportYet) L("已送出設定，但還沒有收到子女手機的回覆。子女需要在自己的手機閱讀說明並同意，分析才會開始。你不能代替子女同意。", "The settings were sent, but there is no reply from your child's phone yet. Your child needs to read the explanation and agree on their own phone before analysis starts. You cannot agree for them.")
            else L("子女需要在自己的手機閱讀說明並同意，分析才會開始。你不能代替子女同意，在子女同意之前，子女手機維持原有的運作方式。", "Your child needs to read the explanation and agree on their own phone before analysis starts. You cannot agree for them. Until they agree, your child's phone keeps working as before."),
            L("下一步：請向孩子說明這個功能，並請孩子打開 Convoy 查看。", "Next step: explain this feature to your child and ask them to open Convoy and take a look."))
        ScoresPage.RECONSENT -> StateCopy(L("子女需要再次同意", "Your child needs to agree again"),
            L("說明文字已更新，子女需要在自己的手機上再次同意。在子女再次同意之前，子女手機不會儲存或分析任何內容，也不會把訊息文字傳給你，只會傳送不含文字的提醒。你不能代替子女同意。", "The explanation was updated, and your child needs to agree again on their own phone. Until they agree again, your child's phone does not store or analyse anything and does not send message text to you; it only sends alerts without text. You cannot agree for them."),
            L("下一步：請向孩子說明，並請孩子打開 Convoy 查看。", "Next step: explain it to your child and ask them to open Convoy and take a look."))
        ScoresPage.MODEL_MISSING -> StateCopy(L("子女手機尚未安裝模型", "The model is not installed on your child's phone"),
            L("分析模型（$MODEL_FILE）隨 App 內附，子女手機第一次打開 App 時會自己安裝。如果這個版本的 App 沒有內附模型，AI 風險分析無法使用${if (GuardEngine.captureServicesAvailable) "，請改裝內附模型的安裝包" else ""}。在安裝之前不會有新的分數，而在這個模式下你也不會收到訊息內容。", "The analysis model ($MODEL_FILE) comes with the app and installs itself the first time the app opens on your child's phone. If this version of the app does not include the model, AI risk analysis is unavailable${if (GuardEngine.captureServicesAvailable) "; install a package that includes it" else ""}. There will be no new scores until it is installed, and in this mode you do not receive message content."),
            L("下一步：請子女打開 Convoy，等安裝完成（手機需要約 1.1 GB 可用空間）。只有沒有內附模型的版本，才需要在子女手機的「權限」頁手動匯入（需要家長密碼）。", "Next step: ask your child to open Convoy and wait for the install to finish (the phone needs about 1.1 GB of free space). Only a version without the included model needs a manual import, on the \"Permissions\" page of your child's phone (the parent master password is needed)."))
        ScoresPage.MODEL_WRONG -> StateCopy(L("子女手機的模型檔不正確", "The model file on your child's phone is not correct"),
            L("子女手機上的檔案不是指定的模型檔，所以不會被使用。只接受完全相同的檔案：$MODEL_FILE，$MODEL_SIZE_TEXT。", "The file on your child's phone is not the expected model file, so it is not used. Only the exact same file is accepted: $MODEL_FILE, $MODEL_SIZE_TEXT."),
            L("下一步：在子女手機的「權限」頁再次安裝 App 內附的模型。只有沒有內附模型的版本，才需要手動匯入（需要家長密碼）。", "Next step: install the model included in the app again on the \"Permissions\" page of your child's phone. Only a version without the included model needs a manual import (the parent master password is needed)."))
        ScoresPage.MODEL_UNSUPPORTED -> StateCopy(L("子女手機不支援這個功能", "Your child's phone does not support this feature"),
            L("這個模式需要約 6 GB 記憶體和 64 位元 ARM 處理器（arm64）的手機。子女手機的記憶體不足或處理器不支援，不能在手機上分析。", "This mode needs a phone with about 6 GB of memory and a 64-bit ARM processor (arm64). Your child's phone does not have enough memory or does not support the processor, so it cannot analyse on the phone."),
            L("下一步：如不打算使用，可以到「家庭」頁關閉僅分數模式。", "Next step: if you do not plan to use it, you can turn off scores-only mode on the \"Family\" page."))
        ScoresPage.PAUSED -> StateCopy(L("子女已暫停分析", "Your child paused analysis"),
            L("子女在 ${m.state?.pausedAt?.let(::time) ?: "較早前"} 暫停了分析。暫停期間不會有新的分數；下面只顯示暫停前收到的分數。子女可以隨時恢復，不需要你操作。", "Your child paused analysis at ${m.state?.pausedAt?.let(::time) ?: "an earlier time"}. There are no new scores while paused; only the scores received before the pause are shown below. Your child can resume at any time without you doing anything.") +
                (m.alsoModelProblem?.let { L("另外，子女手機的模型也有問題：${modelWords(it)}，恢復後也不會有分數，直至處理好。", " Also, there is a problem with the model on your child's phone: ${modelWords(it)}. Even after resuming there will be no scores until it is fixed.") } ?: ""),
            L("下一步：如果想知道原因，可以用不責備的語氣問問孩子。", "Next step: if you want to know why, you can ask your child in a calm, non-blaming way."))
        ScoresPage.ENGINE_UNAVAILABLE -> StateCopy(L("子女手機的分析功能未能啟動", "The analysis part could not start on your child's phone"),
            L("這個 App 的分析部分未能在子女手機上啟動，所以不會有分數。這和手機記憶體或處理器不足是不同的問題，在這個模式下你也不會收到訊息內容。", "The analysis part of this app could not start on your child's phone, so there are no scores. This is a different problem from too little memory or an unsupported processor. In this mode you do not receive message content."),
            L("下一步：請在子女手機更新或重新安裝 Convoy，然後再看。", "Next step: update or reinstall Convoy on your child's phone, then check again."))
        ScoresPage.NOT_RUNNING -> if (m.method == ScoresMethod.UPLOAD || !GuardEngine.captureServicesAvailable) StateCopy(L("子女已同意，但分析沒有在子女手機上運行", "Your child agreed, but analysis is not running on their phone"),
            L("子女已同意，但子女手機目前沒有在分析。可能是子女手機關閉了 Convoy 的通知，或已停止傳送。在恢復之前不會有新的分數；在這個模式下你也不會收到訊息內容。", "Your child agreed, but their phone is not analysing right now. Convoy's notifications may be off on your child's phone, or sending was stopped. There will be no new scores until it resumes; in this mode you do not receive message content."),
            L("下一步：請和子女一起在子女手機打開 Convoy，查看「權限」頁的通知是否已允許，以及傳送有沒有停止。", "Next step: with your child, open Convoy on their phone and check on the \"Permissions\" page that notifications are allowed and that sending was not stopped."))
        else StateCopy(L("子女已同意，但分析沒有在子女手機上運行", "Your child agreed, but analysis is not running on their phone"),
            L("子女已同意，但子女手機目前沒有在分析（可能是雙向擷取尚未確認，或擷取已停止）。在恢復之前不會有新的分數；在這個模式下你也不會收到訊息內容。", "Your child agreed, but their phone is not analysing right now (two-way capture may not be confirmed yet, or capture has stopped). There will be no new scores until it resumes; in this mode you do not receive message content."),
            L("下一步：請確認子女手機已確認雙向擷取的範圍，而且手機有在充電。", "Next step: check that your child's phone has confirmed the two-way capture scope and that the phone is charging."))
        ScoresPage.WITHDRAWN -> StateCopy(L("子女已撤回同意", "Your child withdrew agreement"),
            L("子女已撤回同意，分析已停止。子女手機會刪除為分析儲存的訊息；如一時未能刪除，會自動再試。你之前收到的分數仍會留在這裡，但不再更新。", "Your child withdrew agreement and analysis has stopped. Your child's phone deletes the messages stored for analysis; if it cannot do so at once, it tries again by itself. Scores you received earlier stay here but are no longer updated."),
            L("下一步：如要再次使用，請先在「家庭」頁關閉僅分數模式，再重新開啟；子女需要重新同意。", "Next step: to use it again, first turn off scores-only mode on the \"Family\" page, then turn it on again; your child needs to agree again."))
        ScoresPage.EMPTY -> if (m.method == ScoresMethod.UPLOAD) StateCopy(L("暫時沒有分數", "No scores to show yet"),
            L("在子女匯入 Instagram 資料、而手機充電並完成分析之前，沒有任何對話被檢查。", "Nothing is checked until your teen imports an Instagram export and their phone has analysed it while charging.") +
                (m.state?.lastRun?.let { L("最近一次分析：${time(it)}，共 ${m.state.scoredCount} 個對話。", " Latest analysis: ${time(it)}, ${m.state.scoredCount} chats in total.") } ?: ""),
            L("下一步：請子女匯入 Instagram 資料。", "Next step: ask your teen to import an Instagram export."))
            else StateCopy(L("分析進行中，暫時還沒有分數", "Analysis is running, but there are no scores yet"),
            L("分析會在子女手機充電時進行，需要一點時間。第一批分數出現後會顯示在這裡。", "Analysis runs while your child's phone is charging and takes a little time. The first scores will show up here when they are ready.") +
                (m.state?.lastRun?.let { L("最近一次分析：${time(it)}，共 ${m.state.scoredCount} 個對話。", " Latest analysis: ${time(it)}, ${count(m.state.scoredCount, "chat", "chats")} in total.") } ?: ""),
            L("下一步：不需要操作，請稍後再看。", "Next step: nothing to do. Please check again later."))
        ScoresPage.ERROR -> StateCopy(L("未能讀取分數", "Could not read the scores"), L("讀取這部手機上的分數時出錯。已收到的資料沒有被刪除。", "Something went wrong reading the scores on this phone. The data already received was not deleted."), L("下一步：請稍後重試。", "Next step: please try again later."))
        ScoresPage.LIST -> StateCopy(L("對話風險分數", "Chat risk scores"), leadSentence(m), "")
    }

    /** Short state text for the family-tab switch. */
    fun switchStatus(policy: ScoresModePolicy?, state: ScoresModeState?, rows: List<RiskScoreRow>): String {
        val m = classify(policy, state, rows, active = state?.let(ScoresEngineBridge.activeOf))
        return when (m.page) {
            ScoresPage.OFF -> L("未開啟", "Off")
            ScoresPage.WAITING -> L("已開啟 · 等待子女同意", "On · waiting for your child to agree")
            ScoresPage.RECONSENT -> L("已開啟 · 子女需要再次同意", "On · your child needs to agree again")
            ScoresPage.WITHDRAWN -> L("已開啟 · 子女已撤回同意", "On · your child withdrew agreement")
            ScoresPage.PAUSED -> L("已開啟 · 子女已暫停", "On · your child paused")
            ScoresPage.MODEL_MISSING, ScoresPage.MODEL_WRONG, ScoresPage.MODEL_UNSUPPORTED, ScoresPage.ENGINE_UNAVAILABLE -> L("已開啟 · 子女手機的模型或分析功能有問題", "On · problem with the model or analysis on your child's phone")
            ScoresPage.NOT_RUNNING -> L("已開啟 · 子女已同意，但分析沒有在運行", "On · your child agreed, but analysis is not running")
            else -> L("已開啟 · 子女已同意", "On · your child agreed")
        }
    }
    fun canEnable(state: ScoresModeState?) = state?.model == "valid"
    fun enableBlockedWhy(state: ScoresModeState?): String = when {
        state == null -> L("還沒有收到子女手機的回報，暫時不能開啟。", "No report has arrived from your child's phone yet, so it cannot be turned on for now.")
        state.model == "unsupported_device" -> L("子女手機的記憶體不足或處理器不支援，不能使用這個模式。", "Your child's phone does not have enough memory or does not support the processor, so this mode cannot be used.")
        state.model == "engine_unavailable" -> L("子女手機的分析功能未能啟動。更新或重新安裝 Convoy 可能有幫助。", "The analysis part could not start on your child's phone. Updating or reinstalling Convoy may help.")
        state.model == "mismatch" -> L("子女手機上的模型檔不正確。請在子女手機的「權限」頁再次安裝 App 內附的模型。", "The model file on your child's phone is not correct. Install the model included in the app again on the \"Permissions\" page of your child's phone.")
        else -> L("分析模型隨 App 內附，子女手機第一次打開 Convoy 時會自己安裝（需要約 1.1 GB 可用空間），回報模型有效後才能開啟。如果這個版本沒有內附模型，AI 風險分析無法使用${if (GuardEngine.captureServicesAvailable) "，請改裝內附模型的安裝包" else ""}。", "The analysis model comes with the app and installs itself the first time Convoy opens on your child's phone (about 1.1 GB of free space is needed). It can be turned on once the model is reported as valid. If this version does not include the model, AI risk analysis is unavailable${if (GuardEngine.captureServicesAvailable) "; install a package that includes it" else ""}.")
    }

    val PARENT_ON_TITLE get() = L("改用「僅分數模式」？ / Switch to scores-only mode?", "Switch to scores-only mode?")
    val PARENT_ON_POINTS get() = listOfNotNull(
        if (!GuardEngine.captureServicesAvailable) both("子女手機會在充電時，於手機上分析子女自己匯入的 Instagram 資料中的一對一對話；群組聊天不會被分析，很長的對話可能只分析到一部分。你只會收到分數、對方的帳戶名稱、風險標籤和不含文字的通知。\nYour child's phone analyses, while charging, the one-to-one chats in the Instagram export your child imports; group chats are not analysed, and a very long chat may be analysed only in part. You receive only scores, the other account's name, risk labels and notices without text.", "Your child's phone analyses, while charging, the one-to-one chats in the Instagram export your child imports; group chats are not analysed, and a very long chat may be analysed only in part. You receive only scores, the other account's name, risk labels and notices without text.") else
        both("子女手機會在充電時，於手機上分析一對一對話。從畫面讀取的對話無法與群組聊天區分，所以孩子打開的群組聊天也可能被分析；已知是群組的對話不會被分析，很長的對話可能只分析到一部分。你只會收到分數和不含文字的提醒。\nYour child's phone analyses one-to-one chats on the phone while charging. Chats read from the screen cannot be told apart from group chats, so a group chat the child opens may be analysed too; a chat known to be a group is not analysed, and a very long chat may be analysed only in part. You receive scores and alerts without text.", "Your child's phone analyses one-to-one chats on the phone while charging. Chats read from the screen cannot be told apart from group chats, so a group chat the child opens may be analysed too; a chat known to be a group is not analysed, and a very long chat may be analysed only in part. You receive scores and alerts without text."),
        if (!GuardEngine.captureServicesAvailable) null else both("已經配對的家庭：新訊息的文字不會再傳到你的手機。\nFor an existing family, the text of new messages stops reaching your phone.", "For an existing family, the text of new messages stops reaching your phone."),
        both("你手機上現有的封存會保留，直到你自己刪除。\nThe existing archive stays on your phone until you delete it.", "The existing archive stays on your phone until you delete it."),
        both("在這個模式下，即使遇到緊急情況，你也不能閱讀訊息內容。\nIn this mode you cannot read messages, even in an emergency.", "In this mode you cannot read messages, even in an emergency."),
        both("子女要在自己的手機上同意才會開始，你不能代替子女同意；在此之前維持原有的運作方式。\nYour child must agree on their own phone. Until then nothing changes.", "Your child must agree on their own phone. Until then nothing changes."),
        both("本功能未獲 Meta 批准，也不代表已通過法律審核。\nNot approved by Meta, and not legally cleared.", "Not approved by Meta, and not legally cleared.")
    )
    val PARENT_OFF_TITLE get() = L("關閉「僅分數模式」？ / Turn off scores-only mode?", "Turn off scores-only mode?")
    val PARENT_OFF_BODY get() = L("關閉後，子女手機會停止分析並刪除為分析儲存的訊息，原有的運作方式再次適用：新訊息會再傳到你的手機。如子女是在分數模式期間確認雙向擷取，須先在子女手機重新確認。已收到的分數仍保留。子女會看到這個改變。\nThe child's phone stops analysing and deletes the messages stored for it. The earlier mode applies again, so new messages reach your phone. If your child confirmed two-way capture during scores-only mode, it must be confirmed again on their phone first. Scores already received stay. Your child is told.", "The child's phone stops analysing and deletes the messages stored for it. The earlier mode applies again, so new messages reach your phone. If your child confirmed two-way capture during scores-only mode, it must be confirmed again on their phone first. Scores already received stay. Your child is told.")
    /** The child's phone agreed to upload, so after a switch-off capture stays off until the child allows it: the earlier mode does not simply apply again. */
    private val PARENT_OFF_BODY_UPLOAD get() = L("關閉後，子女手機會停止分析並刪除為分析儲存的訊息。因為子女之前選擇了手動上載，擷取會保持關閉，直到子女在自己的手機上再次允許；在此之前你不會收到新訊息。已收到的分數仍保留。子女會看到這個改變。\nThe child's phone stops analysing and deletes the messages stored for it. Because your child had chosen manual upload, capture will stay off until your child allows it again on their phone, so no new messages reach you until then. Scores already received stay. Your child is told.", "The child's phone stops analysing and deletes the messages stored for it. Because your child had chosen manual upload, capture will stay off until your child allows it again on their phone, so no new messages reach you until then. Scores already received stay. Your child is told.")
    /** This phone has the Play edition, but the child's may have the full one, which can send alerts without message text again once the child allows it. */
    private val PARENT_OFF_BODY_PLAY get() = L("關閉後，子女手機會停止分析並刪除為分析儲存的訊息，你不會再收到新的分數。已收到的分數仍保留。子女會看到這個改變。如子女手機使用會讀取 Instagram 的完整版，讀取會保持關閉，直到子女在自己的手機上允許；之後不含訊息文字的提醒可能傳到你的手機。", "Your child's phone stops analysing and deletes the messages stored for it, and you get no new scores. Scores already received stay. Your child is told. If your child's phone has the full edition, which can read Instagram, reading stays off until your child allows it on their own phone; alerts without message text may then reach your phone.")
    fun parentOffBody(method: String) = if (!GuardEngine.captureServicesAvailable) PARENT_OFF_BODY_PLAY else if (method == ScoresMethod.UPLOAD) PARENT_OFF_BODY_UPLOAD else PARENT_OFF_BODY
    val PARENT_NOTICE_PAUSED get() = L("子女手機未允許 Convoy 的通知，Convoy 已暫停。請在該手機開啟 Convoy 並允許通知。\nConvoy is paused on your child's phone because its notifications are not allowed. Open Convoy on that phone and allow notifications.", "Convoy is paused on your child's phone because its notifications are not allowed. Open Convoy on that phone and allow notifications.")
    val PARENT_CAPTURE_HELD get() = if (!GuardEngine.captureServicesAvailable) L("子女手機目前不讀取 Instagram。", "Your child's phone is not reading Instagram.") else L("子女手機的擷取已暫停，要等子女再次允許。\nCapture is paused until your child allows it again.", "Capture is paused until your child allows it again.")
    val SEND_FAILED get() = L("未能開啟。子女手機需要先回報模型有效，也請確認這部手機的儲存空間正常，然後重試。", "Could not turn it on. Your child's phone must first report a valid model; also check that this phone's storage is working, then try again.")
    val OFF_FAILED get() = L("未能關閉僅分數模式，設定沒有改變。請稍後重試。", "Could not turn off scores-only mode. Nothing changed. Please try again later.")
    val RESEND_FAILED get() = L("未能再次送出設定，請稍後重試。", "Could not send the settings again. Please try again later.")
    val RESEND get() = L("再次送出設定", "Send the settings again")
    val RESEND_HINT get() = L("子女手機一直沒有回覆這項設定。你可以再送出一次；子女手機收到相同的設定時不會要求重新同意。", "Your child's phone has not replied to this setting. You can send it again; when your child's phone gets the same setting it does not ask for agreement again.")
    val NO_TEXT_PLAIN get() = L("此提醒沒有附帶文字。", "This alert has no text with it.")

    // ---------------- collection method (parent) ----------------
    val METHOD_TITLE get() = L("收集方式 / How chats reach the analysis", "How chats reach the analysis")
    val METHOD_UPLOAD get() = L("手動上載 / Manual upload", "Manual upload")
    val METHOD_CAPTURE get() = L("自動擷取 / Automatic capture", "Automatic capture")
    fun methodName(method: String) = if (method == ScoresMethod.UPLOAD) METHOD_UPLOAD else METHOD_CAPTURE
    fun chooserLabel(method: String) = if (method == ScoresMethod.UPLOAD) L("手動上載（建議）/ Manual upload (recommended)", "Manual upload (recommended)") else METHOD_CAPTURE
    val METHOD_UPLOAD_BODY get() = L("子女自己從 Instagram 下載資料（「匯出你的資訊」），再在自己的手機匯入。本 App 不讀取 Instagram 的通知或畫面，所以沒有即時的關鍵字提醒，也沒有陌生人提醒。你仍然只會收到分數。\nYour child downloads their own data from Instagram (\"Export your information\") and imports it on their own phone. This app reads nothing from Instagram notifications or screens, so there are no real-time keyword alerts and no unapproved-contact alerts. You still receive scores only.", "Your child downloads their own data from Instagram (\"Export your information\") and imports it on their own phone. This app reads nothing from Instagram notifications or screens, so there are no real-time keyword alerts and no unapproved-contact alerts. You still receive scores only.")
    val METHOD_CAPTURE_BODY get() = L("本 App 讀取子女手機上的 Instagram 通知及對話畫面（現有方式）。你仍然只會收到分數。\nThis app reads Instagram notifications and conversation screens on your child's phone (the current way). You still receive scores only.", "This app reads Instagram notifications and conversation screens on your child's phone (the current way). You still receive scores only.")
    /** The warning, word for word as Derek read it (docs/superpowers/specs/2026-11-20-collection-method-design.md). */
    const val WARNING_ZH_TITLE = "自動擷取可能違反 Instagram 使用條款"
    const val WARNING_ZH_BODY = "此方式會讀取子女手機上的 Instagram 通知及對話畫面。Instagram 的使用條款禁止未經其許可以自動方式取得資料。子女的 Instagram 帳戶可能因此被限制或停用。Convoy 與 Meta 無關，亦未獲 Meta 批准。選擇此方式即表示你明白上述風險，並由你自行決定及承擔使用此方式的責任。如不接受，請改用「手動上載」。"
    const val WARNING_EN_TITLE = "Automatic capture may breach Instagram's Terms of Use"
    const val WARNING_EN_BODY = "This method reads Instagram notifications and conversation screens on your child's phone. Instagram's Terms of Use prohibit collecting information in an automated way without its permission. Your child's Instagram account could be restricted or disabled as a result. Convoy is independent of Meta and has no Meta approval. By choosing this method you confirm that you understand this risk and that the decision to use it, and the responsibility for it, are yours. If you do not accept this, choose Manual upload."
    val WARNING_ACK get() = both("我明白上述風險，並自行決定及承擔選擇自動擷取的責任。\nI understand the risk above, and the decision and the responsibility are mine.", "I understand the risk above, and the decision and the responsibility are mine.")
    val METHOD_CHANGE get() = L("更改收集方式 / Change method", "Change method")
    val METHOD_CHANGE_TITLE get() = L("更改收集方式？ / Change the method?", "Change the method?")
    val METHOD_CHANGE_POINTS get() = L("子女要在自己的手機上再次同意；在此之前維持原來的收集方式，你不能代替子女同意。子女同意後，手機上為分析儲存的訊息會被刪除。\nYour child must agree again on their own phone. Until then the earlier method stays in effect, and you cannot agree for them. When they agree, the messages stored for analysis on their phone are deleted.", "Your child must agree again on their own phone. Until then the earlier method stays in effect, and you cannot agree for them. When they agree, the messages stored for analysis on their phone are deleted.")
    val METHOD_SEND get() = L("確認並送出 / Confirm and send", "Confirm and send")
    val METHOD_FAILED get() = L("未能更改收集方式，設定沒有改變。請稍後重試。", "Could not change the method. Nothing changed. Please try again later.")
    val PLAY_EDITION get() = L("這個版本只使用子女自己從 Instagram 匯出的資料，不會讀取子女手機上的 Instagram 通知或畫面。開啟 AI 風險分析後，子女可以在自己的手機匯入資料，你只會收到風險分數。如子女手機使用完整版，該手機仍可能按子女的同意讀取 Instagram。\nThis edition works with your teen's own Instagram export and never reads Instagram notifications or screens on their phone. Turn on AI risk analysis so your teen can import their export on their phone; you receive risk scores only. If your teen's phone has the full edition, that phone may still read Instagram as your teen agreed.", "This edition works with your teen's own Instagram export and never reads Instagram notifications or screens on their phone. Turn on AI risk analysis so your teen can import their export on their phone; you receive risk scores only. If your teen's phone has the full edition, that phone may still read Instagram as your teen agreed.")
    // Two editions in one family.
    val CHILD_HAS_PLAY get() = L("子女手機使用 Google Play 版，只支援手動上載。這部手機不會收到即時的關鍵字或陌生人提醒，也不能使用雙向擷取或自動擷取。開啟 AI 風險分析後，子女可以在自己的手機匯入 Instagram 資料，你會收到風險分數。\nYour teen's phone has the Google Play edition, which supports manual upload only. This phone gets no real-time alerts about keywords or people not on the trusted list, and two-way or automatic capture cannot be used. Turn on AI risk analysis so your teen can import their Instagram export; you then receive risk scores.",
        "Your teen's phone has the Google Play edition, which supports manual upload only. This phone gets no real-time alerts about keywords or people not on the trusted list, and two-way or automatic capture cannot be used. Turn on AI risk analysis so your teen can import their Instagram export; you then receive risk scores.")
    val CHILD_HAS_GITHUB get() = L("子女手機使用並非來自 Google Play 的 Convoy 版本，這部手機使用 Google Play 版。有關關鍵字和未核准聯絡人的提醒會送到這部手機，但不含訊息文字。你也可以開啟 AI 風險分析，由子女在自己的手機匯入 Instagram 資料。\nYour teen's phone has a Convoy edition that is not from Google Play, and this phone has the Google Play edition. Alerts about keywords and unapproved contacts reach this phone, but without the message text. You can also turn on AI risk analysis, where your teen imports their Instagram export on their phone.",
        "Your teen's phone has a Convoy edition that is not from Google Play, and this phone has the Google Play edition. Alerts about keywords and unapproved contacts reach this phone, but without the message text. You can also turn on AI risk analysis, where your teen imports their Instagram export on their phone.")
    val PLAY_EDITION_TURN_ON get() = L("開啟 AI 風險分析 / Turn on AI risk analysis", "Turn on AI risk analysis")
    fun methodLine(method: String) = L("收集方式：${methodName(method)}\nMethod: ${if (method == ScoresMethod.UPLOAD) "Manual upload" else "Automatic capture"}", "Method: ${if (method == ScoresMethod.UPLOAD) "Manual upload" else "Automatic capture"}")
}

/** Child-side wording, bilingual in the style of the first-launch consent page. */
internal object ScoresChildCopy {
    val PARENT_VIEW_OPEN get() = L("家長看到甚麼 · What my parent sees", "What my parent sees")
    val PLAY_EDITION get() = L("這個版本只使用你自己從 Instagram 匯出的資料，不會讀取 Instagram 的通知或畫面。家長開啟 AI 風險分析並得到你同意後，你可以匯入自己的資料，家長只會收到風險分數。\nThis edition works with your own Instagram export and never reads Instagram notifications or screens. Once your parent turns on AI risk analysis and you agree, you can import your export; your parent receives risk scores only.", "This edition works with your own Instagram export and never reads Instagram notifications or screens. Once your parent turns on AI risk analysis and you agree, you can import your export; your parent receives risk scores only.")
    val PARENT_VIEW_NOTE get() = L("家長會收到這些分數、帳戶名稱和風險標籤，不會收到訊息文字。\nYour parent receives these scores, account names and risk labels, never message text.", "Your parent receives these scores, account names and risk labels, never message text.")
    val PARENT_VIEW_EMPTY get() = L("這個列表現在是空的：還沒有分數確認送達家長，或這部手機上的列表已被刪除。較早前已傳送的分數會留在家長手機，直至過期或由家長刪除。\nThis list is empty: no score is confirmed as received by your parent's phone yet, or the list on this phone was deleted. Scores that were sent earlier stay on your parent's phone until they expire or your parent deletes them.", "This list is empty: no score is confirmed as received by your parent's phone yet, or the list on this phone was deleted. Scores that were sent earlier stay on your parent's phone until they expire or your parent deletes them.")
    val PARENT_VIEW_WAITING get() = L("家長手機尚未確認收到部分較新的結果。在確認之前，這一頁顯示該手機上次確認收到的內容。\nYour parent's phone has not confirmed some newer results yet. Until it does, this page shows what that phone last confirmed.", "Your parent's phone has not confirmed some newer results yet. Until it does, this page shows what that phone last confirmed.")
    val PARENT_VIEW_LIST get() = L("最近傳送給家長的分數\nScores last sent to your parent", "Scores last sent to your parent")
    /** Paired by QR code: the list holds what the parent's phone confirmed, which can be older than what was sent. */
    val PARENT_VIEW_CONFIRMED get() = L("家長手機上次確認收到的分數\nScores your parent's phone last confirmed", "Scores your parent's phone last confirmed")
    val TITLE get() = L("AI 風險分析 / AI risk analysis", "AI risk analysis")
    val CONSENT_TITLE get() = both("先了解，再決定\nAI risk analysis: read first, then decide", "AI risk analysis: read first, then decide")
    val CONSENT_POINTS get() = listOf(
        both("分析什麼 / What is analysed", "What is analysed") to both("只分析本 App 已經讀取的 Instagram 一對一對話。從畫面讀取的對話無法與群組聊天區分，所以在這部手機上打開的群組聊天也可能被分析。在畫面上打開的群組聊天可能看似私人對話；這時群組名稱會當作帳戶名稱傳送。已知是群組的對話不會被分析。每個對話保留最近 14 天、最多 600 則訊息，存放在這部手機上。對話會分段分析，每段最多 30 則訊息，以最高分數為準。訊息太多或太長時，部分訊息可能要等下一次，或不會被分析；你和家長會看到有多少個對話受影響。\nOne-to-one Instagram chats that this app already reads are analysed. Chats read from the screen cannot be told apart from group chats, so a group chat that is opened on this phone may be analysed too. A group chat opened on the screen can look like a private chat. Its title is then sent as the account name. A chat known to be a group is not analysed. Up to 600 messages per conversation from the last 14 days are kept on this phone. A chat is analysed in parts of up to 30 messages, and the highest score counts. With very many or very long messages, some may wait for the next run or not be analysed; you and your parent then see how many chats that affects.", "One-to-one Instagram chats that this app already reads are analysed. Chats read from the screen cannot be told apart from group chats, so a group chat that is opened on this phone may be analysed too. A group chat opened on the screen can look like a private chat. Its title is then sent as the account name. A chat known to be a group is not analysed. Up to 600 messages per conversation from the last 14 days are kept on this phone. A chat is analysed in parts of up to 30 messages, and the highest score counts. With very many or very long messages, some may wait for the next run or not be analysed; you and your parent then see how many chats that affects."),
        both("在哪裡、何時 / Where and when", "Where and when") to both("分析在這部手機上進行，只在充電時運行。訊息不會為了分析而傳出這部手機。\nAnalysis runs on this phone, only while it is charging. Messages are not sent anywhere for analysis.", "Analysis runs on this phone, only while it is charging. Messages are not sent anywhere for analysis."),
        both("家長會收到 / What your parent receives", "What your parent receives") to both("你聊天對象的帳戶名稱、一個風險分數（或「需要檢視」）及時間；不含訊息文字的提醒；有多少個聊天被視為群組或只分析了一部分；以及分析是開啟、暫停還是已撤回。\nThe account name of who you chat with, a risk score (or \"needs review\") and the time; alerts without message text; how many chats were set aside as groups or analysed only in part; and whether analysis is on, paused or withdrawn.", "The account name of who you chat with, a risk score (or \"needs review\") and the time; alerts without message text; how many chats were set aside as groups or analysed only in part; and whether analysis is on, paused or withdrawn."),
        both("風險標籤 / Risk labels", "Risk labels") to both("這部手機會用固定的字詞規則檢查對方傳來的訊息，並可在分數旁附上標籤：要求保密、索取相片、要求轉用其他應用程式、約單獨見面、提及金錢或禮物、威脅公開內容。標籤不含訊息文字，可能出錯。\nThis phone checks the messages the other person sent against fixed word patterns and can attach labels to a score: asks for secrecy, asks for photos, asks to move to another app, asks to meet in person, mentions money or gifts, threatens to share. A label carries no message text and can be wrong.", "This phone checks the messages the other person sent against fixed word patterns and can attach labels to a score: asks for secrecy, asks for photos, asks to move to another app, asks to meet in person, mentions money or gifts, threatens to share. A label carries no message text and can be wrong."),
        both("家長不會收到 / What your parent does not receive", "What your parent does not receive") to both("家長不會收到你的訊息。在這個模式下，新訊息不再傳給家長。\nYour parent does not receive your messages. In this mode new messages are no longer sent to them.", "Your parent does not receive your messages. In this mode new messages are no longer sent to them."),
        both("分數可能出錯 / Scores can be wrong", "Scores can be wrong") to both("這個模型用虛構的對話、經同意收集的少量真實誘騙對話、開發者自己的普通聊天，以及研究資料集 PAN-12 的聊天來訓練及測試。它兩個方向都可能出錯：可能把普通對話評為有風險，也可能漏掉真正的問題，尤其無法可靠分辨成年人之間的性對話與誘騙。沒有證據顯示它能可靠偵測真正的誘騙。分數只是一個訊號。\nThe model was trained and tested on invented chats, a small number of real grooming chats collected with consent, the developer's own ordinary chats, and chats from the PAN-12 research collection. It can be wrong in both directions: it can score an ordinary chat as risky and miss a real problem, and it cannot reliably tell sexual conversation between adults from grooming. It is not shown to detect real grooming reliably. A score is only a signal.", "The model was trained and tested on invented chats, a small number of real grooming chats collected with consent, the developer's own ordinary chats, and chats from the PAN-12 research collection. It can be wrong in both directions: it can score an ordinary chat as risky and miss a real problem, and it cannot reliably tell sexual conversation between adults from grooming. It is not shown to detect real grooming reliably. A score is only a signal."),
        both("你的控制 / Your controls", "Your controls") to both("你可以隨時暫停，家長會被告知。你也可以撤回同意：這部手機上儲存的訊息會被刪除，家長會被告知；已經傳給家長的分數仍留在家長手機。\nYou can pause at any time and your parent is told. You can withdraw: the messages stored on this phone are deleted and your parent is told. Scores already sent stay on your parent's phone.", "You can pause at any time and your parent is told. You can withdraw: the messages stored on this phone are deleted and your parent is told. Scores already sent stay on your parent's phone."),
        both("重要 / Please note", "Please note") to both("本功能未獲 Meta 批准，也不代表已通過法律審核。選擇「暫時不要」不會儲存或分析任何內容，原有的運作方式繼續。\nNot approved by Meta and not legally cleared. Choosing \"Not now\" stores and analyses nothing, and the earlier behaviour continues.", "Not approved by Meta and not legally cleared. Choosing \"Not now\" stores and analyses nothing, and the earlier behaviour continues.")
    )
    /** On the page for a child who agreed to older wording, "Not now" must not promise the earlier mode: nothing is sent as text either way. */
    /** The page for [method], the one the parent asked for: its own first point says how chats reach the analysis; upload words replace the capture-only first point. */
    fun consentPoints(reconsent: Boolean, method: String = ScoresMethod.CAPTURE): List<Pair<String, String>> {
        val base = consentBasePoints(reconsent)
        if (!GuardEngine.captureServicesAvailable) return listOf(PLAY_METHOD_POINT, UPLOAD_ANALYSED_POINT) + base.drop(1).map { if (it.first == NOT_RECEIVED_TITLE) it.first to PLAY_NOT_RECEIVED else if (!reconsent && it == base.last()) it.first to PLAY_NOT_NOW else it }
        return if (method == ScoresMethod.UPLOAD) listOf(UPLOAD_METHOD_POINT, UPLOAD_ANALYSED_POINT) + base.drop(1) else listOf(CAPTURE_METHOD_POINT) + base.take(3) + CAPTURE_ALERTS_POINT + base.drop(3)
    }
    private val NOT_RECEIVED_TITLE get() = both("家長不會收到 / What your parent does not receive", "What your parent does not receive")
    private val PLAY_NOT_RECEIVED get() = both("家長不會收到你的訊息。訊息文字留在這部手機。\nYour parent does not receive your messages. Message text stays on this phone.", "Your parent does not receive your messages. Message text stays on this phone.")
    private val PLAY_NOT_NOW get() = both("本功能未獲 Meta 批准，也不代表已通過法律審核。選擇「暫時不要」不會儲存或分析任何內容，也不會傳送訊息或分數給家長。\nNot approved by Meta and not legally cleared. Choosing \"Not now\" stores and analyses nothing, and no messages or scores are sent to your parent.", "Not approved by Meta and not legally cleared. Choosing \"Not now\" stores and analyses nothing, and no messages or scores are sent to your parent.")
    private val PLAY_METHOD_POINT get() = both("收集方式：手動上載 / Method: manual upload", "Method: manual upload") to both("這個版本只使用手動上載。你自己從 Instagram 下載資料，再在這部手機匯入。本 App 不讀取 Instagram 的通知或畫面。\nThis edition uses manual upload only. You download your own data from Instagram and import it on this phone. This app reads nothing from Instagram notifications or screens.", "This edition uses manual upload only. You download your own data from Instagram and import it on this phone. This app reads nothing from Instagram notifications or screens.")
    private val UPLOAD_METHOD_POINT get() = both("收集方式：手動上載 / Method: manual upload", "Method: manual upload") to both("你的家長選擇了手動上載。你自己從 Instagram 下載資料，再在這部手機匯入。本 App 不讀取 Instagram 的通知或畫面，所以你可以關閉「通知存取」和「無障礙」（本 App 不能代你關閉）。這個方式沒有即時的關鍵字提醒，也沒有陌生人提醒。\nYour parent chose manual upload. You download your own data from Instagram and import it on this phone. This app reads nothing from Instagram notifications or screens, so you may switch off Notification access and Accessibility (the app cannot switch them off for you). There are no real-time keyword alerts and no unapproved-contact alerts.", "Your parent chose manual upload. You download your own data from Instagram and import it on this phone. This app reads nothing from Instagram notifications or screens, so you may switch off Notification access and Accessibility (the app cannot switch them off for you). There are no real-time keyword alerts and no unapproved-contact alerts.")
    private val UPLOAD_ANALYSED_POINT get() = both("分析什麼 / What is analysed", "What is analysed") to both("只分析你匯入的 Instagram 資料檔（JSON 格式）裡的一對一對話；群組聊天不會被分析。每個對話保留最近 14 天、最多 600 則訊息，存放在這部手機上。對話會分段分析，每段最多 30 則訊息，以最高分數為準。訊息太多或太長時，部分訊息可能要等下一次，或不會被分析；你和家長會看到有多少個對話受影響。你選擇的檔案只會被讀取，不會被複製到本 App 的儲存空間。\nOnly one-to-one chats in the Instagram file (JSON format) you import are analysed; group chats are not. Up to 600 messages per conversation from the last 14 days are kept on this phone. A chat is analysed in parts of up to 30 messages, and the highest score counts. With very many or very long messages, some may wait for the next run or not be analysed; you and your parent then see how many chats that affects. The file you pick is only read, never copied into this app's storage.", "Only one-to-one chats in the Instagram file (JSON format) you import are analysed; group chats are not. Up to 600 messages per conversation from the last 14 days are kept on this phone. A chat is analysed in parts of up to 30 messages, and the highest score counts. With very many or very long messages, some may wait for the next run or not be analysed; you and your parent then see how many chats that affects. The file you pick is only read, never copied into this app's storage.")
    /** Only under automatic capture: manual upload raises no alerts. */
    private val CAPTURE_ALERTS_POINT get() = both("不含文字的提醒 / Alerts without text", "Alerts without text") to both("訊息如含有某些字詞，家長會收到提醒，你自己寫的訊息也一樣。提醒有聊天對象的帳戶名稱；如果訊息是你寫的，提醒會說明；提醒不含訊息文字。如已知是群組聊天，提醒只會有寫訊息的人的名稱或「群組聊天」，不會有群組名稱。\nA message with certain words sends your parent an alert, also when you wrote it. The alert names the account you chat with and, if you wrote the message, says so. It never has the text. For a chat known to be a group it gives only the writer's name or \"group chat\", never the group's title.", "A message with certain words sends your parent an alert, also when you wrote it. The alert names the account you chat with and, if you wrote the message, says so. It never has the text. For a chat known to be a group it gives only the writer's name or \"group chat\", never the group's title.")
    private val CAPTURE_METHOD_POINT get() = both("收集方式：自動擷取 / Method: automatic capture", "Method: automatic capture") to both("你的家長選擇了自動擷取：本 App 讀取你手機上 Instagram 的通知及對話畫面。這可能違反 Instagram 的使用條款，你的 Instagram 帳戶可能因此被限制或停用。本 App 與 Meta 無關，亦未獲 Meta 批准。\nYour parent chose automatic capture: this app reads Instagram notifications and conversation screens on your phone. This may breach Instagram's Terms of Use, and your Instagram account could be restricted or disabled. This app is independent of Meta and has no Meta approval.", "Your parent chose automatic capture: this app reads Instagram notifications and conversation screens on your phone. This may breach Instagram's Terms of Use, and your Instagram account could be restricted or disabled. This app is independent of Meta and has no Meta approval.")
    private fun consentBasePoints(reconsent: Boolean): List<Pair<String, String>> = if (!reconsent) CONSENT_POINTS else CONSENT_POINTS.dropLast(1) + (
        both("重要 / Please note", "Please note") to both("本功能未獲 Meta 批准，也不代表已通過法律審核。選擇「暫時不要」不會儲存或分析任何內容，也不會傳送你的訊息文字給家長；不含文字的提醒仍會傳給家長。\nNot approved by Meta and not legally cleared. Choosing \"Not now\" stores and analyses nothing, and no message text is sent to your parent; alerts without text still go to your parent.", "Not approved by Meta and not legally cleared. Choosing \"Not now\" stores and analyses nothing, and no message text is sent to your parent; alerts without text still go to your parent."))
    val METHOD_CARD_TITLE get() = both("家長更改了收集方式 / Your parent changed the method", "Your parent changed the method")
    val METHOD_CARD_BODY get() = both("你同意之前，原來的方式繼續。請閱讀並決定。\nUntil you agree, the earlier method stays in effect. Please read and decide.", "Until you agree, the earlier method stays in effect. Please read and decide.")
    val UPLOAD_ON_TITLE get() = L("手動上載已開啟 / Manual upload is on", "Manual upload is on")
    val UPLOAD_ON_NOTE get() = if (!GuardEngine.captureServicesAvailable) L("本 App 不讀取 Instagram 的通知或畫面。\nThis app reads nothing from Instagram notifications or screens.", "This app reads nothing from Instagram notifications or screens.") else L("本 App 不讀取 Instagram 的通知或畫面。你現在可以到 Android 設定關閉「通知存取」和「無障礙」；本 App 不能代你關閉。\nThis app reads nothing from Instagram notifications or screens. You may now switch off Notification access and Accessibility in Android settings; the app cannot do it for you.", "This app reads nothing from Instagram notifications or screens. You may now switch off Notification access and Accessibility in Android settings; the app cannot do it for you.")
    val IMPORT_EXPORT_ROW get() = L("匯入 Instagram 資料 / Import Instagram export", "Import Instagram export")
    val IMPORT_EXPORT_DESC get() = L("選取 Instagram「匯出你的資訊」得到的 JSON 格式 .zip，或其中一個 message_N.json。不支援 HTML 格式。檔案只會被讀取，不會被複製。\nPick the .zip from Instagram's \"Export your information\" in JSON format, or one message_N.json from it. HTML exports are not supported. The file is only read, never copied.", "Pick the .zip from Instagram's \"Export your information\" in JSON format, or one message_N.json from it. HTML exports are not supported. The file is only read, never copied.")
    /** Instagram's own export tool (Accounts Centre). A fixed https string: nothing about the child or the family goes into it. */
    const val EXPORT_TOOL_URL = "https://accountscenter.instagram.com/info_and_permissions/dyi"
    val EXPORT_GUIDE_TITLE get() = L("如何取得 Instagram 資料檔 / How to get your Instagram file", "How to get your Instagram file")
    val EXPORT_GUIDE_STEPS get() = listOf(
        L("在上載卡按「開啟 Instagram 匯出頁面」，選擇你的 Instagram 個人檔案。\nOn the upload card, tap \"Open Instagram's export page\", then choose your Instagram profile.", "On the upload card, tap \"Open Instagram's export page\", then choose your Instagram profile."),
        L("選「匯出到裝置」。\nChoose \"Export to device\".", "Choose \"Export to device\"."),
        L("資料：只選「訊息」。\nInformation: Messages only.", "Information: Messages only."),
        L("日期範圍：最近一星期（第一次可選最近一個月）。\nDate range: last week (last month the first time).", "Date range: last week (last month the first time)."),
        L("格式：選「JSON」，不要選 HTML（Convoy 不能讀取 HTML）；媒體品質：低。然後開始匯出。\nFormat: JSON, not HTML (Convoy cannot read HTML); media quality: Low. Then start the export.", "Format: JSON, not HTML (Convoy cannot read HTML); media quality: Low. Then start the export."),
        L("Instagram 通知檔案已準備好後，下載檔案，再回到這裡按「匯入 Instagram 資料」。\nWhen Instagram says the file is ready, download it, then come back here and tap \"Import Instagram export\".", "When Instagram says the file is ready, download it, then come back here and tap \"Import Instagram export\"."),
        L("匯入完成後，可以從手機刪除下載的檔案；它沒有加密，任何能打開它的人都看得到你的訊息。\nAfter importing, you can delete the downloaded file from your phone. It is not encrypted, so anyone who can open it can read your messages.", "After importing, you can delete the downloaded file from your phone. It is not encrypted, so anyone who can open it can read your messages.")
    )
    val EXPORT_GUIDE_NOTE get() = L("Instagram 準備檔案可能需時數分鐘至數小時，有時更長；準備好後有四天時間下載。Instagram 的按鈕名稱可能略有不同。\nInstagram may take minutes to hours, sometimes longer, to prepare the file, and gives you four days to download it. Instagram's button names may differ slightly.", "Instagram may take minutes to hours, sometimes longer, to prepare the file, and gives you four days to download it. Instagram's button names may differ slightly.")
    val EXPORT_OPEN get() = L("開啟 Instagram 匯出頁面 / Open Instagram's export page", "Open Instagram's export page")
    // Optional repeating export (Meta's own feature, Meta's documented link parameters). The provider names are the two Meta's guide documents.
    private fun cloudUrl(service: String) = "$EXPORT_TOOL_URL?source=external&account_type=1&import_service=$service&sections[0]=IG_MESSAGES&format=JSON&date_range=LAST_WEEK&schedule_frequency=ONCE_A_WEEK_FOR_ONE_YEAR&locale_override=en_US"
    val CLOUD_GOOGLE_DRIVE_URL = cloudUrl("GoogleDrive")
    val CLOUD_DROPBOX_URL = cloudUrl("Dropbox")
    val CLOUD_TITLE get() = L("可選：每星期自動匯出到你自己的雲端硬碟 / Optional: a weekly export to your own cloud drive", "Optional: a weekly export to your own cloud drive")
    val CLOUD_NOTICE get() = L("這是 Instagram（Meta）自己的功能，不是 Convoy 的功能。設定後，你的訊息副本會存放在你自己的雲端硬碟（Google Drive 或 Dropbox），受該服務的條款約束。Instagram 會要求你輸入 Instagram 密碼；Convoy 不會看到你的密碼。匯入仍然要用上載卡的「匯入 Instagram 資料」選取檔案。\nThis is Instagram's (Meta's) own feature, not Convoy's. Once set up, a copy of your messages sits in your own cloud drive (Google Drive or Dropbox), under that provider's terms. Instagram asks for your Instagram password; Convoy never sees it. Importing still happens through \"Import Instagram export\" on the upload card.", "This is Instagram's (Meta's) own feature, not Convoy's. Once set up, a copy of your messages sits in your own cloud drive (Google Drive or Dropbox), under that provider's terms. Instagram asks for your Instagram password; Convoy never sees it. Importing still happens through \"Import Instagram export\" on the upload card.")
    val CLOUD_GOOGLE_DRIVE get() = L("每週匯出到 Google Drive / Weekly export to Google Drive", "Weekly export to Google Drive")
    val CLOUD_DROPBOX get() = L("每週匯出到 Dropbox / Weekly export to Dropbox", "Weekly export to Dropbox")
    val CLOUD_CONFIRM_TITLE get() = L("前往 Instagram 設定每週匯出？ / Set up a weekly export on Instagram?", "Set up a weekly export on Instagram?")
    val CLOUD_CONFIRM get() = L("前往 Instagram / Go to Instagram", "Go to Instagram")
    val EXPORT_LINK_MISSING get() = L("找不到可以開啟這個連結的 App。\nNo app on this phone can open the link.", "No app on this phone can open the link.")
    /**
     * The picker opens at Downloads and lists zip, JSON and HTML (HTML so that the app can say why it is refused). A convenience only:
     * the import still sniffs the content and refuses anything else. octet-stream stays in because some providers label a downloaded .zip that way.
     */
    val EXPORT_MIME_TYPES = arrayOf("application/zip", "application/x-zip-compressed", "application/json", "text/html", "application/octet-stream")
    val DOWNLOADS_URI: Uri = android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download")
    fun exportPicker(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        .putExtra(Intent.EXTRA_MIME_TYPES, EXPORT_MIME_TYPES).putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, DOWNLOADS_URI)
    val REMINDER_TITLE get() = L("Convoy · 是時候更新 Instagram 資料", "Convoy · Time to refresh your Instagram export")
    val REMINDER_TEXT get() = L("你已超過 7 天沒有匯入完整的 Instagram .zip。打開 Convoy，按指引再下載及匯入一份新的資料。\nYou have not imported a whole Instagram .zip for more than 7 days. Open Convoy and follow the guide to download and import a fresh export.", "You have not imported a whole Instagram .zip for more than 7 days. Open Convoy and follow the guide to download and import a fresh export.")
    // The parent asked for a fresh export: no content, and the parent is not told whether it was seen.
    val REQUEST_TITLE get() = L("Convoy · 你的家長請你更新 Instagram 資料", "Convoy · Your parent asks you to refresh your Instagram export")
    val REQUEST_TEXT get() = L("打開 Convoy，按指引下載及匯入一份新的資料。\nOpen Convoy and follow the guide to download and import a fresh export.", "Open Convoy and follow the guide to download and import a fresh export.")
    val REQUEST_CARD_TITLE get() = L("你的家長請你更新 Instagram 資料 / Your parent asks you to refresh your Instagram export", "Your parent asks you to refresh your Instagram export")
    val EXPORT_RUNNING get() = L("正在讀取檔案…\nReading the file…", "Reading the file…")
    val EXPORT_CANCEL get() = L("取消匯入 / Cancel import", "Cancel import")
    val KEY_CHANGED_TITLE get() = L("Convoy · 請再匯入 Instagram 資料 (Please import again)", "Convoy · Please import again")
    val KEY_CHANGED_TEXT get() = L("家庭金鑰已更新，這部手機上已匯入的訊息不能再使用，並會刪除。請再匯入一次。\nThe family key changed. The messages imported on this phone can no longer be used and are deleted. Please import again.", "The family key changed. The messages imported on this phone can no longer be used and are deleted. Please import again.")
    val RECONSENT_NOTICE_TITLE get() = L("Convoy · 請再次決定 (Please decide again)", "Convoy · Please decide again")
    val RECONSENT_NOTICE_TEXT get() = L("AI 風險分析的說明已更新，分析已停止，為分析儲存的訊息已刪除。打開 Convoy 閱讀並決定。\nThe explanation of AI risk analysis was updated. Analysis has stopped and the messages stored for it were deleted. Open Convoy to read it and decide.", "The explanation of AI risk analysis was updated. Analysis has stopped and the messages stored for it were deleted. Open Convoy to read it and decide.")
    val EXPORT_PICKER_MISSING get() = L("找不到檔案選擇器。\nNo file picker is available.", "No file picker is available.")
    /** Title and body for the outcome of an import; every failure says that nothing was stored. */
    /** [noticeOff]: the app's own notifications are off, which is what refused the import. */
    fun exportResult(s: ImportSummary, noticeOff: String? = null): Pair<String, String> = when (s.result) {
        ImportResult.OK -> if (s.conversations + s.unclear == 0) (L("沒有可分析的對話 / No chats to analyse", "No chats to analyse") to L("這個檔案裡沒有可以分析的訊息（群組聊天 ${s.groups} 個已略過）。\nNo messages to analyse in this file (${s.groups} group chats were skipped).", "No messages to analyse in this file (${s.groups} group chats were skipped)."))
            else {
                val zh = if (s.unclear == 0) "" else "另有 ${s.unclear} 個對話沒有分析，因為檔案分不出當中的兩個人；家長會看到「需要檢視」。"
                val en = if (s.unclear == 0) "" else " ${s.unclear} more chats were not analysed, because the file does not tell the two people in them apart; your parent sees \"needs review\"."
                val zhOne = if (s.whole) "" else "這只是一個對話檔案，不是完整的 .zip，所以每週提醒會繼續。"
                val enOne = if (s.whole) "" else " This was one message file, not the whole .zip, so the weekly reminder stays."
                val english = "${s.conversations} one-to-one chats, ${s.messages} new messages; ${s.groups} group chats skipped.$en Analysis runs while the phone is charging. You can now delete the downloaded file from your phone.$enOne"
                L("已匯入 / Imported", "Imported") to L("${s.conversations} 個一對一對話，新增 ${s.messages} 則訊息；略過群組聊天 ${s.groups} 個。${zh}分析會在手機充電時進行。你現在可以從手機刪除下載的檔案。$zhOne\n$english", english)
            }
        ImportResult.NOTHING_FOUND -> L("找不到訊息 / No messages found", "No messages found") to L("這個檔案裡沒有 Instagram 訊息檔（message_N.json）。沒有儲存任何內容。\nNo Instagram message files were found. Nothing was stored.", "No Instagram message files were found. Nothing was stored.")
        ImportResult.NOT_ALLOWED -> L("現在不能匯入 / Cannot import now", "Cannot import now") to if (noticeOff != null) L("$noticeOff。請先允許 Convoy 的通知，再匯入一次。沒有儲存任何內容。", "$noticeOff. Allow Convoy's notifications, then import again. Nothing was stored.") else L("需要你已同意手動上載，而且分析沒有暫停、私人時間已結束、模型有效。沒有儲存任何內容。\nYou must have agreed to manual upload, analysis must not be paused, private time must be over, and the model must be valid. Nothing was stored.", "You must have agreed to manual upload, analysis must not be paused, private time must be over, and the model must be valid. Nothing was stored.")
        ImportResult.TOO_LARGE -> L("檔案太大 / The file is too large", "The file is too large") to L("檔案或其內容超過上限。請只下載訊息（不含相片和影片）。沒有儲存任何內容。\nThe file or its contents are over the limit. Download messages only, without photos and videos. Nothing was stored.", "The file or its contents are over the limit. Download messages only, without photos and videos. Nothing was stored.")
        ImportResult.TOO_MANY_ENTRIES -> L("檔案裡的項目太多 / Too many items in the file", "Too many items in the file") to L("請只下載訊息，或選取其中一個對話的檔案。沒有儲存任何內容。\nDownload messages only, or pick one conversation's file. Nothing was stored.", "Download messages only, or pick one conversation's file. Nothing was stored.")
        ImportResult.UNSAFE_ENTRY -> L("檔案不安全 / The file is not safe", "The file is not safe") to L("壓縮檔裡有不安全的檔案路徑，所以整個檔案被拒絕。沒有儲存任何內容。\nThe archive contains an unsafe file path, so the whole file was refused. Nothing was stored.", "The archive contains an unsafe file path, so the whole file was refused. Nothing was stored.")
        ImportResult.MALFORMED -> L("不是有效的 Instagram 資料檔 / Not a valid Instagram file", "Not a valid Instagram file") to L("檔案損壞，或不是 Instagram 的訊息檔。沒有儲存任何內容。\nThe file is damaged or is not an Instagram message file. Nothing was stored.", "The file is damaged or is not an Instagram message file. Nothing was stored.")
        ImportResult.TEEN_UNKNOWN -> L("分不出哪一位是你 / Cannot tell which one is you", "Cannot tell which one is you") to L("Convoy 分不出這個檔案裡哪一位是你。請再向 Instagram 要求匯出一次，格式選「JSON」，然後選取整個 .zip。沒有儲存任何內容。\nConvoy cannot tell which person is you in this file. Ask Instagram for the export again, choose the JSON format, and pick the whole .zip. Nothing was stored.", "Convoy cannot tell which person is you in this file. Ask Instagram for the export again, choose the JSON format, and pick the whole .zip. Nothing was stored.")
        ImportResult.HTML_FORMAT -> L("這是 HTML 格式 / This is an HTML export", "This is an HTML export") to L("Convoy 只能讀取 JSON 格式，因為 HTML 檔沒有列出每個對話有哪些人。請在 Instagram 的匯出頁面把「格式」選為「JSON」，再匯入新的檔案；步驟見「如何取得 Instagram 資料檔」。沒有儲存任何內容，你可以刪除這個檔案。\nConvoy reads only the JSON format, because an HTML file does not list who is in each chat. On Instagram's export page set Format to JSON, then import the new file; the steps are under \"How to get your Instagram file\". Nothing was stored, and you can delete this file.", "Convoy reads only the JSON format, because an HTML file does not list who is in each chat. On Instagram's export page set Format to JSON, then import the new file; the steps are under \"How to get your Instagram file\". Nothing was stored, and you can delete this file.")
        ImportResult.TIMED_OUT -> L("匯入時間太長 / The import took too long", "The import took too long") to L("讀取這個檔案用了超過 ${InstagramImport.MAX_MS / 60_000L} 分鐘，所以已停止。沒有儲存任何內容。請先把檔案下載到手機，再試一次。\nReading this file took more than ${InstagramImport.MAX_MS / 60_000L} minutes, so it was stopped. Nothing was stored. Download the file to this phone first, then try again.", "Reading this file took more than ${InstagramImport.MAX_MS / 60_000L} minutes, so it was stopped. Nothing was stored. Download the file to this phone first, then try again.")
        ImportResult.CANCELLED -> L("已取消匯入 / Import cancelled", "Import cancelled") to L("沒有儲存任何內容。\nNothing was stored.", "Nothing was stored.")
        ImportResult.TOO_OLD -> L("訊息都超過 ${RiskLimits.DAYS} 天 / All messages are older than ${RiskLimits.DAYS} days", "All messages are older than ${RiskLimits.DAYS} days") to L("這個檔案裡的一對一對話都沒有最近 ${RiskLimits.DAYS} 天內的訊息，所以沒有儲存任何訊息。請再向 Instagram 要求下載一份較新的資料。\nNone of the one-to-one chats in this file has a message from the last ${RiskLimits.DAYS} days, so no messages were stored. Request a newer export from Instagram.", "None of the one-to-one chats in this file has a message from the last ${RiskLimits.DAYS} days, so no messages were stored. Request a newer export from Instagram.")
        ImportResult.IO_ERROR -> L("讀取檔案時出錯 / Could not read the file", "Could not read the file") to L("檔案可能已移動，或儲存裝置中斷了。沒有儲存任何內容，請重試。\nThe file may have moved or the storage was interrupted. Nothing was stored. Try again.", "The file may have moved or the storage was interrupted. Nothing was stored. Try again.")
    }
    val RECONSENT_CARD_TITLE get() = both("請再次決定 / Please decide again", "Please decide again")
    val RECONSENT_CARD_BODY get() = both("說明文字已更新。你同意之前，不會儲存或分析任何內容，也不會傳送你的訊息文字給家長。\nThe explanation was updated. Until you agree, nothing is stored or analysed and no message text is sent to your parent.", "The explanation was updated. Until you agree, nothing is stored or analysed and no message text is sent to your parent.")
    val AGREE get() = both("我同意 / I agree", "I agree")
    val NOT_NOW get() = both("暫時不要 / Not now", "Not now")
    val CARD_TITLE get() = both("需要你的決定 / Your decision is needed", "Your decision is needed")
    val CARD_BODY get() = both("家長開啟了 AI 風險分析。你同意之前，不會儲存或分析任何內容。\nYour parent turned on AI risk analysis. Nothing is stored or analysed until you agree.", "Your parent turned on AI risk analysis. Nothing is stored or analysed until you agree.")
    /** Capture is also held off: one card says both. */
    val CARD_HELD get() = both("在你決定之前，Convoy 不會讀取 Instagram；選「暫時不要」也一樣。\nConvoy reads nothing from Instagram until you decide, and also if you choose \"Not now\".", "Convoy reads nothing from Instagram until you decide, and also if you choose \"Not now\".")
    val CARD_ACTION get() = L("閱讀並決定 / Read and decide", "Read and decide")

    val STATUS_RUNS get() = L("在這部手機上、充電時運行。\nRuns on this phone while charging.", "Runs on this phone while charging.")
    val STATUS_PARENT_SEES get() = L("家長會看到你和誰聊天及風險分數，看不到你的訊息。\nYour parent sees who you chat with and a risk score. They do not see your messages.", "Your parent sees who you chat with and a risk score. They do not see your messages.")

    enum class StatusState(private val zhLabel: String, private val enLabel: String, val icon: String) {
        ON("開啟 / ON", "ON", "check-circle"), PAUSED("已暫停 / PAUSED", "PAUSED", "clock"), WAITING("等待同意 / WAITING", "WAITING", "info"), RECONSENT("需要再次同意 / AGREE AGAIN", "AGREE AGAIN", "info"),
        WITHDRAWN("已撤回 / WITHDRAWN", "WITHDRAWN", "x"), MODEL_MISSING("缺少模型 / MODEL MISSING", "MODEL MISSING", "shield-warning"),
        NOT_AVAILABLE("此手機不適用 / NOT AVAILABLE", "NOT AVAILABLE", "lock-key"), ENGINE_UNAVAILABLE("分析功能未能啟動 / ENGINE UNAVAILABLE", "ENGINE UNAVAILABLE", "shield-warning"),
        NOT_RUNNING("未運作 / NOT RUNNING", "NOT RUNNING", "info");
        val label: String get() = L(zhLabel, enLabel)
    }
    fun statusState(s: RiskChildStatus): StatusState = when {
        s.modelState == "unsupported_device" -> StatusState.NOT_AVAILABLE
        s.modelState == "engine_unavailable" -> StatusState.ENGINE_UNAVAILABLE
        s.consent == "withdrawn" -> StatusState.WITHDRAWN
        s.consent == "none" -> StatusState.WAITING
        s.consent == "reconsent" -> StatusState.RECONSENT
        s.paused -> StatusState.PAUSED
        s.modelState != "valid" -> StatusState.MODEL_MISSING
        s.active -> StatusState.ON
        else -> StatusState.NOT_RUNNING
    }
    val UNTIL_AGREE_AGAIN get() = L("說明文字已更新，需要你再次同意。你同意之前，不會儲存或分析任何內容，也不會把你的訊息文字傳給家長。你也可以撤回同意。\nThe explanation was updated, so we need you to agree again. Until you do, nothing is stored or analysed and no message text is sent to your parent. You can also withdraw.", "The explanation was updated, so we need you to agree again. Until you do, nothing is stored or analysed and no message text is sent to your parent. You can also withdraw.")
    /** While capture is held after a switch-off that followed manual upload: for the ongoing notice and the child's status line. */
    val HELD_STATUS get() = L("Convoy 暫時不讀取 Instagram：你之前選擇了手動上載，要等你在 App 內同意後才會再讀取，家長暫時不會收到你的訊息。\nConvoy is not reading Instagram: you had chosen manual upload, so it waits for your agreement in the app. Your parent does not receive your messages meanwhile.", "Convoy is not reading Instagram: you had chosen manual upload, so it waits for your agreement in the app. Your parent does not receive your messages meanwhile.")
    private val UNTIL_AGREE_HELD get() = L("你同意之前，不會儲存或分析任何內容，Convoy 也不會讀取 Instagram，因為你之前選擇了手動上載。\nUntil you agree, nothing is stored or analysed and capture stays off, because you had chosen manual upload.", "Until you agree, nothing is stored or analysed and capture stays off, because you had chosen manual upload.")
    val UNTIL_AGREE get() = L("你同意之前，不會儲存或分析任何內容，原有的運作方式繼續：你的家長仍會像以往一樣收到訊息。\nUntil you agree, nothing is stored or analysed and the earlier mode continues, so your parent still receives messages as before.", "Until you agree, nothing is stored or analysed and the earlier mode continues, so your parent still receives messages as before.")
    private val PARENT_GETS_NO_TEXT get() = L("家長不會收到你的訊息文字，只會收到不含文字的提醒。\nYour parent does not receive your message text, only alerts without text.", "Your parent does not receive your message text, only alerts without text.")
    private val UNTIL_AGREE_PLAY get() = L("你同意之前，不會儲存或分析任何內容，也不會傳送訊息或分數給家長。", "Until you agree, nothing is stored or analysed, and no messages or scores are sent to your parent.")
    /** After "the messages stored on this phone": a deletion that failed is not called done. */
    private fun goneZh(notDeleted: Boolean) = if (notDeleted) "仍未刪除（App 會自動再試）" else "已刪除"
    private fun goneEn(notDeleted: Boolean) = if (notDeleted) "are not deleted yet (the app tries again by itself)" else "were deleted"
    /** What is and is not happening in each state. [upload]: chats arrive by import only. [noticeOff]: why analysis is paused, when the app's own notifications are off. Never says the parent does not see messages unless that is true. */
    fun statusLines(st: StatusState, consent: String, held: Boolean = false, upload: Boolean = false, noticeOff: String? = null, notDeleted: Boolean = false): List<String> = when (st) {
        StatusState.ON -> listOf(STATUS_RUNS, STATUS_PARENT_SEES)
        StatusState.WAITING -> listOf(if (!GuardEngine.captureServicesAvailable) UNTIL_AGREE_PLAY else if (held) UNTIL_AGREE_HELD else UNTIL_AGREE)
        StatusState.RECONSENT -> listOf(UNTIL_AGREE_AGAIN, PARENT_GETS_NO_TEXT)
        StatusState.PAUSED -> listOf(L("暫停期間不會儲存或分析任何訊息，家長已被告知你暫停了。不含文字的提醒仍會傳給家長，家長不會收到你的訊息文字。\nWhile paused no messages are stored or analysed, and your parent is told you paused. Alerts without text still go to your parent, who does not receive your message text.", "While paused no messages are stored or analysed, and your parent is told you paused. Alerts without text still go to your parent, who does not receive your message text."))
        StatusState.WITHDRAWN -> listOf(L("你已撤回同意：分析已停止，這部手機上儲存的訊息${goneZh(notDeleted)}，家長已被告知。在家長關閉僅分數模式之前，家長不會收到訊息文字，只會收到不含文字的提醒。\nYou withdrew: analysis stopped, the messages stored on this phone ${goneEn(notDeleted)} and your parent is told. Until your parent turns the mode off, they do not receive message text, only alerts without text.", "You withdrew: analysis stopped, the messages stored on this phone ${goneEn(notDeleted)} and your parent is told. Until your parent turns the mode off, they do not receive message text, only alerts without text."))
        StatusState.MODEL_MISSING -> listOf(L("這部手機沒有有效的模型檔，所以不會儲存或分析任何內容。模型隨 App 內附，會自動安裝；如果這個版本沒有內附模型，AI 風險分析無法使用。\nThere is no valid model file on this phone, so nothing is stored or analysed. The model comes with the app and installs itself; if this build does not include it, AI risk analysis is unavailable.", "There is no valid model file on this phone, so nothing is stored or analysed. The model comes with the app and installs itself; if this build does not include it, AI risk analysis is unavailable."), PARENT_GETS_NO_TEXT)
        StatusState.NOT_AVAILABLE -> listOf(L("這部手機的記憶體不足或處理器不支援，不能使用這個功能，所以不會儲存或分析任何內容。\nThis phone does not have enough memory or the right processor, so nothing is stored or analysed.", "This phone does not have enough memory or the right processor, so nothing is stored or analysed.")) + noteForConsent(consent, held)
        StatusState.ENGINE_UNAVAILABLE -> listOf(L("這個 App 的分析部分未能在這部手機上啟動，所以不會儲存或分析任何內容。更新或重新安裝 App 可能有幫助。\nThe analysis part of this app could not start on this phone, so nothing is stored or analysed. Updating or reinstalling the app may help.", "The analysis part of this app could not start on this phone, so nothing is stored or analysed. Updating or reinstalling the app may help.")) + noteForConsent(consent, held)
        StatusState.NOT_RUNNING -> listOf(if (noticeOff != null) L("$noticeOff。目前沒有儲存或分析任何內容。", "$noticeOff. Nothing is being stored or analysed right now.")
            else if (upload || !GuardEngine.captureServicesAvailable) L("目前沒有儲存或分析任何內容，因為你已停止傳送。", "Nothing is being stored or analysed right now, because sending is stopped.")
            else L("目前沒有儲存或分析任何內容（擷取已停止，或雙向擷取尚未確認）。\nNothing is being stored or analysed right now (capture is stopped, or two-way capture is not confirmed).", "Nothing is being stored or analysed right now (capture is stopped, or two-way capture is not confirmed)."), PARENT_GETS_NO_TEXT)
    }
    private fun noteForConsent(consent: String, held: Boolean) = if (!GuardEngine.captureServicesAvailable && consent == "none") listOf(UNTIL_AGREE_PLAY) else if (held) listOf(HELD_STATUS) else if (consent == "none") listOf(L("原有的運作方式繼續：你的家長仍會像以往一樣收到訊息。\nThe earlier mode continues, so your parent still receives messages as before.", "The earlier mode continues, so your parent still receives messages as before.")) else listOf(PARENT_GETS_NO_TEXT)
    fun lastRun(s: RiskChildStatus): String = s.lastRun?.let { L("上次運行：${ScoresUi.time(it)} · ${s.scoredCount} 個對話", "Last run: ${ScoresUi.time(it)} · ${count(s.scoredCount, "conversation", "conversations")}") }
        ?: L("尚未運行\nNot run yet", "Not run yet")
    fun unknown(n: Int) = L("被視為群組而未分析的聊天：$n 個\nGroup chats set aside, not analysed: $n", "Group chats set aside, not analysed: $n")
    fun partlyRead(n: Int): String? = if (n <= 0) null else L("有部分訊息未分析的聊天：$n 個（訊息太多、太長，或等候下一次分析）\nChats with messages not analysed: $n (too many, too long, or waiting for the next run)", "Chats with messages not analysed: $n (too many, too long, or waiting for the next run)")
    val PAUSE_FAILED get() = L("未能暫停，狀態沒有改變。請再試一次。\nCould not pause. Nothing changed. Please try again.", "Could not pause. Nothing changed. Please try again.")
    val RESUME_FAILED get() = L("未能恢復，狀態沒有改變。請再試一次。\nCould not resume. Nothing changed. Please try again.", "Could not resume. Nothing changed. Please try again.")
    val WITHDRAW_FAILED get() = L("未能撤回，狀態沒有改變，儲存的訊息仍在。請再試一次。\nCould not withdraw. Nothing changed and the stored messages are still here. Please try again.", "Could not withdraw. Nothing changed and the stored messages are still here. Please try again.")
    val ACCEPT_FAILED get() = L("未能儲存你的同意，沒有開始分析。請重試。\nCould not save your choice. Nothing was started. Please try again.", "Could not save your choice. Nothing was started. Please try again.")
    val ENGINE_CARD_TITLE get() = L("分析功能未能啟動\nThe analysis part could not start", "The analysis part could not start")
    val ENGINE_CARD_BODY get() = L("這個 App 的分析部分未能在這部手機上啟動。這和記憶體或處理器不足是不同的問題。更新或重新安裝 App 可能有幫助。\nThe analysis part of this app could not start on this phone. This is different from too little memory or the wrong processor. Updating or reinstalling the app may help.", "The analysis part of this app could not start on this phone. This is different from too little memory or the wrong processor. Updating or reinstalling the app may help.")

    // Mode-aware replacements for the older lines that say messages are sent to the parent (used only while the mode is content-free).
    val PLAY_DISCLAIMER get() = L("僅供符合 Instagram 最低年齡要求（至少 13 歲或當地更高要求）的家庭使用。此版本只分析你自己匯入的 Instagram 匯出檔，不讀取 Instagram 的通知或畫面；匯出檔只包含 Instagram 提供的內容，可能不完整。訊息文字只留在這部手機，家長只會收到分數和不含文字的提醒。可在「停止分析及傳送」停止傳送。", "For families that meet Instagram's minimum age (at least 13, or higher where local rules say so). This edition analyses only the Instagram export you import yourself and never reads Instagram notifications or screens; an export holds only what Instagram includes and may be incomplete. Message text stays on this phone; your parent receives only scores and alerts without text. You can stop sending under Stop analysis and sending.")
    val MODE_DISCLAIMER get() = L("僅供符合 Instagram 最低年齡要求（至少 13 歲或當地更高要求）的家庭使用。此版本不讀取未送出草稿。通知與可見 DM 擷取可能不完整。在僅分數模式下，訊息文字只留在這部手機，只有分數和不含文字的提醒會傳給家長。可在「擷取範圍與停止」停止擷取；Android 權限可另行關閉，已送達家長的分數和提醒需另行刪除。", "Only for families that meet Instagram's minimum age requirement (at least 13, or higher where local rules say so). This version does not read unsent drafts. Capture from notifications and visible DMs may be incomplete. In scores-only mode, message text stays on this phone, and only scores and alerts without text are sent to your parent. You can stop capture under \"Capture scope and stop\"; Android permissions can be turned off separately, and scores and alerts already delivered to your parent must be deleted separately.")
    val MODE_CAPTURE_STATUS get() = L("僅分數模式 · 訊息文字只留在這部手機，只傳送分數和不含文字的提醒。點按閱讀說明。", "Scores-only mode · Message text stays on this phone; only scores and alerts without text are sent. Tap to read the explanation.")
    val PLAY_PRIVACY_INTRO get() = L("停止時會先嘗試通知家長；如未能通知，App 會告訴你。之後這部手機不會再分析，也不會再傳送訊息、分數或提醒，並會刪除為分析儲存的對話。這個版本不會把訊息文字傳給家長，只傳分數和不含文字的提醒；已送達的分數和提醒需在家長手機另行刪除。", "The app first tries to tell your parent that you stopped, and tells you if it could not. After that this phone no longer analyses, sends no messages, scores or alerts, and deletes the chats stored for analysis. This edition does not send your message text to your parent, only scores and alerts without text; scores and alerts already delivered must be deleted separately on your parent's phone.")
    val MODE_PRIVACY_INTRO get() = L("停止會阻止新擷取與尚未送出的內容。在僅分數模式下，家長沒有收到你的訊息文字，只有分數和不含文字的提醒；已送達家長的分數和提醒需在家長手機另行刪除。重新開始不會自動恢復雙向擷取。", "Stopping blocks new capture and anything not yet sent. In scores-only mode your parent does not receive your message text, only scores and alerts without text; scores and alerts already delivered must be deleted separately on your parent's phone. Starting again does not automatically bring back two-way capture.")
    val MODE_NOTICE_MAIN get() = bothOf("你的家長開啟了僅分數模式：訊息文字只留在這部手機，家長只收到分數和不含文字的提醒。雙向擷取的選項只決定這部手機擷取什麼，不會把訊息文字傳給家長。", "Your parent turned on scores-only mode: message text stays on this phone, and your parent receives only scores and alerts without text. The two-way capture option only decides what this phone captures; it does not send message text to your parent.")
    val MODE_NOTICE_TRANSPORT get() = bothOf("分數和不含文字的提醒會先在此手機加密，經本 App 的 Cloudflare 中繼傳送至配對家長手機。開發者及 Cloudflare 可處理密文及連線資料，中繼不會取得家庭解密金鑰。", "Scores and alerts without text are first encrypted on this phone, then sent through the app's Cloudflare relay to the paired parent's phone. The developer and Cloudflare can process the ciphertext and connection data; the relay does not get the family decryption key.")
    val MODE_PERMISSIONS_CLAUSE get() = L("訊息文字只留在這部手機，只有分數和不含文字的提醒會加密傳至配對家長；待傳記錄最多 7 天。", "Message text stays on this phone; only scores and alerts without text are sent, encrypted, to the paired parent; records waiting to be sent are kept for at most 7 days.")

    val PAUSE get() = L("暫停 / Pause", "Pause")
    val RESUME get() = L("恢復 / Resume", "Resume")
    val WHAT get() = L("分析什麼？ / What is analysed?", "What is analysed?")
    val WITHDRAW get() = both("撤回同意 / Withdraw", "Withdraw")
    val WITHDRAW_TITLE get() = both("撤回並刪除？ / Withdraw and delete?", "Withdraw and delete?")
    val WITHDRAW_BODY get() = both("分析會停止，這部手機上儲存的訊息會被刪除，家長會被告知。已經算出的分數（不含訊息文字）仍會傳給家長，並留在家長手機。之後如要再用，需要重新同意。\nAnalysis stops. The messages stored on this phone are deleted, and your parent is told. Scores already worked out (they contain no message text) are still sent to your parent and stay on your parent's phone. To use it again you must agree again.", "Analysis stops. The messages stored on this phone are deleted, and your parent is told. Scores already worked out (they contain no message text) are still sent to your parent and stay on your parent's phone. To use it again you must agree again.")
    val WITHDRAW_CONFIRM get() = both("撤回並刪除 / Withdraw and delete", "Withdraw and delete")
    val CANCEL get() = L("取消 / Cancel", "Cancel")

    // change-of-mode page
    val CHANGE_ON_TITLE get() = L("模式已改變\nWhat changes now", "What changes now")
    val CHANGE_ON_BODY get() = if (!GuardEngine.captureServicesAvailable) L("家長只會收到分數、你聊天對象的帳戶名稱、風險標籤和不含文字的通知；訊息文字留在這部手機。\nYour parent receives only scores, the names of the accounts you chat with, risk labels and notices without text. Message text stays on this phone.", "Your parent receives only scores, the names of the accounts you chat with, risk labels and notices without text. Message text stays on this phone.") else L("在僅分數模式下，新訊息不再傳給家長；家長只收到分數、你聊天對象的帳戶名稱和不含文字的提醒。\n\n之前已傳到家長手機的訊息仍在家長手機，由家長自行刪除。", "In scores-only mode new messages no longer go to your parent. They receive scores, the account names and alerts without text.\n\nMessages already on your parent's phone stay there until they delete them.")
    /** Page and notification of the Play edition, which reads nothing and never sent message text. */
    fun changeOffPlay(notDeleted: Boolean = false) = L("分析已停止，這部手機上為分析儲存的訊息${goneZh(notDeleted)}。不會再產生新的分數，你的訊息也不會傳給家長。", "Analysis has stopped and the messages stored here for it ${goneEn(notDeleted)}. No new scores are made, and your messages are not sent to your parent.")
    val CHANGE_OFF_TITLE get() = L("分數模式已關閉\nScores-only mode was turned off", "Scores-only mode was turned off")
    fun changeOffBody(held: Boolean = false, notDeleted: Boolean = false) = if (held) changeOffHeld(notDeleted) else if (!GuardEngine.captureServicesAvailable) changeOffPlay(notDeleted) else L("原有的運作方式再次適用：本 App 會再次把訊息加密傳給家長，範圍以你確認過的為限。如雙向擷取是在分數模式期間確認的，本 App 會請你重新確認；確認前只傳送傳入警報。分析已停止，這部手機上為分析儲存的訊息${goneZh(notDeleted)}。\nThe earlier behaviour applies again: this app sends messages to your parent within the scope you confirmed. If you confirmed two-way capture during scores-only mode, the app asks you to confirm it again; until then only incoming alerts are sent. Analysis has stopped and the messages stored here for it ${goneEn(notDeleted)}.", "The earlier behaviour applies again: this app sends messages to your parent within the scope you confirmed. If you confirmed two-way capture during scores-only mode, the app asks you to confirm it again; until then only incoming alerts are sent. Analysis has stopped and the messages stored here for it ${goneEn(notDeleted)}.")
    val CHANGE_CARD_TITLE get() = L("有一項改變需要你知道 / A change you should know about", "A change you should know about")
    val CHANGE_CARD_ACTION get() = L("查看改變 / See what changes", "See what changes")
    val CHANGE_DONE get() = L("我知道了 / Got it", "Got it")
    fun changeOffHeld(notDeleted: Boolean = false) = L("分析已停止，這部手機上為分析儲存的訊息${goneZh(notDeleted)}。因為你之前選擇手動上載，本 App 不會自行再讀取 Instagram，要先得到你的同意。\nAnalysis has stopped and the messages stored here for it ${goneEn(notDeleted)}. Because you had chosen manual upload, this app will not read Instagram again on its own: it needs your agreement first.", "Analysis has stopped and the messages stored here for it ${goneEn(notDeleted)}. Because you had chosen manual upload, this app will not read Instagram again on its own: it needs your agreement first.")
    // asked while capture is held after a switch-off that followed manual upload
    val HOLD_TITLE get() = both("Convoy 暫時不會讀取 Instagram\nConvoy is not reading Instagram", "Convoy is not reading Instagram")
    val HOLD_BODY get() = both("之前的 AI 分析已結束。你之前選擇手動上載，所以本 App 不會讀取 Instagram 的通知或對話畫面，除非你同意。你不作回應，就會維持不讀取。\nThe earlier AI analysis has ended. You had chosen manual upload, so Convoy reads no Instagram notifications or conversation screens unless you agree. If you do nothing, it stays off.", "The earlier AI analysis has ended. You had chosen manual upload, so Convoy reads no Instagram notifications or conversation screens unless you agree. If you do nothing, it stays off.")
    val HOLD_ASK get() = both("是否允許 Convoy 再次讀取 Instagram 的通知和對話畫面？\nMay Convoy read Instagram notifications and conversation screens again?", "May Convoy read Instagram notifications and conversation screens again?")
    val HOLD_ALLOW get() = both("允許讀取 / Allow reading", "Allow reading")

    // model import
    val IMPORT_TITLE get() = L("分析模型檔 / Analysis model file", "Analysis model file")
    val IMPORT_ROW get() = L("匯入分析模型", "Import the analysis model")
    val IMPORT_ROW_DESC get() = L("這個版本的 App 沒有內附模型，所以無法使用 AI 風險分析。${if (GuardEngine.captureServicesAvailable) "請改裝內附模型的安裝包；否則需要家長的密碼，再手動匯入模型檔。" else "如要手動匯入模型檔，需要家長的密碼。"}\nThis copy of the app does not include the model, so AI risk analysis is unavailable. ${if (GuardEngine.captureServicesAvailable) "Install the package that includes it; otherwise, with a parent's password, import the model file by hand." else "A model file can be imported by hand with a parent's password."}", "This copy of the app does not include the model, so AI risk analysis is unavailable. ${if (GuardEngine.captureServicesAvailable) "Install the package that includes it; otherwise, with a parent's password, import the model file by hand." else "A model file can be imported by hand with a parent's password."}")
    /** Manual import when this app already includes the model. */
    val IMPORT_ROW_DESC_BUNDLED get() = L("也可以手動匯入模型檔，需要家長的密碼。這個 App 已內附模型，通常不需要。\nYou can also import a model file by hand with a parent's password. This app already includes the model, so this is usually not needed.", "You can also import a model file by hand with a parent's password. This app already includes the model, so this is usually not needed.")
    val BUNDLED_ROW get() = L("安裝 App 內附的模型 / Install the model included in this app", "Install the model included in this app")
    val BUNDLED_ROW_DESC get() = L("把這個 App 內附的模型複製到這部手機，不需要選取檔案。\nCopies the model that came with this app onto this phone. No file needs to be picked.", "Copies the model that came with this app onto this phone. No file needs to be picked.")
    val BUNDLED_ROW_DESC_PASSWORD get() = L("需要家長的密碼。模型被移除後，不會自動重新安裝。\nA parent's password is needed. After the model was removed, it is not installed again automatically.", "A parent's password is needed. After the model was removed, it is not installed again automatically.")
    val PASSWORD_BUNDLED_TITLE get() = L("安裝內附的模型，需要家長密碼。\nInstalling the included model needs a parent's password.", "Installing the included model needs a parent's password.")
    val BUNDLED_PROGRESS get() = L("正在安裝 App 內附的模型…\nInstalling the model included in this app…", "Installing the model included in this app…")
    val BUNDLED_CANCEL get() = L("取消安裝 / Cancel install", "Cancel install")
    val RETRY get() = L("重試 / Retry", "Retry")
    val REMOVE_BUNDLED_NOTE get() = L("\n\n這個 App 內附模型，但移除後不會自動重新安裝；需要時可輸入家長密碼再安裝。", "\n\nThis app includes the model, but after removal it is not installed again automatically. A parent's password can install it again.")
    val PASSWORD_IMPORT_TITLE get() = L("匯入模型，需要家長密碼。\nImporting the model needs a parent's password.", "Importing the model needs a parent's password.")
    val PASSWORD_REMOVE_TITLE get() = L("移除模型，需要家長密碼。\nRemoving the model needs a parent's password.", "Removing the model needs a parent's password.")
    val IMPORT_CANCEL get() = L("取消匯入 / Cancel import", "Cancel import")
    val REMOVE get() = L("移除模型 / Remove model", "Remove model")
    val REMOVE_TITLE get() = L("移除模型？ / Remove the model?", "Remove the model?")
    val REMOVE_BODY get() = L("分析會停止，這部手機上為分析儲存的訊息會刪除，家長會被告知這部手機已沒有模型。之後可以再安裝或匯入。\n\n需要家長的密碼才能移除。", "Analysis stops, the messages stored for it are deleted, and your parent is told the model is no longer installed. You can install or import it again later.\n\nA parent's password is needed to remove it.")
    val UNSUPPORTED_TITLE get() = L("這部手機不能使用 AI 風險分析\nNot available on this phone", "Not available on this phone")
    val UNSUPPORTED_BODY get() = L("這個功能需要約 6 GB 記憶體和 64 位元 ARM 處理器（arm64），這部手機不符合。其他保護不受影響。\nThis feature needs about 6 GB of memory and a 64-bit ARM (arm64) processor, and this phone does not meet that. Other protection is unaffected.", "This feature needs about 6 GB of memory and a 64-bit ARM (arm64) processor, and this phone does not meet that. Other protection is unaffected.")
    val INSTALLED get() = L("模型已安裝（大小與校驗碼已核對）\nModel installed (size and checksum checked)", "Model installed (size and checksum checked)")
    val MISMATCH get() = L("模型檔不正確或無法讀取，不會被使用。請再次安裝或匯入。\nThe model file is not correct or could not be read, so it is not used. Install or import it again.", "The model file is not correct or could not be read, so it is not used. Install or import it again.")
    val OK_DISMISS get() = L("知道了 / OK", "OK")

    private const val GIB = 1073741824.0
    fun progress(copied: Long): String = L("已複製 %.2f GB / %.2f GB\nCopied %.2f GB of %.2f GB".format(copied / GIB, RiskModelSpec.FILE_BYTES / GIB, copied / GIB, RiskModelSpec.FILE_BYTES / GIB), "Copied %.2f GB of %.2f GB".format(copied / GIB, RiskModelSpec.FILE_BYTES / GIB))
    private val BUNDLED_FAILED get() = L("App 內附的模型安裝失敗 / The included model could not be installed", "The included model could not be installed")
    /** [bundled] is true for the copy included in the app; [freeBytes] is the free space at that moment, or negative when unknown. */
    fun result(r: RiskImportResult?, cancelled: Boolean, bundled: Boolean = false, freeBytes: Long = -1L): Pair<String, String>? = when {
        bundled && cancelled -> L("已取消安裝 / Install cancelled", "Install cancelled") to L("沒有保存任何內容。可以隨時再安裝。\nNothing was saved. You can install it again at any time.", "Nothing was saved. You can install it again at any time.")
        // Free space can read higher than the need when the copy itself ran out of room (other apps filled the phone): then no figure for it is shown.
        bundled && r == RiskImportResult.NOT_ENOUGH_SPACE && freeBytes >= 0 && freeBytes < RiskModelStore.spaceNeeded() -> L("手機儲存空間不足 / Not enough free space", "Not enough free space") to
            L("安裝 App 內附的模型需要約 %.1f GB 可用空間，這部手機目前只有 %.1f GB。請先釋放空間，再按「重試」。沒有保存任何部分檔案。\nInstalling the model included in this app needs about %.1f GB of free space, and this phone has %.1f GB. Free some space, then tap Retry. No partial file was kept.".format(RiskModelStore.spaceNeeded() / GIB, freeBytes / GIB, RiskModelStore.spaceNeeded() / GIB, freeBytes / GIB), "Installing the model included in this app needs about %.1f GB of free space, and this phone has %.1f GB. Free some space, then tap Retry. No partial file was kept.".format(RiskModelStore.spaceNeeded() / GIB, freeBytes / GIB))
        bundled && r == RiskImportResult.NOT_ENOUGH_SPACE -> L("手機儲存空間不足 / Not enough free space", "Not enough free space") to
            L("安裝 App 內附的模型需要約 %.1f GB 可用空間，但複製途中空間用完了。請先釋放空間，再按「重試」。沒有保存任何部分檔案。\nInstalling the model included in this app needs about %.1f GB of free space, and the space ran out while copying. Free some space, then tap Retry. No partial file was kept.".format(RiskModelStore.spaceNeeded() / GIB, RiskModelStore.spaceNeeded() / GIB), "Installing the model included in this app needs about %.1f GB of free space, and the space ran out while copying. Free some space, then tap Retry. No partial file was kept.".format(RiskModelStore.spaceNeeded() / GIB))
        bundled && r == RiskImportResult.WRONG_FILE -> BUNDLED_FAILED to L("App 內附的模型與指定的檔案不符（大小或校驗碼不同），所以沒有安裝，也不會被使用。請改用完整的安裝包，或用檔案匯入模型。\nThe model inside this app does not match the expected file (its size or checksum differs), so it was not installed and will not be used. Use a complete package, or import the file by hand.", "The model inside this app does not match the expected file (its size or checksum differs), so it was not installed and will not be used. Use a complete package, or import the file by hand.")
        bundled && r == RiskImportResult.IO_ERROR -> BUNDLED_FAILED to L("複製時出錯，沒有保存任何部分檔案。請重試。\nSomething went wrong while copying. No partial file was kept. Try again.", "Something went wrong while copying. No partial file was kept. Try again.")
        cancelled -> L("已取消匯入 / Import cancelled", "Import cancelled") to L("沒有保存任何內容。\nNothing was saved.", "Nothing was saved.")
        r == null -> null
        r == RiskImportResult.OK -> L("模型已安裝 / Model installed", "Model installed") to L("檔案大小與 SHA-256 校驗碼都核對正確。分析要等你同意、家長開啟模式後才會開始。\nSize and SHA-256 checksum match. Analysis starts only after you agree and your parent turns the mode on.", "Size and SHA-256 checksum match. Analysis starts only after you agree and your parent turns the mode on.")
        r == RiskImportResult.WRONG_FILE -> L("這不是指定的模型檔 / This is not the expected model", "This is not the expected model") to L("只接受完全相同的檔案：檔案大小和 SHA-256 校驗碼都必須完全一致。預期檔名：${RiskModelSpec.FILE_NAME}，大小 ${ScoresUi.MODEL_SIZE_TEXT}。其他檔案不會被保存。\nOnly the exact file is accepted: its size and SHA-256 checksum must match exactly. Expected file name: ${RiskModelSpec.FILE_NAME}, size ${ScoresUi.BYTES_TEXT} bytes (about 1.03 GB). Anything else is not kept.", "Only the exact file is accepted: its size and SHA-256 checksum must match exactly. Expected file name: ${RiskModelSpec.FILE_NAME}, size ${ScoresUi.BYTES_TEXT} bytes (about 1.03 GB). Anything else is not kept.")
        r == RiskImportResult.NOT_ENOUGH_SPACE -> L("手機儲存空間不足 / Not enough storage", "Not enough storage") to L("需要約 1.1 GB 可用空間。請先釋放空間再試。沒有保存任何部分檔案。\nAbout 1.1 GB of free space is needed. Free some space and try again. No partial file was kept.", "About 1.1 GB of free space is needed. Free some space and try again. No partial file was kept.")
        r == RiskImportResult.IO_ERROR -> L("讀取檔案時出錯 / Could not read the file", "Could not read the file") to L("檔案可能已移動，或儲存裝置中斷了。沒有保存任何部分檔案，請重試。\nThe file may have moved or the storage was interrupted. No partial file was kept. Try again.", "The file may have moved or the storage was interrupted. No partial file was kept. Try again.")
        else -> L("這部手機不能使用 / Not available on this phone", "Not available on this phone") to UNSUPPORTED_BODY
    }
}

/** The model import runs in the process, not in the activity, so rotating the screen does not lose it. */
internal object ModelImportJob {
    @Volatile var running = false
    @Volatile var copied = 0L
    @Volatile var cancelled = false
    @Volatile var wasCancelled = false
    @Volatile var result: RiskImportResult? = null
    /** True while, and after, the run is the install of the model included in the app (so the screen words it that way). */
    @Volatile var bundled = false
    /** Test seams. Production never changes them. */
    @Volatile var importer: (Context, InputStream, (Long) -> Unit) -> RiskImportResult = { c, i, p -> RiskLocal.importModel(c, i, p) }
    @Volatile var bundledInstaller: (Context, () -> InputStream, (Long) -> Unit) -> RiskImportResult = { c, s, p -> RiskLocal.installBundledModel(c, s, p) }
    @Volatile var runner: (Runnable) -> Unit = { Thread(it, "Model import").start() }

    fun dismissResult() { result = null; wasCancelled = false }
    fun requestCancel() { cancelled = true }

    /** The screen showing the progress, if any. Set when an activity resumes and cleared when it pauses, so a destroyed activity is never held. */
    @Volatile var listener: (() -> Unit)? = null
    fun notifyChange() { listener?.invoke() }

    /** Cancellation surfaces as a read error: the engine deletes its partial file and keeps nothing. */
    private fun guard(stream: InputStream) = object : InputStream() {
        override fun read(): Int = stream.read().also { check() }
        override fun read(b: ByteArray, off: Int, len: Int): Int { check(); return stream.read(b, off, len) }
        override fun close() = stream.close()
        private fun check() { if (cancelled) throw IOException("cancelled") }
    }

    private fun launch(app: Context, isBundled: Boolean, work: ((Long) -> Unit) -> RiskImportResult): Boolean {
        synchronized(this) {
            if (running) return false
            running = true; copied = 0L; cancelled = false; wasCancelled = false; result = null; bundled = isBundled
        }
        runner(Runnable {
            var outcome: RiskImportResult
            try {
                var last = 0L
                outcome = work { n -> copied = n; if (n - last >= 8L * 1024 * 1024) { last = n; notifyChange() } }
            } catch (_: Throwable) { outcome = RiskImportResult.IO_ERROR }   // an Error too: `running` must never stay true (bug-review B-6)
            synchronized(this) { wasCancelled = cancelled && outcome != RiskImportResult.OK; result = outcome; running = false }
            // A wrong copy or a cancel is not retried on its own until the app is updated; the screen offers Retry.
            if (isBundled && (wasCancelled || outcome == RiskImportResult.WRONG_FILE)) RiskModelStore.blockAuto(app)
            notifyChange()
        })
        return true
    }

    /** Opens [uri] and imports on a background thread. [notifyChange] is called from that thread whenever the display should update. */
    fun start(ctx: Context, uri: Uri): Boolean {
        val app = ctx.applicationContext
        return launch(app, false) { progress ->
            val stream = app.contentResolver.openInputStream(uri) ?: throw IOException("no stream")
            guard(stream).use { importer(app, it, progress) }
        }
    }

    /** Copies the model included in the app on a background thread. Same checks and progress as [start]; the caller decides whether a password is needed. */
    fun startBundled(ctx: Context): Boolean {
        val app = ctx.applicationContext
        if (!BundledModel.available(app)) return false
        val started = launch(app, true) { progress ->
            bundledInstaller(app, { guard(RiskModelStore.bundledOpener(app) ?: throw IOException("no included model")) }, progress)
        }
        if (started) notifyChange()
        return started
    }
}

/** When the model included in the app is installed without a file picker. Never reads or stores message text, and never touches consent or mode state. */
internal object BundledModel {
    /** A child phone that can run the model, has none or a damaged one, and whose app includes it. */
    fun available(ctx: Context): Boolean =
        GuardEngine.isChildMode(ctx) && RiskModelStore.state(ctx).let { it == RiskModelState.MISSING || it == RiskModelState.MISMATCH } && RiskModelStore.bundledModelPresent(ctx)

    /** After a parent removed the model, installing the included copy again needs the parent's password. */
    fun needsPassword(ctx: Context): Boolean = RiskModelStore.removedByParent(ctx)

    /** Called when the child role is set and when the app starts. Does nothing after a removal, after a failed copy, or while a copy runs. */
    fun maybeAutoInstall(ctx: Context): Boolean {
        val app = ctx.applicationContext
        if (ModelImportJob.running || RiskModelStore.removedByParent(app) || RiskModelStore.autoBlocked(app)) return false
        return ModelImportJob.startBundled(app)
    }
}

/** Opens one of the fixed Instagram export links in the browser or the Instagram app. Only https; nothing is added to the link. */
internal object InstagramExportLink {
    fun intent(url: String): Intent {
        require(url.startsWith("https://"))
        return Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
    }
}

/** The parent notification link for a new score at or above 50. */
internal object ScoresLink {
    fun intent(ctx: Context, scope: String): Intent = Intent(ctx, MainActivity::class.java).setAction(ScoresUi.OPEN_SCORES_ACTION)
        .setData(Uri.Builder().scheme("igguard").authority("scores").appendPath(scope).build())
    fun isScoresLink(i: Intent?, scope: String): Boolean {
        val uri = i?.data ?: return false
        return i.action == ScoresUi.OPEN_SCORES_ACTION && uri.scheme == "igguard" && uri.host == "scores" && uri.pathSegments == listOf(scope)
    }
}
