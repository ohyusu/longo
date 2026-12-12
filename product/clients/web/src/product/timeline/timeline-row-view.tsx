import type { ArtifactRef, TimelineRow, ToolProgressView } from "@ohyusu/longo-app-client/projection";
import {
  AlertTriangle,
  Bot,
  Check,
  ChevronDown,
  ChevronRight,
  CircleHelp,
  Copy,
  FileDiff,
  FileSearch,
  GitFork,
  History,
  LoaderCircle,
  MessageSquare,
  Paperclip,
  ShieldAlert,
  TerminalSquare,
  X,
} from "lucide-react";
import { memo, useCallback, useEffect, useRef, useState } from "react";
import { useProjection } from "@/projection/react/projection-context";
import { formatDurationMillis } from "@/product/task/running-activity-label";
import { MarkdownView } from "@/foundation/markdown/markdown-view";
import { cx } from "@/foundation/ui/cx";
import { Button } from "@/foundation/ui/button";
import { ApprovalSettlementDetails } from "@/product/approval/approval-call-details";
import { approvalTargetLabel } from "@/product/approval/approval-presentation";
import {
  approvalDecisionReason,
  approvalRequestTitle,
  approvalSummary,
} from "@/product/approval/approval-presentation";
import {
  projectionCopy,
  useProductI18n,
  type ProductI18n,
} from "@/product/i18n/product-i18n";
import {
  deliverySummary,
  verificationStatusLabel,
  verificationSummaryFallback,
} from "@/projection/verification-presentation";
import type { ProductProvider } from "@ohyusu/longo-app-client/platform";

interface TimelineRowProps {
  readonly row: TimelineRow;
  readonly diagnostics?: boolean;
  readonly onBranchFromVersion?: (sessionId: string, sourceVersion: number) => Promise<boolean>;
  readonly onOpenReview?: (path?: string) => void;
  readonly onOpenOutput?: (artifacts: readonly ArtifactRef[]) => void;
  readonly onOpenProviderSettings?: (provider?: ProductProvider) => void;
  readonly compactProgress?: boolean;
}

export const TimelineRowView = memo(function TimelineRowView({
  live = false, ...props
}: TimelineRowProps & { readonly live?: boolean }) {
  return live ? <LiveAssistantRow {...props} /> : <TimelineRowContent {...props} />;
});

// Subscribe where the volatile text is painted. Committed history, progress
// grouping and virtual measurements stay stable as more chunks arrive.
function LiveAssistantRow(props: TimelineRowProps) {
  const live = useProjection().liveAssistant;
  const row = live !== undefined && live.id === props.row.id && live.runId === props.row.runId
    && live.sessionId === props.row.sessionId ? live : props.row;
  return <TimelineRowContent {...props} row={row} />;
}

