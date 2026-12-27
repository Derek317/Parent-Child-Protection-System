package app.family.igguard

import android.app.Notification
import android.app.NotificationManager
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.util.UUID

/** The scores screens and notices say what is so: whether anything was analysed, and what a new pairing, app version or key ended. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ScoresTruthTest : UploadTestBase() {
    private val hour = 3_600_000L; private val day = 24 * hour
    private val manager get() = ctx.getSystemService(NotificationManager::class.java)
    @After fun roles() { ScoresEngineBridge.reset() }

    private fun reports() = outbox().filter { it.optBoolean("relay_control") }.map { it.getJSONObject("envelope") }.filter { it.optString("type") == "scores_mode_report" }
    private fun policies() = outbox().filter { it.optBoolean("relay_control") }.map { it.getJSONObject("envelope") }.map { e -> e.optString("payload").let { if (it.isEmpty()) e else JSONObject(it) } }.filter { it.optString("type") == "scores_mode_policy" }
    private fun export(friend: String = "Bea Friend", words: String = "invented") = JSONObject().put("participants", JSONArray(listOf(friend, "Sam Teen").map { JSONObject().put("name", it) }))
        .put("messages", JSONArray((1..4).map { JSONObject().put("sender_name", if (it % 2 == 0) friend else "Sam Teen").put("timestamp_ms", System.currentTimeMillis() - it * hour).put("content", "$words $it") })).toString().toByteArray()
    private fun <T> screen(section: String, body: (MainActivity) -> T): T {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        try { UiSupport.nav(c.get(), section); idle(); if (section == "scores") UiSupport.views(c.get(), "scores_loading"); return body(c.get()) } finally { c.pause().stop().destroy() }
    }
    private fun tags(a: MainActivity) = UiSupport.all(UiSupport.current(a)).mapNotNull { it.tag as? String }
    private fun texts(a: MainActivity) = UiSupport.everything(UiSupport.current(a)).joinToString("\n")
    private fun notices() = shadowOf(manager).allNotifications.map { it.extras.getCharSequence(Notification.EXTRA_TITLE).toString() }
    private fun oldAgreement(version: String) {
        val old = JSONObject().put("version", version).put("policy_id", RiskLocal.policyId(ctx)).put("method", RiskLocal.agreedMethod(ctx)).put("accepted_at", 1L).put("withdrawn_at", 0L)
        receipts.edit().putString("receipt", LocalVault.seal(ctx, "scores_consent_receipt", old.toString())).commit()
    }

    // ---------- a new app version ----------
    @Test fun anUpdateThatNeedsANewAgreementTellsBothPhonesOnce() {
        activate(ScoresMethod.UPLOAD); shadowOf(manager).setNotificationsEnabled(true); manager.cancelAll()
        oldAgreement("2026-11-30-scores-v4")
        repeat(3) { RiskLocal.enforceWording(ctx) }
        assertEquals("reconsent", RiskLocal.consentState(ctx))
        val n = shadowOf(manager).allNotifications.single { it.extras.getCharSequence(Notification.EXTRA_TITLE).toString() == ScoresChildCopy.RECONSENT_NOTICE_TITLE }
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel(n.channelId).importance)
        assertTrue(RiskLocal.accept(ctx)); assertFalse("gone once the child decided", ScoresChildCopy.RECONSENT_NOTICE_TITLE in notices())
        // The parent phone: one notice per policy.
        GuardEngine.setRole(ctx, "parent"); RiskLocal.saveParentPolicy(ctx, "p1", true, 1L, ScoresMethod.UPLOAD)
        fun state(consent: String, id: String = "p1") = ChildScoresState(id, "valid", consent, false, null, 1L, 0, 0, consent == "accepted")
        assertFalse(RiskLocal.reconsentNoticeDue(ctx, state("accepted"))); assertFalse("another policy", RiskLocal.reconsentNoticeDue(ctx, state("reconsent", "p0")))
        assertTrue(RiskLocal.reconsentNoticeDue(ctx, state("reconsent"))); assertFalse(RiskLocal.reconsentNoticeDue(ctx, state("reconsent")))
    }
    @Test fun aDeletionThatFailedIsNotCalledDoneAndIsTriedAgain() {
        fun failDeletes(on: Boolean) = FamilyEvidence(ctx).use { it.writableDatabase.execSQL(if (on) "CREATE TRIGGER keep_rows BEFORE DELETE ON risk_store BEGIN SELECT RAISE(ABORT,'forced'); END" else "DROP TRIGGER keep_rows") }
        fun check(page: String, end: () -> Unit) {
            resetChild(); activate(ScoresMethod.UPLOAD); assertEquals(ImportResult.OK, InstagramImport.run(ctx, ByteArrayInputStream(export())).result)
            failDeletes(true); end(); assertTrue(count("risk_store") > 0)
            screen(page) { assertTrue(page, texts(it).contains("仍未刪除（App 會自動再試）")); assertFalse(page, texts(it).contains("的訊息已刪除")) }
            failDeletes(false); RiskLocal.enforceWording(ctx); assertEquals(page, 0, count("risk_store")); assertFalse(RiskLocal.wipePending(ctx))
            screen(page) { assertTrue(page, texts(it).contains("的訊息已刪除")); assertFalse(page, texts(it).contains("仍未刪除")) }
        }
        check("overview") { assertTrue(RiskLocal.withdraw(ctx)) }
        check("scores_change") { switchOff() }
        assertTrue("without a hold too", ScoresChildCopy.changeOffBody(notDeleted = true).contains("仍未刪除"))
    }
    @Test fun textThatCouldNotBeDeletedBlocksTheNewAgreementUntilItIsGone() {
        fun failDeletes(on: Boolean) = FamilyEvidence(ctx).use { it.writableDatabase.execSQL(if (on) "CREATE TRIGGER keep_rows BEFORE DELETE ON risk_store BEGIN SELECT RAISE(ABORT,'forced'); END" else "DROP TRIGGER keep_rows") }
        fun imported() { resetChild(); activate(ScoresMethod.UPLOAD); assertEquals(ImportResult.OK, InstagramImport.run(ctx, ByteArrayInputStream(export())).result); assertTrue(count("risk_store") > 0) }
        imported(); shadowOf(manager).setNotificationsEnabled(true); manager.cancelAll(); failDeletes(true)
        oldAgreement("2026-11-30-scores-v4"); RiskLocal.enforceWording(ctx)
        assertTrue(count("risk_store") > 0); assertFalse("the notice says that the messages were deleted", ScoresChildCopy.RECONSENT_NOTICE_TITLE in notices())
        assertFalse(RiskLocal.accept(ctx)); assertEquals("reconsent", RiskLocal.consentState(ctx))
        failDeletes(false); RiskLocal.enforceWording(ctx)
        assertEquals(0, count("risk_store")); assertTrue(ScoresChildCopy.RECONSENT_NOTICE_TITLE in notices()); assertTrue(RiskLocal.accept(ctx))
        // The same after a withdrawal and a new request, whose text could not be deleted either.
        imported(); failDeletes(true); assertTrue(RiskLocal.withdraw(ctx)); RiskLocal.receivePolicy(ctx, UUID.randomUUID().toString(), true, ScoresMethod.UPLOAD)
        assertTrue(count("risk_store") > 0); assertFalse(RiskLocal.accept(ctx))
        failDeletes(false); assertTrue(RiskLocal.accept(ctx)); assertEquals(0, count("risk_store"))
    }
    @Test fun afterAnUpdateTheParentPhoneSaysOnceWhatItCanRead() {
        GuardEngine.setRole(ctx, "parent"); RiskLocal.saveParentPolicy(ctx, "p1", true, 1L, ScoresMethod.UPLOAD)
        val agreed = ChildScoresState("p1", "valid", "accepted", false, null, 1L, 0, 0, true)
        assertFalse("sent by this version", RiskLocal.parentFlagsUnsent(ctx, agreed))
        prefs.edit().remove("scores_parent_flags_sent").commit()   // the policy was last sent by an earlier version
        assertTrue(RiskLocal.parentFlagsUnsent(ctx, agreed)); assertFalse("only to a child that agreed", RiskLocal.parentFlagsUnsent(ctx, ChildScoresState("p1", "valid", "reconsent", false, null, 1L, 0, 0, false)))
        GuardEngine.setPin(ctx, "ParentPrivate928!")
        assertTrue(GuardEngine.resendScoresModePolicy(ctx)); assertFalse(RiskLocal.parentFlagsUnsent(ctx, agreed))
        val sent = policies().single(); assertEquals("p1", sent.getString("policy_id")); assertTrue(sent.getBoolean("accepts_tags") && sent.getBoolean("accepts_partly_read") && sent.getBoolean("accepts_order"))
    }

    @Test fun anUpdatedParentPhoneGetsTheLabelsOfScoresThatWereAlreadySent() {
        activate(ScoresMethod.UPLOAD); assertEquals(ImportResult.OK, InstagramImport.run(ctx, ByteArrayInputStream(export(words = "just the 2 of us, send me a pic"))).result); RiskBatch.run(ctx, { FakeScorer() }, { false })
        fun rows() = reports().flatMap { r -> r.getJSONArray("conversations").let { a -> (0 until a.length()).map { a.getJSONObject(it) } } }
        assertTrue(rows().isNotEmpty() && rows().none { it.has("tags") })
        val id = RiskLocal.policyId(ctx); RiskLocal.receivePolicy(ctx, id, true, ScoresMethod.UPLOAD, acceptsTags = true)
        assertEquals("image_request", rows().last().getJSONArray("tags").getString(0))
        val sent = reports().size; RiskLocal.receivePolicy(ctx, id, true, ScoresMethod.UPLOAD, acceptsTags = true); assertEquals("once", sent, reports().size)
        assertEquals("the agreement stands", "accepted", RiskLocal.consentState(ctx))
    }

    // ---------- the queue ----------
    @Test fun discardingTheQueueAndRestartingLeaveNoOldScoreReportToSend() {
        fun scoreRows() = reports().sumOf { it.getJSONArray("conversations").length() }
        fun queueAScore() { resetChild(); activate(ScoresMethod.UPLOAD); assertEquals(ImportResult.OK, InstagramImport.run(ctx, ByteArrayInputStream(export())).result); RiskBatch.run(ctx, { FakeScorer() }, { false }); assertTrue(scoreRows() > 0) }
        queueAScore(); GuardEngine.withdrawCollection(ctx)
        for (table in listOf("risk_store", "risk_results", "risk_threads", "outbox")) assertEquals(table, 0, count(table))
        // Held at the stop, dropped at the restart: the button says that old queued records are cleared.
        queueAScore(); GuardEngine.withdrawCollection(ctx, discardPending = false); assertTrue(scoreRows() > 0)
        GuardEngine.resumeCollection(ctx); assertEquals(0, scoreRows())
        assertEquals("the parent still learns the current state", "accepted", reports().last().getJSONObject("state").getString("consent"))
    }

    // ---------- a new pairing ----------
    @Test fun aChildThatIsPairedAgainSendsItsStateAtOnce() {
        prefs.edit().clear().commit()
        /** A paired child signs what it queues, and a long record is queued in parts. */
        fun states(): Int = outbox().groupBy { it.optString("event_id") + it.optString("fragment_id") + it.optString("type") }.values.count { parts ->
            val whole = if (parts[0].optString("type") != "alert_fragment") parts.joinToString() else String(parts.sortedBy { it.getInt("part") }
                .flatMap { android.util.Base64.decode(it.getString("data"), android.util.Base64.NO_WRAP).toList() }.toByteArray(), Charsets.UTF_8)
            whole.contains("scores_mode_report") }
        val first = FamilySecurity.newSigningIdentity(); QrPairing.pairChild(ctx, first); installModel(); assertEquals(1, states())
        val release = JSONObject().put("type", "remote_reset_child").put("scope", scope).put("command_id", UUID.randomUUID().toString()).put("ts_ms", System.currentTimeMillis())
        GuardEngine.processIncomingRelayLine(ctx, JSONObject().put("event", "message").put("id", UUID.randomUUID().toString())
            .put("message", GuardEngine.encryptPayload(token, FamilySecurity.signCommand(release, first.privateKey).toString())).toString(), "child", null)
        assertEquals("unconfigured", GuardEngine.getRole(ctx))
        // Minutes later, not a day: the new parent phone cannot switch the analysis on before it knows this state.
        QrPairing.pairChild(ctx, FamilySecurity.newSigningIdentity()); assertEquals(1, states())
    }
    @Test fun aStateFromBeforeAPairingSaysNothingAboutTheNewOne() {
        GuardEngine.setRole(ctx, "parent"); val now = System.currentTimeMillis()
        RiskLocal.saveParentPolicy(ctx, "p1", true, now - day, ScoresMethod.UPLOAD)
        fun report(at: Long) = FamilyEvidence(ctx).use { it.storeScoresReport(scope, ParsedScoresReport(UUID.randomUUID().toString(), at, ChildScoresState("p1", "valid", "accepted", false, null, at, 0, 0, true), emptyList()), at) }
        fun page() = ScoresUi.classify(RiskLocal.parentPolicy(ctx), FamilyEvidence(ctx).use { it.scoresModeState(scope) }, emptyList(), active = true).page
        report(now - 5 * hour); assertEquals(ScoresPage.EMPTY, page())
        prefs.edit().putLong(GuardEngine.SCORES_PAIRED_AT_MS, now - hour).commit()   // what completing a pairing writes
        assertEquals("not 'your child agreed' any more", ScoresPage.WAITING, page()); assertFalse(ScoresUi.canEnable(FamilyEvidence(ctx).use { it.scoresModeState(scope) }))
        report(now); assertEquals("the new phone's own report counts, also when its clock is behind", ScoresPage.EMPTY, page())
        // The undone pairing: the earlier phone is the paired one again, and so is its state.
        prefs.edit().remove(GuardEngine.SCORES_PAIRED_AT_MS).commit(); assertEquals(ScoresPage.EMPTY, page())
    }

    // ---------- a new family key ----------
    /** The parent's own signed command, received as from the relay. */
    private fun rotateKey() {
        val parent = FamilySecurity.newSigningIdentity(); prefs.edit().putString("parent_command_public_key", parent.publicKey).commit(); val next = UUID.randomUUID().toString()
        val command = JSONObject().put("type", "key_rotated").put("scope", scope).put("command_id", UUID.randomUUID().toString()).put("ts_ms", System.currentTimeMillis())
            .put("new_token", next).put("new_pin", FamilySecurity.passwordVerifier(QrPairing.PASSWORD))
        assertEquals(RelayConsumption.CONSUMED, GuardEngine.processIncomingRelayLine(ctx, JSONObject().put("event", "message").put("id", UUID.randomUUID().toString())
            .put("message", GuardEngine.encryptPayload(token, FamilySecurity.signCommand(command, parent.privateKey).toString())).toString(), "child", null))
        assertEquals(next, token)
    }
    @Test fun aKeyUpdateTellsTheTeenToImportAgain() {
        activate(ScoresMethod.UPLOAD); assertEquals(ImportResult.OK, InstagramImport.run(ctx, ByteArrayInputStream(export())).result)
        InstagramImport.last = ImportSummary(ImportResult.OK, 1, 0, 4); manager.cancelAll()
        rotateKey()
        assertEquals("the messages kept with the old key are gone", 0, count("risk_store"))
        assertNull("the card no longer says that they wait", InstagramImport.last); assertTrue(ScoresChildCopy.KEY_CHANGED_TITLE in notices())
        screen("overview") { assertTrue(tags(it).contains("scores_import_lost")) }
        assertEquals(ImportResult.OK, InstagramImport.run(ctx, ByteArrayInputStream(zipped(export()))).result)
        screen("overview") { assertFalse(tags(it).contains("scores_import_lost")) }
        // Nothing to say to a teen whose phone reads Instagram itself.
        if (GuardEngine.captureServicesAvailable) { resetChild(); activate(ScoresMethod.CAPTURE); rotateKey(); assertFalse(RiskLocal.importLost(ctx)) }
        // Nor to one who never imported anything.
        InstagramImport.dismiss(); resetChild(); activate(ScoresMethod.UPLOAD); manager.cancelAll(); rotateKey()
        assertFalse(RiskLocal.importLost(ctx)); assertFalse(ScoresChildCopy.KEY_CHANGED_TITLE in notices())
    }

    @Test fun aKeyUpdateIsConfirmedFirstWhileScoresOnlyModeIsOn() {
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD)
        fun tapUpdate(): String? {
            org.robolectric.shadows.ShadowAlertDialog.reset()
            return screen("settings") { a ->
                UiSupport.all(UiSupport.current(a)).last { it.isClickable && UiSupport.texts(it).any { s -> s.contains("家長主密碼與金鑰") } }.performClick(); idle()
                UiSupport.all(org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView).filterIsInstance<android.widget.Button>().single { it.text.contains("例行更新金鑰") }.performClick(); idle()
                org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()?.let { shadowOf(it).title.toString() }
            }
        }
        assertNotEquals(ScoresUi.KEY_UPDATE_TITLE, tapUpdate())
        RiskLocal.saveParentPolicy(ctx, "p1", true, 1L, ScoresMethod.UPLOAD); val before = token
        assertEquals(ScoresUi.KEY_UPDATE_TITLE, tapUpdate()); assertEquals("nothing is sent before the answer", before, token)
    }

    // ---------- what the pages say ----------
    @Test fun theParentPageSaysWhatWasNotReadAndWhatManualUploadCannotShow() {
        GuardEngine.setRole(ctx, "parent"); val now = System.currentTimeMillis()
        fun shown(method: String, partly: Int): Map<String, String> {
            RiskLocal.saveParentPolicy(ctx, "p1", true, now, method)
            FamilyEvidence(ctx).use { it.storeScoresReport(scope, ParsedScoresReport(UUID.randomUUID().toString(), System.currentTimeMillis(), ChildScoresState("p1", "valid", "accepted", false, null, now, 1, 0, true, partly), listOf(ScoresReportRow("bea", 5.0, null, now))), System.currentTimeMillis()) }
            return screen("scores") { a -> UiSupport.views(a, "scores_loading").filterIsInstance<android.widget.TextView>().filter { it.tag is String }.associate { it.tag as String to it.text.toString() } }
        }
        val upload = shown(ScoresMethod.UPLOAD, 2)
        assertEquals(ScoresUi.partlyReadText(2), upload["scores_partly_read"]); assertEquals(ScoresUi.UPLOAD_COVERAGE, upload["scores_upload_coverage"])
        val capture = shown(ScoresMethod.CAPTURE, 0); assertNull(capture["scores_partly_read"]); assertNull(capture["scores_upload_coverage"])
    }
    @Test fun withManualUploadAnEmptyPageAsksForAnExportInsteadOfSayingThatAnalysisRuns() {
        val now = System.currentTimeMillis()
        val state = ScoresModeState("p1", "valid", "accepted", false, null, null, 0, 0, now, now, false, true)
        val upload = ScoresUi.classify(ScoresModePolicy("p1", true, now - 30 * day, ScoresMethod.UPLOAD), state, emptyList(), active = true)
        assertEquals(ScoresPage.EMPTY, upload.page)
        val copy = ScoresUi.copy(upload); assertTrue(copy.title.contains("暫時沒有分數")); assertTrue(copy.next.contains("請子女匯入"))
        assertEquals("the overview says the same", copy.title, ScoresUi.overviewSummary(upload)); assertEquals("30 days without a score", ScoresUi.OLD_ANALYSIS_HINT, ScoresUi.oldAnalysisHint(upload, now)); assertNull(ScoresUi.oldAnalysisHint(upload.copy(policySentAt = now - 8 * day), now));
        val capture = ScoresUi.classify(ScoresModePolicy("p1", true, now - 30 * day, ScoresMethod.CAPTURE), state, emptyList(), active = true)
        assertTrue(ScoresUi.copy(capture).title.contains("分析進行中")); assertNull(ScoresUi.oldAnalysisHint(capture, now))
        assertTrue(ScoresUi.UPLOAD_COVERAGE.contains("無法知道檔案是否完整"))
        val done = ScoresChildCopy.exportResult(ImportSummary(ImportResult.OK, 2, 0, 9)).second
        assertTrue(done, done.contains("從手機刪除下載的檔案")); assertTrue(ScoresChildCopy.EXPORT_GUIDE_STEPS.last().contains("從手機刪除下載的檔案"))
    }
    @Test fun anEmptyListOnTheTeensPageNeverSaysThatNothingWasEverSent() {
        val text = ScoresChildCopy.PARENT_VIEW_EMPTY
        assertTrue(text.contains("還沒有分數確認送達家長，或")); assertTrue(text.contains("分數會留在家長手機"))
        assertTrue("the notice comes when the report is queued", TeenNotice.TITLE.contains("正通知家長"))
    }
    @Test fun whileARequestWaitsTheTeenSeesOneCard() {
        activate(ScoresMethod.UPLOAD); switchOff(); assertTrue(RiskLocal.captureHeld(ctx))
        screen("overview") { assertTrue(tags(it).containsAll(listOf("scores_hold_card", "scores_change_card"))) }
        RiskLocal.receivePolicy(ctx, UUID.randomUUID().toString(), true, ScoresMethod.CAPTURE)
        screen("overview") { a ->
            val shown = tags(a); assertTrue(shown.toString(), shown.contains("scores_consent_held")); assertFalse(shown.contains("scores_hold_card")); assertFalse(shown.contains("scores_change_card"))
            assertTrue(texts(a).contains("在你決定之前，Convoy 不會讀取 Instagram"))
        }
        assertEquals("the hold itself stays until the answer", RiskCapture.UPLOAD, RiskLocal.captureMode(ctx))
    }

    @Test fun theTeenIsToldOncePerChatWhileTheParentPhoneIsAway() {
        prefs.edit().clear().commit(); shadowOf(manager).setNotificationsEnabled(true)
        QrPairing.pairChild(ctx, FamilySecurity.newSigningIdentity()); installModel()
        RiskLocal.receivePolicy(ctx, UUID.randomUUID().toString(), true, ScoresMethod.UPLOAD); assertTrue(RiskLocal.accept(ctx))
        fun chat(friend: String, words: String, logits: FloatArray) {
            assertEquals(ImportResult.OK, InstagramImport.run(ctx, ByteArrayInputStream(export(friend, words))).result)
            assertEquals(1, RiskBatch.run(ctx, { FakeScorer(logits = { logits }) }, { false }).scored); idle()
        }
        fun told() = notices().count { it == TeenNotice.TITLE }
        chat("Bea Friend", "one", FakeScorer.HIGH); assertEquals(1, told())
        // No receipt ever comes, so the same rows are queued again and again.
        manager.cancelAll()
        for (n in 2..4) { chat("Cal Pal", "words $n", FakeScorer.LOW); assertTrue(RiskReporter.send(ctx)) }
        assertEquals(0, told())
        chat("Dan Pal", "five", FakeScorer.HIGH); assertEquals("another chat is news", 1, told())
    }

    // ---------- the model file ----------
    @Test fun oneFailedReadDoesNotCondemnTheModelAndADamagedOneCanBeInstalledAgain() {
        activate(ScoresMethod.UPLOAD)
        val file = RiskModelStore.file(ctx); val open = RiskModelStore.fileOpener
        fun failedRead() { RiskModelStore.fileOpener = { throw java.io.IOException("storage is busy") }; try { assertFalse(RiskModelStore.verify(ctx)) } finally { RiskModelStore.fileOpener = open } }
        failedRead(); failedRead(); assertEquals(RiskModelState.INSTALLED, RiskModelStore.state(ctx)); assertTrue(RiskModelStore.verify(ctx))
        failedRead(); failedRead(); assertEquals("a good read starts the count again", RiskModelState.INSTALLED, RiskModelStore.state(ctx))
        failedRead(); assertEquals(RiskModelState.MISMATCH, RiskModelStore.state(ctx))
        val good = file.readBytes(); val opener = RiskModelStore.bundledOpener
        try {
            RiskModelStore.bundledOpener = { ByteArrayInputStream(good) }
            assertTrue("the included copy is offered", BundledModel.available(ctx))
            assertEquals(RiskImportResult.OK, RiskLocal.installBundledModel(ctx, { ByteArrayInputStream(good) })); assertEquals(RiskModelState.INSTALLED, RiskModelStore.state(ctx))
        } finally { RiskModelStore.bundledOpener = opener }
    }
}
