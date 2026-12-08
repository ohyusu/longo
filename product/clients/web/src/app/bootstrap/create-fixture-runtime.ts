
import {
  secureRandomUuid,
} from "@ohyusu/longo-app-client/client";
import type {
  SessionInputItem,
  SessionInputMutationOutcome,
  SessionInputMutationResult,
  TerminalSnapshot,
} from "@ohyusu/longo-app-client/client";

import {
  promptDraftToPlainText,
  type PromptAttachment,
  type PromptDraft,
} from "@ohyusu/longo-app-client/prompt";
import { ProjectionStore } from "@ohyusu/longo-app-client/projection";
import type {
  ProjectionSnapshot,
} from "@ohyusu/longo-app-client/projection";
import type { PromptAttachmentInput } from "@/product/composer/composer-panel";

import { ProductNoticeStore } from "@/product/notifications/product-notice-store";
import {
  createDefaultProductState,
  reusableProductSubmissionId,
  productSubmissionSessionId,
  productSubmissionModelProfileId,
} from "@/product/state/product-state";

import {
  createChangesReadyFixture,
  createFileLinkFixture,
  createFixtureFilePreview,
  createCodeMarkdownFixture,
  createCriticalContextFixture,
  createContextPressureFixture,
  createDeliveredFixture,
  createDeliveryReadyFixture,
  createEmptyWorkbenchFixture,
  createInterruptedChangesFixture,
  createLongApprovalFixture,
  createLongTimelineFixture,
  createMultiApprovalFixture,
  createSettledApprovalFixture,
  createPagedTaskDirectoryFixture,
  createParallelTasksFixture,
  createQuestionWorkbenchFixture,
  createPreparedRecoveryFixture,
  createActiveRecoveryFixture,
  createRunningWorkbenchFixture,
  createRateLimitedFixture,
  createProviderRejectedFixture,
  createStreamingTimelineFixture,
  createUnverifiedFixture,
  createUnknownDiagnosticFixture,
  createWorkbenchFixture,
} from "@/projection/fixtures/workbench-fixture";
import {
  createHugeOutputFixture,
  createLargeReviewFixture,
} from "@/projection/fixtures/resource-boundary-fixtures";

import {
  fixtureSessionSnapshots,
  retargetFixtureSession,
} from "./fixture-session-snapshots";

import { bindComposerAdmission, retainedComposerAdmission } from "./prepared-composer-admission";
import { sameProductDraft } from "./product-state-persistence";
import type { LegacyAppRuntime } from "./create-app-runtime";
import type { RendererBootstrap } from "./authenticate-browser";