function TimelineRowContent({
  row,
  diagnostics = false,
  onBranchFromVersion,
  onOpenReview,
  onOpenOutput,
  onOpenProviderSettings,
  compactProgress = false,
}: TimelineRowProps) {
  const i18n = useProductI18n();
  switch (row.kind) {
    case "user-prompt":
      return (
        <article
          className="group relative ml-auto w-fit max-w-[78%] break-words rounded-[1rem] rounded-br-[0.375rem] bg-[var(--message-surface)] px-4 py-3 pr-11 shadow-[var(--shadow-1)]"
          data-timeline-user
        >
          <span className="sr-only">{i18n.t("timeline.you")}</span>
          <p className="m-0 whitespace-pre-wrap text-[0.9375rem] leading-[1.65]">{row.text}</p>
          {((row.references?.length ?? 0) > 0 || (row.attachments?.length ?? 0) > 0
            || row.structuredInputTruncated === true) && (
            <div className="mt-2 flex flex-wrap gap-1.5" data-structured-user-input>
              {row.references?.map((reference, index) => (
                <span
                  key={`${reference.type}:${reference.label}:${index}`}
                  className="inline-flex max-w-full items-center gap-1 rounded-md bg-[var(--background)]/72 px-2 py-1 text-[0.75rem] leading-4 text-[var(--muted-foreground)]"
                  title={reference.label}
                >
                  <FileSearch className="size-3 shrink-0" aria-hidden="true" />
                  <span className="truncate">{reference.label}</span>
                </span>
              ))}
              {row.attachments?.map((attachment, index) => (
                <span
                  key={`${attachment.kind}:${attachment.label}:${index}`}
                  className="inline-flex max-w-full items-center gap-1 rounded-md bg-[var(--background)]/72 px-2 py-1 text-[0.75rem] leading-4 text-[var(--muted-foreground)]"
                  title={attachment.label}
                >
                  <Paperclip className="size-3 shrink-0" aria-hidden="true" />
                  <span className="truncate">{attachment.label}</span>
                </span>
              ))}
              {row.structuredInputTruncated === true && (
                <span
                  className="inline-flex items-center rounded-md bg-[var(--background)]/72 px-2 py-1 text-[0.75rem] leading-4 text-[var(--muted-foreground)]"
                  title={i18n.t("timeline.structuredInputTruncated")}
                  aria-label={i18n.t("timeline.structuredInputTruncated")}
                >
                  …
                </span>
              )}
            </div>
          )}
          <TimelineCopyAction value={row.text} label={i18n.t("timeline.copyPrompt")} />
        </article>
      );
    case "assistant":
      if (row.phase === "commentary") {
        return (
          <article
            className={cx(
              "group flex min-w-0 items-start",
              compactProgress ? "gap-0 px-1 py-2" : "gap-2.5 px-2 py-2.5",
            )}
            data-timeline-commentary
          >
            {!compactProgress && (
              <span className="mt-0.5 grid size-5 shrink-0 place-items-center rounded-full bg-[var(--surface-subtle)] text-[var(--muted-foreground)]">
                <Bot className="size-3.5" aria-hidden="true" />
              </span>
            )}
            <div className="min-w-0 flex-1">
              {row.id.startsWith("assistant:unverified-draft:")
                ? <strong className="text-sm text-[var(--warning)]">{i18n.t("timeline.withdrawnDraft")}</strong>
                : <span className="sr-only">{i18n.t("timeline.progressUpdate")}</span>}
              <MarkdownView
                markdown={row.markdown}
                streaming={row.streaming}
                className="text-sm leading-6 text-[var(--foreground)]"
              />
            </div>
          </article>
        );
      }
      return (
        <article className={cx(
          "group relative px-1 py-4",
          onBranchFromVersion !== undefined && row.sessionVersion !== undefined ? "pr-[4.75rem]" : "pr-10",
        )}>
          <span className="sr-only">{row.streaming ? i18n.t("timeline.agentStreaming") : i18n.t("timeline.agent")}</span>
          <MarkdownView markdown={row.markdown} streaming={row.streaming} className="text-[0.9375rem] leading-[1.7] text-[var(--foreground)]/92" />
          {!row.streaming && (
            <>
              {onBranchFromVersion !== undefined && row.sessionVersion !== undefined && (
                <TimelineBranchAction
                  sessionId={row.sessionId}
                  sourceVersion={row.sessionVersion}
                  onBranch={onBranchFromVersion}
                />
              )}
              <TimelineCopyAction value={row.markdown} label={i18n.t("timeline.copyResponse")} />
            </>
          )}
        </article>
      );
    case "work-group":
      return <WorkGroup
        row={row}
        diagnostics={diagnostics}
        {...(onOpenReview === undefined ? {} : { onOpenReview })}
        {...(onOpenOutput === undefined ? {} : { onOpenOutput })}
      />;
    case "change": {
      const state = changeState(row.status, i18n);
      const fileSummary = row.lineCountsKnown === false
        ? i18n.t("timeline.filesUnknown", { count: row.files })
        : i18n.t("timeline.filesKnown", {
          count: row.files,
          additions: row.additions,
          deletions: row.deletions,
        });
      const summary = state.label.length === 0
        ? fileSummary
        : `${state.label} · ${fileSummary}`;
      return (
        <EventCard tone={state.tone === "positive" ? "default" : state.tone} quiet={state.tone === "positive"}>
          <details className="group/change" data-change-summary>
            <summary className="cursor-pointer list-none rounded-[var(--radius-sm)] outline-none focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55">
              <span className="flex min-w-0 items-center gap-2.5 text-[0.75rem] leading-5 text-[var(--muted-foreground)]">
                <span className="grid size-5 shrink-0 place-items-center text-[var(--muted-foreground)] [&>svg]:size-3.5">{state.icon}</span>
                <span className="text-[0.8125rem] font-semibold text-[var(--foreground)]">{i18n.t("timeline.change")}</span>
                <span className="ml-auto truncate tabular-nums">{summary}</span>
                <ChevronRight className="size-3.5 shrink-0 transition-transform group-open/change:rotate-90" aria-hidden="true" />
              </span>
            </summary>
            <div className="ml-7 mt-2 grid gap-0.5 border-l border-[var(--border)]/55 pl-3">
              {row.paths.map((path) => <PathLine key={path} path={path} status={row.status} />)}
              {row.lineCountsKnown === false && (
                <p className="mb-0 mt-1 text-[0.75rem] leading-5 text-[var(--muted-foreground)]">
                  {i18n.t("timeline.lineCountsUnavailable")}
                </p>
              )}
            </div>
          </details>
        </EventCard>
      );
    }
    case "command":
      return (
        <EventCard tone={row.status === "failed"
          ? "danger"
          : row.status === "unknown"
            ? "unknown"
            : row.status === "passed"
              ? "positive"
              : "default"} quiet={row.status === "passed"}>
          <RowLabel
            icon={<TerminalSquare />}
            label={i18n.t("timeline.run")}
            value={row.durationMs === undefined
              ? operationStatusLabel(i18n, row.status)
              : `${formatDurationMillis(i18n, row.durationMs)} · ${operationStatusLabel(i18n, row.status)}`}
          />
          <div className="group relative mt-2">
            <code className="block overflow-x-auto rounded-[var(--radius-sm)] bg-[var(--muted)]/62 px-2.5 py-1.5 pr-10 font-[var(--font-mono)] text-[0.78125rem] leading-5 text-[var(--foreground)]">{row.command}</code>
            <TimelineCopyAction value={row.command} label={i18n.t("timeline.copyCommand")} />
          </div>
          <p className="mb-0 mt-1.5 text-[0.78125rem] leading-5 text-[var(--muted-foreground)]">{projectionCopy(i18n, row.summaryCopy, row.summary)}</p>
          {onOpenOutput !== undefined && row.artifacts.length > 0 && (
            <button
              type="button"
              className="mt-1.5 rounded-[var(--radius-sm)] px-1.5 py-0.5 text-[0.75rem] font-medium text-[var(--primary)] outline-none transition-colors hover:bg-[var(--accent)] hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]"
              onClick={() => onOpenOutput(row.artifacts)}
            >
              {i18n.t("timeline.command.openRunOutput")}
            </button>
          )}
        </EventCard>
      );
    case "approval":
      if (row.status === "pending") {
        return (
          <EventCard tone="warning" compact>
            <RowLabel
              icon={<ShieldAlert />}
              label={approvalRequestTitle(row, i18n)}
              value={i18n.t("timeline.approvalDock")}
            />
          </EventCard>
        );
      }
      const operationState = governedOperationState(row, i18n);
      const settlementSummary = settledApprovalSummary(row, i18n, diagnostics);
      return (
        <EventCard tone={operationState.tone} compact>
          <RowLabel
            icon={operationState.icon}
            label={governedOperationLabel(row, i18n)}
            value={operationState.label}
          />
          {settlementSummary.length > 0 && (
            <p className="mb-0 mt-1.5 truncate text-[0.75rem] text-[var(--muted-foreground)]">
              {settlementSummary}
            </p>
          )}
          {row.progress !== undefined && row.executionStatus === "running" && (
            <CommandProgress progress={row.progress} />
          )}
          {row.progress !== undefined
            && (row.executionStatus === "succeeded"
              || row.executionStatus === "failed"
              || row.executionStatus === "unknown") && (
            <CommandOutputPreview
              progress={row.progress}
              {...(onOpenOutput === undefined || (row.artifactRefs?.length ?? 0) === 0
                ? {}
                : { onOpenOutput: () => onOpenOutput(row.artifactRefs ?? []) })}
            />
          )}
          {row.toolName !== "run_command" && row.targets.length > 0 && (
            <div className="mt-2 flex flex-wrap gap-1" aria-label={i18n.t("timeline.operationTargets")}>
              {row.targets.map((target) => (
                <span key={target} className="rounded-[var(--radius-sm)] bg-[var(--muted)] px-1.5 py-0.5 text-xs">{approvalTargetLabel(row, target, i18n)}</span>
              ))}
            </div>
          )}
          {diagnostics && <div className="mt-2" data-diagnostic-authorization-record>
            <ApprovalSettlementDetails
              toolName={row.toolName}
              argumentsSha256={row.argumentsSha256}
              effect={row.effect}
            >
              {row.resolution !== undefined && (
                <div className="text-xs text-[var(--muted-foreground)]" aria-label={i18n.t("timeline.receiptLabel")}>
                  <div className="flex flex-wrap items-center gap-x-2 gap-y-1">
                    <span className="font-semibold text-[var(--foreground)]">{i18n.t("timeline.receipt")}</span>
                    <span>{approvalScopeLabel(row.resolution.scope, i18n)}</span>
                    <span>·</span>
                    <span>{approvalActorLabel(row.resolution, i18n)}</span>
                    <span>·</span>
                    <time dateTime={row.resolution.decidedAt}>{formatReceiptTime(row.resolution.decidedAt, i18n)}</time>
                  </div>
                  <p className="mb-0 mt-1 whitespace-pre-wrap leading-5">{approvalDecisionReason(row.resolution.reason, i18n)}</p>
                  {row.resolution.grantScopeId.length > 0 && (
                    <p className="mb-0 mt-1 font-[var(--font-mono)] text-[0.62rem]">{i18n.t("timeline.grant", { id: row.resolution.grantScopeId.slice(0, 18) })}</p>
                  )}
                </div>
              )}
            </ApprovalSettlementDetails>
          </div>}
        </EventCard>
      );
    case "question": {
      const state = questionState(row.status, i18n);
      return (
        <EventCard tone={state.tone}>
          <RowLabel icon={state.icon} label={i18n.t("timeline.questionTitle")} value={state.label} />
          <p className="mb-0 mt-3 text-[0.875rem]">{row.question}</p>
          {row.status === "answered" && row.answer !== undefined && (
            <div className="mt-2 rounded-[var(--radius)] border border-[var(--border)]/60 bg-[var(--muted)]/55 px-2.5 py-2" data-question-answer>
              <p className="m-0 text-xs font-medium text-[var(--muted-foreground)]">
                {i18n.t("timeline.questionAnswer")}
              </p>
              <p className="mb-0 mt-1 whitespace-pre-wrap text-[0.875rem]">{row.answer}</p>
            </div>
          )}
        </EventCard>
      );
    }
    case "verification": {
      const state = verificationState(row.status);
      const statusLabel = row.deliveryRequired === false
        && (row.status === "unverified" || row.status === "partial")
        ? i18n.t("verification.product.incomplete")
        : verificationStatusLabel(row.status, i18n.locale);
      return (
        <EventCard tone={state.tone}>
          <RowLabel icon={state.icon} label={i18n.t("timeline.verification")} value={statusLabel} />
          <p className="mb-0 mt-2 text-[0.875rem] text-[var(--muted-foreground)]">{row.reasonCode === undefined
            ? verificationSummaryFallback(row.status, i18n.locale)
            : deliverySummary(row.reasonCode, row.authoritativeSummary ?? row.summary, i18n.locale)}</p>
        </EventCard>
      );
    }
    case "unknown": {
      const title = row.titleCopy === undefined && row.title.length === 0
        ? i18n.t("timeline.unknown")
        : projectionCopy(i18n, row.titleCopy, row.title);
      const explanation = row.explanationCopy === undefined
        ? row.reasonCode === undefined
          ? deliverySummary("operation.outcome-unknown", row.explanation, i18n.locale)
          : deliverySummary(row.reasonCode, row.authoritativeExplanation ?? row.explanation, i18n.locale)
        : projectionCopy(i18n, row.explanationCopy, row.explanation);
      return (
        <EventCard tone="unknown" compact>
          <RowLabel icon={<AlertTriangle />} label={title} value={i18n.t("timeline.noRetry")} />
          <p className="mb-0 mt-1.5 text-[0.8125rem] leading-5 text-[var(--muted-foreground)]">{explanation}</p>
          {row.deliveryFactCopies !== undefined && (
            <p className="mb-0 mt-1.5 text-[0.8125rem] leading-5 text-[var(--muted-foreground)]">
              {row.deliveryFactCopies.map((fact) => projectionCopy(i18n, fact, "")).join(" ")}
            </p>
          )}
          {(row.diagnosticCode || row.diagnostic) && diagnostics && (
            <details className="group/diagnostic mt-2 text-[0.75rem] text-[var(--muted-foreground)]">
              <summary className="flex w-fit cursor-pointer list-none items-center gap-1.5 rounded outline-none transition-colors hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55">
                <ChevronDown aria-hidden="true" className="size-3 transition-transform group-open/diagnostic:rotate-180" />
                {i18n.t("timeline.unknown.diagnostic")}
              </summary>
              <div className="mt-2 rounded-[var(--radius)] bg-[var(--muted)]/40 px-2.5 py-2">
                {row.diagnosticCode && <code className="block break-all font-[var(--font-mono)] text-[0.6875rem] text-[var(--foreground)]">{row.diagnosticCode}</code>}
                {row.diagnostic && <p className="mb-0 mt-1 whitespace-pre-wrap break-words leading-5">{row.diagnostic}</p>}
              </div>
            </details>
          )}
        </EventCard>
      );
    }
    case "recovery": {
      const state = recoveryState(row.status);
      return (
        <EventCard tone={state.tone} compact>
          <RowLabel icon={state.icon} label={i18n.t("timeline.recovery")} value={recoveryStatusLabel(i18n, row.status)} />
          <p className="mb-0 mt-1.5 truncate text-[0.75rem] text-[var(--muted-foreground)]">{projectionCopy(i18n, row.summaryCopy, row.summary)}</p>
        </EventCard>
      );
    }
    case "notice":
      return (
        <EventCard tone={row.tone === "warning" ? "warning" : row.tone === "positive" ? "positive" : "default"}>
          <RowLabel icon={<MessageSquare />} label={projectionCopy(i18n, row.titleCopy, row.title)} />
          <p className="mb-0 mt-2 text-[0.875rem] text-[var(--muted-foreground)]">{projectionCopy(i18n, row.detailCopy, row.detail)}</p>
          {row.action === "configure-provider" && onOpenProviderSettings !== undefined && (
            <Button variant="secondary" size="sm" className="mt-3" onClick={() => onOpenProviderSettings(row.actionProvider)}>
              {i18n.t("runtime.failure.openModelSettings")}
            </Button>
          )}
          {row.detailCopy !== undefined && row.detail.length > 0 && diagnostics ? (
            <details className="mt-2 text-[0.75rem] text-[var(--muted-foreground)]">
              <summary className="w-fit cursor-pointer rounded outline-none transition-colors hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55">{i18n.t("notification.technicalEvidence")}</summary>
              <code className="mt-1.5 block max-h-32 overflow-auto whitespace-pre-wrap break-words rounded-[var(--radius-sm)] bg-[var(--muted)] p-2 font-[var(--font-mono)] text-[0.6875rem] leading-5 text-[var(--foreground)]">{row.detail}</code>
            </details>
          ) : null}
        </EventCard>
      );
  }
}

