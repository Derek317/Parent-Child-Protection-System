# Changelog

## 6.2.1 — documented 27 December 2026 (Hong Kong)

Fixes from a review of 6.2. Full notes: [6.2.1 release notes](docs/releases/6.2.1.md).

- Scores: a score that waited during a family key update is accepted; a report with a chat that newly reaches 50 sounds again, at most once per chat in 14 days; a child phone clock that was ahead no longer hides later scores; an older report no longer lowers a score; a deleted score is not shown when it is sent again.
- Alerts: the notification is raised as soon as an alert or score is saved; a check-in is sent later, not left out, when storage is busy for a short time.
- Family key update: the parent phone no longer deletes the earlier relay room before the child phone has reported with the new key; an interrupted update keeps the new password.
- Pairing: "Add a child" asks before it replaces a waiting pairing; waiting reports are read before a pairing is undone; deleting the room of a cancelled pairing is tried again.
- Child phone: the Sent log names long records correctly and lists unreadable ones; its screens say when the parent may not have been told, when newer scores are not confirmed, and when sending is stopped.
- The parent phone keeps a score for the storage time counted from its arrival, so a late one is in the list too. Terms revision 2026-12-27-v13.
- The model that gives the risk scores is unchanged.

## 6.2 — documented 26 December 2026 (Hong Kong)

Signed pairings only, private time, the privacy policy in the app. Full notes: [6.2 release notes](docs/releases/6.2.md).

- Update both phones, the parent phone first. Pairings made through a chat invitation have ended; pair again with the QR code. This replaces the earlier end date of 1 April 2027.
- The child is asked to agree to AI risk analysis again; messages stored for it are deleted. Instagram exports must be in JSON format.
- Privacy: the policy can be read in the app; the unlock is private time in which no message is read, stored, analysed or sent.
- Pairing: neither phone can choose the check digits; the child phone's secure hardware can prove its key; only a verifier of a new master password is kept.
- Analysis: new messages are analysed in blocks of 30; up to 600 messages per chat are kept for at most 14 days, and the app says when some were left out.
- Delivery: unsent records are kept for 7 days; every captured message with a listed keyword raises at least one alert.
- Screens: one language at a time; the Google Play edition describes only what it does.
- Relay: limits for every connection and room; deleting a room needs its own signed proof.
- Build: signed APK, unsigned Google Play bundle and SHA-256 sums, or no release at all.
- Terms revision 2026-12-25-v12.

## 6.1-hotfix.3 — documented 1 December 2026 (Hong Kong)

- The Google Play edition's consent page now describes manual upload only: what the phone sends (scores, the other account's name, agreed labels, times, status, phone model), that message text is never sent, and how to pause or withdraw. It no longer mentions capture or Android access permissions. The GitHub edition's consent page is unchanged.
- In manual-upload mode, the monitoring notice now also pauses analysis and sending, and the parent is told.
- A wrong-password lockout now starts again in full (10 minutes) after a reboot. The 6.0.4 known limit, that lockout time in the last minutes before a reboot is not counted, no longer applies.
- Importing an Instagram export accepts only `content://` files.
- The Google Play edition has its own privacy policy, [convoy-play-privacy-policy.md](docs/convoy-play-privacy-policy.md), and the Play listing points to it. The phone model is added to the Data safety table.
- **Child phones without Convoy's notification permission:** Convoy still works only while its monitoring notice can show. A child phone on Android 13 or later is now asked for that permission right after pairing, and once when Convoy is opened after an update. Until it is allowed, the child overview says that Convoy is paused, the "protection is on" message is not sent, and the parent gets one alert and a warning on the overview.
- **Two-way capture and scores-only mode:** a two-way confirmation given during scores-only mode ends with that mode, and the child is asked to confirm again with the normal notice. Confirmations made before this version do not record which notice was shown, so after a later switch-off some families have to confirm once more.
- **Pairing again:** if scores-only mode or manual upload was agreed, the child is told that it ended with the new pairing, and after manual upload capture stays off until the child agrees. The parent phone sends its current setting to a newly paired child at once.
- **Replacing or pairing the child phone again:** the earlier child phone is released only after the new pairing has completed. If the new pairing fails or is cancelled, the pairing with an earlier child phone that was paired by QR code is kept, and the parent overview says so. Leaving the parent role, pairing again securely or a remote release also releases an earlier child phone that still waits for it. The parent's trusted-friends list is now sent to a newly paired child phone.
- **"Pair again securely"** now asks the parent for a new master password before the QR code is shown. The old password is deleted and is no longer replaced by one the parent has not seen; it is not accepted as the new one.
- **Parent phone in the background:** receiving starts again after a restart of the phone without opening the app, when Android allows the scheduled job to run. A child phone counts as missing only after this phone has connected and read the waiting reports. If this phone itself cannot connect, it says so instead. The scheduled check needs a connection, so the app now has the `ACCESS_NETWORK_STATE` permission (Android does not ask for it). Android can still delay background receiving, sometimes by hours while the phone is idle; the notice no longer promises about 15 minutes, and the parent settings now also link to the battery limits.
- **Scores:** the score list stays readable after the family key changes.
- **Phone date:** new records are sent normally once the phone's date is correct again.
- **Keywords and risk labels** are matched the same way in Chinese, English and mixed-language messages.
- **Sending:** a short database error no longer ends sending; it is tried again after about 30 seconds. Several parts of the app can open the record database at the same time. `RelayOutboxTest > concurrentFirstOpenCannotRaceDatabaseCreation`, listed in earlier notes as failing only on one Windows PC, showed this fault. It now passes there most of the time; on a busy PC it can still fail, when its twelve writers wait longer than Android's lock limit.