export async function createFixtureRuntime(bootstrap: RendererBootstrap): Promise<LegacyAppRuntime> {
  const fixtureName = new URLSearchParams(window.location.search).get("fixture");
  const pagedTimeline = import.meta.env.DEV && fixtureName === "history-paged"
    ? createLongTimelineFixture(160)
    : undefined;
  const fixture = pagedTimeline !== undefined
      ? { ...pagedTimeline, committedRows: pagedTimeline.committedRows.slice(80) }
    : fixtureName === "long" ? createLongTimelineFixture(1_000)
    : fixtureName === "streaming" ? createStreamingTimelineFixture()
    : fixtureName === "rate-limited" ? createRateLimitedFixture()
    : fixtureName === "provider-rejected" ? createProviderRejectedFixture()
    : fixtureName === "running" ? createRunningWorkbenchFixture()
    : fixtureName === "question" ? createQuestionWorkbenchFixture()
    : fixtureName === "file-links" ? createFileLinkFixture()
    : fixtureName === "changes-ready" || fixtureName === "product-state-save-failure"
      ? createChangesReadyFixture()
    : fixtureName === "interrupted-with-changes" ? createInterruptedChangesFixture()
    : fixtureName === "tasks-paged" ? createPagedTaskDirectoryFixture()
    : fixtureName === "delivery-ready" || fixtureName === "delivery-pr-unknown"
      ? createDeliveryReadyFixture()
    : fixtureName === "delivery-committed" || fixtureName === "delivery-recovered"
      ? createDeliveredFixture()
    : fixtureName === "parallel-tasks" ? createParallelTasksFixture()
    : fixtureName === "context-pressure" ? createContextPressureFixture()
    : fixtureName === "context-critical" ? createCriticalContextFixture()
    : fixtureName === "delivery-unknown" || fixtureName === "delivery-stale"
      ? createDeliveryReadyFixture()
    : fixtureName === "empty"
      || fixtureName === "submit-latency"
      || fixtureName === "submit-rejection-latency"
      ? createEmptyWorkbenchFixture()
    : fixtureName === "approval-long" ? createLongApprovalFixture()
    : fixtureName === "approval-multi" ? createMultiApprovalFixture()
    : fixtureName === "approval-settled" ? createSettledApprovalFixture()
    : fixtureName === "unknown-diagnostic" ? createUnknownDiagnosticFixture()
    : fixtureName === "recovery-prepared" ? createPreparedRecoveryFixture()
    : fixtureName === "recovery-active" ? createActiveRecoveryFixture()
    : fixtureName === "markdown-code" ? createCodeMarkdownFixture()
    : fixtureName === "unverified" ? createUnverifiedFixture()
    : fixtureName === "large-review" ? createLargeReviewFixture()
    : fixtureName === "huge-output" ? createHugeOutputFixture()
    : createWorkbenchFixture();
  const projection = new ProjectionStore(fixture, {
    scheduleVolatileCommit: (commit) => window.setTimeout(commit, 32),
  });
  const sessionFixtures = import.meta.env.DEV
    ? new Map(fixtureSessionSnapshots(fixture))
    : new Map<string, ProjectionSnapshot>();
  const fixtureOlderSession = fixtureName === "tasks-paged"
    ? {
        ...fixture.sessions[1]!,
        id: "session-older",
        title: "梳理模型路由与成本边界",
        updatedAt: "2026-08-13T05:30:00Z",
        model: "deepseek-flash",
        taskOutcome: "changes-ready" as const,
        workThreadState: "ready-for-review" as const,
      }
    : undefined;
  if (fixtureOlderSession !== undefined) {
    const olderSnapshot = retargetFixtureSession(
      createDeliveryReadyFixture(),
      fixtureOlderSession.id,
    );
    sessionFixtures.set(
      fixtureOlderSession.id,
      {
        ...olderSnapshot,
        taskBrief: {
          ...olderSnapshot.taskBrief,
          objective: "梳理模型路由与成本边界，并确认 Flash 是默认低成本验证模型。",
        },
        committedRows: olderSnapshot.committedRows.map((row) => row.kind === "assistant"
          ? { ...row, markdown: "模型路由方案已完成：日常验证默认使用 DeepSeek Flash。" }
          : row),
      },
    );
  }
  const notices = new ProductNoticeStore();

  // Development-only interaction adapter over immutable scenario projections.
  // Authenticated execution remains owned by createConnectedRuntime.
  const unavailable = (intent: string) => {
    if (import.meta.env.DEV) console.info(`[fixture] ${intent}`);
  };
  const stageLargePaste = async (text: string): Promise<PromptAttachment | undefined> => {
    if (!import.meta.env.DEV) return undefined;
    const bytes = new Blob([text]).size;
    const identity = "f".repeat(32);
    return {
      id: `product-artifact:${identity}`,
      kind: "pasted-text",
      label: `Pasted text · ${bytes.toLocaleString()} bytes`,
      mediaType: "text/plain",
      bytes,
      artifactUri: `product-artifact://${identity}`,
      preview: text.slice(0, 240),
    };
  };
  const stageTextAttachment = async (
    input: PromptAttachmentInput,
  ): Promise<PromptAttachment | undefined> => {
    if (input.bytes.length === 0) return undefined;
    const identity = crypto.randomUUID().replaceAll("-", "");
    return {
      id: `product-artifact:${identity}`,
      kind: "report",
      label: `${input.label} · ${input.bytes.length.toLocaleString()} bytes`,
      mediaType: input.mediaType,
      bytes: input.bytes.length,
      artifactUri: `product-artifact://${identity}`,
      preview: new TextDecoder().decode(input.bytes.slice(0, 240)),
    };
  };
  const fixtureInputDrafts = new Map<string, PromptDraft>(fixture.pendingInputs.map((input) => [
    input.id,
    {
      version: 1 as const,
      parts: [{ type: "text" as const, text: input.preview }],
      attachments: [],
      metadata: {},
    },
  ]));
  const fixtureSessionInputItem = (
    input: typeof fixture.pendingInputs[number],
    status: SessionInputItem["status"] = input.status === "not-applied"
      ? "NOT_APPLIED"
      : input.status.toUpperCase() as SessionInputItem["status"],
  ): SessionInputItem => ({
    inputId: input.id,
    targetRunId: input.runId,
    placement: input.placement === "steering" ? "STEERING" : "FOLLOW_UP",
    status,
    revision: input.revision ?? 1,
    preview: input.preview,
    previewTruncated: input.truncated,
    unsafeCharactersReplaced: input.unsafeCharactersReplaced,
    createdAt: input.occurredAt,
    updatedAt: input.occurredAt,
  });
  const fixtureMutationResult = (
    sessionId: string,
    inputId: string,
    outcome: SessionInputMutationOutcome,
    current?: SessionInputItem,
  ): SessionInputMutationResult => ({
    sessionId,
    inputId,
    outcome,
    current: current === undefined ? [] : [current],
  });
  const fixturePendingInput = (sessionId: string, inputId: string) =>
    projection.getSnapshot().pendingInputs.find(
      (input) => input.sessionId === sessionId && input.id === inputId,
    );
  let fixtureEarlierHistory = pagedTimeline?.committedRows.slice(0, 80) ?? [];
  let fixtureSubmissionSequence = 0;
  let fixtureStreamingStarted = false;
  let fixtureProductRevision = 0;
  let fixturePreferences = createDefaultProductState("").preferences;
  const fixtureDrafts = new Map<string, PromptDraft>();
  const fixtureTerminalOutput = new Map<string, string>();
  const fixtureTerminals = new Map<string, TerminalSnapshot>();
  let fixtureTerminalSequence = 0;
  const selectFixtureSession = (id: string): boolean => {
    const current = projection.getSnapshot();
    const selected = sessionFixtures.get(id);
    if (selected === undefined || !current.sessions.some((session) => session.id === id)) return false;
    const anotherTaskActive = current.sessions.some((session) => session.id !== id
      && (session.phase === "running" || session.phase === "cancelling"
        || session.phase === "waiting-for-approval"
        || session.phase === "waiting-for-question"));
    projection.applyAuthoritative(() => ({
      ...selected,
      revision: current.revision + 1,
      connection: current.connection,
      productHost: current.productHost,
      projects: current.projects,
      sessions: current.sessions,
      archivedSessions: current.archivedSessions,
      sessionDirectory: current.sessionDirectory,
      ...(anotherTaskActive ? {
        pendingApprovals: current.pendingApprovals,
        pendingQuestions: current.pendingQuestions,
      } : {}),
    }));
    return true;
  };
  if (bootstrap.initialSessionId !== undefined) {
    selectFixtureSession(bootstrap.initialSessionId);
  }
  return {
    projection,
    notices,
    actions: {
      maxActiveRuns: fixtureName === "parallel-tasks" ? 8 : 1,
      planRuns: true,
      ...(fixtureName === "parallel-tasks" ? {
        createManagedWorktree: async (sessionId: string) => {
          unavailable(`worktree:create:${sessionId}`);
          return { sessionId, workspacePath: `/fixture/worktrees/${sessionId}`, repositoryRoot: "/fixture",
            baseBranch: "main", baseCommit: "a".repeat(40), sourceDirty: false };
        },
      } : {}),
      ...(fixtureName === "terminal" ? {
        terminal: {
          listTerminals: async (sessionId: string) => ({
            terminals: [...fixtureTerminals.values()].filter((item) => item.sessionId === sessionId),
          }),
          openTerminal: async (sessionId: string, _columns: number, _rows: number) => {
            const terminalId = `fixture-terminal-${++fixtureTerminalSequence}`;
            const output = "Longo task terminal\r\nfixture$ ";
            const terminal: TerminalSnapshot = {
              terminalId,
              sessionId,
              title: "zsh",
              status: "RUNNING",
              outputCursor: output.length,
              exitCode: -1,
            };
            fixtureTerminalOutput.set(terminalId, output);
            fixtureTerminals.set(terminalId, terminal);
            return { terminal, output, nextCursor: output.length, truncated: false };
          },
          readTerminal: async (terminalId: string, cursor: number, maxCharacters: number) => {
            const terminal = fixtureTerminals.get(terminalId);
            if (terminal === undefined) throw new Error("Fixture terminal is unavailable");
            const output = fixtureTerminalOutput.get(terminalId) ?? "";
            const chunk = output.slice(cursor, cursor + maxCharacters);
            return { terminal, output: chunk, nextCursor: cursor + chunk.length, truncated: false };
          },
          writeTerminal: async (terminalId: string, input: string) => {
            const terminal = fixtureTerminals.get(terminalId);
            if (terminal === undefined || terminal.status !== "RUNNING") {
              return { terminalId, accepted: false };
            }
            const previous = fixtureTerminalOutput.get(terminalId) ?? "";
            const output = `${previous}${input}${input.includes("\r") ? "\r\nfixture$ " : ""}`;
            fixtureTerminalOutput.set(terminalId, output);
            fixtureTerminals.set(terminalId, { ...terminal, outputCursor: output.length });
            return { terminalId, accepted: true };
          },
          resizeTerminal: async (terminalId: string, columns: number, rows: number) => ({
            terminalId,
            columns,
            rows,
            accepted: fixtureTerminals.has(terminalId),
          }),
          closeTerminal: async (terminalId: string) => {
            const closed = fixtureTerminals.delete(terminalId);
            fixtureTerminalOutput.delete(terminalId);
            return { terminalId, closed };
          },
        },
      } : {}),
      selectSession: async (id) => {
        unavailable(`select-session:${id}`);
        return selectFixtureSession(id);
      },
      ensureSessionDiff: async () => true,
      newSession: () => {
        unavailable("new-session");
        projection.applyAuthoritative((current) => {
          const empty = createEmptyWorkbenchFixture();
          const anotherTaskActive = current.sessions.some((session) =>
            session.phase === "running" || session.phase === "cancelling"
              || session.phase === "waiting-for-approval"
              || session.phase === "waiting-for-question");
          return {
            ...empty,
            revision: current.revision + 1,
            connection: current.connection,
            productHost: current.productHost,
            sessions: current.sessions,
            archivedSessions: current.archivedSessions,
            ...(anotherTaskActive ? {
              pendingApprovals: current.pendingApprovals,
              pendingQuestions: current.pendingQuestions,
            } : {}),
          };
        });
      },
      sessionHistoricalFork: true,
      forkSession: async (sourceSessionId: string, sourceVersion = -1) => {
        const current = projection.getSnapshot();
        const source = sessionFixtures.get(sourceSessionId);
        if (source === undefined || current.sessions.every((session) => session.id !== sourceSessionId)) {
          return undefined;
        }
        const targetSessionId = `session_${secureRandomUuid()}`;
        const sourceSummary = current.sessions.find((session) => session.id === sourceSessionId);
        if (sourceSummary === undefined) return undefined;
        const targetSummary = {
          ...sourceSummary,
          id: targetSessionId,
          updatedAt: new Date().toISOString(),
          forkedFromSessionId: sourceSessionId,
          forkedFromVersion: sourceVersion === -1 ? 1 : sourceVersion,
        };
        const targetSnapshot: ProjectionSnapshot = {
          ...source,
          revision: current.revision + 1,
          selectedSessionId: targetSessionId,
          sessions: [targetSummary, ...current.sessions],
          archivedSessions: current.archivedSessions,
        };
        sessionFixtures.set(targetSessionId, targetSnapshot);
        projection.applyAuthoritative(() => ({ ...current, sessions: targetSnapshot.sessions }));
        unavailable(`fork-session:${sourceSessionId}:${targetSessionId}:${sourceVersion}`);
        return targetSessionId;
      },
      loadMoreSessions: async (archived) => {
        if (archived || fixtureOlderSession === undefined) return false;
        await new Promise((resolve) => window.setTimeout(resolve, 80));
        projection.applyAuthoritative((current) => {
          if (current.sessions.some((session) => session.id === fixtureOlderSession.id)) return current;
          const sessions = [...current.sessions, fixtureOlderSession];
          return {
            ...current,
            sessions,
            projects: current.projects.map((project) =>
              project.workspacePath === current.productHost.workspacePath
                ? { ...project, sessions }
                : project),
            sessionDirectory: {
              ...current.sessionDirectory,
              activeTotal: sessions.length,
              activeNextCursor: "",
            },
          };
        });
        unavailable("session-directory:load-earlier");
        return false;
      },
      searchProjectTasks: async (searchQuery, archived) => {
        const current = projection.getSnapshot();
        const normalized = searchQuery.trim().toLocaleLowerCase();
        const candidates = new Map<string, {
          readonly workspacePath: string;
          readonly projectName: string;
          readonly current: boolean;
          readonly session: typeof current.sessions[number];
        }>();
        const add = (workspacePath: string, projectName: string, currentProject: boolean,
          sessions: readonly typeof current.sessions[number][]) => {
          for (const session of sessions) {
            candidates.set(`${workspacePath}\n${session.id}`, {
              workspacePath,
              projectName,
              current: currentProject,
              session,
            });
          }
        };
        add(current.productHost.workspacePath, current.productHost.workspaceName, true,
          archived ? current.archivedSessions : [
            ...current.sessions,
            ...(fixtureOlderSession === undefined ? [] : [fixtureOlderSession]),
          ]);
        if (!archived) {
          for (const project of current.projects) {
            add(project.workspacePath, project.name,
              project.workspacePath === current.productHost.workspacePath, project.sessions);
          }
        }
        const matches = [...candidates.values()].filter((candidate) => [
          candidate.projectName,
          candidate.workspacePath,
          candidate.session.title,
          candidate.session.model,
        ].some((value) => value.toLocaleLowerCase().includes(normalized)));
        const currentMatches = matches.filter((candidate) => candidate.current);
        if (currentMatches.length > 0) {
          projection.applyAuthoritative((snapshot) => {
            const previousCollection = archived ? snapshot.archivedSessions : snapshot.sessions;
            const byIdentity = new Map(previousCollection.map((session) => [session.id, session]));
            for (const match of currentMatches) byIdentity.set(match.session.id, match.session);
            const projectedCollection = [...byIdentity.values()].sort((left, right) => {
              const time = Date.parse(right.updatedAt) - Date.parse(left.updatedAt);
              return time === 0 ? left.id.localeCompare(right.id) : time;
            });
            return archived
              ? { ...snapshot, archivedSessions: projectedCollection }
              : { ...snapshot, sessions: projectedCollection };
          });
        }
        return { matches: matches.slice(0, 30), totalMatches: matches.length, truncated: matches.length > 30 };
      },
      loadEarlierSessionHistory: async () => {
        if (fixtureEarlierHistory.length === 0) return { hasMore: false };
        await new Promise((resolve) => window.setTimeout(resolve, 160));
        const earlier = fixtureEarlierHistory;
        fixtureEarlierHistory = [];
        projection.applyAuthoritative((current) => ({
          ...current,
          committedRows: [...earlier, ...current.committedRows],
        }));
        unavailable("session-history:load-earlier");
        return { hasMore: false };
      },
      renameSession: async (sessionId, title) => {
        projection.applyAuthoritative((current) => ({
          ...current,
          sessions: current.sessions.map((session) => session.id === sessionId
            ? { ...session, title }
            : session),
        }));
        return true;
      },
      archiveSession: async (sessionId, archived) => {
        unavailable(`${archived ? "archive" : "restore"}-session:${sessionId}`);
        const wasSelected = archived && projection.getSnapshot().selectedSessionId === sessionId;
        let fallbackSessionId = "";
        projection.applyAuthoritative((current) => {
          const source = archived ? current.sessions : current.archivedSessions;
          const selected = source.find((session) => session.id === sessionId);
          if (selected === undefined) return current;
          const sessions = archived
            ? current.sessions.filter((session) => session.id !== sessionId)
            : [selected, ...current.sessions];
          const archivedSessions = archived
            ? [selected, ...current.archivedSessions]
            : current.archivedSessions.filter((session) => session.id !== sessionId);
          fallbackSessionId = wasSelected ? sessions[0]?.id ?? "" : current.selectedSessionId;
          return {
            ...current,
            sessions,
            archivedSessions,
            selectedSessionId: fallbackSessionId,
          };
        });
        if (wasSelected && fallbackSessionId.length > 0) selectFixtureSession(fallbackSessionId);
        return true;
      },
      deleteSession: async (sessionId) => {
        unavailable(`delete-session:${sessionId}`);
        const wasSelected = projection.getSnapshot().selectedSessionId === sessionId;
        let fallbackSessionId = "";
        projection.applyAuthoritative((current) => {
          const sessions = current.sessions.filter((session) => session.id !== sessionId);
          const archivedSessions = current.archivedSessions.filter((session) => session.id !== sessionId);
          fallbackSessionId = wasSelected ? sessions[0]?.id ?? "" : current.selectedSessionId;
          return { ...current, sessions, archivedSessions, selectedSessionId: fallbackSessionId };
        });
        if (wasSelected && fallbackSessionId.length > 0) selectFixtureSession(fallbackSessionId);
        return true;
      },
      updateTaskBrief: async (brief) => {
        projection.applyAuthoritative((current) => ({
          ...current,
          taskBrief: {
            ...brief,
            revision: brief.revision + 1,
            updatedAt: new Date().toISOString(),
          },
        }));
        unavailable(`task-brief:update:${brief.sessionId}`);
        return true;
      },
      gitDelivery: {
      preview: async (sessionId, runId) => {
        const operationId = secureRandomUuid();
        const before = projection.getSnapshot();
        const retainedReceipt = before.gitDelivery.result?.receipt[0]
          ?? (fixtureName === "delivery-committed" || fixtureName === "delivery-recovered" ? {
            operationId: "123e4567-e89b-42d3-a456-426614174099",
            sessionId,
            runId,
            commitOid: "4".repeat(40),
            parentOid: "1".repeat(40),
            treeOid: "2".repeat(40),
            branch: before.productHost.branch,
            message: before.taskBrief.objective,
            committedAt: "2026-08-15T08:15:00Z",
          } : undefined);
        projection.applyAuthoritative((current) => ({
          ...current,
          gitDelivery: {
            phase: "previewing",
            operationId,
            preview: null,
            result: null,
            error: "",
            push: {
              phase: "idle",
              operationId: "",
              preview: null,
              result: null,
              error: "",
            },
            pullRequest: {
              phase: "idle",
              operationId: "",
              preview: null,
              result: null,
              error: "",
            },
          },
        }));
        projection.applyAuthoritative((current) => ({
          ...current,
          gitDelivery: {
            phase: retainedReceipt === undefined ? "ready" : "settled",
            operationId,
            preview: retainedReceipt === undefined ? {
              ...localDeliveryTarget(false),
              outcome: "READY",
              sessionId,
              runId,
              branch: current.productHost.branch,
              headOid: "1".repeat(40),
              treeOid: "2".repeat(40),
              previewDigest: "3".repeat(64),
              suggestedMessage: current.taskBrief.objective,
              verificationKind: current.verification.kind,
              files: current.changes.map((change) => ({
                path: change.path,
                status: "MODIFIED" as const,
                additions: change.additions,
                deletions: change.deletions,
              })),
              receipt: [],
              reasonCode: "",
              explanation: "",
            } : {
              ...localDeliveryTarget(true),
              outcome: "ALREADY_COMMITTED",
              sessionId,
              runId,
              branch: "",
              headOid: "",
              treeOid: "",
              previewDigest: "",
              suggestedMessage: "",
              verificationKind: "",
              files: [],
              receipt: [retainedReceipt],
              reasonCode: "",
              explanation: "",
            },
            result: null,
            error: "",
            push: current.gitDelivery.push,
            pullRequest: current.gitDelivery.pullRequest,
          },
        }));
        return true;
      },
      commit: async (message) => {
        const current = projection.getSnapshot().gitDelivery;
        const preview = current.preview;
        if (preview === null || preview.outcome !== "READY") return false;
        projection.applyAuthoritative((snapshot) => ({
          ...snapshot,
          gitDelivery: { ...snapshot.gitDelivery, phase: "committing", error: "" },
        }));
        const receipt = {
          operationId: current.operationId,
          sessionId: preview.sessionId,
          runId: preview.runId,
          commitOid: "4".repeat(40),
          parentOid: preview.headOid,
          treeOid: preview.treeOid,
          branch: preview.branch,
          message,
          committedAt: new Date().toISOString(),
        };
        if (fixtureName === "delivery-unknown" || fixtureName === "delivery-stale") {
          projection.applyAuthoritative((snapshot) => ({
            ...snapshot,
            gitDelivery: {
              ...snapshot.gitDelivery,
              phase: "settled",
              result: {
                ...localDeliveryTarget(false),
                outcome: fixtureName === "delivery-unknown" ? "UNKNOWN" : "STALE",
                operationId: current.operationId,
                sessionId: preview.sessionId,
                runId: preview.runId,
                currentHeadOid: "5".repeat(40),
                receipt: [],
                reasonCode: fixtureName === "delivery-unknown"
                  ? "git.commit-outcome-unknown" : "git.preview-stale",
                explanation: fixtureName === "delivery-unknown"
                  ? "The branch moved while confirmation was being settled"
                  : "The repository changed after the commit preview was created",
              },
            },
          }));
          return true;
        }
        projection.applyAuthoritative((snapshot) => ({
          ...snapshot,
          sessions: snapshot.sessions.map((session) => session.id === preview.sessionId
            ? { ...session, taskOutcome: "delivered", workThreadState: "done" }
            : session),
          gitDelivery: {
            ...snapshot.gitDelivery,
            phase: "settled",
            result: {
              ...localDeliveryTarget(true),
              outcome: "COMMITTED",
              operationId: current.operationId,
              sessionId: preview.sessionId,
              runId: preview.runId,
              currentHeadOid: receipt.commitOid,
              receipt: [receipt],
              reasonCode: "",
              explanation: "",
            },
          },
        }));
        return true;
      },
      reconcile: async () => {
        const current = projection.getSnapshot().gitDelivery;
        const preview = current.preview;
        if (preview === null || current.operationId.length === 0) return false;
        projection.applyAuthoritative((snapshot) => ({
          ...snapshot,
          gitDelivery: { ...snapshot.gitDelivery, phase: "reconciling" },
        }));
        projection.applyAuthoritative((snapshot) => ({
          ...snapshot,
          sessions: snapshot.sessions.map((session) => session.id === preview.sessionId
            ? { ...session, taskOutcome: "delivered", workThreadState: "done" }
            : session),
          gitDelivery: {
            ...snapshot.gitDelivery,
            phase: "settled",
            result: {
              ...localDeliveryTarget(true),
              outcome: "ALREADY_COMMITTED",
              operationId: current.operationId,
              sessionId: preview.sessionId,
              runId: preview.runId,
              currentHeadOid: "4".repeat(40),
              receipt: [{
                operationId: current.operationId,
                sessionId: preview.sessionId,
                runId: preview.runId,
                commitOid: "4".repeat(40),
                parentOid: preview.headOid,
                treeOid: preview.treeOid,
                branch: preview.branch,
                message: preview.suggestedMessage,
                committedAt: new Date().toISOString(),
              }],
              reasonCode: "",
              explanation: "",
            },
          },
        }));
        return true;
      },
      previewPush: async () => {
        const delivery = projection.getSnapshot().gitDelivery;
        const sessionId = delivery.preview?.sessionId ?? delivery.result?.sessionId ?? "";
        const runId = delivery.preview?.runId ?? delivery.result?.runId ?? "";
        if (sessionId.length === 0 || runId.length === 0) return false;
        const operationId = secureRandomUuid();
        const recovered = fixtureName === "delivery-recovered";
        projection.applyAuthoritative((current) => ({
          ...current,
          gitDelivery: {
            ...current.gitDelivery,
            push: {
              phase: recovered ? "settled" : "ready",
              operationId,
              preview: {
                outcome: recovered ? "ALREADY_PUSHED" : "READY",
                sessionId,
                runId,
                remote: "origin",
                remoteLocation: "https://github.com/example/longo.git",
                branch: current.productHost.branch,
                remoteRef: `refs/heads/${current.productHost.branch}`,
                localOid: current.gitDelivery.result?.currentHeadOid ?? "4".repeat(40),
                remoteOid: recovered ? "4".repeat(40) : "",
                previewDigest: recovered ? "" : "7".repeat(64),
                receipt: recovered ? [{
                  sessionId,
                  runId,
                  remote: "origin",
                  remoteLocation: "https://github.com/example/longo.git",
                  branch: current.productHost.branch,
                  remoteRef: `refs/heads/${current.productHost.branch}`,
                  commitOid: "4".repeat(40),
                  previousRemoteOid: "4".repeat(40),
                  observedAt: "2026-08-15T08:16:00Z",
                }] : [],
                reasonCode: "",
                explanation: "",
              },
              result: null,
              error: "",
            },
            pullRequest: {
              phase: "idle",
              operationId: "",
              preview: null,
              result: null,
              error: "",
            },
          },
        }));
        return true;
      },
      push: async () => {
        const push = projection.getSnapshot().gitDelivery.push;
        const preview = push.preview;
        if (preview === null || preview.outcome !== "READY") return false;
        projection.applyAuthoritative((current) => ({
          ...current,
          gitDelivery: {
            ...current.gitDelivery,
            push: {
              ...current.gitDelivery.push,
              phase: "settled",
              result: {
                outcome: "PUSHED",
                operationId: push.operationId,
                sessionId: preview.sessionId,
                runId: preview.runId,
                currentRemoteOid: preview.localOid,
                receipt: [{
                  sessionId: preview.sessionId,
                  runId: preview.runId,
                  remote: preview.remote,
                  remoteLocation: preview.remoteLocation,
                  branch: preview.branch,
                  remoteRef: preview.remoteRef,
                  commitOid: preview.localOid,
                  previousRemoteOid: preview.remoteOid,
                  observedAt: new Date().toISOString(),
                }],
                reasonCode: "",
                explanation: "",
              },
            },
          },
        }));
        return true;
      },
      reconcilePush: async () => {
        const push = projection.getSnapshot().gitDelivery.push;
        const preview = push.preview;
        if (preview === null || preview.outcome !== "READY") return false;
        projection.applyAuthoritative((current) => ({
          ...current,
          gitDelivery: {
            ...current.gitDelivery,
            push: {
              ...current.gitDelivery.push,
              phase: "settled",
              result: {
                outcome: "ALREADY_PUSHED",
                operationId: push.operationId,
                sessionId: preview.sessionId,
                runId: preview.runId,
                currentRemoteOid: preview.localOid,
                receipt: [{ sessionId: preview.sessionId, runId: preview.runId, remote: preview.remote,
                  remoteLocation: preview.remoteLocation,
                  branch: preview.branch, remoteRef: preview.remoteRef, commitOid: preview.localOid,
                  previousRemoteOid: preview.remoteOid, observedAt: new Date().toISOString() }],
                reasonCode: "",
                explanation: "",
              },
            },
          },
        }));
        return true;
      },
      previewPullRequest: async () => {
        const delivery = projection.getSnapshot().gitDelivery;
        const sessionId = delivery.push.preview?.sessionId ?? delivery.push.result?.sessionId
          ?? delivery.preview?.sessionId ?? delivery.result?.sessionId ?? "";
        const runId = delivery.push.preview?.runId ?? delivery.push.result?.runId
          ?? delivery.preview?.runId ?? delivery.result?.runId ?? "";
        if (sessionId.length === 0 || runId.length === 0) return false;
        const operationId = secureRandomUuid();
        const recovered = fixtureName === "delivery-recovered";
        projection.applyAuthoritative((current) => ({
          ...current,
          gitDelivery: {
            ...current.gitDelivery,
            pullRequest: {
              phase: recovered ? "settled" : "ready",
              operationId,
              preview: {
                outcome: recovered ? "ALREADY_EXISTS" : "READY",
                sessionId,
                runId,
                host: "github.com",
                repository: "example/longo",
                baseBranch: "main",
                headBranch: current.productHost.branch,
                commitOid: current.gitDelivery.push.preview?.localOid ?? "4".repeat(40),
                previousRequestNumber: recovered ? 41 : 0,
                suggestedTitle: recovered ? "" : current.taskBrief.objective || "Complete Longo task",
                suggestedBody: recovered ? "" : `## Summary\n\n${current.taskBrief.objective || "Complete Longo task"}\n\n## Verification\n\n- Reviewed and verified in Longo Code\n`,
                previewDigest: recovered ? "" : "8".repeat(64),
                receipt: recovered ? [{
                  number: 41,
                  url: "https://github.com/example/longo/pull/41",
                  host: "github.com",
                  repository: "example/longo",
                  baseBranch: "main",
                  headBranch: current.productHost.branch,
                  commitOid: "4".repeat(40),
                  title: current.taskBrief.objective || "Complete Longo task",
                  draft: false,
                  state: "MERGED",
                  observedAt: "2026-08-15T08:17:00Z",
                }] : [],
                reasonCode: "",
                explanation: "",
              },
              result: null,
              error: "",
            },
          },
        }));
        return true;
      },
      createPullRequest: async (title, _body, draft) => {
        const request = projection.getSnapshot().gitDelivery.pullRequest;
        const preview = request.preview;
        if (preview === null || preview.outcome !== "READY") return false;
        projection.applyAuthoritative((current) => ({
          ...current,
          gitDelivery: {
            ...current.gitDelivery,
            pullRequest: {
              ...current.gitDelivery.pullRequest,
              phase: "settled",
              result: fixtureName === "delivery-pr-unknown" ? {
                outcome: "UNKNOWN",
                operationId: request.operationId,
                sessionId: preview.sessionId,
                runId: preview.runId,
                receipt: [],
                reasonCode: "git.pull-request-outcome-unknown",
                explanation: "GitHub accepted the request but its response was lost before confirmation",
              } : {
                outcome: "CREATED",
                operationId: request.operationId,
                sessionId: preview.sessionId,
                runId: preview.runId,
                receipt: [{
                  number: 41,
                  url: `https://${preview.host}/${preview.repository}/pull/41`,
                  host: preview.host,
                  repository: preview.repository,
                  baseBranch: preview.baseBranch,
                  headBranch: preview.headBranch,
                  commitOid: preview.commitOid,
                  title,
                  draft,
                  state: "OPEN",
                  observedAt: new Date().toISOString(),
                }],
                reasonCode: "",
                explanation: "",
              },
            },
          },
        }));
        return true;
      },
      reconcilePullRequest: async () => {
        const request = projection.getSnapshot().gitDelivery.pullRequest;
        const preview = request.preview;
        if (fixtureName === "delivery-pr-unknown" && request.result?.outcome === "UNKNOWN"
          && preview?.outcome === "READY") {
          projection.applyAuthoritative((current) => ({
            ...current,
            gitDelivery: { ...current.gitDelivery,
              pullRequest: { ...current.gitDelivery.pullRequest, phase: "settled",
                result: {
                  outcome: "ALREADY_CREATED",
                  operationId: request.operationId,
                  sessionId: preview.sessionId,
                  runId: preview.runId,
                  receipt: [{
                    number: 41,
                    url: `https://${preview.host}/${preview.repository}/pull/41`,
                    host: preview.host,
                    repository: preview.repository,
                    baseBranch: preview.baseBranch,
                    headBranch: preview.headBranch,
                    commitOid: preview.commitOid,
                    title: preview.suggestedTitle,
                    draft: false,
                    state: "OPEN",
                    observedAt: new Date().toISOString(),
                  }],
                  reasonCode: "",
                  explanation: "",
                } },
            },
          }));
          return true;
        }
        if (request.result?.receipt[0] === undefined) return false;
        projection.applyAuthoritative((current) => ({
          ...current,
          gitDelivery: { ...current.gitDelivery,
            pullRequest: { ...current.gitDelivery.pullRequest, phase: "settled",
              result: { ...request.result!, outcome: "ALREADY_CREATED" } } },
        }));
        return true;
      },
      },
      workspaceRevert: {
      preview: async (sessionId, runId) => ({
        outcome: "READY",
        sessionId,
        runId,
        previewDigest: "6".repeat(64),
        files: projection.getSnapshot().changes.map((change) => ({ path: change.path, status: "MODIFIED" as const })),
        operation: [],
        receipt: [],
        reasonCode: "",
        explanation: "",
      }),
      apply: async (params) => {
        const receipt = { operationId: params.operationId, sessionId: params.sessionId, runId: params.runId,
          fileCount: Math.max(1, projection.getSnapshot().changes.length), revertedAt: new Date().toISOString() };
        projection.applyAuthoritative((current) => ({ ...current,
          sessions: current.sessions.map((session) => session.id === params.sessionId
            ? { ...session, taskOutcome: "reverted", workThreadState: "done" } : session),
        }));
        return { outcome: "REVERTED", operationId: params.operationId, sessionId: params.sessionId,
          runId: params.runId, receipt: [receipt], reasonCode: "", explanation: "" };
      },
      reconcile: async (params) => ({
        outcome: "ALREADY_REVERTED",
        operationId: params.operationId,
        sessionId: params.sessionId,
        runId: params.runId,
        receipt: [{ operationId: params.operationId, sessionId: params.sessionId, runId: params.runId,
          fileCount: Math.max(1, projection.getSnapshot().changes.length), revertedAt: new Date().toISOString() }],
        reasonCode: "",
        explanation: "",
      }),
      },
      submitComposerIntent: async (intent, options) => {
        const previous = retainedComposerAdmission(intent.draft);
        const reusable = productSubmissionSessionId(intent.draft) === options.sessionId
          && productSubmissionModelProfileId(intent.draft) === options.modelProfileId
          ? reusableProductSubmissionId(intent.draft) : "";
        const draft = previous !== undefined ? intent.draft : bindComposerAdmission(intent.draft,
          reusable || `msg_${secureRandomUuid()}`, options.sessionId, options.modelProfileId,
          { method: "run/start", intent: "NORMAL", approvalPolicy: "REQUEST_APPROVAL",
            collaborationMode: "DEFAULT", transition: "", recoverySourceSessionId: "" });
        let state = { ...options.sourceState, draft };
        try {
          const saved = await options.retain(state);
          if (saved === undefined || saved.sessionId !== state.sessionId || !sameProductDraft(saved.draft, draft)) {
            return { outcome: "not-sent", state };
          }
          state = saved;
        } catch { return { outcome: "not-sent", state }; }
        if (fixtureName === "submit-rejection-latency") {
          unavailable(`composer-rejected:${intent.type}`);
          return { outcome: "rejected", state };
        }
        if (fixtureName === "long") {
          const sequence = ++fixtureSubmissionSequence;
          projection.applyAuthoritative((current) => ({
            ...current,
            committedRows: [...current.committedRows, {
              id: `fixture-appended-${sequence}`,
              kind: "user-prompt" as const,
              sessionId: current.selectedSessionId,
              runId: `fixture-run-${sequence}`,
              occurredAt: new Date().toISOString(),
              text: promptDraftToPlainText(intent.draft),
            }],
          }));
        }
        if (fixtureName === "streaming" && !fixtureStreamingStarted) {
          fixtureStreamingStarted = true;
          const identity = {
            id: "fixture-live-assistant",
            kind: "assistant" as const,
            sessionId: projection.getSnapshot().selectedSessionId,
            runId: "fixture-streaming-run",
            occurredAt: new Date().toISOString(),
            phase: "commentary" as const,
            streaming: true as const,
          };
          let chunk = 0;
          const timer = window.setInterval(() => {
            chunk++;
            projection.appendAssistantDelta(identity, `流式片段 ${chunk}。`);
            if (chunk < 240) return;
            window.clearInterval(timer);
          // Emit about 140 chunks/s so the Composer can be exercised while
          // streaming is active, rather than after a short ingestion burst.
          }, 7);
        }
        unavailable(`composer:${intent.type}`);
        return { outcome: "accepted", state };
      },
      cancelRun: async () => {
        unavailable("cancel-run");
        projection.applyAuthoritative((current) => ({ ...current, phase: "cancelling" }));
        return true;
      },
      // Fixture inputs already live in their single in-memory projection.
      refreshSessionInputs: async (sessionId) => projection.getSnapshot().selectedSessionId === sessionId,
      readSessionInputDraft: async (sessionId, inputId) => {
        const input = fixturePendingInput(sessionId, inputId);
        const draft = fixtureInputDrafts.get(inputId);
        return input === undefined || draft === undefined
          ? undefined
          : { draft, structurePreserved: true };
      },
      replaceSessionInput: async (sessionId, inputId, expectedRevision, draft) => {
        const input = fixturePendingInput(sessionId, inputId);
        if (input === undefined) {
          return fixtureMutationResult(sessionId, inputId, "NOT_FOUND");
        }
        if ((input.revision ?? 1) !== expectedRevision) {
          return fixtureMutationResult(
            sessionId,
            inputId,
            "REVISION_CONFLICT",
            fixtureSessionInputItem(input),
          );
        }
        if (input.status !== "pending" && input.status !== "paused") {
          return fixtureMutationResult(
            sessionId,
            inputId,
            "NOT_EDITABLE",
            fixtureSessionInputItem(input),
          );
        }
        const preview = promptDraftToPlainText(draft);
        const updated = {
          ...input,
          preview,
          revision: expectedRevision + 1,
        };
        fixtureInputDrafts.set(inputId, draft);
        projection.applyAuthoritative((current) => ({
          ...current,
          pendingInputs: current.pendingInputs.map((candidate) =>
            candidate.id === inputId ? updated : candidate),
        }));
        unavailable(`session-input:replace:${inputId}`);
        return fixtureMutationResult(
          sessionId,
          inputId,
          "APPLIED",
          fixtureSessionInputItem(updated),
        );
      },
      discardSessionInput: async (sessionId, inputId, expectedRevision) => {
        const input = fixturePendingInput(sessionId, inputId);
        if (input === undefined) {
          return fixtureMutationResult(sessionId, inputId, "NOT_FOUND");
        }
        if ((input.revision ?? 1) !== expectedRevision) {
          return fixtureMutationResult(
            sessionId,
            inputId,
            "REVISION_CONFLICT",
            fixtureSessionInputItem(input),
          );
        }
        if (input.status !== "pending"
          && input.status !== "paused"
          && input.status !== "not-applied") {
          return fixtureMutationResult(
            sessionId,
            inputId,
            "NOT_EDITABLE",
            fixtureSessionInputItem(input),
          );
        }
        projection.applyAuthoritative((current) => ({
          ...current,
          pendingInputs: current.pendingInputs.filter((candidate) => candidate.id !== inputId),
        }));
        fixtureInputDrafts.delete(inputId);
        unavailable(`session-input:discard:${inputId}`);
        return fixtureMutationResult(
          sessionId,
          inputId,
          "APPLIED",
          fixtureSessionInputItem({ ...input, revision: expectedRevision + 1 }, "DISCARDED"),
        );
      },
      promoteSessionInput: async (sessionId, inputId, expectedRevision) => {
        const input = fixturePendingInput(sessionId, inputId);
        if (input === undefined) {
          return fixtureMutationResult(sessionId, inputId, "NOT_FOUND");
        }
        if ((input.revision ?? 1) !== expectedRevision) {
          return fixtureMutationResult(
            sessionId,
            inputId,
            "REVISION_CONFLICT",
            fixtureSessionInputItem(input),
          );
        }
        if (input.status !== "pending" || input.placement !== "follow-up") {
          return fixtureMutationResult(
            sessionId,
            inputId,
            "INVALID_TRANSITION",
            fixtureSessionInputItem(input),
          );
        }
        const updated = {
          ...input,
          placement: "steering" as const,
          revision: expectedRevision + 1,
        };
        projection.applyAuthoritative((current) => ({
          ...current,
          pendingInputs: current.pendingInputs.map((candidate) =>
            candidate.id === inputId ? updated : candidate),
        }));
        unavailable(`session-input:promote:${inputId}`);
        return fixtureMutationResult(
          sessionId,
          inputId,
          "APPLIED",
          fixtureSessionInputItem(updated),
        );
      },
      approve: async (id, _scope, _reason) => {
        unavailable(`approve:${id}`);
        return true;
      },
      deny: async (id, _reason) => {
        unavailable(`deny:${id}`);
        return true;
      },
      answerQuestion: async (interactionId, answer) => {
        projection.applyAuthoritative((current) => ({
          ...current,
          phase: "running",
          committedRows: current.committedRows.map((row) => row.kind === "question"
            && row.interactionId === interactionId
            ? { ...row, status: "answered" as const, answer }
            : row),
          pendingQuestions: current.pendingQuestions.filter(
            (question) => question.interactionId !== interactionId,
          ),
        }));
        unavailable(`answer-question:${interactionId}`);
        return true;
      },
      listApprovalGrants: async () => [],
      revokeApprovalGrant: async (_sessionId, scopeId) => {
        unavailable(`revoke-approval-grant:${scopeId}`);
        return true;
      },
      checkProviderStatus: async () => ({
        provider: "deepseek",
        model: projection.getSnapshot().productHost.model,
        status: "READY",
        checkedAt: new Date().toISOString(),
      }),
      reconcile: async (id, retention) => {
        const original = retention.sourceState;
        const draft = retainedComposerAdmission(original.draft) !== undefined ? original.draft
          : bindComposerAdmission(original.draft, `input_${secureRandomUuid()}`, original.sessionId, "",
            { method: "run/start", intent: "RECOVERY", approvalPolicy: "REQUEST_APPROVAL",
              collaborationMode: "DEFAULT", transition: "safe-recovery", recoverySourceSessionId: original.sessionId });
        let state = { ...original, draft };
        try {
          const saved = await retention.retain(state);
          if (saved === undefined || saved.sessionId !== state.sessionId || !sameProductDraft(saved.draft, draft)) {
            return { outcome: "not-sent", state };
          }
          state = saved;
        } catch { return { outcome: "not-sent", state }; }
        unavailable(`reconcile:${id}`);
        const occurredAt = new Date().toISOString();
        projection.applyAuthoritative((current) => ({
          ...current,
          phase: "running",
          sessions: current.sessions.map((session) => session.id === current.selectedSessionId
            ? {
                ...session,
                phase: "running",
                continuation: "RECOVERY",
                taskOutcome: "unavailable",
                workThreadState: "working",
                updatedAt: occurredAt,
              }
            : session),
          committedRows: current.committedRows
            .filter((row) => row.kind !== "recovery")
            .map((row) => row.kind === "unknown" ? { ...row, reconcileAvailable: false } : row),
          modelActivity: {
            runId: `fixture-recovery-${secureRandomUuid()}`,
            phase: "waiting",
            startedAt: occurredAt,
            lastProgressAt: occurredAt,
          },
        }));
        return { outcome: "accepted", state };
      },
      searchReferences: async (query) => ({
        references: [
          {
            id: `workspace-ref:${"a".repeat(64)}`,
            type: "file" as const,
            label: "OrderService.java",
            path: `src/main/java/${query.includes("test") ? "OrderServiceTest.java" : "OrderService.java"}`,
          },
          {
            id: `workspace-ref:${"b".repeat(64)}`,
            type: "directory" as const,
            label: "product",
            path: "product/clients/web/src/product",
          },
          {
            id: `skill-ref:${"d".repeat(64)}`,
            type: "skill" as const,
            label: "java-review",
            skillId: "java-review",
            description: "Review Java changes with repository-aware checks.",
            version: "1.0.0",
            scope: "PROJECT" as const,
            packageDigest: "e".repeat(64),
          },
        ],
        coverage: "COMPLETE" as const,
        totalMatches: 3,
        truncated: false,
        truncationReasons: [],
      }),
      openWorkspaceFile: async (target) => createFixtureFilePreview(target.path, target.startLine),
      previewReference: async (reference) => ({
        referenceId: reference.id,
        path: reference.type === "file" ? reference.path : "",
        sha256: "c".repeat(64),
        totalBytes: 92,
        startLine: 1,
        endLine: 3,
        totalLines: 3,
        truncated: false,
        content: "final class OrderService {\n  void submit() {}\n}",
      }),
      stageLargePaste,
      stageTextAttachment,
      deletePromptAttachment: async () => undefined,
      readArtifactPage: async (artifact, offset) => {
        const total = artifact.bytes ?? offset;
        const maximum = fixtureName === "huge-output" ? 64 * 1_024 : total;
        const end = Math.min(total, offset + maximum);
        const content = fixtureName === "huge-output"
          ? fixtureArtifactContent(offset, end)
          : "Fixture artifact preview\nJava Authority supplies this content in connected mode.";
        return {
          page: {
            fetchedOffset: offset,
            fetchedEndOffset: end,
            displayStartOffset: offset,
            displayEndOffset: end,
            pendingUtf8Bytes: 0,
            format: "UTF8" as const,
            content,
            endOfArtifact: end === total,
          },
          state: { carry: [], binary: false },
        };
      },
      loadProductState: async (sessionId) => ({
        revision: fixtureProductRevision,
        sessionId,
        preferences: fixturePreferences,
        draft: fixtureDrafts.get(sessionId) ?? createDefaultProductState(sessionId).draft,
      }),
      saveProductState: async (state, expectedDraft) => {
        const { sameProductDraft } = await import("./product-state-persistence");
        if (fixtureName === "product-state-save-failure") return undefined;
        if (fixtureName === "submit-latency" || fixtureName === "submit-rejection-latency") {
          await new Promise<void>((resolve) => window.setTimeout(resolve, 1_200));
        }
        const currentDraft = fixtureDrafts.get(state.sessionId) ?? createDefaultProductState(state.sessionId).draft;
        if (expectedDraft !== undefined && !sameProductDraft(currentDraft, expectedDraft)) {
          return { ...state, revision: fixtureProductRevision, preferences: fixturePreferences, draft: currentDraft };
        }
        fixtureProductRevision += 1;
        fixturePreferences = state.preferences;
        fixtureDrafts.set(state.sessionId, state.draft);
        return { ...state, revision: fixtureProductRevision };
      },
    },
  };
}

function fixtureArtifactContent(start: number, end: number): string {
  const length = Math.max(0, end - start);
  const line = `[build] authoritative output page at byte ${start}\n`;
  return (line + ".".repeat(Math.max(0, length - line.length))).slice(0, length);
}


function localDeliveryTarget(deliveryComplete: boolean) {
  return {
    targetHandoff: { kind: "LOCAL", status: "NOT_REQUIRED", targetBranch: "", observedHeadOid: "",
      observedTreeOid: "", reasonCode: "", explanation: "" },
    targetVerification: { status: "NOT_REQUIRED", attemptId: "", verifierSpecRef: "", originalCommandDigest: "",
      targetTreeOid: "", expectedWorkspaceDigest: "", observedWorkspaceDigest: "", evidenceRef: "",
      reasonCode: "", explanation: "" },
    deliveryComplete,
  } as const;
}
