package app.family.igguard

import org.json.JSONObject

/**
 * Parent: what a phone reports about itself, in the language of this phone. The child phone and the stored record keep the fixed sender
 * and wording of every version, which serve as the code here; wording that is not known is shown as it came.
 */
object AlertText {
    /** Written by Convoy itself. The other reasons carry a contact's name and words, which are never changed. */
    private val ownReasons = setOf("heartbeat_ok", "pairing_verified", "test_alert", "tamper_attempt", "unlock_used", "archive_recovery")

    private class Known(pattern: String, val text: (List<String>) -> String) { val regex = Regex(pattern, RegexOption.DOT_MATCHES_ALL) }
    private fun fixed(stored: String, text: () -> String) = Known(Regex.escape(stored)) { text() }

    private val known = listOf(
        fixed("子女已在此手機停止擷取與傳送。之後不會再有新的提醒送到家長手機。") { L("子女已在子女手機停止擷取與傳送。之後不會再有新的提醒送到家長手機。", "Your child stopped capture and sending on the child phone. No new alerts will reach the parent phone after this.") },
        fixed("子女已在此手機停止分析與傳送。之後不會再有新的分數或提醒送到家長手機。") { L("子女已在子女手機停止分析與傳送。之後不會再有新的分數或提醒送到家長手機。", "Your child stopped analysis and sending on the child phone. No new scores or alerts will reach the parent phone after this.") },
        fixed("子女手機連續 5 次輸入錯誤解鎖碼/密碼，已鎖定密碼輸入 10 分鐘！") { L("子女手機連續 5 次輸入錯誤的解鎖碼或密碼，已鎖定密碼輸入 10 分鐘。", "A wrong unlock code or password was entered 5 times in a row on the child phone. Password entry is locked for 10 minutes.") },
        Known("子女手機的系統時間被往回調整約 (\\d+) 分鐘。這可能令此手機拒收家長的已簽署指令，請當面查看。") { (minutes) -> L("子女手機的系統時間被往回調整約 $minutes 分鐘。這可能令子女手機拒收家長的已簽署指令，請當面查看。", "The clock of the child phone was set back by about $minutes minutes. That phone may then refuse signed instructions from the parent phone. Please check it in person.") },
        fixed("有程式在子女手機開啟了家庭配對邀請。更換家庭需要家長主密碼；每小時最多通知一次。") { L("有程式在子女手機開啟了家庭配對邀請。更換家庭需要家長主密碼；每小時最多通知一次。", "An app on the child phone opened a family pairing invitation. Changing the family needs the parent master password. You are told at most once an hour.") },
        fixed("子女手機已用家長主密碼確認，改為配對另一個家庭。若這不是你操作的，請盡快查看。") { L("子女手機已用家長主密碼確認，改為配對另一個家庭。若這不是你操作的，請盡快查看。", "The parent master password was used on the child phone to pair it with another family. If this was not you, check it as soon as you can.") },
        fixed("子女手機已用家長主密碼確認，離開目前的家庭，回到未設定狀態。") { L("子女手機已用家長主密碼確認，離開目前的家庭，回到未設定狀態。", "The parent master password was used on the child phone to leave this family. That phone is no longer set up.") },
        fixed("子女手機記錄的 Instagram 帳號已變更。") { L("子女手機記錄的 Instagram 帳號已變更。", "The Instagram account that the child phone has on record has changed.") },
        Known("已超過 100 分鐘未收到子女手機[的嘅]定時心跳回報！子女可能已熄機、斷網或解除安裝 (?:IG Guard|Convoy)。") { L("已超過 100 分鐘未收到子女手機的定時回報。子女手機可能已關機、沒有網絡，或已解除安裝 Convoy。", "There has been no check-in from the child phone for more than 100 minutes. It may be switched off or offline, or Convoy may have been uninstalled.") },
        fixed("子女手機已用 QR 碼完成配對。") { L("子女手機已用 QR 碼完成配對。", "The child phone was paired with the QR code.") },
        fixed("子女手機主動發送加密連線測試。") { L("子女手機主動發送加密連線測試。", "An encrypted connection test sent from the child phone.") },
        fixed("子女手機已使用 6 位臨時解鎖碼解鎖 15 分鐘") { L("子女手機已使用 6 位臨時解鎖碼解鎖 15 分鐘。", "The 6-digit temporary code was used to unlock the child phone for 15 minutes.") },
        fixed("子女已提早結束私人時間。") { L("子女已提早結束私人時間。", "Your child ended the private time early.") },
        Known("子女以(.{1,12}?)開始了 (\\d+) 分鐘私人時間，至 ([\\d:]+)。期間子女手機不讀取、分析或傳送訊息，之後也不會補回。") { (by, minutes, until) ->
            L("子女以${by}開始了 $minutes 分鐘私人時間，至 $until。期間子女手機不讀取、分析或傳送訊息，之後也不會補回。",
                "Your child started $minutes minutes of private time with ${when (by) { "臨時碼" -> "the temporary code"; "家長主密碼" -> "the parent master password"; else -> by }}, until $until. During that time the child phone does not read, analyse or send messages, and nothing is added afterwards.")
        },
        Known("子女手機 \\(([^)]*)\\) 已開啟 IG 私訊保護！系統將自動偵測並同步子女 IG 帳號。") { (model) -> L("子女手機（$model）已開啟 Instagram 私訊保護。Convoy 會自動識別子女的 Instagram 帳號。", "Instagram message protection is on for the child phone ($model). Convoy finds the child's Instagram account automatically.") },
        fixed(GuardEngine.NOTICE_PAUSE_ALERT) { L(GuardEngine.NOTICE_PAUSE_ALERT, GuardEngine.NOTICE_PAUSE_ALERT.substringAfter('\n')) },
        // The three wordings of the check-in; its end marks follow it.
        Known("裝置 (.*?) (?:IG Guard|Convoy) 運作中 ?[（(]通知讀取[：:] ?(ON ✅|OFF ❌|已開啟|已關閉) [·|] 畫面保護[：:] ?(ON ✅|已開啟|選用)[）)] ?[·•] 下次(?:隨機)?回報約 (\\d+) 分鐘後(?:（時間隨機）)?") { (model, reading, screen, minutes) ->
            val read = reading == "ON ✅" || reading == "已開啟"; val protect = screen != "選用"
            L("裝置 $model Convoy 運作中（通知讀取：${if (read) "已開啟" else "已關閉"} · 畫面保護：${if (protect) "已開啟" else "選用"}）· 下次回報約 $minutes 分鐘後（時間隨機）",
                "Convoy is running on $model (notification access: ${if (read) "on" else "off"} · screen protection: ${if (protect) "on" else "optional, off"}) · next check-in in about $minutes minutes (random timing)")
        },
        Known("裝置 (.*?) Convoy 運作中（手動上載版本，不讀取 Instagram）· 下次回報約 (\\d+) 分鐘後（時間隨機）") { (model, minutes) ->
            L("裝置 $model Convoy 運作中（手動上載版本，不讀取 Instagram）· 下次回報約 $minutes 分鐘後（時間隨機）",
                "Convoy is running on $model (manual upload edition, does not read Instagram) · next check-in in about $minutes minutes (random timing)")
        },
        fixed(GuardEngine.NOTICE_OFF_UPLOAD_MARK) { L(GuardEngine.NOTICE_OFF_UPLOAD_MARK, " · the monitoring notice is off, so analysis and sending are paused") },
        fixed(GuardEngine.NOTICE_OFF_MARK) { L(GuardEngine.NOTICE_OFF_MARK, " · the monitoring notice is off, so capture is paused") },
        fixed(GuardEngine.CAPTURE_HELD_MARK) { L(" · 擷取已暫停", " · capture is paused") },
        // Written on this phone, in the language it had then.
        Known("(?:" + Regex.escape(ChildRecords.TAMPER_TEXT_ZH) + "|" + Regex.escape(ChildRecords.TAMPER_TEXT_EN) + ")") { ChildRecords.TAMPER_TEXT },
        Known("(?:" + Regex.escape(ChildRecords.DATE_TEXT_ZH) + "|" + Regex.escape(ChildRecords.DATE_TEXT_EN) + ")") { ChildRecords.DATE_TEXT },
        Known("(?:" + Regex.escape(GuardEngine.ENDED_PAIRING_TEXT_ZH) + "|" + Regex.escape(GuardEngine.ENDED_PAIRING_TEXT_EN) + ")") { GuardEngine.ENDED_PAIRING_TEXT },
        Known("(?:" + Regex.escape(DeliveryHealth.NOTICE_TEXT_ZH) + "|" + Regex.escape(DeliveryHealth.NOTICE_TEXT_EN) + ")") { DeliveryHealth.NOTICE_TEXT },
    )

