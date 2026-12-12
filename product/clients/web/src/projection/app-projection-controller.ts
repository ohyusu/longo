import { providerFailureKind, providerFailureNoticeAction } from "./provider-failure-presentation";
import { settleToolCallUnknown, settleTransientRows } from "./projection-row-settlement";
import type {
  AppEvent,
  DiffEntry,
  ProductHostInfo,
  ProjectSummary,
  ProjectTaskSearchResult,
  SessionSummary,
  SessionRunEvidence,
  SessionInputItem,
  SessionTranscriptItem,
  TaskBriefReadResult,
  TaskCriterionEvidenceResult,
} from "@ohyusu/longo-app-client/client";
import {
  parseTerminalDeliveryEvidence,
  type TerminalDeliveryEvidenceSeed,
} from "@ohyusu/longo-app-client/delivery-evidence";
import {
  parseApprovalEvidence,
  parseApprovalReceipt,
  type ApprovalReceiptEvidence,
} from "@ohyusu/longo-app-client/approval-evidence";
import {
  type ApprovalRow,
  type ChangeFileView,
  type ConnectionView,
  type OperationPresentation,
  type ToolProgressView,
  type PendingRunInputView,
  type ProjectionCopyRef,
  type ProjectionSnapshot,
  type QuestionRow,
  ProjectionStore,
  type SessionView,
  type TimelineRow,
  type WorkbenchPhase,
} from "@ohyusu/longo-app-client/projection";
import {
  boundedDisplay,
  booleanFact,
  httpsUrlFact,
  stringFact,
  stringListFact,
  isPlainRecord,
  recordFiniteNumber,
  recordStringArray,
  recordText,
  shellDisplayArgument,
  terminalPhase,
} from "@/projection/projection-display-facts";
import {
  emptyGitDelivery,
  emptyRunArtifacts,
  emptyTaskBrief,
  emptyUsage,
} from "@/projection/projection-defaults";
import {
  addDecimalLong,
  addNonNegativeDecimal,
  contextWindowModeFact,
  nonNegativeDecimalFact,
  positiveSafeIntegerFact,
  pricingRateBandFact,
  pricingRatedAtFact,
  promptCacheModeFact,
  providerTerminationKindFact,
  recordP95,
  requestShapeReasonFacts,
  unsignedDecimalFact,
} from "@/projection/provider-usage-projection";
import { terminalVerificationStatus } from "@/projection/verification-status";
import {
  bindTerminalArtifacts,
  projectTerminalArtifacts,
} from "@/projection/terminal-artifact-projection";

/** Projects validated App Protocol facts into locale-neutral renderer views. */
export class AppProjectionController {
  private readonly store: ProjectionStore;
  private readonly onDiagnostic: (diagnostic: {
    readonly title: string;
    readonly titleCopy?: ProjectionCopyRef;
    readonly detail: string;
    readonly detailCopy?: ProjectionCopyRef;
  }) => void;
  private pendingPrompt = "";
  private currentRunId = "";
  /** One Agent Run contains multiple provider turns; each turn owns one live row. */
  // Keep streaming chunks separate and join only when the turn settles. A
  // repeated `previous + delta` copy makes long model responses quadratic.
  private readonly assistantTextByTurn = new Map<string, string[]>();
  private readonly committedAssistantTurns = new Set<string>();
  private readonly assistantTurnsByRun = new Map<string, Set<string>>();
  /** Tool-intent turns are provider working text, not an authoritative final answer. */
  /** Terminal chunks are an authoritative copy of only the final answer. */
  private readonly terminalAssistantText = new Map<string, string>();
  /** Authoritative monotonic boundaries: settled Runs never accept late live events. */
  private readonly assistantFinalizedRuns = new Set<string>();
  private readonly settledRuns = new Set<string>();
  /** Final-answer admission requested another model turn for missing evidence. */
  private finalizationRunId = "";
  /** Last candidate withheld by finalization, recoverable only as an explicitly unverified draft. */
  private retractedAssistant: { readonly runId: string; readonly text: string } | undefined;
  private readonly explorationGroupByRun = new Map<string, string>();
  /** Bounded, display-only Tool input assembled from the existing App Protocol stream. */
  private readonly toolInputByCall = new Map<string, ToolInputPresentation>();
  private readonly toolInputKeyByTurnIndex = new Map<string, string>();
  private readonly providerFirstEventMillisByRun = new Map<string, number[]>();
  private readonly providerCompletionMillisByRun = new Map<string, number[]>();
  /** One governed Tool call keeps one Timeline identity across admission and settlement. */
  private readonly approvalByToolCall = new Map<string, string>();
  /** A denied governed call is one approval outcome, never a second failed Tool row. */
  private readonly deniedApprovalToolCalls = new Set<string>();
  private readonly questionByToolCall = new Map<string, string>();
  /** Cold transcript settlement facts used to complete restored approval receipts. */
  private readonly recoveredToolOutcomeByCall = new Map<
    string,
    ApprovalRow["executionStatus"]
  >();
  private restoredTranscriptRowIds = new Set<string>();
  private explorationGroupSequence = 0;

  constructor(
    store: ProjectionStore,
    onDiagnostic: AppProjectionController["onDiagnostic"] = () => undefined,
  ) {
    this.store = store;
    this.onDiagnostic = onDiagnostic;
  }

  connection(connection: ConnectionView): void {
    this.store.applyAuthoritative((current) => ({ ...current, connection }));
  }

  productHost(info: ProductHostInfo): void {
    this.store.applyAuthoritative((current) => ({
      ...current,
      productHost: { ...info },
      sessions: current.sessions.map((session) => ({
        ...session,
        repository: info.available ? info.workspaceName : session.repository,
        branch: session.executionEnvironment === "worktree"
          ? "Worktree"
          : info.available ? workspaceBranch(info) : session.branch,
      })),
      archivedSessions: current.archivedSessions.map((session) => ({
        ...session,
        repository: info.available ? info.workspaceName : session.repository,
        branch: session.executionEnvironment === "worktree"
          ? "Worktree"
          : info.available ? workspaceBranch(info) : session.branch,
      })),
    }));
  }

  projects(summaries: readonly ProjectSummary[]): void {
    this.store.applyAuthoritative((current) => ({
      ...current,
      projects: summaries.map((project) => ({
        workspacePath: project.workspacePath,
        name: project.name,
        updatedAt: project.updatedAt,
        sessions: project.sessions.map((summary) =>
          sessionViewForProject(
            summary,
            project.name,
            project.workspacePath === current.productHost.workspacePath
              ? workspaceBranch(current.productHost)
              : "",
          ),
        ),
      })),
    }));
  }

  projectTaskSearch(
    result: ProjectTaskSearchResult,
    archived = false,
  ): ProjectTaskSearchPageView {
    const view = projectTaskSearchPageView(
      result,
      this.store.getSnapshot().productHost,
    );
    const currentMatches = view.matches.filter((match) => match.current);
    if (currentMatches.length === 0) return view;
    this.store.applyAuthoritative((current) => {
      const previousCollection = archived
        ? current.archivedSessions
        : current.sessions;
      const byIdentity = new Map(
        previousCollection.map((session) => [session.id, session]),
      );
      for (const match of currentMatches) {
        const previous = byIdentity.get(match.session.id);
        byIdentity.set(
          match.session.id,
          previous !== undefined && isTransientActivePhase(previous.phase)
            ? previous
            : match.session,
        );
      }
      const projectedCollection = [...byIdentity.values()].sort(
        (left, right) => {
          const time = Date.parse(right.updatedAt) - Date.parse(left.updatedAt);
          return time === 0 ? left.id.localeCompare(right.id) : time;
        },
      );
      if (archived)
        return { ...current, archivedSessions: projectedCollection };
      const projects = current.projects.map((project) =>
        project.workspacePath === current.productHost.workspacePath
          ? { ...project, sessions: projectedCollection }
          : project,
      );
      return { ...current, sessions: projectedCollection, projects };
    });
    return view;
  }

  sessions(
    summaries: readonly SessionSummary[],
    archived = false,
    page: {
      readonly nextCursor: string;
      readonly totalSessions: number;
      readonly append?: boolean;
    } = {
      nextCursor: "",
      totalSessions: summaries.length,
    },
  ): void {
    this.store.applyAuthoritative((current) => {
      const previousCollection = archived
        ? current.archivedSessions
        : current.sessions;
      const projectedPage = summaries.map((summary) => {
        const projected = sessionView(summary, current.productHost);
        const previous = previousCollection.find(
          (session) => session.id === projected.id,
        );
        if (projected.phase !== "partial" || previous === undefined) {
          return projected;
        }
        if (isTransientActivePhase(previous.phase)) {
          // session/list describes committed history and can legitimately lag
          // the newest Java run event. Keep the exact live projection until a
          // terminal event settles it; otherwise a refresh moves active work
          // back into an old inbox lane.
          return {
            ...projected,
            phase: previous.phase,
            taskOutcome: previous.taskOutcome,
            workThreadState: previous.workThreadState,
          };
        }
        if (
          isMoreSpecificIncompletePhase(previous.phase) &&
          (projected.taskOutcome === "unavailable" ||
            projected.taskOutcome === "incomplete")
        ) {
          return { ...projected, phase: previous.phase };
        }
        return projected;
      });
      const sessions =
        page.append === true
          ? [
              ...previousCollection.filter(
                (session) =>
                  !projectedPage.some(
                    (candidate) => candidate.id === session.id,
                  ),
              ),
              ...projectedPage,
            ]
          : projectedPage;
      const sessionDirectory = archived
        ? {
            ...current.sessionDirectory,
            archivedTotal: page.totalSessions,
            archivedNextCursor: page.nextCursor,
          }
        : {
            ...current.sessionDirectory,
            activeTotal: page.totalSessions,
            activeNextCursor: page.nextCursor,
          };
      if (archived) {
        return { ...current, archivedSessions: sessions, sessionDirectory };
      }
      // The task directory is an index, not a navigation authority. A list
      // refresh may complete while another Session is being selected, archived
      // or deleted; changing selection here would route task-local state into
      // whichever projection happened to receive the catalog response.
      const selectedSessionId = current.selectedSessionId;
      const recoveryRequired = new Set(
        sessions
          .filter((session) => session.continuation === "RECOVERY_REQUIRED")
          .map((session) => session.id),
      );
      let committedRows: readonly TimelineRow[] = current.committedRows.map(
        (row) =>
          row.kind === "unknown"
            ? {
                ...row,
                reconcileAvailable: recoveryRequired.has(row.sessionId),
              }
            : row,
      );
      committedRows = reconcileContinuationRows(
        committedRows,
        sessions.find((session) => session.id === selectedSessionId),
      );
      const projects = current.projects.map((project) =>
        project.workspacePath === current.productHost.workspacePath
          ? {
              ...project,
              updatedAt: sessions[0]?.updatedAt ?? project.updatedAt,
              sessions,
            }
          : project,
      );
      return {
        ...current,
        projects,
        sessions,
        selectedSessionId,
        committedRows,
        sessionDirectory,
      };
    });
  }

  sessionRenamed(sessionId: string, title: string): void {
    this.store.applyAuthoritative((current) => ({
      ...current,
      sessions: current.sessions.map((session) =>
        session.id === sessionId ? { ...session, title } : session,
      ),
      archivedSessions: current.archivedSessions.map((session) =>
        session.id === sessionId ? { ...session, title } : session,
      ),
    }));
  }

  taskBrief(brief: TaskBriefReadResult): void {
    this.store.applyAuthoritative((current) =>
      current.selectedSessionId !== brief.sessionId ||
      (current.taskBrief.sessionId === brief.sessionId && current.taskBrief.revision > brief.revision)
        ? current
        : {
            ...current,
            taskBrief: {
              sessionId: brief.sessionId,
              revision: brief.revision,
              objective: brief.objective,
              successCriteria: brief.successCriteria.map((item) => ({
                ...item,
                evidenceStatus: "UNKNOWN" as const,
                evidenceReasonCode:
                  item.evidenceBinding === "NONE"
                    ? "criterion.unbound"
                    : "criterion.run-evidence-missing",
                evidenceRunId: "",
                evidenceOccurredAt: "",
                evidenceCommandDigest: "",
                evidenceWorkspaceDigest: "",
              })),
              constraints: brief.constraints.map((item) => ({
                ...item,
                evidenceBinding: "NONE" as const,
                evidenceStatus: "UNKNOWN" as const,
                evidenceReasonCode: "criterion.unbound",
                evidenceRunId: "",
                evidenceOccurredAt: "",
                evidenceCommandDigest: "",
                evidenceWorkspaceDigest: "",
              })),
              updatedAt: brief.updatedAt,
            },
          },
    );
  }

  taskCriterionEvidence(evidence: TaskCriterionEvidenceResult): void {
    this.store.applyAuthoritative((current) =>
      current.selectedSessionId !== evidence.sessionId ||
      current.taskBrief.revision !== evidence.briefRevision
        ? current
        : {
            ...current,
            taskBrief: {
              ...current.taskBrief,
              successCriteria: current.taskBrief.successCriteria.map(
                (criterion, index) => {
                  const item = evidence.criteria[index];
                  if (item === undefined || item.criterionId !== criterion.id)
                    return criterion;
                  return {
                    ...criterion,
                    evidenceStatus: item.status,
                    evidenceReasonCode: item.reasonCode,
                    evidenceRunId: item.runId,
                    evidenceOccurredAt: item.occurredAt,
                    evidenceCommandDigest: item.commandDigest,
                    evidenceWorkspaceDigest: item.workspaceDigest,
                  };
                },
              ),
            },
          },
    );
  }

  selectSession(sessionId: string): void {
    this.approvalByToolCall.clear();
    this.deniedApprovalToolCalls.clear();
    this.questionByToolCall.clear();
    this.recoveredToolOutcomeByCall.clear();
    this.restoredTranscriptRowIds.clear();
    this.store.applyAuthoritative((current) => {
      const selected = current.sessions.find(
        (session) => session.id === sessionId,
      );
      if (selected === undefined || current.selectedSessionId === sessionId)
        return current;
      const { liveAssistant: _liveAssistant, modelActivity: _modelActivity, ...withoutLiveAssistant } =
        current;
      return {
        ...withoutLiveAssistant,
        selectedSessionId: sessionId,
        phase: selected.phase,
        committedRows: [],
        pendingInputs: current.pendingInputs.filter(
          (input) => input.sessionId === sessionId,
        ),
        pendingApprovals: [],
        pendingQuestions: [],
        taskBrief: emptyTaskBrief(sessionId),
        changes: [],
        runArtifacts: emptyRunArtifacts(),
        usage: emptyUsage(),
        gitDelivery: emptyGitDelivery(),
        verification: {
          status: "idle",
          summary: "",
          required: false,
          relation: "NONE",
          kind: "NONE",
          commandDigest: "",
          workspaceDigest: "",
          currentWorkspaceDigest: "",
          scopeComplete: false,
          evidenceComplete: false,
          artifacts: [],
          attempts: [],
        },
      };
    });
  }

