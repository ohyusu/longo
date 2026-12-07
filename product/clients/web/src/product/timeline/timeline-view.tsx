import type { ProductTranscriptMode } from "@ohyusu/longo-app-client";
import type { ProductProvider } from "@ohyusu/longo-app-client/platform";
import type { ArtifactRef, ProjectionSnapshot, TimelineRow } from "@ohyusu/longo-app-client/projection";
import { LoaderCircle, Sparkles } from "lucide-react";
import { memo, useMemo, useReducer, useRef } from "react";
import { AgentTimeline } from "@/foundation/timeline/agent-timeline";
import { EmptyState } from "@/foundation/ui/empty-state";
import { useProductI18n } from "@/product/i18n/product-i18n";
import { activeRunStatusCopyKey } from "@/product/task/active-run-presentation";
import { TimelineRowView } from "./timeline-row-view";
import { RunProgressGroup, type RunProgressItem } from "./run-progress-group";

export type TimelineRenderItem = TimelineRow | RunProgressItem;

function timelineKey(row: TimelineRenderItem): string {
  return row.id;
}

export const TimelineView = memo(function TimelineView({
  projection,
  onLoadEarlier,
  onBranchFromVersion,
  onOpenReview,
  onOpenOutput,
  onOpenProviderSettings,
  loadingEarlier = false,
  mode = "NORMAL",
}: {
  readonly projection: ProjectionSnapshot;
  readonly onLoadEarlier?: () => void;
  readonly onBranchFromVersion?: (sessionId: string, sourceVersion: number) => Promise<boolean>;
  readonly onOpenReview?: (path?: string) => void;
  readonly onOpenOutput?: (artifacts: readonly ArtifactRef[]) => void;
  readonly onOpenProviderSettings?: (provider?: ProductProvider) => void;
  readonly loadingEarlier?: boolean;
  readonly mode?: ProductTranscriptMode;
}) {
  const { t } = useProductI18n();
  const rows = useMemo<readonly TimelineRenderItem[]>(() => timelineItems(projection, mode), [
    projection.committedRows,
    projection.liveAssistant,
    projection.pendingApprovals,
    projection.pendingQuestions,
    projection.modelActivity,
    projection.phase,
    mode,
  ]);
  const liveWork = rows.some((item) => item.kind === "run-progress"
    ? item.status === "active"
    : progressRowActive(item));
  const selectedSession = projection.sessions.find(
    (session) => session.id === projection.selectedSessionId,
  );
  const selectedOutcome = selectedSession?.taskOutcome;
  // A failed step remains expandable history after a later authoritative
  // recovery, but it must not keep claiming the first screen. Auto-expand it
  // only while the selected task still owns an unresolved failure outcome.
  const selectedTaskStillActive = selectedSession?.phase === "running"
    || selectedSession?.phase === "cancelling"
    || selectedSession?.phase === "waiting-for-approval"
    || selectedSession?.phase === "waiting-for-question";
  const failedProgressNeedsAttention = selectedTaskStillActive
    || selectedOutcome === "changes-verification-failed"
    || selectedOutcome === "failed"
    || selectedOutcome === "incomplete";
  const latestFailedProgressId = liveWork || !failedProgressNeedsAttention ? undefined : [...rows]
    .reverse()
    .find((item): item is RunProgressItem => item.kind === "run-progress" && item.hasFailure)
    ?.id;
  const progressExpansion = useProgressExpansion(
    projection.selectedSessionId,
    mode,
    latestFailedProgressId,
  );
  if (rows.length === 0) {
    const active = projection.phase === "running" || projection.phase === "cancelling";
    return (
      <EmptyState
        className="min-h-0 flex-1"
        icon={active
          ? <LoaderCircle className="animate-spin motion-reduce:animate-none" />
          : <Sparkles />}
        title={active
          ? t(activeRunStatusCopyKey(projection))
          : projection.productHost.available
            ? t("timeline.empty.workspace", { workspace: projection.productHost.workspaceName })
            : t("timeline.empty.title")}
        description={t(active
          ? projection.phase === "cancelling"
            ? "timeline.empty.cancellingDescription"
            : "timeline.empty.activeDescription"
          : "timeline.empty.description")}
      />
    );
  }
  return (
    <AgentTimeline
      items={rows}
      getKey={timelineKey}
      renderRow={(row) => row.kind === "run-progress"
        ? (
          <RunProgressGroup
            item={row}
            liveAssistant={projection.liveAssistant}
            diagnostics={mode === "DIAGNOSTICS"}
            expanded={progressExpansion.expanded(row)}
            failureNeedsAttention={row.status === "active" || row.id === latestFailedProgressId}
            onExpandedChange={(expanded) => progressExpansion.set(row, expanded)}
            {...(onOpenReview === undefined ? {} : { onOpenReview })}
            {...(onOpenOutput === undefined ? {} : { onOpenOutput })}
          />
        )
        : (
          <TimelineRowView
            row={row}
            live={row === projection.liveAssistant}
            {...(onOpenProviderSettings === undefined ? {} : { onOpenProviderSettings })}
            diagnostics={mode === "DIAGNOSTICS"}
            {...(onBranchFromVersion === undefined ? {} : { onBranchFromVersion })}
            {...(onOpenReview === undefined ? {} : { onOpenReview })}
            {...(onOpenOutput === undefined ? {} : { onOpenOutput })}
          />
        )}
      sessionKey={projection.selectedSessionId}
      ariaLabel={t("timeline.label")}
      loadingEarlierLabel={t("timeline.loadingEarlier")}
      backToEndLabel={t("timeline.backToEnd")}
      liveAnnouncement={projection.liveAssistant !== undefined
        ? t("timeline.agentStreaming")
        : projection.modelActivity === undefined
          ? ""
          : t(activeRunStatusCopyKey(projection))}
      {...(onLoadEarlier === undefined ? {} : { onLoadEarlier })}
      loadingEarlier={loadingEarlier}
    />
  );
});

