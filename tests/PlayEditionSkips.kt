package app.family.igguard

import org.junit.Assume.assumeTrue
import java.lang.reflect.Method

/**
 * The tests that need Instagram capture, which the edition on Google Play does not have. [VaultTestApplication] asks here before
 * every test: in a Play build a listed test is skipped, with the reason above it. The full edition runs them all.
 * tests/count_tests.py fails the build when the skipped tests are not exactly these, and tests/check_play_skips.py when a name here
 * no longer exists. PlayEditionTest.kt holds the Play edition's own tests of the same pages.
 * A new test belongs here only if it cannot run without capture; one that fails for another reason has found a fault.
 */
internal object PlayEditionSkips {
    private val needCapture = mapOf(
        "It feeds an Instagram notification, screen or message to the capture services" to """
            ChatReaderRegressionTest: aFlaggedOrKeywordThreadIsCapturedWithoutForcingBack aScrollEventCapturesNewlyExposedMessagesAfterTheBurst
                aVisibleKeywordBubbleDoesNotHideTheNewestStrangerMessage aWindowWithoutAPackageNameIsNotReadAsInstagram
                accountHeaderAndUnknownSelfStillPreferTheActualChatToolbar accountHeaderCannotReplaceThePeerInTheBackButtonRow
                alertOnlyModeAlertsOnKeywordsWithoutBackOrFlagging backControlNeverBecomesRoomNameAndRoomsStaySeparate
                clickablePeerTitleAndRaisedComposerStillCaptureBothDirections coalescedContentChangeEventuallyCapturesTheNewLoadedMessage
                decorativeDescriptionsCannotUseUpTheReaderBeforeMessages descriptionOnlyMessageAndNestedWideOutgoingBubbleAreCaptured
                editableAncestorsAndWrongActiveWindowCannotLeakText incomingOnlyModeNeverMislabelsTextInsideAnOutgoingBubble
                incomingOnlyModeUsesRealRoomWithoutSilentlyEnablingOutgoing messageContainerTextSurvivesDecorativeChildrenWithoutDuplicatingNestedText
                muteSettingWordsInAMessageDoNotCancelCapture oneOldKeywordBubbleRescannedForFourMinutesAlertsOnce
                semanticComposerWithoutEditableFlagDoesNotExposeItsDraftChildren theSameKeywordMessageAlertsAgainOnALaterDay
                traditionalChineseComposerWithoutAResourceIdIsRecognized unicodeComposerAndWholeExposedAreaIncludingOffsetWindow
            ChildIdentitySpoofTest: aStrangerNamedAfterTheChildIsStillIncoming selfWordsAsASenderNameAreAStranger
            ChildRecordWiringTest: aRepostOfAlreadyQueuedMessagesSignsNothing everyChildSendPathIsSignedAndStillWorksAfterTheGate
            ChildWireValidityTest: overlappingCaptureAfterTheClockStepsBackStaysValid
            ConnectionRegressionTest: aKeywordMessageBehindANewerMessageStillAlerts
                conversationHeaderCannotPoisonChildIdentityAndSuppressIncomingMessage
                fullCaptureNeverTakesTheChildHandleFromATitlePrefixAndKeepsThePeerIncoming
                messagesOlderThanTheListenerConnectionAreNotJudgedAgainButTheNewestIs
                oldUnverifiedAutoDetectedIdentityDoesNotKeepSuppressingPeerAfterUpgrade
            ConversationIngestionTest: absentSourceTimestampDoesNotPermanentlySuppressIdenticalLaterPosts
                android26CapturesStringSenderMetadataWithoutPersonApi explicitGroupAndDirectConversationWithSameLabelStaySeparateInParentArchive
                explicitGroupKeepsItsTitleEvenWhenItMatchesTheChildName explicitGroupNamedAfterTheChildStillRetainsOtherMembersMessages
                flaggedIncomingFollowUpIsCapturedAndTheNotificationIsLeftAlone groupKeywordDoesNotFlagTheIndividualWhoseNameMatchesTheGroupTitle
                groupTitleCannotGiveAnUnapprovedAuthorAnotherContactsTrust notificationBundleRetainsEarlierTrustedMessagesAndNullSenderOutgoing
                oversizedNotificationBundleIsProcessedInBatchesWithoutLosingLaterMessages
                ownNotificationTitleUsesTheStructuredPeerAndRecognizesTheChildPerson plainNotificationWithOwnTitleDoesNotInventIncomingAuthorship
                unprefixedNotificationDoesNotInheritAccountFromEarlierNotification
            DiagnosticPrivacyTest: childIgnoringATrustedSenderDoesNotLogTheirName
            MonitoringNoticeGateTest: alertOnlyModeIsGatedToo captureRunsWhileTheNoticeCanShow
            OutboxTextFilterTest: acceptingScoresModeDiscardsQueuedTextOnAQrPairedChild changingCaptureOptionsKeepsTamperAndScoreRecordsButDropsText
            RecoveryFlowTest: structuredIncomingSenderCannotBeReplacedByBodyPrefix
            ScoresModeChildTest: aChildSendsTagsOnlyToAParentThatSaidItAcceptsThem aChildWhoMustAgreeAgainCanWithdrawAndTheStoreIsGone
                aDirectRecordNeverKeepsASetAsideMarkerAliveButAGroupOrUnknownRecordDoes
                aGroupKnownByNotificationIsAlsoSetAsideWhenItsTitleIsReadFromTheScreen
                aMessageReadByNotificationAndScreenIsKeptOnceAndIdenticalMessagesStayTwo
                aMethodChangeAsksAgainAndTheAgreedMethodStaysInEffectMeanwhile aMissingNativeLibraryIsNotACrashAndReportsUnsupportedDevice
                aNewEnabledPolicyAfterAcceptanceKeepsTheChildContentFreeAndConsenting aNewEnabledPolicyAfterWithdrawalAsksAgainWhileStayingContentFree
                aNotificationMatchesAScreenReadWhateverTheGap aPaddedThreadIsScoredOnTheNewestMessagesThatFit
                aPolicyThatArrivesLateIsRejectedAndTheParentsRepostIsApplied aPromptThatDoesNotFitIsReportedAsContextTooLong
                aQrPairedChildMarksRowsSentOnlyOnTheReceiptForTheReportThatCarriedThem aRealTextlessAlertReachesTheParentMarkedAndRendersTheNoTextLine
                aReplacedUnreceiptedScoresReportKeepsTheHeartbeatAgeRunning aScoreFinishedWhenAndroidStopsTheJobIsKeptButNeverAPartialOrVoidedOne
                aScorerThatCannotOpenFailsTheRunRecordsNothingAndBacksOffSixHours
                aScreenRowClaimsTheNewestMatchingNotificationSoAnOlderDistinctMessageStays
                aScreenThreadHasNoIncomingAuthorSoItCanNeverBeToldFromAGroup aSecondAuthorSeenUnderAnAccountAlsoSetsAsideTheScreenThread
                aSecondIncomingAuthorTurnsAnUnknownThreadIntoAnExcludedGroup aSendNeverContainsRowsUnlessConsentIsAccepted aSignedPolicyIsRequired
                aSignedPolicyMayCarryOnlyCaptureOrUploadAndAbsentMeansCapture aThreadIsMarkedForReviewOnlyAfterDyingTwiceInARowOnTheSameMessages
                aThreadWhoseScorerCallThrowsOnceIsScoredAgainWithoutNewMessages aWipeThatFailedIsRetriedByTheDailyMaintenance
                aWrongModelFileIsNotLoadedAndTheParentIsToldItMismatches acceptingDiscardsQueuedRecordsThatCarryText
                acceptingKeepsQueuedTamperAndHeartbeatRecordsButDropsMessageText activeNeedsEveryCondition
                anInlineReplyAndALaterIdenticalTypedMessageAreBothKept anUntitledGroupNamedAfterItsSenderDoesNotSetThatPersonsChatAside
                bothSidesOfAScreenThreadAreStoredPromptedInOrderAndScored dailyMaintenanceWipesAStoreThatNoLongerHasAMode
                directAndSingleAuthorUnknownThreadsAreStoredGroupsAreNot eachThreadIsScoredOnItsLatest30MessagesWithTheExactPrompt
                everyWipeTriggerEmptiesTheStore mixedSourcesKeepTheScreenPositionAndASensiblePromptOrder noPathSendsMessageTextWhileTheModeIsOn
                nothingIsStoredOrScoredBeforeTheChildAccepts nulBytesAndTokenLookAlikesCannotReachThePromptAsSpecialTokens
                offModeLeavesCaptureAndTheOutboxExactlyAsBefore oneConversationLabelIsOneThreadWhateverTheAccountOrKind
                oneThreadThatThrowsDoesNotStopTheRunOrTheNextOnes onlyChangedRowsAreResentAndRecordsHoldAtMost200Rows
                ordinaryWipesDeleteChatTextAndKeepQueuedScoreReports pauseStopsARunInProgressAndTheInterruptedThreadIsScoredAgainNextTime
                pausedAndWithdrawnPhonesStayTextFree purgingTheStaleReportHappensInTheCaptureAndAFreshOneFollows
                removingTheModelDeletesTheFileAndWipesTheStore reportHasExactlyTheAllowedFieldsAndNoMessageData
                settingAThreadAsideDeletesItsUndeliveredReportAndSendsAFreshOne sixtyMessagesPerThreadAndFourteenDaysAreEnforced
                stopFlagAndSessionChangeEndTheRunBetweenThreads storedTextIsEncryptedAndRepeatedCaptureIsIdempotent
                theChildsOwnHandleIsNotAnotherAuthorAndAPausedPhoneStillSpotsAGroup theContentFreeMarkerIsOnEveryTextlessAlertAndNeverOnOrdinaryOnes
                theDailyReportIsStateOnlyAndRowsAreResentOnlyAfterAnUndeliveredReportWasPurged theOngoingNoticeSaysWhetherAnalysisIsOnPausedOrWaiting
                theReportedScoreIsTheHighestInFourteenDaysAndNeedsReviewKeepsItsReason theScoredCountSurvivesARunWithNothingDue
                theStateSaysWhetherAnalysisIsActuallyRunning twoMessagesInOneNotificationAreTwoContentFreeAlerts
                whenTheFamilyEndsQueuedScoreReportsAreDeletedToo withdrawDeletesChatTextButKeepsQueuedScoreReportsAndNeedsFreshConsent
            ScreenCaptureConnectionTest: directMessageDisplayNameWithSpacesDoesNotDisableCapture
                messageContainingProfileControlWordsDoesNotChangeChildIdentityOrStopCapture
                messageContainingReplyWordsDoesNotTurnUnsentDmDraftIntoStoryReply namedComposerAboveKeyboardDoesNotDisableDirectMessageCapture
                unsentDmTextDoesNotSuppressAnIdenticalIncomingMessage
            SecurityControlsTest: optionsExcludeOutgoingAndOrdinaryTrustedContextButKeepIncomingRisk
            SentLogTest: aCapturedMessageWithTextIsLoggedAsAMessage
            UploadBackgroundTest: theScreenServiceStillReportsWhenDueUnderUploadButReadsNothing
            UploadMethodTest: afterUploadWasAgreedSwitchingTheModeOffKeepsCaptureOffUntilTheChildAgrees
                theHoldSurvivesALaterPolicyUntilNormalConsentAndIsClearedByAFamilyReset
        """,
        "It asks for or confirms two-way capture" to """
            ConversationProtocolTest: capturePreservesBothSidesAndSourceIdentityAcrossReplay
                keyRotationKeepsAcknowledgedScopeAndDoesNotRequeueAnObservedSourceMessage realNotificationTextMatchingAStatusWordIsNotDiscarded
                realQueuedPolicyAndChildAcknowledgmentCompleteTheTwoWayHandshake
                rollingNotificationBundleCommitsNewMessageAlongsidePreviouslySeenMessage
                scrollingOlderMessagesUsesObservedThreadOrderWithoutChangingTimestamps signedPolicyRequiresLocalAcknowledgmentAndNewFamilyClearsIt
            ConversationUiTest: childScopeNoticeExplainsBothDirectionsAndNeedsAnExplicitLocalAction
                childWithoutParentPolicySeesIncomingOnlyModeAndExactNextSteps
            ObscuredTouchTest: twoWayCaptureConfirmationsAreGuarded
        """,
        "Its set-up agrees to the automatic capture method, which this edition refuses" to """
            HeldChildWordingTest: childHeaderFollowsTheCollectionMethod storedMessagesAreWipedOnceWhenAnUnreadableReceiptIsFirstSeen
            ImportRequestChildTest: underAutomaticCaptureItIsConsumedAndNothingIsKeptOrShown
            InstagramImportTest: anImportIsRefusedUnlessTheChildAgreedToUploadAndNothingIsPaused thePromptListsACapturedConversationOldestFirst
            ParentViewTest: theChildPageListsWhatTheReportEncodesAndTheParentPageShowsTheSameRows theChildPageShowsTagLabelsOnlyWhenTheyAreSent
            ScoresChildUiTest: parentTurningTheModeOffShowsTheOffPageOnce statusBlockShowsEachStateAndSaysOnlyWhatIsTrueInIt
            TeenToldTest: aChatNewlyReachingAttentionPostsOnceAndALowOrRepeatedHighOneDoesNot eachKindHasItsOwnNotification
            UnreadableReceiptHoldTest: aSwitchOffWithAnUnreadableReceiptHoldsCapture noReceiptAndAReadableCaptureReceiptHoldNothing
            UploadMethodTest: aMethodThatIsNotYetAgreedDoesNotSwitchCaptureOff analysisRunsWithoutTheCaptureConfirmationInUploadMethodOnly
                switchingTheModeOffAfterCaptureRestoresTheEarlierBehaviourOnlyWhenNothingIsHeld
                theSameObservationsAreKeptInCaptureMethodSoTheGateIsWhatStopsThem theScreenServiceDoesNotEvenTouchInstagramWindowsInUploadMethod
                theSwitchOffNoticeNoLongerPromisesTheEarlierModeWhileCaptureIsHeld
        """,
        "It checks a page, a sentence or an app component that only the full edition has" to """
            CaptureHeldChildTest: aHeldPhoneWithNotificationAccessOffIsATamperAlertAndSaysCaptureIsHeld
            FirstLaunchConsentTest: aShortChildSummaryComesBeforeTheFullTerms anUpgradeKeepsChildComponentsAndAccessibilityGrantWhileCaptureIsGated
            HeldChildWordingTest: theChildStatusLineAndTheWaitingLineDoNotPromiseCapture
            PermissionUiTest: android14ShowsConditionalRestrictedSettingsHelp childComponentsAreDisabledOutsideChildRole
            ScoresChildUiTest: agreeCallsAcceptThenShowsTheOneTimeChangePage consentPageExplainsEverythingAndNotNowStoresNothing
                leavingANoticeWithBackKeepsItAndTheOffNoticeStillComes olderLinesAreModeAwareWhenContentFreeAndUnchangedWhenOff
            ScoresMethodChildUiTest: agreeingOnAPageThatWentStaleConsentsToNothingAndRedrawsIt theConsentPageForCaptureRepeatsAShortenedWarning
                theConsentPageForUploadStatesTheMethodAndSaysTheTeenMaySwitchTheAccessesOff
            ScoresMethodUiTest: aRefusedMethodChangeIsReportedAndTheOldPolicyStays captureIsSentOnlyAfterAFreshAuthenticationAndWithoutAMethodField
                capturePutsTheWarningWordForWordBeforeTheCheckboxAndSendsNothingUntilItIsTicked
                changingTheMethodNeedsAFreshAuthenticationAndIsANewPolicy
            ScoresModeChildTest: aSwitchOffNoticeIsPostedOnceAndTheChangeFlagsAreExposed
            Tier2RenderTest: everyTabBothRolesBothThemesPlusDialogAndChoiceSheet
            Tier2UiTest: choicesAnnounceTheirStateAndTheMethodChooserHasNoGlyphsOrPreTickedBox
        """,
    )
    private val reasons: Map<String, String> = needCapture.flatMap { (reason, text) ->
        var owner = ""
        text.split(Regex("\\s+")).filter { it.isNotEmpty() }.mapNotNull { word -> if (word.endsWith(":")) { owner = word.dropLast(1); null } else "$owner.$word" to reason }
    }.toMap()

    /** The collection method the shared set-ups agree to: this edition's own. */
    val method = if (BuildConfig.CAPTURE_SERVICES) ScoresMethod.CAPTURE else ScoresMethod.UPLOAD

    fun check(test: Method) {
        val reason = reasons["${test.declaringClass.simpleName}.${test.name}"] ?: return
        assumeTrue("Not in the Play edition: $reason.", BuildConfig.CAPTURE_SERVICES)
    }
}