  sessionTranscript(
    sessionId: string,
    items: readonly SessionTranscriptItem[],
    historyTruncated: boolean,
    preserveCurrentState = false,
  ): void {
    if (this.store.getSnapshot().selectedSessionId !== sessionId) return;
    this.recoveredToolOutcomeByCall.clear();
    const rows: TimelineRow[] = [];
    const unsettledTools = new Map<
      string,
      {
        readonly runId: string;
        readonly groupId: string;
        readonly toolName: string;
        readonly occurredAt: string;
        readonly input?: ToolInputPresentation;
      }
    >();
    const workRowByGroup = new Map<string, number>();
    const workGroupAnchorByRun = new Map<string, string>();
    const appendRecoveredOperation = (
      groupId: string,
      runId: string,
      occurredAt: string,
      operation: OperationPresentation,
    ): void => {
      const existingIndex = workRowByGroup.get(groupId);
      const existing =
        existingIndex === undefined ? undefined : rows[existingIndex];
      if (existingIndex !== undefined && existing?.kind === "work-group") {
        rows[existingIndex] = {
          ...existing,
          operations: appendOrReplaceOperation(existing.operations, operation),
        };
        return;
      }
      const rowIndex = rows.length;
      rows.push({
        id: groupId,
        kind: "work-group",
        sessionId,
        runId,
        occurredAt,
        label: "",
        status: "complete",
        operations: [operation],
      });
      workRowByGroup.set(groupId, rowIndex);
    };
    for (const item of items) {
      if (item.role === "USER") {
        workGroupAnchorByRun.delete(item.runId);
        rows.push({
          id: `transcript:${item.messageId}`,
          kind: "user-prompt",
          sessionId,
          runId: item.runId,
          occurredAt: item.createdAt,
          text: item.content,
          references: item.promptReferences,
          attachments: item.promptAttachments,
          structuredInputTruncated: item.structuredInputTruncated,
        });
      } else if (item.role === "ASSISTANT" && item.toolCalls.length === 0) {
        workGroupAnchorByRun.delete(item.runId);
        rows.push({
          id: `transcript:${item.messageId}`,
          kind: "assistant",
          sessionId,
          runId: item.runId,
          occurredAt: item.createdAt,
          phase: "final",
          streaming: false,
          markdown: item.content,
          sessionVersion: item.sequence,
        });
      } else if (item.role === "ASSISTANT") {
        if (item.content.trim().length > 0) {
          workGroupAnchorByRun.set(item.runId, item.messageId);
          rows.push({
            id: `transcript:${item.messageId}`,
            kind: "assistant",
            sessionId,
            runId: item.runId,
            occurredAt: item.createdAt,
            phase: "commentary",
            streaming: false,
            markdown: item.content,
          });
        }
        const groupId = `transcript-work:${item.runId}:${workGroupAnchorByRun.get(item.runId) ?? "root"}`;
        for (const call of item.toolCalls) {
          unsettledTools.set(call.toolCallId, {
            runId: item.runId,
            groupId,
            toolName: call.toolName,
            occurredAt: item.createdAt,
            ...(call.argumentsJson.length === 0
              ? {}
              : {
                  input: {
                    toolName: call.toolName,
                    argumentsJson: call.argumentsJson,
                    complete: !call.argumentsTruncated,
                  },
                }),
          });
        }
        if (item.toolCallsTruncated) {
          rows.push({
            id: `transcript-tool-bound:${item.messageId}`,
            kind: "notice",
            sessionId,
            runId: item.runId,
            occurredAt: item.createdAt,
            tone: "warning",
            title: "",
            titleCopy: { key: "timeline.notice.toolHistoryBoundTitle" },
            detail: "",
            detailCopy: { key: "timeline.notice.toolHistoryBoundDetail" },
          });
        }
      } else {
        const proposed = unsettledTools.get(item.inResponseTo);
        const toolName = proposed?.toolName || item.toolName || "tool";
        const outcome = item.toolOutcome;
        const status: OperationPresentation["status"] =
          outcome === "SUCCEEDED"
            ? "success"
            : outcome === "UNKNOWN"
              ? "unknown"
              : "failure";
        // Recovery can commit a result under another Run. Only its original
        // ASSISTANT declaration identifies the Tool occurrence for receipts.
        if (proposed !== undefined) {
          this.recoveredToolOutcomeByCall.set(
            toolCallKey(proposed.runId, item.inResponseTo),
            outcome === "SUCCEEDED"
              ? "succeeded"
              : outcome === "UNKNOWN"
                ? "unknown"
                : "failed",
          );
        }
        appendRecoveredOperation(
          proposed?.groupId ?? `transcript-work:${item.runId}:root`,
          proposed?.runId ?? item.runId,
          item.createdAt,
          operationFor(item.inResponseTo, toolName, status, proposed?.input),
        );
        unsettledTools.delete(item.inResponseTo);
      }
      if (item.contentTruncated || item.unsafeCharactersReplaced) {
        rows.push({
          id: `transcript-notice:${item.messageId}`,
          kind: "notice",
          sessionId,
          runId: item.runId,
          occurredAt: item.createdAt,
          tone: "warning",
          title: "",
          titleCopy: { key: "timeline.notice.safeProjectionTitle" },
          detail: "",
          detailCopy: {
            key: item.contentTruncated
              ? "timeline.notice.messageTruncated"
              : "timeline.notice.controlCharacters",
          },
        });
      }
    }
    for (const [toolCallId, proposed] of unsettledTools) {
      appendRecoveredOperation(
        proposed.groupId,
        proposed.runId,
        proposed.occurredAt,
        operationFor(toolCallId, proposed.toolName, "unknown", proposed.input),
      );
    }
    if (historyTruncated) {
      rows.unshift({
        id: `transcript-history-bound:${sessionId}`,
        kind: "notice",
        sessionId,
        runId: "",
        occurredAt: items[0]?.createdAt ?? new Date(0).toISOString(),
        tone: "neutral",
        title: "",
        titleCopy: { key: "timeline.notice.historyBoundTitle" },
        detail: "",
        detailCopy: { key: "timeline.notice.historyBoundDetail" },
      });
    }
    const continuation = this.store
      .getSnapshot()
      .sessions.find((session) => session.id === sessionId)?.continuation;
    if (continuation === "RECOVERY_REQUIRED") {
      rows.push({
        id: `recovery-required:${sessionId}`,
        kind: "recovery",
        sessionId,
        runId: "",
        occurredAt: items.at(-1)?.createdAt ?? new Date(0).toISOString(),
        title: "",
        titleCopy: { key: "timeline.recovery.requiredTitle" },
        summary: "",
        summaryCopy: { key: "timeline.recovery.requiredSummary" },
        status: "available",
        prepareAvailable: true,
      });
    } else if (continuation === "RECOVERY") {
      rows.push({
        id: `recovery-prepared:${sessionId}`,
        kind: "recovery",
        sessionId,
        runId: "",
        occurredAt: items.at(-1)?.createdAt ?? new Date(0).toISOString(),
        title: "",
        titleCopy: { key: "timeline.recovery.preparedTitle" },
        summary: "",
        summaryCopy: { key: "timeline.recovery.preparedSummary" },
        status: "available",
        prepareAvailable: false,
      });
    }
    const committedInputIds = new Set(
      items
        .filter((item) => item.role === "USER")
        .map((item) => item.messageId),
    );
    // The same message has different live and transcript row ids. Only the
    // exact committed input or final answer is superseded, never a new Turn.
    const restoredAnswers = new Set(items.filter((item) =>
      item.role === "ASSISTANT" && item.toolCalls.length === 0).map((item) => item.runId));
    const previousTranscriptRowIds = this.restoredTranscriptRowIds;
    this.restoredTranscriptRowIds = new Set(rows.map((row) => row.id));
    this.store.applyAuthoritative((current) =>
      current.selectedSessionId !== sessionId
        ? current
        : {
            ...current,
            committedRows: preserveCurrentState
              ? [
                  ...rows,
                  ...current.committedRows.filter(
                    (row) => !previousTranscriptRowIds.has(row.id)
                      && !(row.kind === "user-prompt" && row.id.startsWith("prompt:")
                        && committedInputIds.has(row.id.slice("prompt:".length)))
                      && !(row.kind === "assistant" && row.phase === "final" && restoredAnswers.has(row.runId)),
                  ),
                ]
              : rows,
            pendingInputs: current.pendingInputs.filter(
              (input) =>
                input.sessionId !== sessionId ||
                !committedInputIds.has(input.id),
            ),
            ...(preserveCurrentState
              ? {}
              : {
                  pendingApprovals: [],
                  pendingQuestions: [],
                  changes: [],
                  runArtifacts: emptyRunArtifacts(),
                  verification: {
                    status: "idle" as const,
                    summary: "",
                    required: false,
                    relation: "NONE" as const,
                    kind: "NONE",
                    commandDigest: "",
                    workspaceDigest: "",
                    currentWorkspaceDigest: "",
                    scopeComplete: false,
                    evidenceComplete: false,
                    artifacts: [],
                    attempts: [],
                  },
                }),
          },
    );
  }

  sessionInputs(sessionId: string, items: readonly SessionInputItem[]): void {
    if (this.store.getSnapshot().selectedSessionId !== sessionId) return;
    const restored: readonly PendingRunInputView[] = items.map((item) => ({
      id: item.inputId,
      sessionId,
      runId: item.targetRunId,
      occurredAt: item.updatedAt,
      placement: item.placement === "STEERING" ? "steering" : "follow-up",
      status: pendingSessionInputStatus(item.status),
      revision: item.revision,
      preview: item.preview,
      truncated: item.previewTruncated,
      unsafeCharactersReplaced: item.unsafeCharactersReplaced,
    }));
    this.store.applyAuthoritative((current) =>
      current.selectedSessionId !== sessionId
        ? current
        : {
            ...current,
            pendingInputs: [
              ...current.pendingInputs.filter(
                (input) => input.sessionId !== sessionId,
              ),
              ...restored,
            ],
          },
    );
  }

  /**
   * A successful run-control response is authoritative even when the
   * corresponding broadcast event is delayed behind an approval event. Keep
   * that accepted input visible until the normal queued/consumed event settles
   * it; this is a projection of the server receipt, not a browser-only intent.
   */
  acceptedSessionInput(
    sessionId: string,
    runId: string,
    inputId: string,
    placement: "steering" | "follow-up",
    preview: string,
  ): void {
    if (inputId.length === 0 || sessionId.length === 0) return;
    this.store.applyAuthoritative((current) =>
      current.selectedSessionId !== sessionId
        ? current
        : {
            ...current,
            pendingInputs: appendOrReplacePendingInput(current.pendingInputs, {
              id: inputId,
              sessionId,
              runId,
              occurredAt: new Date().toISOString(),
              placement,
              status: "pending",
              preview,
              truncated: false,
              unsafeCharactersReplaced: false,
            }),
          },
    );
  }

  sessionRunEvidence(
    sessionId: string,
    items: readonly SessionRunEvidence[],
    historyTruncated: boolean,
    preserveCurrentState = false,
  ): void {
    if (this.store.getSnapshot().selectedSessionId !== sessionId) return;
    for (const item of items) {
      const event: AppEvent = {
        schemaVersion: 1,
        eventId: `restored-terminal:${item.runId}`,
        sessionId,
        runId: item.runId,
        turnId: "",
        toolCallId: "",
        sequence: 1,
        occurredAt: item.occurredAt,
        type:
          item.terminalType === "COMPLETED" ? "run/completed" : "run/failed",
        authoritative: true,
        data: item.data,
      };
      const delivery = parseTerminalDeliveryEvidence(event);
      for (const receipt of delivery?.approvalReceipts ?? []) {
        this.applyApprovalReceipt(event, receipt, true);
      }
      // Session summaries are the Product Host's newest disposition and may
      // include post-run facts such as a Git delivery recovered from repository
      // truth. Historical run evidence restores review detail, but must never
      // move that authoritative disposition backwards (for example DELIVERED
      // back to CHANGES_READY) during cold hydration or history pagination.
      this.runTerminal(event, delivery, preserveCurrentState, true);
      if (
        delivery !== undefined &&
        (delivery.changeCount > 0 || delivery.changeEvidenceTruncated)
      ) {
        this.store.applyAuthoritative((current) => ({
          ...current,
          committedRows: appendOrReplace(current.committedRows, {
            id: `changes:${item.runId}`,
            kind: "change",
            sessionId,
            runId: item.runId,
            occurredAt: item.occurredAt,
            changeSetId: item.runId,
            files: delivery.changeCount,
            additions: 0,
            deletions: 0,
            lineCountsKnown: false,
            paths: [],
            status: delivery.changeEvidenceTruncated ? "partial" : "applied",
          }),
        }));
      }
    }
    this.store.applyAuthoritative((current) => {
      const rows = chronologicalRows(
        current.committedRows.filter(
          (row) => row.id !== `run-evidence-bound:${sessionId}`,
        ),
      );
      return {
        ...current,
        committedRows: historyTruncated
          ? [
              {
                id: `run-evidence-bound:${sessionId}`,
                kind: "notice",
                sessionId,
                runId: "",
                occurredAt: items[0]?.occurredAt ?? new Date(0).toISOString(),
                tone: "neutral",
                title: "",
                titleCopy: { key: "timeline.notice.runEvidenceBoundTitle" },
                detail: "",
                detailCopy: { key: "timeline.notice.runEvidenceBoundDetail" },
              },
              ...rows,
            ]
          : rows,
      };
    });
  }

  workspaceDiff(
    runId: string,
    sessionId: string,
    occurredAt: string,
    entries: readonly DiffEntry[],
    patches: ReadonlyMap<string, string>,
    totalEntries: number,
    truncated: boolean,
  ): void {
    const changes: ChangeFileView[] = entries.map((entry) => {
      const patch = entry.patchAvailable
        ? patches.get(entry.patchUri)
        : undefined;
      return {
        path: entry.path,
        runId,
        baselineDigest: entry.baselineDigest,
        additions: entry.patchAvailable ? entry.additions : 0,
        deletions: entry.patchAvailable ? entry.deletions : 0,
        patch: patch ?? "",
        ...(entry.patchAvailable
          ? {
              patchArtifact: {
                uri: entry.patchUri,
                label: entry.path,
                mediaType: "text/x-diff",
                bytes: entry.patchBytes,
                digest: entry.patchDigest,
                stream: "diff" as const,
              },
            }
          : {}),
        digest: entry.digest,
        patchDigest: entry.patchDigest,
        lineCountsKnown: entry.patchAvailable,
        patchAvailable: entry.patchAvailable,
        patchUnavailableReason: entry.patchAvailable ? "" : entry.unavailableReason,
        patchUnavailableReasonCode: entry.patchAvailable ? "" : entry.unavailableReasonCode,
        ...(!entry.patchAvailable
            ? {
                patchUnavailableReasonCopy: diffUnavailableReasonCopy(
                  entry.unavailableReasonCode,
                ),
              }
            : {}),
        deleted: entry.digest === "absent",
      };
    });
    const additions = entries.reduce(
      (total, entry) => total + (entry.patchAvailable ? entry.additions : 0),
      0,
    );
    const deletions = entries.reduce(
      (total, entry) => total + (entry.patchAvailable ? entry.deletions : 0),
      0,
    );
    this.store.applyAuthoritative((current) => {
      if (current.selectedSessionId !== sessionId) return current;
      return {
        ...current,
        changes,
        committedRows:
          entries.length === 0
            ? current.committedRows.filter((row) => row.id !== `changes:${runId}`)
            : appendOrReplace(current.committedRows, {
                id: `changes:${runId}`,
                kind: "change" as const,
                sessionId,
                runId,
                occurredAt,
                changeSetId: runId,
                files: totalEntries,
                additions,
                deletions,
                lineCountsKnown: entries.every((entry) => entry.patchAvailable),
                paths: entries.map((entry) => entry.path),
                status: truncated ? ("partial" as const) : ("applied" as const),
              }),
      };
    });
  }

