import type { SessionControlStore } from "@/product/session/session-control-store";
import { browserSessionIntentStorage, desktopSessionStorage } from "@/product/session/session-journal-storage";
import type { ArtifactDecodeState, ArtifactPageReadOptions } from "@ohyusu/longo-app-client/artifact-viewer";
import {
  AppRemoteError,
  WINDOWS_LOCAL_SANDBOX_UNAVAILABLE_RPC_CODE,
  AppRequestNotSent,
  LongoAppClient,
  LongoSessionClient,
  requireSessionObservation,
  sessionText,
  encodeCanonicalBase64,
  secureRandomUuid,
  Sha256Accumulator,
} from "@ohyusu/longo-app-client/client";
import type {
  AppEvent,
  DiffEntry,
  SessionOpenResult,
  SessionRunEvidence,
  SessionSummary,
  SessionTranscriptItem,
  TerminalCloseResult,
  TerminalListResult,
  TerminalOpenResult,
  TerminalReadResult,
  TerminalResizeResult,
  TerminalWriteResult,
  WorkspaceRevertParams,
} from "@ohyusu/longo-app-client/client";
import {
  parseTerminalDeliveryEvidence,
  type TerminalDeliveryEvidenceSeed,
} from "@ohyusu/longo-app-client/delivery-evidence";
import {
  promptDraftFromProductState,
  promptDraftFromSubmission,
  promptDraftToPlainText,
  promptDraftToSubmission,
  recoveryPromptDraft,
  type ComposerIntent,
  type PromptAttachment,
  type PromptDraft,
  type PromptReference,
} from "@ohyusu/longo-app-client/prompt";
import { ProjectionStore } from "@ohyusu/longo-app-client/projection";
import type {
  ArtifactRef,
  GitDeliveryView,
  GitPushView,
  GitPullRequestView,
  PendingRunInputView,
} from "@ohyusu/longo-app-client/projection";
import type { PromptAttachmentInput } from "@/product/composer/composer-panel";
import type {
  ComposerAdmissionOptions, ComposerAdmissionResult, ComposerAdmissionRetention, WorkbenchActions,
} from "@/product/shell/workbench-actions";
import { ProductNoticeStore } from "@/product/notifications/product-notice-store";
import {
  createDefaultProductState,
  hasPreparedVerificationRequest,
  productApprovalPolicy,
  productCollaborationMode,
  productSubmissionId,
  productSubmissionModelProfileId,
  productSubmissionSessionId,
  reusableProductSubmissionId,
  withoutProductDraftControls,
  type WorkbenchProductState,
} from "@/product/state/product-state";
import {
  SessionProjectionCoordinator,
  type ProjectionDiagnostic,
} from "@/projection/session-projection-coordinator";
import { withRunAdmissionProjection } from "./run-admission-projection";
import { sameProductDraft } from "./product-state-persistence";
import {
  bindComposerAdmission, retainedComposerAdmission, retainedRunStartRequest,
  type PreparedComposerAdmission,
} from "./prepared-composer-admission";
import type { WorkspaceReferenceSearchSession } from "@/app/bootstrap/workspace-reference-search-session";
import type { AppProjectionController } from "@/projection/app-projection-controller";

import {
  AppWebSocketTransport,
  type AppTransportState,
} from "@/transport/app-websocket-transport";
import type { RendererBootstrap } from "./authenticate-browser";
import {
  prependSessionRunEvidenceWindow,
  sessionRunEvidenceWindowFromPage,
  type SessionRunEvidenceWindow,
} from "./session-run-evidence-window";
import { createProductStateWriteQueue } from "./product-state-write-queue";
import {
  authoritativeEmptySnapshot,
  connectionView,
  emptyReferenceSearch,
  normalizedTextMediaType,
  protocolApprovalPolicy,
  safeAttachmentLabel,
  shouldPreserveReattachedRun,
  shouldRetryAfterResync,
} from "./runtime-bootstrap-helpers";
import { SessionCatalogWriteFence } from "./session-catalog-write-fence";
import { startTerminalSessionRefresh } from "./terminal-session-refresh";
import { sessionNavigationId, writeSessionNavigation } from "../navigation/session-navigation";

import {
  restoredTerminalEvent,
  workspaceMayHaveChanged,
} from "./runtime-event-rules";
export interface LegacyAppRuntime {
  readonly projection: ProjectionStore;
  readonly notices: ProductNoticeStore;
  readonly actions: WorkbenchActions;
}

export interface OriginalSessionAppRuntime {
  readonly sessions: SessionControlStore;
}
export type AppRuntime = LegacyAppRuntime | OriginalSessionAppRuntime;

export async function createAppRuntime(
  bootstrap: RendererBootstrap,
): Promise<AppRuntime> {
  if (import.meta.env.DEV) {
    const { createFixtureRuntime } = await import("./create-fixture-runtime");
    return createFixtureRuntime(bootstrap);
  }
  const projection = new ProjectionStore(authoritativeEmptySnapshot(bootstrap), {
    scheduleVolatileCommit: (commit) => window.setTimeout(commit, 32),
  });
  return createConnectedRuntime(bootstrap, projection, new ProductNoticeStore());
}

async function createConnectedRuntime(
  bootstrap: RendererBootstrap,
  projection: ProjectionStore,
  notices: ProductNoticeStore,
): Promise<AppRuntime> {
  // Every Session owns an independent projection. Navigation changes only the
  // selected projection; background Run events continue to reach their owner.
  const reportDiagnostic = (diagnostic: ProjectionDiagnostic) => {
    notices.push({ ...diagnostic, tone: "warning" });
  };
  const sessionProjections = new SessionProjectionCoordinator(
    projection,
    reportDiagnostic,
    (commit) => window.setTimeout(commit, 32),
  );
  const controller = sessionProjections.selected;
  let lastState: AppTransportState | undefined;
  // A resync snapshot is followed by the transport's intentional private
  // close code. Preserve that causal fact separately from the final `closed`
  // status so the one-shot bootstrap retry is not mistaken for a hard Host
  // failure.
  let resyncRequested = false;
  let authorityEpoch = "";
  let transport: AppWebSocketTransport | undefined;
  for (let attempt = 0; attempt < 2; attempt++) {
    try {
      transport = await AppWebSocketTransport.connect({
        bootstrap,
        onState: (state) => {
          lastState = state;
          if (state.status === "resyncing") resyncRequested = true;
          else if (state.status === "ready") resyncRequested = false;
          if (state.status === "ready") authorityEpoch = state.epoch;
          controller.connection(connectionView(state, projection));
        },
      });
      break;
    } catch (cause) {
      if (!shouldRetryAfterResync(resyncRequested, lastState, attempt)) throw cause;
      // The next transport reads the epoch/cursor persisted by the resync
      // snapshot and performs the bounded reattachment handshake.
      resyncRequested = false;
    }
  }
  if (transport === undefined) throw new Error("startup.browserSessionMissing");

  const client = new LongoAppClient(transport, {
    clientVersion: "longo-code-web/0.1",
    onDiagnostic: (message, cause) => {
      const diagnostic = cause instanceof Error ? `${message}: ${cause.message}` : message;
      console.error(`[longo:app-protocol] ${diagnostic.slice(0, 2_048)}`);
      controller.diagnosticCopy("notification.protocolRejected", undefined, diagnostic);
    },
  });
  try {
    return await initializeConnectedRuntime(
      bootstrap, projection, notices, sessionProjections, client, () => authorityEpoch,
    );
  } catch (cause) {
    // The bootstrap owner releases the client until a live runtime is handed over.
    await client.close().catch(() => undefined);
    throw cause;
  }
}

