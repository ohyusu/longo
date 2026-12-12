import type { ProjectionSnapshot, TimelineRow } from "@ohyusu/longo-app-client/projection";
import { AlertTriangle, CheckCircle2, CircleHelp, FileDiff, History, LoaderCircle, ShieldAlert } from "lucide-react";
import { type ReactNode } from "react";
import { Button } from "@/foundation/ui/button";
import { cx } from "@/foundation/ui/cx";
import { useProductI18n, type ProductI18n } from "@/product/i18n/product-i18n";
import { activeRunStatusCopyKey } from "@/product/task/active-run-presentation";
import { shouldShowContextCompactionNotice } from "@/product/task/context-handoff";
import { RunningActivityLabel } from "@/product/task/running-activity-label";
import {
  taskCompletionCheckState,
} from "@/product/review/task-completion-readiness";

/**
 * Owns the single contextual band above Composer. Authoritative interaction
 * components remain unchanged; this component only decides which product
 * concern deserves the user's attention now.
 */
export function ContextStatusRail({
  projection,
  approval,
  question,
  pendingInput,
  backgroundTask,
  reviewVisible = false,
  onOpenReview,
  onRequestChecks,
  onContinueDelivery,
  onReconcile,
  reconcilingRowId = "",
}: {
  readonly projection: ProjectionSnapshot;
  readonly approval: ReactNode;
  readonly question: ReactNode;
  readonly pendingInput: ReactNode;
  readonly backgroundTask?: BackgroundTaskNoticeProps;
  readonly reviewVisible?: boolean;
  readonly onOpenReview: (tab?: "changes" | "verification" | "evidence") => void;
  readonly onRequestChecks?: () => void;
  readonly onContinueDelivery?: () => void;
  readonly onReconcile?: (rowId: string) => void;
  readonly reconcilingRowId?: string;
  readonly onContinueFreshTask?: () => void;
}) {
  const i18n = useProductI18n();
  const selectedApprovalPending = projection.pendingApprovals.some(
    (candidate) => candidate.sessionId === projection.selectedSessionId,
  );
  const selectedQuestionPending = projection.pendingQuestions.some(
    (candidate) => candidate.sessionId === projection.selectedSessionId,
  );
  if (selectedApprovalPending) {
    // Approval is primary, but an already accepted steering/follow-up must
    // remain visible beside it. Hiding the input makes users wonder whether
    // their text was lost when the approval raced its receipt event.
    return (
      <>
        {approval}
        {projection.pendingInputs.length > 0 ? pendingInput : null}
      </>
    );
  }
  if (selectedQuestionPending) {
    return (
      <>
        {question}
        {projection.pendingInputs.length > 0 ? pendingInput : null}
      </>
    );
  }
  const activelyRunning = projection.phase === "running" || projection.phase === "cancelling";
  if (projection.pendingInputs.length > 0 && !activelyRunning) return pendingInput;

  const selectedSession = projection.sessions.find(
    (session) => session.id === projection.selectedSessionId,
  );
  const completionCheckState = taskCompletionCheckState(
    selectedSession?.taskOutcome,
    projection.verification,
  );
  const recovery = lastTimelineRow(projection.committedRows, (row) =>
    row.kind === "recovery" && row.status === "available" && row.prepareAvailable);
  const unknown = lastTimelineRow(projection.committedRows, (row) => row.kind === "unknown");
  const recoverCommittedTip = selectedSession?.continuation === "RECOVERY_REQUIRED"
    && onReconcile !== undefined;
  const blockingBackgroundTask = backgroundTask !== undefined
    && (backgroundTask.phase === "waiting-for-approval"
      || backgroundTask.phase === "waiting-for-question");

  // Review owns the selected task's terminal continuation. A blocking action
  // in another task still stays globally reachable instead of disappearing
  // behind the open Review workspace.
  if (reviewVisible && !activelyRunning) {
    return blockingBackgroundTask ? <BackgroundTaskNotice {...backgroundTask} /> : null;
  }

  if (!activelyRunning && recovery?.kind === "recovery"
    && recoverCommittedTip) {
    const outcomeUnknown = unknown?.kind === "unknown"
      && selectedSession?.taskOutcome === "unknown";
    return (
      <StatusAction
        tone={outcomeUnknown ? "unknown" : "warning"}
        icon={outcomeUnknown
          ? <AlertTriangle aria-hidden="true" />
          : <History aria-hidden="true" />}
        label={i18n.t(outcomeUnknown
          ? "context.unknown"
          : "timeline.recovery.requiredTitle")}
        action={i18n.t("timeline.createRecoverySession")}
        onClick={() => onReconcile?.(recovery.id)}
        busy={reconcilingRowId.length > 0}
        secondaryAction={i18n.t("context.inspect")}
        onSecondaryClick={() => onOpenReview("evidence")}
      />
    );
  }

  if (!activelyRunning && unknown?.kind === "unknown"
    && selectedSession?.taskOutcome === "unknown") {
    const canReconcile = unknown.reconcileAvailable && onReconcile !== undefined;
    return (
      <StatusAction
        tone="unknown"
        icon={<AlertTriangle aria-hidden="true" />}
        label={i18n.t("context.unknown")}
        action={i18n.t(canReconcile ? "timeline.createRecovery" : "context.inspect")}
        onClick={canReconcile
          ? () => onReconcile(unknown.id)
          : () => onOpenReview("evidence")}
        {...(canReconcile ? {
          busy: reconcilingRowId.length > 0,
          secondaryAction: i18n.t("context.inspect"),
          onSecondaryClick: () => onOpenReview("evidence"),
        } : {})}
      />
    );
  }

  // The selected task's unresolved outcome owns its local continuation. A
  // blocking interaction in another task remains the next global concern,
  // including while Review is open for an otherwise settled task.
  if (blockingBackgroundTask) {
    return <BackgroundTaskNotice {...backgroundTask} />;
  }

  if (selectedSession?.taskOutcome === "delivered") {
    return (
      <StatusAction
        tone="default"
        icon={<CheckCircle2 aria-hidden="true" />}
        label={i18n.t("review.completion.delivered.title")}
        action={i18n.t(onContinueDelivery === undefined
          ? "review.completion.openChanges" : "delivery.continue")}
        onClick={onContinueDelivery ?? (() => onOpenReview("changes"))}
        {...(onContinueDelivery === undefined ? {} : {
          secondaryAction: i18n.t("context.review"),
          onSecondaryClick: () => onOpenReview("changes"),
        })}
      />
    );
  }
  if (selectedSession?.taskOutcome === "reverted") {
    return (
      <StatusAction
        tone="default"
        icon={<CheckCircle2 aria-hidden="true" />}
        label={i18n.t("review.completion.reverted.title")}
        action={i18n.t("review.completion.openChanges")}
        onClick={() => onOpenReview("changes")}
      />
    );
  }

  if (projection.phase !== "running" && projection.phase !== "cancelling"
    && projection.changes.length > 0
    && completionCheckState === "failed") {
    return (
      <StatusAction
        tone="danger"
        icon={<FileDiff aria-hidden="true" />}
        label={i18n.t("context.checks.failed")}
        status={formatChanges(projection, i18n.t)}
        action={i18n.t(onRequestChecks === undefined
          ? "review.completion.openChecks"
          : "review.completion.addressFailures")}
        onClick={onRequestChecks ?? (() => onOpenReview("verification"))}
        secondaryAction={i18n.t("context.review")}
        onSecondaryClick={() => onOpenReview("changes")}
      />
    );
  }

  if (projection.phase !== "running" && projection.phase !== "cancelling"
    && projection.changes.length > 0
    && completionCheckState !== "ready") {
    return (
      <StatusAction
        tone="warning"
        icon={<CircleHelp aria-hidden="true" />}
        label={completionCheckLabel(completionCheckState, i18n)}
        status={formatChanges(projection, i18n.t)}
        action={i18n.t("review.completion.openChanges")}
        onClick={() => onOpenReview("changes")}
      />
    );
  }

  if (activelyRunning) {
    const visibleStreamingUpdate = projection.liveAssistant?.phase === "commentary"
      && projection.liveAssistant.streaming;
    if (projection.phase === "running" && visibleStreamingUpdate && !reviewVisible) {
      return projection.pendingInputs.length > 0 ? pendingInput : null;
    }
    const activity = activeRunActivity(projection, i18n);
    return (
      <>
        {projection.pendingInputs.length > 0 ? pendingInput : null}
        <div
          className="mx-auto mb-2 flex w-fit max-w-[min(46rem,calc(100%_-_2rem))] items-center gap-2 rounded-full border border-[var(--border)]/65 bg-[var(--surface-raised)] px-3 py-1.5 text-[0.75rem] shadow-[0_6px_22px_rgba(15,23,42,0.06)]"
          role="status"
          data-context-status="running"
          data-model-activity-phase={projection.modelActivity?.phase}
        >
          <LoaderCircle className="size-3.5 animate-spin text-[var(--brand)] motion-reduce:animate-none" aria-hidden="true" />
          <RunningActivityLabel
            label={i18n.t(activity.copyKey)}
            startedAt={activity.startedAt}
            {...(activity.lastProgressAt === undefined
              ? {}
              : { lastProgressAt: activity.lastProgressAt })}
            {...(activity.detail === undefined ? {} : { detail: activity.detail })}
            {...(activity.retryDelayMillis === undefined ? {} : { retryDelayMillis: activity.retryDelayMillis })}
            slowLabel={i18n.t("context.running.modelSlow")}
          />
          {projection.changes.length > 0 && (
            <span className="shrink-0 tabular-nums text-[var(--muted-foreground)]">
              {formatChanges(projection, i18n.t)}
            </span>
          )}
        </div>
      </>
    );
  }

  if (projection.changes.length > 0) {
    const completedChanges = selectedSession?.taskOutcome === "changes-ready"
      && completionCheckState === "ready";
    return (
      <StatusAction
        tone="default"
        icon={completedChanges
          ? <CheckCircle2 aria-hidden="true" />
          : <FileDiff aria-hidden="true" />}
        label={completedChanges
          ? i18n.t("review.completion.changesReady.title")
          : formatChanges(projection, i18n.t)}
        {...(completedChanges ? { status: formatChanges(projection, i18n.t) } : {})}
        action={i18n.t("context.review")}
        onClick={() => onOpenReview("changes")}
      />
    );
  }
  if (backgroundTask !== undefined) {
    return <BackgroundTaskNotice {...backgroundTask} />;
  }
  if (shouldShowContextCompactionNotice(projection)) {
    return (
      <div
        className="mx-auto mb-2 flex w-fit max-w-[min(46rem,calc(100%_-_2rem))] items-center gap-2 rounded-full border border-[var(--border)]/65 bg-[var(--surface-raised)] px-3 py-1.5 text-[0.75rem] text-[var(--muted-foreground)] shadow-[0_6px_22px_rgba(15,23,42,0.06)]"
        role="status"
        data-context-status="compaction"
      >
        <History className="size-3.5 shrink-0 text-[var(--brand)]" aria-hidden="true" />
        <span>{i18n.t("context.compaction.pending")}</span>
      </div>
    );
  }
  return null;
}