  newSession(): void {
    this.approvalByToolCall.clear();
    this.deniedApprovalToolCalls.clear();
    this.questionByToolCall.clear();
    this.recoveredToolOutcomeByCall.clear();
    this.restoredTranscriptRowIds.clear();
    this.store.applyAuthoritative((current) => {
      const { liveAssistant: _liveAssistant, modelActivity: _modelActivity, ...withoutLiveAssistant } =
        current;
      return {
        ...withoutLiveAssistant,
        selectedSessionId: "",
        phase: "idle",
        committedRows: [],
        pendingInputs: [],
        pendingApprovals: [],
        pendingQuestions: [],
        taskBrief: emptyTaskBrief(),
        changes: [],
        runArtifacts: emptyRunArtifacts(),
        usage: emptyUsage(),
        gitDelivery: emptyGitDelivery(),
        verification: {
          status: "idle",
          summary: "",
          required: false,
          relation: "NONE",
          kind: "NONE",
          commandDigest: "",
          workspaceDigest: "",
          currentWorkspaceDigest: "",
          scopeComplete: false,
          evidenceComplete: false,
          artifacts: [],
          attempts: [],
        },
      };
    });
  }

  queueUserPrompt(prompt: string): void {
    this.pendingPrompt = prompt;
  }

  clearQueuedUserPrompt(): void {
    this.pendingPrompt = "";
  }

  hasQueuedUserPrompt(): boolean {
    return this.pendingPrompt.length > 0;
  }

  /** The authority still owns this Run, but no approval or input is reconstructable. */
  unavailableRunningHistory(runId: string): void {
    this.currentRunId = runId;
    this.store.applyAuthoritative((current) => ({
      ...current, phase: "running", pendingApprovals: [], pendingQuestions: [],
    }));
  }

  activeRunId(): string {
    return this.currentRunId;
  }

  diagnostic(title: string, detail: string): void {
    this.onDiagnostic({ title, detail: boundedDisplay(detail, 2_048) });
  }

  diagnosticCopy(titleKey: string, detailKey?: string, diagnostic = ""): void {
    const resolvedDetailKey =
      detailKey ??
      (diagnostic.length > 0 ? "notification.operationIncomplete" : undefined);
    this.onDiagnostic({
      title: "",
      titleCopy: { key: titleKey },
      detail: boundedDisplay(diagnostic, 2_048),
      ...(resolvedDetailKey === undefined
        ? {}
        : { detailCopy: { key: resolvedDetailKey } }),
    });
  }

  accept(event: AppEvent, delivery?: TerminalDeliveryEvidenceSeed): void {
    if (this.settledRuns.has(event.runId)) return;
    switch (event.type) {
      case "initialized":
        return;
      case "run/started":
        this.runStarted(event);
        return;
      case "assistant/start":
        this.modelStarted(event);
        return;
      case "assistant/delta":
        this.assistantDelta(event, stringFact(event.data, "text"));
        return;
      case "assistant/end":
        this.commitAssistantTurn(event);
        return;
      case "assistant/retracted":
        this.retractAssistantTurn(event);
        return;
      case "assistant/tool-call-delta":
        this.toolCallDelta(event);
        return;
      case "provider/call":
        this.providerCall(event);
        return;
      case "provider/progress":
        this.providerProgress(event);
        return;
      case "provider/retry":
        this.providerRetry(event);
        return;
      case "assistant/final-chunk":
        this.terminalAssistantChunk(event, stringFact(event.data, "text"));
        return;
      case "assistant/final":
        this.commitTerminalAssistant(event);
        return;
      case "tool/proposed":
      case "tool/started":
        this.toolActive(event);
        return;
      case "tool/progress":
        this.toolProgress(event);
        return;
      case "tool/finished":
        this.toolFinished(event);
        return;
      case "run/input-queued":
        this.inputQueued(event);
        return;
      case "run/input-consumed":
        this.inputConsumed(event);
        return;
      case "approval/requested":
        this.approvalRequested(event, false);
        return;
      case "approval/auto-approved":
        this.approvalRequested(event, true);
        return;
      case "approval/resolved":
        this.approvalResolved(event);
        return;
      case "question/requested":
        this.questionRequested(event);
        return;
      case "question/answered":
        this.questionAnswered(event);
        return;
      case "operation/unknown":
        this.unknown(event);
        return;
      case "warning/protocol-bound":
        this.noticeCopy(
          event,
          "timeline.notice.protocolUnsafeTitle",
          "timeline.notice.protocolUnsafeDetail",
        );
        return;
      case "run/completed":
      case "run/failed":
        for (const receipt of delivery?.approvalReceipts ?? []) {
          this.applyApprovalReceipt(event, receipt, false);
        }
        this.runTerminal(event, delivery);
        return;
      default:
        return;
    }
  }

  private runStarted(event: AppEvent): void {
    this.settledRuns.delete(event.runId);
    this.assistantFinalizedRuns.delete(event.runId);
    this.finalizationRunId = "";
    this.retractedAssistant = undefined;
    this.approvalByToolCall.clear();
    this.deniedApprovalToolCalls.clear();
    this.questionByToolCall.clear();
    this.currentRunId = event.runId;
    this.providerFirstEventMillisByRun.delete(event.runId);
    this.providerCompletionMillisByRun.delete(event.runId);
    const prompt = this.pendingPrompt;
    this.pendingPrompt = "";
    const inputId = stringFact(event.data, "messageId");
    const admittedModel =
      typeof event.data.model === "string" ? event.data.model : "";
    const admittedProvider =
      typeof event.data.provider === "string" ? event.data.provider : "";
    const admittedReasoningEffort =
      typeof event.data.reasoningEffort === "string"
        ? event.data.reasoningEffort
        : "";
    this.store.applyAuthoritative((current) => {
      const sessionId = event.sessionId;
      const sessions = current.sessions.some(
        (session) => session.id === sessionId,
      )
        ? current.sessions.map((session) =>
            session.id === sessionId
              ? {
                  ...session,
                  phase: "running" as const,
                  updatedAt: event.occurredAt,
                  provider: admittedProvider || session.provider,
                  model: admittedModel || session.model,
                  reasoningEffort: admittedModel.length > 0
                    ? admittedReasoningEffort
                    : session.reasoningEffort,
                  taskOutcome: "unavailable" as const,
                  workThreadState: "working" as const,
                }
              : session,
          )
        : [
            {
              id: sessionId,
              title: prompt.trim().slice(0, 80),
              executionEnvironment: stringFact(event.data, "executionEnvironment") === "WORKTREE"
                ? "worktree" as const
                : "local" as const,
              repository: current.productHost.available
                ? current.productHost.workspaceName
                : "",
              branch: stringFact(event.data, "executionEnvironment") === "WORKTREE"
                ? "Worktree"
                : current.productHost.available ? workspaceBranch(current.productHost) : "",
              updatedAt: event.occurredAt,
              phase: "running" as const,
              provider:
                admittedProvider ||
                (current.productHost.available
                  ? current.productHost.provider
                  : ""),
              model:
                admittedModel ||
                (current.productHost.available
                  ? current.productHost.model
                  : ""),
              reasoningEffort:
                admittedModel.length > 0
                  ? admittedReasoningEffort
                  : current.productHost.available
                    ? current.productHost.reasoningEffort
                    : "",
              continuation: "NORMAL" as const,
              forkedFromSessionId: "",
              forkedFromVersion: 0,
              taskOutcome: "unavailable" as const,
              workThreadState: "working" as const,
            },
            ...current.sessions,
          ];
      const rows = (
        prompt.length === 0
          ? current.committedRows
          : appendOrReplace(current.committedRows, {
              id: `prompt:${inputId || event.runId}`,
              kind: "user-prompt",
              sessionId,
              runId: event.runId,
              occurredAt: event.occurredAt,
              text: prompt,
            })
      ).filter((row) => row.kind !== "recovery");
      const { modelActivity: _modelActivity, ...currentWithoutModelActivity } =
        current;
      return {
        ...currentWithoutModelActivity,
        sessions,
        selectedSessionId: sessionId,
        phase: "running",
        effectiveMode: stringFact(event.data, "collaborationMode") === "PLAN"
          ? "plan"
          : stringFact(event.data, "approvalPolicy") === "FULL_ACCESS"
            ? "full"
            : "workspace",
        committedRows: rows,
        pendingApprovals: [],
        pendingQuestions: [],
        changes: [],
        runArtifacts: {
          runId: event.runId,
          artifacts: [],
        },
        usage: emptyUsage(),
        verification: {
          // A Run may still be reading, reasoning, or editing. Do not claim
          // that project checks are running before Java settles concrete
          // verification occurrences for this exact workspace state.
          status: "idle",
          summary: "",
          required: false,
          relation: "NONE",
          kind: "NONE",
          commandDigest: "",
          workspaceDigest: "",
          currentWorkspaceDigest: "",
          scopeComplete: false,
          evidenceComplete: false,
          artifacts: [],
          attempts: [],
        },
      };
    });
  }

  private modelStarted(event: AppEvent): void {
    // A physical model invocation starts a fresh response-local index space,
    // including a retry which retains the logical Turn identity.
    for (const [key, callId] of this.toolInputKeyByTurnIndex) {
      if (!key.startsWith(`${event.runId}:${event.turnId}:`)) continue;
      this.toolInputKeyByTurnIndex.delete(key);
      this.toolInputByCall.delete(callId);
    }
    this.store.applyAuthoritative((current) => ({
      ...current,
      modelActivity: {
        runId: event.runId,
        phase: this.finalizationRunId === event.runId ? "finalizing" : "waiting",
        startedAt: event.occurredAt,
        lastProgressAt: event.occurredAt,
      },
    }));
  }

  private providerProgress(event: AppEvent): void {
    const providerCode = stringFact(event.data, "providerCode");
    if (
      providerCode !== "deepseek.reasoning.started" &&
      providerCode !== "deepseek.reasoning.progress"
    )
      return;
    const progressCharacters = optionalNonNegativeIntegerFact(
      event.data,
      "characters",
    );
    this.store.applyAuthoritative((current) => {
      if (current.modelActivity?.runId !== event.runId) return current;
      const previous = current.modelActivity.progressCharacters;
      // Replayed, duplicated, or out-of-order progress must not keep a stalled
      // model looking healthy. Only a monotonic increase refreshes activity.
      if (
        progressCharacters !== undefined &&
        previous !== undefined &&
        progressCharacters <= previous
      )
        return current;
      return {
        ...current,
        modelActivity: {
          runId: event.runId,
          phase: this.finalizationRunId === event.runId ? "finalizing" : "reasoning",
          startedAt: current.modelActivity.startedAt,
          lastProgressAt: event.occurredAt,
          ...(progressCharacters === undefined ? {} : { progressCharacters }),
        },
      };
    });
  }

  private providerRetry(event: AppEvent): void {
    if (stringFact(event.data, "providerCode") !== "product.provider-retry-v1")
      return;
    const phase = stringFact(event.data, "phase");
    if (phase !== "BACKOFF" && phase !== "ATTEMPT") {
      throw new Error("Provider retry phase is invalid");
    }
    const failedAttempt = positiveSafeIntegerFact(event.data, "failedAttempt");
    const nextAttempt = positiveSafeIntegerFact(event.data, "nextAttempt");
    const maxAttempts = positiveSafeIntegerFact(event.data, "maxAttempts");
    const delayMillis = optionalNonNegativeIntegerFact(event.data, "delayMillis");
    const failureCode = stringFact(event.data, "failureCode");
    if (
      nextAttempt !== failedAttempt + 1 ||
      maxAttempts < nextAttempt ||
      failureCode.length === 0 ||
      failureCode.length > 128
    ) {
      throw new Error("Provider retry evidence is inconsistent");
    }
    this.store.applyAuthoritative((current) => {
      const previousUsage = current.usage.runId === event.runId ? current.usage : emptyUsage();
      // ATTEMPT is the pre-admission notification. Cancellation can still
      // prevent dispatch. Only settled usage proves the started retry count.
      if (phase === "ATTEMPT"
        && (previousUsage.providerRetryAttempts >= previousUsage.providerRetryScheduledAttempts
          || current.modelActivity?.retryPhase === "attempt")) {
        throw new Error("Provider retry attempt has no admitted wait");
      }
      const usage = phase === "BACKOFF"
        ? {
            ...previousUsage,
            runId: event.runId,
            providerRetryScheduledAttempts: previousUsage.providerRetryScheduledAttempts + 1,
            providerRetryBackoffMillis: addDecimalLong(
              previousUsage.providerRetryBackoffMillis,
              String(delayMillis ?? 0),
            ),
          }
        : {
            ...previousUsage,
            runId: event.runId,
            providerRetryAttempts: previousUsage.providerRetryAttempts,
          };
      if (current.modelActivity?.runId !== event.runId) return { ...current, usage };
      return {
        ...current,
        usage,
        modelActivity: {
          runId: event.runId,
          phase: "retrying",
          startedAt: current.modelActivity.startedAt,
          lastProgressAt: event.occurredAt,
          retryPhase: phase === "BACKOFF" ? "backoff" : "attempt",
          retryAttempt: nextAttempt,
          retryMaxAttempts: maxAttempts,
          retryReason: failureCode.endsWith("_HTTP_429") ? "rate-limit" : "unavailable",
          ...(phase === "BACKOFF" && delayMillis !== undefined ? { retryDelayMillis: delayMillis } : {}),
        },
      };
    });
  }