function TimelineBranchAction({
  sessionId,
  sourceVersion,
  onBranch,
}: {
  readonly sessionId: string;
  readonly sourceVersion: number;
  readonly onBranch: (sessionId: string, sourceVersion: number) => Promise<boolean>;
}) {
  const i18n = useProductI18n();
  const [pending, setPending] = useState(false);
  const branch = useCallback(async () => {
    if (pending) return;
    setPending(true);
    try {
      await onBranch(sessionId, sourceVersion);
    } finally {
      setPending(false);
    }
  }, [onBranch, pending, sessionId, sourceVersion]);
  const label = i18n.t(pending ? "timeline.branchingFromHere" : "timeline.branchFromHere");
  return (
    <button
      type="button"
      className="absolute right-9 top-1.5 grid size-7 place-items-center rounded-[var(--radius-sm)] text-[var(--muted-foreground)] opacity-45 outline-none transition-[opacity,color,background-color] hover:bg-[var(--accent)] hover:text-[var(--foreground)] group-hover:opacity-100 focus-visible:bg-[var(--accent)] focus-visible:text-[var(--foreground)] focus-visible:opacity-100 focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55 disabled:cursor-wait disabled:opacity-65"
      aria-label={label}
      title={label}
      disabled={pending}
      data-timeline-branch-version={sourceVersion}
      onClick={() => void branch()}
    >
      {pending
        ? <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />
        : <GitFork className="size-3.5" aria-hidden="true" />}
    </button>
  );
}

