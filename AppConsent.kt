package app.family.igguard

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.text.util.Linkify
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant

/** Installation-level acceptance; capture-scope and Android permission grants remain separate. */
object AppConsent {
    const val VERSION = "2026-12-26-v13"
    const val TERMS_ASSET = "ig-guard-terms-of-service.md"
    /** This edition's own policy, copied by the build. Only shown: it is never part of the consent record. */
    const val POLICY_ASSET = "privacy-policy.md"
    private val PLAY_SUMMARY_EN = "Before you agree\n" +
        "• This app is on your phone because a parent wants to know if someone is pressuring you on Instagram.\n" +
        "• It does not read Instagram notifications or screens. Only the Instagram export that you download and import yourself is analysed, and only after you agree.\n" +
        "• Your parent gets a risk score, the other account's name, risk labels and the app status. They do not see your messages.\n" +
        "• You can pause or withdraw at any time. Your parent is told.\n" +
        "• It can be wrong. A flag does not mean you or your friend did anything wrong.\n" +
        "• If something online scares you, tell an adult you trust. In an emergency call 999."
    private val PLAY_SUMMARY_ZH = "同意之前\n" +
        "• 這個 App 裝在你的手機，是因為家長想知道有沒有人在 Instagram 向你施壓。\n" +
        "• 它不會讀取 Instagram 的通知或畫面。只有你自己從 Instagram 匯出、再匯入的資料才會被分析，而且要你先同意。\n" +
        "• 家長會收到風險分數、對方的帳戶名稱、風險標籤和 App 狀態，看不到你的訊息。\n" +
        "• 你可以隨時暫停或撤回，家長會收到通知。\n" +
        "• 它可能出錯。被標記不代表你或朋友做錯事。\n" +
        "• 如果網上有事令你害怕，請告訴你信任的大人。緊急情況請致電 999。"
    private val PLAY_SENDS get() = bothOf(
        "子女模式會將風險分數、對方帳戶名稱、你同意的風險標籤、時間、App 狀態（暫停及暫停時間、撤回、模型是否已準備好、上次分析時間、你回應了家長的哪一項設定）、不含訊息文字的通知（例如使用了解鎖碼、手機時鐘被調後、停止了傳送）、下次回報的時間、已分析、只分析了一部分，以及因屬群組或無法確認而略過的對話數目、等待家長收取的記錄數目及時間、是否曾有記錄逾期仍未送達、家長手機上次確認收到的時間、App 的版本類別、手機型號，以及配對時（如手機支援）手機安全硬件就其金鑰發出的證書，加密傳至指定、已核對配對的家長／法定監護人。訊息文字不會傳出，只在你的手機上分析。只有你自己從 Instagram 匯出再匯入的檔案會被分析；App 不會讀取 Instagram。你可在「家長看到甚麼」查看家長會收到的內容，並在「已傳送記錄」查看已傳送的項目。",
        "In child mode, this phone sends the risk score, the other account's name, the risk labels you agreed to, the time, the app status (paused and since when, withdrawn, whether the model is ready, when the last analysis ran, which of your parent's settings you answered), notices without message text (for example that an unlock code was used, the phone's clock was set back or sending was stopped), when the phone will next check in, how many chats were analysed, how many only in part, and how many were set aside because they are groups or could not be confirmed, how many records wait for your parent and since when, whether a record ever expired before it was delivered, when your parent's phone last confirmed one, which edition of the app this is, the phone model and, at pairing where the phone offers it, certificates from its secure hardware about its key, encrypted, to the designated, verified paired parent/legal guardian. Message text is never sent; it is analysed on your phone only. Only the file that you export from Instagram and import yourself is analysed; the app does not read Instagram. Under \"What my parent sees\" you can check what your parent gets, and under \"Sent log\" what has been sent.")
    private val PLAY_DECLINE get() = bothOf(
        "拒絕時不會分析任何資料，也不會傳送任何內容；既有佇列暫停，舊資料不會自動刪除。日後你可隨時暫停或撤回，家長會收到通知。撤回後分析會停止，這部手機上儲存的對話文字會被刪除；已經算出的分數（不含訊息文字）仍可能傳給家長，App 亦會繼續定時回報手機仍在運作（不含訊息內容），直至你在 App 內停止傳送。已在傳送途中或送達的副本可能仍存在，需另行刪除。下列條款說明刪除方法及使用限制。",
        "If you decline, nothing is analysed or sent; the existing queue is paused, and old data is not deleted automatically. Later you can pause or withdraw at any time, and your parent is told. After you withdraw, analysis stops and the chat text stored on this phone is deleted. Scores already worked out (they contain no message text) may still be sent, and the app keeps checking in without message content until you stop sending in the app. Copies already on their way or delivered may still exist and must be deleted separately. The Terms below explain how to delete and the limits on use.")
    val CHILD_SUMMARY get() = if (!GuardEngine.captureServicesAvailable) both("$PLAY_SUMMARY_ZH\n\n$PLAY_SUMMARY_EN", PLAY_SUMMARY_EN) else both(
        "同意之前\n" +
        "• 這個 App 裝在你的手機，是因為家長想知道有沒有人在 Instagram 向你施壓。\n" +
        "• 它會讀取 Instagram 訊息通知；外觀與訊息相同的其他通知（例如追蹤或讚好）也可能被讀取。如你之後同意，亦會讀取畫面上的對話。\n" +
        "• 家長收到甚麼，視乎模式：只有風險分數，或訊息本身。App 會告訴你是哪一種。\n" +
        "• 你可以隨時在「擷取範圍與停止」停止，如這部手機當時已連線，家長會收到你已停止的通知。\n" +
        "• 它可能出錯。被標記不代表你或朋友做錯事。\n" +
        "• 如果網上有事令你害怕，請告訴你信任的大人。緊急情況請致電 999。\n" +
        "\n" +
        "Before you agree\n" +
        "• This app is on your phone because a parent wants to know if someone is pressuring you on Instagram.\n" +
        "• It can read your Instagram message notifications and, if you agree later, the chats on your screen. Other Instagram notifications that look like a message, such as a follow or a like, may be read too.\n" +
        "• What your parent gets depends on the mode: only a risk score, or the messages themselves. The app tells you which.\n" +
        "• You can stop it at any time under 「擷取範圍與停止」 (Capture scope and stop). Your parent is told that you stopped if this phone is online at that moment.\n" +
        "• It can be wrong. A flag does not mean you or your friend did anything wrong.\n" +
        "• If something online scares you, tell an adult you trust. In an emergency call 999.",
        "Before you agree\n" +
        "• This app is on your phone because a parent wants to know if someone is pressuring you on Instagram.\n" +
        "• It can read your Instagram message notifications and, if you agree later, the chats on your screen. Other Instagram notifications that look like a message, such as a follow or a like, may be read too.\n" +
        "• What your parent gets depends on the mode: only a risk score, or the messages themselves. The app tells you which.\n" +
        "• You can stop it at any time under \"Capture scope and stop\". Your parent is told that you stopped if this phone is online at that moment.\n" +
        "• It can be wrong. A flag does not mean you or your friend did anything wrong.\n" +
        "• If something online scares you, tell an adult you trust. In an emergency call 999.")
    internal val acknowledgments = setOf("consent_terms", "consent_transfer", "consent_family")
    private const val PURPOSE = "consent_receipt"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ig_guard_consent", Context.MODE_PRIVATE)
    data class Receipt(val version: String, val sha256: String, val acceptedAt: Long, val appVersion: String)