  private providerCall(event: AppEvent): void {
    const outcome = stringFact(event.data, "outcome");
    if (outcome !== "SETTLED" && outcome !== "UNSETTLED") {
      throw new Error("Provider call outcome is invalid");
    }
    const settled = outcome === "SETTLED";
    const terminationKind = providerTerminationKindFact(event.data);
    const failureCode = stringFact(event.data, "failureCode");
    const emittedEvent = booleanStringFact(event.data, "emittedEvent");
    const providerResponseObserved = booleanStringFact(
      event.data,
      "providerResponseObserved",
    );
    const cancellationRequested = booleanStringFact(
      event.data,
      "cancellationRequested",
    );
    if (
      failureCode.length > 128 ||
      settled !== (terminationKind === "COMPLETED") ||
      (settled && failureCode.length > 0) ||
      (!settled && failureCode.length === 0)
    ) {
      throw new Error(
        "Provider termination evidence is internally inconsistent",
      );
    }
    const call = positiveSafeIntegerFact(event.data, "call");
    booleanStringFact(event.data, "normalized");
    const inputTokens = unsignedDecimalFact(event.data, "inputTokens");
    const cacheReadInputTokens = unsignedDecimalFact(
      event.data,
      "cacheReadInputTokens",
    );
    const cacheWriteInputTokens = unsignedDecimalFact(
      event.data,
      "cacheWriteInputTokens",
    );
    const outputTokens = unsignedDecimalFact(event.data, "outputTokens");
    const reasoningOutputTokens = unsignedDecimalFact(
      event.data,
      "reasoningOutputTokens",
    );
    const inputTokensReported = booleanStringFact(
      event.data,
      "inputTokensReported",
    );
    const cacheReadInputTokensReported = booleanStringFact(
      event.data,
      "cacheReadInputTokensReported",
    );
    const cacheWriteInputTokensReported = booleanStringFact(
      event.data,
      "cacheWriteInputTokensReported",
    );
    const outputTokensReported = booleanStringFact(
      event.data,
      "outputTokensReported",
    );
    const reasoningOutputTokensReported = booleanStringFact(
      event.data,
      "reasoningOutputTokensReported",
    );
    if (
      BigInt(cacheReadInputTokens) + BigInt(cacheWriteInputTokens) >
      BigInt(inputTokens)
    ) {
      throw new Error("Provider cache token buckets exceed total input tokens");
    }
    if (BigInt(reasoningOutputTokens) > BigInt(outputTokens)) {
      throw new Error("Provider reasoning tokens exceed total output tokens");
    }
    const requestShape = stringFact(event.data, "requestShape");
    if (
      requestShape !== "INITIAL" &&
      requestShape !== "APPEND_ONLY" &&
      requestShape !== "CHANGED"
    ) {
      throw new Error("Provider request shape is invalid");
    }
    const requestShapeReasons = requestShapeReasonFacts(event.data);
    const firstEvent = optionalNonNegativeIntegerFact(
      event.data,
      "firstEventMillis",
    );
    const completion = optionalNonNegativeIntegerFact(
      event.data,
      "completionMillis",
    );
    this.store.applyAuthoritative((current) => {
      const previous =
        current.usage.runId === event.runId ? current.usage : emptyUsage();
      const calls = previous.providerCalls + 1;
      if (call !== calls) {
        throw new Error(`Expected Provider call ${calls}, received ${call}`);
      }
      const estimatedCost = nonNegativeDecimalFact(event.data, "estimatedCost");
      const estimatedCostCurrency = stringFact(
        event.data,
        "estimatedCostCurrency",
      );
      const pricingCatalogRevision = stringFact(
        event.data,
        "pricingCatalogRevision",
      );
      const pricingSource = httpsUrlFact(event.data, "pricingSource", true);
      const pricingRateBand = pricingRateBandFact(event.data);
      const pricingRatedAt = pricingRatedAtFact(event.data);
      if ((["peak", "off_peak"].includes(pricingRateBand) !== (pricingRatedAt.length > 0))
        || (pricingRateBand === "mixed" && pricingRatedAt.length > 0)) {
        throw new Error("Provider pricing occurrence evidence is internally inconsistent");
      }
      const contextWindowTokens = unsignedDecimalFact(
        event.data,
        "contextWindowTokens",
      );
      const estimateCompatible =
        previous.providerCalls === 0 ||
        (previous.estimatedCostCurrency === estimatedCostCurrency &&
          previous.pricingCatalogRevision === pricingCatalogRevision &&
          previous.pricingSource === pricingSource);
      const callEstimateComplete = booleanStringFact(
        event.data,
        "estimatedCostComplete",
      );
      const contextWindowMode = contextWindowModeFact(event.data);
      const promptCacheMode = promptCacheModeFact(event.data);
      if ((contextWindowTokens === "0") !== (contextWindowMode === "UNKNOWN")) {
        throw new Error(
          "Provider context-window evidence is internally inconsistent",
        );
      }
      if (
        previous.providerCalls > 0 &&
        (previous.contextWindowTokens !== contextWindowTokens ||
          previous.contextWindowMode !== contextWindowMode ||
          previous.promptCacheMode !== promptCacheMode)
      ) {
        throw new Error(
          "Provider model capability profile changed within one Run",
        );
      }
      return {
        ...current,
        usage: {
          ...previous,
          runId: event.runId,
          inputTokens: addDecimalLong(previous.inputTokens, inputTokens),
          cacheReadInputTokens: addDecimalLong(
            previous.cacheReadInputTokens,
            cacheReadInputTokens,
          ),
          cacheWriteInputTokens: addDecimalLong(
            previous.cacheWriteInputTokens,
            cacheWriteInputTokens,
          ),
          outputTokens: addDecimalLong(previous.outputTokens, outputTokens),
          reasoningOutputTokens: addDecimalLong(
            previous.reasoningOutputTokens,
            reasoningOutputTokens,
          ),
          estimatedCost: estimateCompatible
            ? addNonNegativeDecimal(previous.estimatedCost, estimatedCost)
            : previous.estimatedCost,
          estimatedCostCurrency:
            previous.providerCalls === 0
              ? estimatedCostCurrency
              : previous.estimatedCostCurrency,
          estimatedCostComplete:
            estimateCompatible &&
            (previous.providerCalls === 0
              ? callEstimateComplete
              : previous.estimatedCostComplete && callEstimateComplete),
          pricingCatalogRevision:
            previous.providerCalls === 0
              ? pricingCatalogRevision
              : previous.pricingCatalogRevision,
          pricingSource:
            previous.providerCalls === 0
              ? pricingSource
              : previous.pricingSource,
          pricingRateBand: !estimateCompatible ? previous.pricingRateBand
            : previous.providerCalls === 0 || previous.pricingRateBand === pricingRateBand
              ? pricingRateBand : "mixed",
          pricingRatedAt: estimateCompatible && pricingRatedAt ? pricingRatedAt : previous.pricingRatedAt,
          contextWindowTokens,
          contextWindowMode,
          promptCacheMode,
          inputTokensReported:
            previous.providerCalls === 0
              ? inputTokensReported
              : previous.inputTokensReported && inputTokensReported,
          cacheReadInputTokensReported:
            previous.providerCalls === 0
              ? cacheReadInputTokensReported
              : previous.cacheReadInputTokensReported &&
                cacheReadInputTokensReported,
          cacheWriteInputTokensReported:
            previous.providerCalls === 0
              ? cacheWriteInputTokensReported
              : previous.cacheWriteInputTokensReported &&
                cacheWriteInputTokensReported,
          outputTokensReported:
            previous.providerCalls === 0
              ? outputTokensReported
              : previous.outputTokensReported && outputTokensReported,
          reasoningOutputTokensReported:
            previous.providerCalls === 0
              ? reasoningOutputTokensReported
              : previous.reasoningOutputTokensReported &&
                reasoningOutputTokensReported,
          latestCallSettled: settled,
          latestCallTerminationKind: terminationKind,
          latestCallFailureCode: failureCode,
          latestCallEmittedEvent: emittedEvent,
          latestCallProviderResponseObserved: providerResponseObserved,
          latestCallCancellationRequested: cancellationRequested,
          latestInputTokens: inputTokens,
          latestCacheReadInputTokens: cacheReadInputTokens,
          latestCacheWriteInputTokens: cacheWriteInputTokens,
          latestOutputTokens: outputTokens,
          latestReasoningOutputTokens: reasoningOutputTokens,
          latestInputTokensReported: inputTokensReported,
          latestCacheReadInputTokensReported: cacheReadInputTokensReported,
          latestCacheWriteInputTokensReported: cacheWriteInputTokensReported,
          latestOutputTokensReported: outputTokensReported,
          latestReasoningOutputTokensReported: reasoningOutputTokensReported,
          providerCalls: calls,
          unsettledProviderCalls:
            previous.unsettledProviderCalls + (settled ? 0 : 1),
          requestTransitions:
            previous.requestTransitions + (requestShape === "INITIAL" ? 0 : 1),
          appendOnlyRequestTransitions:
            previous.appendOnlyRequestTransitions +
            (requestShape === "APPEND_ONLY" ? 1 : 0),
          requestShapeChanges:
            previous.requestShapeChanges + (requestShape === "CHANGED" ? 1 : 0),
          requestShapeChangeReasons: Object.freeze(
            Array.from(
              new Set([
                ...previous.requestShapeChangeReasons,
                ...requestShapeReasons,
              ]),
            ).sort(),
          ),
          ...(firstEvent === undefined
            ? {}
            : {
                firstEventP95Millis: recordP95(
                  this.providerFirstEventMillisByRun,
                  event.runId,
                  firstEvent,
                ),
              }),
          ...(completion === undefined
            ? {}
            : {
                completionP95Millis: recordP95(
                  this.providerCompletionMillisByRun,
                  event.runId,
                  completion,
                ),
              }),
        },
      };
    });
  }

  terminalEvidenceRejected(event: AppEvent, detail: string): void {
    this.clearModelActivity(event.runId);
    this.finalizationRunId = "";
    this.retractedAssistant = undefined;
    this.store.clearLiveAssistant();
    this.assistantFinalizedRuns.add(event.runId);
    this.settledRuns.add(event.runId);
    this.approvalByToolCall.clear();
    this.deniedApprovalToolCalls.clear();
    this.questionByToolCall.clear();
    this.currentRunId = "";
    this.store.applyAuthoritative((current) => ({
      ...current,
      phase: "failed",
      pendingApprovals: [],
      pendingQuestions: [],
      committedRows: appendOrReplace(
        settleTransientRows(current.committedRows, event.runId, "FAILED"),
        {
          id: `terminal-evidence-rejected:${event.runId}`,
          kind: "notice",
          sessionId: event.sessionId,
          runId: event.runId,
          occurredAt: event.occurredAt,
          tone: "warning",
          title: "",
          titleCopy: { key: "timeline.notice.terminalEvidenceRejectedTitle" },
          detail: boundedDisplay(detail, 1_024),
          detailCopy: { key: "timeline.notice.terminalEvidenceRejectedDetail" },
        },
      ),
      runArtifacts: emptyRunArtifacts(),
      verification: {
        status: "partial",
        summary: "",
        required: false,
        relation: "UNKNOWN",
        kind: "UNKNOWN",
        commandDigest: "",
        workspaceDigest: "",
        currentWorkspaceDigest: "",
        scopeComplete: false,
        evidenceComplete: false,
        artifacts: [],
        attempts: [],
      },
    }));
  }

  private assistantDelta(event: AppEvent, delta: string): void {
    const turnKey = assistantTurnKey(event);
    if (
      delta.length === 0 ||
      this.assistantFinalizedRuns.has(event.runId) ||
      this.committedAssistantTurns.has(turnKey)
    )
      return;
    let runTurns = this.assistantTurnsByRun.get(event.runId);
    if (runTurns === undefined) {
      runTurns = new Set();
      this.assistantTurnsByRun.set(event.runId, runTurns);
    }
    runTurns.add(turnKey);
    this.explorationGroupByRun.delete(event.runId);
    const chunks = this.assistantTextByTurn.get(turnKey);
    if (chunks === undefined) {
      this.assistantTextByTurn.set(turnKey, [delta]);
    } else {
      chunks.push(delta);
    }
    this.store.appendAssistantDelta(
      {
        id: `assistant:${turnKey}`,
        kind: "assistant",
        sessionId: event.sessionId,
        runId: event.runId,
        occurredAt: event.occurredAt,
        phase: "commentary",
        streaming: true,
      },
      delta,
    );
  }

  private commitAssistantTurn(event: AppEvent): void {
    this.clearModelActivity(event.runId);
    const turnKey = assistantTurnKey(event);
    if (this.committedAssistantTurns.has(turnKey)) return;
    const markdown = this.assistantTextByTurn.get(turnKey)?.join("") ?? "";
    if (markdown.length === 0) return;
    this.committedAssistantTurns.add(turnKey);
    this.store.commitLiveAssistant({
      id: `assistant:${turnKey}`,
      kind: "assistant",
      sessionId: event.sessionId,
      runId: event.runId,
      occurredAt: event.occurredAt,
      phase: "commentary",
      streaming: false,
      markdown,
    });
  }

  private retractAssistantTurn(event: AppEvent): void {
    this.finalizationRunId = event.runId;
    const turnKey = assistantTurnKey(event);
    const rowId = `assistant:${turnKey}`;
    const retracted = this.assistantTextByTurn.get(turnKey)?.join("") ?? "";
    if (retracted.length > 0) this.retractedAssistant = { runId: event.runId, text: retracted };
    this.store.clearLiveAssistant();
    this.store.applyAuthoritative((current) => ({
      ...current,
      committedRows: current.committedRows.filter((row) => row.id !== rowId),
    }));
    this.assistantTextByTurn.delete(turnKey);
    this.committedAssistantTurns.delete(turnKey);
    this.assistantTurnsByRun.get(event.runId)?.delete(turnKey);
  }

  private terminalAssistantChunk(event: AppEvent, chunk: string): void {
    if (chunk.length === 0) return;
    this.terminalAssistantText.set(
      event.runId,
      (this.terminalAssistantText.get(event.runId) ?? "") + chunk,
    );
  }

  private commitTerminalAssistant(event: AppEvent): void {
    this.assistantFinalizedRuns.add(event.runId);
    const markdown = this.terminalAssistantText.get(event.runId) ?? "";
    // terminal/final is authoritative even if assistant/end was lost. Only
    // settle this Run; historical evidence can arrive beside another live Run.
    this.store.clearLiveAssistant(event.runId);
    if (markdown.length === 0) return;
    const alreadyVisible = this.store
      .getSnapshot()
      .committedRows.some(
        (row) =>
          row.kind === "assistant" &&
          row.runId === event.runId &&
          row.markdown === markdown,
      );
    if (alreadyVisible) {
      this.store.applyAuthoritative((current) => ({
        ...current,
        committedRows: current.committedRows.map((row) =>
          row.kind === "assistant" && row.runId === event.runId && row.markdown === markdown
            ? { ...row, phase: "final" as const }
            : row,
        ),
      }));
      return;
    }
    this.store.applyAuthoritative((current) => ({
      ...current,
      committedRows: appendOrReplace(current.committedRows, {
        id: `assistant:final:${event.runId}`,
        kind: "assistant",
        sessionId: event.sessionId,
        runId: event.runId,
        occurredAt: event.occurredAt,
        phase: "final",
        streaming: false,
        markdown,
      }),
    }));
  }

  private toolActive(event: AppEvent): void {
    // A proposed Tool call is authoritative evidence that this model turn has
    // left generation. Clear the transient model phase even when an
    // assistant/end frame was lost, delayed, or compacted during replay.
    this.clearModelActivity(event.runId);
    if (this.questionByToolCall.has(toolCallKey(event.runId, event.toolCallId))) return;
    const approvalId = this.approvalByToolCall.get(toolCallKey(event.runId, event.toolCallId));
    if (approvalId !== undefined) {
      this.updateGovernedOperation(approvalId, "running");
      return;
    }
    const toolName = stringFact(event.data, "toolName") || "tool";
    const operation = operationFor(
      event.toolCallId,
      toolName,
      "active",
      this.toolInputByCall.get(toolCallKey(event.runId, event.toolCallId)),
    );
    if (isExploration(operation)) {
      this.updateExplorationGroup(event, operation);
      return;
    }
    this.explorationGroupByRun.delete(event.runId);
    this.store.applyAuthoritative((current) => ({
      ...current,
      committedRows: appendOrReplace(current.committedRows, {
        id: `tool:${toolCallKey(event.runId, event.toolCallId)}`,
        kind: "work-group",
        sessionId: event.sessionId,
        runId: event.runId,
        occurredAt: event.occurredAt,
        label: operation.label,
        ...(operation.labelCopy === undefined
          ? {}
          : { labelCopy: operation.labelCopy }),
        status: "active",
        operations: [operation],
      }),
    }));
  }

