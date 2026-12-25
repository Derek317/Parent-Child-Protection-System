# Convoy Privacy Policy (Google Play edition)

Updated: **30 November 2026 (Hong Kong)**. This notice describes the **Convoy 6.1** edition distributed on Google Play (package `app.family.convoy`), bundled Terms revision **2026-11-30-v11**. Safe Guard operates the project and can be reached at [ppefyp2026@gmail.com](mailto:ppefyp2026@gmail.com).

## What Convoy does

Convoy pairs a teen's Android phone with a dedicated parent or legal guardian's Android phone for authorized private family safeguarding. It is a monitoring app: the parent receives the information listed below from the teen's phone, and the teen's phone shows a permanent notice while it is paired. Surveillance of strangers, partners, staff, students or clients is prohibited.

Convoy does not read Instagram. It has no notification listener, no Accessibility service and no screen reading, and it does not read the teen's notifications or screen. The only Instagram data it sees is the export file that the teen downloads with Instagram's own "Export your information" tool and imports into Convoy on their own phone, and only after the teen agrees on that phone. Instagram passwords and Meta access tokens are not used. Convoy is independent of Meta and has no Meta approval.

Use is limited to Instagram accounts meeting Instagram's minimum age: at least 13, or higher where required. Convoy is for a parent or legal guardian with a teen aged 13 or over.

## Initial choice on each phone

Each phone shows the complete bilingual Terms of Service offline on its first screen, with three confirmations that start unticked. Nothing is analysed or sent until that phone accepts. Declining returns to Android Home and creates no acceptance receipt. A parent's acceptance does not give consent for the teen. The receipt (date, app version, Terms revision and a hash of the Terms text) is stored encrypted on that phone only.

## What stays on the teen's phone

- **The imported file.** It is read as a stream and is not copied into Convoy. Only message text, direction, time and the conversation label of one-to-one chats are kept; group chats are skipped. The file itself stays wherever the teen saved it; delete it there when it is no longer needed.
- **Stored chat text.** Kept only on the teen's phone, in an encrypted store: the latest 60 messages per conversation and nothing older than 14 days. It is read only by the risk model on the phone, and is never sent to the relay or the parent.
- **The risk model.** It arrives with the install and runs on the teen's phone, only while the phone is charging. No message text is sent anywhere for analysis.
- **The teen's agreement and the time of the last import.** Small encrypted records on the phone.

## What the parent receives

For each one-to-one chat, only:

- the other account's name;
- a risk score from 0 to 100, or "needs review";
- the time;
- risk labels, only after the teen has agreed on a page that lists them (asks for secrecy, asks for photos, asks to move to another app, asks to meet in person, mentions money or gifts, threatens to share). A label carries no message text, comes from fixed word patterns and can be wrong;
- app status (analysis on, paused or withdrawn), and a heartbeat from the teen's phone;
- the phone model (`Build.MODEL`), sent at pairing, in the heartbeat and in the test alert.

The parent never receives message text, even in an emergency. The parent also sees notices without content, for example that a record failed its signature check.

This also holds when only the parent's phone has this edition and the teen's phone has another edition of Convoy that is not distributed on Google Play. That edition has its own privacy policy and can read Instagram notifications. That phone is told to send its alerts about keywords and unapproved contacts without the message text, and the parent's phone removes any text that still arrives before it is stored or shown.

## What the teen can see and control

