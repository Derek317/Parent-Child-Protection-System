# Convoy Privacy Policy (Google Play edition)

繁體中文版本在英文之後。 The Traditional Chinese version follows the English text.

Updated: **27 December 2026 (Hong Kong)**. This notice describes the **Convoy 6.2.1** edition distributed on Google Play (package `app.family.convoy`), bundled Terms revision **2026-12-25-v12**. Safe Guard is the developer and operator of Convoy, answers privacy requests, and can be reached at [ppefyp2026@gmail.com](mailto:ppefyp2026@gmail.com). The English and Chinese texts are meant to say the same; tell us if you find a difference.

## What Convoy does

Convoy pairs a teen's Android phone with a dedicated parent or legal guardian's Android phone for authorized private family safeguarding. It is a monitoring app: the parent receives the information listed below from the teen's phone, and the teen's phone shows a permanent notice while it is paired. If notifications are not allowed, the notice cannot show and analysis pauses. On recent Android versions the notice can be swiped away; the app then shows it again by itself later. Surveillance of strangers, partners, staff, students or clients is prohibited.

Convoy does not read Instagram. It has no notification listener, no Accessibility service and no screen reading, and it does not read the teen's notifications or screen. The only Instagram data it sees is the export file that the teen downloads with Instagram's own "Export your information" tool and imports into Convoy on their own phone, and only after the teen agrees on that phone. Instagram passwords and Meta access tokens are not used. Convoy is independent of Meta and has no Meta approval.

Use is limited to Instagram accounts meeting Instagram's minimum age: at least 13, or higher where required. Convoy is for a parent or legal guardian with a teen aged 13 or over.

## Initial choice on each phone

Each phone shows the complete bilingual Terms of Service offline on its first screen, with three confirmations that start unticked. Nothing is analysed or sent until that phone accepts. Declining returns to Android Home and creates no acceptance receipt. A parent's acceptance does not give consent for the teen. The receipt (date, app version, Terms revision and a hash of the Terms text) is stored encrypted on that phone only.

## What stays on the teen's phone

- **The imported file.** It is read as a stream and is not copied into Convoy. Only the JSON format of Instagram's export is accepted; an HTML export is refused, because it does not reliably show who wrote a message or whether a chat is a group. Only message text, direction, time and the conversation label of one-to-one chats are kept; group chats are skipped. The file itself stays wherever the teen saved it and is not encrypted; delete it there after importing.
- **Stored chat text.** Kept only on the teen's phone, in an encrypted store: up to the latest 600 messages per conversation and nothing older than 14 days. It is read only by the risk model on the phone, and is never sent to the relay or the parent. All new messages of a chat are analysed, in blocks of 30; if some are still left out, the app's pages say so.
- **The risk model.** It arrives with the install and runs on the teen's phone, only while the phone is charging. No message text is sent anywhere for analysis. It was trained and tested on invented conversations, a small number of real grooming conversations supplied by the developer and collected with consent (10 used in training; another 10 used for validation and 10 for testing were kept out of training), conversations from the PAN-12 research corpus (chats collected for research and released to researchers on request through Zenodo) and the developer's own ordinary chats. The developer's own chats are ordinary conversations, not grooming. None of that real material is stored as files in the app or the repository, and the conversations are not stored as files inside the model. A trained model can sometimes reproduce fragments of its training text, including text written by other people in those conversations. A limited test by the developer found no reproduction of the training conversations it checked; it used one setting and one prompt length, did not include the PAN-12 conversations, cannot show whether someone could tell that a particular conversation was used in training, and cannot prove that the model never reproduces training text. Because the model is published for anyone to download, this risk is greater: anyone with the file can try to draw such fragments out, and a downloaded copy cannot be recalled. **Open question:** the lawful basis and consent for using the developer's own chats (which include messages written by other people) and PAN-12 in training has not been settled and is with a Hong Kong privacy lawyer to answer.
- **The teen's agreement, the time of the last import of a whole .zip, whether anything was imported, and the time of the parent's last request for a new import.** Small records in the app's private storage on the phone; the agreement is encrypted, the times and the import flag are not.
- **The parent's list of trusted friends.** The parent can enter account names of friends. The list goes encrypted to the teen's phone and is stored encrypted on both phones. The teen's phone repeats it in the notices and check-ins it sends to the parent, so that the two lists stay the same. It does not change the scores.

