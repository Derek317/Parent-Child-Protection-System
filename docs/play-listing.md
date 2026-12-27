# Google Play listing and declarations (Play edition)

Draft for the Play Console. It describes the **Play edition** only: manual upload, no notification or screen reading. Check every line against the build before submitting. Never add "detects grooming", "approved by Meta" or any accuracy promise.

## Package name

`app.family.convoy`. It is fixed for good at the first upload. The edition on GitHub keeps `app.family.igguard`, so the two are separate apps: one cannot update the other, and both can be installed on one phone.

## Store listing

**App name:** Convoy: family chat safety

**Short description (English, 80 characters max):**
A teen shares risk scores for Instagram chats with a parent. No message text.

**Short description (繁體中文):**
青少年與家長分享 Instagram 對話的風險分數，不分享訊息內容。

**Full description (English):**

Convoy is a family safety app for a parent and a teen who both agree to use it. It is a monitoring app: the parent receives information from the teen's phone, and the teen's phone shows a permanent notice while Convoy is set up. If notifications are not allowed, the notice cannot show and analysis pauses. On recent Android versions the notice can be swiped away; the app then shows it again by itself later.

How it works
- The teen downloads their own Instagram data, in JSON format, with Instagram's "Export your information" tool and imports the file into Convoy on their own phone.
- The teen's phone analyses one-to-one chats with a model that runs on the phone. Chat text stays on the teen's phone.
- The parent's phone receives, for each chat: the other account's name, a risk score from 0 to 100 (or "needs review"), the time, and, when the teen agreed to them, labels such as "asks for secrecy". It also receives the app's status: a running number of each report, which of the parent's settings was answered, paused or withdrawn, whether the model is ready, when the last analysis ran, how many chats were scored, analysed only in part or set aside, a regular check-in with delivery counters, notices without content (for example paused, stopped or unlock code used), the app edition, the phone model and, at pairing, certificates about the phone's key. The parent never receives message text.
- Results travel encrypted between the two phones through a relay that cannot read them.

What the teen controls
- The teen must agree on their own phone before anything is analysed.
- "What my parent sees" shows the teen the scores, account names and labels that the parent's phone last confirmed as received.
- "Sent log" lists what the phone has sent, by type and time: the latest 200 entries, for 30 days.
- The teen can pause or withdraw at any time. The parent is told.
- During a temporary unlock nothing is analysed and no score is sent; check-ins without content continue.
- When a chat's score first reaches 50, or reaches it again after falling below, and goes to the parent, the teen is told too, with a help page.

Languages: English and Traditional Chinese.

Limits you should know
- The scores can be wrong in both directions. A low score does not mean a chat is safe, and a high score does not mean someone did something wrong.
- Convoy does not read Instagram, notifications or the screen in this edition. It only sees the export files the teen imports.
- Convoy is independent of Meta and Instagram.
- For private family use by a parent or legal guardian with a teen aged 13 or over. Do not use it to monitor any other person.

**Full description (繁體中文):** translate the English text above line by line; keep the same limits.

## Monitoring-app requirements

| Requirement | How the build meets it |
|---|---|
| `isMonitoringTool` manifest flag | `child_monitoring`, set in every build |
| Persistent notification while the app runs | Shown on the teen's phone whenever it is paired. If notifications are not allowed it cannot show, and analysis pauses. If it is swiped away, the app shows it again by itself later |
| No hiding or disguising | The app has a launcher icon and name on both phones; no stealth mode exists |
| Listing discloses all monitoring | The "How it works" section above lists everything the parent receives |
| Only parents monitoring children | Stated in the listing and in the Terms; both phones must accept the Terms |

## Permissions and declarations

| Item | Why the app needs it |
|---|---|
| `INTERNET` | Encrypted relay connection between the two phones |
| `POST_NOTIFICATIONS` | The monitoring notice, alerts to the parent, the notice to the teen |
| `CAMERA` | The teen's phone scans the parent's pairing QR code; no image is stored or sent |
| `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_DATA_SYNC` | The parent's phone keeps the relay connection to receive alerts. Play asks for a declaration and a short video for foreground service types |
| `RECEIVE_BOOT_COMPLETED`, job scheduling | Background check-in about every 15 minutes |
| `ACCESS_NETWORK_STATE` | Lets Android run the parent phone's background check only when there is a connection |
| `USE_BIOMETRIC` | The parent unlocks the parent screens with the phone's own fingerprint or screen lock |
| `HIDE_OVERLAY_WINDOWS` | While Convoy is on screen, Android 12 and later hide windows that other apps draw over it, so that nobody can be tricked into a tap |
| AccessibilityService | **Not in the Play edition** |
| NotificationListenerService | **Not in the Play edition** |

## Data safety form