export function timelineItems(
  projection: ProjectionSnapshot,
  mode: ProductTranscriptMode,
): readonly TimelineRenderItem[] {
  const pendingApprovalIds = new Set(projection.pendingApprovals.map((row) => row.approvalId));
  const pendingQuestionIds = new Set(projection.pendingQuestions.map((row) => row.interactionId));
  // One unresolved interaction gets one visible owner beside Composer. The
  // Java-authoritative row remains in projection state and enters Timeline
  // after settlement; hiding it here never creates a second interaction or
  // discards history.
  const committed = coalesceTerminalRows(projection.committedRows.filter((row) => !(
    row.kind === "approval" && pendingApprovalIds.has(row.approvalId)
    || row.kind === "question" && pendingQuestionIds.has(row.interactionId)
  ) && transcriptIncludes(row, mode)), mode);
  const visible = projection.liveAssistant === undefined
    ? committed
    : [...committed, projection.liveAssistant];
  if (mode === "DIAGNOSTICS") return visible;
  const activeRunIds = new Set([
    projection.liveAssistant?.runId,
    projection.modelActivity?.runId,
  ].filter((runId): runId is string => runId !== undefined && runId.length > 0));
  return groupRunProgress(visible, activeRunIds);
}

/**
 * Presentation-only consolidation of one run's narrated work. Canonical rows
 * remain unchanged for replay, diagnostics, copy and review.
 */
export function groupRunProgress(
  rows: readonly TimelineRow[],
  activeRunIds: ReadonlySet<string> = new Set(),
): readonly TimelineRenderItem[] {
  const result: TimelineRenderItem[] = [];
  let pending: TimelineRow[] = [];
  const flush = (followingBoundary?: TimelineRow) => {
    if (pending.length === 0) return;
    if (pending.length === 1) {
      result.push(pending[0]!);
      pending = [];
      return;
    }
    const first = pending[0]!;
    result.push({
      kind: "run-progress",
      // A completed progress section is identified by its following canonical
      // boundary, which remains stable when an older page is prepended. A live
      // tail has no following boundary yet and owns one run-scoped identity.
      id: followingBoundary === undefined
        ? `run-progress:${first.runId}:tail`
        : `run-progress:${first.runId}:before:${followingBoundary.id}`,
      sessionId: first.sessionId,
      runId: first.runId,
      occurredAt: first.occurredAt,
      status: activeRunIds.has(first.runId) || pending.some(progressRowActive) ? "active" : "complete",
      hasFailure: pending.some(progressRowFailed),
      rows: pending,
    });
    pending = [];
  };
  for (const row of rows) {
    if (progressRow(row) && (pending.length === 0 || pending[0]!.runId === row.runId)) {
      pending.push(row);
      continue;
    }
    flush(row);
    if (progressRow(row)) pending.push(row);
    else result.push(row);
  }
  flush();
  return result;
}

interface ProgressExpansionValue {
  readonly expanded: boolean;
  readonly status: RunProgressItem["status"];
  readonly hasFailure: boolean;
  readonly autoExpand: boolean;
  readonly userOverrode: boolean;
}

