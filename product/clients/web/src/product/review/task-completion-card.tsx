import type {
  ChangeFileView,
  SessionView,
  TaskBriefView,
  VerificationView,
} from "@ohyusu/longo-app-client/projection";
import {
  Check,
  ChevronRight,
  CircleAlert,
  CircleX,
  FileCheck2,
  LoaderCircle,
  Target,
} from "lucide-react";
import { Button } from "@/foundation/ui/button";
import { cx } from "@/foundation/ui/cx";
import { useProductI18n } from "@/product/i18n/product-i18n";
import {
  verificationProductStatusLabel,
} from "@/projection/verification-presentation";
import {
  isInterruptedTaskOutcome,
  isWorkspaceChangeOutcome,
  taskCompletionCheckState,
  taskCompletionReadiness,
} from "./task-completion-readiness";

export { taskCompletionReadiness } from "./task-completion-readiness";
export type { TaskCompletionReadiness } from "./task-completion-readiness";

/**
 * Task-level result projected from Java-owned task facts.
 *
 * Final-response settlement, workspace changes, and checks remain separate:
 * this card never infers completion from an Assistant row or local run state.
 */
export function TaskCompletionCard({
  session,
  changes,
  verification,
  taskBrief,
  onOpenChanges,
  onOpenChecks,
  onPrepareDelivery,
  onRevertChanges,
  onRequestChecks,
  onResume,
  resumePending = false,
  pendingReviewFeedbackCount = 0,
  onOpenPendingReviewFeedback,
  compactActionLayout = "inline",
  compact = false,
  showOpenChanges = true,
}: {
  readonly session: SessionView | undefined;
  readonly changes: readonly ChangeFileView[];
  readonly verification: VerificationView;
  readonly taskBrief?: TaskBriefView;
  readonly onOpenChanges: () => void;
  readonly onOpenChecks: () => void;
  readonly onPrepareDelivery?: () => void;
  readonly onRevertChanges?: () => void;
  readonly onRequestChecks?: () => void;
  readonly onResume?: () => void;
  readonly resumePending?: boolean;
  readonly pendingReviewFeedbackCount?: number;
  readonly onOpenPendingReviewFeedback?: () => void;
  readonly compactActionLayout?: "inline" | "stacked";
  readonly compact?: boolean;
  /** Hide the shortcut when the surrounding Review surface already shows Changes. */
  readonly showOpenChanges?: boolean;
}) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const outcome = session?.taskOutcome;
  const interruptedWithChanges = changes.length > 0 && isInterruptedTaskOutcome(outcome);
  if (outcome !== "answered"
    && !isWorkspaceChangeOutcome(outcome) && !interruptedWithChanges) {
    return null;
  }

  const changesReady = isWorkspaceChangeOutcome(outcome) && outcome !== "delivered" && outcome !== "reverted";
  const delivered = outcome === "delivered";
  const reverted = outcome === "reverted";
  const reviewFeedbackPending = changesReady && pendingReviewFeedbackCount > 0;
  const readiness = taskCompletionReadiness(outcome, verification);
  const checkState = taskCompletionCheckState(outcome, verification);
  const presentationReadiness = interruptedWithChanges ? "interrupted" : readiness;
  const reviewableChanges = changesReady || delivered || reverted || interruptedWithChanges;
  const title = reviewFeedbackPending
    ? t("review.feedback.pendingTitle", { count: pendingReviewFeedbackCount })
    : interruptedWithChanges
      ? t(outcome === "unknown"
        ? "review.completion.interrupted.unknownTitle"
        : outcome === "failed"
          ? "review.completion.interrupted.failedTitle"
          : "review.completion.interrupted.title")
    : outcome === "answered"
    ? t("review.completion.answered.title")
    : delivered
        ? t("review.completion.delivered.title")
      : reverted
        ? t("review.completion.reverted.title")
      : checkState === "failed"
        ? t("review.completion.changesBlocked.title")
      : checkState === "running"
        ? t("review.completion.changesNeedChecks.runningTitle")
      : checkState === "stale"
        ? t("review.completion.changesNeedChecks.staleTitle")
      : checkState === "unverified"
        ? t("review.completion.changesNeedChecks.unverifiedTitle")
      : checkState === "incomplete"
        ? t("review.completion.changesNeedChecks.title")
        : t("review.completion.changesReady.title");
  const description = reviewFeedbackPending
    ? t("review.feedback.pendingDescription")
    : interruptedWithChanges
      ? t(outcome === "unknown"
        ? "review.completion.interrupted.unknownDescription"
        : "review.completion.interrupted.description")
    : outcome === "answered"
    ? t("review.completion.answered.description")
    : delivered
        ? t("review.completion.delivered.description")
      : reverted
        ? t("review.completion.reverted.description")
      : checkState === "failed"
        ? t("review.completion.changesBlocked.description")
      : checkState === "running"
        ? t("review.completion.changesNeedChecks.running")
      : checkState === "stale"
        ? t("review.completion.changesNeedChecks.stale")
      : checkState === "unverified"
        ? t("review.completion.changesNeedChecks.unverified")
      : checkState === "incomplete"
        ? t("review.completion.changesNeedChecks.description")
        : t("review.completion.changesReady.description");
  const Icon = interruptedWithChanges
    ? outcome === "failed" ? CircleX : CircleAlert
    : outcome === "answered"
    ? Check
    : delivered
        ? FileCheck2
      : reverted
        ? Check
      : checkState === "failed"
        ? CircleX
      : readiness === "needs-checks"
        ? CircleAlert
        : FileCheck2;
  const iconTone = interruptedWithChanges
    ? outcome === "failed"
      ? "bg-[color-mix(in_srgb,var(--danger)_14%,transparent)] text-[var(--danger)]"
      : "bg-[color-mix(in_srgb,var(--warning)_14%,transparent)] text-[var(--warning)]"
    : readiness === "blocked"
      ? "bg-[color-mix(in_srgb,var(--danger)_14%,transparent)] text-[var(--danger)]"
    : readiness === "needs-checks"
      ? "bg-[color-mix(in_srgb,var(--warning)_14%,transparent)] text-[var(--warning)]"
      : "bg-[color-mix(in_srgb,var(--success)_14%,transparent)] text-[var(--success)]";
  const totals = changes.reduce((value, change) => ({
    additions: value.additions + change.additions,
    deletions: value.deletions + change.deletions,
  }), { additions: 0, deletions: 0 });
  const lineCountsKnown = changes.every((change) => change.lineCountsKnown !== false);
  const changeSummary = lineCountsKnown
    ? t("timeline.filesKnown", {
        count: changes.length,
        additions: totals.additions,
        deletions: totals.deletions,
      })
    : t("timeline.filesUnknown", { count: changes.length });
  const checkSummary = t("review.completion.checks", {
    status: verificationProductStatusLabel(verification, i18n.locale),
  });
  const showRunResult = verification.status === "running"
    || verification.status === "passed"
    || verification.status === "failed"
    || verification.attempts.length > 0;
  const answeredWithChecks = outcome === "answered" && showRunResult;
  const showResultDetails = reviewableChanges || answeredWithChecks;
  const compactActions = (
    <>
      {reviewableChanges && showOpenChanges && (
        <Button size="sm" variant="secondary" onClick={onOpenChanges}>
          {t("review.completion.openChanges")}
        </Button>
      )}
      {interruptedWithChanges && onResume !== undefined && (
        <Button size="sm" variant="primary" onClick={onResume} disabled={resumePending}>
          {resumePending && <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />}
          {t(resumePending ? "timeline.recovery.status.running" : "timeline.createRecoverySession")}
        </Button>
      )}
      {answeredWithChecks && (
        <Button size="sm" variant="ghost" onClick={onOpenChecks}>
          {t("review.completion.openChecks")}
        </Button>
      )}
      {changesReady && readiness !== "ready"
        && verification.status !== "running"
        && onRequestChecks !== undefined && (
        <Button size="sm" variant="primary" onClick={onRequestChecks}>
          {t(readiness === "blocked"
            ? "review.completion.addressFailures"
            : "review.completion.requestChecks")}
        </Button>
      )}
      {reviewFeedbackPending && onOpenPendingReviewFeedback !== undefined && (
        <Button size="sm" variant="primary" onClick={onOpenPendingReviewFeedback}>
          {t("review.feedback.return")}
        </Button>
      )}
      {changesReady && onRevertChanges !== undefined && (
        <Button size="sm" variant="ghost" onClick={onRevertChanges}>{t("revert.action")}</Button>
      )}
      {changesReady && !reviewFeedbackPending
        && readiness === "ready" && onPrepareDelivery !== undefined && (
        <Button size="sm" variant="primary" onClick={onPrepareDelivery}>
          {t("delivery.action")}
        </Button>
      )}
      {delivered && onPrepareDelivery !== undefined && (
        <Button size="sm" variant="primary" onClick={onPrepareDelivery}>
          {t("delivery.continue")}
        </Button>
      )}
    </>
  );

  if (compact) {
    return (
      <section
        className="shrink-0 border-b border-[var(--border)]/60 px-5 py-3"
        aria-label={t("review.completion.label")}
        data-task-completion={outcome}
        data-completion-readiness={presentationReadiness}
        data-completion-presentation="compact"
        data-pending-review-feedback={pendingReviewFeedbackCount}
      >
        <div className="flex flex-wrap items-center gap-2.5">
          <span className={cx(
            "grid size-6 shrink-0 place-items-center rounded-full",
            iconTone,
          )}>
            <Icon className="size-3.5" aria-hidden="true" />
          </span>
          <span className="min-w-[min(12rem,100%)] flex-1 text-[0.8125rem] font-semibold" data-completion-title>{title}</span>
          {compactActionLayout === "inline" && (
            <div className="ml-auto flex max-w-full flex-wrap justify-end gap-1.5">{compactActions}</div>
          )}
        </div>
        {(reviewFeedbackPending || interruptedWithChanges) && (
          <p className="mb-0 mt-1.5 pl-8 text-[0.75rem] leading-5 text-[var(--muted-foreground)]">
            {description}
          </p>
        )}
        {showResultDetails && (
          <div className="mt-1.5 flex min-w-0 flex-wrap items-center gap-x-1.5 gap-y-0.5 pl-8 text-[0.75rem] text-[var(--muted-foreground)]">
            {reviewableChanges && <span>{changeSummary}</span>}
            {reviewableChanges && showRunResult && <span aria-hidden="true">·</span>}
            {showRunResult && <span data-completion-check-status={verification.status}>{checkSummary}</span>}
          </div>
        )}
        {taskBrief !== undefined && taskBrief.revision > 0 && taskBrief.objective.length > 0 && (
          <TaskGoalSummary taskBrief={taskBrief} />
        )}
        {compactActionLayout === "stacked" && (
          <div className="mt-2 flex flex-wrap justify-end gap-1.5 pl-8">
            {compactActions}
          </div>
        )}
      </section>
    );
  }

  return (
    <section
      className="mx-5 mt-4 shrink-0 rounded-[var(--radius-lg)] border border-[var(--border)]/70 bg-[var(--surface-raised)] px-4 py-3.5 shadow-[var(--shadow-2)]"
      aria-label={t("review.completion.label")}
      data-task-completion={outcome}
      data-completion-readiness={presentationReadiness}
      data-pending-review-feedback={pendingReviewFeedbackCount}
    >
      <div className="flex items-start gap-3">
        <span className={cx(
          "mt-0.5 grid size-7 shrink-0 place-items-center rounded-full",
          iconTone,
        )}>
          <Icon className="size-3.5" aria-hidden="true" />
        </span>
        <span className="min-w-0 flex-1">
          <span className="block text-[0.875rem] font-semibold tracking-[-0.01em]">{title}</span>
          <span className="mt-1 block text-[0.8125rem] leading-5 text-[var(--muted-foreground)]">{description}</span>
        </span>
      </div>
      {showResultDetails && (
        <div className="mt-2.5 flex flex-wrap items-center gap-2 pl-10">
          {reviewableChanges && (
            <span className="text-[0.75rem] font-medium text-[var(--muted-foreground)]">
              {changeSummary}
            </span>
          )}
          {showRunResult && <span
            className={cx(
              "rounded-[var(--radius-sm)] border px-1.5 py-0.5 text-xs font-medium",
              readiness === "ready"
                ? "border-[color-mix(in_srgb,var(--success)_30%,transparent)] bg-[color-mix(in_srgb,var(--success)_8%,transparent)] text-[var(--success)]"
                : readiness === "blocked"
                  ? "border-[color-mix(in_srgb,var(--danger)_30%,transparent)] bg-[color-mix(in_srgb,var(--danger)_8%,transparent)] text-[var(--danger)]"
                  : "border-[color-mix(in_srgb,var(--warning)_30%,transparent)] bg-[color-mix(in_srgb,var(--warning)_8%,transparent)] text-[var(--warning)]",
            )}
            data-completion-check-status={verification.status}
          >
            {checkSummary}
          </span>}
          <span className="min-w-0 flex-1" />
          {showRunResult && (
            <Button size="sm" variant="ghost" onClick={onOpenChecks}>
              {t("review.completion.openChecks")}
            </Button>
          )}
          {reviewableChanges && showOpenChanges && (
            <Button size="sm" variant="secondary" onClick={onOpenChanges}>
              {t("review.completion.openChanges")}
              <ChevronRight className="size-3.5" aria-hidden="true" />
            </Button>
          )}
          {interruptedWithChanges && onResume !== undefined && (
            <Button size="sm" variant="primary" onClick={onResume} disabled={resumePending}>
              {resumePending && <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />}
              {t(resumePending ? "timeline.recovery.status.running" : "timeline.createRecoverySession")}
            </Button>
          )}
          {changesReady && readiness !== "ready"
            && verification.status !== "running"
            && onRequestChecks !== undefined && (
            <Button size="sm" variant="primary" onClick={onRequestChecks}>
              {t(readiness === "blocked"
                ? "review.completion.addressFailures"
                : "review.completion.requestChecks")}
            </Button>
          )}
          {reviewFeedbackPending && onOpenPendingReviewFeedback !== undefined && (
            <Button size="sm" variant="primary" onClick={onOpenPendingReviewFeedback}>
              {t("review.feedback.return")}
            </Button>
          )}
          {changesReady && onRevertChanges !== undefined && (
            <Button size="sm" variant="ghost" onClick={onRevertChanges}>{t("revert.action")}</Button>
          )}
          {changesReady && !reviewFeedbackPending
            && readiness === "ready" && onPrepareDelivery !== undefined && (
            <Button size="sm" variant="primary" onClick={onPrepareDelivery}>
              {t("delivery.action")}
            </Button>
          )}
          {delivered && onPrepareDelivery !== undefined && (
            <Button size="sm" variant="primary" onClick={onPrepareDelivery}>
              {t("delivery.continue")}
            </Button>
          )}
        </div>
      )}
    </section>
  );
}

