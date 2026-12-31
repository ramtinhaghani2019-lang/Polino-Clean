#!/usr/bin/env python3
"""Fail closed unless the scoped real Android run produced every expected test."""
from __future__ import annotations

import argparse
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

# Exact method sets recorded from the accepted Stage132B R03 artifacts for
# both API26 and API35, plus reviewed isolated Stage133A/B/C1/C2/134 methods.
# A new/renamed test requires explicit review here too.
EXPECTED = {
    "ChequeDueDateSafetyAndroidTest": (
        "actualChequeCalendarPreservesRawDateAndCreatesOnlyReviewedReminder",
    ),
    "AccountSmsSenderLinkSafetyAndroidTest": (
        "physicalSenderLinkAndReviewedAccountDeleteAreAtomic",
    ),
    "GoalReviewedDeleteAndroidTest": (
        "actualGoalReviewedDeletePreservesIndependentNewerRow",
    ),
    "PhysicalObligationReviewedDeleteAndroidTest": (
        "physicalReviewedObligationDeleteRejectsStaleRollbackAndSyntheticPayments",
    ),
    "DebtReviewedDeleteAndroidTest": (
        "actualDebtOldCardDeletePreservesIndependentSettledRow",
    ),
    "InstallmentReviewedDeleteAndroidTest": (
        "actualInstallmentOldCardDeletePreservesIndependentPaidRow",
    ),
    "PhysicalReviewedTransactionDeleteAndroidTest": (
        "physicalReviewedTransactionDeleteRejectsStaleRollbackAndConcurrentEdit",
    ),
    "HomeReviewedTransactionDeleteAndroidTest": (
        "actualHomeReviewedTransactionDeletePreservesIndependentNewerRow",
    ),
    "HistoryReviewedTransactionDeleteAndroidTest": (
        "actualHistoryReviewedTransactionDeletePreservesIndependentNewerRow",
    ),
    "BudgetReviewedDeleteSafetyAndroidTest": (
        "actualReportsBudgetDeletePreservesIndependentNewerSameKey",
        "actualSmartBudgetDeletePreservesIndependentNewerSameKey",
        "physicalReviewedBudgetDeleteRejectsStaleRollbackAndConcurrentSave",
    ),
    "BudgetReviewedWriteSafetyAndroidTest": (
        "actualReportsBudgetRejectsIndependentSameKeyUpdateOrInsert",
        "actualSmartBudgetRejectsIndependentSameKeyUpdateOrInsert",
        "physicalReviewedBudgetWriteRejectsStaleRollbackAndConcurrentClaims",
    ),
    "BudgetRawAmountAndroidTest": (
        "actualReportsBudgetRejectsMalformedRawAndPreservesExistingOrNewRows",
        "actualSmartBudgetRejectsMalformedRawAndPreservesExistingOrNewRows",
    ),
    "FinancialRawAmountAndroidTest": (
        "actualTransactionEditRejectsMalformedRawAmountsAndPreservesLedger",
        "actualGoalCreateRejectsNegativeDecimalAndPreservesOptionalBlankControl",
        "actualGoalEditRejectsMalformedSavedAndTargetAmountsWithoutClearingOrRounding",
    ),
    "TransactionEditCopySafetyAndroidTest": (
        "actualHomeStaleEditKeepsAuthoritativeRowAndNoOrphan",
        "actualHistoryDuplicateRejectsIndependentlyDeletedSource",
        "actualNormalHomeEditAndHistoryCopyPreserveExactLedger",
        "actualHomeChangedAccountAndCategoryRequireExplicitReselection",
        "actualHistoricalOrphanChoicesNeverBootstrapInHomeOrHistory",
        "physicalReviewedTransactionEditCopyRejectStaleConflictRollbackAndConcurrentWrites",
    ),
    "RecurringMaterializationSafetyAndroidTest": (
        "actualLateMarkerFailureRollsBackThenFreshHomeDoesNotDuplicate",
        "actualNormalRecurringHomeAppliesEachDueMonthExactlyOnce",
        "physicalRecurringBatchRollbackConcurrentClaimsBoundedCalendarAndStaleReferences",
        "physicalExplicitDueDayKeepsEarlyLedgerAndMarkerExact",
        "physicalMultipleDueDaysSeparateAccountsAndRunCap",
        "actualHomeAndManagementExcludeNotYetDueRuleFromBalance",
        "actualMissingRecurringReferencesNeverBootstrapAndBlockBatch",
    ),
    "AccountWriterSafetyAndroidTest": (
        "actualNoMainDebtAndGoalNeverCreateOrphanRecords",
        "actualStaleAssetAndGuardedInstallmentKeepPhysicalV4Valid",
        "physicalReviewedAccountWritersRejectStaleRowsAndSerializeAgainstDeletion",
    ),
    "AccountDeletionSafetyAndroidTest": (
        "actualAccountDeletionDoesNotOrphanReferencesOrSilentlyMoveWithoutReview",
        "physicalAccountDeleteRollbackAndConcurrentReviewedSavePreserveExactRows",
    ),
    "AtomicPaymentTest": (
        "concurrentStalePaymentsAndRollbackPreserveRealRoomRows",
    ),
    "AutoBackupSafetyTest": (
        "privateV3AndLegacyDocumentsPreservePreviousFilesOnFailureAndRestoreExplicitly",
    ),
    "BackupImportUiTest": (
        "rejectsFutureFileWithoutMutatingWalletAndReusesStableLegacyIdentity",
    ),
    "BackupSafV4UiTest": (
        "realOpenDocumentPickerUsesStrictV4ClassifierAndSeparateScopes",
    ),
    "CompleteBackupV3RoomTest": (
        "isolatedDurableRoomRoundTripPreservesAllTablesFieldsAndLedger",
    ),
    "CompleteBackupV4ActiveRoomTest": (
        "physicalMigrationAndGuardedV4RoundTripRollback",
    ),
    "CompleteBackupV4PrototypeRoomTest": (
        "isolatedV24FullSeventeenTablesRoundTripDurablyWithoutActivatingV4",
    ),
    "ExactFinanceReadAndroidTest": (
        "physicalExactAggregateSnapshotsPreserveAllStoredRows",
        "actualReportsExactDisplayAndRealCsvXlsxPdfExports",
    ),
    "ManualEntrySafetyAndroidTest": (
        "actualQuickEntryRejectsUnselectedAndStaleReferencesAndRapidDoubleSave",
        "physicalReviewedEntryRejectsStaleAndConcurrentDuplicateWithoutOverwriting",
    ),
    "ExactFinanceWriteAndroidTest": (
        "actualInstallmentAndDongiInputsReviewAndSingleLedgerSave",
        "physicalExactWritesRejectOverflowStaleDuplicateAndPreserveUnrelatedRows",
    ),
    "LegacyLocalMigrationAndroidTest": (
        "actualStartupAndReportsDiscloseBlockedLegacyWhileCurrentLedgerLoads",
        "physicalLateRollbackStaleSourceMarkerFailureAndConcurrentLostFlagRetry",
        "physicalLegacyMigrationStrictIdentityConflictAndTombstonePreservation",
    ),
    "LegacySmsStartupPreservationTest": (
        "sameDayBankRowsSurviveActualStartupAndReopen",
    ),
    "PaymentUiTest": (
        "realManagementButtonsWriteOneLedgerEntryEach",
    ),
    "ReportsBackupSafetyUiTest": (
        "realReportsBackupRouteRejectsInvalidAndProtectedLegacyAndExportsV4",
    ),
    "SmsAtomicIngestionRoomTest": (
        "lateInsertAndExactCasFailuresRollbackThenFreshReviewSucceeds",
        "pendingReviewRejectsStaleProofRoutingHistoryAndNeverAttachesOldLedger",
        "physicalConcurrentProviderClaimsDistinctRowsAndV4Tombstones",
    ),
    "SmsIngestionCoordinatorAndroidTest": (
        "boundedPagedScanReportsCommittedCountsAndNeverTreatsFailureAsEmpty",
        "exactIdQueriesAndStrictLiveMultipartNeverCreateKeyOrGuessIdentity",
        "reviewRequeriesExactSourceAndLostKeyWithMetadataNeverRecreates",
    ),
    "SmsWorkflowUiTest": (
        "actualAddressOnlyDiscoveryReportsPartialAndDeniedWithoutLedgerMutation",
        "actualPendingReadTimeoutFailureRetryAndCloseDoNotHideCommittedDismissal",
        "actualSharedReviewDialogRequiresExplicitConfirmRequeriesAndContinues",
    ),
    "SmsProviderAdapterAndroidTest": (
        "actualAddressOnlyReadsAndExactProviderMultipartBindings",
        "actualProviderTypedReadFailuresAndBoundedContinuation",
        "disposableAndroidKeyStoreIdentityReopensAndLostKeyFailsClosed",
    ),
    "SmsProvenancePrototypeRoomTest": (
        "lateProvenanceFailureAndLedgerCollisionRollBackBothThenFreshRetry",
        "migrationPrototypeRejectsStaleInvalidAndHistoricalReviewThenPreservesTombstones",
        "physicalMigrationRetainsEveryOldEntityAndAddsNoInferredIdentity",
        "simultaneousLiveAndRescanClaimSamePhysicalIdentityOnceThenRetainDistinctRows",
    ),
    "StrictSmsFinancialAndroidTest": (
        "actualSharedDialogNonrepresentableAmountDisablesRecordAndRequiresDismissConfirm",
        "establishedControllerImmediateReturnAndRepeatedRealFirstOpens",
        "realProviderScanExactAmountsAndAmbiguousPendingNoWrongLedgerThenV4RoundTrip",
    ),
    "V3BackupUiTest": (
        "manualV3ExportAndTwoIndependentReviewsPreserveLocalData",
    ),
    "V3MergeRoomTest": (
        "budgetScopeConflictStaleAtomicRollbackAndSeparateReviewedRetry",
        "fullMergeAllTablesConcurrentStalePlanAndIdempotentRepeat",
        "primaryConflictReferenceStaleAndDeterministicRollbackNeverPartiallyWrite",
    ),
}
SUPPORTED_APIS = {26, 35}
PACKAGE = "com.polino.app.data"
DEVICE = "emulator-5554"
MAX_REPORT_BYTES = 16 * 1024 * 1024