- **What my parent sees** shows the scores, account names and risk labels last sent.
- **Sent log** lists the type and time of each record sent to the parent, without content, for at most 200 entries and 30 days.
- The teen can **pause** (storing and analysis stop at once, stored messages are kept, the parent is told) or **withdraw** (the stored chat text on the teen's phone is deleted and the parent is told) at any time.
- When a chat's score reaches 50 for the first time and goes to the parent, the teen's phone says so, says it can be wrong, and links to a help page (999 and the Anti-Scam Helpline 18222). A later score of the same chat is only listed in the Sent log.
- The teen's phone checks in about every 15 minutes in the background to send a heartbeat when one is due and to ask the relay for parent commands. Android may delay this under battery saving.

## Pairing

The parent phone shows a one-time QR code, new each time, valid for 3 minutes and usable once. The teen's phone scans it, shows 6 digits, and the parent types them on the parent phone and confirms with its own screen lock or biometric. The camera is used only on the scan screen, on the teen's phone, to read the QR code. No image is stored or sent.

The teen's phone creates a signing key in its Android Keystore that cannot be exported, and signs every record it sends. The parent phone refuses and does not store a record without a valid signature, and tells the parent without content.

## The relay and who handles data

Records travel encrypted with a family key that only the two phones hold, through TLS, over a relay that Safe Guard runs on Cloudflare. Safe Guard and Cloudflare handle only encrypted data and connection metadata: encrypted packets, room identifiers, delivery metadata and network connection information. They cannot read the contents. Encryption does not protect an unlocked or compromised phone, or copies made outside the app. Convoy shows no ads and shares no data with advertisers or other third parties.

## Parent phone

The parent screens require the phone's biometric or screen lock and relock when the app leaves the foreground. Background receiving continues while they are locked. Received reports are stored in an app-private archive with field encryption; time, category and status data remain visible. The parent can delete a record, or **Delete all evidence for this family**.

## Retention and deletion

- **Teen's phone, waiting to be sent.** New records waiting to be sent are kept for at most 72 hours, then removed.
- **Teen's phone, stored chat text.** Latest 60 messages per conversation, nothing older than 14 days. Deleted when the teen withdraws, the parent switches the mode off, the model is removed, the role or family changes, or the room is deleted. Pausing does not delete it.
- **Relay, not yet collected.** Encrypted packets that have not been collected are kept for at most 7 days, and are removed sooner once collected. The relay also keeps content-free packet records (identifier hashes, type and deadline) for up to 90 days after each packet's deadline.
- **Relay, no connection.** If neither phone has connected for 90 days in a row, the room registration and any waiting packets are deleted. An authenticated parent can also delete the room in the app, which reports whether the relay confirmed it.
- **Parent's phone.** New archive records are kept 30 days by default, counted from when the parent's phone receives them, with shorter periods available. A single record can be kept once for 90 days. Scores that were already received stay after the teen withdraws, and expire with the archive. They hold no message text but do hold the other account's name, which is personal data.
- **Each phone.** Android Settings, Apps, Convoy, Storage, Clear data (or uninstall) removes that phone's queue, settings, pairing and acceptance receipt. Do this on both phones. Copies already delivered or made outside the app are not recalled.
- **Provider records.** Cloudflare logging, hosting regions and backups have not been independently verified, and relay deadlines do not establish their lifetimes. No fixed retention period for support emails has been verified.

## Limits

Scores can be wrong in both directions. A low score does not mean a chat is safe, and a high score does not mean anyone did something wrong. The model cannot reliably tell sexual conversation between adults from grooming. The file comes from the teen, so the parent cannot know that it is complete or unedited. A rooted or compromised phone, a parent who pairs a device that is not the teen's, or a teen who scans a stranger's QR code is not protected against. If you believe a child is in immediate danger, call 999 (Hong Kong).

## Family use and Hong Kong law

Section 52 of Hong Kong's Personal Data (Privacy) Ordinance (Cap. 486) concerns personal data held by an individual and concerned only with the management of his personal, family or household affairs, or so held only for recreational purposes. It exempts qualifying data from the Data Protection Principles, Parts 4 and 5, and sections 36 and 38(b), rather than every provision of the Ordinance. Whether a particular use qualifies depends on its facts. It does not automatically exempt Safe Guard's or Cloudflare's processing. Neither this notice, acceptance of the Terms nor an Android permission is legal certification or blanket permission to process others' information. The other person in a chat is not asked, and their account name reaches the parent.

## Contact and privacy requests

If your information appears in Convoy, email [ppefyp2026@gmail.com](mailto:ppefyp2026@gmail.com) to ask about access, correction, or deletion. Describe what you are asking for and whether it concerns a phone, the relay, or prior support correspondence. Safe Guard may need to verify your identity or authority before disclosing information or acting on a request. Share only what is necessary. Keep passwords, pairing QR codes, encryption keys and private message text out of your initial email.