function TaskGoalSummary({ taskBrief }: { readonly taskBrief: TaskBriefView }) {
  const { t } = useProductI18n();
  const hasEvidenceBinding = taskBrief.successCriteria.some(
    (criterion) => criterion.evidenceBinding !== "NONE",
  );
  return (
    <details className="group mt-2 border-t border-[var(--border)]/50 pt-2 text-[0.75rem]" data-review-task-goal>
      <summary className="flex cursor-pointer list-none items-center gap-2 rounded-[var(--radius-sm)] py-1 pl-8 pr-1 outline-none hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]/50">
        <Target className="size-3.5 shrink-0 text-[var(--muted-foreground)]" aria-hidden="true" />
        <span className="shrink-0 font-medium text-[var(--foreground)]">{t("taskBrief.title")}</span>
        <span className="min-w-0 flex-1 truncate text-[var(--muted-foreground)]" title={taskBrief.objective}>
          {taskBrief.objective}
        </span>
        <span className="shrink-0 tabular-nums text-[var(--muted-foreground)]">
          {t("taskBrief.criteriaCount", { count: taskBrief.successCriteria.length })}
        </span>
        <ChevronRight className="size-3.5 shrink-0 text-[var(--muted-foreground)] transition-transform group-open:rotate-90" aria-hidden="true" />
      </summary>
      <div className="ml-8 mt-1 grid gap-3 rounded-[var(--radius)] bg-[var(--muted)]/55 px-3 py-2.5">
        <p className="m-0 text-[0.8125rem] font-medium leading-5 text-[var(--foreground)]">{taskBrief.objective}</p>
        {taskBrief.successCriteria.length > 0 && (
          <section aria-labelledby="review-goal-criteria">
            <h3 id="review-goal-criteria" className="m-0 text-xs font-medium text-[var(--muted-foreground)]">
              {t("taskBrief.successCriteria")}
            </h3>
            <ol className="mb-0 mt-1.5 space-y-1 pl-4 text-[0.75rem] leading-5">
              {taskBrief.successCriteria.map((criterion) => (
                <li key={criterion.id}>
                  <span>{criterion.text}</span>
                  <span
                    className={cx(
                      "whitespace-nowrap",
                      criterion.evidenceStatus === "VERIFIED"
                        ? "text-[var(--success)]"
                        : "text-[var(--muted-foreground)]",
                    )}
                    data-criterion-evidence-status={criterion.evidenceStatus.toLowerCase()}
                    title={criterion.evidenceStatus === "VERIFIED"
                      ? `${criterion.evidenceReasonCode} · ${criterion.evidenceRunId}`
                      : criterion.evidenceReasonCode}
                  >
                    {" · "}{t(criterion.evidenceStatus === "VERIFIED"
                      ? "taskBrief.criterion.verified"
                      : "taskBrief.criterion.unknown")}
                  </span>
                </li>
              ))}
            </ol>
            <p className="mb-0 mt-1.5 text-[0.75rem] leading-5 text-[var(--muted-foreground)]">
              {t(hasEvidenceBinding
                ? "taskBrief.criteria.boundEvidenceNotice"
                : "taskBrief.criteria.evidenceNotice")}
            </p>
          </section>
        )}
        {taskBrief.constraints.length > 0 && (
          <section aria-labelledby="review-goal-constraints">
            <h3 id="review-goal-constraints" className="m-0 text-xs font-medium text-[var(--muted-foreground)]">
              {t("taskBrief.constraints")}
            </h3>
            <ul className="mb-0 mt-1.5 space-y-1 pl-4 text-[0.75rem] leading-5">
              {taskBrief.constraints.map((constraint) => <li key={constraint.id}>{constraint.text}</li>)}
            </ul>
          </section>
        )}
      </div>
    </details>
  );
}