class GateError(ValueError):
    """Missing, mismatched, or non-passing Android test evidence."""


def must(condition: bool, message: str) -> None:
    if not condition:
        raise GateError(message)


def verify_counters(node: ET.Element, expected: int, label: str) -> None:
    for key, value in (("tests", expected), ("failures", 0), ("errors", 0), ("skipped", 0)):
        raw = node.get(key)
        must(raw is not None and raw.isascii() and raw.isdecimal(),
             f"{label}: missing/invalid {key} counter")
        must(int(raw) == value, f"{label}: {key}={raw}, expected {value}")


def verify_report(api: int, scenario: str, reports: dict[str, bytes],
                  api_before: bytes | None, api_after: bytes | None) -> tuple[str, ...]:
    must(api in SUPPORTED_APIS, f"unsupported API {api}")
    must(scenario in EXPECTED, f"unreviewed scenario {scenario}")
    for label, marker in (("before", api_before), ("after", api_after)):
        must(marker is not None, f"missing actual device API marker ({label})")
        must(marker.strip() == str(api).encode("ascii"),
             f"actual device API does not equal matrix API {api} ({label})")

    # The matrix uses one emulator and one instrumentation class. A Gradle
    # success with no XML (observed when ADB disconnected) is NOT a test pass.
    must(len(reports) == 1, f"expected exactly 1 scoped TEST XML; found {len(reports)}")
    name, data = next(iter(reports.items()))
    must(0 < len(data) <= MAX_REPORT_BYTES, f"empty/oversized scoped XML: {name}")
    try:
        root = ET.fromstring(data)
    except ET.ParseError as exc:
        raise GateError(f"malformed scoped XML: {name}") from exc
    must(root.tag == "testsuites", "unexpected root element")
    expected_names = EXPECTED[scenario]
    must(len(set(expected_names)) == len(expected_names) and bool(expected_names),
         "internal expected methods must be nonempty and unique")
    verify_counters(root, len(expected_names), "testsuites")
    suites = list(root.iter("testsuite"))
    must(len(suites) == 1 and len(root.findall("testsuite")) == 1,
         f"expected exactly 1 direct scoped suite; found {len(suites)}")
    suite = suites[0]
    qualified_class = f"{PACKAGE}.{scenario}"
    must(suite.get("name") == qualified_class, f"unexpected suite class: {suite.get('name')}")
    verify_counters(suite, len(expected_names), "testsuite")
    devices = [p.get("value") for p in suite.findall("properties/property") if p.get("name") == "device"]
    must(devices == [DEVICE], f"expected one actual device {DEVICE}, found {devices}")
    cases = list(root.iter("testcase"))
    must(len(cases) == len(expected_names) and len(suite.findall("testcase")) == len(expected_names),
         f"expected {len(expected_names)} direct actual testcases; found {len(cases)}")
    actual_names = []
    for case in cases:
        must(case.get("classname") == qualified_class,
             f"unexpected testcase class: {case.get('classname')}")
        method = case.get("name")
        must(bool(method), "testcase has no method name")
        actual_names.append(method)
    must(len(set(actual_names)) == len(actual_names), "duplicate actual testcase names")
    missing = set(expected_names) - set(actual_names)
    unexpected = set(actual_names) - set(expected_names)
    must(not missing and not unexpected,
         f"test method mismatch: missing={sorted(missing)}, unexpected={sorted(unexpected)}")
    for tag in ("failure", "error", "skipped"):
        must(not list(root.iter(tag)), f"actual XML contains {tag}")
    return tuple(sorted(actual_names))


