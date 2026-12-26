#!/usr/bin/env python3
"""Verify fresh Durable and native Product conformance reports; fail closed on missing evidence."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET


PACKAGE = "io.github.ohyusu.longo.durable.conformance."
REPORTS = Path("testing/conformance/longo-durable-conformance/target/surefire-reports")
# Parameter indexes are emitted by Surefire in MethodSource/EnumSource order.
# Runtime matrices enumerate COMPILED and INTERPRETED; admission crash enumerates both commit cuts.
REQUIRED = {
    "AtomicAdmissionCrashConformanceTest": {
        "forcedDeathBeforeOrAfterCommitRecoversOriginalIntentWithoutDuplicateAdmission": 2,
    },
    "BusinessToolRecoveryConformanceTest": {
        "publicRecoveryAfterRestartAndRevocationUsesOriginalResultWithoutRedispatch": 2,
        "cancelledRunAcceptsLateBusinessFactWithoutNewSelectionOrRunRevival": 2,
        "stopCommittedWhileOriginalObservationIsSavedPreventsNewSelection": 2,
        "revokedRecoveryAuthorityPreservesCommittedFactsAndRetriesOriginalResult": 2,
    },
    "ManagedBusinessWriteConsumerConformanceTest": {
        "publicBusinessAuthorPreservesApprovalReceiptAndOriginalRecovery": 2,
    },
    "PostgresAccountingCommitDurabilityConformanceTest": {
        "accountingSetsIsolationBeforeItsFirstQueryAndDurablyCommitsTheOriginalAttempt": 5,
        "externalIntentAndAtomicBusinessReceiptUseTheSameDurableCommitFloor": 5,
        "failedBusinessSqlRollsBackMutationAndReceiptAndRestoresTheBorrowedConnection": 1,
    },
    "ChildCollectDeadlineConformanceTest": {
        "originalChildDeliveryDeadlineScenariosPassInIndependentJvm": 2,
        "committedChildDeliverySurvivesAbruptJvmDeathAfterDeadline": 2,
        "multipleOriginalChildrenRetainIndependentFactsAndAdoptOnce": 2,
        "multipleOriginalChildrenSurviveDispatchAndAdoptionCrashBoundaries": 2,
        "originalRuntimeJarLossAndReplacementFailClosedThenOriginalRunResumes": 2,
    },
    "ExternalDurableAdapterConformanceTest": {
        "realEngineRunsProviderToolAndFinalizationWithLargeEvidence": 1,
        "committedReceiptRecoversLostAcknowledgementWithoutRepeatingTool": 1,
        "approvalSurvivesHostRestartAndUsesOneShotDurableToken": 1,
        "postgresEvidenceRejectsConflictingReceiptsAndCrossTenantReads": 1,
        "persistedApprovalExpiresAtBusinessDeadlineWithoutDispatch": 1,
        "inboxDeduplicatesEncryptedEventsAndRejectsWrongKey": 1,
    },
    "ApprovalDeadlineConformanceTest": {
        "acceptedApprovalRemainsHistoricalWhileCurrentToolPermissionExpires": 2,
        "lateCompletionExpiresWithoutInbox": 2,
        "undeclaredAndMissingApprovalPayloadFieldsAreRejectedBeforeNativeCommit": 2,
        "rawAndResultReceiptCommitAcknowledgementLossRecoverWithFreshObjects": 4,
    },
    "DurableAgentEvidenceFaultConformanceTest": {
        "externalSuccessBeforeRawReceiptSurvivesSigkillByQuery": 2,
        "rawReceiptBeforeResultSurvivesSigkillWithFrozenObservation": 2,
        "resultReceiptBeforeCfCompletionSurvivesSigkill": 2,
        "cfCommitAckLossPreservesOriginalBytesAndRejectsOldToken": 2,
        "temporary404RemainsUnknownWithoutRedispatch": 2,
        "provenNonExecutionAllowsOneBoundedRetryWithSameKey": 2,
        "stopWaitsForActualInvocationAndLeavesNewRunUnclaimed": 2,
        "committedRawAndResultReceiptAckLossUsesPostgresAuthority": 4,
        "missingOrCorruptReceiptContentNeverMeansNotExecuted": 8,
        "restoredOriginalReceiptContentCanConfirmTheOriginalEffect": 8,
        "postgresReceiptIdentityRejectsDifferentRequestAndResultDigests": 1,
        "faultInjectorLosesOnlyCommittedReceiptAcknowledgement": 1,
    },
    "ToolResultSemanticsConformanceTest": {
        "completionAndStopCloseBatchBeforeLaterWrite": 4,
        "rawAndResultAcknowledgementLossPreserveTerminalResult": 8,
    },
    "PreparedStartConformanceTest": {
        "preparedAdmissionSurvivesRestartWithoutExtendingDeadlineOrRepeatingRun": 2,
        "changedApplicationArtifactCannotStartRetainedAdmission": 2,
    },
    "QuestionSessionConformanceTest": {
        "waitingQuestionSurvivesHostRestartAndProjectsOneSessionSuffix": 2,
        "questionExpiresAcrossHostAbsenceWithoutDispatchingItsTool": 2,
        "unreadableInboxPromptCannotPreventNativeWaitExpiryOrDispatchItsTool": 2,
    },
    "InboxExpiryConformanceTest": {
        "unreadableFirstEventDoesNotBlockTheNextExpiredPrompt": 1,
        "aFullBadPageCannotStarveTheNextPageAndRepairIsRetried": 1,
        "fixedCycleRetriesRepairedEarlierEventWhileNewExpiredPromptsArrive": 1,
        "replacementInboxRebuildsItsDisposableScanAndReachesLaterEvents": 1,
        "storageFailureStopsTheBatchAndRetriesTheCurrentEvent": 2,
        "hostRemainsUnhealthyAcrossHealthyPagesUntilACompleteCleanCycle": 1,
        "hostNeverExposesAnArbitraryInboxExceptionMessageOrCause": 1,
        "decoratedDeliveryKeepsExplicitInteractionMaintenanceAndFailureHealth": 1,
    },
}


# G06–G10 are required native contracts, not optional count-based credit.
REQUIRED.update({'AtomicAdmissionProjectionConformanceTest': {'acceptedFactsAndFinalCursorAreImmutableAndUnsettledPublicationBlocksRetention': 1,
                                              'callerOwnedParticipantNeverCommitsOrClosesAndRollbackLeavesNoRun': 1,
                                              'foreignEnginePreparedIsRejectedBeforeAnyReceiptOrInputWrite': 1,
                                              'cancelledRunSettlesEmptyAcceptedPrefixAndReleasesWithoutInventingAgentFact': 1,
                                              'concurrentSameKeyReturnsOneRunAndOneInputWhileChangedIntentConflicts': 1,
                                              'corruptedAcceptedFactFailsClosedWithoutAdvancingProjection': 1,
                                              'explicitMutationsHaveTheirOwnIdentityAndReplayEvenDuringLaterRun': 1,
                                              'failedRunSettlesOnlyPreviouslyAcceptedFactsAndPreservesOriginalReceipt': 1,
                                              'lostAdmissionAcknowledgementReadsOriginalReceiptOnFreshConnection': 1,
                                              'missingEmissionNeverAdvancesCursorOrReleasesGate': 1,
                                              'originalReceiptPrecedesAliasResolutionAndBusyGate': 1,
                                              'projectionRetriesAndFinalAppendSettlementReleaseCommitTogether': 1,
                                              'realAgentTurnPublishesOnlyAcceptedFactsAndFreshHostProjectsOnce': 2,
                                              'rollbackAfterInputAndAdmissionInsertLeavesNeitherAcceptedRunNorSessionInput': 1,
                                              'sessionlessCompletionRetainsFactsWithoutSyntheticSessionOrGate': 1,
                                              'trustedScopesIsolateIdentityQueriesAndProjection': 1},
 'BusinessAdapterConformanceTest': {'uncertainCommitAndFailedAbortNeverReturnAnActiveConnectionToThePool': 1, 'finiteRecoveryReadsHistoricalResultAndConflictEvenAfterNewWriteAuthorizationIsRevoked': 1,'concurrentConflictingConfirmationsRetainBothProofsAndAcceptOnlyOneOriginalResult': 1,'attemptFailureAndMissingReceiptNeverBecomeOperationNotExecuted': 1,
                                    'businessMutationAndReceiptRollBackTogether': 1,
                                    'concurrentSameBusinessIntentAcrossRunsMutatesOnceAndDifferentIntentConflicts': 1,
                                    'conflictingProofAfterProviderDispatchDoesNotInventAKnownFailure': 2,
                                    'conflictingProofCannotOverwriteFirstBusinessResultOrRawSqlIdentity': 1,
                                    'finalArgumentsAndResourceChangesRequireFreshApprovalAndRevocationPreventsDispatch': 1,
                                    'finiteBindingStopsNewDispatchAfterTheOriginalWindowExpires': 1,
                                    'finiteWindowUsesFirstPersistedDeadlineAndCannotBeExtendedAfterExpiry': 1,
                                    'lostCommitAcknowledgementReplaysOriginalReceiptWithoutAnotherMutation': 1,
                                    'matchingTypedReceiptCannotClearConflictingEffectKnowledge': 1,
                                    'trustedScopeDoesNotLeakOrMutateAnotherTenantsBusinessReceipt': 1,
                                    'unknownMutationBlocksRelatedWriteButAllowsQueriesAndUnrelatedWork': 1,
                                    'verifiedConflictUsesTheOwningRunsFirstStopAndForeignProofCannotStopIt': 1},
 'EnterpriseBusinessWorkflowConformanceTest': {'explicitProposalEvaluationAndExecutionAreVisibleAndCrossRunReplayDoesNotMutateTwice': 4,
                                               'approvedSqlMutationReconcilesAfterCommitAcknowledgementLossWithoutAnotherDispatch': 2,
                                               'proposalAndEvaluationConsumeTheSameToolBudgetAndPreventUnbudgetedExecute': 4},
 'ScopedHostConformanceTest': {'officialScopeCannotChangeAndUnadmittedNativeRunCannotBeReadControlledOrDecided': 1,
                               'currentPermissionRevocationFencesEveryEntryWithoutClosingBorrowedServices': 1,
                               'sameScopeDifferentRunCannotUseWaitTokenAndOfflineDecisionsAreDurable': 1}})

# Physical attempts and an actual old-backup recovery drill are release obligations.
REQUIRED.update({
    "ModelAttemptAccountingConformanceTest": {
        "concurrentReservationsCannotOverspendAndScopeDoesNotLeak": 1,
        "responseWindowAndResultRaceHaveOnePersistentWinner": 1,
        "terminalModelEvidenceCommitsWhilePreviewDeliveryIsBlocked": 2,
        "storeDeadlinePreventsStaleProviderDispatchDespiteWorkerClockSkew": 2,
        "lateUsageRefinesBillingWithoutReturningUnknownReservationOrReplacingConflictingCharge": 1,
        "rejectedUsageChargeDoesNotChangeThePersistentBillingView": 1,
        "committedModelResponseRecoversAcrossMissingCfaReceiptAfterRunDeadline": 1,
        "decoratedGenerationAndAuthorizedEvidenceRecoverWithoutDispatchAndKeepOriginalAcceptanceTime": 1,
        "workerReplacementWaitsForTheOriginalOpenWindowWithoutRedispatchingItsReservation": 1,
        "emptyDecoratedEvidenceDoesNotMeanAnOpenAttemptCanBeDispatchedAgain": 1,
        "committedFailureDecisionSurvivesWorkerLossWithoutLosingRetryPermissionOrServerDelay": 1,
        "lostCommitAcknowledgementDiscardsTheConnectionAndAbortFailureQuarantinesIt": 1,
        "nativeDurableRunCompletesWithUnknownCostAndReopenDoesNotRepeatPhysicalAttempts": 2,
    },
    "PostgresRestoreDrillConformanceTest": {
        "oldBackupRequiresWriterIsolationAndIndependentReceiptWatermarkBeforeRecovery": 1,
    },
})


# H2 contracts must execute against real PostgreSQL; skipped product assembly is not completion.
REQUIRED_APPLICATION = {
    "PostgresAdmissionRetryConformanceTest": {
        "concurrentOriginalCommandReturnsWinnerBeforeOrAfterSettlement": 4,
        "concurrentDifferentIntentRemainsConflictAndNewRequestRemainsBusy": 1,
        "failedWinnerReadbackReportsUnavailableInsteadOfDefinitiveBusy": 1,
        "preparationFailureResolvesAlreadyCommittedOriginalWinner": 1,
        "missingWinnerPreservesPreparationFailureAndAuthorizationIsNeverReplayed": 1,
        "preparationSecurityFailureCannotBeHiddenByCommittedWinner": 1,
    },
    "PostgresDurableAgentHistoryConformanceTest": {
        "nextTurnReadsExactClosedHistoryAndOldHeadSurvivesLaterAppends": 1,
        "boundedNativeSealKeepsCanonicalOpenToolEvidenceButNextTurnIsLegal": 1,
        "fixedHorizonInsideSettledRunIsRejectedInsteadOfInventingCompletion": 1,
        "boundedSuffixDropsOrphanToolResultsButKeepsCompleteBatchWhenItFits": 1,
        "reversePaginationPreservesStateOnlyFactsAndRejectsMissingCanonicalPosition": 1,
        "unknownMutationFailsOnlyWhenRequestedHistoryNeedsToCrossIt": 1
    },
    "PostgresDurableApplicationConformanceTest": {
        "queuedInputsSurviveRestartAndEachUsesHistoryOfThePrecedingAppliedRun": 2,
        "originalAdmissionReplaysBeforeHistoricalDefinitionResolution": 1,
        "backgroundHandoffSurvivesRestartAndNotificationDoesNotBecomeUserHistory": 1,
        "completionOrderDefinesNotificationCursorSoLateOlderJobIsNeverLost": 1,
        "applicationRejectsAnotherExecutionScopeAndScopedFacadeChecksCurrentPermission": 1,
        "unavailableFirstSessionCannotStarveLaterSessionWhenSweepBatchIsOne": 1,
        "recoveredQueuedInputIsRetriedWhileNewSessionsKeepArriving": 1,
        "recoveredProjectionIsRetriedWhileNewCompletedRunsKeepArriving": 1,
        "invalidRetainedCommandIsRejectedAndNextQueuedInputCanProceed": 1,
        "fixedHeadInsideSettledRunIsRejectedAndNextQueuedInputProceedsEvenWithoutHistoryBudget": 2,
        "absoluteDeadlineCannotIncreaseTheDeclaredInvocationDuration": 1,
        "fixedHistoryFitsTheRemainingInputBudgetIncludingSystemAndNewInput": 1,
        "closedApplicationCannotAcceptNewExecutionOrQueuedObligations": 1,
        "restartedApplicationBuildsSecondProviderRequestFromLegalFrozenHistory": 2,
        "boundedCancellationOfRealQuestionRunDoesNotPoisonNextProviderRequest": 2
    },
    "SubmissionQueueConformanceTest": {
        "queuedAcceptanceNeverAllocatesRunOrChangesActiveHistoryAndReplayPrecedesCapacity": 1,
        "earliestQueuedInputWinsAndDirectAdmissionCannotOvertakeIt": 1,
        "preparationHeadConflictDoesNotAppendInputOrCreateRunAndFreshCandidateCanApply": 1,
        "fixedHistoryRemainsFrozenWhileApplicationUsesCurrentAppendHead": 1,
        "withdrawalAndPromotionHaveExactlyOneWinner": 1,
        "exactAcceptedSemanticsCannotDriftEvenWhenCanonicalBytesAreReused": 1,
        "rejectionUnblocksNextInputAndIsAnImmutablePermanentDisposition": 1,
        "expirationIsRecordedAndNeverExtendsOriginalDeadlineOnReplay": 1,
        "rollbackOfNativeStartLeavesSubmissionPendingWithoutAdmissionOrInput": 1,
        "lostCommitAcknowledgementsRecoverAcceptedInputAndOriginalAppliedRun": 1,
        "simultaneousPromotersCreateOnlyOneRunAndSessionInput": 1,
        "discoveryCursorVisitsLaterSessionsWithoutSettlingBlockedEarlierInput": 1,
        "projectionCursorCanTraversePastAnUnsettledRunAndWrapWithoutLosingWork": 1
    },
    "BackgroundDeliveryConformanceTest": {
        "recoveredEarlierResultIsRetriedWhileNewTerminalJobsKeepArriving": 1,
        "emptyScanWithUnfinishedOlderJobDoesNotHideNewTerminalJob": 1,
        "handoffCommitAckLossReturnsOriginalJobAndOneNativeAdmission": 1,
        "handoffLinkFailureRollsBackAlreadyInsertedNativeRunAndAllowsExactRetry": 1,
        "concurrentLogicalCallHasOneJobAndDifferentAcceptedIntentConflicts": 1,
        "processCompletedAgentFailureIsPreservedInNotificationAndNeverAppearsAsSuccessfulAnswer": 1,
        "unreadableEarlierResultCannotStarveLaterNotificationAndRemainsRecoverable": 1,
        "backgroundCountAndDelegationDepthAreBoundedWithoutBreakingOriginalReceiptReplay": 1,
        "acknowledgementBeforeDeliveryFailsAndNeverDropsFutureNotification": 1
    }
}
REQUIRED.update(REQUIRED_APPLICATION)


# These independently retained Managed and material contracts require their own databases.
# The evidence gate must not silently accept a missing environment or skipped suite.
MANAGED_DATABASE_CONTRACTS = {
    "AuthenticatedMaterialStorageConformanceTest": "LONGO_MATERIAL_STORAGE_TEST_URL",
    "ManagedObservationConformanceTest": "LONGO_MANAGED_OBSERVATION_TEST_URL",
    "ManagedControlRecoveryConformanceTest": "LONGO_MANAGED_CONTROL_TEST_URL",
    "ManagedSessionUpdateConformanceTest": "LONGO_MANAGED_SESSION_UPDATE_TEST_URL",
    "ManagedTurnPauseConformanceTest": "LONGO_MANAGED_TURN_PAUSE_TEST_URL",
    "ManagedResultConnectionConformanceTest": "LONGO_MANAGED_RESULT_CONNECTION_TEST_URL",
    "ManagedPublicationConformanceTest": "LONGO_MANAGED_TURN_PUBLICATION_TEST_URL",
    "ManagedSessionConnectionConformanceTest": "LONGO_MANAGED_CONNECTION_TEST_URL",
    "DurableAgentHostIsolationConformanceTest": "LONGO_DURABLE_HOST_ISOLATION_TEST_URL",
    "ManagedMainManagementConformanceTest": "LONGO_MANAGED_MAIN_TEST_URL",
}
REQUIRED.update({
    "AuthenticatedMaterialStorageConformanceTest": {
        "runtimeDocumentsRemainReadableWithoutStoringTheOriginalPrivateText": 1,
        "eightConcurrentReplaysRetainOneOriginalEnvelopeAndOnePlaintextIdentity": 1,
        "namespaceCannotMixFormatsEvenForDifferentDigestsOrByDirectSql": 1,
        "materialRequiresExplicitFormatAndRegisteredNamespace": 1,
        "schemaDomainAndAuthenticationAreCheckedBeforeReturningAnyBytes": 1,
        "keyRotationReadsOriginalEnvelopeAndNeverReencryptsAReplay": 1,
        "materialAndNamespaceClaimRollbackWithTheOwningTransaction": 1,
    },
    "ManagedObservationConformanceTest": {
        "realOutputPagesKeepTheirCutAndMissingCacheOrdinalsNeverSkipOrInventEmptyResults": 1,
        "snapshotPagesRemainFixedAcrossNewCommandsAndEventPagingCoversTheExactStoredPrefix": 1,
        "sustainedTurnReadsDoNotConsumeExplicitManifestCapacityOrCreatePerReadRows": 1,
        "pageAndCursorLifetimesCurrentPermissionViewAndCacheLossRemainDistinct": 1,
        "unauthenticatedFutureCursorAndMissingAuthorityPrefixCannotMasqueradeAsValidCoverage": 1,
        "nativeReviewBlocksUntilAuditedResolutionWhileOriginalCutsAndReceiptsSurviveReopen": 1,
        "automaticUnknownDoesNotPretendToNeedOperatorReview": 1,
    },
    "ManagedControlRecoveryConformanceTest": {
        "currentStableAuthorityDenialsDoNotStarveLaterControlsAndOriginalCommandsResumeOnSameRuns": 1,
    },
    "ManagedSessionUpdateConformanceTest": {
        "originalV1AndQueuedConfigurationsSurviveUpdatesAndANewApplication": 1,
        "revisionCompetitionQuotaAndSealingKeepOriginalReceiptsAndControlSlots": 1,
        "configurationHistorySqlCountDoesNotGrowWithItsOriginalRevision": 1,
        "configurationHistoryRejectsMissingRootsAndMalformedOriginalEvidence": 1,
    },
    "ManagedTurnPauseConformanceTest": {
        "queuedCausesKeepFifoAndReservedReleaseSlotsAcrossANewApplication": 1,
        "boundStateUsesNativeLeaseSettlementAndUserResumeCannotClearSystemOrStopping": 1,
        "lostNativeAckRecoversOriginalResultAndReceiptFromANewApplication": 1,
        "queuedExpiryClosesEveryExpiredTurnWithoutBindingOrChangingReceipts": 1,
    },
    "ManagedResultConnectionConformanceTest": {
        "originalSelectedResultsUseTheOneSourceConnection": 1,
        "conflictingOriginalResultRemainsRejectedWithoutAnotherConnection": 1,
    },
    "ManagedPublicationConformanceTest": {
        "earlyPublicationReleasesWriterWhileOldNativeEffectStillOwnsSettlement": 1,
        "oldProfileKeepsWriterUntilOriginalNativeSettlement": 1,
    },
    "DurableAgentHostIsolationConformanceTest": {
        "simultaneousHostsKeepOriginalEvidenceAndDestinationAfterTheOtherHostCloses": 1,
    },
    "ManagedMainManagementConformanceTest": {
        "namedMainUsesIndependentManagementAuthenticationAndReplaysTheOriginalPolicyReceipt": 1,
    },
    "CiJobToolConformanceTest": {
        "callbackBeforeSubmitReturnsSettlesOriginalEffect": 2,
        "lostSubmitResponseAndOfflineCallbackSurviveHostReopen": 2,
        "unconfirmedCancelAndLateSuccessSettleWithoutResumingRun": 2,
        "unavailableStatusQueryDoesNotBlockOriginalCancellation": 2,
    },
    "ManagedSessionConnectionConformanceTest": {
        "publishedHistoryTurnAndSnapshotUseTheOriginalConnection": 1,
    },
})

# Service shutdown must retain the original resources until actual delivery drains.
CLOSE_DRAIN_CLASS = "io.github.ohyusu.longo.service.ManagedCloseDrainPostgresTest"
CLOSE_DRAIN_REPORTS = Path("services/longo-service/target/surefire-reports")
CLOSE_DRAIN_DATABASES = ("LONGO_CLOSE_DRAIN_JDBC_URL", "LONGO_CLOSE_DRAIN_APPLICATION_JDBC_URL")
CLOSE_DRAIN_REQUIRED = {
    "closeDrainsActualMaterializationBeforeClosingItsAdmissionGate": 1,
    "timedOutCloseRetainsTheSameGenerationUntilItActuallyExits": 1,
    "interruptedCloseRetainsTheSameGenerationAndPreservesInterruption": 1,
    "applicationRetriesDeliveryDrainBeforeClosingItsOriginalHost": 1,
    "serviceRetriesTheSameApplicationAndRetainsProgressUntilConfirmed": 1,
    "mainOwnerRetainsBorrowedResourcesForAnActuallyBlockedDelivery": 1,
}

# Shared request identity is a prerequisite for lawful durable accounting and evidence replay.
SHARED_REQUEST_REQUIRED = {
    "io.github.ohyusu.longo.api.ExactTextDigestsTest": (Path("longo-api/target/surefire-reports"), {
        "wellFormedUnicodeKeepsHistoricalUtf8Digests": 1,
        "framedMalformedTextCannotMergeWithReplacementOrAdjacentFrames": 1,
        "allIsolatedSurrogatesRemainDistinctFromReplacementEscapesAndValidPairs": 1,
    }),
    "io.github.ohyusu.longo.api.AgentDefinitionNumericIdentityTest": (Path("longo-api/target/surefire-reports"), {
        "legalExtremeScalesRemainExactInActualAgentDefinitions": 1,
        "equalNumbersAcrossSupportedTypesShareOneIdentityWithoutLosingLargeIntegerPrecision": 1,
        "hugeExponentsAreHashedWithoutExpandingTheirPlainDecimalRepresentation": 1,
    }),
    "io.github.ohyusu.longo.api.model.ModelCallContextIdentityTest": (Path("longo-api/target/surefire-reports"), {
        "physicalAttemptsSeparateAcceptedUtf16TurnIdentities": 1,
        "ordinaryUnicodeRetainsHistoricalAttemptIdentityAndCallAuthority": 1,
    }),
    "io.github.ohyusu.longo.harness.HarnessRuntimeIdentityTextTest": (Path("longo-harness/target/surefire-reports"), {
        "compositionSeparatesExactProviderIdsAndRevisions": 1,
        "ordinaryUnicodeRetainsHistoricalCompositionDigest": 1,
    }),
    "io.github.ohyusu.longo.durable.business.BusinessOperationIdentityTest": (Path("integrations/compileflow/longo-durable/target/surefire-reports"), {
        "businessIntentAndResultDigestsSeparateExactFreeFormUnits": 1,
        "ordinaryUnicodeRetainsHistoricalBusinessIntentDigest": 1,
    }),
    "io.github.ohyusu.longo.api.ModelRequestProjectionTest": (Path("longo-api/target/surefire-reports"), {
        "nestedOptionsKeepTypesBoundariesOrderAndExactDecimalPrecision": 1,
        "rawInputsKeepKindWhitespaceAndEveryUtf16CodeUnit": 1,
        "resourcesRetainKindBytesMediaTypeNameLocatorExpiryAndProviderAuthority": 1,
        "orderedContentAndOptionalContinuationRemainDistinct": 1,
        "toolContractsAndFinalSchemasParticipateWithPresenceAndOrder": 1,
        "toolPayloadRetainsOrderedResourcesAndStructuredJson": 1,
    }),
    "io.github.ohyusu.longo.core.model.ModelRequestIdentityRegressionTest": (Path("longo-core/target/surefire-reports"), {
        "accountingRetainsItsModelAndPolicyAuthorityAroundSharedRequestSemantics": 1,
        "closedToolHistoryCanReadAndReplayAcceptedOutcomeWithoutDispatch": 1,
        "accountedRunnerCompletesLegalToolRound": 1,
    }),
    "io.github.ohyusu.longo.harness.step.CanonicalProviderRequestEvidenceTest": (Path("longo-harness/target/surefire-reports"), {
        "metadataCannotImpersonateAnAdditionalLegalMessage": 1,
        "exactToolResultAdmissionFactsRemainDistinct": 1,
    }),
    "io.github.ohyusu.longo.harness.step.StepDigestsTest": (Path("longo-harness/target/surefire-reports"), {
        "metadataCannotImpersonateAdditionalContextProvenance": 1,
        "acceptedUtf16ProvenanceDoesNotCollapseThroughReplacementEncoding": 1,
        "mapInsertionOrderIsCanonicalButContextAndDiagnosticOrderRemainExact": 1,
        "toolCompletionAndOptionalContextEvidenceRemainDistinct": 1,
        "frozenAccountingPolicyIsStepProvenanceWithoutReadingAcceptedOutcomes": 1,
    }),
}


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def verify_report(path, class_name, methods, not_before, *, allowed_skipped_methods=frozenset()):
    if not path.is_file() or path.stat().st_mtime < not_before:
        raise ValueError(f"missing or stale report: {path}")
    suite = ET.parse(path).getroot()
    if suite.tag != "testsuite" or suite.get("name") != class_name:
        raise ValueError(f"unexpected suite identity: {path}")
    cases = suite.findall("testcase")
    if int(suite.get("tests", "-1")) != len(cases) or not cases:
        raise ValueError(f"inconsistent or empty testcase count: {path}")
    for field in ("failures", "errors", "flakes"):
        if int(suite.get(field, "0")) != 0:
            raise ValueError(f"nonzero {field}: {path}")
    if any(next(suite.iter(tag), None) is not None for tag in
           ("failure", "error", "flakyFailure", "flakyError", "rerunFailure", "rerunError")):
        raise ValueError(f"failed, skipped or retried testcase: {path}")
    names = [case.get("name", "") for case in cases]
    if len(set(names)) != len(names) or any(case.get("classname") != class_name for case in cases):
        raise ValueError(f"duplicate or foreign testcase: {path}")
    skipped = [case.get("name", "") for case in cases if case.find("skipped") is not None]
    if any(not any(re.fullmatch(re.escape(method) + r"(?:\(\))?", name)
                   for method in allowed_skipped_methods) for name in skipped):
        raise ValueError(f"failed, skipped or retried testcase: {path}")
    if int(suite.get("skipped", "0")) != len(skipped) or len(list(suite.iter("skipped"))) != len(skipped):
        raise ValueError(f"inconsistent skipped testcase count: {path}")
    passed = [name for name in names if name not in skipped]
    for method, count in methods.items():
        found = [name for name in passed if re.fullmatch(re.escape(method) + r"(?:\([^)]*\))?(?:\[\d+\])?", name)]
        if len(found) != count:
            raise ValueError(f"{class_name}#{method}: expected {count} passed invocations, found {found}")
        if count > 1:
            indexes = {int(match.group(1)) for name in found if (match := re.search(r"\[(\d+)\]$", name))}
            if indexes != set(range(1, count + 1)):
                raise ValueError(f"incomplete parameter matrix: {class_name}#{method}")
    properties = {p.get("name"): p.get("value", "") for p in suite.findall("properties/property")}
    report = {"class": class_name, "tests": len(cases), "passedCases": sorted(passed),
              "xmlSha256": digest(path)}
    if skipped:
        report["skippedCases"] = sorted(skipped)
    return report, properties


LOCAL_SANDBOX_CLASS = "io.github.ohyusu.longo.code.execution.LocalSandboxCommandRunnerTest"
LOCAL_SANDBOX_REPORTS = Path("product/longo-code/target/surefire-reports")
LOCAL_SANDBOX_COMMON = {
    "javaCommandsUsePrivateTemporaryAndPreferenceDirectoriesThroughSandbox": 1,
    "permitsWorkspaceWritesWhileDenyingOutsideAndRepositoryMetadataWrites": 1,
    "deniesLoopbackNetworkForDescendants": 1,
    "deniesWritesThroughWorkspaceSymlinkToOutside": 1,
    "deniesRenamingOrReplacingProtectedMetadata": 2,
    "protectsWorktreeGitPointerFile": 1,
    "protectsMetadataSymlinkTargetInsideWorkspaceOrFailsBeforeDispatch": 2,
}
LOCAL_SANDBOX_PLATFORM_METHODS = {
    "Linux": "rejectsLinuxMetadataSymlinkCreatedAfterSandboxConstruction",
    "macOS": "failsBeforeDispatchWhenMacMetadataSymlinkCannotBeResolved",
}


def verify_local_sandbox(root, not_before, platform):
    if platform not in LOCAL_SANDBOX_PLATFORM_METHODS:
        raise ValueError(f"unsupported local sandbox platform: {platform}")
    methods = {**LOCAL_SANDBOX_COMMON, LOCAL_SANDBOX_PLATFORM_METHODS[platform]: 1}
    opposite = {method for target, method in LOCAL_SANDBOX_PLATFORM_METHODS.items() if target != platform}
    path = root / LOCAL_SANDBOX_REPORTS / ("TEST-" + LOCAL_SANDBOX_CLASS + ".xml")
    report, properties = verify_report(path, LOCAL_SANDBOX_CLASS, methods, not_before,
                                       allowed_skipped_methods=opposite)
    if any(re.fullmatch(re.escape(method) + r"(?:\(\))?", name)
           for method in opposite for name in report["passedCases"]):
        raise ValueError(f"opposite-platform sandbox method unexpectedly passed: {path}")
    operating_system = properties.get("os.name", "").lower()
    if not (operating_system == "linux" if platform == "Linux" else "mac" in operating_system):
        raise ValueError(f"local sandbox report does not match platform {platform}: {path}")
    if properties.get("longo.test.requireLocalSandbox") != "true":
        raise ValueError(f"local sandbox report did not require the native backend: {path}")
    return {"schema": "compileflow-agent-local-sandbox/v1", "platform": platform,
            "tests": report["tests"], "passed": len(report["passedCases"]), "failures": 0, "errors": 0,
            "skipped": len(report.get("skippedCases", [])), "reports": [report]}

NATIVE_ADMISSION_PLATFORMS = ("Linux", "macOS", "Windows")
NATIVE_ADMISSION_REPORTS = (
    ("longo-web", "io.github.ohyusu.longo.web.ProductProviderRuntimeTest", {
        "bothPacksLoadTogetherWithoutDuplicateFactories": 1,
        "streamsTextOnTheCombinedClasspath": 2,
        "explicitToolSchemasAndCallsRemainOwnedByCompileFlow": 2,
        "zhipuPreservesTerminalCacheEvidenceThroughItsProductHandle": 1,
        "explicitStructuredOutputDoesNotRequireSdkClassReflection": 2,
        "accountedDispatchNeverFollowsOrReplaysProviderRequest": 6,
    }),
    ("longo-product-host", "io.github.ohyusu.longo.producthost.ProductCredentialAppProtocolTest", {
        "unavailableLocalSandboxDoesNotCreateEmptyTasks": 1,
        "unavailableConfiguredOciRuntimeDoesNotCreateEmptyTasks": 2,
        "windowsPlanReadsWorkspaceWithoutCommandSandbox": 3,
        "windowsPlanRejectsForgedMutationWithoutCommandSandbox": 6,
        "planRunsReadWithoutASandboxAndRejectEffectsBeforeDispatch": 9,
        "customHostRunPolicyRejectsBeforeTaskAdmission": 4,
        "legacyProductHostPolicyHooksRequireMigrationBeforeAdmission": 8,
    }),
)


def verify_native_admission(root, not_before, platform):
    if platform not in NATIVE_ADMISSION_PLATFORMS:
        raise ValueError(f"unsupported native admission platform: {platform}")
    reports = []
    for module, class_name, methods in NATIVE_ADMISSION_REPORTS:
        path = root / "product" / module / "target/surefire-reports" / ("TEST-" + class_name + ".xml")
        report, properties = verify_report(path, class_name, methods, not_before)
        operating_system = properties.get("os.name", "").lower()
        matches_platform = (operating_system == "linux" if platform == "Linux" else
                            operating_system.startswith("mac") if platform == "macOS" else
                            operating_system.startswith("windows"))
        if not matches_platform:
            raise ValueError(f"native admission report does not match platform {platform}: {path}")
        if properties.get("java.specification.version") != "21":
            raise ValueError(f"native admission report did not run on JDK 21: {path}")
        if module == "longo-web" and properties.get("longo.test.productProviders") != "true":
            raise ValueError(f"native admission report did not enable Product Provider tests: {path}")
        reports.append(report)
    tests = sum(report["tests"] for report in reports)
    return {"schema": "longo-native-admission/v1", "platform": platform,
            "tests": tests, "passed": tests, "failures": 0, "errors": 0, "skipped": 0,
            "reports": reports}


SESSION_CLASS = "io.github.ohyusu.longo.session.postgres.PostgresSessionStoreIT"
SESSION_REPORTS = Path("sessions/longo-session-postgres/target/failsafe-reports")
SESSION_REQUIRED = {
    "roundTripsEveryMessageFieldAndIsolatesNamespaces": 1,
    "cursorKeepsOneSnapshotWhileConcurrentAppendsContinue": 1,
    "appendHotPathDoesNotQueryMessageIdentitiesOrReadPriorHistory": 1,
    "allowsExactlyOneConcurrentWriterAcrossStoreInstances": 1,
    "rejectsCapacityAndSequenceViolationsWithoutPartialMutation": 1,
    "rejectsDuplicateMessageIdentityWithoutPartialMutation": 1,
    "treatsCommitResponseLossAsUnknownAndResolvesByReload": 1,
    "treatsConnectionLossBeforeCommitAsUnknownAndResolvesByReload": 1,
    "readsOneRepeatableSnapshotWhileAnotherWriterCommits": 1,
    "failsClosedWhenHeaderAndEntriesDisagree": 1,
    "boundsRowLockWaitAndLeavesTheCommittedSessionUnchanged": 1,
    "boundsConnectionPoolWaitAndRecoversAfterCapacityReturns": 1,
    "roundTripsEveryCausalMessageFieldInOrder": 1,
    "cursorRemainsBoundWhileTheHeadAdvances": 1,
    "staleWriterFailsWithoutChangingCommittedTruth": 1,
    "malformedBatchIsRejectedAtomically": 1
}


def verify_session_store(root, not_before):
    path = root / SESSION_REPORTS / ("TEST-" + SESSION_CLASS + ".xml")
    report, properties = verify_report(path, SESSION_CLASS, SESSION_REQUIRED, not_before)
    if (properties.get("longo.test.postgres.allowClean") != "true"
            or not properties.get("longo.test.postgres.url", "").startswith("jdbc:postgresql:")
            or not properties.get("longo.test.postgres.database")):
        raise ValueError(f"Session integration report lacks its dedicated PostgreSQL configuration: {path}")
    return report


def verify(root, not_before):
    if not os.environ.get("LONGO_DURABLE_TEST_URL", "").startswith("jdbc:postgresql:"):
        raise ValueError("LONGO_DURABLE_TEST_URL must identify the actual PostgreSQL test database")
    application_url = os.environ.get("LONGO_DURABLE_APPLICATION_TEST_URL", "")
    if not application_url.startswith("jdbc:postgresql:"):
        raise ValueError("LONGO_DURABLE_APPLICATION_TEST_URL must identify the dedicated application execution database")
    application_target = application_url.split("?", 1)[0].rstrip("/")
    if any(application_target == os.environ.get(name, "").split("?", 1)[0].rstrip("/")
           for name in ("LONGO_DURABLE_TEST_URL", "LONGO_PROTOCOL_TEST_URL")):
        raise ValueError("application execution database must be separate from shared multi-scope contract databases")
    scoped_url = os.environ.get("LONGO_SCOPED_TEST_URL", "")
    if not scoped_url.startswith("jdbc:postgresql:"):
        raise ValueError("LONGO_SCOPED_TEST_URL must identify the dedicated scoped Host database")
    scoped_target = scoped_url.split("?", 1)[0].rstrip("/")
    if any(scoped_target == os.environ.get(name, "").split("?", 1)[0].rstrip("/")
           for name in ("LONGO_DURABLE_TEST_URL", "LONGO_PROTOCOL_TEST_URL", "LONGO_DURABLE_APPLICATION_TEST_URL")):
        raise ValueError("scoped Host database must be separate from application and shared contract databases")
    crash_url = os.environ.get("LONGO_ADMISSION_CRASH_TEST_URL", "")
    if not crash_url.startswith("jdbc:postgresql:"):
        raise ValueError("LONGO_ADMISSION_CRASH_TEST_URL must identify the dedicated admission crash database")
    crash_target = crash_url.split("?", 1)[0].rstrip("/")
    if any(crash_target == os.environ.get(name, "").split("?", 1)[0].rstrip("/")
           for name in ("LONGO_DURABLE_TEST_URL", "LONGO_PROTOCOL_TEST_URL", "LONGO_DURABLE_APPLICATION_TEST_URL",
                        "LONGO_SCOPED_TEST_URL")):
        raise ValueError("admission crash database must be separate from all other conformance databases")
    # New Managed suites own their original database facts; they cannot alias any
    # existing execution fixture or one another, even via a JDBC query suffix.
    occupied = {os.environ.get(name, "").split("?", 1)[0].rstrip("/")
                for name in ("LONGO_DURABLE_TEST_URL", "LONGO_PROTOCOL_TEST_URL",
                             "LONGO_DURABLE_APPLICATION_TEST_URL", "LONGO_SCOPED_TEST_URL",
                             "LONGO_ADMISSION_CRASH_TEST_URL", "LONGO_RECOVERY_ADMIN_URL")}
    for variable in (*MANAGED_DATABASE_CONTRACTS.values(), *CLOSE_DRAIN_DATABASES):
        url = os.environ.get(variable, "")
        if not url.startswith("jdbc:postgresql:"):
            raise ValueError(variable + " must identify its dedicated PostgreSQL conformance database")
        target = url.split("?", 1)[0].rstrip("/")
        if target in occupied:
            raise ValueError(variable + " must be separate from all other conformance databases")
        occupied.add(target)
    reports, artifacts = [], {}
    database_suites = [(PACKAGE + name, REPORTS, methods) for name, methods in REQUIRED.items()]
    database_suites.append((CLOSE_DRAIN_CLASS, CLOSE_DRAIN_REPORTS, CLOSE_DRAIN_REQUIRED))
    for class_name, directory, methods in database_suites:
        path = root / directory / ("TEST-" + class_name + ".xml")
        report, properties = verify_report(path, class_name, methods, not_before)
        reports.append(report)
        entries = properties.get("java.class.path", "").split(os.pathsep)
        jars = {Path(entry).resolve() for entry in entries
                if Path(entry).name.startswith("compileflow-") and Path(entry).name.endswith("-2.0.0-SNAPSHOT.jar")}
        if not {"compileflow-durable-runtime", "compileflow-durable-postgresql", "compileflow-tbbpm"}.issubset(
                {jar.name.removesuffix("-2.0.0-SNAPSHOT.jar") for jar in jars}):
            raise ValueError(f"missing paired upstream artifact identity in {path}")
        for jar in sorted(jars):
            value = digest(jar)
            if jar.name in artifacts and artifacts[jar.name] != value:
                raise ValueError(f"upstream artifact changed between suites: {jar.name}")
            artifacts[jar.name] = value
    reports.append(verify_session_store(root, not_before))
    database_tests = sum(report["tests"] for report in reports)
    for class_name, (directory, methods) in SHARED_REQUEST_REQUIRED.items():
        report, _ = verify_report(root / directory / ("TEST-" + class_name + ".xml"),
                                  class_name, methods, not_before)
        reports.append(report)
    return {"schema": "compileflow-agent-durable-conformance/v1", "database": "PostgreSQL",
            "tests": sum(report["tests"] for report in reports), "databaseTests": database_tests,
            "sharedRequestTests": sum(report["tests"] for report in reports) - database_tests,
            "failures": 0, "errors": 0, "skipped": 0,
            "upstreamArtifacts": dict(sorted(artifacts.items())), "reports": reports}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument("--reports-not-before", type=float, required=True)
    parser.add_argument("--output", type=Path, required=True)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--local-sandbox-platform", choices=tuple(LOCAL_SANDBOX_PLATFORM_METHODS))
    mode.add_argument("--native-admission-platform", choices=NATIVE_ADMISSION_PLATFORMS)
    args = parser.parse_args()
    try:
        if not (0 < args.reports_not_before < float("inf")):
            raise ValueError("reports-not-before must be a positive, finite build start")
        if args.local_sandbox_platform:
            result = verify_local_sandbox(args.root, args.reports_not_before, args.local_sandbox_platform)
        elif args.native_admission_platform:
            result = verify_native_admission(args.root, args.reports_not_before, args.native_admission_platform)
        else:
            result = verify(args.root, args.reports_not_before)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")
        if args.local_sandbox_platform:
            print(f"Local sandbox {args.local_sandbox_platform}: {result['passed']} passed, "
                  f"{result['skipped']} opposite-platform skips; {args.output}")
        elif args.native_admission_platform:
            print(f"Native admission {args.native_admission_platform}: {result['passed']} passed, no skips; {args.output}")
        else:
            print(f"Durable conformance: {result['databaseTests']} PostgreSQL and "
                  f"{result['sharedRequestTests']} shared request tests passed, no skips; {args.output}")
    except (ValueError, OSError, ET.ParseError) as failure:
        print(f"Durable conformance rejected: {failure}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