  private toolFinished(event: AppEvent): void {
    const outcome = stringFact(event.data, "outcome");
    this.recoveredToolOutcomeByCall.set(
      toolCallKey(event.runId, event.toolCallId),
      outcome === "SUCCEEDED"
        ? "succeeded"
        : outcome === "UNKNOWN"
          ? "unknown"
          : "failed",
    );
    if (this.deniedApprovalToolCalls.has(toolCallKey(event.runId, event.toolCallId))) {
      this.store.applyAuthoritative((current) => ({
        ...current,
        committedRows: current.committedRows.filter(
          (row) => row.id !== `tool:${toolCallKey(event.runId, event.toolCallId)}`,
        ),
      }));
      return;
    }
    const interactionId = this.questionByToolCall.get(toolCallKey(event.runId, event.toolCallId));
    if (interactionId !== undefined) {
      const succeeded = outcome === "SUCCEEDED";
      this.store.applyAuthoritative((current) => ({
        ...current,
        phase:
          current.phase === "waiting-for-question" ? "running" : current.phase,
        sessions: projectLiveSessionPhase(
          current.sessions,
          event.sessionId,
          "running",
          "working",
          event.occurredAt,
        ),
        committedRows: current.committedRows.map((row) =>
          row.kind === "question" &&
          row.interactionId === interactionId &&
          !succeeded
            ? { ...row, status: "expired" as const }
            : row,
        ),
        pendingQuestions: current.pendingQuestions.filter(
          (question) => question.interactionId !== interactionId,
        ),
      }));
      this.questionByToolCall.delete(toolCallKey(event.runId, event.toolCallId));
      return;
    }
    const approvalId = this.approvalByToolCall.get(toolCallKey(event.runId, event.toolCallId));
    if (approvalId !== undefined) {
      this.updateGovernedOperation(
        approvalId,
        outcome === "SUCCEEDED"
          ? "succeeded"
          : outcome === "UNKNOWN"
            ? "unknown"
            : "failed",
      );
      this.approvalByToolCall.delete(toolCallKey(event.runId, event.toolCallId));
      return;
    }
    const toolName = stringFact(event.data, "toolName") || "tool";
    const status: OperationPresentation["status"] =
      outcome === "SUCCEEDED"
        ? "success"
        : outcome === "UNKNOWN"
          ? "unknown"
          : "failure";
    const operation = operationFor(
      event.toolCallId,
      toolName,
      status,
      this.toolInputByCall.get(toolCallKey(event.runId, event.toolCallId)),
    );
    if (isExploration(operation)) {
      this.updateExplorationGroup(event, operation);
      return;
    }
    this.explorationGroupByRun.delete(event.runId);
    this.store.applyAuthoritative((current) => {
      const previousRow = current.committedRows.find(
        (row) => row.id === `tool:${toolCallKey(event.runId, event.toolCallId)}`,
      );
      const previousProgress = previousRow?.kind === "work-group"
        ? previousRow.operations.find(
            (candidate) => candidate.id === event.toolCallId,
          )?.progress
        : undefined;
      const settledOperation = previousProgress === undefined
        ? operation
        : { ...operation, progress: previousProgress };
      return {
        ...current,
        committedRows: appendOrReplace(current.committedRows, {
          id: `tool:${toolCallKey(event.runId, event.toolCallId)}`,
          kind: "work-group",
          sessionId: event.sessionId,
          runId: event.runId,
          occurredAt: event.occurredAt,
          label: settledOperation.label,
          ...(settledOperation.labelCopy === undefined
            ? {}
            : { labelCopy: settledOperation.labelCopy }),
          status: "complete",
          operations: [settledOperation],
        }),
      };
    });
  }

  private toolProgress(event: AppEvent): void {
    if (stringFact(event.data, "progressKind") !== "command.output") return;
    const phase = stringFact(event.data, "phase");
    if (phase !== "running" && phase !== "settling") return;
    let progress: ToolProgressView;
    try {
      const elapsedMillis = optionalNonNegativeIntegerFact(event.data, "elapsedMillis");
      const stdoutBytes = optionalNonNegativeIntegerFact(event.data, "stdoutBytes");
      const stderrBytes = optionalNonNegativeIntegerFact(event.data, "stderrBytes");
      if (elapsedMillis === undefined || stdoutBytes === undefined || stderrBytes === undefined) return;
      progress = {
        phase,
        elapsedMillis,
        stdoutBytes,
        stderrBytes,
        stdoutTail: boundedDisplay(stringFact(event.data, "stdoutTail"), 1_400),
        stderrTail: boundedDisplay(stringFact(event.data, "stderrTail"), 1_400),
        stdoutTruncated: booleanStringFact(event.data, "stdoutTruncated"),
        stderrTruncated: booleanStringFact(event.data, "stderrTruncated"),
      };
    } catch {
      return;
    }
    const approvalId = this.approvalByToolCall.get(toolCallKey(event.runId, event.toolCallId));
    this.store.applyAuthoritative((current) => ({
      ...current,
      committedRows: current.committedRows.map((row) => {
        if (approvalId !== undefined && row.kind === "approval" && row.approvalId === approvalId) {
          return row.executionStatus === "running" ? { ...row, progress } : row;
        }
        if (row.runId !== event.runId || row.kind !== "work-group") return row;
        let changed = false;
        const operations = row.operations.map((operation) => {
          if (operation.id !== event.toolCallId || operation.status !== "active") return operation;
          changed = true;
          return { ...operation, progress };
        });
        return changed ? { ...row, operations } : row;
      }),
    }));
  }

  private toolCallDelta(event: AppEvent): void {
    const callId = stringFact(event.data, "callId");
    const index = stringFact(event.data, "index");
    const indexKey = `${event.runId}:${event.turnId}:${index}`;
    const previousKey = this.toolInputKeyByTurnIndex.get(indexKey);
    const resolvedCallKey = callId.length > 0
      ? toolCallKey(event.runId, callId)
      : previousKey ?? `pending:${indexKey}`;
    if (callId.length > 0 && previousKey?.startsWith("pending:") === true && previousKey !== resolvedCallKey) {
      const pending = this.toolInputByCall.get(previousKey);
      if (pending !== undefined) this.toolInputByCall.set(resolvedCallKey, pending);
      this.toolInputByCall.delete(previousKey);
    }
    this.toolInputKeyByTurnIndex.set(indexKey, resolvedCallKey);
    const previous = this.toolInputByCall.get(resolvedCallKey);
    const incoming = stringFact(event.data, "argumentsDelta");
    const argumentsJson = boundedDisplay(
      `${previous?.argumentsJson ?? ""}${incoming}`,
      262_144,
    );
    this.toolInputByCall.set(resolvedCallKey, {
      toolName:
        stringFact(event.data, "toolName") || previous?.toolName || "tool",
      argumentsJson,
      complete: stringFact(event.data, "complete") === "true",
    });
  }

  private inputQueued(event: AppEvent): void {
    const inputId = stringFact(event.data, "messageId");
    const placement = inputPlacement(event);
    if (inputId.length === 0 || placement === undefined) {
      this.noticeCopy(event, "timeline.notice.inputReceiptInvalidTitle");
      return;
    }
    this.store.applyAuthoritative((current) => ({
      ...current,
      pendingInputs: appendOrReplacePendingInput(current.pendingInputs, {
        id: inputId,
        sessionId: event.sessionId,
        runId: event.runId,
        occurredAt: event.occurredAt,
        placement,
        status: "pending",
        preview: stringFact(event.data, "preview"),
        truncated: stringFact(event.data, "truncated") === "true",
        unsafeCharactersReplaced: false,
      }),
    }));
  }

  private inputConsumed(event: AppEvent): void {
    const inputId = stringFact(event.data, "messageId");
    const placement = inputPlacement(event);
    if (inputId.length === 0 || placement === undefined) {
      this.noticeCopy(event, "timeline.notice.inputReceiptInvalidTitle");
      return;
    }
    this.store.applyAuthoritative((current) => {
      const pending = current.pendingInputs.find(
        (input) => input.id === inputId,
      );
      const preview =
        stringFact(event.data, "preview") || pending?.preview || "";
      return {
        ...current,
        pendingInputs: current.pendingInputs.filter(
          (input) => input.id !== inputId,
        ),
        committedRows:
          preview.length === 0
            ? current.committedRows
            : appendOrReplace(current.committedRows, {
                id: `prompt:${inputId}`,
                kind: "user-prompt",
                sessionId: event.sessionId,
                runId: event.runId,
                occurredAt: event.occurredAt,
                text: preview,
              }),
      };
    });
  }

  private updateExplorationGroup(
    event: AppEvent,
    operation: OperationPresentation,
  ): void {
    let groupId = this.explorationGroupByRun.get(event.runId);
    if (groupId === undefined) {
      groupId = `explore:${event.runId}:${++this.explorationGroupSequence}`;
      this.explorationGroupByRun.set(event.runId, groupId);
    }
    const stableGroupId = groupId;
    this.store.applyAuthoritative((current) => {
      const existing = current.committedRows.find(
        (row): row is Extract<TimelineRow, { kind: "work-group" }> =>
          row.id === stableGroupId && row.kind === "work-group",
      );
      const operations = appendOrReplaceOperation(
        existing?.operations ?? [],
        operation,
      );
      const active = operations.some(
        (candidate) => candidate.status === "active",
      );
      return {
        ...current,
        committedRows: appendOrReplace(current.committedRows, {
          id: stableGroupId,
          kind: "work-group",
          sessionId: event.sessionId,
          runId: event.runId,
          occurredAt: existing?.occurredAt ?? event.occurredAt,
          label: "",
          labelCopy: { key: "timeline.exploring" },
          status: active ? "active" : "complete",
          operations,
        }),
      };
    });
  }

  private approvalRequested(event: AppEvent, automatic: boolean): void {
    let evidence;
    try {
      evidence = parseApprovalEvidence(event);
    } catch (cause) {
      this.noticeCopy(
        event,
        "timeline.notice.approvalInvalidTitle",
        undefined,
        cause instanceof Error ? cause.message : "approval evidence error",
      );
      return;
    }
    if (evidence === undefined) {
      this.noticeCopy(
        event,
        "timeline.notice.approvalUnsafeTitle",
        "timeline.notice.approvalUnsafeDetail",
      );
      return;
    }
    const recoveredExecution = this.recoveredToolOutcomeByCall.get(
      toolCallKey(event.runId, event.toolCallId),
    );
    const approval: ApprovalRow = {
      id: `approval:${evidence.approvalId}`,
      kind: "approval",
      sessionId: event.sessionId,
      runId: event.runId,
      occurredAt: event.occurredAt,
      approvalId: evidence.approvalId,
      toolCallId: event.toolCallId,
      toolName: evidence.toolName,
      title: evidence.toolName,
      titleCopy: {
        key: approvalTitleCopyKey(
          evidence.toolName,
          evidence.presentation?.kind,
          automatic ? "autoApproved" : "request",
        ),
      },
      command: evidence.argumentsJson,
      effect: approvalEffectLabel(evidence.toolName, evidence.effect),
      scope: "ONCE",
      scopeCopy: { key: "timeline.scope.once" },
      expiresAt: evidence.expiresAt,
      argumentsSha256: evidence.argumentsSha256,
      summary: evidence.summary,
      targets: evidence.targets,
      cautions: evidence.cautions,
      presentation: evidence.presentation,
      ...(evidence.sessionGrant === undefined
        ? {}
        : { sessionGrant: evidence.sessionGrant }),
      ...(evidence.projectGrant === undefined
        ? {}
        : { projectGrant: evidence.projectGrant }),
      status: "pending",
      executionStatus: automatic
        ? (recoveredExecution ?? "waiting")
        : "waiting",
    };
    this.approvalByToolCall.set(toolCallKey(event.runId, event.toolCallId), evidence.approvalId);
    this.store.applyAuthoritative((current) => ({
      ...current,
      phase: automatic ? current.phase : "waiting-for-approval",
      sessions: automatic
        ? current.sessions
        : projectLiveSessionPhase(
            current.sessions,
            event.sessionId,
            "waiting-for-approval",
            "needs-you",
            event.occurredAt,
          ),
      committedRows: appendOrReplace(
        current.committedRows.filter(
          (row) => row.id !== `tool:${toolCallKey(event.runId, event.toolCallId)}`,
        ),
        approval,
      ),
      pendingApprovals: automatic
        ? current.pendingApprovals
        : appendOrReplaceApproval(current.pendingApprovals, approval),
    }));
  }

  private approvalResolved(event: AppEvent): void {
    let receipt: ApprovalReceiptEvidence;
    try {
      receipt = parseApprovalReceipt(event.data, event);
    } catch (cause) {
      this.noticeCopy(
        event,
        "timeline.notice.receiptInvalidTitle",
        undefined,
        cause instanceof Error ? cause.message : "approval receipt error",
      );
      return;
    }
    this.applyApprovalReceipt(event, receipt, false);
  }

  private questionRequested(event: AppEvent): void {
    const interactionId = stringFact(event.data, "interactionId");
    const question = stringFact(event.data, "question");
    const expiresAt = stringFact(event.data, "expiresAt");
    const options = stringListFact(event.data, "options", 8, 256);
    const allowFreeText = booleanFact(event.data, "allowFreeText");
    if (
      interactionId.length === 0 ||
      question.length === 0 ||
      expiresAt.length === 0 ||
      Number.isNaN(Date.parse(expiresAt)) ||
      (!allowFreeText && options.length === 0)
    ) {
      this.noticeCopy(
        event,
        "timeline.notice.questionUnsafeTitle",
        "timeline.notice.questionUnsafeDetail",
      );
      return;
    }
    const row: QuestionRow = {
      id: `question:${interactionId}`,
      kind: "question",
      sessionId: event.sessionId,
      runId: event.runId,
      occurredAt: event.occurredAt,
      interactionId,
      question,
      options,
      allowFreeText,
      expiresAt,
      status: "pending",
    };
    this.questionByToolCall.set(toolCallKey(event.runId, event.toolCallId), interactionId);
    this.store.applyAuthoritative((current) => ({
      ...current,
      phase: "waiting-for-question",
      sessions: projectLiveSessionPhase(
        current.sessions,
        event.sessionId,
        "waiting-for-question",
        "needs-you",
        event.occurredAt,
      ),
      committedRows: appendOrReplace(
        current.committedRows.filter(
          (item) => item.id !== `tool:${toolCallKey(event.runId, event.toolCallId)}`,
        ),
        row,
      ),
      pendingQuestions: appendOrReplaceQuestion(current.pendingQuestions, row),
    }));
  }

  private questionAnswered(event: AppEvent): void {
    const interactionId = stringFact(event.data, "interactionId");
    const answer = stringFact(event.data, "answer");
    if (interactionId.length === 0 || answer.length === 0) {
      this.noticeCopy(
        event,
        "timeline.notice.questionUnsafeTitle",
        "timeline.notice.questionUnsafeDetail",
      );
      return;
    }
    this.store.applyAuthoritative((current) => ({
      ...current,
      phase: "running",
      sessions: projectLiveSessionPhase(
        current.sessions,
        event.sessionId,
        "running",
        "working",
        event.occurredAt,
      ),
      committedRows: current.committedRows.map((row) =>
        row.kind === "question" && row.interactionId === interactionId
          ? { ...row, status: "answered" as const, answer }
          : row,
      ),
      pendingQuestions: current.pendingQuestions.filter(
        (question) => question.interactionId !== interactionId,
      ),
    }));
  }

  private applyApprovalReceipt(
    event: Pick<AppEvent, "sessionId" | "runId" | "occurredAt">,
    receipt: ApprovalReceiptEvidence,
    restored: boolean,
  ): void {
    const approved = receipt.outcome === "APPROVED";
    this.store.applyAuthoritative((current) => ({
      ...current,
      phase: restored ? current.phase : "running",
      sessions: restored
        ? current.sessions
        : projectLiveSessionPhase(
            current.sessions,
            event.sessionId,
            "running",
            "working",
            event.occurredAt,
          ),
      committedRows: appendOrReplace(
        current.committedRows.filter(
          (row) => (row.kind !== "approval" || row.approvalId !== receipt.approvalId)
            && row.id !== `tool:${toolCallKey(receipt.runId, receipt.toolCallId)}`,
        ),
        this.approvalReceiptRow(
          current.committedRows,
          event,
          receipt,
          restored,
        ),
      ),
      pendingApprovals: current.pendingApprovals.filter(
        (approval) => approval.approvalId !== receipt.approvalId,
      ),
    }));
    if (!approved) {
      this.deniedApprovalToolCalls.add(toolCallKey(receipt.runId, receipt.toolCallId));
      for (const [toolCallId, representedApprovalId] of this
        .approvalByToolCall) {
        if (representedApprovalId === receipt.approvalId)
          this.approvalByToolCall.delete(toolCallId);
      }
    }
  }