def load_reports(directory: Path) -> dict[str, bytes]:
    # Only TEST-*.xml files in Gradle's current scoped result directory are
    # candidates; stale or extra report files fail rather than being ignored.
    paths = sorted(directory.rglob("TEST-*.xml"))
    must(len(paths) == 1, f"expected exactly 1 scoped TEST XML; found {len(paths)}")
    report = paths[0]
    must(report.is_file() and 0 < report.stat().st_size <= MAX_REPORT_BYTES,
         f"empty/oversized scoped XML: {report.name}")
    return {str(report.relative_to(directory)): report.read_bytes()}


def load_marker(path: Path) -> bytes | None:
    if not path.is_file():
        return None
    must(0 < path.stat().st_size <= 64, f"invalid API marker size: {path.name}")
    return path.read_bytes()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--api", type=int, required=True)
    parser.add_argument("--scenario", required=True)
    parser.add_argument("--results", type=Path, required=True)
    parser.add_argument("--api-before", type=Path, required=True)
    parser.add_argument("--api-after", type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        methods = verify_report(args.api, args.scenario, load_reports(args.results),
                                load_marker(args.api_before), load_marker(args.api_after))
    except (GateError, OSError) as exc:
        print(f"Android test evidence rejected: {exc}", file=sys.stderr)
        return 1
    print(f"Verified real Android evidence: API {args.api}, {PACKAGE}.{args.scenario}, {len(methods)} methods")
    for method in methods:
        print(f"  PASS {method}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