function TimelineCopyAction({ value, label }: {
  readonly value: string;
  readonly label: string;
}) {
  const i18n = useProductI18n();
  const [state, setState] = useState<"idle" | "copied" | "failed">("idle");
  const resetTimer = useRef<number | undefined>(undefined);
  useEffect(() => () => window.clearTimeout(resetTimer.current), []);
  const copy = useCallback(async () => {
    window.clearTimeout(resetTimer.current);
    try {
      if (navigator.clipboard?.writeText === undefined) throw new Error("Clipboard unavailable");
      await navigator.clipboard.writeText(value);
      setState("copied");
    } catch {
      setState("failed");
    }
    resetTimer.current = window.setTimeout(() => setState("idle"), 2_000);
  }, [value]);
  const effectiveLabel = state === "copied"
    ? i18n.t("timeline.copied")
    : state === "failed"
      ? i18n.t("timeline.copyFailed")
      : label;
  return (
    <button
      type="button"
      className={cx(
        "absolute right-1.5 top-1.5 grid size-7 place-items-center rounded-[var(--radius-sm)] text-[var(--muted-foreground)] outline-none transition-[opacity,color,background-color] hover:bg-[var(--accent)] hover:text-[var(--foreground)] focus-visible:bg-[var(--accent)] focus-visible:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55",
        state === "idle"
          ? "opacity-45 group-hover:opacity-100 group-focus-within:opacity-100"
          : state === "failed" ? "text-[var(--danger)] opacity-100" : "text-[var(--success)] opacity-100",
      )}
      aria-label={effectiveLabel}
      title={effectiveLabel}
      data-timeline-copy={state}
      onClick={() => void copy()}
    >
      {state === "copied"
        ? <Check className="size-3.5" aria-hidden="true" />
        : state === "failed"
          ? <AlertTriangle className="size-3.5" aria-hidden="true" />
          : <Copy className="size-3.5" aria-hidden="true" />}
    </button>
  );
}