## What the parent receives

For each one-to-one chat, only:

- the other account's name;
- a risk score from 0 to 100, or "needs review";
- the time;
- risk labels, only after the teen has agreed on a page that lists them (asks for secrecy, asks for photos, asks to move to another app, asks to meet in person, mentions money or gifts, threatens to share). A label carries no message text, comes from fixed word patterns and can be wrong. The patterns cover English and traditional Chinese (including Cantonese) wording only: other languages, unusual spelling, photos, videos and voice notes are not detected;
- app status: a running number of the report, whether analysis is on, paused (and since when) or withdrawn, which setting of the parent the teen answered, whether the risk model is ready, when the last analysis ran, how many chats were scored, how many were analysed only in part, and how many were set aside because they are groups or could not be confirmed as one-to-one;
- a check-in ("heartbeat") from the teen's phone, with the time of the next one and whether the app is paused because its notice cannot show. After QR pairing it also carries delivery details about its records: how many are not yet confirmed as delivered, how long the oldest has waited, whether one ever expired, and when the parent's phone last confirmed one. They hold no content and no names. It also says which edition of Convoy the teen's phone uses;
- notices without content, for example that the teen paused, withdrew or stopped, used an unlock code, or that the phone's clock was set back;
- the phone model (`Build.MODEL`), sent at pairing, in the heartbeat and in the test alert;
- at pairing, where the phone offers it, certificates from its secure hardware about the key it uses. The parent's phone checks them and does not keep them.

The parent never receives message text, even in an emergency. The parent also sees notices without content, for example that a record failed its signature check.

This also holds when only the parent's phone has this edition and the teen's phone has another edition of Convoy that is not distributed on Google Play. That edition has its own privacy policy and can read Instagram notifications. That phone is told to send its alerts about keywords and unapproved contacts without the message text, and the parent's phone removes any text that still arrives before it is stored or shown.

## What the teen can see and control