## 6.1-hotfix.2 — documented 30 November 2026 (Hong Kong)

- The Google Play edition has its own package name, `app.family.convoy`. The edition on GitHub keeps `app.family.igguard`, so the two are separate apps: one cannot update the other, and both can be installed on one phone. The GitHub app is unchanged.

## 6.1-hotfix.1 — documented 30 November 2026 (Hong Kong)

- Build: the unsigned Google Play bundle is now built on version tags; in 6.1 that job was skipped. The app itself is unchanged.

## 6.1 — documented 30 November 2026 (Hong Kong)

Teen transparency, risk labels, an English interface and a Google Play edition. Full notes: [6.1 release notes](docs/releases/6.1.md).

- Teen: "What my parent sees", a sent log, a notice when the parent is told, a help page, and sharing an export file into the app.
- Risk labels without message text, sent only after the child agrees to them.
- English interface that follows the phone language, with a switch in Settings.
- Google Play edition with manual upload only; both editions target Android 16.
- Relay: a pairing record is delivered ahead of queued parent commands.
- Terms revision 2026-11-30-v11.

## 6.0.5 — documented 29 November 2026 (Hong Kong)

Fixes from an audit of 6.0.4. Full notes: [6.0.5 release notes](docs/releases/6.0.5.md).

- Relay connection: a connection that fails right after "ready" keeps lengthening its wait, so a phone with a wrong clock no longer reconnects every few seconds.
- Child: notifications from other apps are ignored before any work; a repeated keyword message alerts again after 6 hours; every message in a notification is judged; two risky messages in one notification are two alerts in scores-only mode; closing the leave sheet cancels the role change.
- Parent: opening a safety-advice sheet updates only unseen rows.
- Build: the dependency checksum list has its original line endings back.

## 6.0.4-hotfix.1 — documented 28 November 2026 (Hong Kong)

- Relay: a record whose send failed (for example when the connection closed under it) is now sent again as soon as its retry time comes, instead of waiting for a new record, a heartbeat or a reconnect to ask for delivery.

## 6.0.4 — documented 28 November 2026 (Hong Kong)

Fixes from an external bug review and a follow-up audit. Full notes: [6.0.4 release notes](docs/releases/6.0.4.md).

- Child: a wrong-password lockout counts down only while the phone runs and resumes after a reboot from the time it had left; a lockout that already ended no longer comes back after a reboot, and moving the clock forward still cannot shorten one.
- Child: a queued message text record is now recognised inside the signed wrapper of a QR-paired child, so agreeing to scores-only mode discards it; changing capture options discards only queued text, not tamper alerts, heartbeats or score reports.
- Child: values the parent's strict checks refuse are no longer sent: a very confident score is capped at 100, the delivery-health numbers use plain digits on every phone language, and a phone clock that steps back no longer makes new captured messages from an open chat get rejected.
- Alerts-only screen scan: a keyword bubble on screen alerts once, not every 45 seconds, and no longer hides the newest message from the stranger check.
- Child pairing sheet: Scan again, two bad QR codes in a row and a camera grant from Settings no longer leave a dead or frozen sheet.
- Child pairing sheet: the camera preview is drawn upright and no longer squashed, in portrait and in landscape.
- Compromise recovery: the old relay room is deleted only after the relay confirmed the release, so an unconfirmed release can still reach the child phone.
- Child pairing: a child clock too far behind for the pairing check now refuses the QR code up front and asks to check the date and time, instead of failing later with "bad message".
- Child capture: messages Instagram shows again are skipped before signing, and the signing key is loaded once per batch instead of once per message.
- Parent statistics: only counted alerts are remembered for replay checks, so heartbeats and routine records no longer grow the stored statistics.
- Code: removed the archive contact list and capture window helpers that only tests used.
- QR pairing: a relay refusal caused by a wrong phone clock now retries with the relay's time instead of ending the pairing.
- Relay connection: the reconnect back-off starts again once the relay is ready, so after a few ordinary drops the phone no longer waits about 5 minutes to reconnect.
- Child alerts: an alert that could not be queued no longer blocks the same alert as a duplicate for the next seconds.
- Scores-only mode: two different messages from one sender in quick succession are two alerts again, not one suppressed as a duplicate.
- Child pairing: a Keystore failure while cancelling a pairing no longer crashes the app; the left-over key is removed at the next app start.
- Child heartbeat: after the phone clock is set back, a heartbeat scheduled hours ahead is sent now instead of leaving the parent with a false "offline" warning.
- Trusted friends list: a full-width comma (，) now separates names like an ordinary comma.
- Relay setup guide: no longer tells the owner to add a WAF rate-limit rule, which workers.dev cannot do; it points to the options in the secrets-hardening guide and states the Worker check accurately.
- Relay live check after deploy: also verifies the child-proof feature, a v2 child connection with a registered child key, and deletes its test room afterwards.
- Local Android test runner: refuses to run when its build folder is or contains the checkout, instead of deleting sources from it.