function completionCheckLabel(
  state: ReturnType<typeof taskCompletionCheckState>,
  i18n: ProductI18n,
): string {
  switch (state) {
    case "ready": return i18n.t("review.completion.changesReady.title");
    case "failed": return i18n.t("review.completion.changesBlocked.title");
    case "running": return i18n.t("review.completion.changesNeedChecks.runningTitle");
    case "stale": return i18n.t("review.completion.changesNeedChecks.staleTitle");
    case "unverified": return i18n.t("review.completion.changesNeedChecks.unverifiedTitle");
    case "incomplete": return i18n.t("review.completion.changesNeedChecks.title");
  }
}

function activeRunActivity(projection: ProjectionSnapshot, i18n: ProductI18n): {
  readonly copyKey:
    | "context.running"
    | "session.phase.cancelling"
    | "context.running.waitingModel"
    | "context.running.reasoning"
    | "context.running.finalizing"
    | "context.running.retryBackoff"
    | "context.running.rateLimited"
    | "context.running.retryAttempt"
    | "context.running.read"
    | "context.running.search"
    | "context.running.list";
  readonly startedAt: string;
  readonly lastProgressAt?: string;
  readonly detail?: string;
  readonly retryDelayMillis?: number;
} {
  if (projection.phase === "cancelling") {
    return { copyKey: "session.phase.cancelling", startedAt: projection.modelActivity?.startedAt ?? "" };
  }
  if (projection.modelActivity !== undefined) {
    const firstRunRow = projection.committedRows.find(
      (row) => row.runId === projection.modelActivity?.runId,
    );
    const startedAt = Number.isFinite(Date.parse(projection.modelActivity.startedAt))
      ? projection.modelActivity.startedAt
      : firstRunRow?.occurredAt ?? "";
    const lastProgressAt = Number.isFinite(Date.parse(projection.modelActivity.lastProgressAt))
      ? projection.modelActivity.lastProgressAt
      : startedAt;
    const retrying = projection.modelActivity.phase === "retrying";
    const retryAttempt = projection.modelActivity.retryAttempt;
    const retryMaxAttempts = projection.modelActivity.retryMaxAttempts;
    return {
      copyKey: activeRunStatusCopyKey(projection),
      startedAt,
      lastProgressAt,
      ...(retrying && projection.modelActivity.retryPhase === "backoff"
        && projection.modelActivity.retryDelayMillis !== undefined
        ? { retryDelayMillis: projection.modelActivity.retryDelayMillis } : {}),
      ...(retrying && retryAttempt !== undefined && retryMaxAttempts !== undefined
        ? { detail: i18n.t("context.running.retryAttemptDetail", {
            attempt: retryAttempt,
            maxAttempts: retryMaxAttempts,
          }) }
        : {}),
    };
  }
  const active = [...projection.committedRows].reverse().find(
    (row): row is Extract<TimelineRow, { kind: "work-group" }> =>
      row.kind === "work-group" && row.status === "active",
  );
  const operation = [...(active?.operations ?? [])].reverse().find(
    (candidate) => candidate.status === "active",
  );
  const copyKey = operation?.kind === "read"
    ? "context.running.read" as const
    : operation?.kind === "search"
      ? "context.running.search" as const
      : operation?.kind === "list"
        ? "context.running.list" as const
        : "context.running" as const;
  if (active === undefined) return { copyKey, startedAt: "" };
  const firstRunRow = projection.committedRows.find((row) => row.runId === active.runId);
  return {
    copyKey,
    startedAt: firstRunRow?.occurredAt ?? active.occurredAt,
    ...(operation?.primaryPath.length ? { detail: operation.primaryPath } : {}),
  };
}