  private approvalReceiptRow(
    rows: readonly TimelineRow[],
    event: Pick<AppEvent, "sessionId" | "runId" | "occurredAt">,
    receipt: ApprovalReceiptEvidence,
    restored: boolean,
  ): ApprovalRow {
    const existing = rows.find(
      (row): row is ApprovalRow =>
        row.kind === "approval" && row.approvalId === receipt.approvalId,
    );
    if (
      existing !== undefined &&
      (existing.sessionId !== receipt.sessionId ||
        existing.runId !== receipt.runId ||
        existing.toolCallId !== receipt.toolCallId ||
        existing.toolName !== receipt.toolName ||
        existing.argumentsSha256 !== receipt.argumentsSha256)
    ) {
      throw new Error("Approval receipt disagrees with its displayed request");
    }
    const approved = receipt.outcome === "APPROVED";
    const recoveredExecution = this.recoveredToolOutcomeByCall.get(
      toolCallKey(receipt.runId, receipt.toolCallId),
    );
    const existingExecution = existing?.executionStatus;
    const executionStatus =
      recoveredExecution !== undefined &&
      (existingExecution === undefined ||
        existingExecution === "waiting" ||
        existingExecution === "not-run")
        ? recoveredExecution
        : (existingExecution ??
          recoveredExecution ??
          (restored ? "unknown" : "waiting"));
    return {
      id: `approval:${receipt.approvalId}`,
      kind: "approval",
      sessionId: event.sessionId,
      runId: event.runId,
      occurredAt: existing?.occurredAt ?? receipt.decidedAt,
      approvalId: receipt.approvalId,
      toolCallId: receipt.toolCallId,
      toolName: receipt.toolName,
      title: existing?.title ?? receipt.toolName,
      titleCopy: {
        key: approvalTitleCopyKey(
          receipt.toolName,
          existing?.presentation?.kind,
          approved ? "approved" : "denied",
        ),
      },
      command: existing?.command ?? "",
      effect:
        existing?.effect ??
        approvalEffectLabel(receipt.toolName, receipt.effectKind),
      scope: receipt.scope,
      scopeCopy: { key: approvalScopeCopyKey(receipt.scope) },
      expiresAt: existing?.expiresAt ?? receipt.requestExpiresAt,
      argumentsSha256: receipt.argumentsSha256,
      summary: existing?.summary ?? receipt.toolName,
      summaryCopy: existing?.summaryCopy ?? {
        key: "approval.summary.fingerprint",
        variables: {
          digest: `${receipt.argumentsSha256.slice(0, 12)}…`,
        },
      },
      targets: existing?.targets ?? [],
      cautions: existing?.cautions ?? [],
      ...(existing?.presentation === undefined
        ? {}
        : { presentation: existing.presentation }),
      ...(existing?.sessionGrant === undefined
        ? {}
        : { sessionGrant: existing.sessionGrant }),
      ...(existing?.projectGrant === undefined
        ? {}
        : { projectGrant: existing.projectGrant }),
      status: approved ? "approved" : "denied",
      executionStatus: approved ? executionStatus : "not-run",
      resolution: receipt,
    };
  }

  private updateGovernedOperation(
    approvalId: string,
    executionStatus: ApprovalRow["executionStatus"],
  ): void {
    this.store.applyAuthoritative((current) => ({
      ...current,
      committedRows: current.committedRows.map((row) =>
        row.kind === "approval" && row.approvalId === approvalId
          ? { ...row, executionStatus }
          : row,
      ),
    }));
  }

  private unknown(event: AppEvent): void {
    const approvalId = this.approvalByToolCall.get(toolCallKey(event.runId, event.toolCallId));
    const diagnosticCode = stringFact(event.data, "errorCode");
    const presentation = unknownOutcomePresentation(
      diagnosticCode,
      event.toolCallId.length > 0
        ? "TOOL_OUTCOME_UNKNOWN"
        : "MODEL_OUTCOME_UNKNOWN",
    );
    this.store.applyAuthoritative((current) => {
      let committedRows = settleToolCallUnknown(
        current.committedRows,
        event.runId,
        event.toolCallId,
        approvalId,
      );
      if (approvalId === undefined) {
        committedRows = appendOrReplace(committedRows, {
          id: `unknown:${event.runId}`,
          kind: "unknown",
          sessionId: event.sessionId,
          runId: event.runId,
          occurredAt: event.occurredAt,
          title: "",
          ...(presentation === undefined
            ? {}
            : {
                titleCopy: presentation.title,
                explanationCopy: presentation.detail,
              }),
          explanation: "",
          reasonCode:
            stringFact(event.data, "reasonCode") || "operation.outcome-unknown",
          authoritativeExplanation: stringFact(event.data, "explanation"),
          diagnosticCode,
          diagnostic: stringFact(event.data, "reason"),
          evidence: [],
          reconcileAvailable: true,
        });
      }
      return {
        ...current,
        phase: "unknown",
        sessions: projectLiveSessionPhase(
          current.sessions,
          event.sessionId,
          "unknown",
          "needs-you",
          event.occurredAt,
        ),
        committedRows,
      };
    });
    if (approvalId !== undefined) this.approvalByToolCall.delete(toolCallKey(event.runId, event.toolCallId));
  }

  private noticeCopy(
    event: AppEvent,
    titleKey: string,
    detailKey?: string,
    diagnostic = "",
  ): void {
    const resolvedDetailKey =
      detailKey ??
      (diagnostic.length > 0 ? "notification.operationIncomplete" : undefined);
    this.store.applyAuthoritative((current) => ({
      ...current,
      committedRows: appendOrReplace(current.committedRows, {
        id: `notice:${event.eventId}`,
        kind: "notice",
        sessionId: event.sessionId,
        runId: event.runId,
        occurredAt: event.occurredAt,
        tone: "warning",
        title: "",
        titleCopy: { key: titleKey },
        detail: boundedDisplay(diagnostic, 1_024),
        ...(resolvedDetailKey === undefined
          ? {}
          : { detailCopy: { key: resolvedDetailKey } }),
      }),
    }));
  }

  private runTerminal(
    event: AppEvent,
    delivery?: TerminalDeliveryEvidenceSeed,
    preserveCurrentState = false,
    preserveSessionDisposition = false,
  ): void {
    this.clearModelActivity(event.runId);
    if (this.finalizationRunId === event.runId) this.finalizationRunId = "";
    const status = delivery?.status ?? stringFact(event.data, "status");
    const runtimeReasonCode = stringFact(event.data, "runtimeReasonCode");
    const runtimeTermination = stringFact(event.data, "runtimeTermination");
    const assistantResultAdmitted =
      status === "COMPLETED" || status === "ANSWERED";
    if (assistantResultAdmitted) {
      this.commitTerminalAssistant(event);
    } else {
      this.store.clearLiveAssistant(event.runId);
    }
    this.settledRuns.add(event.runId);
    const phase = terminalPhase(status, event.type);
    const verification = delivery?.verification;
    const verificationRequired = verification?.required ?? false;
    const evidenceComplete = verification?.evidenceComplete ?? false;
    const latestVerificationAttempt = verification?.attempts.at(-1);
    const verificationApplicable =
      delivery !== undefined &&
      ((delivery.status !== "FAILED" && delivery.status !== "CANCELLED") ||
        verificationRequired || latestVerificationAttempt !== undefined);
    const verificationStatus = terminalVerificationStatus({
      deliveryAvailable: delivery !== undefined,
      required: verificationRequired,
      admitted: verification?.admitted === true,
      evidenceComplete,
      ...(latestVerificationAttempt === undefined
        ? {}
        : { latestAttemptOutcome: latestVerificationAttempt.outcome }),
    });
    const productDeliverySummary = delivery?.explanation ?? "";
    const providerOutcomeUnknown =
      delivery?.usage.latestCallTerminationKind === "MODEL_OUTCOME_UNKNOWN";
    const outcomeNeedsReview = delivery?.status === "UNKNOWN" || providerOutcomeUnknown;
    const retractedDraft = outcomeNeedsReview
      && this.retractedAssistant?.runId === event.runId
      ? this.retractedAssistant.text
      : undefined;
    const artifacts = projectTerminalArtifacts(delivery);
    const verificationAttempts =
      verification?.attempts.map((attempt) => ({
        toolCallId: attempt.toolCallId,
        command: attempt.command,
        commandTruncated: attempt.commandTruncated,
        outcome:
          attempt.outcome === "PASSED"
            ? ("passed" as const)
            : attempt.outcome === "FAILED"
              ? ("failed" as const)
              : attempt.outcome === "UNKNOWN"
                ? ("unknown" as const)
                : ("not-accepted" as const),
        ...(attempt.exitCode === undefined
          ? {}
          : { exitCode: attempt.exitCode }),
        durationMillis: attempt.durationMillis,
        kind: attempt.kind,
        commandDigest: attempt.commandDigest,
        reasonCode: attempt.reasonCode,
        authoritativeExplanation: attempt.explanation,
        artifacts: artifacts.filter((artifact) =>
          attempt.artifactUris.includes(artifact.uri),
        ),
      })) ?? [];
    const verificationArtifactUris = new Set(
      verificationAttempts.flatMap((attempt) =>
        attempt.artifacts.map((artifact) => artifact.uri)),
    );
    const verificationArtifacts = artifacts.filter((artifact) =>
      verificationArtifactUris.has(artifact.uri));
    if (!preserveCurrentState) {
      this.approvalByToolCall.clear();
      this.deniedApprovalToolCalls.clear();
      this.questionByToolCall.clear();
      this.currentRunId = "";
    }
    this.store.applyAuthoritative((current) => {
      let committedRows = settleTransientRows(
        assistantResultAdmitted
          ? current.committedRows
          : current.committedRows.filter(
              (row) => row.kind !== "assistant" || row.runId !== event.runId || row.phase === "commentary",
            ),
        event.runId,
        status,
      );
      committedRows = bindTerminalArtifacts(committedRows, event.runId, artifacts);
      const unappliedInputs = current.pendingInputs.filter(
        (input) => input.runId === event.runId,
      );
      if (unappliedInputs.length > 0) {
        committedRows = appendOrReplace(committedRows, {
          id: `inputs-unapplied:${event.runId}`,
          kind: "notice",
          sessionId: event.sessionId,
          runId: event.runId,
          occurredAt: event.occurredAt,
          tone: "warning",
          title: "",
          titleCopy: {
            key: "timeline.notice.inputsUnappliedTitle",
            variables: { count: unappliedInputs.length },
          },
          detail: "",
          detailCopy: { key: "timeline.notice.inputsUnappliedDetail" },
        });
      }
      if (event.type === "run/failed") {
        committedRows = appendOrReplace(committedRows, {
          id: `run-failed:${event.runId}`,
          kind: "notice",
          sessionId: event.sessionId,
          runId: event.runId,
          occurredAt: event.occurredAt,
          tone: "warning",
          title: "",
          titleCopy: {
            key: runtimeFailureTitleKey(runtimeReasonCode, runtimeTermination),
          },
          detail: runtimeFailureDetail(event),
          detailCopy: {
            key: runtimeFailureDetailKey(runtimeReasonCode, runtimeTermination),
          },
          ...providerFailureNoticeAction(runtimeReasonCode, stringFact(event.data, "provider")),
        });
      }
      if (retractedDraft !== undefined) {
        committedRows = appendOrReplace(committedRows, {
          id: `assistant:unverified-draft:${event.runId}`,
          kind: "assistant",
          sessionId: event.sessionId,
          runId: event.runId,
          occurredAt: event.occurredAt,
          phase: "commentary",
          streaming: false,
          markdown: retractedDraft,
        });
      }
      if (verificationApplicable && delivery !== undefined && verificationStatus !== "idle") {
        committedRows = appendOrReplace(committedRows, {
          id: `verification:${event.runId}`,
          kind: "verification",
          sessionId: event.sessionId,
          runId: event.runId,
          occurredAt: event.occurredAt,
          label: "",
          status: verificationStatus,
          deliveryRequired: verificationRequired,
          summary: productDeliverySummary,
          reasonCode: delivery.reasonCode,
          authoritativeSummary: delivery.explanation,
          artifactRefs: verificationArtifacts,
        });
      }
      if (outcomeNeedsReview) {
        const recoveryRequired = current.sessions.some(
          (session) =>
            session.id === event.sessionId &&
            session.continuation === "RECOVERY_REQUIRED",
        );
        const continuationOwnsRecovery = committedRows.some(
          (row) => row.kind === "recovery" && row.sessionId === event.sessionId,
        );
        const existingUnknown = committedRows.find(
          (row) =>
            row.kind === "unknown" && row.id === `unknown:${event.runId}`,
        );
        const diagnosticCode =
          runtimeReasonCode ||
          (providerOutcomeUnknown
            ? delivery?.usage.latestCallFailureCode ?? ""
            : "") ||
          (existingUnknown?.kind === "unknown"
            ? (existingUnknown.diagnosticCode ?? "")
            : "");
        const diagnostic =
          stringFact(event.data, "runtimeReason") ||
          (existingUnknown?.kind === "unknown"
            ? (existingUnknown.diagnostic ?? "")
            : "");
        const presentation = unknownOutcomePresentation(
          diagnosticCode,
          runtimeTermination || delivery.usage.latestCallTerminationKind || "",
        );
        committedRows = appendOrReplace(committedRows, {
          id: `unknown:${event.runId}`,
          kind: "unknown",
          sessionId: event.sessionId,
          runId: event.runId,
          occurredAt: event.occurredAt,
          title: "",
          ...(presentation === undefined
            ? {}
            : {
                titleCopy: presentation.title,
                explanationCopy: presentation.detail,
              }),
          explanation: productDeliverySummary,
          reasonCode: providerOutcomeUnknown
            ? "code.operation-outcome-unknown"
            : delivery.reasonCode,
          authoritativeExplanation: delivery.explanation,
          ...interruptedWorkspaceFacts(delivery),
          ...(diagnosticCode.length > 0 ? { diagnosticCode } : {}),
          ...(diagnostic.length > 0 ? { diagnostic } : {}),
          evidence: artifacts,
          reconcileAvailable: recoveryRequired && !continuationOwnsRecovery,
        });
      }
      committedRows = reconcileContinuationRows(
        committedRows,
        current.sessions.find((session) => session.id === event.sessionId),
      );
      if (preserveCurrentState) {
        return { ...current, committedRows };
      }
      return {
        ...current,
        phase,
        sessions: preserveSessionDisposition
          ? current.sessions
          : current.sessions.map((session) =>
              session.id === event.sessionId
                ? {
                    ...session,
                    phase,
                    updatedAt: event.occurredAt,
                    ...(delivery === undefined
                      ? {
                          workThreadState: "needs-you" as const,
                        }
                      : {
                          taskOutcome: deliveryTaskOutcome(delivery),
                          workThreadState: deliveryWorkThreadState(delivery),
                        }),
                  }
                : session,
            ),
        pendingApprovals: [],
        pendingQuestions: [],
        // Historical settlement predates the authoritative session/open inbox.
        pendingInputs: preserveSessionDisposition ? current.pendingInputs : current.pendingInputs.filter(
          (input) => input.runId !== event.runId,
        ),
        committedRows,
        runArtifacts: {
          runId: event.runId,
          artifacts,
        },
        usage:
          delivery === undefined
            ? emptyUsage()
            : {
                ...(current.usage.runId === event.runId
                  ? current.usage
                  : emptyUsage()),
                runId: event.runId,
                ...delivery.usage,
              },
        verification: verificationApplicable
          ? {
              status: verificationStatus,
              summary:
                delivery === undefined
                  ? stringFact(event.data, "explanation")
                  : productDeliverySummary,
              ...(delivery === undefined
                ? {}
                : {
                    reasonCode: delivery.reasonCode,
                    authoritativeSummary: delivery.explanation,
                  }),
              required: verificationRequired,
              relation: verification?.relation ?? "UNKNOWN",
              kind: verification?.kind ?? "UNKNOWN",
              commandDigest: verification?.commandDigest ?? "",
              workspaceDigest: verification?.workspaceDigest ?? "",
              currentWorkspaceDigest:
                verification?.currentWorkspaceDigest ?? "",
              scopeComplete: verification?.scopeComplete ?? false,
              evidenceComplete,
              artifacts: verificationArtifacts,
              attempts: verificationAttempts,
            }
          : {
              status: "idle",
              summary: "",
              required: false,
              relation: "NONE",
              kind: "NONE",
              commandDigest: "",
              workspaceDigest: "",
              currentWorkspaceDigest:
                verification?.currentWorkspaceDigest ?? "",
              scopeComplete: verification?.scopeComplete ?? false,
              evidenceComplete,
              artifacts: [],
              attempts: [],
            },
      };
    });
    if (this.retractedAssistant?.runId === event.runId) this.retractedAssistant = undefined;
    if (!preserveCurrentState) this.cleanupAssistantRun(event.runId);
  }