## 6.0.3 — documented 26 November 2026 (Hong Kong)

### External review fixes

Changes from an external legal and security review of 6.0.3, not yet released or tested on a phone:

- The app is renamed Convoy (Meta's brand rules forbid "IG" in a third-party name). The package id is unchanged, so it upgrades over 6.0.
- Capture stops while the monitoring notice cannot show; the parent is told. Sender names chosen by others no longer decide "self", trusted or flagged.
- Removed: forced Back out of chats and mute screens, hiding Instagram notifications, and flagging a contact on one keyword match. Keywords are never matched against names.
- A released child phone always forgets the old family. "Add a child" warns and releases the old child.
- A parent command dated ahead of the child's clock waits instead of being lost; the relay names a stale time; the Worker checks proofs before routing; a parent refuses its own reflected command.
- Pre-6.0 pairings stop receiving records from 1 April 2027.
- The first-launch page starts with a short child-facing summary; manual upload is labelled recommended; the training-data notice names the 30 real grooming transcripts (collected with consent) and PAN-12; parents are told when the section 52 exemption ends. Terms revision 2026-11-26-v10.

Version 6.0.3 fixes eleven problems found in a second audit; all were present in 6.0 or earlier. Full notes, with what is not fixed and what was not tested: [6.0.3 release notes](docs/releases/6.0.3.md). Version code: 100 plus the GitHub Actions run number of the release run; the installed app shows it. Terms revision `2026-11-26-v10`, unchanged, so no notice appears. A phone cannot go back to 6.0.2 afterwards without clearing the app's data (database format 10).

- Parent: the records-not-delivered warning no longer comes early; a refused multi-part record no longer keeps its parts; the child's own account name is taken only from a newer record; "Add a child" shows an error where it crashed when the signing key cannot be loaded.
- Both phones: the list of relay delivery numbers, which never caught a repeat, is removed; retiring a pairing room no longer holds up sending and receiving; the password check no longer freezes the unlock page and the role-change sheet.
- Child: a second import while scoring is running is scored soon after; large imports use a database index.
- Code and build: unused scoring code removed; any hotfix release tag deploys the relay.
- Tested: 993 unit tests on the Windows development PC; 1 failed there, the known `RelayOutboxTest > concurrentFirstOpenCannotRaceDatabaseCreation`, which fails only on that PC. On GitHub, run 172 passed every test on the code before the last small change; run 170 before it failed with one test that was not named and did not fail again.

## 6.0.2 — documented 26 November 2026 (Hong Kong)

Version 6.0.2 fixes twelve problems found in an audit of 6.0 and one delivery timing flaw. Full notes, with what is not fixed and what was not tested: [6.0.2 release notes](docs/releases/6.0.2.md). Version code: 100 plus the GitHub Actions run number of the release run; the installed app shows it. Terms revision `2026-11-26-v9` (one sentence corrected in each language; existing users see the one-time notice, no new consent). No version 6.0.1 was released; its one fix is part of 6.0.2.

- Import: the teen is told from the export's folder names; a chat the teen never answered is scored; a silent group no longer stops an import; messages older than 14 days are dropped while reading; conversations are identified by Instagram's own thread number; a repeated import keeps one conversation and the higher score.
- Keys and delivery: a key rotation and a release or remote reset stay valid for up to 10 days; a release is never reported as "not sent" once it reached the connection; a child clock set ahead and back no longer blocks later records; a record queued while an older send was ending is sent when that send ends; a child phone whose clock runs a few minutes fast is counted as running again.
- Relay: a daily limit on new record ids per phone, and an index on the lifetime table.
- Scoring: a chat whose scoring fails once is tried again at the next run.
- Build: the app's tests run in their own job without secrets, before the relay deploy and the signing job.
- Tested: 983 unit tests on the Windows development PC; 1 failed there, the known `RelayOutboxTest > concurrentFirstOpenCannotRaceDatabaseCreation`, which fails only on that PC. Lint reported 0 errors. On GitHub, runs 168, 169 and 171 of this branch passed every test, the last on the final code. Run 167 before them failed with one test, which was not named in its log and did not fail again: one unexplained failure in four runs.

## 6.0 — documented 24 November 2026 (Hong Kong)

Version 6.0 replaces chat invitations with QR pairing and gives the child phone its own signing key. Full notes, including what was tested on real phones and what was not: [6.0 release notes](docs/releases/6.0.md). Version code: 100 plus the GitHub Actions run number of the release run (at least 151); the installed app shows it. Terms revision `2026-11-24-v8`: new section 2D (both languages), and the Terms, privacy policy, deletion guide and data-flow note describe the changes below. The Terms have not been reviewed by a lawyer and are not legal advice. Nothing here is approved by Meta, and this change does not make the app free of vulnerabilities.

- Pairing is by a one-time QR code shown on the parent phone and scanned in person by the child phone: new each time, valid 3 minutes, single use. It holds a one-time secret and the parent phone's public key and no long-term secret. The two phones then agree a new family secret between themselves; it is never shown, typed or sent through a chat app. The child phone shows 6 digits, the parent types them (3 tries) and accepts, confirming with the parent phone's own screen lock or biometric, and the child confirms on its own phone. Four pictures are shown on both phones as a visual aid. If two phones answer the same QR code, pairing stops.
- Chat invitations (the pairing text or link) are no longer offered for new pairings, and a child phone refuses them.
- The child phone creates its own non-exportable signing key in the Android Keystore and signs every record it sends to the parent. Once the parent has verified a child phone this way, a record without a valid signature from that key is refused, nothing from it is stored, and the parent gets a content-free notice (at most one per hour). A correctly signed record that is too old, dated too far ahead or of an unexpected kind is dropped quietly.
- The relay stores, for a family paired this way, the child phone's public key (no content, no private key) and admits a child connection only with proof of that key; an attempt without it cannot disconnect the real child phone. Families not paired this way are handled exactly as before. The relay must be deployed (from `main`) before phones can pair by QR code.
- The child phone asks for camera permission only on the scan screen, only to read the QR code. Frames are processed in memory; no image is stored or sent.
- Pairings made before this change keep working and show a permanent "not verified" notice on the parent phone until the two phones are paired again with the QR code.
- One third-party library is added: ZXing core 3.5.3 (Apache-2.0), stored in the repository with a pinned SHA-256 checksum.
- Still not protected: a rooted or compromised child phone (it can still use its key); a parent who pairs a device that is not really the child's phone; a child who scans a stranger's QR code; a child uninstalling the app (the parent sees missing heartbeats, as before); relay metadata; with a child clock set ahead and a hostile relay holding a signed heartbeat back, that heartbeat can count as fresh later by at most 24 hours; the app cannot prove the key sits in tamper-resistant hardware (no attestation); the relay has no per-address rate limit for unknown rooms; the release build runs tests and signing in one job. See [security-review.md](docs/security-review.md).
- Known pairing limits: the relay keeps at most 8 records in flight per connection, so 8 or more records that are not part of the pairing waiting ahead of the parent's confirmation stall the child's pairing until its 10-minute timeout; on "pair again to verify", commands a parent with an older pairing still has queued for the old family are not moved to the new room; a parent cancel after the child confirmed is not signalled directly to the child phone: the retired room ends its wait.
- More known limits: on "pair again to verify" the old family room is not deleted at the relay (it stays until the relay's own deadlines); a child phone that is paired again drops the records it had not yet delivered; someone who already holds the family secret can make a genuine multi-part record be refused and lost by sending forged parts under its id first.
- The parent shows a content-free "records not delivered" notice (at most once an hour) when a QR-paired child's signed heartbeat reports records waiting an hour or more for the parent's receipt, or one that expired undelivered. It can take up to about 2.5 hours after delivery stops (about 3 hours plus one heartbeat interval if the parent's own connection keeps dropping). Control records such as capture acknowledgements are not covered, and a child clock set back pauses the check.
- Scores reports from a QR-paired child wait for a signed receipt from the parent; the child marks their scores as sent only when it arrives, so scores in a lost report go out again. A 5.2 pairing is unchanged.
- Device-testing fixes: the parent master password asked when an already paired child joins a QR pairing is checked off the main thread (the Join press no longer freezes), password checks run one at a time and attempts are counted under one lock; a phone's first pairing now lands the child on the permissions page instead of the setup page, and the notification-access explanation is not opened automatically.
- Tested: 936 unit tests, 1 known failure on the Windows development PC only (`RelayOutboxTest > concurrentFirstOpenCannotRaceDatabaseCreation`, all 936 passed on GitHub on the second attempt of run 148; the first attempt failed on downloads and one timeout); scores-only mode end to end on the two real phones; lint 0 errors; QR pairing, cancel and pair again, remote reset and the upgrade from 5.2 on a Xiaomi tablet (parent, Android 15) and an LG G7 (child, Android 8); further child-phone checks with the parent simulated on a PC. Not tested on real phones: the records-not-delivered notice on a real parent phone; the join-password fix (pairing again on an already paired child) with a real camera; a dropped scores report; scores-only mode with automatic capture. An old-format record refused after pairing again is unit-tested only.

## 5.2 — 23 November 2026 (Hong Kong)

Version 5.2 is the final review build. The main changes are listed below; the [5.2 release notes](docs/releases/5.2.md) also list its security and bug fixes, what was tested and what was not. Bundled Terms revision `2026-11-23-v7`. The Terms have not been reviewed by a lawyer and are not legal advice. Nothing here is approved by Meta, and the scores still do not reliably detect grooming.

- Upload card on the child's phone: a link to a short bilingual guide (a sheet) to Instagram's own "Export your information" tool and a button that opens its fixed address. The child still does the export inside Instagram's own screens.
- The file picker for the import opens at Downloads and lists zip, JSON and HTML files. The import still checks the file's content.
- After a successful import, analysis starts at the next charge without waiting for the phone to be idle. It still runs only while charging.
- A content-free reminder on the child's phone only, at most once a day, when the last successful import is more than 7 days old (upload agreed, analysis on). Only the time of the last successful import is kept, and it is deleted with the stored chat text.
- Optional links to Instagram's own repeating export to the child's own Google Drive or Dropbox, behind a confirmation that says it is Meta's feature, that a copy of the messages then sits in the child's cloud drive under that provider's terms, and that IG Guard never sees the Instagram password. Not tested on a Hong Kong teen account.
- The parent's score list shows the date of the latest analysis with a new score and, under manual upload, a calm hint when it is more than 9 days old. Derived from score times the parent already has; the child sends nothing new.
- The parent can ask for a fresh Instagram export from the scores page (manual upload, the child agreed and has not paused), at most once per 24 hours. It is a new signed, content-free control command, `import_request`, on the existing control path: no relay change and no new field in any child report. The child's phone shows it only while an import is allowed, at most once per 20 hours, as one notification (it replaces the weekly reminder's) and a card the child can dismiss; only the time of the last request shown, and whether its card was closed, is kept. The parent is not told whether it was delivered or read. A 5.1 child phone rejects the unknown command silently.
- Terms revision `2026-11-23-v7`: section 2B (both languages) describes the above; the privacy policy, the deletion guide and the data-flow note say the same. No existing clause changed meaning. Existing users see the one-time 條款已更新 notice; nobody is asked to accept again.
- Light mode is now "Morning sky", replacing the 5.1 "Harbour" light values: blue #1565C0 on a blue-grey canvas #E2EAF3, white cards with a #C3D1E1 border and a faint lift, solid navy #12345A cards where the app asks for a decision or leads a page, and a solid blue selected tab with white icon and label. Dark mode "Clear Sky" is unchanged. All mapped text and background pairs are at least 4.5:1, including on the navy cards and the blue tab.

## 5.1 — 21 November 2026 (Hong Kong)

Version 5.1 is 5.0 with a new look. Nothing else changed. Full notes: [5.1 release notes](docs/releases/5.1.md).

- New colours: light mode "Harbour" (navy #1F4E79 on #F6F8FB) and dark mode "Clear Sky" (sky blue #6FB6FF on #0B1724). Risk bands keep their own colours, separate from the brand colour, and the word or number beside them stays. All mapped text and background pairs are at least 4.5:1.
- Switching theme (header sun or moon button, or Settings) now uncovers the new theme as a circle growing from the tapped button over about 650 ms. It is instant when system animations are off.
- The bottom navigation highlight slides to the selected tab (about 280 ms). A page that opens (tab change, opening or leaving a conversation, alert sub-tabs, chart mode) fades in with a small upward slide (about 220 ms). All motion is instant when the system "remove animations" setting is on.
- The scores-mode switch row has the same press ripple as other controls. Card corners are 14 dp and button corners 10 dp.
- No feature, screen, setting, wording of the Terms, consent step or behaviour was removed or changed. Terms revision stays `2026-11-20-v6`; nobody is shown a new Terms notice. Same Beacon model, same relay. Upgrading from 5.0 keeps data (same signing key).
- Tested: 698 unit tests run, 1 known Windows-only failure (`RelayOutboxTest > concurrentFirstOpenCannotRaceDatabaseCreation`); lint 0 errors; on two real devices (LG G7+ Android 8 as child, Xiaomi tablet Android 15 as parent) a debug build without the model loaded every parent and child tab in both themes, and theme switching from both places worked, including rapid taps, with no crash.
- Not tested: the 5.1 release APK itself on a phone; scoring and scores screens with data on a phone in 5.1; automatic-capture screens with permissions granted; two taps about 50 ms apart on the tablet register as one.
- Install limit, also true for 5.0: on phones where Google Play Protect's enhanced fraud protection is active, installing the downloaded APK by opening it from a browser, messaging app or file manager is blocked with no "install anyway" option, because the app declares an accessibility service and a notification listener. Installing over USB with `adb` from a computer is not blocked. There is no Google Play listing.

## 5.0 — 20 November 2026 (Hong Kong)

Version 5.0 is the first release with the optional scores-only mode (AI risk analysis), the two collection methods with the automatic-capture warning, the capture hold, the 15-minute background check-in, relay room deletion and 90-day room expiry, and the speed fixes found on a real phone; those changes are described in the entries below and in the [5.0 release notes](docs/releases/5.0.md). Bundled Terms revision `2026-11-20-v6`. The Terms have not been reviewed by a lawyer and are not legal advice.

- By the owner's decision of 20 November 2026, the APK published on GitHub Releases for 5.0 carries the Beacon model inside it, and the model file is also published on GitHub Releases as an asset of a separate release (`model-beacon`), so it is publicly downloadable. The git repository still does not contain the model file, and ordinary `main` builds have no model; on them AI risk analysis cannot be used until a model is present. The release workflow step that fetches, checks and packages the model is planned; this entry does not show that it has run.
- On first start on a child phone the app copies the model into its private storage after checking size, SHA-256 and free space (about 1.1 GB on top of the installed app). Manual import with the file picker is now described as a recovery path only.
- Terms revision `2026-11-20-v6` (header release line now 5.0): section 2C (both languages) and section 6, the privacy policy and the deletion guide say this, and add that because the model is public, the possibility that it reproduces fragments of its training text (including other people's messages) matters more (a limited developer test found no reproduction of the real training conversations, with one setting and one prompt length and without PAN-12, so it cannot prove the model never does), and a downloaded copy cannot be recalled. Existing users see the one-time 條款已更新 notice; nobody is asked to accept again.
- Phone test on two real phones: the first-start self-install worked, both collection methods worked end to end, and on a 2018 phone reporting 5.8 GB scoring completed with about 1.7 GB peak app memory (one phone, a few short chats; not a guarantee). Not observed: the 15-minute check-in and the charging-and-idle scoring job running on their own (both were started by hand); the owner's real Instagram export was not imported; only two devices. This supersedes the "nothing has run on a physical phone" and "not verified" lines of the 19 November entry for the items above.
- Add `THIRD-PARTY-NOTICES.md` for llama.cpp (MIT) and the Qwen3 1.7B base model (Apache-2.0). Whether the APK and the separately published model file carry enough of these notices is listed as open.
- Note that an APK over 1 GB installs directly (correction, 21 November 2026: not on phones where Google Play Protect's enhanced fraud protection blocks it; see the 5.1 entry) but cannot be uploaded to Google Play as a plain APK (Play's limit for APKs is 100 MB); Play would need an app bundle with an asset pack, which is not built.
- Upgrading keeps data only if the new APK is signed with the same key as the installed app.

## Terms 2026-11-20-v5: AI risk analysis, collection method and model (20 November 2026, Hong Kong)

No app version is changed by this entry. The text has not been reviewed by a lawyer and is not legal advice.

- The Terms (new sections 2A to 2C), privacy policy and deletion guide now describe the scores-only mode (AI risk analysis): the child's own agreement, analysis on the child's phone while charging, what the parent does and does not receive (no message text, even in an emergency), pause and withdraw, and which events delete the stored chat text while score reports stay on the parent's phone. They replace the earlier "no new model runs in the stable app" sentence. The 19 November drafts in `docs/drafts/2026-11-19-scores-only/` were the starting point and stay unmerged drafts.
- They describe the two collection methods, with the bilingual automatic-capture warning word for word, the manual-upload limits (the app reads nothing from Instagram; no real-time keyword or unapproved-contact alerts; the parent cannot know an uploaded file is complete or unedited), the capture hold, and the 15-minute background check-in.
- They describe the Beacon model, how it arrives, the memory limit (about 5 GB reported) and what it was trained on, including real conversations and PAN-12; the lawful basis for the real conversations stays marked as an open question. No claim of Meta approval, legal clearance or reliable detection is made.
- People who accepted an earlier revision see a one-time 條款已更新 notice with a link on their next visit; nothing is re-asked and their original receipt is kept. The child's separate scores-mode agreement is unchanged by this revision.
- Terms section 3 and the first-run summary no longer say the relay cannot delete a room or that its registration never expires: the recovery screen can send the child a signed release and ask the relay to delete the old room, reporting whether it confirmed, and a registration is deleted after 90 days without a connection or when the parent deletes the room.
- `docs/privacy-data-flow.md` stays a dated description of 4.9-beta.3 and now points to these documents for the new mode.

## Scores-only family mode (19 November 2026, Hong Kong) — source work on branch `app/local-risk-scoring`, not released

No app version is changed by this entry. Nothing below has run on a physical phone, and the model was tested mostly on invented chats and on a small number of real ones. On the real testing chats it flagged 6 of 10 grooming chats and 0 of 37 ordinary chat windows; those chats also helped choose the model, so this is not a fresh test, and it fails the handoff 90-chat set (27/36, 5/36). It is not shown to detect real grooming reliably.

- Add an optional scores-only family mode. The parent switches it on only after the child's phone has reported a valid model file; the child sees a plain-language page and must agree once. Until the child agrees, the earlier behaviour continues unchanged. The child can pause (stops storing and scoring at once) or withdraw (deletes the local store and unsent scores). Turning the mode on again needs agreement again.
- While the mode is on, the child's phone keeps the latest 60 messages per one-to-one thread for up to 14 days in an encrypted local store, scores each thread on its latest 30 messages while charging and idle (charging only after 48 hours without a run), and sends the parent only an account label, a 0 to 100 score or "needs review", and times. Message text is no longer sent to the parent in this mode. Chats read from the screen (kind unknown) are analysed too. A chat known to be a group, or one that shows a second other person in a notification, is set aside: what was kept is deleted and it is only counted. The screen records no author for incoming messages, so a group chat opened on the phone may be analysed, and the consent wording says so; the consent wording changed, so a child who agreed earlier is asked again; until they agree again nothing is stored or analysed, no message text is sent, alerts stay without text, and the screens say so.
- Keyword and unapproved-contact alerts keep working but carry only the category, the account label and the time, marked as sent without text. After a withdrawal the phone does not go back to forwarding text; only the parent switching the mode off does, and the child is told when that happens.
- Importing or removing the analysis model on the child's phone needs the parent's password.
- Add an optional locally built package: `tools/package_with_model.py` (Python standard library; steps in `docs/local-model-package.md`) takes the release APK and the model on Derek's own PC, checks the model against the size and SHA-256 pinned in `RiskModel.kt`, stores it uncompressed as `assets/risk/<file name>`, runs zipalign, signs with v2 and v3 and verifies. On a child phone whose model is missing, the app copies that asset into its private storage by itself (size and SHA-256 checked, free space checked first, no parent password, no change to consent or mode). Removing the model still needs the parent's password, and the included copy is then installed again only after the parent enters it. Manual import is unchanged for APKs without the asset. The packaged APK contains the model and must never be uploaded, committed or shared. `/dist/`, `*.apk` and `*.apk.sha256` are now git-ignored.
- Add the on-phone scoring engine (llama.cpp, CPU, arm64-v8a) and a hand-imported model file that is refused unless its size and SHA-256 match exactly. The pinned file is Beacon (`qwen3-1.7b-beacon-Q4_K_M.gguf`, 1,107,408,736 bytes, SHA-256 `5b873dbf…bb5c`), chosen by Derek on 20 November 2026; the earlier v3, v4 and v7 files are no longer accepted. Beacon was trained on invented chats, a small number of private real transcripts supplied by Derek, windows from the PAN-12 research corpus and Derek's own ordinary chats; only the invented chats are in the repository, so it cannot be rebuilt from the repository alone. The model file is never part of the repository. The native host check ran on the base model, not on Beacon. Phones reporting under about 5 GB of memory (in practice, phones sold with less than 6 GB), or where the library cannot load, report the mode as unavailable.
- Add parent and child screens: a score page with states for waiting, paused, withdrawn, out of date, model missing or wrong, and scoring; a child status block that is always visible, and a permanent notification line while analysis is on, paused or waiting.
- The Terms of Service, privacy policy and data-flow drafts for this mode are drafts awaiting review by Derek and a Hong Kong privacy lawyer; the live documents are unchanged. The wording makes no claim of Meta approval or legal clearance.
- Not verified: speed, memory, heat and battery on a real phone, how often idle-and-charging windows occur, importing a 1.1 GB file through the system picker, installing a 1.1 GB APK, the first-start copy of the included model, packaging with the real model, and screen-reader behaviour on real hardware.

## 4.9-beta.4 — 19 November 2026 (Hong Kong)

- Add native Android biometric/device-credential gating for parent UI and sensitive actions, relock on background, secure-window flags and generic private notifications. Parent background receipt, archiving and signed acknowledgments continue while the UI is locked. Explicit app copies are marked sensitive and get best-effort cleanup after 60 seconds if still current.
- Move production parent signing to non-exportable Android Keystore identities. Verified legacy import preserves the public key already trusted by the child and removes the encoded private-key preference only after the Keystore key is verified; if the move fails, the existing encrypted key keeps working and the move is retried; unavailable keys never silently replace established trust. Add separate fresh, locally verified compromise re-pairing; the current relay cannot delete a room, so only creating a new pairing is offered; routine old-channel rotation remains separate.
- Add persistent child capture/transfer withdrawal with hold/discard choices and separate outgoing/trusted-context choices. Explicit resume discards old pending content and restarts incoming alerts; expansion needs renewed child acknowledgment. Saving scope choices discards old pending content, and widening scope clears acknowledgment. Composer drafts remain excluded.
- Assign new archives a default 30-day expiry and pending outboxes/incomplete assemblies 72-hour deadlines. Add an explicit one-time 90-day preservation action in record details and preview/confirmation before legacy archives adopt retention. Ordinary saving does not extend retention; cleanup runs during app activity rather than promising instant deletion while stopped.
- **Relay.** Buffered packets still expire seven days after first queuing, and resubmission can no longer extend that. Room registrations now expire after 90 days without a connection from either phone, and an authenticated parent can delete a room. A deleted or expired room is retired for good and its key cannot be used again; only a content-free marker is kept. Rooms registered before this change keep working. In-app consent and help texts state the relay's 7-day packet lifetime and the phone's 72-hour outbox and 30-day archive deadlines separately.
- Update bundled bilingual Terms, privacy, deletion and storage guidance. Preserve the existing feature set subject to deliberate security gates. No new model runs in the stable app; synthetic-data model experiments remain separate. Packaging/revision synchronization and final implementation verification remain outstanding.
- **Fresh authentication.** Showing the parent master password, routine key rotation, remote child reset, compromise re-pairing and leaving the parent role each ask for a new biometric/device-credential check; an open session is not enough. Cancelling cancels only that action. Leaving the parent role is now an explicit, authenticated step that removes the master password and parent signing key from the phone (stored records stay).
- **Pairing links.** A parent phone, or an unconfigured phone that still holds parent secrets, refuses `igguard://pair` with a plain message and never deletes the master password or signing key because of a link. A child phone can be re-paired only by entering the current parent password (checked with the existing verifier and lockout) or after a signed remote reset; a temporary unlock alone is no longer enough. A tamper alert is queued to the old family before the switch, and delivery is awaited for up to 6 seconds; if the relay is unreachable that notice cannot be sent after the switch. A pairing link at a locked child phone raises at most one alert per hour.
- **Temporary unlock and time.** Unlock expiry, unlock-code life and the 10-minute wrong-password lockout are counted on `elapsedRealtime` with a boot marker; the wall-clock expiry stays as an additional upper bound. An unlock ends at reboot, a reboot restarts (never ends) a running lockout, and moving the clock back cannot extend an unlock or revive a code. Unlock codes are single-use. A child whose clock moves back by more than 5 minutes sends one tamper alert per hour. A rolled-back clock still makes the child reject signed commands; that protocol limit is unchanged.
- **Diagnostics.** Checkpoint logs no longer record sender names or Instagram handles; older entries are rewritten on read, and deleting all evidence clears the logs.
- **Overlay protection.** Consent accept, pairing and re-pair confirmation, two-way capture confirmations, remote reset, role switch, leaving the parent role and delete-all/recovery confirmations ignore touches delivered while another window covers them and say so; ordinary buttons keep working with screen dimmers and overlays.
- **Parent key migration cannot cut the parent off.** If importing the signing key into the Android Keystore fails, the parent keeps signing and authenticating with the verified existing key, shows a warning and retries at the next start; the old key is removed only after the Keystore key is proven to match the key the child trusts. The verified identity is cached per process.
- **Evidence retention follows the parent's receipt time.** The child's clock only affects the displayed time, so setting the child's date back cannot make alerts expire on arrival. Expired outbox lifetime rows are removed once their outbox rows are gone.
- **Leaving without stranding the child.** Leaving the parent role and compromise re-pairing show the master password, explain that the child stays bound until reset, and by default send a signed reset to the child (waiting up to 8 seconds for the relay to accept it; the child cannot confirm, because it becomes unconfigured on receipt). An unconfigured phone can remove leftover parent data in place after a fresh device authentication.
- **The parent hears about the child leaving.** A child that switches to unconfigured with the parent password, or stops collection, queues one content-free notice first and waits up to 6 seconds for the relay; nothing is sent afterwards.
- **More actions need a fresh authentication:** delete all evidence, delete other families' archives, retention changes and legacy adoption, sharing or copying the pairing invite, and generating an unlock code.
- **Room deletion.** Deleting a room sends the child phone a signed release first; a child that verifies it removes the old room's key and unsent records, and one that is offline is cleared when it is paired again. The parent's saved archive is kept. A deleted room is reported in plain words with a request to pair again, and is asked about at most once a day. A record the relay refuses as expired no longer holds up other alerts.
- **Terms.** Terms revision 2026-11-20-v4 states the relay's retention and room deletion (packets 7 days, registrations expire after 90 idle days, a deleted room is retired for good). People who accepted an earlier revision see a one-time 條款已更新 notice with a link; nothing is re-asked.
- The relay-room deletion option now says plainly that the current relay cannot delete a room and the pairing is kept; the other option is labelled 只建立新配對（不刪除中繼資料）.
- Pairing, relay messages and signed commands keep their wire formats; updated and not-yet-updated paired phones keep working together. Not addressed here: single-use or short-lived invitations, per-device child keys, end-to-end sequence numbers and changing how trusted senders are recognised.

See the [release notes and known limits](docs/releases/4.9-beta.4.md). Earlier entries describe their historical versions.

## 4.9-beta.3 — 16 November 2026 (Hong Kong)

- Require first-launch acceptance on each phone before pairing, capture or relay transfer. Display the exact bilingual Terms published in this repository, with three unticked acknowledgments of Terms, encrypted message transfer to the verified paired parent and the family-only purpose.
- Save a device-bound encrypted receipt with original revision, document SHA-256 and time. Do not repeat the initial prompt on ordinary launches or updates. Add read-only Terms/receipt review in Settings; expanded capture still needs its existing separate confirmation.
- Return to Android Home on decline or Back. Gate background services and direct capture/relay entry points, including previously configured phones, without deleting old records or sending pending queues before acceptance.
- Align privacy/deletion/data-flow documentation; distinguish the limited Cap.486 s52 exemption from the app's stricter family-only restrictions. Verify packaged Terms match the repository byte for byte.

See [beta notes](docs/releases/4.9-beta.3.md).

## 4.9-beta.2 — 16 November 2026 (Hong Kong)

- Encrypt preference strings, including parent credentials and family secrets, with Android Keystore-backed AES-GCM; preserve existing credentials during atomic migration.
- Encrypt archived content, labels, partial assemblies and capture-window state; use keyed indexes for sender/thread lookup and decrypt search candidates inside the app. Migrate existing SQLite records without changing pairing or archived message IDs.
- Reject unreadable encrypted data without a plaintext fallback or automatic reset; show a recovery screen. Password inputs are excluded from saved activity drafts.
- Prepare targeted cleanup of historically exposed APK signing material, Actions logs and affected historical build artifacts. Copies already downloaded cannot be recalled.

See [beta notes](docs/releases/4.9-beta.2.md) and [storage security](docs/local-storage-security.md).

## 4.9-beta.1 — 12 November 2026 (Hong Kong)

Local beta; publication and email sending are not part of this change.

- Remove unsent comment/story-reply capture and its debounce sender. Exclude composer contents and descendants from screen traversal and stop reading DM composer bodies for outgoing filtering.
- Retain incoming-alert mode and separately acknowledged two-way capture of exposed messages. Preserve older draft records as historical, with sending unconfirmed; no automatic deletion.
- Align README, privacy policy, terms, deletion instructions and data-flow documentation with capture scope, withdrawal and separate phone/relay retention. Stopping new capture requires disabling both Android capture permissions; there is no separate expanded-capture withdrawal switch. Existing pending or delivered copies are not erased.
- Clarify Instagram's applicable minimum age of at least 13, incomplete notification/view-dependent capture, and the absence of Meta approval, official API integration or implemented portability. Prepare a dated unsent correspondence draft.

See [beta notes and verification limits](docs/releases/4.9-beta.1.md). Earlier releases and reports remain historical records under [docs/releases](docs/releases/); they have not been rewritten as part of this update.