function lastTimelineRow(
  rows: readonly TimelineRow[],
  predicate: (row: TimelineRow) => boolean,
): TimelineRow | undefined {
  for (let index = rows.length - 1; index >= 0; index--) {
    const row = rows[index];
    if (row !== undefined && predicate(row)) return row;
  }
  return undefined;
}

export interface BackgroundTaskNoticeProps {
  readonly title: string;
  readonly phase: "running" | "cancelling" | "waiting-for-approval" | "waiting-for-question";
  readonly onOpen: () => void;
}

/**
 * A detached Run is globally important, but its interaction card must not be
 * rendered as if it belonged to the task currently being inspected.
 */
export function BackgroundTaskNotice({ title, phase, onOpen }: BackgroundTaskNoticeProps) {
  const i18n = useProductI18n();
  const waitingForApproval = phase === "waiting-for-approval";
  const waitingForQuestion = phase === "waiting-for-question";
  return (
    <StatusAction
      tone={waitingForApproval || waitingForQuestion ? "warning" : "default"}
      icon={waitingForApproval
        ? <ShieldAlert aria-hidden="true" />
        : waitingForQuestion
          ? <CircleHelp aria-hidden="true" />
          : <LoaderCircle aria-hidden="true" className="animate-spin motion-reduce:animate-none" />}
      label={i18n.t(
        waitingForApproval
          ? "composer.backgroundTask.approval"
          : waitingForQuestion
            ? "composer.backgroundTask.question"
            : "composer.backgroundTask",
        { title },
      )}
      action={i18n.t("composer.backgroundTask.openExact")}
      onClick={onOpen}
    />
  );
}