    private fun own(alert: JSONObject) = alert.optString("type") != "captured_message" && alert.optString("reason") in ownReasons

    fun text(alert: JSONObject): String = alert.optString("text").let { if (own(alert)) status(it) else it }
    /** Also inside a longer line: the overview puts the time in front of the check-in. */
    fun status(stored: String): String = known.fold(stored) { s, k -> k.regex.replace(s) { k.text(it.groupValues.drop(1)) } }

    fun sender(alert: JSONObject): String = alert.optString("sender").let { if (own(alert)) senders[it.substringAfter("💓 ").substringAfter("🚨 ")]?.invoke() ?: it else name(it) }
    /** The names the child phone gives a chat that it does not name, in the language of this phone. Any other name is a contact's own. */
    fun name(stored: String): String = when (stored) {
        "群組聊天", "group chat" -> RiskLocal.GROUP_NAME
        "未能確認的聊天", "unconfirmed chat" -> RiskLocal.UNCONFIRMED_NAME
        RiskReporter.NO_NAME -> L("（沒有名稱）", "(no name)")
        else -> stored
    }
    private val senders = mapOf<String, () -> String>(
        "Capture Control" to { L("擷取控制", "Capture control") },
        "Brute-Force Protection" to { L("密碼保護", "Password protection") },
        "Clock Guard" to { L("時間檢查", "Clock check") },
        "Deep-Link Guard" to { L("配對邀請", "Pairing invitation") },
        "Re-pair Guard" to { L("配對變更", "Pairing change") },
        "Role Guard" to { L("身份變更", "Role change") },
        "Account Guard" to { L("Instagram 帳號", "Instagram account") },
        "Monitoring Notice" to { L("監察提示通知", "Monitoring notice") },
        GuardEngine.HEARTBEAT_SENDER to { L(GuardEngine.HEARTBEAT_SENDER, "Child phone check-in") },
        GuardEngine.OFFLINE_SENDER to { L(GuardEngine.OFFLINE_SENDER, "Child phone offline or Convoy uninstalled") },
        ChildRecords.TAMPER_SENDER to { L(ChildRecords.TAMPER_SENDER, "Message check") },
        ChildRecords.DATE_SENDER to { L(ChildRecords.DATE_SENDER, "Date check") },
        DeliveryHealth.NOTICE_SENDER to { L(DeliveryHealth.NOTICE_SENDER, "Delivery check") },
        "舊版本資料待復原" to { L("舊版本資料待復原", "Old data waiting to be recovered") },
    )
}
