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

Convoy is a family safety app for a parent and a teen who both agree to use it. It is a monitoring app: the parent receives information from the teen's phone, and the teen's phone shows a permanent notice while Convoy is set up.

How it works
- The teen downloads their own Instagram data with Instagram's "Export your information" tool and imports the file into Convoy on their own phone.
- The teen's phone analyses one-to-one chats with a model that runs on the phone. Chat text stays on the teen's phone.
- The parent's phone receives, for each chat: the other account's name, a risk score from 0 to 100 (or "needs review"), the time, and, when the teen agreed to them, labels such as "asks for secrecy". The parent never receives message text.
- Results travel encrypted between the two phones through a relay that cannot read them.

What the teen controls
- The teen must agree on their own phone before anything is analysed.
- "What my parent sees" shows the teen exactly what the parent receives.
- "Sent log" lists everything the phone has sent, by type and time.
- The teen can pause or withdraw at any time. The parent is told.
- When the parent is told about a risky chat, the teen is told too, with a help page.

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
| Persistent notification while the app runs | Shown on the teen's phone whenever it is paired |
| No hiding or disguising | The app has a launcher icon and name on both phones; no stealth mode exists |
| Listing discloses all monitoring | The "How it works" section above lists everything the parent receives |
| Only parents monitoring children | Stated in the listing and in the Terms; both phones must accept the Terms |

## Permissions and declarations

| Item | Why the app needs it |
|---|---|
| `INTERNET` | Encrypted relay connection between the two phones |
| `POST_NOTIFICATIONS` | The permanent monitoring notice, alerts to the parent, the notice to the teen |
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
| Data collected from the teen's phone and sent off the device | Risk scores, the other account's name in each chat, risk labels, times, app status (paused, withdrawn), heartbeat, phone model (sent at pairing, in the heartbeat and in the test alert). Sent to the paired parent phone only, end-to-end encrypted |
| Messages | Processed on the device only; not sent off the device in this edition |
| Is data encrypted in transit? | Yes |
| Can users request deletion? | Yes: withdraw in the app, "Delete all evidence for this family" on the parent phone, or the contact address in the privacy policy |
| Data shared with third parties | None. The relay operator (the developer, on Cloudflare) handles encrypted data and connection metadata only |
| Purpose | App functionality (family safety) |

## Target audience and content

- Target age groups: 13-15, 16-17, 18 and over. Not for children under 13 (Instagram's minimum age is 13).
- Ads: none. In-app purchases: none.
- Privacy policy URL: the published `docs/convoy-play-privacy-policy.md`.

## Before the first upload

1. Twelve testers opted in for 14 days in a row (closed test).
2. Play App Signing: decide whether to upload the existing signing key, so the Play build and the GitHub build can update each other. This is the developer's decision and action.
3. The relay runs on Cloudflare's free plan (100,000 requests a day for all families together). Move to the paid plan and add a rate limit when funding allows, and before usage nears that limit.
4. Each version-tag build attaches an unsigned Play-edition bundle to its run as the artifact `convoy-play-bundle-unsigned`, kept for 7 days. The build server holds no Play key: download the bundle, sign it with the upload key on the developer's own machine (`jarsigner -keystore <upload keystore> app-release.aab <alias>`), then upload it in the Play Console.