function StatusAction({
  tone,
  icon,
  label,
  status,
  action,
  onClick,
  secondaryAction,
  onSecondaryClick,
  busy = false,
}: {
  readonly tone: "default" | "warning" | "danger" | "unknown";
  readonly icon: ReactNode;
  readonly label: string;
  readonly status?: string;
  readonly action: string;
  readonly onClick: () => void;
  readonly secondaryAction?: string;
  readonly onSecondaryClick?: () => void;
  readonly busy?: boolean;
}) {
  const i18n = useProductI18n();
  return (
    <div
      className={cx(
        "mx-auto mb-2 flex w-fit max-w-[min(46rem,calc(100%_-_2rem))] items-center gap-2 rounded-full border bg-[var(--surface-raised)] py-1 pl-3 pr-1 text-[0.75rem] shadow-[0_6px_22px_rgba(15,23,42,0.06)]",
        tone === "default" && "border-[var(--border)]/65",
        tone === "warning" && "border-[color-mix(in_srgb,var(--warning)_28%,var(--border))]",
        tone === "danger" && "border-[color-mix(in_srgb,var(--danger)_28%,var(--border))]",
        tone === "unknown" && "border-[color-mix(in_srgb,var(--unknown)_28%,var(--border))]",
      )}
      role="status"
      data-context-status={tone}
    >
      <span className={cx(
        "[&>svg]:size-3.5",
        tone === "warning" && "text-[var(--warning)]",
        tone === "danger" && "text-[var(--danger)]",
        tone === "unknown" && "text-[var(--unknown)]",
        tone === "default" && "text-[var(--muted-foreground)]",
      )}>
        {icon}
      </span>
      <span className="min-w-0 flex-1 truncate font-medium">{label}</span>
      {status !== undefined && (
        <span className={cx(
          "shrink-0 border-l border-[var(--border)]/60 pl-2 font-medium tabular-nums",
          tone === "warning" && "text-[var(--warning)]",
          tone === "danger" && "text-[var(--danger)]",
        )}>
          {status}
        </span>
      )}
      <Button variant={secondaryAction === undefined ? "ghost" : "secondary"} size="sm" onClick={onClick} disabled={busy}>
        {busy && <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />}
        {busy ? i18n.t("timeline.recovery.status.running") : action}
      </Button>
      {secondaryAction !== undefined && onSecondaryClick !== undefined && (
        <Button variant="ghost" size="sm" onClick={onSecondaryClick} disabled={busy}>{secondaryAction}</Button>
      )}
    </div>
  );
}

function sumChanges(projection: ProjectionSnapshot, field: "additions" | "deletions") {
  return projection.changes.reduce((total, change) => total + change[field], 0);
}

function formatChanges(
  projection: ProjectionSnapshot,
  translate: (key: "context.changes" | "review.fileCount" | "review.lineCountsUnknown", values: Record<string, string | number>) => string,
) {
  if (projection.changes.some((change) => change.lineCountsKnown === false)) {
    return translate("review.fileCount", { count: projection.changes.length }) + " · " + translate("review.lineCountsUnknown", {});
  }
  return translate("context.changes", {
    count: projection.changes.length,
    additions: sumChanges(projection, "additions"),
    deletions: sumChanges(projection, "deletions"),
  });
}
