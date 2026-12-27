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
            ChildRecordWiringTest: aRepostOfAlreadyQueuedMessagesSignsNothing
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
                ownNotificationTitleUsesTheStructuredPeerAndRecognizesTheChildPerson plainNotificationWithOwnTitleMayBeTheChildsReplyAndIsNotRecorded
                unprefixedNotificationDoesNotInheritAccountFromEarlierNotification
            DiagnosticPrivacyTest: childIgnoringATrustedSenderDoesNotLogTheirName
            MonitoringNoticeGateTest: alertOnlyModeIsGatedToo captureRunsWhileTheNoticeCanShow
            OutboxTextFilterTest: acceptingScoresModeDiscardsQueuedTextOnAQrPairedChild changingCaptureOptionsKeepsTamperAndScoreRecordsButDropsText
            PrivateTimeTest: aLongScreenIsRememberedByItsNewestMessages aSecondOneDecidesWhenItEndsForNotifications anEntryWithoutWordsDoesNotBorrowOtherText endingItByHandLetsLaterMessagesThrough
                laterNotificationsLeaveOutWhatWasWrittenInIt nothingIsStoredOrAnalysedInScoresOnlyMode
                nothingIsTakenFromNotificationsOrTheScreenAndCheckInsContinue textThatMayBeFromItIsLeftOut theScreenAfterwardsIsOnlyAStartingPoint
            RecoveryFlowTest: structuredIncomingSenderCannotBeReplacedByBodyPrefix
            ScoresAlertNameTest: anAlertAboutAGroupNamesTheWriterAndNeverTheGroupsTitle anAlertOnTheChildsOwnWordsSaysThatTheChildWroteThem
                withoutACurrentAgreementAnAlertCarriesNothingNew aGroupNoticeWithoutAMessageListNeverSendsItsTitleNorDoesALaterScreenRead
                aTitleThatWasAGroupsBeforeScoresOnlyModeOrAKeyUpdateIsStillNotSent withoutACurrentAgreementTheWriterInAGroupIsNotNamed
            ScoresGroupRuleTest: aChatOnTheScreenThatNoNotificationHasNamedYetGetsANeutralName aScreenReadUnderAGroupsTitleIsNeverStoredAlsoWhenAPrivateChatHasThatName aGroupWithTheTitleOfAPrivateChatDoesNotEndThatChatsAnalysis aPlainGroupIsStillSetAsideWithEverythingKeptUnderItsTitle
            ScoresModeChildTest: aLongThreadIsScoredInBlocksOf30WithTheExactPrompt aWaitingReportThatNamesAGroupGoesOnWithItsOtherScores theReceiptForAReportWithoutTheGroupMarksItsOtherChatsSent aWaitingReportIsKnownFromTheOutboxAlone aGroupLearntWhileNothingMayBeKeptIsNotNamedByAWaitingReportOrALaterOne theMessageLimitPerThreadAndFourteenDaysAreEnforced
                aDirectRecordNeverKeepsASetAsideMarkerAliveButAGroupOrUnknownRecordDoes aNewerReportDoesNotReplaceTheOneThatWaitedDuringAKeyUpdate
                aReportThatWaitedDuringAKeyUpdateIsAlsoPurgedWhenItsChatTurnsOutToBeAGroup aReportThatWaitedDuringAKeyUpdateStaysWhenAnotherChatIsAGroup aGroupTitleWithMoreThanOneAtSignIsFoundInAReportThatWaitedDuringAKeyUpdate
                aGroupKnownByNotificationIsAlsoSetAsideWhenItsTitleIsReadFromTheScreen
                aMessageReadByNotificationAndScreenIsKeptOnceAndIdenticalMessagesStayTwo
                aMethodChangeAsksAgainAndTheAgreedMethodStaysInEffectMeanwhile aNotificationMatchesAScreenReadWhateverTheGap
                aRealTextlessAlertReachesTheParentMarkedAndRendersTheNoTextLine
                aScreenRowClaimsTheNewestMatchingNotificationSoAnOlderDistinctMessageStays
                aScreenThreadHasNoIncomingAuthorSoItCanNeverBeToldFromAGroup aSecondAuthorSeenUnderAnAccountAlsoSetsAsideTheScreenThread
                aSecondIncomingAuthorTurnsAnUnknownThreadIntoAnExcludedGroup aSignedPolicyMayCarryOnlyCaptureOrUploadAndAbsentMeansCapture
                acceptingDiscardsQueuedRecordsThatCarryText anInlineReplyAndALaterIdenticalTypedMessageAreBothKept
                anUntitledGroupNamedAfterItsSenderDoesNotSetThatPersonsChatAside bothSidesOfAScreenThreadAreStoredPromptedInOrderAndScored
                directAndSingleAuthorUnknownThreadsAreStoredGroupsAreNot mixedSourcesKeepTheScreenPositionAndASensiblePromptOrder
                offModeLeavesCaptureAndTheOutboxExactlyAsBefore oneConversationLabelIsOneThreadWhateverTheAccountOrKind
                purgingTheStaleReportHappensInTheCaptureAndAFreshOneFollows settingAThreadAsideDeletesItsUndeliveredReportAndSendsAFreshOne
                theChildsOwnHandleIsNotAnotherAuthorAndAPausedPhoneStillSpotsAGroup theOngoingNoticeSaysWhetherAnalysisIsOnPausedOrWaiting
                twoMessagesInOneNotificationAreTwoContentFreeAlerts
            ScreenCaptureConnectionTest: directMessageDisplayNameWithSpacesDoesNotDisableCapture
                messageContainingProfileControlWordsDoesNotChangeChildIdentityOrStopCapture
                messageContainingReplyWordsDoesNotTurnUnsentDmDraftIntoStoryReply namedComposerAboveKeyboardDoesNotDisableDirectMessageCapture
                unsentDmTextDoesNotSuppressAnIdenticalIncomingMessage
            SecurityControlsTest: optionsExcludeOutgoingAndOrdinaryTrustedContextButKeepIncomingRisk
            SentLogLongRecordTest: aLongMessageIsStillCalledAMessage
            SentLogTest: aCapturedMessageWithTextIsLoggedAsAMessage
            UploadBackgroundTest: theScreenServiceStillReportsWhenDueUnderUploadButReadsNothing
            UploadMethodTest: afterUploadWasAgreedSwitchingTheModeOffKeepsCaptureOffUntilTheChildAgrees
                theHoldSurvivesALaterPolicyUntilNormalConsentAndIsClearedByAFamilyReset
        """,
        "Its parent takes in the text of a captured message, which this edition refuses" to """
            ConversationProtocolTest: ordinaryCapturedRecordsAreArchivedWithoutAlertCallbackOrChartCount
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
            InstagramImportTest: thePromptListsACapturedConversationOldestFirst
            ScoresChildUiTest: parentTurningTheModeOffShowsTheOffPageOnce statusBlockShowsEachStateAndSaysOnlyWhatIsTrueInIt
            UnreadableReceiptHoldTest: noReceiptAndAReadableCaptureReceiptHoldNothing
            UploadMethodTest: aMethodThatIsNotYetAgreedDoesNotSwitchCaptureOff
                switchingTheModeOffAfterCaptureRestoresTheEarlierBehaviourOnlyWhenNothingIsHeld
                theSameObservationsAreKeptInCaptureMethodSoTheGateIsWhatStopsThem theScreenServiceDoesNotEvenTouchInstagramWindowsInUploadMethod
                theSwitchOffNoticeNoLongerPromisesTheEarlierModeWhileCaptureIsHeld
        """,
        "It checks a page, a sentence or an app component that only the full edition has" to """
            CaptureHeldChildTest: aHeldPhoneWithNotificationAccessOffIsATamperAlertAndSaysCaptureIsHeld
            FirstLaunchConsentTest: aShortChildSummaryComesBeforeTheFullTerms anUpgradeKeepsChildComponentsAndAccessibilityGrantWhileCaptureIsGated
            HeldChildWordingTest: theChildStatusLineAndTheWaitingLineDoNotPromiseCapture theOngoingNoticeSaysCaptureIsHeldWhetherOrNotAPolicyIsOn
            PermissionUiTest: android14ShowsConditionalRestrictedSettingsHelp childComponentsAreDisabledOutsideChildRole
            ScoresChildUiTest: agreeCallsAcceptThenShowsTheOneTimeChangePage consentPageExplainsEverythingAndNotNowStoresNothing
                leavingANoticeWithBackKeepsItAndTheOffNoticeStillComes olderLinesAreModeAwareWhenContentFreeAndUnchangedWhenOff
            LightNoticeCardStackScreenshotTest: holdCard
            ScoresTruthTest: whileARequestWaitsTheTeenSeesOneCard
            ScoresParentUiTest: agreedButNotRunningHasItsOwnPageAndNextStep enablingGoesThroughTheChangeOfModePageThenSendsThePolicy
            ScoresMethodChildUiTest: theCardsThatAskTheChildToDecideAreDrawnAboveTheStatusCard whileCaptureIsHeldTheChildIsAskedAndOnlyAgreeingReleasesIt
                agreeingOnAPageThatWentStaleConsentsToNothingAndRedrawsIt theConsentPageForCaptureRepeatsAShortenedWarning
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