  private clearModelActivity(runId: string): void {
    if (this.store.getSnapshot().modelActivity?.runId !== runId) return;
    this.store.applyAuthoritative((current) => {
      const { modelActivity: _modelActivity, ...withoutModelActivity } =
        current;
      return withoutModelActivity;
    });
  }

  private cleanupAssistantRun(runId: string): void {
    for (const turnKey of this.assistantTurnsByRun.get(runId) ?? []) {
      this.assistantTextByTurn.delete(turnKey);
      this.committedAssistantTurns.delete(turnKey);
    }
    this.assistantTurnsByRun.delete(runId);
    this.terminalAssistantText.delete(runId);
    this.providerFirstEventMillisByRun.delete(runId);
    this.providerCompletionMillisByRun.delete(runId);
    for (const [key, callId] of this.toolInputKeyByTurnIndex) {
      if (!key.startsWith(`${runId}:`)) continue;
      this.toolInputKeyByTurnIndex.delete(key);
      this.toolInputByCall.delete(callId);
    }
  }
}

export interface ProjectTaskSearchView {
  readonly workspacePath: string;
  readonly projectName: string;
  readonly current: boolean;
  readonly session: SessionView;
}

export interface ProjectTaskSearchPageView {
  readonly matches: readonly ProjectTaskSearchView[];
  readonly totalMatches: number;
  readonly truncated: boolean;
}

export function projectTaskSearchPageView(
  result: ProjectTaskSearchResult,
  productHost: ProjectionSnapshot["productHost"],
): ProjectTaskSearchPageView {
  return {
    matches: result.matches.map((match) => ({
      workspacePath: match.workspacePath,
      projectName: match.projectName,
      current:
        productHost.available &&
        match.workspacePath === productHost.workspacePath,
      session: sessionViewForProject(
        match.session,
        match.projectName,
        productHost.available &&
          match.workspacePath === productHost.workspacePath
          ? workspaceBranch(productHost)
          : "",
      ),
    })),
    totalMatches: result.totalMatches,
    truncated: result.truncated,
  };
}

// Provider Tool IDs are unique within a Run; history retains many Runs.
function toolCallKey(runId: string, toolCallId: string): string {
  return JSON.stringify([runId, toolCallId]);
}

function booleanStringFact(
  data: Readonly<Record<string, unknown>>,
  name: string,
): boolean {
  const value = stringFact(data, name);
  if (value !== "true" && value !== "false") {
    throw new Error(`${name} is not a canonical boolean`);
  }
  return value === "true";
}

function optionalNonNegativeIntegerFact(
  value: Readonly<Record<string, unknown>>,
  key: string,
): number | undefined {
  const fact = stringFact(value, key);
  if (!/^\d+$/u.test(fact)) return undefined;
  const parsed = Number(fact);
  return Number.isSafeInteger(parsed) ? parsed : undefined;
}

function deliveryTaskOutcome(
  delivery: TerminalDeliveryEvidenceSeed,
): SessionView["taskOutcome"] {
  switch (delivery.status) {
    case "ANSWERED":
      return "answered";
    case "COMPLETED":
      return completedDeliveryOutcome(delivery);
    case "PARTIAL":
      return "incomplete";
    case "UNKNOWN":
      return "unknown";
    case "CANCELLED":
      return "cancelled";
    case "FAILED":
      return "failed";
  }
}

function completedDeliveryOutcome(
  delivery: TerminalDeliveryEvidenceSeed,
): SessionView["taskOutcome"] {
  const verification = delivery.verification;
  if (verification.attempts.at(-1)?.outcome === "FAILED")
    return "changes-verification-failed";
  if (
    verification.admitted &&
    verification.relation === "CURRENT" &&
    verification.scopeComplete &&
    verification.evidenceComplete
  )
    return "changes-ready";
  return "changes-need-verification";
}

function deliveryWorkThreadState(
  delivery: TerminalDeliveryEvidenceSeed,
): SessionView["workThreadState"] {
  const outcome = deliveryTaskOutcome(delivery);
  if (outcome === "answered") return "done";
  if (outcome === "changes-ready")
    return "ready-for-review";
  return "needs-you";
}

function assistantTurnKey(event: AppEvent): string {
  return event.turnId;
}

function inputPlacement(
  event: AppEvent,
): PendingRunInputView["placement"] | undefined {
  const placement = stringFact(event.data, "placement");
  if (placement === "STEERING") return "steering";
  if (placement === "FOLLOW_UP") return "follow-up";
  return undefined;
}

function appendOrReplacePendingInput(
  inputs: readonly PendingRunInputView[],
  input: PendingRunInputView,
): readonly PendingRunInputView[] {
  const index = inputs.findIndex((candidate) => candidate.id === input.id);
  if (index < 0) return [...inputs, input];
  const next = [...inputs];
  next[index] = input;
  return next;
}

function runtimeFailureTitleKey(
  reasonCode: string,
  termination = "",
): string {
  if (reasonCode === "run.cancelled") return "runtime.failure.cancelled";
  const providerFailure = providerFailureKind(reasonCode);
  if (providerFailure !== undefined) return `runtime.failure.${providerFailure}`;
  if (reasonCode === "DEEPSEEK_STREAM_IDLE_TIMEOUT")
    return "runtime.failure.streamIdle";
  if (
    reasonCode === "DEEPSEEK_OUTPUT_LIMIT_EXHAUSTED" ||
    reasonCode === "model.response-truncated"
  ) {
    return "runtime.failure.outputLimit";
  }
  if (/connect/iu.test(reasonCode)) return "runtime.failure.connection";
  if (
    reasonCode === "budget.input-tokens" ||
    reasonCode === "budget.input-messages" ||
    reasonCode === "budget.input-characters"
  )
    return "runtime.failure.contextLimit";
  if (
    reasonCode === "budget.output-tokens" ||
    reasonCode === "budget.output-characters" ||
    reasonCode === "budget.stream-output-characters"
  )
    return "runtime.failure.outputLimit";
  if (
    reasonCode === "budget.duration" ||
    reasonCode === "budget.provider-turns" ||
    reasonCode === "budget.tool-calls"
  )
    return "runtime.failure.workLimit";
  if (reasonCode === "budget.cost") return "runtime.failure.costLimit";
  if (
    reasonCode === "budget.usage-unreported" ||
    reasonCode === "budget.tokens-unreported" ||
    reasonCode === "budget.usage-overflow"
  )
    return "runtime.failure.usageUnknown";
  if (
    reasonCode === "code.command-timeout-outcome-unknown" ||
    reasonCode === "TOOL_TIMEOUT_OUTCOME_UNKNOWN"
  )
    return "runtime.failure.commandTimeoutUnknown";
  if (
    reasonCode === "TOOL_CANCELLED_OUTCOME_UNKNOWN" ||
    reasonCode === "code.command-interrupted-outcome-unknown"
  )
    return "runtime.failure.cancelledOutcomeUnknown";
  if (
    reasonCode.endsWith("outcome-unknown") ||
    reasonCode === "model.response-status-unknown"
  ) {
    return termination === "TOOL_OUTCOME_UNKNOWN" || reasonCode.startsWith("tool.")
      ? "runtime.failure.toolOutcomeUnknown"
      : "runtime.failure.modelOutcomeUnknown";
  }
  if (termination === "TOOL_FAILURE") return "runtime.failure.toolFailed";
  if (termination === "MODEL_FAILURE") return "runtime.failure.modelFailed";
  if (termination === "TOOL_OUTCOME_UNKNOWN")
    return "runtime.failure.toolOutcomeUnknown";
  if (termination === "MODEL_OUTCOME_UNKNOWN")
    return "runtime.failure.modelOutcomeUnknown";
  if (reasonCode.startsWith("tool.")) return "runtime.failure.toolFailed";
  if (reasonCode.startsWith("model.")) return "runtime.failure.modelFailed";
  if (reasonCode === "approval.expired")
    return "runtime.failure.approvalExpired";
  if (reasonCode === "approval.rejected")
    return "runtime.failure.approvalRejected";
  if (reasonCode === "run.completed")
    return "runtime.failure.incompleteDelivery";
  return "runtime.failure.generic";
}

function runtimeFailureDetailKey(
  reasonCode: string,
  termination = "",
): string {
  if (reasonCode === "run.cancelled") return "runtime.failure.cancelled.detail";
  const providerFailure = providerFailureKind(reasonCode);
  if (providerFailure !== undefined) return `runtime.failure.${providerFailure}.detail`;
  if (reasonCode === "DEEPSEEK_STREAM_IDLE_TIMEOUT")
    return "runtime.failure.streamIdle.detail";
  if (
    reasonCode === "DEEPSEEK_OUTPUT_LIMIT_EXHAUSTED" ||
    reasonCode === "model.response-truncated"
  ) {
    return "runtime.failure.outputLimit.detail";
  }
  if (/connect/iu.test(reasonCode)) return "runtime.failure.connection.detail";
  if (
    reasonCode === "budget.input-tokens" ||
    reasonCode === "budget.input-messages" ||
    reasonCode === "budget.input-characters"
  )
    return "runtime.failure.contextLimit.detail";
  if (
    reasonCode === "budget.output-tokens" ||
    reasonCode === "budget.output-characters" ||
    reasonCode === "budget.stream-output-characters"
  )
    return "runtime.failure.outputLimit.detail";
  if (
    reasonCode === "budget.duration" ||
    reasonCode === "budget.provider-turns" ||
    reasonCode === "budget.tool-calls"
  )
    return "runtime.failure.workLimit.detail";
  if (reasonCode === "budget.cost") return "runtime.failure.costLimit.detail";
  if (
    reasonCode === "budget.usage-unreported" ||
    reasonCode === "budget.tokens-unreported" ||
    reasonCode === "budget.usage-overflow"
  )
    return "runtime.failure.usageUnknown.detail";
  if (
    reasonCode === "code.command-timeout-outcome-unknown" ||
    reasonCode === "TOOL_TIMEOUT_OUTCOME_UNKNOWN"
  )
    return "runtime.failure.commandTimeoutUnknown.detail";
  if (
    reasonCode === "TOOL_CANCELLED_OUTCOME_UNKNOWN" ||
    reasonCode === "code.command-interrupted-outcome-unknown"
  )
    return "runtime.failure.cancelledOutcomeUnknown.detail";
  if (
    reasonCode.endsWith("outcome-unknown") ||
    reasonCode === "model.response-status-unknown"
  ) {
    return termination === "TOOL_OUTCOME_UNKNOWN" || reasonCode.startsWith("tool.")
      ? "runtime.failure.toolOutcomeUnknown.detail"
      : "runtime.failure.modelOutcomeUnknown.detail";
  }
  if (termination === "TOOL_FAILURE") return "runtime.failure.toolFailed.detail";
  if (termination === "MODEL_FAILURE") return "runtime.failure.modelFailed.detail";
  if (termination === "TOOL_OUTCOME_UNKNOWN")
    return "runtime.failure.toolOutcomeUnknown.detail";
  if (termination === "MODEL_OUTCOME_UNKNOWN")
    return "runtime.failure.modelOutcomeUnknown.detail";
  if (reasonCode.startsWith("tool."))
    return "runtime.failure.toolFailed.detail";
  if (reasonCode.startsWith("model."))
    return "runtime.failure.modelFailed.detail";
  if (reasonCode === "approval.expired")
    return "runtime.failure.approvalExpired.detail";
  if (reasonCode === "approval.rejected")
    return "runtime.failure.approvalRejected.detail";
  if (reasonCode === "run.completed")
    return "runtime.failure.incompleteDelivery.detail";
  return "runtime.failure.generic.detail";
}

function interruptedWorkspaceFacts(delivery: TerminalDeliveryEvidenceSeed): {
  readonly deliveryFactCopies?: readonly ProjectionCopyRef[];
} {
  if (delivery.status !== "UNKNOWN" || delivery.reasonCode !== "code.operation-outcome-unknown"
      || delivery.runtimeTermination !== "MODEL_OUTCOME_UNKNOWN" || !delivery.eventProjectionComplete
      || delivery.changeCount !== 0 || delivery.verification.relation === "UNKNOWN"
      || (!delivery.changeEvidenceTruncated && (delivery.verification.currentWorkspaceDigest === ""
        || (!delivery.verification.evidenceComplete && delivery.execution.complete)))
      || delivery.execution.commandOccurrences.some((command) => command.settlementStage !== "SETTLED")) {
    return {};
  }
  const facts: ProjectionCopyRef[] = [{
    key: delivery.changeEvidenceTruncated
      ? "runtime.failure.workspace.incomplete" : "runtime.failure.workspace.unchanged",
  }];
  if (!delivery.execution.complete) {
    facts.push({ key: "runtime.failure.command.incomplete" });
  } else if (delivery.execution.commandOccurrences.length === 0) {
    facts.push({ key: "runtime.failure.command.none" });
  }
  return { deliveryFactCopies: facts };
}

function unknownOutcomePresentation(
  reasonCode: string,
  termination: string,
): {
  readonly title: ProjectionCopyRef;
  readonly detail: ProjectionCopyRef;
} | undefined {
  if (
    reasonCode.length === 0 &&
    termination !== "TOOL_OUTCOME_UNKNOWN" &&
    termination !== "MODEL_OUTCOME_UNKNOWN"
  ) {
    return undefined;
  }
  return {
    title: { key: runtimeFailureTitleKey(reasonCode, termination) },
    detail: { key: runtimeFailureDetailKey(reasonCode, termination) },
  };
}

function runtimeFailureDetail(event: AppEvent): string {
  const code = stringFact(event.data, "runtimeReasonCode");
  const reason =
    stringFact(event.data, "runtimeReason") ||
    stringFact(event.data, "explanation");
  if (reason.length === 0) return code;
  return code.length === 0 ? reason : `${reason} (${code})`;
}

function sessionView(
  session: SessionSummary,
  productHost: ProjectionSnapshot["productHost"],
): SessionView {
  return sessionViewForProject(
    session,
    productHost.available ? productHost.workspaceName : "",
    productHost.available
      ? workspaceBranch(productHost)
      : session.forkedFromSessionId.length > 0
        ? "Recovery/Fork"
        : "",
  );
}

function sessionViewForProject(
  session: SessionSummary,
  repository: string,
  branch: string,
): SessionView {
  return {
    id: session.sessionId,
    title: session.title,
    executionEnvironment: session.executionEnvironment === "WORKTREE" ? "worktree" : "local",
    repository,
    branch: session.executionEnvironment === "WORKTREE" ? "Worktree" : branch,
    updatedAt: session.updatedAt,
    phase: restoredSessionPhase(session),
    provider: session.provider,
    model: session.model,
    reasoningEffort: session.reasoningEffort,
    continuation: session.continuation,
    forkedFromSessionId: session.forkedFromSessionId,
    forkedFromVersion: session.forkedFromVersion,
    taskOutcome: taskOutcome(session.taskOutcome),
    workThreadState: workThreadState(session),
  };
}