function WorkGroup({
  row,
  diagnostics,
  onOpenReview,
  onOpenOutput,
}: {
  readonly row: Extract<TimelineRow, { kind: "work-group" }>;
  readonly diagnostics: boolean;
  readonly onOpenReview?: (path?: string) => void;
  readonly onOpenOutput?: (artifacts: readonly ArtifactRef[]) => void;
}) {
  const i18n = useProductI18n();
  const { t } = i18n;
  // A failed Tool attempt is ordinary work-log evidence: keep its status
  // visible without turning the whole group into an alarm. UNKNOWN and partial
  // outcomes still demand attention because their effect or settlement is not
  // fully known.
  const needsAttention = row.operations.some((operation) =>
    operation.status === "unknown" || operation.status === "partial");
  const [expanded, setExpanded] = useState(row.status === "active" || needsAttention || diagnostics);
  const userOverrode = useRef(false);
  const previousStatus = useRef(row.status);
  useEffect(() => {
    if (diagnostics) {
      setExpanded(true);
      return;
    }
    if (row.status === "active" && previousStatus.current !== "active") {
      userOverrode.current = false;
      setExpanded(true);
    } else if (row.status === "complete" && previousStatus.current === "active"
      && !userOverrode.current) {
      setExpanded(false);
    }
    previousStatus.current = row.status;
  }, [diagnostics, row.status]);
  const batchReads = row.operations.filter((operation) =>
    operation.kind === "read" && operation.label.toLowerCase() === "read_files").length;
  const reads = row.operations.filter((operation) =>
    operation.kind === "read" && operation.label.toLowerCase() !== "read_files").length;
  const searches = row.operations.filter((operation) => operation.kind === "search").length;
  const lists = row.operations.filter((operation) => operation.kind === "list").length;
  const exploration = row.operations.length > 0
    && row.operations.every((operation) => operation.kind !== "other");
  const explorationTargets = [...new Set(row.operations
    .map(operationTarget)
    .filter((target) => target.length > 0))].slice(0, 3);
  const primary = row.operations[0];
  const heading = exploration
    ? explorationHeading(row.status, batchReads + reads, searches, lists, i18n)
    : primary === undefined
      ? projectionCopy(i18n, row.labelCopy, row.label)
      : operationLabel(primary, i18n);
  const summary = exploration
    ? [
        ...explorationTargets,
        batchReads > 0 ? t("timeline.batchReads", { count: batchReads }) : "",
        reads > 0 ? t("timeline.reads", { count: reads }) : "",
        searches > 0 ? t("timeline.searches", { count: searches }) : "",
        lists > 0 ? t("timeline.browses", { count: lists }) : "",
      ]
      .filter(Boolean).join(" · ")
    : projectionCopy(i18n, primary?.summaryCopy, primary?.summary ?? "");
  if (primary !== undefined && row.operations.length === 1) {
    const target = operationTarget(primary);
    const state = operationStatusLabel(i18n, primary.status);
    const singleHeading = exploration ? operationLabel(primary, i18n) : heading;
    const singleSummary = projectionCopy(i18n, primary.summaryCopy, primary.summary) || state;
    const canReview = primary.label.toLowerCase() === "write_file"
      || primary.label.toLowerCase() === "apply_patch"
      || primary.labelCopy?.key === "timeline.tool.writeFile"
      || primary.labelCopy?.key === "timeline.tool.applyPatch";
    return (
      <article
        data-work-group
        data-operation-row
        className="group flex min-w-0 items-start gap-2.5 px-2 py-2.5"
      >
        <span className="mt-0.5 grid size-4 shrink-0 place-items-center">
          <OperationStatusIcon status={primary.status} />
        </span>
        <div className="min-w-0 flex-1">
          <div className="flex min-w-0 items-baseline gap-2">
            <span className="shrink-0 text-[0.8125rem] font-medium text-[var(--foreground)]">
              {singleHeading}
            </span>
            {target.length > 0 && (
              <code className="min-w-0 truncate rounded-[3px] bg-[var(--accent)]/55 px-1.5 py-0.5 font-mono text-[0.75rem] text-[var(--foreground)]">
                {target}
              </code>
            )}
            <span className={cx(
              "ml-auto shrink-0 text-[0.75rem]",
              primary.status === "unknown" || primary.status === "partial" ? "text-[var(--warning)]"
                  : "text-[var(--muted-foreground)]",
            )}>
              {singleSummary}
            </span>
            {canReview && onOpenReview !== undefined && (
              <button
                type="button"
                className="grid size-6 shrink-0 place-items-center rounded-[var(--radius-sm)] text-[var(--muted-foreground)] outline-none transition-colors hover:bg-[var(--accent)] hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]"
                aria-label={i18n.t("timeline.openChanges")}
                title={i18n.t("timeline.openChanges")}
                onClick={() => onOpenReview(target.length > 0 ? target : undefined)}
              >
                <FileDiff className="size-3.5" aria-hidden="true" />
              </button>
            )}
          </div>
          {primary.smallFacts.length > 0 && (
            <div className="mt-1 flex min-w-0 flex-wrap gap-x-2 gap-y-0.5 text-[0.6875rem] text-[var(--muted-foreground)]">
              {primary.smallFacts.slice(0, 6).map((fact) => (
                <span key={fact} title={fact} className="max-w-full truncate font-mono">
                  {primary.label.toLowerCase() === "read_files" ? compactPathTail(fact) : fact}
                </span>
              ))}
            </div>
          )}
          {primary.status === "active" && primary.progress !== undefined && (
            <CommandProgress progress={primary.progress} />
          )}
          {primary.status !== "active" && primary.progress !== undefined && (
            <CommandOutputPreview
              progress={primary.progress}
              {...(onOpenOutput === undefined || primary.artifactRefs.length === 0
                ? {}
                : { onOpenOutput: () => onOpenOutput(primary.artifactRefs) })}
            />
          )}
        </div>
      </article>
    );
  }
  return (
    <article data-work-group data-expanded={expanded} className="px-2 py-2.5">
      <button
        type="button"
        className="flex w-full items-center gap-2 rounded-[var(--radius)] text-left outline-none transition-colors focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55"
        aria-expanded={expanded}
        onClick={() => {
          userOverrode.current = true;
          setExpanded((value) => !value);
        }}
      >
        {expanded ? <ChevronDown className="size-3.5 text-[var(--muted-foreground)]" /> : <ChevronRight className="size-3.5 text-[var(--muted-foreground)]" />}
        {exploration
          ? <FileSearch className="size-4 text-[var(--muted-foreground)]" />
          : workGroupIcon(primary)}
        <span className="shrink-0 text-[0.875rem] font-medium">{heading}</span>
        {summary.length > 0 && (
          <span className="min-w-0 flex-1 truncate text-[0.75rem] text-[var(--muted-foreground)]">{summary}</span>
        )}
        {!exploration && row.operations.length > 1 && (
          <span className="ml-auto shrink-0 text-[0.75rem] tabular-nums text-[var(--muted-foreground)]">
            {t("timeline.operations", { count: row.operations.length })}
          </span>
        )}
      </button>
      {expanded && (
        <div className="ml-5 mt-2 grid gap-0.5 border-l border-[var(--border)]/60 pl-4">
          {row.operations.map((operation) => (
            <div key={operation.id} className="flex min-w-0 items-center gap-2 rounded-[var(--radius-sm)] px-1.5 py-1 text-[0.75rem] transition-colors hover:bg-[var(--accent)]/50">
              <OperationStatusIcon status={operation.status} />
              <span className="shrink-0 font-medium text-[var(--foreground)]">{operationLabel(operation, i18n)}</span>
              {operationTarget(operation).length > 0 && (
                <code className="min-w-0 truncate font-mono text-[0.6875rem] text-[var(--foreground)]">
                  {operationTarget(operation)}
                </code>
              )}
              <span className="ml-auto shrink-0 truncate text-[var(--muted-foreground)]">{projectionCopy(i18n, operation.summaryCopy, operation.summary)}</span>
            </div>
          ))}
        </div>
      )}
    </article>
  );
}