async function initializeConnectedRuntime(
  bootstrap: RendererBootstrap,
  projection: ProjectionStore,
  notices: ProductNoticeStore,
  sessionProjections: SessionProjectionCoordinator,
  client: LongoAppClient,
  authorityEpoch: () => string,
): Promise<AppRuntime> {
  const selectedProjection = projection;
  const controller = sessionProjections.selected;
  let terminalObserver: ((
    event: AppEvent,
    delivery: TerminalDeliveryEvidenceSeed | undefined,
  ) => void) | undefined;
  client.onEvent((event) => {
    let delivery: TerminalDeliveryEvidenceSeed | undefined;
    if (event.type === "run/completed" || event.type === "run/failed") {
      try {
        delivery = parseTerminalDeliveryEvidence(event);
      } catch (cause) {
        sessionProjections.terminalEvidenceRejected(
          event,
          cause instanceof Error ? cause.message : "terminal evidence error",
        );
        terminalObserver?.(event, undefined);
        return;
      }
    }
    sessionProjections.accept(event, delivery);
    terminalObserver?.(event, delivery);
  });
  const initialized = await client.initializeOrAttach();
  const initialization = initialized.result;
  const reattachedRunningSessionIds = new Set<string>();
  for (const snapshot of initialized.snapshots) {
    if (!snapshot.complete) {
      const active = client.runningWithoutHistory(snapshot.runId);
      if (active && snapshot.sessionId.length > 0) {
        sessionProjections.controllerForSession(snapshot.sessionId).unavailableRunningHistory(snapshot.runId);
        reattachedRunningSessionIds.add(snapshot.sessionId);
      }
      controller.diagnosticCopy(active ? "notification.activeHistoryUnavailable" : "notification.completedHistoryUnavailable",
        undefined, snapshot.runId);
      continue;
    }
    if (snapshot.lifecycle === "RUNNING" && snapshot.sessionId.length > 0) {
      reattachedRunningSessionIds.add(snapshot.sessionId);
    }
  }
  controller.productHost(initialization.productHost);
  const originalSessions = new LongoSessionClient(client);
  const authority = await originalSessions.authority();
  if (authority.available) {
    const parent = requireSessionObservation(await originalSessions.creationScope());
    const { SessionControlStore } = await import("@/product/session/session-control-store");
    const parentScope = sessionText(parent.scope);
    const exchange = authority.mode === "MANAGED" ? window.longoDesktop?.sessionJournal : undefined;
    const desktop = exchange === undefined ? undefined : desktopSessionStorage(parentScope, exchange);
    const journals = desktop ?? browserSessionIntentStorage(window.localStorage, navigator.locks);
    const sessions = new SessionControlStore(originalSessions, authority, parentScope, journals, ref => {
      desktop?.remember(ref);
      const url = new URL(window.location.href);
      url.searchParams.set("sessionScope", ref.scope); url.searchParams.set("session", ref.sessionId);
      if ("turnId" in ref) url.searchParams.set("turn", ref.turnId); else url.searchParams.delete("turn");
      window.history.replaceState(null, "", `${url.pathname}${url.search}`);
    });
    const selected = new URLSearchParams(window.location.search);
    const scope = selected.get("sessionScope"), sessionId = selected.get("session"), turnId = selected.get("turn");
    if (scope !== null && sessionId !== null) await sessions.select({ scope, sessionId, ...(turnId === null ? {} : { turnId }) });
    else {
      const previous = desktop?.selection();
      if (previous !== undefined) await sessions.select(previous);
    }
    return { sessions };
  }
  const capabilities = initialization.capabilities;
  if (capabilities.taskBrief) {
    client.onEvent((event) => {
      if (event.type !== "run/started" || event.sessionId.length === 0) return;
      void client.readTaskBrief({ sessionId: event.sessionId })
        .then((brief) => sessionProjections.taskBrief(brief))
        .catch((cause) => controller.diagnosticCopy(
          "notification.taskBriefRestoreFailed",
          undefined,
          cause instanceof Error ? cause.message : "Task Brief error",
        ));
    });
  }
  let knownSessions = new Map<string, SessionSummary>();
  const sessionCatalogWrites = new SessionCatalogWriteFence();
  const projectSessions = (
    summaries: readonly SessionSummary[],
    page: { readonly nextCursor: string; readonly totalSessions: number; readonly append?: boolean },
  ) => {
    knownSessions = page.append === true
      ? new Map([...knownSessions, ...summaries.map((summary) => [summary.sessionId, summary] as const)])
      : new Map(summaries.map((summary) => [summary.sessionId, summary]));
    controller.sessions(summaries, false, page);
  };
  const refreshProjects = async (
    write = sessionCatalogWrites.begin("projects"),
  ): Promise<void> => {
    if (!capabilities.projectCatalog) return;
    const projects = await client.listProjects({
      projectLimit: capabilities.maxProjectListEntries,
      sessionLimit: capabilities.maxProjectSessionEntries,
    });
    if (!sessionCatalogWrites.permits(write)) return;
    controller.projects(projects.projects);
  };
  let startupSecondaryCatalogs: Promise<void> | undefined;
  const refreshSessions = async (
    deferSecondaryCatalogs = false,
  ): Promise<readonly SessionSummary[]> => {
    const activeWrite = sessionCatalogWrites.begin("active");
    const archivedWrite = sessionCatalogWrites.begin("archived");
    const projectWrite = sessionCatalogWrites.begin("projects");
    const activeCatalog = client.listSessions({
      limit: capabilities.maxSessionListEntries,
      archived: false,
      cursor: "",
    });
    // These catalogs are independent Java-authoritative reads. Start them in
    // the same turn so initial readiness pays the slowest read rather than the
    // sum of active tasks, archived tasks, and projects.
    const secondaryCatalogs = Promise.all([
      capabilities.sessionArchive
        ? client.listSessions({
            limit: capabilities.maxSessionListEntries,
            archived: true,
            cursor: "",
          }).then((archived) => {
            if (!sessionCatalogWrites.permits(archivedWrite)) return;
            controller.sessions(archived.sessions, true, {
              nextCursor: archived.nextCursor,
              totalSessions: archived.totalSessions,
            });
          })
        : Promise.resolve(),
      refreshProjects(projectWrite),
    ]).then(() => undefined);
    // Own every secondary rejection immediately, including when the active
    // catalog is slower or fails first. Await the original promise below (or
    // at startup) so this observation does not turn failure into success.
    void secondaryCatalogs.catch(() => undefined);
    if (deferSecondaryCatalogs) {
      startupSecondaryCatalogs = secondaryCatalogs;
    }
    const listed = await activeCatalog;
    if (sessionCatalogWrites.permits(activeWrite)) {
      projectSessions(listed.sessions, {
        nextCursor: listed.nextCursor,
        totalSessions: listed.totalSessions,
      });
    }
    if (!deferSecondaryCatalogs) {
      await secondaryCatalogs;
    }
    return listed.sessions;
  };
  const refreshTerminalCatalogs = async (): Promise<void> => {
    const activeWrite = sessionCatalogWrites.begin("active");
    const projectWrite = sessionCatalogWrites.begin("projects");
    const activeSessions = client.listSessions({
      limit: capabilities.maxSessionListEntries,
      archived: false,
      cursor: "",
    }).then((listed) => {
      if (!sessionCatalogWrites.permits(activeWrite)) return;
      projectSessions(listed.sessions, {
        nextCursor: listed.nextCursor,
        totalSessions: listed.totalSessions,
      });
    });
    await Promise.all([activeSessions, refreshProjects(projectWrite)]);
  };
  const loadSessionDirectoryPage = async (archived: boolean): Promise<boolean> => {
    const directory = selectedProjection.getSnapshot().sessionDirectory;
    const cursor = archived ? directory.archivedNextCursor : directory.activeNextCursor;
    if (cursor.length === 0) return false;
    const channel = archived ? "archived" : "active";
    const write = sessionCatalogWrites.capture(channel);
    const page = await client.listSessions({
      limit: capabilities.maxSessionListEntries,
      archived,
      cursor,
    });
    const currentDirectory = selectedProjection.getSnapshot().sessionDirectory;
    const currentCursor = archived
      ? currentDirectory.archivedNextCursor
      : currentDirectory.activeNextCursor;
    if (!sessionCatalogWrites.permitsAppend(write, cursor, currentCursor)) {
      return currentCursor.length > 0;
    }
    if (archived) {
      controller.sessions(page.sessions, true, {
        nextCursor: page.nextCursor,
        totalSessions: page.totalSessions,
        append: true,
      });
    } else {
      projectSessions(page.sessions, {
        nextCursor: page.nextCursor,
        totalSessions: page.totalSessions,
        append: true,
      });
    }
    return page.nextCursor.length > 0;
  };
  const findActiveSession = async (id: string, current = () => true): Promise<SessionSummary | undefined> => {
    const visited = new Map<string, number>();
    while (current() && !knownSessions.has(id)) {
      const cursor = selectedProjection.getSnapshot().sessionDirectory.activeNextCursor;
      if (cursor.length === 0) return undefined;
      const { generation } = sessionCatalogWrites.capture("active");
      if (visited.get(cursor) === generation) throw new Error("The active task catalog cursor did not advance");
      visited.set(cursor, generation);
      await loadSessionDirectoryPage(false);
    }
    return current() ? knownSessions.get(id) : undefined;
  };
  const startupCatalogs = refreshSessions(true);
  const startupProductState = bootstrap.initialSessionId === undefined && capabilities.productState
    ? client.readProductState({ sessionId: "" }).catch((cause) => {
        // This read only detects a retained unsent submission. Product State
        // failure must not hide the authoritative Session catalog or transcript;
        // the selected Workbench can surface draft recovery independently.
        controller.diagnosticCopy(
          "notification.productStateRestore",
          undefined,
          cause instanceof Error ? cause.message : "Product State error",
        );
        return undefined;
      })
    : Promise.resolve(undefined);
  const [startupSessions, pendingProductState] = await Promise.all([
    startupCatalogs,
    startupProductState,
  ]);
  if (bootstrap.initialSessionId !== undefined) {
    if (await findActiveSession(bootstrap.initialSessionId)) {
      sessionProjections.selectSession(bootstrap.initialSessionId);
    } else {
      sessionProjections.newTask();
      if (sessionNavigationId() === bootstrap.initialSessionId) writeSessionNavigation("", "replace");
      controller.diagnosticCopy("session.switchFailed", "notification.sessionMissing");
    }
  } else if (startupSessions[0] !== undefined) {
    sessionProjections.selectSession(startupSessions[0].sessionId);
  }
  if (pendingProductState !== undefined) {
    const pendingDraft = promptDraftFromProductState(pendingProductState.draft);
    const pendingSessionId = productSubmissionSessionId(pendingDraft);
    if (pendingSessionId.length > 0 && reusableProductSubmissionId(pendingDraft).length > 0) {
      // The draft is saved before dispatch. Its target may be on a later page
      // or may not exist yet if the transport never sent the original request.
      sessionProjections.newTask();
    }
  }

  const run = async (operation: () => Promise<unknown>): Promise<void> => {
    try {
      await operation();
    } catch (cause) {
      controller.diagnosticCopy(
        "notification.operationRejected",
        undefined,
        cause instanceof Error ? cause.message : "App Protocol error",
      );
    }
  };
  const approvalInFlight = new Set<string>();
  const respondApproval = async (
    approvalId: string,
    outcome: "APPROVED" | "DENIED",
    scope: "ONCE" | "SESSION" | "PROJECT",
    reason: string,
  ): Promise<boolean> => {
    if (approvalInFlight.has(approvalId)) {
      controller.diagnosticCopy(
        "notification.approvalSubmitting",
        "notification.approvalSubmittingDetail",
      );
      return true;
    }
    approvalInFlight.add(approvalId);
    try {
      await client.respondApproval({
        approvalId,
        outcome,
        scope,
        actor: "local-user",
        reason,
      });
      return true;
    } catch (cause) {
      controller.diagnosticCopy(
        "notification.approvalRejected",
        undefined,
        cause instanceof Error ? cause.message : "approval submission error",
      );
      return false;
    } finally {
      approvalInFlight.delete(approvalId);
    }
  };
  let recoveryInFlight = false;
  let workspaceReferenceSearch: WorkspaceReferenceSearchSession | undefined;
  const loadWorkspaceReferenceSearch = async () => {
    const { WorkspaceReferenceSearchSession } = await import("./workspace-reference-search-session");
    return workspaceReferenceSearch ??= new WorkspaceReferenceSearchSession(
      client, () => `workspace-search:${secureRandomUuid().replaceAll("-", "")}`,
    );
  };
  // A newer navigation supersedes the request. The visible task still owns its
  // Diff and history until a replacement is ready to display.
  let sessionRequestGeneration = 0;
  let sessionLoadGeneration = 0;
  let pendingSessionSelection: number | undefined;
  let transcriptWindow: {
    readonly sessionId: string;
    readonly snapshotVersion: number;
    readonly nextBeforeSequence: number;
    readonly items: readonly SessionTranscriptItem[];
    readonly hasMore: boolean;
    readonly pagesLoaded: number;
  } | undefined;
  let runEvidenceWindow: SessionRunEvidenceWindow | undefined;
  let pendingRestoredDiff: {
    readonly sessionId: string;
    readonly evidence: SessionRunEvidence;
    readonly generation: number;
    readonly target: AppProjectionController;
  } | undefined;
  let pendingLiveDiff: {
    readonly event: AppEvent;
    readonly generation: number;
    readonly revision: number;
  } | undefined;
  let liveDiffRevision = 0;
  let restoredDiffHydration: {
    readonly key: string;
    readonly promise: Promise<boolean>;
  } | undefined;
  let requestedSessionDiffId = "";
  const sessionOpenRequests = new Map<string, {
    readonly pendingInputs: readonly PendingRunInputView[] | undefined;
    readonly promise: Promise<SessionOpenResult>;
  }>();
  const readSessionOpen = (sessionId: string) => {
    const pendingInputs = sessionProjections.snapshotForSession(sessionId)?.pendingInputs;
    const existing = sessionOpenRequests.get(sessionId);
    // A prefetch is reusable only while its original input observation holds.
    // Capturing at the later navigation await would admit an already stale read.
    if (existing !== undefined && existing.pendingInputs === pendingInputs) return existing.promise;
    const promise = client.openSession({
      sessionId,
      maxTranscriptItems: capabilities.maxSessionTranscriptItems,
      maxEvidenceItems: capabilities.maxSessionRunEvidenceItems,
    }).finally(() => {
      if (sessionOpenRequests.get(sessionId)?.promise === promise) {
        sessionOpenRequests.delete(sessionId);
      }
    });
    sessionOpenRequests.set(sessionId, { pendingInputs, promise });
    return promise;
  };
  let transcriptPrefetchTimer: number | undefined;
  let transcriptPrefetchInFlight = false;
  let queuedTranscriptPrefetch = "";
  const pumpTranscriptPrefetch = (): void => {
    transcriptPrefetchTimer = undefined;
    if (transcriptPrefetchInFlight || queuedTranscriptPrefetch.length === 0) return;
    const sessionId = queuedTranscriptPrefetch;
    queuedTranscriptPrefetch = "";
    if (sessionId === projection.getSnapshot().selectedSessionId) return;
    transcriptPrefetchInFlight = true;
    void readSessionOpen(sessionId).catch(() => undefined).finally(() => {
      transcriptPrefetchInFlight = false;
      if (queuedTranscriptPrefetch.length > 0) {
        transcriptPrefetchTimer = window.setTimeout(pumpTranscriptPrefetch, 0);
      }
    });
  };
  const prefetchTranscript = (sessionId: string): void => {
    if (knownSessions.get(sessionId)?.completion !== "COMPLETED"
      || sessionId === projection.getSnapshot().selectedSessionId) return;
    queuedTranscriptPrefetch = sessionId;
    if (transcriptPrefetchTimer !== undefined) {
      window.clearTimeout(transcriptPrefetchTimer);
    }
    // Intent delay avoids turning a pointer sweep over the task rail into
    // filesystem traffic. Navigation can share this bounded Java snapshot
    // request while it is in flight; completed aggregates are read afresh.
    transcriptPrefetchTimer = window.setTimeout(pumpTranscriptPrefetch, 80);
  };
  const refreshSessionInputs = async (sessionId: string): Promise<void> => {
    if (!capabilities.sessionInputs || sessionId.length === 0) return;
    const target = sessionProjections.existingControllerForSession(sessionId);
    if (target === undefined) return;
    const pendingInputs = sessionProjections.snapshotForSession(sessionId)?.pendingInputs;
    const epoch = authorityEpoch();
    const generation = sessionLoadGeneration;
    const observationIsCurrent = () => target === sessionProjections.existingControllerForSession(sessionId)
      && pendingInputs === sessionProjections.snapshotForSession(sessionId)?.pendingInputs
      && epoch === authorityEpoch();
    try {
      const retained = await client.readSessionInputs({ sessionId });
      // Preserve newer input facts, including an empty -> queued -> consumed transition.
      // Unrelated assistant activity retains this immutable array and does not stale the read.
      if (!observationIsCurrent()) return;
      target.sessionInputs(sessionId, retained.items);
    } catch (cause) {
      if (observationIsCurrent() && generation === sessionLoadGeneration
        && projection.getSnapshot().selectedSessionId === sessionId) {
        target.diagnosticCopy("inputDock.refreshFailed", "inputDock.refreshFailedDetail",
          cause instanceof Error ? cause.message : "Retained input observation failed");
      }
      throw cause;
    }
  };
  const refreshSessionInputsAfterReceipt = async (sessionId: string): Promise<void> => {
    // Admission is historical evidence, not proof that an input is still pending.
    // A failed observation cannot revoke an accepted receipt; keep the existing
    // event projection until a later authoritative inbox read is available.
    await refreshSessionInputs(sessionId).catch(() => undefined);
  };
  const hydrateSession = async (
    sessionId: string,
    preserveCurrentState = false,
    beforeApply?: () => void,
    generation = ++sessionRequestGeneration,
  ): Promise<void> => {
    const requestIsCurrent = () => generation === sessionRequestGeneration
      && (beforeApply !== undefined || projection.getSnapshot().selectedSessionId === sessionId);
    if (!requestIsCurrent()) return;
    // Callers without a deferred selection already own the displayed task.
    if (beforeApply === undefined) sessionLoadGeneration = generation;
    const target = sessionProjections.controllerForSession(sessionId);
    const pendingInputs = sessionProjections.snapshotForSession(sessionId)?.pendingInputs;
    let opened: SessionOpenResult | undefined;
    let transcriptPage: SessionOpenResult["transcript"];
    try {
      opened = await readSessionOpen(sessionId);
      transcriptPage = opened.transcript;
    } catch (cause) {
      if (!requestIsCurrent()) return;
      // A secondary projection failure does not mean its facts are empty.
      // Restore only the confirmed Timeline and retain the original input,
      // brief, and evidence projections with a diagnostic for repair.
      try {
        transcriptPage = await client.readSessionTranscript({
          sessionId,
          snapshotVersion: -1,
          beforeSequence: 0,
          maxItems: capabilities.maxSessionTranscriptItems,
        });
      } catch (transcriptFailure) {
        if (!requestIsCurrent()) return;
        throw transcriptFailure;
      }
      if (!requestIsCurrent()) return;
      target.diagnosticCopy(
        "notification.productStateRestore",
        undefined,
        cause instanceof Error ? cause.message : "Session open error",
      );
    }
    if (!requestIsCurrent()) return;
    // Keep the currently visible task readable while Java opens an uncached
    // target. The caller switches the independent Session projection only
    // after this authoritative read is ready; every projection write below
    // remains synchronous until the first optional refresh await.
    sessionLoadGeneration = generation;
    pendingRestoredDiff = undefined;
    pendingLiveDiff = undefined;
    beforeApply?.();
    if (opened !== undefined) {
      // Array identity also detects empty -> queued -> consumed ABA. A slow
      // aggregate cannot replace input facts observed after its request.
      if (pendingInputs === sessionProjections.snapshotForSession(sessionId)?.pendingInputs) {
        target.sessionInputs(sessionId, opened.inputs.items);
      }
      target.taskBrief(opened.brief);
      target.taskCriterionEvidence(opened.criterionEvidence);
    }
    // A committed start can be retried while its Run is still waiting for input.
    // Check the target when applying history, including events received during session/open.
    const preserveProjection = preserveCurrentState || opened === undefined || target.activeRunId().length > 0;
    if (!transcriptPage.found) {
      transcriptWindow = undefined;
      runEvidenceWindow = undefined;
      target.sessionTranscript(sessionId, [], false, preserveProjection);
      if (opened !== undefined) target.sessionRunEvidence(sessionId, [], false);
      return;
    }
    transcriptWindow = {
      sessionId,
      snapshotVersion: transcriptPage.snapshotVersion,
      nextBeforeSequence: transcriptPage.nextBeforeSequence,
      items: transcriptPage.items,
      hasMore: transcriptPage.hasMore,
      pagesLoaded: 1,
    };
    target.sessionTranscript(sessionId, transcriptPage.items, false, preserveProjection);
    if (opened === undefined) {
      runEvidenceWindow = undefined;
      return;
    }
    const evidenceWindow = sessionRunEvidenceWindowFromPage(opened.evidence);
    runEvidenceWindow = evidenceWindow;
    const evidence = evidenceWindow?.items ?? [];
    target.sessionRunEvidence(
      sessionId,
      evidence,
      evidenceWindow?.hasMore ?? false,
      preserveProjection,
    );
    const latestEvidence = evidence.at(-1);
    const latestDelivery = latestEvidence === undefined
      ? undefined
      : parseTerminalDeliveryEvidence(restoredTerminalEvent(sessionId, latestEvidence));
    if (latestDelivery?.status === "PARTIAL" || latestDelivery?.status === "UNKNOWN") {
      await refreshSessions();
      if (generation !== sessionLoadGeneration
        || projection.getSnapshot().selectedSessionId !== sessionId) return;
    }
    const latestChanged = [...evidence].reverse().find((item) => {
      const delivery = parseTerminalDeliveryEvidence(restoredTerminalEvent(sessionId, item));
      return delivery !== undefined
        && (delivery.changeCount > 0 || delivery.changeEvidenceTruncated);
    });
    if (latestChanged !== undefined) {
      pendingRestoredDiff = { sessionId, evidence: latestChanged, generation, target };
      if (requestedSessionDiffId === sessionId) void ensureSessionDiff();
    }
  };

  const leaveMissingSelectedSession = async (sessionId: string): Promise<void> => {
    if (knownSessions.has(sessionId)
      || projection.getSnapshot().selectedSessionId !== sessionId) return;
    const fallbackSessionId = knownSessions.keys().next().value as string | undefined;
    // Removal may settle while a later explicit selection is still opening.
    // Hydrate the temporary fallback without invalidating that pending request.
    const generation = pendingSessionSelection === sessionRequestGeneration
      ? sessionRequestGeneration : ++sessionRequestGeneration;
    transcriptWindow = undefined;
    runEvidenceWindow = undefined;
    if (fallbackSessionId === undefined) {
      sessionLoadGeneration = generation;
      sessionProjections.newTask();
      return;
    }
    sessionProjections.selectSession(fallbackSessionId);
    await hydrateSession(fallbackSessionId, false, undefined, generation);
  };

  // The write result belongs to the original operation. A subsequent read
  // cannot turn a confirmed operation into a request to repeat it.
  async function refreshAfterSessionChange(removedId?: string): Promise<void> {
    let failed = false;
    try {
      await refreshSessions();
    } catch {
      failed = true;
    }
    if (removedId !== undefined) {
      knownSessions.delete(removedId);
      try {
        await leaveMissingSelectedSession(removedId);
      } catch {
        failed = true;
      }
      sessionProjections.removeSession(removedId);
    }
    if (failed) controller.diagnosticCopy("notification.sessionChangedRefreshPending");
  }

  async function hydrateLiveDiff(live: NonNullable<typeof pendingLiveDiff>): Promise<void> {
    const { event, generation, revision } = live;
    const target = sessionProjections.controllerForSession(event.sessionId);
    const entries: DiffEntry[] = [];
    let cursor = 0;
    let totalEntries = 0;
    let truncated = false;
    let snapshotId: string | undefined;
    for (let pageIndex = 0; pageIndex < 16; pageIndex++) {
      if (generation !== sessionLoadGeneration
        || pendingLiveDiff?.event.runId !== event.runId
        || pendingLiveDiff.revision !== revision) return;
      const page = await client.readWorkspaceDiff({
        runId: event.runId,
        cursor,
        ...(snapshotId === undefined ? {} : { snapshotId }),
        maxEntries: capabilities.maxDiffEntries,
      });
      snapshotId = page.snapshotId;
      entries.push(...page.entries);
      totalEntries = page.totalEntries;
      truncated ||= page.truncated;
      if (page.nextCursor < 0) {
        cursor = -1;
        break;
      }
      cursor = page.nextCursor;
    }
    if (generation !== sessionLoadGeneration) return;
    if (cursor >= 0) truncated = true;
    await hydrateArtifactBackedDiff(
      event.runId,
      event.sessionId,
      event.occurredAt,
      entries,
      totalEntries,
      truncated,
      () => generation === sessionLoadGeneration
        && pendingLiveDiff?.event.runId === event.runId
        && pendingLiveDiff.revision === revision,
      target,
    );
  }

  async function hydrateRestoredDiff(
    sessionId: string,
    evidence: SessionRunEvidence,
    generation: number,
    requestedTarget?: AppProjectionController,
  ): Promise<void> {
    const target = requestedTarget
      ?? sessionProjections.controllerForSession(sessionId);
    const entries: DiffEntry[] = [];
    let cursor = 0;
    let totalEntries = 0;
    let truncated = false;
    let found = false;
    for (let pageIndex = 0; pageIndex < 16; pageIndex++) {
      if (generation !== sessionLoadGeneration) return;
      const page = await client.readSessionRunDiff({
        sessionId,
        sessionVersion: evidence.sessionVersion,
        runId: evidence.runId,
        cursor,
        maxEntries: capabilities.maxDiffEntries,
      });
      if (generation !== sessionLoadGeneration) return;
      if (!page.found) break;
      found = true;
      entries.push(...page.entries);
      totalEntries = page.totalEntries;
      truncated ||= page.truncated;
      if (page.nextCursor < 0) {
        cursor = -1;
        break;
      }
      cursor = page.nextCursor;
    }
    if (!found) {
      target.diagnosticCopy(
        "notification.historyDiffUnavailable",
        "notification.historyDiffUnavailableDetail",
      );
      return;
    }
    if (cursor >= 0) truncated = true;
    await hydrateArtifactBackedDiff(
      evidence.runId,
      sessionId,
      evidence.occurredAt,
      entries,
      totalEntries,
      truncated,
      () => generation === sessionLoadGeneration,
      target,
    );
  }

  const ensureSessionDiff = (): Promise<boolean> => {
    const displayedSessionId = projection.getSnapshot().selectedSessionId;
    if (displayedSessionId.length === 0) return Promise.resolve(false);
    requestedSessionDiffId = displayedSessionId;
    const restored = pendingRestoredDiff?.generation === sessionLoadGeneration
      ? pendingRestoredDiff
      : undefined;
    const live = pendingLiveDiff?.generation === sessionLoadGeneration
      ? pendingLiveDiff
      : undefined;
    if (restored === undefined && live === undefined) {
      // Review can stay open while this Session advances through multiple
      // projection generations. Retain demand by stable Session identity;
      // generation remains only an I/O cancellation boundary.
      return Promise.resolve(sessionProjections.displayedSnapshot().changes.length > 0);
    }
    let runId: string;
    let generation: number;
    let sessionId: string;
    let target: AppProjectionController;
    let hydrate: () => Promise<void>;
    if (live !== undefined) {
      runId = live.event.runId;
      generation = live.generation;
      sessionId = live.event.sessionId;
      target = sessionProjections.controllerForSession(sessionId);
      hydrate = () => hydrateLiveDiff(live);
    } else if (restored !== undefined) {
      runId = restored.evidence.runId;
      generation = restored.generation;
      sessionId = restored.sessionId;
      target = restored.target;
      hydrate = () => hydrateRestoredDiff(
        restored.sessionId,
        restored.evidence,
        restored.generation,
        restored.target,
      );
    } else {
      return Promise.resolve(false);
    }
    const existing = sessionProjections.displayedSnapshot().changes;
    if (live === undefined && existing.some((change) => change.runId === runId)) {
      return Promise.resolve(true);
    }
    const key = `${generation}:${sessionId}:${runId}:${live?.revision ?? "restored"}`;
    if (restoredDiffHydration?.key === key) return restoredDiffHydration.promise;
    const hydration = hydrate();
    const promise = hydration.then(() => generation === sessionLoadGeneration).catch((cause) => {
      if (generation === sessionLoadGeneration) {
        target.diagnosticCopy(
          "notification.historyDiffUnavailable",
          "notification.historyDiffUnavailableDetail",
          cause instanceof Error ? cause.message : "Session Diff hydration error",
        );
      }
      return false;
    }).finally(() => {
      if (restoredDiffHydration?.key === key) restoredDiffHydration = undefined;
    });
    restoredDiffHydration = { key, promise };
    return promise;
  };

  async function hydrateArtifactBackedDiff(
    runId: string,
    sessionId: string,
    occurredAt: string,
    entries: readonly DiffEntry[],
    totalEntries: number,
    truncated: boolean,
    isCurrent: () => boolean,
    target: AppProjectionController,
  ): Promise<void> {
    if (!isCurrent()) return;
    target.workspaceDiff(
      runId,
      sessionId,
      occurredAt,
      entries,
      new Map(),
      totalEntries,
      truncated,
    );
  }
  terminalObserver = (event, delivery) => {
    if (event.type === "run/started"
      && projection.getSnapshot().selectedSessionId === event.sessionId) {
      pendingLiveDiff = {
        event,
        generation: sessionLoadGeneration,
        revision: ++liveDiffRevision,
      };
      return;
    }
    if (workspaceMayHaveChanged(event)
      && projection.getSnapshot().selectedSessionId === event.sessionId) {
      pendingLiveDiff = {
        event,
        generation: sessionLoadGeneration,
        revision: ++liveDiffRevision,
      };
      // Keep the bounded Java Diff demand-loaded. A settled mutation is
      // retained for the next explicit Changes/Diff view; refreshing it while
      // the user is still watching the Timeline would spend a large read and
      // parse budget on a surface they did not request.
      if (requestedSessionDiffId === event.sessionId) void ensureSessionDiff();
      return;
    }
    if (event.type !== "run/completed" && event.type !== "run/failed") return;
    if (delivery !== undefined
      && (delivery.changeCount > 0 || delivery.changeEvidenceTruncated)
      && projection.getSnapshot().selectedSessionId === event.sessionId) {
      pendingLiveDiff = {
        event,
        generation: sessionLoadGeneration,
        revision: ++liveDiffRevision,
      };
      if (requestedSessionDiffId === event.sessionId) {
        void ensureSessionDiff();
      }
    }
    const target = sessionProjections.controllerForSession(event.sessionId);
    const pendingInputs = sessionProjections.snapshotForSession(event.sessionId)?.pendingInputs;
    const epoch = authorityEpoch();
    const refresh = startTerminalSessionRefresh({
      refreshCatalogs: refreshTerminalCatalogs,
      openSession: () => client.openSession({
        sessionId: event.sessionId,
        maxTranscriptItems: capabilities.maxSessionTranscriptItems,
        maxEvidenceItems: capabilities.maxSessionRunEvidenceItems,
      }),
      applyOpened: (opened) => {
        if (target !== sessionProjections.existingControllerForSession(event.sessionId)
          || epoch !== authorityEpoch()) return;
        target.taskBrief(opened.brief);
        target.taskCriterionEvidence(opened.criterionEvidence);
        // A terminal aggregate cannot replace input facts observed after it was requested.
        if (capabilities.sessionInputs
          && pendingInputs === sessionProjections.snapshotForSession(event.sessionId)?.pendingInputs) {
          target.sessionInputs(event.sessionId, opened.inputs.items);
        }
      },
    });
    void run(() => refresh.catalogs);
    if (refresh.session !== undefined) {
      const sessionRefresh = refresh.session;
      void run(() => sessionRefresh);
    }
  };
  const selectedSessionId = projection.getSnapshot().selectedSessionId;
  await Promise.all([
    selectedSessionId.length > 0
      ? hydrateSession(
          selectedSessionId,
          shouldPreserveReattachedRun(reattachedRunningSessionIds, selectedSessionId),
        )
      : Promise.resolve(),
    startupSecondaryCatalogs ?? Promise.resolve(),
  ]);
  startupSecondaryCatalogs = undefined;

  const admissionsInFlight = new Set<string>();
  const admitComposer = async (
    retention: ComposerAdmissionRetention,
    prepare: () => PromptDraft | Promise<PromptDraft>,
  ): Promise<ComposerAdmissionResult> => {
    const slot = retention.sourceState.sessionId;
    let state = retention.sourceState;
    if (admissionsInFlight.has(slot)) return { outcome: "unconfirmed", state };
    admissionsInFlight.add(slot);
    let sent = false;
    let accepted = false;
    let rejected = false;
    let previousAttemptRetained = false;
    const retainExact = async (draft: PromptDraft, expectedDraft?: PromptDraft) => {
      state = { ...state, draft };
      const saved = await retention.retain(state, expectedDraft);
      if (saved === undefined || saved.sessionId !== slot || !sameProductDraft(saved.draft, draft)) {
        throw new Error("The exact task request was not confirmed in Product State");
      }
      state = saved;
    };
    const selectTarget = async (sessionId: string) => {
      const selectedSessionId = projection.getSnapshot().selectedSessionId;
      if (selectedSessionId !== slot && selectedSessionId !== sessionId) return;
      sessionProjections.selectSession(sessionId);
      await hydrateSession(sessionId);
      if (projection.getSnapshot().selectedSessionId === sessionId) writeSessionNavigation(sessionId, "replace");
    };
    const startExact = async (
      prepared: Extract<PreparedComposerAdmission, { readonly method: "run/start" }>,
    ) => {
      const request = retainedRunStartRequest(state.draft, prepared);
      await withRunAdmissionProjection({
        projections: sessionProjections,
        sessionId: request.sessionId,
        prompt: prepared.transition === "safe-recovery" ? "" : promptDraftToPlainText(withoutProductDraftControls(state.draft)).trim(),
        fromDisplayedDraft: slot.length === 0 && projection.getSnapshot().selectedSessionId.length === 0,
        onAlreadyCommitted: () => { void run(() => selectTarget(request.sessionId)); },
        start: async () => {
          sent = true;
          const result = await client.startRun(request);
          accepted = true;
          return result;
        },
      });
      await refreshSessionInputsAfterReceipt(request.sessionId);
    };
    try {
      previousAttemptRetained = retainedComposerAdmission(state.draft) !== undefined;
      if (!capabilities.productState) throw new Error("Task admission requires retained Product State");
      await retainExact(await prepare());
      const prepared = retainedComposerAdmission(state.draft);
      if (prepared === undefined) throw new Error("Retained admission controls are unavailable");
      const sessionId = productSubmissionSessionId(state.draft);
      const inputId = productSubmissionId(state.draft);
      if (prepared.method === "run/steer" || prepared.method === "run/followUp") {
        sent = true;
        const request = { runId: prepared.runId, inputId,
          prompt: promptDraftToSubmission(withoutProductDraftControls(state.draft)) };
        const receipt = prepared.method === "run/steer"
          ? await client.steer(request) : await client.followUp(request);
        accepted = receipt.accepted;
        rejected = !receipt.accepted;
        await refreshSessionInputsAfterReceipt(sessionId);
        if (!receipt.accepted) {
          controller.diagnosticCopy("notification.operationRejected", undefined, receipt.reason);
          return { outcome: "rejected", state };
        }
      } else if (prepared.method === "run/cancel") {
        const { interruptAndSend } = await import("./interrupt-and-send");
        let terminalObserved = false;
        await interruptAndSend({
          runId: prepared.runId,
          sessionId,
          dependencies: {
            cancel: async (runId) => {
              // A resumed transition may have lost the cancellation receipt.
              // Only terminal evidence for this exact Run lets us skip cancellation.
              if (sessionProjections.existingControllerForSession(sessionId)?.activeRunId() !== runId) {
                const evidence = await client.readSessionRunEvidence({ sessionId,
                  snapshotVersion: -1, beforeVersion: 0, maxItems: capabilities.maxSessionRunEvidenceItems });
                terminalObserved = evidence.items.some((item) => item.runId === runId);
                if (terminalObserved) return { accepted: true, reason: "Original Run is terminal" };
              }
              sent = true;
              const receipt = await client.cancelRun({ runId, reason: "Interrupted to apply retained user guidance" });
              rejected = !receipt.accepted;
              return receipt;
            },
            waitForTerminal: (runId) => terminalObserved ? Promise.resolve() : client.waitForTerminal(runId),
            refreshSessions: async () => { await refreshSessions(); },
            session: findActiveSession,
            recover: (sourceSessionId, targetSessionId) => {
              sent = true;
              return client.recoverSession({ sourceSessionId, targetSessionId, modelProfile: "INHERIT" });
            },
            // The concrete replacement is retained in the original slot before navigation.
            select: async () => undefined,
          },
          startReplacement: async (targetSessionId, continuation) => {
            const start: PreparedComposerAdmission = { method: "run/start", intent: continuation,
              approvalPolicy: continuation === "NORMAL" ? prepared.approvalPolicy : "REQUEST_APPROVAL",
              collaborationMode: continuation === "NORMAL" ? prepared.collaborationMode : "DEFAULT",
              transition: "interrupt-and-send", recoverySourceSessionId: "" };
            const previous = state.draft;
            await retainExact(bindComposerAdmission(previous, inputId, targetSessionId, "", start), previous);
            await selectTarget(targetSessionId);
            await startExact(start);
          },
        });
      } else if (prepared.recoverySourceSessionId.length > 0) {
        const { safelyResumeInterruptedTask } = await import("./safe-recovery");
        await safelyResumeInterruptedTask({
          sourceSessionId: prepared.recoverySourceSessionId,
          createSessionId: () => sessionId,
          dependencies: {
            recover: (sourceSessionId, targetSessionId) => {
              sent = true;
              return client.recoverSession({ sourceSessionId, targetSessionId, modelProfile: "INHERIT" });
            },
            refreshSessions: async () => { await refreshSessions(); },
            session: findActiveSession,
            select: selectTarget,
            start: () => startExact(prepared),
          },
        });
      } else {
        await startExact(prepared);
      }
      return { outcome: accepted ? "accepted" : "unconfirmed", state };
    } catch (cause) {
      if (cause instanceof AppRemoteError && cause.rpcCode === WINDOWS_LOCAL_SANDBOX_UNAVAILABLE_RPC_CODE
          && cause.reasonCode === "protocol.invalid-state") {
        rejected = true;
        controller.diagnosticCopy("notification.operationRejected", "notification.windowsLocalSandboxUnavailable");
      } else {
        controller.diagnosticCopy("notification.operationRejected", undefined,
          cause instanceof Error ? cause.message : "App Protocol error");
      }
      return { outcome: accepted ? "accepted" : rejected ? "rejected"
        : previousAttemptRetained || sent && !(cause instanceof AppRequestNotSent) ? "unconfirmed" : "not-sent", state };
    } finally {
      admissionsInFlight.delete(slot);
    }
  };

  const submit = async (intent: ComposerIntent, options: ComposerAdmissionOptions): Promise<ComposerAdmissionResult> =>
    admitComposer(options, async () => {
      const retained = retainedComposerAdmission(intent.draft);
      if (retained !== undefined) return intent.draft;
      const snapshot = projection.getSnapshot();
      if (snapshot.selectedSessionId !== options.sourceState.sessionId) {
        throw new Error("The submission's original draft slot is no longer selected");
      }
      const automaticRecovery = intent.type === "recover";
      const effectiveDraft = automaticRecovery
        ? recoveryPromptDraft(snapshot.taskBrief.objective || snapshot.sessions.find(
          (session) => session.id === snapshot.selectedSessionId)?.title || "", intent.draft)
        : intent.draft;
      if (promptDraftToPlainText(withoutProductDraftControls(effectiveDraft)).trim().length === 0) {
        throw new Error("The task request is empty");
      }
      if (intent.type === "answer-interaction") {
        throw new Error("The App Protocol does not advertise question/answer support");
      }
      const activeRunId = controller.activeRunId();
      let sessionId = options.sessionId;
      let modelProfileId = "";
      let prepared: PreparedComposerAdmission;
      const approvalPolicy = protocolApprovalPolicy(productApprovalPolicy(effectiveDraft));
      const collaborationMode = productCollaborationMode(effectiveDraft) === "plan" ? "PLAN" : "DEFAULT";
      if (intent.type === "steer" || intent.type === "queue" || intent.type === "interrupt-and-send") {
        if (activeRunId.length === 0 || snapshot.selectedSessionId.length === 0) {
          throw new Error("No active run is available for this retained guidance");
        }
        sessionId = snapshot.selectedSessionId;
        prepared = intent.type === "interrupt-and-send"
          && snapshot.phase !== "waiting-for-approval" && snapshot.phase !== "waiting-for-question"
          ? { method: "run/cancel", runId: activeRunId, approvalPolicy, collaborationMode }
          : { method: intent.type === "queue" ? "run/followUp" : "run/steer", runId: activeRunId };
      } else {
        if (activeRunId.length === 0 && sessionProjections.hasActiveRuns() && !capabilities.parallelRuns) {
          throw new Error("Another active Run requires an independent workspace");
        }
        if (sessionId.length === 0) throw new Error("Retained Session identity is unavailable");
        let summary = knownSessions.get(sessionId);
        if (!summary && snapshot.selectedSessionId === sessionId) {
          summary = await findActiveSession(sessionId);
          if (projection.getSnapshot().selectedSessionId !== sessionId) {
            throw new Error("The submission's original draft slot is no longer selected");
          }
        }
        const continuation = summary?.continuation ?? "NORMAL";
        if (continuation === "RECOVERY_REQUIRED") {
          throw new Error("This session has an incomplete commit boundary and requires recovery");
        }
        const runIntent = continuation === "RECOVERY" ? "RECOVERY"
          : hasPreparedVerificationRequest(effectiveDraft, sessionId) ? "DELIVERY_RECOVERY" : "NORMAL";
        modelProfileId = runIntent === "NORMAL" ? options.modelProfileId : "";
        prepared = { method: "run/start", intent: runIntent,
          approvalPolicy: runIntent === "NORMAL" ? approvalPolicy : "REQUEST_APPROVAL",
          collaborationMode: runIntent === "NORMAL" ? collaborationMode : "DEFAULT",
          transition: runIntent === "DELIVERY_RECOVERY" ? "delivery-recovery" : automaticRecovery ? "safe-recovery" : "",
          recoverySourceSessionId: "" };
      }
      const inputId = (productSubmissionSessionId(intent.draft) === sessionId
        && productSubmissionModelProfileId(intent.draft) === modelProfileId
        ? reusableProductSubmissionId(intent.draft) : "") || `msg_${secureRandomUuid()}`;
      return bindComposerAdmission(effectiveDraft, inputId, sessionId, modelProfileId, prepared);
    });

  const loadProductState = async (
    sessionId: string,
  ): Promise<WorkbenchProductState> => {
    if (!capabilities.productState) {
      return createDefaultProductState(sessionId);
    }
    try {
      const state = await client.readProductState({ sessionId });
      return {
        revision: state.revision,
        sessionId: state.sessionId,
        preferences: state.preferences,
        draft: promptDraftFromProductState(state.draft),
      };
    } catch (cause) {
      controller.diagnosticCopy(
        "notification.productStateRestore",
        undefined,
        cause instanceof Error ? cause.message : "Product State error",
      );
      throw cause;
    }
  };
  const persistProductState = async (
    [desired, expectedDraft]: readonly [WorkbenchProductState, PromptDraft | undefined],
  ): Promise<WorkbenchProductState | undefined> => {
    if (!capabilities.productState) return desired;
    try {
      const { persistProductState: persistJavaProductState } = await import("./product-state-persistence");
      return await persistJavaProductState(client, desired, expectedDraft);
    } catch (cause) {
      controller.diagnosticCopy(
        "notification.productStateSave",
        undefined,
        cause instanceof Error ? cause.message : "Product State error",
      );
      return undefined;
    }
  };
  // Product State has one Java revision stream. Debounced typing, an explicit
  // submit boundary, and the post-submit clear can otherwise race with the
  // same expected revision and let an older draft overwrite a newer one.
  // Preserve invocation order and rebase each write only after its predecessor
  // settles.
  const writeProductState = createProductStateWriteQueue(persistProductState);
  const saveProductState: WorkbenchActions["saveProductState"] = (state, expectedDraft) =>
    writeProductState([state, expectedDraft]);
  const diffPatchCache = new Map<string, {
    readonly bytes: number;
    readonly value: Promise<string>;
  }>();
  let retainedDiffPatchBytes = 0;
  const readDiffPatch: NonNullable<WorkbenchActions["readDiffPatch"]> = (artifact) => {
    const bytes = artifact.bytes ?? 0;
    const digest = artifact.digest ?? "";
    if (artifact.stream !== "diff" || bytes <= 0 || bytes > 16 * 1_024 * 1_024
      || !/^[a-f0-9]{64}$/u.test(digest)) {
      return Promise.reject(new Error("Diff artifact metadata is invalid"));
    }
    const key = `${artifact.uri}\u0000${digest}\u0000${bytes}`;
    const cached = diffPatchCache.get(key);
    if (cached !== undefined) {
      diffPatchCache.delete(key);
      diffPatchCache.set(key, cached);
      return cached.value;
    }
    while (diffPatchCache.size > 0
      && (diffPatchCache.size >= 6 || retainedDiffPatchBytes + bytes > 16 * 1_024 * 1_024)) {
      const oldestKey = diffPatchCache.keys().next().value as string | undefined;
      if (oldestKey === undefined) break;
      const oldest = diffPatchCache.get(oldestKey);
      diffPatchCache.delete(oldestKey);
      retainedDiffPatchBytes -= oldest?.bytes ?? 0;
    }
    const value = import("./artifact-hydration").then(({ readVerifiedTextArtifact }) =>
      readVerifiedTextArtifact(
        client,
        artifact.uri,
        digest,
        bytes,
        capabilities.maxArtifactPageBytes,
      ));
    const entry = { bytes, value };
    diffPatchCache.set(key, entry);
    retainedDiffPatchBytes += bytes;
    void value.catch(() => {
      if (diffPatchCache.get(key) !== entry) return;
      diffPatchCache.delete(key);
      retainedDiffPatchBytes -= bytes;
    });
    return value;
  };
  const stagePromptArtifact = async ({
    kind,
    label,
    mediaType,
    bytes,
  }: PromptAttachmentInput & {
    readonly kind: "pasted-text" | "report";
  }): Promise<PromptAttachment | undefined> => {
    if (!capabilities.productArtifacts) {
      controller.diagnosticCopy(
        "notification.attachmentRejected",
        "notification.attachmentCapability",
      );
      return undefined;
    }
    try {
      if (bytes.length === 0
        || bytes.length > capabilities.maxProductArtifactBytes
        || bytes.length > capabilities.maxProductArtifactContextBytes) {
        throw new Error(
          `Text attachment must be between 1 and ${Math.min(
            capabilities.maxProductArtifactBytes,
            capabilities.maxProductArtifactContextBytes,
          )} bytes`,
        );
      }
      const digest = new Sha256Accumulator();
      digest.updateBytes(bytes);
      const sha256 = digest.digestHex();
      const selectedSessionId = projection.getSnapshot().selectedSessionId;
      const scope = selectedSessionId.length > 0 ? "SESSION" as const : "DRAFT" as const;
      let uploadId = "";
      let committed: Awaited<ReturnType<typeof client.stageProductArtifact>> | undefined;
      for (let offset = 0; offset < bytes.length;) {
        const end = Math.min(
          bytes.length,
          offset + capabilities.maxProductArtifactChunkBytes,
        );
        const result = await client.stageProductArtifact({
          uploadId,
          kind,
          scope,
          sessionId: selectedSessionId,
          label,
          mediaType,
          totalBytes: bytes.length,
          sha256,
          offset,
          data: encodeCanonicalBase64(bytes.subarray(offset, end)),
        });
        uploadId = result.uploadId;
        committed = result;
        offset = end;
      }
      if (committed?.complete !== true) {
        throw new Error("Artifact commit receipt was incomplete");
      }
      return {
        id: committed.artifactId,
        kind,
        label,
        mediaType,
        bytes: bytes.length,
        artifactUri: committed.artifactUri,
        preview: committed.preview,
      };
    } catch (cause) {
      controller.diagnosticCopy(
        "notification.attachmentRejected",
        undefined,
        cause instanceof Error ? cause.message : "Product Artifact error",
      );
      return undefined;
    }
  };
  const stageLargePaste = async (
    text: string,
  ): Promise<PromptAttachment | undefined> => {
    const bytes = new TextEncoder().encode(text);
    return stagePromptArtifact({
      kind: "pasted-text",
      label: `Pasted text · ${bytes.length.toLocaleString()} bytes`,
      mediaType: "text/plain",
      bytes,
    });
  };
  const stageTextAttachment = async (
    input: PromptAttachmentInput,
  ): Promise<PromptAttachment | undefined> => {
    if (input.bytes.length === 0 || input.bytes.length > Math.min(
      capabilities.maxProductArtifactBytes, capabilities.maxProductArtifactContextBytes,
    )) {
      // Delegate the rejection diagnostic without allocating a decoded copy.
      return stagePromptArtifact({ ...input, kind: "report" });
    }
    try {
      new TextDecoder("utf-8", { fatal: true }).decode(input.bytes);
    } catch {
      controller.diagnosticCopy(
        "notification.attachmentRejected",
        "notification.textOnlyAttachment",
      );
      return undefined;
    }
    const mediaType = normalizedTextMediaType(input.mediaType);
    if (mediaType === undefined) {
      controller.diagnosticCopy(
        "notification.attachmentRejected",
        "notification.supportedTextTypes",
      );
      return undefined;
    }
    return stagePromptArtifact({
      kind: "report",
      label: `${safeAttachmentLabel(input.label)} · ${input.bytes.length.toLocaleString()} bytes`,
      mediaType,
      bytes: input.bytes,
    });
  };

  const readArtifactPage = async (
    artifact: ArtifactRef,
    offset: number,
    state: ArtifactDecodeState,
    options?: ArtifactPageReadOptions,
  ) => {
    const { readArtifactWindow } = await import("./artifact-page-reader");
    return readArtifactWindow(client, capabilities.maxArtifactPageBytes, artifact, offset, state, options);
  };
  return {
    projection,
    notices,
    actions: {
      maxActiveRuns: capabilities.maxActiveRuns,
      planRuns: capabilities.planRuns,
      ...(capabilities.managedWorktrees ? {
        createManagedWorktree: (sessionId: string) => client.createManagedWorktree({ sessionId }),
      } : {}),
      ...(capabilities.interactiveTerminals ? {
        terminal: {
          listTerminals: (sessionId: string): Promise<TerminalListResult> =>
            client.listTerminals({ sessionId }),
          openTerminal: (sessionId: string, columns: number, rows: number): Promise<TerminalOpenResult> =>
            client.openTerminal({ sessionId, columns, rows }),
          readTerminal: (terminalId: string, cursor: number, maxCharacters: number): Promise<TerminalReadResult> =>
            client.readTerminal({ terminalId, cursor, maxCharacters }),
          writeTerminal: (terminalId: string, input: string): Promise<TerminalWriteResult> =>
            client.writeTerminal({ terminalId, input }),
          resizeTerminal: (terminalId: string, columns: number, rows: number): Promise<TerminalResizeResult> =>
            client.resizeTerminal({ terminalId, columns, rows }),
          closeTerminal: (terminalId: string): Promise<TerminalCloseResult> =>
            client.closeTerminal({ terminalId }),
        },
      } : {}),
      ensureSessionDiff,
      releaseSessionDiff: (sessionId) => {
        if (requestedSessionDiffId === sessionId) requestedSessionDiffId = "";
      },
      prefetchSession: prefetchTranscript,
      cancelPendingSessionSelection: () => {
        if (pendingSessionSelection === sessionRequestGeneration) sessionRequestGeneration++;
      },
      selectSession: async (id) => {
        const generation = ++sessionRequestGeneration;
        pendingSessionSelection = generation;
        try {
          // A Host-admitted task can already be selected or running before its first catalog summary.
          if (!knownSessions.has(id) && selectedProjection.getSnapshot().selectedSessionId !== id
            && sessionProjections.activeRunIdForSession(id).length === 0) {
            if (!await findActiveSession(id, () => generation === sessionRequestGeneration)
              || generation !== sessionRequestGeneration) return false;
          }
          const preserveLiveRun = sessionProjections.activeRunIdForSession(id).length > 0;
          await hydrateSession(id, preserveLiveRun, () => {
            sessionProjections.selectSession(id);
            transcriptWindow = undefined;
            runEvidenceWindow = undefined;
          }, generation);
          return generation === sessionRequestGeneration && selectedProjection.getSnapshot().selectedSessionId === id;
        } catch (cause) {
          if (generation !== sessionRequestGeneration) return false;
          controller.diagnosticCopy(
            "notification.operationRejected",
            undefined,
            cause instanceof Error ? cause.message : "Session hydration error",
          );
          return false;
        } finally {
          if (pendingSessionSelection === generation) pendingSessionSelection = undefined;
        }
      },
      newSession: () => {
        sessionProjections.newTask();
        sessionLoadGeneration = ++sessionRequestGeneration;
        transcriptWindow = undefined;
        runEvidenceWindow = undefined;
      },
      ...(capabilities.sessionFork ? {
      sessionHistoricalFork: capabilities.sessionHistoricalFork,
      forkSession: async (sourceSessionId: string, sourceVersion = -1) => {
        if (sessionProjections.activeRunIdForSession(sourceSessionId).length > 0) return undefined;
        const targetSessionId = `session_${secureRandomUuid()}`;
        try {
          const result = await client.forkSession({
            sourceSessionId,
            targetSessionId,
            sourceVersion,
            modelProfile: "INHERIT",
          });
          if (result.sourceSessionId !== sourceSessionId
            || result.targetSessionId !== targetSessionId) {
            throw new Error("Session fork returned mismatched lineage");
          }
          await refreshSessions();
          const target = await findActiveSession(targetSessionId);
          if (target?.forkedFromSessionId !== sourceSessionId) {
            throw new Error("Session fork was not published in the authoritative task directory");
          }
          return targetSessionId;
        } catch (cause) {
          controller.diagnosticCopy(
            "notification.sessionForkFailed",
            "notification.sessionForkRetry",
            cause instanceof Error ? cause.message : "Session fork failed",
          );
          return undefined;
        }
      },
      } : {}),
      loadMoreSessions: async (archived) => {
        try {
          return await loadSessionDirectoryPage(archived);
        } catch (cause) {
          controller.diagnosticCopy(
            "notification.sessionDirectoryLoadFailed",
            "notification.sessionDirectoryLoadRetry",
            cause instanceof Error ? cause.message : "Session directory pagination failed",
          );
          return true;
        }
      },
      searchProjectTasks: async (query, archived) => controller.projectTaskSearch(
        await client.searchProjectTasks({ query: query.trim(), limit: 30, archived }),
        archived,
      ),
      loadEarlierSessionHistory: async () => {
        const current = transcriptWindow;
        const selectedSessionId = projection.getSnapshot().selectedSessionId;
        if (current === undefined || current.sessionId !== selectedSessionId) {
          return { hasMore: selectedSessionId.length > 0 };
        }
        const target = sessionProjections.existingControllerForSession(current.sessionId);
        if (target === undefined) return { hasMore: false };
        const currentEvidence = runEvidenceWindow;
        const transcriptHasMore = current.hasMore && current.pagesLoaded < 20;
        const evidenceHasMore = currentEvidence?.hasMore === true
          && currentEvidence.pagesLoaded < 20;
        if (!transcriptHasMore && !evidenceHasMore) return { hasMore: false };
        const generation = sessionLoadGeneration;
        const ownsWindow = () => generation === sessionLoadGeneration
          && projection.getSnapshot().selectedSessionId === current.sessionId
          && transcriptWindow === current && runEvidenceWindow === currentEvidence;
        const currentHistoryResult = () => ({
          hasMore: projection.getSnapshot().selectedSessionId === current.sessionId
            && (transcriptWindow?.hasMore === true || runEvidenceWindow?.hasMore === true),
        });
        try {
          const [page, evidence] = await Promise.all([
            transcriptHasMore
              ? client.readSessionTranscript({
                  sessionId: current.sessionId,
                  snapshotVersion: current.snapshotVersion,
                  beforeSequence: current.nextBeforeSequence,
                  maxItems: capabilities.maxSessionTranscriptItems,
                })
              : undefined,
            evidenceHasMore && currentEvidence !== undefined
              ? prependSessionRunEvidenceWindow(
                  client,
                  currentEvidence,
                  capabilities.maxSessionRunEvidenceItems,
                )
              : undefined,
          ]);
          if (!ownsWindow()) return currentHistoryResult();
          if (page !== undefined && page.found) {
            const pagesLoaded = current.pagesLoaded + 1;
            const hasMore = page.hasMore && pagesLoaded < 20;
            const items = [...page.items, ...current.items];
            transcriptWindow = {
              sessionId: current.sessionId,
              snapshotVersion: current.snapshotVersion,
              nextBeforeSequence: page.nextBeforeSequence,
              items,
              hasMore,
              pagesLoaded,
            };
            target.sessionTranscript(
              current.sessionId,
              items,
              page.hasMore && !hasMore,
              true,
            );
          }
          if (evidence !== undefined) {
            runEvidenceWindow = evidence;
            target.sessionRunEvidence(
              current.sessionId,
              evidence.items,
              evidence.hasEarlierEvidence ?? evidence.hasMore,
              true,
            );
          }
          return currentHistoryResult();
        } catch (cause) {
          if (!ownsWindow()) return currentHistoryResult();
          target.diagnosticCopy(
            "notification.historyLoadFailed",
            "notification.historyLoadRetry",
            cause instanceof Error ? cause.message : "Session transcript pagination failed",
          );
          return { hasMore: true };
        }
      },
      ...(capabilities.sessionRename ? {
      renameSession: async (sessionId: string, title: string) => {
        try {
          const result = await client.renameSession({ sessionId, title });
          if (!result.renamed) {
            controller.diagnosticCopy(
              "notification.sessionRenameFailed",
              "notification.sessionMissing",
            );
            await refreshSessions();
            return false;
          }
          controller.sessionRenamed(sessionId, result.title);
          await refreshAfterSessionChange();
          return true;
        } catch (cause) {
          controller.diagnosticCopy(
            "notification.sessionRenameFailed",
            "notification.sessionRenameRetry",
            cause instanceof Error ? cause.message : "Session rename failed",
          );
          return false;
        }
      },
      } : {}),
      ...(capabilities.sessionArchive ? {
      archiveSession: async (sessionId: string, archived: boolean) => {
        try {
          const result = await client.archiveSession({ sessionId, archived });
          if (result.found) {
            await refreshAfterSessionChange(archived ? sessionId : undefined);
            return true;
          }
          await refreshSessions();
          const desiredStateReached = archived
            ? !knownSessions.has(sessionId)
            : knownSessions.has(sessionId);
          if (!result.found && !desiredStateReached) {
            controller.diagnosticCopy(
              "notification.sessionArchiveFailed",
              "notification.sessionMissing",
            );
            return false;
          }
          if (archived) await leaveMissingSelectedSession(sessionId);
          if (archived) sessionProjections.removeSession(sessionId);
          return true;
        } catch (cause) {
          controller.diagnosticCopy(
            "notification.sessionArchiveFailed",
            "notification.sessionArchiveRetry",
            cause instanceof Error ? cause.message : "Session archive failed",
          );
          return false;
        }
      },
      } : {}),
      ...(capabilities.sessionDelete ? {
      deleteSession: async (sessionId: string) => {
        try {
          const result = await client.deleteSession({ sessionId });
          if (result.deleted) {
            await refreshAfterSessionChange(sessionId);
          } else {
            await refreshSessions();
          }
          if (!result.deleted && knownSessions.has(sessionId)) {
            controller.diagnosticCopy(
              "notification.sessionDeleteFailed",
              "notification.sessionMissing",
            );
            return false;
          }
          if (result.cleanupPending) {
            controller.diagnosticCopy(
              "notification.sessionDeleteCleanupPending",
              "notification.sessionDeleteCleanupPendingDetail",
            );
          }
          if (!result.deleted) {
            await leaveMissingSelectedSession(sessionId);
            sessionProjections.removeSession(sessionId);
          }
          return true;
        } catch (cause) {
          controller.diagnosticCopy(
            "notification.sessionDeleteFailed",
            "notification.sessionDeleteRetry",
            cause instanceof Error ? cause.message : "Session delete failed",
          );
          await refreshSessions().catch(() => undefined);
          return false;
        }
      },
      } : {}),
      updateTaskBrief: async (brief) => {
        const generation = sessionLoadGeneration;
        const ownsDisplay = () => generation === sessionLoadGeneration
          && projection.getSnapshot().selectedSessionId === brief.sessionId;
        try {
          const result = await client.updateTaskBrief({
            sessionId: brief.sessionId,
            expectedRevision: brief.revision,
            objective: brief.objective,
            successCriteria: brief.successCriteria.map((item) => ({
              id: item.id,
              text: item.text,
              evidenceBinding: item.evidenceBinding,
            })),
            constraints: brief.constraints.map((item) => ({
              id: item.id,
              text: item.text,
              evidenceBinding: "NONE" as const,
            })),
          });
          sessionProjections.existingControllerForSession(brief.sessionId)?.taskBrief(result.brief);
          if (!result.applied && ownsDisplay()) {
            controller.diagnosticCopy(
              "notification.taskBriefConflict",
              "notification.taskBriefConflictDetail",
            );
          }
          return result.applied;
        } catch (cause) {
          if (ownsDisplay()) controller.diagnosticCopy(
            "notification.taskBriefSaveFailed",
            undefined,
            cause instanceof Error ? cause.message : "Task Brief error",
          );
          return false;
        }
      },
      ...(capabilities.gitDelivery ? {
      gitDelivery: {
      preview: async (sessionId: string, runId: string) => {
        const retained = sessionProjections.snapshotForSession(sessionId)?.gitDelivery;
        if (retained !== undefined && [retained, retained.push, retained.pullRequest].some(hasUnsettledGitWrite)) {
          return false;
        }
        if (sessionProjections.hasActiveRuns()) {
          controller.diagnosticCopy(
            "notification.deliveryBusy",
            "notification.deliveryBusyDetail",
          );
          return false;
        }
        const operationId = secureRandomUuid();
        sessionProjections.applySession(sessionId, (current) => ({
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
        try {
          const preview = await client.previewGitDelivery({ sessionId, runId });
          sessionProjections.applySession(sessionId, (current) =>
            current.gitDelivery.operationId !== operationId
              ? current
              : {
                  ...current,
                  gitDelivery: {
                    phase: preview.outcome === "READY" ? "ready" : "settled",
                    operationId,
                    preview,
                    result: null,
                    error: "",
                    push: current.gitDelivery.push,
                    pullRequest: current.gitDelivery.pullRequest,
                  },
                },
          );
          return true;
        } catch (cause) {
          sessionProjections.applySession(sessionId, (current) =>
            current.gitDelivery.operationId !== operationId
              ? current
              : {
                  ...current,
                  gitDelivery: {
                    ...current.gitDelivery,
                    phase: "settled",
                    error: cause instanceof Error ? cause.message : "Git delivery preview failed",
                  },
                },
          );
          return false;
        }
      },
      commit: async (message: string) => {
        const delivery = sessionProjections.displayedSnapshot().gitDelivery;
        if (hasUnsettledGitWrite(delivery)) return false;
        const preview = delivery.preview;
        const existingReceipt = delivery.result?.receipt[0] ?? preview?.receipt[0];
        if (preview === null || delivery.operationId.length === 0
          || existingReceipt === undefined && (preview.outcome !== "READY" || delivery.phase !== "ready")) {
          return false;
        }
        const sessionId = preview.sessionId;
        const operationId = delivery.operationId;
        sessionProjections.applySession(sessionId, (current) =>
          current.gitDelivery.operationId !== operationId
            ? current
            : {
                ...current,
                gitDelivery: { ...current.gitDelivery, phase: "committing", error: "" },
              },
        );
        try {
          const result = await client.commitGitDelivery({
            operationId: existingReceipt?.operationId ?? operationId,
            sessionId: preview.sessionId,
            runId: preview.runId,
            expectedHeadOid: existingReceipt?.parentOid ?? preview.headOid,
            expectedTreeOid: existingReceipt?.treeOid ?? preview.treeOid,
            previewDigest: existingReceipt === undefined ? preview.previewDigest : "",
            message: existingReceipt?.message ?? message,
          });
          sessionProjections.applySession(sessionId, (current) =>
            current.gitDelivery.operationId !== operationId
              ? current
              : {
                  ...current,
                  gitDelivery: { ...current.gitDelivery, phase: "settled", result },
                },
          );
          if (result.deliveryComplete) {
            await refreshSessions().catch((cause) => controller.diagnosticCopy(
              "notification.operationRejected",
              undefined,
              cause instanceof Error ? cause.message : "Task inbox refresh failed",
            ));
          }
          return true;
        } catch (cause) {
          sessionProjections.applySession(sessionId, (current) =>
            current.gitDelivery.operationId !== operationId
              ? current
              : {
                  ...current,
                  gitDelivery: {
                    ...current.gitDelivery,
                    phase: cause instanceof AppRequestNotSent ? delivery.phase : "unconfirmed",
                    error: cause instanceof Error ? cause.message : "Git delivery commit failed",
                  },
                },
          );
          return false;
        }
      },
      reconcile: async () => {
        const delivery = sessionProjections.displayedSnapshot().gitDelivery;
        const preview = delivery.preview;
        const existingReceipt = delivery.result?.receipt[0] ?? preview?.receipt[0];
        if (preview === null || delivery.operationId.length === 0
          || preview.outcome !== "READY" && existingReceipt === undefined) {
          return false;
        }
        const sessionId = preview.sessionId;
        const operationId = delivery.operationId;
        sessionProjections.applySession(sessionId, (current) =>
          current.gitDelivery.operationId !== operationId
            ? current
            : {
                ...current,
                gitDelivery: { ...current.gitDelivery, phase: "reconciling", error: "" },
              },
        );
        try {
          const result = await client.reconcileGitDelivery({
            operationId: existingReceipt?.operationId ?? operationId,
            sessionId: preview.sessionId,
            runId: preview.runId,
            expectedHeadOid: existingReceipt?.parentOid ?? preview.headOid,
            expectedTreeOid: existingReceipt?.treeOid ?? preview.treeOid,
            previewDigest: existingReceipt === undefined ? preview.previewDigest : "",
            message: existingReceipt?.message ?? preview.suggestedMessage,
          });
          sessionProjections.applySession(sessionId, (current) =>
            current.gitDelivery.operationId !== operationId
              ? current
              : {
                  ...current,
                  gitDelivery: { ...current.gitDelivery, phase: "settled", result },
                },
          );
          if (result.deliveryComplete) {
            await refreshSessions().catch((cause) => controller.diagnosticCopy(
              "notification.operationRejected",
              undefined,
              cause instanceof Error ? cause.message : "Task inbox refresh failed",
            ));
          }
          return true;
        } catch (cause) {
          sessionProjections.applySession(sessionId, (current) =>
            current.gitDelivery.operationId !== operationId
              ? current
              : {
                  ...current,
                  gitDelivery: {
                    ...current.gitDelivery,
                    phase: "unconfirmed",
                    error: cause instanceof Error ? cause.message : "Git delivery reconciliation failed",
                  },
                },
          );
          return false;
        }
      },
      previewPush: async () => {
        const delivery = sessionProjections.displayedSnapshot().gitDelivery;
        if (hasUnsettledGitWrite(delivery.push)) return false;
        const sessionId = delivery.preview?.sessionId ?? delivery.result?.sessionId ?? "";
        const runId = delivery.preview?.runId ?? delivery.result?.runId ?? "";
        if (sessionId.length === 0 || runId.length === 0 || sessionProjections.hasActiveRuns()
          || (delivery.result ?? delivery.preview)?.deliveryComplete !== true) return false;
        const operationId = secureRandomUuid();
        sessionProjections.applySession(sessionId, (current) => ({
          ...current,
          gitDelivery: {
            ...current.gitDelivery,
            push: { phase: "previewing", operationId, preview: null, result: null, error: "" },
          },
        }));
        try {
          const preview = await client.previewGitPush({ sessionId, runId });
          sessionProjections.applySession(sessionId, (current) => current.gitDelivery.push.operationId !== operationId
            ? current
            : {
                ...current,
                gitDelivery: {
                  ...current.gitDelivery,
                  push: {
                    phase: preview.outcome === "READY" ? "ready" : "settled",
                    operationId,
                    preview,
                    result: null,
                    error: "",
                  },
                },
              });
          return true;
        } catch (cause) {
          sessionProjections.applySession(sessionId, (current) => current.gitDelivery.push.operationId !== operationId
            ? current
            : {
                ...current,
                gitDelivery: {
                  ...current.gitDelivery,
                  push: { ...current.gitDelivery.push, phase: "settled",
                    error: cause instanceof Error ? cause.message : "Git Push preview failed" },
                },
              });
          return false;
        }
      },
      push: async () => {
        const delivery = sessionProjections.displayedSnapshot().gitDelivery;
        const push = delivery.push;
        const preview = push.preview;
        if (preview === null || preview.outcome !== "READY" || push.operationId.length === 0
          || push.phase !== "ready" || push.result !== null
          || (delivery.result ?? delivery.preview)?.deliveryComplete !== true) return false;
        const params = {
          operationId: push.operationId,
          sessionId: preview.sessionId,
          runId: preview.runId,
          remote: preview.remote,
          remoteLocation: preview.remoteLocation,
          branch: preview.branch,
          remoteRef: preview.remoteRef,
          expectedLocalOid: preview.localOid,
          expectedRemoteOid: preview.remoteOid,
          previewDigest: preview.previewDigest,
        } as const;
        sessionProjections.applySession(preview.sessionId, (current) => ({
          ...current,
          gitDelivery: { ...current.gitDelivery,
            push: { ...current.gitDelivery.push, phase: "pushing", error: "" } },
        }));
        try {
          const result = await client.pushGitDelivery(params);
          sessionProjections.applySession(preview.sessionId, (current) => {
            if (current.gitDelivery.push.operationId !== params.operationId) return current;
            return {
              ...current,
              gitDelivery: { ...current.gitDelivery,
                push: { ...current.gitDelivery.push, phase: "settled", result } },
            };
          });
          return true;
        } catch (cause) {
          sessionProjections.applySession(preview.sessionId, (current) => {
            if (current.gitDelivery.push.operationId !== params.operationId) return current;
            return {
              ...current,
              gitDelivery: { ...current.gitDelivery,
                push: { ...current.gitDelivery.push,
                  phase: cause instanceof AppRequestNotSent ? push.phase : "unconfirmed",
                  error: cause instanceof Error ? cause.message : "Git Push failed" } },
            };
          });
          return false;
        }
      },
      reconcilePush: async () => {
        const push = sessionProjections.displayedSnapshot().gitDelivery.push;
        const preview = push.preview;
        if (preview === null || preview.outcome !== "READY" || push.operationId.length === 0) return false;
        const params = {
          operationId: push.operationId,
          sessionId: preview.sessionId,
          runId: preview.runId,
          remote: preview.remote,
          remoteLocation: preview.remoteLocation,
          branch: preview.branch,
          remoteRef: preview.remoteRef,
          expectedLocalOid: preview.localOid,
          expectedRemoteOid: preview.remoteOid,
          previewDigest: preview.previewDigest,
        } as const;
        sessionProjections.applySession(preview.sessionId, (current) => ({
          ...current,
          gitDelivery: { ...current.gitDelivery,
            push: { ...current.gitDelivery.push, phase: "reconciling", error: "" } },
        }));
        try {
          const result = await client.reconcileGitPush(params);
          sessionProjections.applySession(preview.sessionId, (current) => {
            if (current.gitDelivery.push.operationId !== params.operationId) return current;
            return {
              ...current,
              gitDelivery: { ...current.gitDelivery,
                push: { ...current.gitDelivery.push, phase: "settled", result } },
            };
          });
          return true;
        } catch (cause) {
          sessionProjections.applySession(preview.sessionId, (current) => {
            if (current.gitDelivery.push.operationId !== params.operationId) return current;
            return {
              ...current,
              gitDelivery: { ...current.gitDelivery,
                push: { ...current.gitDelivery.push, phase: "unconfirmed",
                  error: cause instanceof Error ? cause.message : "Git Push reconciliation failed" } },
            };
          });
          return false;
        }
      },
      previewPullRequest: async () => {
        const delivery = sessionProjections.displayedSnapshot().gitDelivery;
        if (hasUnsettledGitWrite(delivery.pullRequest)) return false;
        const sessionId = delivery.push.preview?.sessionId ?? delivery.push.result?.sessionId
          ?? delivery.preview?.sessionId ?? delivery.result?.sessionId ?? "";
        const runId = delivery.push.preview?.runId ?? delivery.push.result?.runId
          ?? delivery.preview?.runId ?? delivery.result?.runId ?? "";
        if (sessionId.length === 0 || runId.length === 0 || sessionProjections.hasActiveRuns()) return false;
        const operationId = secureRandomUuid();
        sessionProjections.applySession(sessionId, (current) => ({
          ...current,
          gitDelivery: {
            ...current.gitDelivery,
            pullRequest: { phase: "previewing", operationId, preview: null, result: null, error: "" },
          },
        }));
        try {
          const preview = await client.previewGitPullRequest({ sessionId, runId });
          sessionProjections.applySession(sessionId, (current) =>
            current.gitDelivery.pullRequest.operationId !== operationId
              ? current
              : {
                  ...current,
                  gitDelivery: {
                    ...current.gitDelivery,
                    pullRequest: {
                      phase: preview.outcome === "READY" ? "ready" : "settled",
                      operationId,
                      preview,
                      result: null,
                      error: "",
                    },
                  },
                });
          return true;
        } catch (cause) {
          sessionProjections.applySession(sessionId, (current) =>
            current.gitDelivery.pullRequest.operationId !== operationId
              ? current
              : {
                  ...current,
                  gitDelivery: {
                    ...current.gitDelivery,
                    pullRequest: { ...current.gitDelivery.pullRequest, phase: "settled",
                      error: cause instanceof Error ? cause.message : "Pull-request preview failed" },
                  },
                });
          return false;
        }
      },
      createPullRequest: async (title: string, body: string, draft: boolean) => {
        const pullRequest = sessionProjections.displayedSnapshot().gitDelivery.pullRequest;
        if (pullRequest.phase !== "ready" || pullRequest.result !== null) return false;
        const preview = pullRequest.preview;
        if (preview === null || preview.outcome !== "READY" || pullRequest.operationId.length === 0) return false;
        const params = {
          operationId: pullRequest.operationId,
          sessionId: preview.sessionId,
          runId: preview.runId,
          host: preview.host,
          repository: preview.repository,
          baseBranch: preview.baseBranch,
          headBranch: preview.headBranch,
          expectedCommitOid: preview.commitOid,
          expectedPreviousRequestNumber: preview.previousRequestNumber,
          title,
          body,
          draft,
          previewDigest: preview.previewDigest,
        } as const;
        sessionProjections.applySession(preview.sessionId, (current) => ({
          ...current,
          gitDelivery: { ...current.gitDelivery,
            pullRequest: { ...current.gitDelivery.pullRequest, phase: "creating", error: "" } },
        }));
        try {
          const result = await client.createGitPullRequest(params);
          sessionProjections.applySession(preview.sessionId, (current) => {
            if (current.gitDelivery.pullRequest.operationId !== params.operationId) return current;
            return {
              ...current,
              gitDelivery: { ...current.gitDelivery,
                pullRequest: { ...current.gitDelivery.pullRequest, phase: "settled", result } },
            };
          });
          return true;
        } catch (cause) {
          sessionProjections.applySession(preview.sessionId, (current) => {
            if (current.gitDelivery.pullRequest.operationId !== params.operationId) return current;
            return {
              ...current,
              gitDelivery: { ...current.gitDelivery,
                pullRequest: { ...current.gitDelivery.pullRequest,
                  phase: cause instanceof AppRequestNotSent ? pullRequest.phase : "unconfirmed",
                  error: cause instanceof Error ? cause.message : "Pull-request creation failed" } },
            };
          });
          return false;
        }
      },
      reconcilePullRequest: async () => {
        const pullRequest = sessionProjections.displayedSnapshot().gitDelivery.pullRequest;
        const preview = pullRequest.preview;
        if (preview === null || preview.outcome !== "READY" || pullRequest.operationId.length === 0) return false;
        const params = {
          operationId: pullRequest.operationId,
          sessionId: preview.sessionId,
          runId: preview.runId,
          host: preview.host,
          repository: preview.repository,
          baseBranch: preview.baseBranch,
          headBranch: preview.headBranch,
          expectedCommitOid: preview.commitOid,
          expectedPreviousRequestNumber: preview.previousRequestNumber,
          title: preview.suggestedTitle,
          body: preview.suggestedBody,
          draft: false,
          previewDigest: preview.previewDigest,
        } as const;
        sessionProjections.applySession(preview.sessionId, (current) => ({
          ...current,
          gitDelivery: { ...current.gitDelivery,
            pullRequest: { ...current.gitDelivery.pullRequest, phase: "reconciling", error: "" } },
        }));
        try {
          const result = await client.reconcileGitPullRequest(params);
          sessionProjections.applySession(preview.sessionId, (current) => {
            if (current.gitDelivery.pullRequest.operationId !== params.operationId) return current;
            return {
              ...current,
              gitDelivery: { ...current.gitDelivery,
                pullRequest: { ...current.gitDelivery.pullRequest, phase: "settled", result } },
            };
          });
          return true;
        } catch (cause) {
          sessionProjections.applySession(preview.sessionId, (current) => {
            if (current.gitDelivery.pullRequest.operationId !== params.operationId) return current;
            return {
              ...current,
              gitDelivery: { ...current.gitDelivery,
                pullRequest: { ...current.gitDelivery.pullRequest, phase: "unconfirmed",
                  error: cause instanceof Error ? cause.message : "Pull-request reconciliation failed" } },
            };
          });
          return false;
        }
      },
      },
      } : {}),
      ...(capabilities.workspaceChangeRevert ? {
      workspaceRevert: {
      preview: (sessionId: string, runId: string) => client.previewWorkspaceRevert({ sessionId, runId }),
      apply: async (params: WorkspaceRevertParams) => {
        const result = await client.applyWorkspaceRevert(params);
        if ((result.outcome === "REVERTED" || result.outcome === "ALREADY_REVERTED")
          && projection.getSnapshot().selectedSessionId === params.sessionId) {
          await hydrateSession(params.sessionId, true);
        }
        return result;
      },
      reconcile: async (params: WorkspaceRevertParams) => {
        const result = await client.reconcileWorkspaceRevert(params);
        if ((result.outcome === "REVERTED" || result.outcome === "ALREADY_REVERTED")
          && projection.getSnapshot().selectedSessionId === params.sessionId) {
          await hydrateSession(params.sessionId, true);
        }
        return result;
      },
      },
      } : {}),
      submitComposerIntent: submit,
      cancelRun: async () => {
        const runId = controller.activeRunId();
        if (runId.length === 0) return false;
        const sessionId = projection.getSnapshot().selectedSessionId;
        const epoch = authorityEpoch();
        try {
          const result = await client.cancelRun({ runId, reason: "Cancelled by local user" });
          return result.accepted;
        } catch (cause) {
          // An old control reply can follow terminal settlement or task navigation.
          if (epoch !== authorityEpoch()
            || projection.getSnapshot().selectedSessionId !== sessionId
            || controller.activeRunId() !== runId) return false;
          controller.diagnosticCopy(
            "notification.operationRejected",
            undefined,
            cause instanceof Error ? cause.message : "Cancellation failed",
          );
          return false;
        }
      },
      refreshSessionInputs: async (sessionId) => {
        try {
          await refreshSessionInputs(sessionId);
          return true;
        } catch {
          // The original observation owner reports the failure; never replay a mutation.
          return false;
        }
      },
      readSessionInputDraft: async (sessionId, inputId) => {
        const result = await client.readSessionInput({ sessionId, inputId });
        return {
          draft: promptDraftFromSubmission(result.prompt),
          structurePreserved: result.structurePreserved,
        };
      },
      replaceSessionInput: async (
        sessionId,
        inputId,
        expectedRevision,
        draft,
      ) => {
        const result = await client.replaceSessionInput({
          sessionId,
          inputId,
          expectedRevision,
          prompt: promptDraftToSubmission(draft),
        });
        await refreshSessionInputsAfterReceipt(sessionId);
        return result;
      },
      discardSessionInput: async (sessionId, inputId, expectedRevision) => {
        const result = await client.discardSessionInput({
          sessionId,
          inputId,
          expectedRevision,
        });
        await refreshSessionInputsAfterReceipt(sessionId);
        return result;
      },
      promoteSessionInput: async (sessionId, inputId, expectedRevision) => {
        const result = await client.promoteSessionInput({
          sessionId,
          inputId,
          expectedRevision,
        });
        await refreshSessionInputsAfterReceipt(sessionId);
        return result;
      },
      approve: (approvalId, scope, reason) => respondApproval(
        approvalId,
        "APPROVED",
        scope,
        reason,
      ),
      deny: (approvalId, reason) => respondApproval(
        approvalId,
        "DENIED",
        "ONCE",
        reason,
      ),
      answerQuestion: async (interactionId, answer) => {
        try {
          const result = await client.answerQuestion({ interactionId, answer });
          return result.accepted;
        } catch (cause) {
          controller.diagnosticCopy(
            "notification.questionRejected",
            "notification.questionRejectedDetail",
            cause instanceof Error ? cause.message : "Question answer failed",
          );
          return false;
        }
      },
      listApprovalGrants: async (sessionId) => {
        if (sessionId.length === 0) return [];
        return (await client.listApprovalGrants({ sessionId })).grants;
      },
      revokeApprovalGrant: async (sessionId, scopeId) => {
        if (sessionId.length === 0) return false;
        return (await client.revokeApprovalGrant({ sessionId, scopeId })).revoked;
      },
      ...(capabilities.providerStatus ? {
        checkProviderStatus: () => client.readProviderStatus({}),
      } : {}),
      reconcile: async (rowId, retention) => {
        if (recoveryInFlight) return { outcome: "not-sent", state: retention.sourceState };
        recoveryInFlight = true;
        try {
          const retained = retainedComposerAdmission(retention.sourceState.draft);
          if (retained !== undefined) return await admitComposer(retention, () => retention.sourceState.draft);
          const row = projection.getSnapshot().committedRows.find((candidate) => candidate.id === rowId);
          if (row === undefined || (row.kind !== "unknown" && row.kind !== "recovery")
            || row.sessionId !== retention.sourceState.sessionId) {
            throw new Error("Recovery request has no matching authoritative session boundary");
          }
          const sourceSessionId = row.sessionId;
          const sourceController = sessionProjections.existingControllerForSession(sourceSessionId);
          if (sourceController === undefined) throw new Error("Recovery source Session is no longer available");
          const settlingRunId = sourceController.activeRunId();
          if (settlingRunId.length > 0) await client.waitForTerminal(settlingRunId);
          if (sourceController.activeRunId().length > 0) throw new Error("The active run did not settle before recovery");
          await refreshSessions();
          const source = await findActiveSession(sourceSessionId);
          const { recoverySessionId } = await import("./recovery-session-identity");
          return await admitComposer(retention, () => bindComposerAdmission(
            recoveryPromptDraft(source?.title ?? "", retention.sourceState.draft),
            `input_${secureRandomUuid()}`, recoverySessionId(sourceSessionId), "",
            { method: "run/start", intent: "RECOVERY", approvalPolicy: "REQUEST_APPROVAL",
              collaborationMode: "DEFAULT", transition: "safe-recovery", recoverySourceSessionId: sourceSessionId },
          ));
        } catch (cause) {
          controller.diagnosticCopy("notification.operationRejected", undefined,
            cause instanceof Error ? cause.message : "Recovery failed");
          return { outcome: "not-sent", state: retention.sourceState };
        } finally { recoveryInFlight = false; }
      },
      searchReferences: async (query, scope = "all", sessionId = "") => {
        const wantsWorkspace = scope !== "skill";
        const wantsSkills = scope !== "workspace";
        const canSearchWorkspace = wantsWorkspace && capabilities.workspaceReferences;
        const canSearchSkills = wantsSkills && capabilities.agentSkills;
        if (!canSearchWorkspace && !canSearchSkills) {
          controller.diagnosticCopy(
            "notification.contextUnavailable",
            "notification.contextUnavailableDetail",
          );
          return emptyReferenceSearch();
        }
        try {
          const workspacePromise = canSearchWorkspace
            ? loadWorkspaceReferenceSearch().then((search) => search.search({
                sessionId,
                query,
                kinds: ["FILE", "DIRECTORY"],
                limit: Math.min(capabilities.maxWorkspaceReferenceResults, 40),
              }))
            : undefined;
          const [workspace, skills] = await Promise.all([
            workspacePromise,
            canSearchSkills
              ? client.searchAgentSkills({
                  query,
                  limit: Math.min(capabilities.maxSkillResults, 20),
                })
              : undefined,
          ]);
          const workspaceReferences = workspace?.candidates.map((candidate) => candidate.kind === "FILE"
            ? {
                id: candidate.id,
                type: "file" as const,
                label: candidate.label,
                path: candidate.path,
              }
            : {
                id: candidate.id,
                type: "directory" as const,
                label: candidate.label,
                path: candidate.path,
              }) ?? [];
          const skillReferences = skills?.candidates.map((candidate) => ({
            id: candidate.id,
            type: "skill" as const,
            label: candidate.label,
            skillId: candidate.skillId,
            description: candidate.description,
            version: candidate.version,
            scope: candidate.scope,
            packageDigest: candidate.packageDigest,
          })) ?? [];
          const reasons = [
            ...(workspace?.truncationReasons ?? []),
            ...(skills?.truncationReasons ?? []).map((reason) => `SKILL_${reason}`),
          ];
          return {
            references: [...skillReferences, ...workspaceReferences],
            coverage: workspace?.coverage === "PARTIAL" || skills?.coverage === "PARTIAL"
              ? "PARTIAL" as const
              : "COMPLETE" as const,
            totalMatches: (workspace?.totalMatches ?? 0) + (skills?.totalMatches ?? 0),
            truncated: workspace?.truncated === true || skills?.truncated === true,
            truncationReasons: reasons,
          };
        } catch (cause) {
          controller.diagnosticCopy(
            "notification.contextSearchFailed",
            undefined,
            cause instanceof Error ? cause.message : "catalog error",
          );
          throw cause instanceof Error ? cause : new Error("Context catalog search failed");
        }
      },
      ...(capabilities.workspaceFilePreview ? {
        openWorkspaceFile: async (target: import("@/foundation/markdown/workspace-file-link").WorkspaceFileLink, sessionId = "") =>
          client.openWorkspaceFile({
            sessionId,
            path: target.path,
            startLine: target.startLine,
            maxLines: Math.min(capabilities.maxWorkspacePreviewLines, 200),
            maxBytes: Math.min(capabilities.maxWorkspacePreviewBytes, 64 * 1_024),
          }),
      } : {}),
      previewReference: async (reference: PromptReference, sessionId = "") => {
        if (!capabilities.workspaceFilePreview || reference.type !== "file") {
          throw new Error("Workspace file preview is unavailable");
        }
        return client.previewWorkspaceFile({
          sessionId,
          referenceId: reference.id,
          path: reference.path,
          startLine: 1,
          maxLines: Math.min(capabilities.maxWorkspacePreviewLines, 200),
          maxBytes: Math.min(capabilities.maxWorkspacePreviewBytes, 64 * 1_024),
        });
      },
      stageLargePaste,
      get maxTextAttachmentBytes() {
        return capabilities.productArtifacts
          ? Math.min(capabilities.maxProductArtifactBytes, capabilities.maxProductArtifactContextBytes) : 0;
      },
      stageTextAttachment,
      deletePromptAttachment: async (attachment) => {
        if (!capabilities.productArtifacts) return;
        try {
          await client.deleteProductArtifact({ uri: attachment.artifactUri });
        } catch (cause) {
          controller.diagnosticCopy(
            "notification.artifactCleanupUnknown",
            undefined,
            cause instanceof Error ? cause.message : "Product Artifact error",
          );
        }
      },
      readArtifactPage,
      readDiffPatch,
      loadProductState,
      saveProductState,
    },
  };
}

// Keep the original observation target until its write has a confirmed outcome.
function hasUnsettledGitWrite(
  delivery: Pick<GitDeliveryView | GitPushView | GitPullRequestView, "phase" | "result">,
): boolean {
  return delivery.phase === "committing" || delivery.phase === "pushing"
    || delivery.phase === "creating" || delivery.phase === "reconciling"
    || delivery.phase === "unconfirmed" || delivery.result?.outcome === "UNKNOWN";
}