function taskOutcome(
  outcome: SessionSummary["taskOutcome"],
): SessionView["taskOutcome"] {
  switch (outcome) {
    case "UNAVAILABLE":
      return "unavailable";
    case "ANSWERED":
      return "answered";
    case "CHANGES_READY":
      return "changes-ready";
    case "CHANGES_NEED_VERIFICATION":
      return "changes-need-verification";
    case "CHANGES_VERIFICATION_FAILED":
      return "changes-verification-failed";
    case "DELIVERED":
      return "delivered";
    case "REVERTED":
      return "reverted";
    case "INCOMPLETE":
      return "incomplete";
    case "UNKNOWN":
      return "unknown";
    case "CANCELLED":
      return "cancelled";
    case "FAILED":
      return "failed";
  }
}

function workThreadState(
  session: SessionSummary,
): SessionView["workThreadState"] {
  if (
    session.continuation !== "NORMAL" ||
    session.taskOutcome === "INCOMPLETE" ||
    session.taskOutcome === "UNKNOWN" ||
    session.taskOutcome === "CANCELLED" ||
    session.taskOutcome === "FAILED" ||
    session.taskOutcome === "CHANGES_NEED_VERIFICATION" ||
    session.taskOutcome === "CHANGES_VERIFICATION_FAILED"
  )
    return "needs-you";
  if (
    session.taskOutcome === "ANSWERED" ||
    session.taskOutcome === "DELIVERED" ||
    session.taskOutcome === "REVERTED"
  )
    return "done";
  if (
    session.taskOutcome === "CHANGES_READY" ||
    session.completion === "COMPLETED"
  )
    return "ready-for-review";
  return "needs-you";
}

function restoredSessionPhase(session: SessionSummary): WorkbenchPhase {
  // The outcome is the durable product fact. Some Host summaries publish a
  // terminal outcome before the generic completion marker is materialized;
  // retaining `idle` in that window makes the rail, task switching, and
  // resume surface disagree about the same completed task.
  if (session.taskOutcome === "ANSWERED") return "answered";
  if (session.completion === "COMPLETED") {
    return "completed";
  }
  if (session.taskOutcome === "UNKNOWN") return "unknown";
  if (session.taskOutcome === "CANCELLED") return "cancelled";
  if (session.taskOutcome === "FAILED") return "failed";
  return "partial";
}

function isMoreSpecificIncompletePhase(phase: WorkbenchPhase): boolean {
  return (
    phase === "running" ||
    phase === "waiting-for-approval" ||
    phase === "waiting-for-question" ||
    phase === "cancelling" ||
    phase === "unknown" ||
    phase === "cancelled" ||
    phase === "failed"
  );
}

function isTransientActivePhase(phase: WorkbenchPhase): boolean {
  return (
    phase === "running" ||
    phase === "waiting-for-approval" ||
    phase === "waiting-for-question" ||
    phase === "cancelling"
  );
}

function projectLiveSessionPhase(
  sessions: readonly SessionView[],
  sessionId: string,
  phase: SessionView["phase"],
  workThreadState: SessionView["workThreadState"],
  updatedAt: string,
): readonly SessionView[] {
  return sessions.map((session) =>
    session.id === sessionId
      ? { ...session, phase, workThreadState, updatedAt }
      : session,
  );
}

function workspaceBranch(
  productHost: ProjectionSnapshot["productHost"],
): string {
  return productHost.branch;
}

function appendOrReplace(
  rows: readonly TimelineRow[],
  incoming: TimelineRow,
): readonly TimelineRow[] {
  const index = rows.findIndex((row) => row.id === incoming.id);
  if (index < 0) return [...rows, incoming];
  return rows.map((row, rowIndex) => (rowIndex === index ? incoming : row));
}

function chronologicalRows(
  rows: readonly TimelineRow[],
): readonly TimelineRow[] {
  return rows
    .map((row, index) => ({ row, index }))
    .sort((left, right) => {
      const time =
        Date.parse(left.row.occurredAt) - Date.parse(right.row.occurredAt);
      return time === 0 ? left.index - right.index : time;
    })
    .map(({ row }) => row);
}

function reconcileContinuationRows(
  rows: readonly TimelineRow[],
  session: SessionView | undefined,
): readonly TimelineRow[] {
  if (session === undefined) return rows;
  const withoutContinuation = rows
    .filter((row) => row.kind !== "recovery")
    .map((row) =>
      row.kind === "unknown" && row.sessionId === session.id
        ? { ...row, reconcileAvailable: false }
        : row,
    );
  // Recovery is an idle admission concern. Once a Run is active, presenting
  // the retained continuation marker would create two contradictory primary
  // states: "working" and "resume".
  if (
    session.continuation === "NORMAL" ||
    session.phase === "running" ||
    session.phase === "cancelling" ||
    session.phase === "waiting-for-approval" ||
    session.phase === "waiting-for-question"
  )
    return withoutContinuation;
  const prepared = session.continuation === "RECOVERY";
  return [
    ...withoutContinuation,
    {
      id: prepared
        ? `recovery-prepared:${session.id}`
        : `recovery-required:${session.id}`,
      kind: "recovery",
      sessionId: session.id,
      runId: "",
      occurredAt: session.updatedAt,
      title: "",
      titleCopy: {
        key: prepared
          ? "timeline.recovery.preparedTitle"
          : "timeline.recovery.requiredTitle",
      },
      summary: "",
      summaryCopy: {
        key: prepared
          ? "timeline.recovery.preparedSummary"
          : "timeline.recovery.requiredSummary",
      },
      status: "available",
      prepareAvailable: !prepared,
    },
  ];
}

function appendOrReplaceApproval(
  approvals: readonly ApprovalRow[],
  incoming: ApprovalRow,
): readonly ApprovalRow[] {
  const index = approvals.findIndex(
    (approval) => approval.approvalId === incoming.approvalId,
  );
  if (index < 0) return [...approvals, incoming];
  return approvals.map((approval, approvalIndex) =>
    approvalIndex === index ? incoming : approval,
  );
}

function appendOrReplaceQuestion(
  questions: readonly QuestionRow[],
  incoming: QuestionRow,
): readonly QuestionRow[] {
  const index = questions.findIndex(
    (question) => question.interactionId === incoming.interactionId,
  );
  if (index < 0) return [...questions, incoming];
  return questions.map((question, questionIndex) =>
    questionIndex === index ? incoming : question,
  );
}

function appendOrReplaceOperation(
  operations: readonly OperationPresentation[],
  incoming: OperationPresentation,
): readonly OperationPresentation[] {
  const index = operations.findIndex(
    (operation) => operation.id === incoming.id,
  );
  if (index < 0) return [...operations, incoming];
  return operations.map((operation, operationIndex) =>
    operationIndex === index ? incoming : operation,
  );
}

interface ToolInputPresentation {
  readonly toolName: string;
  readonly argumentsJson: string;
  readonly complete: boolean;
}

function operationFor(
  id: string,
  toolName: string,
  status: OperationPresentation["status"],
  input?: ToolInputPresentation,
): OperationPresentation {
  const normalized = toolName.toLowerCase();
  const kind: OperationPresentation["kind"] = normalized.includes("read")
    ? "read"
    : normalized.includes("search") || normalized.includes("grep")
      ? "search"
      : normalized.includes("list")
        ? "list"
        : "other";
  const presentation = toolPresentation(normalized, input);
  return {
    id,
    kind,
    label: toolName,
    labelCopy: presentation.labelCopy ?? {
      key: toolLabelCopyKey(kind, toolName),
    },
    primaryPath: presentation.primary,
    summary: presentation.summary,
    ...(presentation.summaryCopy === undefined
      ? {
          summaryCopy: {
            key:
              status === "active"
                ? "timeline.operation.active"
                : status === "success"
                  ? "timeline.operation.success"
                  : status === "failure"
                    ? "timeline.status.failure"
                    : status === "partial"
                      ? "timeline.status.partial"
                      : "timeline.status.unknown",
          },
        }
      : { summaryCopy: presentation.summaryCopy }),
    status,
    smallFacts: presentation.facts,
    artifactRefs: [],
  };
}

function toolPresentation(
  toolName: string,
  input?: ToolInputPresentation,
): {
  readonly primary: string;
  readonly summary: string;
  readonly labelCopy?: ProjectionCopyRef;
  readonly summaryCopy?: ProjectionCopyRef;
  readonly facts: readonly string[];
} {
  const empty = { primary: "", summary: "", facts: [] as readonly string[] };
  if (input === undefined || input.argumentsJson.length === 0) return empty;
  let parsed: unknown;
  try {
    parsed = JSON.parse(input.argumentsJson);
  } catch {
    return empty;
  }
  if (!isPlainRecord(parsed)) return empty;
  if (toolName === "edit_file" || toolName === "write_file") {
    const path = recordText(parsed, "path");
    return {
      primary: boundedDisplay(path, 1_024),
      summary: "",
      summaryCopy: {
        key: "approval.summary.fileCount",
        variables: { count: path.length > 0 ? 1 : 0 },
      },
      facts: [],
    };
  }
  if (toolName === "apply_patch") {
    const files = Array.isArray(parsed.files)
      ? parsed.files
          .map((value) =>
            isPlainRecord(value) ? recordText(value, "path") : "",
          )
          .filter((value) => value.length > 0)
          .slice(0, 32)
      : [];
    return {
      primary: files.length === 1 ? boundedDisplay(files[0] ?? "", 1_024) : "",
      summary: "",
      summaryCopy: {
        key: "approval.summary.fileCount",
        variables: { count: files.length },
      },
      facts:
        files.length === 1
          ? []
          : files.map((path) => boundedDisplay(path, 1_024)),
    };
  }
  if (toolName === "run_command") {
    const shell = recordText(parsed, "shell");
    const argv = recordStringArray(parsed, "argv", 64);
    const command = shell || argv.map(shellDisplayArgument).join(" ");
    const cwd = recordText(parsed, "cwd");
    return {
      primary: boundedDisplay(command, 2_048),
      summary: "",
      labelCopy: commandLabelCopy(command),
      facts: cwd.length === 0 ? [] : [boundedDisplay(cwd, 512)],
    };
  }
  if (toolName === "read_files") {
    const files = Array.isArray(parsed.files)
      ? parsed.files
          .map((value) =>
            isPlainRecord(value) ? recordText(value, "path") : "",
          )
          .filter((value) => value.length > 0)
          .slice(0, 8)
      : [];
    return {
      primary: files.length === 1 ? (files[0] ?? "") : "",
      summary: "",
      ...(files.length > 1
        ? {
            summaryCopy: {
              key: "timeline.filesRead",
              variables: { count: files.length },
            },
          }
        : {}),
      facts: files,
    };
  }
  if (toolName.includes("read")) {
    const path = recordText(parsed, "path");
    const start = recordFiniteNumber(parsed, "startLine");
    const maxLines = recordFiniteNumber(parsed, "maxLines");
    const end =
      start !== undefined && maxLines !== undefined
        ? start + maxLines - 1
        : undefined;
    return {
      primary: boundedDisplay(path, 1_024),
      summary: "",
      ...(start === undefined
        ? {}
        : {
            summaryCopy: {
              key:
                end === undefined
                  ? "timeline.fact.line"
                  : "timeline.fact.lines",
              variables: end === undefined ? { line: start } : { start, end },
            },
          }),
      facts: [],
    };
  }
  if (toolName.includes("search") || toolName.includes("grep")) {
    const query = recordText(parsed, "query");
    const path = recordText(parsed, "path");
    const glob = recordText(parsed, "glob");
    return {
      primary: boundedDisplay(query, 1_024),
      summary: "",
      facts: [path, glob].filter((value) => value.length > 0),
    };
  }
  if (toolName.includes("list")) {
    const path = recordText(parsed, "path") || ".";
    const glob = recordText(parsed, "glob");
    return {
      primary: boundedDisplay(path, 1_024),
      summary: "",
      facts: glob.length > 0 ? [glob] : [],
    };
  }
  return empty;
}

function commandLabelCopy(command: string): ProjectionCopyRef {
  const normalized = command.toLowerCase();
  if (/\b(test|tests|verify)\b/u.test(normalized))
    return { key: "timeline.tool.runTests" };
  if (/\b(build|compile|package|assemble)\b/u.test(normalized))
    return { key: "timeline.tool.build" };
  if (/\b(lint|check|format|fmt|typecheck)\b/u.test(normalized))
    return { key: "timeline.tool.check" };
  return { key: "timeline.tool.runCommand" };
}

function isExploration(operation: OperationPresentation): boolean {
  return (
    operation.kind === "read" ||
    operation.kind === "search" ||
    operation.kind === "list"
  );
}

function toolLabelCopyKey(
  kind: OperationPresentation["kind"],
  fallback: string,
): string {
  const normalized = fallback.toLowerCase();
  if (normalized === "write_file") return "timeline.tool.writeFile";
  if (normalized === "edit_file" || normalized === "apply_patch") return "timeline.tool.applyPatch";
  if (normalized === "run_command") return "timeline.tool.runCommand";
  if (normalized === "read_files") return "timeline.tool.readFiles";
  switch (kind) {
    case "read":
      return "timeline.tool.read";
    case "search":
      return "timeline.tool.search";
    case "list":
      return "timeline.tool.list";
    case "other":
      return "timeline.tool.other";
  }
}

function approvalEffectLabel(toolName: string, fallback: string): string {
  if (toolName === "edit_file" || toolName === "write_file" || toolName === "apply_patch")
    return "WORKSPACE_WRITE";
  if (toolName === "run_command") return "LOCAL_COMMAND";
  return fallback || "GOVERNED_OPERATION";
}

function diffUnavailableReasonCopy(reasonCode: string): ProjectionCopyRef {
  switch (reasonCode) {
    case "code.diff-opening-content-unavailable":
      return { key: "review.diff.reason.openingContentUnavailable" };
    case "code.diff-current-content-unavailable":
      return { key: "review.diff.reason.currentContentUnavailable" };
    case "code.diff-line-budget-exceeded":
      return { key: "review.diff.reason.lineBudgetExceeded" };
    case "code.diff-artifact-retention-failed":
      return { key: "review.diff.reason.artifactRetentionFailed" };
    default:
      return { key: "review.diff.reason.unavailable" };
  }
}

function approvalTitleCopyKey(
  toolName: string,
  presentationKind:
    NonNullable<ApprovalRow["presentation"]>["kind"] | undefined,
  state: "request" | "autoApproved" | "approved" | "denied",
): string {
  const action =
    presentationKind === "run-command" || toolName === "run_command"
      ? "runCommand"
      : presentationKind === "apply-patch" ||
          toolName === "edit_file" ||
          toolName === "write_file" ||
          toolName === "apply_patch"
        ? "applyPatch"
        : "generic";
  return state === "request"
    ? `approval.request.${action}`
    : state === "autoApproved"
      ? `approval.autoApproved.${action}`
      : `approval.resolved.${state}.${action}`;
}

function approvalScopeCopyKey(scope: ApprovalReceiptEvidence["scope"]): string {
  switch (scope) {
    case "ONCE":
      return "timeline.scope.once";
    case "SESSION":
      return "timeline.scope.session";
    case "PROJECT":
      return "timeline.scope.project";
  }
}

function pendingSessionInputStatus(
  status: SessionInputItem["status"],
): PendingRunInputView["status"] {
  switch (status) {
    case "PENDING":
      return "pending";
    case "CLAIMED":
      return "claimed";
    case "RECONCILING":
      return "reconciling";
    case "PAUSED":
      return "paused";
    case "NOT_APPLIED":
      return "not-applied";
    case "CONSUMED":
    case "DISCARDED":
      throw new Error(
        `Terminal Session input leaked into pending projection: ${status}`,
      );
  }
}