function CommandProgress({ progress }: { readonly progress: ToolProgressView }) {
  return <CommandOutput progress={progress} active />;
}

function CommandOutputPreview({
  progress,
  onOpenOutput,
}: {
  readonly progress: ToolProgressView;
  readonly onOpenOutput?: () => void;
}) {
  return (
    <CommandOutput
      progress={progress}
      active={false}
      {...(onOpenOutput === undefined ? {} : { onOpenOutput })}
    />
  );
}

function CommandOutput({
  progress,
  active,
  onOpenOutput,
}: {
  readonly progress: ToolProgressView;
  readonly active: boolean;
  readonly onOpenOutput?: () => void;
}) {
  const i18n = useProductI18n();
  const outputBytes = progress.stdoutBytes + progress.stderrBytes;
  const streams = [
    progress.stdoutTail.length > 0
      ? {
          key: "stdout",
          label: i18n.t(active ? "timeline.command.stdout" : "timeline.command.stdoutSettled"),
          text: progress.stdoutTail,
          truncated: progress.stdoutTruncated,
        }
      : undefined,
    progress.stderrTail.length > 0
      ? { key: "stderr", label: i18n.t("timeline.command.stderr"), text: progress.stderrTail, truncated: progress.stderrTruncated }
      : undefined,
  ].filter((stream): stream is NonNullable<typeof stream> => stream !== undefined);
  return (
    <div
      className="mt-2 min-w-0 rounded-[var(--radius-sm)] border border-[var(--border)]/60 bg-[var(--muted)]/40"
      {...(active ? { "data-command-progress": true } : { "data-command-output-preview": true })}
    >
      <div className="flex min-w-0 items-center gap-2 px-2.5 py-1.5 text-[0.6875rem] text-[var(--muted-foreground)]">
        {active && <LoaderCircle className="size-3 animate-spin text-[var(--brand)]" aria-hidden="true" />}
        <span>{i18n.t(active
          ? progress.phase === "settling" ? "timeline.command.settling" : "timeline.command.running"
          : "timeline.command.output")}</span>
        {!active && onOpenOutput !== undefined && (
          <button
            type="button"
            className="rounded-[var(--radius-sm)] px-1.5 py-0.5 font-medium text-[var(--primary)] outline-none transition-colors hover:bg-[var(--accent)] hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]"
            onClick={onOpenOutput}
          >
            {i18n.t("timeline.command.openRunOutput")}
          </button>
        )}
        <span className="ml-auto tabular-nums">
          {formatDurationMillis(i18n, progress.elapsedMillis)}
          {outputBytes > 0 ? ` · ${formatOutputBytes(outputBytes, i18n.locale)}` : ""}
        </span>
      </div>
      {streams.map((stream) => (
        <div key={stream.key} className="border-t border-[var(--border)]/60 px-2.5 py-2">
          <div className="mb-1 flex items-center gap-2 text-[0.625rem] font-medium text-[var(--muted-foreground)]">
            <span>{stream.label}</span>
            {stream.truncated && <span>· {i18n.t("timeline.command.earlierOmitted")}</span>}
          </div>
          <pre className="m-0 max-h-28 overflow-auto whitespace-pre-wrap break-words font-[var(--font-mono)] text-[0.6875rem] leading-5 text-[var(--foreground)]/92">{stream.text}</pre>
        </div>
      ))}
    </div>
  );
}

function formatOutputBytes(bytes: number, locale: string): string {
  if (bytes < 1_024) return `${bytes.toLocaleString(locale)} B`;
  if (bytes < 1_048_576) return `${(bytes / 1_024).toLocaleString(locale, { maximumFractionDigits: 1 })} KB`;
  return `${(bytes / 1_048_576).toLocaleString(locale, { maximumFractionDigits: 1 })} MB`;
}

function compactPathTail(value: string, segments = 3): string {
  const normalized = value.replaceAll("\\", "/");
  const parts = normalized.split("/").filter(Boolean);
  if (parts.length <= segments) return value;
  return parts.slice(-segments).join("/");
}

function explorationHeading(
  status: "active" | "complete",
  reads: number,
  searches: number,
  lists: number,
  i18n: ProductI18n,
): string {
  if (reads > 0 && searches === 0 && lists === 0) {
    return i18n.t(status === "active" ? "timeline.readingFiles" : "timeline.readFiles");
  }
  if (searches > 0 && reads === 0 && lists === 0) {
    return i18n.t(status === "active" ? "timeline.searchingCode" : "timeline.searchedCode");
  }
  if (lists > 0 && reads === 0 && searches === 0) {
    return i18n.t(status === "active" ? "timeline.listingProject" : "timeline.listedProject");
  }
  return i18n.t(status === "active" ? "timeline.exploring" : "timeline.explored");
}

function OperationStatusIcon({ status }: { readonly status: Extract<TimelineRow, { kind: "work-group" }>["operations"][number]["status"] }) {
  if (status === "active") return <LoaderCircle className="size-3 animate-spin text-[var(--primary)]" />;
  if (status === "success") return <Check className="size-3 text-[var(--success)]" />;
  if (status === "unknown" || status === "partial") {
    return <AlertTriangle className="size-3 text-[var(--warning)]" />;
  }
  return <X className="size-3 text-[var(--muted-foreground)]" />;
}