function useProgressExpansion(
  sessionId: string,
  mode: ProductTranscriptMode,
  latestFailedProgressId?: string,
) {
  const state = useRef({ sessionId, values: new Map<string, ProgressExpansionValue>() });
  const [, rerender] = useReducer((value: number) => value + 1, 0);
  if (state.current.sessionId !== sessionId) {
    state.current = { sessionId, values: new Map() };
  }
  const expanded = (item: RunProgressItem) => {
    if (mode === "DIAGNOSTICS") return true;
    const autoExpand = item.status === "active" || item.id === latestFailedProgressId;
    const existing = state.current.values.get(item.id);
    if (existing === undefined) {
      state.current.values.set(item.id, {
        expanded: autoExpand,
        status: item.status,
        hasFailure: item.hasFailure,
        autoExpand,
        userOverrode: false,
      });
      return autoExpand;
    }
    if (!existing.userOverrode
      && (existing.status !== item.status
        || existing.hasFailure !== item.hasFailure
        || existing.autoExpand !== autoExpand)) {
      state.current.values.set(item.id, {
        expanded: autoExpand,
        status: item.status,
        hasFailure: item.hasFailure,
        autoExpand,
        userOverrode: false,
      });
      return autoExpand;
    }
    return existing.expanded;
  };
  const set = (item: RunProgressItem, value: boolean) => {
    state.current.values.set(item.id, {
      expanded: value,
      status: item.status,
      hasFailure: item.hasFailure,
      autoExpand: item.status === "active" || item.id === latestFailedProgressId,
      userOverrode: true,
    });
    rerender();
  };
  return { expanded, set } as const;
}

function progressRow(row: TimelineRow): boolean {
  return row.runId.length > 0 && (
    row.kind === "assistant" && row.phase === "commentary"
    || row.kind === "work-group"
    || row.kind === "command"
    || row.kind === "change"
  );
}

function progressRowActive(row: TimelineRow): boolean {
  return row.kind === "assistant" && row.streaming
    || row.kind === "work-group" && row.status === "active"
    || row.kind === "command" && row.status === "running"
    || row.kind === "change" && row.status === "active";
}

function progressRowFailed(row: TimelineRow): boolean {
  return row.kind === "work-group" && row.operations.some((operation) =>
    operation.status === "failure"
    || operation.status === "partial"
    || operation.status === "unknown")
    || row.kind === "command" && (row.status === "failed" || row.status === "unknown")
    || row.kind === "change" && (row.status === "partial" || row.status === "unknown");
}

/**
 * One failed Run owns one ordinary-user conclusion. Verification and recovery
 * rows remain authoritative and are still available in diagnostics/review,
 * but must not compete with the terminal failure in the main conversation.
 */
export function coalesceTerminalRows(
  rows: readonly TimelineRow[],
  mode: ProductTranscriptMode,
): readonly TimelineRow[] {
  if (mode === "DIAGNOSTICS") return rows;
  const ownerByRun = new Map<string, TimelineRow>();
  for (const row of rows) {
    if (row.runId.length === 0 || !isTerminalConclusion(row)) continue;
    const current = ownerByRun.get(row.runId);
    // UNKNOWN is the stronger user-facing conclusion: it explains why the
    // system will not retry an effect, while a generic Run failure does not.
    if (current === undefined || row.kind === "unknown") ownerByRun.set(row.runId, row);
  }
  const latestOwnerBySession = new Map<string, TimelineRow>();
  for (const row of rows) {
    const owner = ownerByRun.get(row.runId);
    if (owner?.id === row.id) latestOwnerBySession.set(row.sessionId, row);
  }
  return rows.filter((row) => {
    // Check admission is Review/diagnostic evidence, not a second assistant
    // conclusion in the ordinary conversation.
    if (row.kind === "verification") return false;
    // A settled change set is review evidence, not a second completion
    // verdict. Ordinary views expose it through the persistent Review entry;
    // diagnostics keeps the chronological evidence row.
    if (row.kind === "change" && row.status !== "active") return false;
    if (row.kind === "recovery") return !latestOwnerBySession.has(row.sessionId);
    const owner = ownerByRun.get(row.runId);
    if (owner === undefined || row.id === owner.id) return true;
    return !isTerminalConclusion(row);
  });
}

function isTerminalConclusion(row: TimelineRow): boolean {
  return row.kind === "unknown"
    || row.kind === "notice" && (
      row.id.startsWith("run-failed:")
      || row.id.startsWith("terminal-evidence-rejected:")
    );
}

/** Presentation-only filtering over authoritative rows. */
export function transcriptIncludes(row: TimelineRow, mode: ProductTranscriptMode): boolean {
  if (row.kind === "verification") return mode === "DIAGNOSTICS";
  if (mode !== "SUMMARY") return true;
  switch (row.kind) {
    case "user-prompt":
      return true;
    case "assistant":
      return row.phase === "final";
    case "change":
    case "unknown":
    case "recovery":
      return true;
    case "command":
      return row.status === "failed" || row.status === "unknown";
    case "approval":
      return row.status === "pending"
        || row.status === "denied"
        || row.executionStatus === "failed"
        || row.executionStatus === "unknown";
    case "notice":
      return row.tone === "warning";
    case "work-group":
    case "question":
      return false;
  }
}
