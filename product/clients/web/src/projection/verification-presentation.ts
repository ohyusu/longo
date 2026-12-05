import type { VerificationView } from "@ohyusu/longo-app-client/projection";
import { createProductI18n, type ProductLocale } from "@/product/i18n/product-i18n";

/** Product language for Java-owned verification facts; no admission is decided here. */
export function verificationKindLabel(kind: string, locale: ProductLocale = "zh-CN"): string {
  const { t } = createProductI18n(locale);
  switch (kind) {
    case "MAVEN": return "Maven";
    case "MAVEN_COMPILE": return t("verification.kind.mavenCompile");
    case "GRADLE": return "Gradle";
    case "GRADLE_COMPILE": return t("verification.kind.gradleCompile");
    case "PROJECT_VERIFY_SCRIPT": return t("verification.kind.projectVerifyScript");
    case "NODE_TEST": return t("verification.kind.nodeTest");
    case "GIT_DIFF_CHECK": return t("verification.kind.gitDiffCheck");
    case "JAVA_COMPILE": return t("verification.kind.javaCompile");
    case "JAVASCRIPT_SYNTAX": return t("verification.kind.javascriptSyntax");
    case "TEST": return t("verification.kind.test");
    case "NONE": return t("verification.kind.none");
    case "UNKNOWN": return t("verification.kind.unknown");
    default: return kind.replaceAll("_", " ");
  }
}

/** Plain-language reason why a Java-observed check attempt was not admitted. */
export function verificationAttemptExplanation(
  reasonCode: string,
  authoritativeExplanation: string,
  locale: ProductLocale = "zh-CN",
): string {
  const { t } = createProductI18n(locale);
  switch (reasonCode) {
    case "VALIDATION_NOT_EXECUTED": return t("review.verification.reason.notExecuted");
    case "VALIDATION_TESTS_NOT_EXECUTED": return t("review.verification.reason.testsNotExecuted");
    case "VALIDATION_PARTIAL_TEST_SELECTION": return t("review.verification.reason.partialSelection");
    case "VALIDATION_FAILURE_IGNORED": return t("review.verification.reason.failureIgnored");
    case "AMBIGUOUS_VALIDATION_SCOPE": return t("review.verification.reason.ambiguousScope");
    case "AMBIGUOUS_VALIDATION_OPTIONS": return t("review.verification.reason.ambiguousOptions");
    case "VALIDATION_COMPILATION_EXCLUDED": return t("review.verification.reason.compilationExcluded");
    default: return authoritativeExplanation;
  }
}

export function verificationRelationLabel(
  relation: VerificationView["relation"],
  locale: ProductLocale = "zh-CN",
): string {
  const { t } = createProductI18n(locale);
  switch (relation) {
    case "CURRENT": return t("verification.relation.current");
    case "STALE": return t("verification.relation.stale");
    case "NONE": return t("verification.relation.none");
    case "UNKNOWN": return t("verification.relation.unknown");
  }
}

export function verificationStatusLabel(
  status: VerificationView["status"],
  locale: ProductLocale = "zh-CN",
): string {
  const { t } = createProductI18n(locale);
  switch (status) {
    case "passed": return t("verification.status.passed");
    case "failed": return t("verification.status.failed");
    case "unverified": return t("verification.status.unverified");
    case "partial": return t("verification.status.partial");
    case "running": return t("verification.status.running");
    case "idle": return t("verification.status.idle");
  }
}

/** Safe product copy when an older or malformed event has no stable reason code. */
export function verificationSummaryFallback(
  status: VerificationView["status"] | "running" | "passed" | "failed" | "unverified" | "partial",
  locale: ProductLocale = "zh-CN",
): string {
  const { t } = createProductI18n(locale);
  return t(`verification.summary.${status}`);
}