    fun terms(ctx: Context): String = ctx.assets.open(TERMS_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
    fun policy(ctx: Context): String = ctx.assets.open(POLICY_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
    private fun documentHash(ctx: Context): String = ctx.assets.open(TERMS_ASSET).use {
        MessageDigest.getInstance("SHA-256").digest(it.readBytes()).joinToString("") { b -> "%02x".format(b.toInt() and 255) }
    }
    @Synchronized fun receipt(ctx: Context): Receipt? {
        try {
            val sealed = prefs(ctx).getString("receipt", null) ?: return null
            val json = JSONObject(LocalVault.open(ctx, PURPOSE, sealed, remember = true))
            require(json.getBoolean("accepted"))
            require(json.getString("version").isNotBlank())
            require(json.getString("sha256").matches(Regex("[a-f0-9]{64}")))
            require(json.getLong("accepted_at") > 0)
            require(json.getString("app_version").isNotBlank())
            require(json.getJSONArray("acknowledgments").let { array ->
                array.length() == acknowledgments.size && (0 until array.length()).map { array.getString(it) }.toSet() == acknowledgments
            })
            return Receipt(json.getString("version"), json.getString("sha256"), json.getLong("accepted_at"), json.getString("app_version"))
        } catch (e: Exception) { throw SecurityException("Consent record is unreadable; existing data was retained", e) }
    }
    // Background entry points fail closed if the device-bound receipt cannot be read.
    /** True once per bundled revision/hash when the stored receipt records a different one. Never forces re-consent. */
    fun termsUpdateNoticePending(ctx: Context): Boolean = try {
        val saved = receipt(ctx)
        val current = VERSION + ":" + documentHash(ctx)
        saved != null && (saved.version != VERSION || saved.sha256 != documentHash(ctx)) && prefs(ctx).getString("terms_notice_seen", null) != current
    } catch (_: Exception) { false }
    fun markTermsUpdateNoticeSeen(ctx: Context) { prefs(ctx).edit().putString("terms_notice_seen", VERSION + ":" + documentHash(ctx)).apply() }
    fun hasAccepted(ctx: Context): Boolean = try { receipt(ctx) != null } catch (_: SecurityException) { false }

    @Synchronized internal fun accept(ctx: Context, checked: Set<String>) {
        require(checked == acknowledgments)
        if (receipt(ctx) != null) return // Preserve the original revision and time across ordinary updates.
        LocalVault.preferences(ctx)
        val record = JSONObject().put("accepted", true).put("version", VERSION)
            .put("sha256", documentHash(ctx)).put("accepted_at", System.currentTimeMillis()).put("app_version", BuildConfig.VERSION_NAME)
            .put("acknowledgments", org.json.JSONArray(acknowledgments.toList()))
        if (!prefs(ctx).edit().putString("receipt", LocalVault.seal(ctx, PURPOSE, record.toString())).commit()) {
            // commit() changes SharedPreferences memory even if its disk write fails. Receipt readers
            // share this lock and cannot observe acceptance before persistence or during rollback.
            prefs(ctx).edit().remove("receipt").commit()
            throw SecurityException("Consent record could not be saved")
        }
    }

    fun reviewText(ctx: Context): String {
        val saved = receipt(ctx)
        val record = if (saved == null) L("尚未同意 / Not accepted", "Not accepted") else
            L("已同意版本：${saved.version}\nApp: ${saved.appVersion}\nUTC: ${Instant.ofEpochMilli(saved.acceptedAt)}\nSHA-256: ${saved.sha256}", "Accepted revision: ${saved.version}\nApp: ${saved.appVersion}\nUTC: ${Instant.ofEpochMilli(saved.acceptedAt)}\nSHA-256: ${saved.sha256}")
        return L("$record\n\n以下為此安裝版本附帶的條款；上方記錄保留最初同意的版本。\n\n${terms(ctx)}", "$record\n\nCurrent bundled Terms appear below; the receipt identifies the originally accepted revision.\n\n${terms(ctx)}")
    }

    /** Built from the app's theme tokens and helpers ([t] = Morning sky or Clear Sky); words, boxes and the guarded Accept are unchanged. */
    internal fun page(activity: MainActivity, t: MainActivity.ThemeColors, ticked: Set<String> = emptySet(), onAccepted: () -> Unit): View {
        fun dp(n: Int) = (n * activity.resources.displayMetrics.density).toInt()
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(32), dp(24), dp(32))
            setBackgroundColor(Color.parseColor(t.bgCanvas))
            isSaveFromParentEnabled = false
        }
        fun text(value: String, size: Float = 16f, bold: Boolean = false) =
            activity.label(value, size, t.textPrimary, bold, bottomPad = 16).apply { setTextIsSelectable(true) }
        val boxes = linkedMapOf<String, CheckBox>()
        // A language change only redraws the words: it accepts nothing, and boxes already ticked stay ticked.
        content.addView(activity.languageRow(t) { activity.setContentView(page(activity, t, boxes.filterValues { it.isChecked }.keys, onAccepted)) })
        content.addView(text(both("先了解，再決定\nYour messages, your decision", "Your messages, your decision"), 27f, true))
        content.addView(text(both("請與家長一起閱讀完整條款。你可以拒絕並返回主畫面。\nRead the full Terms with your parent. You may decline and return to Home.", "Read the full Terms with your parent. You may decline and return to Home.")))
        content.addView(text(both("如果這是家長的手機：請先閱讀，因為子女的手機會顯示同樣的說明。下面的「你」是指子女。\nIf this is the parent's phone: please read this too, because your child's phone shows the same page. \"You\" below means the child.", "If this is the parent's phone: please read this too, because your child's phone shows the same page. \"You\" below means the child.")).apply { tag = "consent_parent_lead" })
        content.addView(text(both("如果這是子女的手機：\nIf this is the child's phone:", "If this is the child's phone:"), 16f, true).apply { tag = "consent_child_lead" })
        content.addView(text(CHILD_SUMMARY).apply { tag = "consent_child_summary" })
        content.addView(text(if (!GuardEngine.captureServicesAvailable) PLAY_SENDS else bothOf("子女模式會將實際擷取的 Instagram 訊息及相關資料傳至指定、已核對配對的家長／法定監護人。一般模式處理傳入警報；傳出及信任對象的一般對話仍須另行確認雙向擷取。未送出草稿不會讀取。", "In child mode, this phone sends the Instagram messages it actually captures, and related data, to the designated, verified paired parent/legal guardian. Normal mode handles incoming alerts; outgoing messages and ordinary chats with trusted contacts still need separate confirmation of two-way capture. Unsent drafts are not read."), 16f, true))
        content.addView(text(bothOf("本機內容及偏好字串以 Android Keystore 金鑰及 AES-GCM 保護；家長控制簽署金鑰存入 Keystore 後不匯出；若移入失敗，會暫用原有加密保存的金鑰並於下次啟動重試。家長畫面須經手機鎖驗證，背景接收仍繼續；部分時間、分類及狀態資料仍可見。內容先以家庭金鑰加密，再經 TLS 及 Cloudflare 中繼傳送。開發者與 Cloudflare 可處理密文及連線中繼資料，中繼不持有家庭解密金鑰。加密不能保護已解鎖、遭入侵的手機或外部副本。", "Content and preference strings on this phone are protected with an Android Keystore key and AES-GCM. The parent-control signing key is not exported once stored in the Keystore; if the move fails, the previously encrypted key is used for now and retried at the next start. The parent screens require phone-lock verification, and background receiving continues; some time, category and status data remains visible. Content is first encrypted with the family key, then sent through TLS and the Cloudflare relay. The developer and Cloudflare can process ciphertext and connection metadata; the relay does not hold the family decryption key. Encryption cannot protect an unlocked, compromised phone or external copies.")))
        content.addView(text(bothOf("手機上新待傳記錄最多保留 7 天；中繼站上未被取走的密文最多保留 7 天；兩部手機連續 90 天沒有連線，中繼登記便會刪除（從未有子女手機加入的房間為 2 天，如仍有家長的指令在等候，最長 7 天；加入後使用不足一天的房間為 14 天；中繼站為 6.2 版更新之前開設的房間一律為 90 天），家長亦可在 App 內要求刪除房間。新封存預設 30 天，可選 7／30 天。個別記錄可明確保留一次 90 天。舊封存須預覽及確認採用期限。到期內容在下次存取或排程清理時移除；供應商日誌／備份另有保留規則。只供私人家庭保障用途，禁止監視陌生人、伴侶、員工或學生。第 486 章第 52 條不是本服務、開發者或 Cloudflare 的全面豁免。", "New records waiting to be sent are kept on the phone for at most 7 days; ciphertext on the relay that has not been collected is kept for at most 7 days; if the two phones have no connection for 90 days in a row, the relay registration is deleted (2 days for a room no child phone joined, or up to 7 days while a command from the parent waits there; 14 days for a room used for less than a day after one joined; always 90 days for a room opened before the relay was updated for version 6.2), and a parent can also ask in the app to delete the room. A new archive defaults to 30 days, with 7 or 30 days as options. An individual record can be explicitly kept once for 90 days. An old archive must be previewed and the retention period confirmed. Expired content is removed at the next access or scheduled clean-up; provider logs and backups follow their own retention rules. For private family safeguarding only; monitoring strangers, partners, employees or students is prohibited. Section 52 of Cap. 486 is not a blanket exemption for this service, the developer or Cloudflare.")))
        content.addView(text(if (!GuardEngine.captureServicesAvailable) PLAY_DECLINE else bothOf("拒絕時不擷取或轉傳；既有佇列暫停，舊資料不會自動刪除。日後可在「擷取範圍與停止」同時停止新擷取與待傳送，選擇暫存或捨棄待傳內容；重新開始會捨棄舊待傳內容，雙向範圍須重新確認。已在傳送途中或送達的副本可能仍存在，需另行刪除。Android 兩項存取權限亦可另行關閉。下列條款說明刪除方法及使用限制。", "If you decline, nothing is captured or forwarded; the existing queue is paused, and old data is not deleted automatically. Later, under \"Capture scope and stop\" you can stop new capture and pending sends together and choose to keep or discard the pending content; starting again discards the old pending content, and the two-way scope must be confirmed again. Copies already on their way or delivered may still exist and must be deleted separately. The two Android access permissions can also be turned off separately. The Terms below explain how to delete and the limits on use.")))
        content.addView(Button(activity).apply {
            text = both("私隱政策 / Privacy policy", "Privacy policy"); tag = "consent_privacy_policy"
            activity.actionLook(this, t.btnSecondaryBg, t.btnSecondaryText, t)
            setOnClickListener { activity.showPrivacyPolicy() }
        })
        content.addView(text(both("完整使用條款 / Full Terms of Service", "Full Terms of Service"), 21f, true))
        content.addView(text(terms(activity)).apply {
            tag = "consent_document"; Linkify.addLinks(this, Linkify.WEB_URLS)
            setLinkTextColor(Color.parseColor(t.accentSeafoam))
        })
        val accept = ObscuredAwareButton(activity) { Toast.makeText(activity, OBSCURED_TOUCH_MESSAGE, Toast.LENGTH_LONG).show() }.apply {
            activity.actionLook(this, t.btnPrimaryBg, t.btnPrimaryText, t) // disabled until all three boxes: the shared disabled look
            text = both("同意並繼續 / Agree and continue", "Agree and continue"); tag = "consent_accept"; isEnabled = false; isAllCaps = false
        }
        for ((tag, caption) in listOf(
            "consent_terms" to both("我已閱讀並同意上述完整條款。\nI have read and agree to the full Terms above.", "I have read and agree to the full Terms above."),
            "consent_transfer" to if (!GuardEngine.captureServicesAvailable) both("我了解並同意：在子女模式中，風險分數、對方帳戶名稱、風險標籤及不含訊息文字的通知會加密傳送至指定、已核對配對的家長／法定監護人；本機、中繼保護與保留期限如上。\nI understand and agree that risk scores, the other account's name, risk labels and notices without message text are sent encrypted to my verified paired parent or legal guardian, with the protection and retention described above.", "I understand and agree that risk scores, the other account's name, risk labels and notices without message text are sent encrypted to my verified paired parent or legal guardian, with the protection and retention described above.") else both("我了解並同意：在子女模式中，按已確認範圍擷取的訊息會加密轉傳至指定、已核對配對的家長／法定監護人；本機、中繼保護與保留期限如上。\nI understand and agree to the disclosed message transfer to my verified paired parent/legal guardian when this phone is in child mode, with the protections and retention described above.", "I understand and agree to the disclosed message transfer to my verified paired parent/legal guardian when this phone is in child mode, with the protections and retention described above."),
            "consent_family" to both("我只會在有合法權限的私人家庭保障情況下使用，並已與子女／家長了解用途；不作其他監視用途，也不把第 52 條當作自動合法授權。\nI will use this only for authorised private family safeguarding, with the child/parent informed, and will not treat section 52 as automatic legal permission.", "I will use this only for authorised private family safeguarding, with the child/parent informed, and will not treat section 52 as automatic legal permission.")
        )) {
            boxes[tag] = activity.checkLook(CheckBox(activity), t, 16f).apply {   // the app's one checkbox look; still a real, unticked CheckBox
                this.tag = tag; text = caption
                isChecked = false; isSaveEnabled = false; setPadding(0, dp(12), 0, dp(12))
                setOnCheckedChangeListener { _, _ -> accept.isEnabled = boxes.size == acknowledgments.size && boxes.values.all { it.isChecked } }
                content.addView(this)
            }
        }
        for ((tag, box) in boxes) box.isChecked = tag in ticked
        val error = text("", 15f).apply { setTextColor(Color.parseColor(t.warmCoral)); visibility = View.GONE }
        content.addView(error)
        accept.setOnClickListener {
            if (boxes.values.any { !it.isChecked }) return@setOnClickListener
            try { AppConsent.accept(activity, boxes.filterValues { it.isChecked }.keys); onAccepted() }
            catch (_: Exception) { error.text = both("無法儲存同意記錄；尚未啟用。請解鎖手機並重試。\nCould not save consent. Collection remains off; unlock the phone and retry.", "Could not save consent. Collection remains off; unlock the phone and retry."); error.visibility = View.VISIBLE }
        }
        content.addView(accept)
        content.addView(Button(activity).apply {
            text = both("不同意，返回主畫面 / Decline and return Home", "Decline and return Home"); tag = "consent_decline"
            activity.actionLook(this, t.btnSecondaryBg, t.btnSecondaryText, t)
            setOnClickListener { leaveToHome(activity) }
        })
        return ScrollView(activity).apply { isFillViewport = true; tag = "first_launch_consent"; addView(content) }
    }

    fun leaveToHome(activity: Activity) {
        try { activity.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: ActivityNotFoundException) { activity.moveTaskToBack(true) }
        activity.finishAndRemoveTask()
    }
}