function workGroupIcon(
  operation: Extract<TimelineRow, { kind: "work-group" }>["operations"][number] | undefined,
) {
  if (operation?.label.toLowerCase() === "write_file" || operation?.label.toLowerCase() === "apply_patch"
      || operation?.labelCopy?.key === "timeline.tool.writeFile"
      || operation?.labelCopy?.key === "timeline.tool.applyPatch") {
    return <FileDiff className="size-4 text-[var(--muted-foreground)]" />;
  }
  return <TerminalSquare className="size-4 text-[var(--muted-foreground)]" />;
}

function governedOperationState(
  row: Extract<TimelineRow, { kind: "approval" }>,
  i18n: ProductI18n,
): {
  readonly label: string;
  readonly icon: React.ReactElement;
  readonly tone: "default" | "warning" | "danger" | "positive" | "unknown";
} {
  if (row.status === "denied") return { label: i18n.t("timeline.status.denied"), icon: <ShieldAlert />, tone: "danger" };
  if (row.status === "expired") return { label: i18n.t("timeline.status.expired"), icon: <ShieldAlert />, tone: "warning" };
  if (row.status === "cancelled") return { label: i18n.t("timeline.status.cancelled"), icon: <X />, tone: "default" };
  switch (row.executionStatus) {
    case "running": return { label: i18n.t("timeline.status.active"), icon: <LoaderCircle className="animate-spin" />, tone: "default" };
    case "succeeded": return { label: i18n.t("timeline.status.success"), icon: <Check />, tone: "positive" };
    case "failed": return { label: i18n.t("timeline.status.failure"), icon: <X />, tone: "danger" };
    case "unknown": return { label: i18n.t("timeline.status.unknown"), icon: <AlertTriangle />, tone: "unknown" };
    case "not-run": return { label: i18n.t("timeline.status.notRun"), icon: <ShieldAlert />, tone: "danger" };
    case "waiting": return { label: i18n.t("timeline.status.waiting"), icon: <ShieldAlert />, tone: "default" };
  }
}

function governedOperationLabel(
  row: Extract<TimelineRow, { kind: "approval" }>,
  i18n: ProductI18n,
): string {
  if (row.presentation?.kind === "apply-patch" || row.toolName === "write_file" || row.toolName === "apply_patch") {
    return i18n.t("approval.action.applyPatch");
  }
  if (row.presentation?.kind === "run-command" || row.toolName === "run_command") {
    return i18n.t("approval.action.runCommand");
  }
  return i18n.t("approval.action.generic");
}

function settledApprovalSummary(
  row: Extract<TimelineRow, { kind: "approval" }>,
  i18n: ProductI18n,
  diagnostics: boolean,
): string {
  if (row.presentation?.kind === "apply-patch") {
    return i18n.t("approval.summary.fileCount", { count: row.presentation.affectedFiles });
  }
  // A fingerprint proves which operation was approved, but it is not useful
  // conversation copy. Keep it in diagnostics and let the settled row's
  // action + status carry the ordinary-user presentation.
  if (!diagnostics && row.summaryCopy?.key === "approval.summary.fingerprint") return "";
  return approvalSummary(row, i18n);
}

function changeState(
  status: Extract<TimelineRow, { kind: "change" }>["status"],
  i18n: ProductI18n,
): {
  readonly label: string;
  readonly icon: React.ReactElement;
  readonly tone: "default" | "warning" | "positive" | "unknown";
} {
  switch (status) {
    case "active": return { label: operationStatusLabel(i18n, status), icon: <LoaderCircle className="animate-spin" />, tone: "default" };
    case "applied": return { label: "", icon: <FileDiff />, tone: "positive" };
    case "partial": return { label: i18n.t("timeline.change.status.partial"), icon: <AlertTriangle />, tone: "warning" };
    case "unknown": return { label: operationStatusLabel(i18n, status), icon: <AlertTriangle />, tone: "unknown" };
  }
}

function questionState(
  status: Extract<TimelineRow, { kind: "question" }>["status"],
  i18n: ProductI18n,
): {
  readonly label: string;
  readonly icon: React.ReactElement;
  readonly tone: "warning" | "positive";
} {
  switch (status) {
    case "pending": return { label: i18n.t("timeline.question"), icon: <CircleHelp />, tone: "warning" };
    case "answered": return { label: i18n.t("timeline.questionAnswered"), icon: <Check />, tone: "positive" };
    case "expired": return { label: i18n.t("timeline.questionExpired"), icon: <History />, tone: "warning" };
    case "cancelled": return { label: i18n.t("timeline.questionCancelled"), icon: <X />, tone: "warning" };
  }
}

function verificationState(
  status: Extract<TimelineRow, { kind: "verification" }>["status"],
): {
  readonly icon: React.ReactElement;
  readonly tone: "default" | "warning" | "danger" | "positive";
} {
  switch (status) {
    case "running": return { icon: <LoaderCircle className="animate-spin" />, tone: "default" };
    case "passed": return { icon: <Check />, tone: "positive" };
    case "failed": return { icon: <X />, tone: "danger" };
    case "unverified": return { icon: <AlertTriangle />, tone: "warning" };
    case "partial": return { icon: <AlertTriangle />, tone: "warning" };
  }
}

function recoveryState(
  status: Extract<TimelineRow, { kind: "recovery" }>["status"],
): {
  readonly icon: React.ReactElement;
  readonly tone: "default" | "warning" | "danger" | "positive";
} {
  switch (status) {
    case "available": return { icon: <History />, tone: "warning" };
    case "running": return { icon: <LoaderCircle className="animate-spin" />, tone: "default" };
    case "reconciled": return { icon: <Check />, tone: "positive" };
    case "failed": return { icon: <X />, tone: "danger" };
  }
}

function recoveryStatusLabel(
  i18n: ProductI18n,
  status: Extract<TimelineRow, { kind: "recovery" }>["status"],
): string {
  switch (status) {
    case "available": return i18n.t("timeline.recovery.status.required");
    case "running": return i18n.t("timeline.recovery.status.running");
    case "reconciled": return i18n.t("timeline.recovery.status.reconciled");
    case "failed": return i18n.t("timeline.recovery.status.failed");
  }
}