/**
 * Action-oriented status for primary product surfaces.
 *
 * `status`, `relation`, scope, and retained evidence remain separate Java-owned
 * facts. Users should not have to compose those internal admission dimensions
 * themselves just to learn what to do next.
 */
export function verificationProductStatusLabel(
  verification: VerificationView,
  locale: ProductLocale = "zh-CN",
): string {
  const { t } = createProductI18n(locale);
  if (verification.status === "running") return t("verification.product.running");
  // A no-change task has no delivery admission requirement, but checks may
  // still have run (for example while answering an investigation request).
  // Present their observed outcome without pretending they cover a change set
  // or asking the user to run checks that delivery does not require.
  if (!verification.required && verification.attempts.length > 0) {
    if (verification.status === "passed") return t("verification.product.passed");
    if (verification.status === "failed") return t("verification.product.failed");
    return t("verification.product.incomplete");
  }
  if (verification.relation === "STALE") return t("verification.product.recheck");
  if (verification.status === "passed"
    && verification.relation === "CURRENT"
    && verification.scopeComplete
    && verification.evidenceComplete) {
    return t("verification.product.passed");
  }
  switch (verification.status) {
    case "failed": return t("verification.product.failed");
    case "partial": return t("verification.product.moreChecks");
    case "unverified":
    case "idle": return t("verification.product.notChecked");
    case "passed": return t("verification.product.moreChecks");
  }
}

/** Localized product copy for stable Java delivery reason codes. */
export function deliverySummary(
  reasonCode: string,
  _authoritativeExplanation: string,
  locale: ProductLocale = "zh-CN",
): string {
  const { t } = createProductI18n(locale);
  switch (reasonCode) {
    case "code.answered":
      return t("delivery.answered");
    case "code.completed":
      return t("delivery.completed");
    case "code.verification-required":
      return t("delivery.verificationRequired");
    case "code.runtime-incomplete-with-changes":
      return t("delivery.runtimeIncompleteChanges");
    case "code.operation-outcome-unknown":
    case "operation.outcome-unknown":
      return t("delivery.operationUnknown");
    case "code.runtime-incomplete":
      return t("delivery.runtimeIncomplete");
    case "code.answer-evidence-incomplete":
      return t("delivery.answerEvidenceIncomplete");
    case "git.run-evidence-missing":
    case "git.run-not-deliverable":
    case "git.verification-evidence-invalid":
      return t("delivery.reason.verification");
    case "git.conflicts-present":
      return t("delivery.reason.conflicts");
    case "git.preview-stale":
    case "git.candidate-tree-mismatch":
    case "git.reviewed-workspace-changes-missing":
    case "git.workspace-drifted":
    case "git.ref-update-rejected":
      return t("delivery.reason.workspaceChanged");
    case "git.unreviewed-workspace-changes":
    case "git.preexisting-path-change":
      return t("delivery.reason.unreviewedChanges");
    case "git.identity-missing":
    case "git.identity-invalid":
      return t("delivery.reason.identity");
    case "git.too-many-files":
    case "git.file-too-large":
    case "git.path-not-display-safe":
    case "git.path-encoding-unsupported":
    case "git.path-invalid":
    case "git.unsupported-path-kind":
      return t("delivery.reason.unsupportedFiles");
    case "git.operation-in-progress":
      return t("delivery.reason.inProgress");
    case "git.branch-unavailable":
    case "git.head-unavailable":
    case "git.commit-object-failed":
    case "git.head-read-failed":
    case "git.head-read-ambiguous":
    case "git.head-read-invalid":
    case "git.status-failed":
    case "git.preview-storage-failed":
    case "git.preview-index-failed":
    case "git.preview-stage-failed":
    case "git.preview-tree-failed":
    case "git.preview-tree-invalid":
    case "git.preview-diff-failed":
    case "git.head-blob-failed":
    case "git.workspace-read-failed":
    case "git.output-invalid":
      return t("delivery.reason.repository");
    default:
      return t("delivery.reason.unknown");
  }
}