| Question | Answer |
|---|---|
| Does the app collect or share user data? | Yes |
| Data collected from the teen's phone and sent off the device | Risk scores, the other account's name in each chat, risk labels, times, app status (a running number of the report, paused and since when, withdrawn, which parent setting was answered, whether the risk model is ready, when the last analysis ran, how many chats were scored, how many were analysed only in part, how many were set aside as groups or unconfirmed), heartbeat with the time of the next one, delivery counters (how many records wait for the parent, how long the oldest has waited, whether one expired, when the parent's phone last confirmed one), app edition, notices without content (paused, withdrawn, stopped, unlock code used, clock set back), phone model (sent at pairing, in the heartbeat and in the test alert), and at pairing, where available, certificates about the phone's hardware key (checked on the parent phone, not kept). Sent to the paired parent phone only, end-to-end encrypted |
| Data the parent enters | The trusted-friends list: account names typed by the parent. Sent to the paired teen's phone, stored encrypted there, and repeated in the notices and check-ins that phone sends back. End-to-end encrypted |
| Messages | Processed on the device only; not sent off the device in this edition |
| Is data encrypted in transit? | Yes |
| Can users request deletion? | Yes: withdraw in the app, "Delete all evidence for this family" on the parent phone, or the contact address in the privacy policy |
| Data shared with third parties | None. The relay operator (the developer, on Cloudflare) handles encrypted data and connection metadata only |
| Purpose | App functionality (family safety) |

## App content checklist

One line per form on Play Console's **App content** page. The names of the forms can change; answer from the build.

| Form | Answer |
|---|---|
| Privacy policy | The public address of a page with the text of `docs/convoy-play-privacy-policy.md` and nothing else. **Still to do:** put it on a page that needs no login and does not lead to a download of any app; a repository page does not fit. The app shows the same text offline: on the first page before agreeing, and in **Settings > Privacy policy** on both phones |
| Ads | No ads. No in-app purchases |
| App access | Parts of the app are restricted: they need two paired phones. Give the steps in "How a reviewer can test" below. There is no account and no login |
| Target audience | 13-15, 16-17, 18 and over. Not for children under 13 (Instagram's minimum age is 13) |
| Content rating | Fill in the questionnaire as a utility, not a game or a social network. Say that users cannot contact strangers in the app, that it does not share location, that it has no purchases, and that it shows safety text about online grooming and help lines |
| Data safety | The table above. Google does not require end-to-end encrypted data that the developer cannot read to be declared as collected. The fuller answer is kept because the paired parent can read the results and the relay handles connection metadata |
| Data deletion | No account can be created, so there is no account deletion address. For the question on deleting data, give the privacy policy address; its section "Retention and deletion" has the steps and the contact. Do not give the address of `docs/ig-guard-data-deletion.md`: it describes the other edition |
| Foreground service | `dataSync`, on the parent phone only. See below |

### How a reviewer can test

Paste this into **App access**, in English, and attach the sample file.

1. Use two Android phones with a screen lock and an internet connection. Install the app on both from the test track and accept the Terms on each.
2. Phone A: **I'm a parent > Continue**. Tap **Generate a strong password**, note it, then **Create family**. Unlock with the phone's own screen lock when asked.
3. Phone B: **This is a child's phone > Continue**, then **Scan QR code**.
4. Phone A: **Family > Add a child**. Phone B scans the code (valid for 3 minutes). Type the 6 digits shown on phone B on phone A and confirm.
5. Phone A: **Overview > Turn on AI risk analysis** and confirm. Phone B: open **Read and decide**, then **I agree**.
6. Phone B: import the sample file (invented chats, in the JSON format of an Instagram export). Its messages must be less than 14 days old, so make a new one for each submission.
7. Phone B: connect the charger. Analysis runs only while charging, and can take several minutes. The score then appears on phone A.
8. Phone B: **What my parent sees**, **Sent log**, pause and withdraw show the teen's controls.

Try these steps on two phones with the submitted build before sending them.

### Foreground service declaration (dataSync)

- **What it does.** On the parent phone it keeps the encrypted relay connection open to receive the safety alerts, scores and check-ins that the paired child phone sends. The parent starts it by setting the phone up as the parent phone. A notification shows as long as it runs. It does not run on the child phone.
- **If it is interrupted or delayed.** An alert about a possible risk to a child arrives late. A scheduled check about every 15 minutes takes over, but Android can delay that by hours while the phone is idle. Android also stops this service type after a time limit; the app then tells the parent that alerts can be delayed.
- **Video.** Show, in one take: (1) the parent phone with the app open and paired; (2) the app sent to the background and the "Parent connection active" notification; (3) an action on the child phone, for example its connection test; (4) the alert arriving on the parent phone while the app is in the background.

## Before the first upload

1. Closed test: at least 12 testers opted in for 14 days in a row. This applies to personal developer accounts created after 13 November 2023.
2. Play App Signing: decide whether Google creates the app signing key or an own key is uploaded. This is the developer's decision and action. The Play edition is a separate app (see "Package name"), so it cannot update the GitHub edition whichever key is chosen.
3. The relay runs on Cloudflare's free plan (100,000 requests a day for all families together). Move to the paid plan and add a rate limit when funding allows, and before usage nears that limit.
4. From 6.2 on, each release on GitHub carries the unsigned Play-edition bundle as `Convoy-<version>-play-unsigned.aab`, next to the APK. The build server holds no Play key, and Google Play does not accept an unsigned bundle. On the developer's own machine:
   1. Download the bundle and `SHA256SUMS` from the release.
   2. Compare the bundle's SHA-256 with `SHA256SUMS` and with the value in the summary of the build run's `play-bundle` job (`sha256sum <file>`, or `Get-FileHash <file>` in PowerShell). Stop if they differ.
   3. Sign it with the upload key: `jarsigner -keystore <upload keystore> Convoy-<version>-play-unsigned.aab <alias>`.
   4. Upload it in the Play Console.