function approvalActorLabel(
  receipt: NonNullable<Extract<TimelineRow, { kind: "approval" }>["resolution"]>,
  i18n: ProductI18n,
): string {
  if (receipt.automatic && receipt.outcome === "REJECTED") return i18n.t("timeline.actor.safety");
  if (receipt.automatic) {
    return receipt.scope === "PROJECT"
      ? i18n.t("timeline.actor.projectGrant")
      : i18n.t("timeline.actor.sessionGrant");
  }
  return receipt.actor === "local-user" ? i18n.t("settings.currentUser") : receipt.actor;
}

function formatReceiptTime(value: string, i18n: ProductI18n): string {
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return i18n.t("timeline.authorityTime");
  return new Intl.DateTimeFormat(i18n.locale, {
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
  }).format(date);
}

function approvalScopeLabel(
  scope: "ONCE" | "SESSION" | "PROJECT",
  i18n: ProductI18n,
): string {
  if (scope === "PROJECT") return i18n.t("timeline.scope.project");
  if (scope === "SESSION") return i18n.t("timeline.scope.session");
  return i18n.t("timeline.scope.once");
}

function operationLabel(
  operation: Extract<TimelineRow, { kind: "work-group" }>["operations"][number],
  i18n: ProductI18n,
): string {
  const projected = projectionCopy(i18n, operation.labelCopy, "");
  if (projected.length > 0) return projected;
  return builtinOperationLabel(operation.label, i18n) ?? operation.label;
}

function builtinOperationLabel(label: string, i18n: ProductI18n): string | undefined {
  switch (label.trim().toLowerCase()) {
    case "read_file": return i18n.t("timeline.tool.read");
    case "read_files": return i18n.t("timeline.tool.readFiles");
    case "search":
    case "search_files": return i18n.t("timeline.tool.search");
    case "list":
    case "list_files": return i18n.t("timeline.tool.list");
    case "apply_patch": return i18n.t("timeline.tool.applyPatch");
    case "write_file": return i18n.t("timeline.tool.writeFile");
    case "run_command": return i18n.t("timeline.tool.runCommand");
    case "run_tests": return i18n.t("timeline.tool.runTests");
    case "build": return i18n.t("timeline.tool.build");
    case "check": return i18n.t("timeline.tool.check");
    default: return undefined;
  }
}

function operationTarget(
  operation: Extract<TimelineRow, { kind: "work-group" }>["operations"][number],
): string {
  return operation.primaryPath.trim();
}

function operationStatusLabel(i18n: ProductI18n, status: string): string {
  switch (status) {
    case "running":
    case "active": return i18n.t("timeline.status.active");
    case "passed":
    case "success":
    case "succeeded":
    case "answered":
    case "reconciled":
    case "applied": return i18n.t("timeline.status.success");
    case "failed":
    case "failure": return i18n.t("timeline.status.failure");
    case "partial": return i18n.t("timeline.status.partial");
    case "unknown": return i18n.t("timeline.status.unknown");
    case "pending":
    case "available": return i18n.t("timeline.status.waiting");
    case "expired": return i18n.t("timeline.status.expired");
    case "cancelled": return i18n.t("timeline.status.cancelled");
    default: return status;
  }
}

function EventCard({
  children,
  tone = "default",
  compact = false,
  quiet = false,
}: {
  readonly children: React.ReactNode;
  readonly tone?: "default" | "warning" | "danger" | "positive" | "unknown";
  readonly compact?: boolean;
  readonly quiet?: boolean;
}) {
  const settled = quiet || tone === "positive";
  return (
    <article className={cx(
      // Coding work is a continuous task narrative, not a dashboard of
      // unrelated cards. Ordinary settled work stays quiet; only states that
      // need judgement or intervention receive a strong boundary.
      settled
        ? "border-l-2 border-transparent bg-transparent"
        : tone === "default"
          ? "border-l-2 border-[var(--border-strong)] bg-transparent"
          : tone === "danger"
            ? "border-l-2 border-[var(--danger)] bg-transparent"
            : tone === "warning"
              ? "border-l-2 border-[var(--warning)] bg-transparent"
              : "border-l-2 border-[var(--unknown)] bg-transparent",
      "rounded-r-[var(--radius)]",
      compact ? "px-2.5 py-2" : "px-2.5 py-2.5",
    )} data-event-card data-tone={tone}>
      {children}
    </article>
  );
}

function RowLabel({
  icon,
  label,
  value,
  active = false,
}: {
  readonly icon: React.ReactElement;
  readonly label: string;
  readonly value?: string;
  readonly active?: boolean;
}) {
  return (
    <div className="flex min-w-0 items-center gap-2.5 text-[0.75rem] leading-5 text-[var(--muted-foreground)]">
      <span className={cx("grid size-5 shrink-0 place-items-center text-[var(--muted-foreground)] [&>svg]:size-3.5", active && "animate-pulse text-[var(--brand)]")}>{icon}</span>
      <span className="text-[0.8125rem] font-semibold text-[var(--foreground)]">{label}</span>
      {value !== undefined && <span className="ml-auto truncate tabular-nums">{value}</span>}
    </div>
  );
}

function PathLine({
  path,
  status,
}: {
  readonly path: string;
  readonly status: Extract<TimelineRow, { kind: "change" }>["status"];
}) {
  const segments = path.split("/");
  const file = segments.pop() ?? path;
  return (
    <div className="flex min-w-0 items-center gap-2 rounded-[var(--radius-sm)] px-1.5 py-1 text-[0.8125rem] leading-5 transition-colors hover:bg-[var(--accent)]/50" data-change-path-status={status}>
      {status === "active"
        ? <LoaderCircle className="size-3 animate-spin text-[var(--brand)]" />
        : status === "applied"
          ? <Check className="size-3 text-[var(--success)]" />
          : <AlertTriangle className={cx("size-3", status === "unknown" ? "text-[var(--unknown)]" : "text-[var(--warning)]")} />}
      <span className="shrink-0 font-mono text-[0.75rem] font-medium">{file}</span>
      {segments.length > 0 && <span className="truncate font-mono text-[0.75rem] text-[var(--muted-foreground)]">{segments.join("/")}/</span>}
    </div>
  );
}