- **What my parent sees** shows the scores, account names and risk labels that the parent's phone last confirmed as received.
- **Sent log** lists the type and time of each record sent to the parent, without content, for at most 200 entries and 30 days.
- The teen can **pause** (storing and analysis stop at once, stored messages are kept, the parent is told) or **withdraw** (the stored chat text on the teen's phone is deleted and the parent is told) at any time.
- When a chat's score reaches 50 for the first time, or again after falling below 50, and goes to the parent, the teen's phone says so, says it can be wrong, and links to a help page (999 and the Anti-Scam Helpline 18222). Any other later score of the same chat is only listed in the Sent log.
- **Stop.** The teen can stop everything on their own phone. The app tries to tell the parent, and tells the teen if it could not. The phone then sends no messages and no scores. It still connects to the relay, only to fetch signed commands from the parent, such as a release from the family.
- **Temporary unlock.** With a code from the parent (15 minutes) or the parent's master password (3 minutes) the app takes a real pause: nothing is read, analysed or sent in that time, and nothing from it is collected later. Check-ins and notices without content continue; one tells the parent when the pause starts and when it ends.
- The teen's phone checks in about every 15 minutes in the background to send a heartbeat when one is due and to ask the relay for parent commands. Android may delay this under battery saving.

## Pairing

The parent phone shows a one-time QR code, new each time, valid for 3 minutes and usable once. The teen's phone scans it, shows 6 digits, and the parent types them on the parent phone and confirms with its own screen lock or biometric. The camera is used only on the scan screen, on the teen's phone, to read the QR code. No image is stored or sent.

The teen's phone creates a signing key in its Android Keystore that cannot be exported, and signs every record it sends. The parent phone refuses and does not store a record without a valid signature, and tells the parent without content.

## The relay and who handles data

Records travel encrypted with a family key that only the two phones hold, through TLS, over a relay that Safe Guard runs on Cloudflare. Safe Guard and Cloudflare handle only encrypted data and connection metadata: encrypted packets, room identifiers, delivery metadata and network connection information. They cannot read the contents. Encryption does not protect an unlocked or compromised phone, or copies made outside the app. Convoy shows no ads and shares no data with advertisers or other third parties.

## Parent phone

The parent screens require the phone's biometric or screen lock and relock when the app leaves the foreground. Background receiving continues while they are locked. Received reports are stored in an app-private archive with field encryption; time, category and status data remain visible. The parent can delete a record, or **Delete all evidence for this family**.

## Retention and deletion

- **Teen's phone, waiting to be sent.** New records waiting to be sent are kept for at most 7 days, then removed.
- **Teen's phone, stored chat text.** Up to the latest 600 messages per conversation, nothing older than 14 days. Deleted when the teen withdraws or stops, the parent switches the mode off or updates the family key, the consent wording changes in an update, the model is removed, the role or family changes, or the room is deleted. Pausing does not delete it.
- **Relay, not yet collected.** Encrypted packets that have not been collected are kept for at most 7 days, and are removed sooner once collected. The relay also keeps content-free packet records (identifier hashes, type and deadline) for up to 3 days after each packet's deadline.
- **Relay, no connection.** If neither phone has connected for 90 days in a row, the room registration and any waiting packets are deleted. A room is deleted sooner when no child phone ever joined it (after 2 days without a connection, or later while a command from the parent phone still waits there, at most 7 days) or when it was in use for less than a day after a child phone joined (after 14 days without a connection); the relay then keeps nothing of it. Rooms opened before the relay was updated for version 6.2 keep the 90 days. An authenticated parent can also delete the room in the app, which reports whether the relay confirmed it. A room that a child phone joined is retired for good when a parent deletes it or it reaches the 90 days: the relay keeps only a content-free marker with no expiry, so the room cannot be used again. For a deleted room that no child phone joined, the marker is removed after 14 days (not for a room opened before the relay was updated for version 6.2: its marker has no expiry).
- **Parent's phone.** New archive records are kept 30 days by default, counted from when the parent's phone receives them, with shorter periods available. A single record can be kept once for 90 days. Scores that were already received stay after the teen withdraws. They expire after the archive's retention period, counted from when they were scored. They hold no message text but do hold the other account's name, which is personal data.
- **Each phone.** Android Settings, Apps, Convoy, Storage, Clear data (or uninstall) removes that phone's queue, settings, pairing and acceptance receipt. Do this on both phones. Copies already delivered or made outside the app are not recalled.
- **Asking us to delete.** Email [ppefyp2026@gmail.com](mailto:ppefyp2026@gmail.com) with the subject **Convoy data deletion request**. Say what you want removed and whether it concerns a phone, the relay or earlier support correspondence. Convoy has no user accounts to delete. Safe Guard cannot read or delete the records stored on your phones; use the steps above for those.
- **Provider records.** Cloudflare logging, hosting regions and backups have not been independently verified, and relay deadlines do not establish their lifetimes. No fixed retention period for support emails has been verified.

## Limits

Scores can be wrong in both directions. A low score does not mean a chat is safe, and a high score does not mean anyone did something wrong. The model cannot reliably tell sexual conversation between adults from grooming. The file comes from the teen, so the parent cannot know that it is complete or unedited. A rooted or compromised phone, a parent who pairs a device that is not the teen's, or a teen who scans a stranger's QR code is not protected against. A modified program can still imitate the teen's phone; the parent is warned when a phone cannot prove that it is unmodified. Someone with full control of a compromised parent phone can still read what the app on it can read. The relay runs on a free plan with a daily allowance: a stranger can use that allowance up, and alerts are then delayed until the allowance is renewed. If you believe a child is in immediate danger, call 999 (Hong Kong).

## Family use and Hong Kong law

Section 52 of Hong Kong's Personal Data (Privacy) Ordinance (Cap. 486) concerns personal data held by an individual and concerned only with the management of his personal, family or household affairs, or so held only for recreational purposes. It exempts qualifying data from the Data Protection Principles, Parts 4 and 5, and sections 36 and 38(b), rather than every provision of the Ordinance. Whether a particular use qualifies depends on its facts. It does not automatically exempt Safe Guard's or Cloudflare's processing. Neither this notice, acceptance of the Terms nor an Android permission is legal certification or blanket permission to process others' information. The other person in a chat is not asked, and their account name reaches the parent.

## Contact and privacy requests

If your information appears in Convoy, email [ppefyp2026@gmail.com](mailto:ppefyp2026@gmail.com) to ask about access, correction, or deletion. Describe what you are asking for and whether it concerns a phone, the relay, or prior support correspondence. Safe Guard may need to verify your identity or authority before disclosing information or acting on a request. Share only what is necessary. Keep passwords, pairing QR codes, encryption keys and private message text out of your initial email.

---

# Convoy 私隱政策（Google Play 版本）

更新日期：**2026 年 12 月 27 日（香港時間）**。本通知說明在 Google Play 分發的 **Convoy 6.2.1** 版本（套件名稱 `app.family.convoy`），內附條款修訂 **2026-12-25-v12**。Convoy 的開發者及營運者是 Safe Guard，亦負責處理私隱要求，可電郵至 [ppefyp2026@gmail.com](mailto:ppefyp2026@gmail.com) 聯絡。中文及英文版本的意思應該相同；如你發現兩者有分別，請告訴我們。

## Convoy 做甚麼

Convoy 把青少年的 Android 手機與指定家長或法定監護人的 Android 手機配對，用於獲授權的私人家庭保障。它是監察 App：家長會收到下文列出、來自青少年手機的資料；配對期間，青少年的手機會一直顯示通知；如未允許通知，便無法顯示，分析亦會暫停。在較新的 Android 版本，通知可被掃走；App 之後會自行再次顯示。禁止用來監視陌生人、伴侶、員工、學生或客戶。

Convoy 不會讀取 Instagram。它沒有通知監聽、沒有無障礙服務，亦不讀取畫面；它不會讀取青少年的通知或畫面。它唯一看到的 Instagram 資料，是青少年用 Instagram 自己的「匯出你的資料」工具下載，再在自己手機匯入 Convoy 的匯出檔案，而且只在青少年於該手機同意之後。Convoy 不使用 Instagram 密碼或 Meta 存取權杖。Convoy 獨立於 Meta，未獲 Meta 批准。

只限用於符合 Instagram 最低年齡的帳戶：至少 13 歲，或當地要求的更高年齡。Convoy 供家長或法定監護人與 13 歲或以上的青少年使用。

## 每部手機的首次選擇

每部手機的第一個畫面會離線顯示完整的雙語使用條款，三個確認方格預設不勾選。該手機接受之前，不會分析或傳送任何內容。拒絕會返回 Android 主畫面，不會產生接受收據。家長的接受不代表青少年同意。收據（日期、App 版本、條款修訂及條款文字的雜湊值）只以加密方式存於該手機。

## 留在青少年手機的資料

- **匯入的檔案。** 檔案以串流讀取，不會複製到 Convoy。只接受 Instagram 匯出的 JSON 格式；HTML 匯出會被拒絕，因為它不能可靠顯示訊息由誰所寫，或對話是否群組。只保留一對一對話的訊息文字、方向、時間及對話標籤；群組對話會略過。檔案本身留在青少年儲存它的位置，而且沒有加密；匯入後請在該處刪除。
- **儲存的對話文字。** 只存於青少年手機的加密儲存：每個對話最多保留最新 600 則訊息，不超過 14 天。只有手機上的風險模型會讀取，絕不會傳送到中繼站或家長。對話的所有新訊息會以每 30 則為一組分析；如仍有部分未有分析，App 的頁面會說明。
- **風險模型。** 模型隨安裝提供，在青少年手機上運行，只在手機充電時進行。訊息文字不會為分析而傳到任何地方。模型的訓練及測試使用虛構對話、開發者提供並經同意收集的少量真實誘騙對話（10 段用於訓練；另有 10 段用於驗證、10 段用於測試，均沒有用於訓練）、PAN-12 研究語料庫的對話（為研究而收集，經 Zenodo 按申請提供予研究人員的聊天），以及開發者自己的普通聊天。開發者自己的聊天是普通對話，並非誘騙對話。這些真實資料沒有以檔案形式存於 App 或儲存庫，對話亦沒有以檔案形式存於模型內。經訓練的模型有時可能重現訓練文字的片段，包括其他人在這些對話中所寫的文字。開發者的有限測試沒有發現模型重現所檢查的訓練對話；測試只用了一種設定及一種提示長度，不包括 PAN-12 的對話，不能顯示別人能否得知某段對話曾用於訓練，亦不能證明模型永不重現訓練文字。由於模型公開供任何人下載，這項風險更大：任何持有檔案的人都可嘗試抽取這些片段，而已下載的副本無法收回。**未解決的問題：** 使用開發者自己的聊天（包括其他人所寫的訊息）及 PAN-12 作訓練的合法依據及同意，尚未有定論，正待香港私隱律師解答。
- **青少年的同意記錄、上次匯入完整 .zip 的時間、是否曾匯入任何資料，以及家長最近一次要求重新匯入的時間。** 存於手機上 App 私有儲存空間的小量記錄；同意記錄經加密，時間及匯入標記則沒有。
- **家長的信任好友名單。** 家長可輸入好友的帳戶名稱。名單會加密傳送到青少年的手機，並以加密方式存於兩部手機。青少年的手機傳送通知及定時回報給家長時會附上這份名單，令兩部手機的名單保持一致。名單不會改變分數。

## 家長會收到甚麼

每個一對一對話只包括：

- 對方的帳戶名稱；
- 0 至 100 的風險分數，或「需要查看」；
- 時間；
- 風險標籤，只在青少年於列出標籤的頁面同意之後（要求保密、索取相片、要求轉到其他 App、要求見面、提及金錢或禮物、威脅公開）。標籤不含訊息文字，來自固定字詞規則，可能出錯。規則只涵蓋英文及繁體中文（包括廣東話）的字句：其他語言、特殊寫法、相片、影片及語音訊息都不會被偵測；
- App 狀態：報告的順序編號，分析是否開啟、暫停（及暫停時間）或撤回，青少年回應了家長的哪一項設定，風險模型是否已準備好，上次分析時間，已評分的對話數目，只分析了一部分的對話數目，以及因屬群組或無法確認為一對一而略過的數目；
- 青少年手機的定時回報（「心跳」），附有下一次回報的時間，以及 App 是否因無法顯示通知而暫停。以 QR 碼配對後，亦附有記錄的送達情況：有多少尚未確認送達、最舊的一項等了多久、曾否有記錄過期，以及家長手機上次確認收到的時間。當中不含內容或名稱。它亦會註明青少年的手機使用哪個 Convoy 版本；
- 不含內容的通知，例如青少年已暫停、撤回或停止、使用了解鎖碼，或手機時鐘被調後；
- 手機型號（`Build.MODEL`），在配對時、心跳及測試提醒中傳送；
- 配對時（如手機支援），手機安全硬件就其所用金鑰發出的證書。家長手機核對後不會保留。

家長絕不會收到訊息文字，緊急情況亦然。家長亦會看到不含內容的通知，例如某項記錄未能通過簽署核實。

如只有家長的手機使用本版本，而青少年的手機使用並非在 Google Play 分發的另一個 Convoy 版本，情況亦一樣。該版本有自己的私隱政策，並可讀取 Instagram 通知。該手機會被告知，傳送有關關鍵字及未經認可聯絡人的提醒時不附訊息文字；如仍有文字送達，家長的手機會在儲存或顯示之前移除。

## 青少年可以看到及控制甚麼

- **家長看到甚麼** 顯示家長手機上次確認收到的分數、帳戶名稱及風險標籤。
- **已傳送記錄** 列出每項傳送給家長的記錄的類型及時間，不含內容，最多 200 項及 30 天。
- 青少年可隨時 **暫停**（儲存及分析即時停止，已儲存的訊息保留，家長會獲告知）或 **撤回**（刪除青少年手機上儲存的對話文字，家長會獲告知）。
- 當某個對話的分數首次達到 50 分，或跌穿 50 分後再次達到，並傳給家長時，青少年的手機會說明此事、說明它可能出錯，並連結至協助頁面（999 及防騙易熱線 18222）。同一對話之後的其他分數只會列在已傳送記錄。
- **停止。** 青少年可在自己的手機停止一切。App 會嘗試告知家長；如未能告知，會向青少年說明。之後手機不會傳送訊息或分數。它仍會連接中繼站，只為收取家長經簽署的指令，例如解除家庭配對。
- **臨時解鎖。** 使用家長提供的解鎖碼（15 分鐘）或家長主密碼（3 分鐘）時，App 會真正暫停：這段時間不會讀取、分析或傳送任何內容，之後亦不會補收。不含內容的定時回報及通知會繼續，其中一項會告訴家長暫停何時開始及結束。
- 青少年的手機約每 15 分鐘在背景檢查一次，在到期時傳送心跳，並向中繼站查詢家長指令。Android 在省電時可能延遲這項檢查。

## 配對

家長手機顯示一次性 QR 碼，每次都是新的，3 分鐘內有效，只可使用一次。青少年的手機掃描後會顯示 6 位數字，家長在家長手機輸入這些數字，並以該手機的螢幕鎖或生物辨識確認。相機只在青少年手機的掃描畫面使用，用來讀取 QR 碼。不會儲存或傳送影像。

青少年的手機會在 Android Keystore 建立一個不可匯出的簽署金鑰，並簽署它傳送的每項記錄。家長手機會拒絕沒有有效簽署的記錄，不會儲存，並以不含內容的方式告知家長。

## 中繼站及誰會處理資料

記錄以只有兩部手機持有的家庭金鑰加密，經 TLS 透過 Safe Guard 在 Cloudflare 上運作的中繼站傳送。Safe Guard 及 Cloudflare 只處理加密資料及連線中繼資料：加密封包、房間識別碼、傳送中繼資料及網絡連線資料。他們不能閱讀內容。加密不能保護已解鎖或已被入侵的手機，或在 App 以外製作的副本。Convoy 不顯示廣告，亦不會與廣告商或其他第三方分享資料。

## 家長手機

家長畫面須以手機的生物辨識或螢幕鎖驗證，App 離開前景時會重新鎖定。鎖定期間背景接收會繼續。收到的報告存於 App 私有的封存，並以欄位加密；時間、類別及狀態資料仍可見。家長可刪除個別記錄，或選擇 **刪除此家庭的全部證據**。

## 保留及刪除

- **青少年手機，等待傳送。** 等待傳送的新記錄最多保留 7 天，之後移除。
- **青少年手機，儲存的對話文字。** 每個對話最多保留最新 600 則訊息，不超過 14 天。青少年撤回或停止、家長關閉此模式或更新家庭金鑰、更新後同意說明的文字有改動、模型被移除、身份或家庭改變，或房間被刪除時，便會刪除。暫停不會刪除。
- **中繼站，尚未取走。** 未被取走的加密封包最多保留 7 天，取走後會較早移除。中繼站亦會保留不含內容的封包記錄（識別碼雜湊、類型及期限），直至每個封包期限後最多 3 天。
- **中繼站，沒有連線。** 如兩部手機連續 90 天均沒有連線，房間登記及任何等候的封包會被刪除。有兩種房間會較早刪除，中繼站亦不會保留其任何資料：從未有子女手機加入的房間，沒有連線 2 天後刪除（如仍有家長手機的指令在等候，則待該指令到期，最長 7 天）；子女手機加入後使用不足一天的房間，沒有連線 14 天後刪除。中繼站為 6.2 版更新之前開設的房間仍為 90 天。已驗證的家長亦可在 App 內刪除房間，App 會說明中繼站是否已確認。曾有子女手機加入的房間，被家長刪除或滿 90 天後會永久停用：中繼站只保留一個不含內容、沒有期限的標記，令該房間不能再次使用。從未有子女手機加入的房間被刪除後，標記於 14 天後移除（中繼站為 6.2 版更新之前開設的房間除外：其標記沒有期限）。
- **家長手機。** 新封存記錄預設保留 30 天，由家長手機收到時起計，亦可選較短期限。個別記錄可保留一次 90 天。青少年撤回後，已收到的分數仍會保留。分數在封存的保留期限後到期，由評分時起計。分數不含訊息文字，但含有對方的帳戶名稱，屬個人資料。
- **每部手機。** 在 Android 設定、應用程式、Convoy、儲存空間、清除資料（或解除安裝），會移除該手機的佇列、設定、配對及接受收據。請在兩部手機分別進行。已送達或在 App 以外製作的副本不會收回。
- **要求我們刪除。** 電郵至 [ppefyp2026@gmail.com](mailto:ppefyp2026@gmail.com)，主旨寫 **Convoy data deletion request**，說明你想刪除甚麼，以及是關於手機、中繼站還是以往的支援通訊。Convoy 沒有用戶帳戶需要刪除。Safe Guard 不能閱讀或刪除存於你手機的記錄；請使用上述步驟。
- **供應商記錄。** Cloudflare 的日誌、寄存地區及備份未經獨立核實，中繼站的期限不代表它們的保留時間。支援電郵的固定保留期限亦未經核實。

## 限制

分數兩個方向都可能出錯。低分不代表對話安全，高分不代表有人做錯事。模型不能可靠分辨成年人之間的性對話與誘騙。檔案由青少年提供，所以家長無法得知它是否完整或未經修改。以下情況沒有保護：已 root 或已被入侵的手機、家長配對了並非屬於該青少年的裝置，或青少年掃描了陌生人的 QR 碼。經修改的程式仍可冒充青少年的手機；如手機不能證明自己未經修改，家長會收到警告。完全控制了被入侵家長手機的人，仍可讀取該手機上 App 能讀取的內容。中繼站使用設有每日限額的免費計劃：陌生人可以耗盡該限額，提醒便會延遲，直至限額更新。如你認為有兒童正面對即時危險，請致電 999（香港）。

## 家庭使用及香港法律

香港《個人資料（私隱）條例》（第 486 章）第 52 條，涉及由個人持有、並只與其私人事務、家庭事務或家居事務的管理有關的個人資料，或只為消閒目的而如此持有的個人資料。它令符合條件的資料獲豁免於保障資料原則、第 4 及 5 部，以及第 36 及 38(b) 條，而不是條例的每一項條文。個別用途是否符合，視乎事實而定。它不會自動豁免 Safe Guard 或 Cloudflare 的處理。本通知、接受條款或 Android 權限，均不是法律認證，亦不是處理他人資料的全面許可。對話的另一方不會被徵詢，而其帳戶名稱會傳到家長。

## 聯絡及私隱要求

如你的資料出現在 Convoy，請電郵至 [ppefyp2026@gmail.com](mailto:ppefyp2026@gmail.com) 查詢查閱、更正或刪除。請說明你的要求，以及是關於手機、中繼站還是以往的支援通訊。Safe Guard 在披露資料或處理要求之前，可能需要核實你的身份或權限。只提供必要的資料。請不要在首封電郵附上密碼、配對 QR 碼、加密金鑰或私人訊息文字。
