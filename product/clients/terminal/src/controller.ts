import type {
  AppEvent,
  ApprovalOutcome,
  ApprovalScope,
  InitializeResult,
  ProjectTaskSearchResult,
  RunStartParams,
  SessionForkModelProfile,
  SessionForkResult,
  SessionSummary,
  SessionTranscriptResult,
  WorkspaceDiffResult,
} from "@ohyusu/longo-app-client";
import { LongoAppClient } from "@ohyusu/longo-app-client";
import { LongoSessionClient } from "@ohyusu/longo-app-client";
import { secureRandomUuid } from "@ohyusu/longo-app-client";
import {
  AppProtocolViolation, AppRemoteError, AppTransportClosed, WINDOWS_LOCAL_SANDBOX_UNAVAILABLE_RPC_CODE,
} from "@ohyusu/longo-app-client";
import {
  INTERRUPTED_RECOVERY_PROMPT,
  plainPromptSubmission,
} from "@ohyusu/longo-app-client/prompt";
import {
  TerminalViewProjection,
  type TerminalSnapshot,
} from "./projection.js";
import { resolveTerminalSessionId } from "./args.js";
import { unconfirmedStart } from "./diagnostics.js";
import { normalizeComposerSubmission } from "./composer.js";
import {
  attachWorkspaceDiff,
  parseTerminalDeliveryEvidence,
  type TerminalDeliveryEvidence,
  unavailableWorkspaceDiff,
} from "@ohyusu/longo-app-client/delivery-evidence";
import {
  INITIAL_ARTIFACT_DECODE_STATE,
  projectArtifactPage,
  type ArtifactDecodeState,
  type TerminalArtifactViewer,
} from "./artifact-viewer.js";

export interface TerminalControllerOptions {
  readonly actor: string;
  readonly sessionId: string;
  readonly shutdownTimeoutMilliseconds?: number;
}

function lostStartReceipt(cause: unknown): cause is AppTransportClosed | AppProtocolViolation {
  // A broken response can follow a successful write. Local request validation
  // failures and explicit runtime rejections have separate, known outcomes.
  return cause instanceof AppTransportClosed || (cause instanceof AppProtocolViolation
    && (cause.reasonCode.startsWith("client.frame-") || cause.reasonCode.startsWith("client.response-")
      || cause.reasonCode === "client.envelope-invalid" || cause.reasonCode === "client.result-invalid"));
}

const DELIVERY_RECOVERY_DRAFT = `Finish the exact partial delivery already present in this workspace.

Inspect the outstanding changes and the original request before acting. Repair only what is necessary, then run the strongest relevant verification that covers every outstanding changed path. Do not make an unrelated edit merely to create a new task-local change; this recovery carries the prior change evidence explicitly.`;

export class TerminalController {
  private readonly client: LongoAppClient;
  private readonly options: TerminalControllerOptions;
  private readonly projection = new TerminalViewProjection();
  private readonly listeners = new Set<() => void>();
  private runId = "";
  private initializedResult: InitializeResult | undefined;
  private startInFlight = false;
  private closePromise: Promise<void> | undefined;
  private stopping = false;
  private readonly pendingApprovals = new Set<string>();
  private cancellingRun = "";

  stopAcceptingInput(): void {
    this.stopping = true;
    this.sessionPickerRequest++;
    this.transcriptRequest++;
  }
  private terminalObservation: Promise<void> | undefined;
  private sessionId: string;
  private sessionPickerRequest = 0;
  private transcriptRequest = 0;
  private supportsWorkspaceSearch = true;
  private artifactDecodeState: ArtifactDecodeState = INITIAL_ARTIFACT_DECODE_STATE;
  private artifactFrontierOffset = 0;
  private artifactReadInFlight = false;
  private artifactRequestIdentity = 0;
  private pendingControlInput: {
    readonly kind: "steer" | "followUp";
    readonly runId: string;
    readonly text: string;
    readonly inputId: string;
  } | undefined;
  private pendingStartInput: {
    readonly delivery: "workspace-change" | undefined;
    readonly sessionId: string;
    readonly text: string;
    readonly inputId: string;
  } | undefined;

  constructor(client: LongoAppClient, options: TerminalControllerOptions) {
    this.client = client;
    this.options = options;
    this.sessionId = options.sessionId;
    this.client.onEvent((event) => this.event(event));
  }

  getSnapshot = (): TerminalSnapshot => this.projection.snapshot();

  subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  };

  async initialize(): Promise<boolean> {
    try {
      const initialized = await this.client.initialize();
      if (this.stopping) return false;
      const authority = await new LongoSessionClient(this.client).authority();
      if (this.stopping) return false;
      if (authority.available) {
        throw new Error("This runtime requires the Session Web interface; use longo --web with the same configuration.");
      }
      this.initializedResult = initialized.result;
      // The initialized event is delivered to event() first. Only the Runtime
      // version needs attaching after the causal response+event pair completes.
      this.projection.initialized(
        initialized.result.runtimeVersion,
        initialized.event,
        {
          steer: initialized.result.capabilities.steer,
          followUp: initialized.result.capabilities.followUp,
        },
      );
      this.projection.selectedSession(this.sessionId);
      const loaded = await this.hydrateSelectedSession(this.sessionId);
      this.notify();
      return loaded !== undefined && !this.stopping;
    } catch (cause) {
      this.fail(cause);
      throw cause;
    }
  }

  async start(prompt: string, delivery?: "workspace-change"): Promise<boolean> {
    const value = normalizeComposerSubmission(prompt);
    const snapshot = this.projection.snapshot();
    if (this.stopping || value === undefined || this.startInFlight || snapshot.phase !== "ready") return false;
    if (snapshot.sessionPicker !== undefined || snapshot.artifactViewer !== undefined
      || snapshot.approvalGrants !== undefined) {
      this.projection.diagnostic("Close the active evidence or permission panel before starting another task");
      this.notify();
      return false;
    }
    if (snapshot.sessionCompletion === "INCOMPLETE"
      && !snapshot.recoveryPrepared) {
      this.projection.diagnostic(
        "This Session has an incomplete committed tail; use /recover to preserve it and prepare an explicit recovery branch",
      );
      this.notify();
      return false;
    }
    const admittedSessionId = this.sessionId;
    this.startInFlight = true;
    this.projection.phase("starting");
    this.notify();
    try {
      const pending = this.pendingStartInput;
      const inputId = pending?.sessionId === admittedSessionId
        && pending.text === value && pending.delivery === delivery
        ? pending.inputId
        : `msg_${secureRandomUuid()}`;
      this.pendingStartInput = {
        delivery,
        sessionId: admittedSessionId,
        text: value,
        inputId,
      };
      const params: RunStartParams = {
        prompt: plainPromptSubmission(value),
        inputId,
        sessionId: admittedSessionId,
        intent: snapshot.recoveryPrepared
          ? "RECOVERY"
          : snapshot.deliveryRecoveryPrepared
          ? "DELIVERY_RECOVERY"
          : "NORMAL",
        approvalPolicy: "REQUEST_APPROVAL",
        collaborationMode: "DEFAULT",
        modelProfileId: "",
        metadata: { client: "longo-terminal", ...(delivery ? { "code.delivery": delivery } : {}) },
      };
      if (this.stopping) return false;
      const started = await this.client.startRun(params);
      if (this.stopping) return false;
      this.pendingStartInput = undefined;
      if (started.outcome === "ALREADY_COMMITTED") {
        this.projection.inputAlreadyCommitted();
        try {
          await this.hydrateSelectedSession(admittedSessionId);
        } catch (cause) {
          const message = `Input was already committed; history refresh failed: ${cause instanceof Error ? cause.message : String(cause)}`;
          if (cause instanceof AppProtocolViolation || cause instanceof AppTransportClosed) {
            this.fail(new Error(message));
          } else {
            this.projection.diagnostic(message);
          }
        }
        this.notify();
        return true;
      }
      this.runId = started.runId;
      this.projection.running(started.runId, value);
      this.notify();
      this.terminalObservation = this.observeTerminal(started.runId);
      return true;
    } catch (cause) {
      if (cause instanceof AppRemoteError
        && cause.reasonCode === "protocol.invalid-state") {
        this.projection.diagnostic(cause.rpcCode === WINDOWS_LOCAL_SANDBOX_UNAVAILABLE_RPC_CODE
          ? "Task not started. Native Windows has no command sandbox. Use Plan mode to read the project, or run coding tasks on macOS or Linux with a supported sandbox."
          : `Task was not started: ${cause.message}`);
        this.notify();
        return false;
      }
      if (this.pendingStartInput !== undefined && lostStartReceipt(cause)) {
        const message = cause.message + "\n" + unconfirmedStart(this.pendingStartInput);
        const failure = cause instanceof AppProtocolViolation
          ? new AppProtocolViolation(cause.reasonCode, message, { cause })
          : new AppTransportClosed(message, { cause });
        this.fail(failure);
        throw failure;
      }
      this.fail(cause);
      throw cause;
    } finally {
      this.startInFlight = false;
      if (this.projection.snapshot().phase === "starting") this.projection.phase("ready");
      this.notify();
    }
  }

  async continueMostRecent(allowEmpty = false): Promise<boolean> {
    if (!this.canListSessions()) return false;
    const snapshot = this.projection.snapshot();
    const request = ++this.sessionPickerRequest;
    try {
      let result;
      try {
        result = await this.client.listSessions({ limit: 1, archived: false, cursor: "" });
      } catch (cause) {
        if (!this.currentPickerRequest(request, snapshot)) return false;
        throw cause;
      }
      if (!this.currentPickerRequest(request, snapshot)) return false;
      const recent = result.sessions[0];
      if (recent === undefined) {
        this.projection.diagnostic(
          "No previous session exists in this project; starting a new session",
        );
        this.notify();
        return allowEmpty;
      }
      return await this.selectSession(recent) && request === this.sessionPickerRequest && !this.stopping;
    } catch (cause) {
      this.fail(cause);
      throw cause;
    }
  }

  async openSessionPicker(query = ""): Promise<void> {
    if (!this.canListSessions()) return;
    const snapshot = this.projection.snapshot();
    const request = ++this.sessionPickerRequest;
    try {
      const limit = this.initializedResult?.capabilities.maxSessionListEntries ?? 1;
      const result = await this.client.listSessions({ limit, archived: false, cursor: "" });
      if (!this.currentPickerRequest(request, snapshot)) return;
      const host = this.initializedResult;
      const searchable = result.nextCursor && host?.capabilities.projectCatalog && host.productHost.available;
      this.projection.openSessionPicker(result, [""], query.slice(0, 160), searchable ? { state: "available" } : undefined);
      this.notify();
      if (query.trim() && searchable) await this.searchSessionCatalog();
    } catch (cause) {
      if (!this.currentPickerRequest(request, snapshot)) return;
      if (cause instanceof AppRemoteError) {
        this.projection.diagnostic(`Session directory read failed: ${cause.message}`);
        this.notify();
        return;
      }
      this.fail(cause);
      throw cause;
    }
  }

  async searchSessionCatalog(): Promise<void> {
    const snapshot = this.projection.snapshot();
    const picker = snapshot.sessionPicker;
    const host = this.initializedResult;
    const status = picker?.catalogSearch?.state;
    const query = picker?.query.trim().replace(/\s+/gu, " ");
    if (snapshot.phase !== "ready" || !query || !host?.productHost.available
      || (status !== "available" && status !== "failed")) return;
    const request = { state: "loading" } as const;
    this.projection.sessionCatalogSearch(request);
    this.notify();
    const current = () => this.projection.snapshot().sessionPicker?.catalogSearch === request && this.sameView(snapshot);
    const params = { query, limit: host.capabilities.maxSessionListEntries, archived: false };
    let scope: "workspace" | "catalog" = this.supportsWorkspaceSearch ? "workspace" : "catalog";
    try {
      let result: ProjectTaskSearchResult;
      try {
        result = await this.client.searchProjectTasks(scope === "workspace"
          ? { ...params, workspacePath: host.productHost.workspacePath } : params);
      } catch (cause) {
        if (scope !== "workspace" || !workspaceSearchUnsupported(cause)) throw cause;
        this.supportsWorkspaceSearch = false;
        if (!current()) return;
        scope = "catalog";
        result = await this.client.searchProjectTasks(params);
      }
      if (!current()) return;
      const sessions = result.matches.filter(match => match.workspacePath === host.productHost.workspacePath)
        .map(match => Object.freeze({ ...match.session }));
      this.projection.sessionCatalogSearch({ state: "complete", scope, sessions: Object.freeze(sessions),
        returned: result.matches.length, total: result.totalMatches, truncated: result.truncated });
    } catch (cause) {
      if (!current()) return;
      if ((cause instanceof AppProtocolViolation && cause.reasonCode !== "client.capability-unavailable")
        || cause instanceof AppTransportClosed) {
        this.projection.closeSessionPicker();
        this.fail(cause);
        return;
      }
      this.projection.sessionCatalogSearch({ state: "failed", message: cause instanceof Error ? cause.message : String(cause) });
    }
    this.notify();
  }

  async moveSessionPage(direction: -1 | 1): Promise<void> {
    const snapshot = this.projection.snapshot();
    const picker = snapshot.sessionPicker;
    const page = picker?.page;
    const limit = this.initializedResult?.capabilities.maxSessionListEntries;
    if (snapshot.phase !== "ready" || !picker || !page || page.loading || limit === undefined) return;
    if (direction === 1 ? !page.nextCursor : page.cursors.length <= 1) return;
    const cursors = direction === 1
      ? [...page.cursors, page.nextCursor]
      : page.cursors.slice(0, -1);
    const cursor = cursors[cursors.length - 1]!;
    this.projection.sessionPageLoading(true);
    this.notify();
    try {
      const result = await this.client.listSessions({ limit, archived: false, cursor });
      const current = this.projection.snapshot().sessionPicker;
      if (current?.sessions !== picker.sessions || !this.sameView(snapshot)) return;
      if (result.nextCursor && cursors.includes(result.nextCursor)) {
        throw new Error("The Runtime repeated a session-list cursor");
      }
      this.projection.openSessionPicker(result, cursors, current.query, current.catalogSearch);
    } catch (cause) {
      if (this.projection.snapshot().sessionPicker?.sessions !== picker.sessions || !this.sameView(snapshot)) return;
      if (cause instanceof AppProtocolViolation || cause instanceof AppTransportClosed) {
        this.projection.closeSessionPicker();
        this.fail(cause);
        return;
      }
      this.projection.sessionPageLoading(false,
        `Session page failed: ${cause instanceof Error ? cause.message : String(cause)}; reopen /resume to refresh`);
    }
    this.notify();
  }

  async openSessionLineage(query = ""): Promise<void> {
    const snapshot = this.projection.snapshot();
    const capabilities = this.initializedResult?.capabilities;
    if (snapshot.phase !== "ready" || snapshot.artifactViewer !== undefined
      || snapshot.approvalGrants !== undefined) {
      this.projection.diagnostic(
        "Session branches can only be viewed while ready and outside the artifact viewer",
      );
      this.notify();
      return;
    }
    if (capabilities?.sessionLineage !== true) {
      this.projection.diagnostic(
        "Runtime does not advertise session-lineage capability",
      );
      this.notify();
      return;
    }
    const request = ++this.sessionPickerRequest;
    try {
      const result = await this.client.sessionLineage({
        sessionId: this.sessionId,
        limit: capabilities.maxSessionLineageEntries,
      });
      if (!this.currentPickerRequest(request, snapshot)) return;
      if (!result.found) {
        this.projection.diagnostic(
          "This new session has no committed branch family yet",
        );
        this.notify();
        return;
      }
      this.projection.openSessionLineage(result);
      if (query.length > 0) this.projection.searchSessions(query.slice(0, 160));
      this.notify();
    } catch (cause) {
      if (!this.currentPickerRequest(request, snapshot)) return;
      if (cause instanceof AppRemoteError) {
        this.projection.diagnostic(`Session lineage read failed: ${cause.message}`);
        this.notify();
        return;
      }
      this.fail(cause);
      throw cause;
    }
  }

  searchSessions(query: string): void {
    this.projection.searchSessions(query.slice(0, 160));
    this.notify();
  }

  moveSessionSelection(delta: number): void {
    this.projection.moveSessionSelection(delta);
    this.notify();
  }

  async chooseSession(): Promise<boolean> {
    const snapshot = this.projection.snapshot();
    const picker = snapshot.sessionPicker;
    const selected = picker?.filtered[picker.selectedIndex];
    if (snapshot.phase !== "ready" || selected === undefined || this.startInFlight) return false;
    try {
      await this.selectSession(selected);
      return true;
    } catch (cause) {
      this.fail(cause);
      return false;
    }
  }

  closeSessionPicker(): void {
    this.sessionPickerRequest++;
    this.projection.closeSessionPicker();
    this.notify();
  }

  newSession(): boolean {
    const snapshot = this.projection.snapshot();
    if (snapshot.phase !== "ready" || snapshot.sessionPicker !== undefined
      || snapshot.artifactViewer !== undefined
      || snapshot.approvalGrants !== undefined) {
      this.projection.diagnostic("A new session can only be selected while ready");
      this.notify();
      return false;
    }
    this.sessionId = resolveTerminalSessionId("");
    this.projection.selectedSession(this.sessionId);
    this.notify();
    return true;
  }

  async recoverSession(
    profile: SessionForkModelProfile = "INHERIT",
  ): Promise<string | undefined> {
    const snapshot = this.projection.snapshot();
    if (snapshot.phase !== "ready" || snapshot.sessionPicker !== undefined
      || snapshot.artifactViewer !== undefined
      || snapshot.approvalGrants !== undefined) {
      this.projection.diagnostic(
        "Recovery can only be prepared while ready",
      );
      this.notify();
      return undefined;
    }
    if (snapshot.sessionCompletion !== "INCOMPLETE") {
      this.projection.diagnostic(
        "The selected Session has no incomplete committed tail to recover",
      );
      this.notify();
      return undefined;
    }
    if (snapshot.recoveryPrepared && profile === "INHERIT") return INTERRUPTED_RECOVERY_PROMPT;
    const sourceSessionId = this.sessionId;
    if (this.initializedResult?.capabilities.sessionRecovery !== true) {
      this.projection.diagnostic(
        "Runtime does not advertise session-recovery capability",
      );
      this.notify();
      return undefined;
    }
    if (profile === "CURRENT"
      && this.initializedResult.capabilities.sessionModelProfileFork !== true) {
      this.projection.diagnostic(
        "Runtime does not advertise current-model-profile session-fork capability",
      );
      this.notify();
      return undefined;
    }
    const targetSessionId = resolveTerminalSessionId("");
    try {
      const result = await this.client.recoverSession({
        sourceSessionId,
        targetSessionId,
        modelProfile: profile,
      });
      if (!this.sameView(snapshot) || this.sessionId !== sourceSessionId) return undefined;
      this.sessionId = result.targetSessionId;
      this.projection.recoveryPrepared(sourceSessionId, result.targetSessionId, result.sourceVersion);
      await this.hydrateSelectedSession(result.targetSessionId);
      if (this.sessionId !== result.targetSessionId || !this.projection.snapshot().recoveryPrepared) return undefined;
      this.notify();
      return INTERRUPTED_RECOVERY_PROMPT;
    } catch (cause) {
      this.projection.diagnostic(
        `Session recovery failed: ${cause instanceof Error ? cause.message : String(cause)}`,
      );
      this.notify();
      return undefined;
    }
  }

  prepareDeliveryRecovery(): string | undefined {
    const snapshot = this.projection.snapshot();
    if (snapshot.phase !== "ready" || snapshot.sessionPicker !== undefined
      || snapshot.artifactViewer !== undefined
      || snapshot.approvalGrants !== undefined) {
      this.projection.diagnostic(
        "Partial-delivery recovery can only be prepared while ready",
      );
      this.notify();
      return undefined;
    }
    if (snapshot.sessionCompletion !== "COMPLETED") {
      this.projection.diagnostic(
        "Partial-delivery recovery requires a completed Session boundary; use /recover for an interrupted Session",
      );
      this.notify();
      return undefined;
    }
    if (this.initializedResult?.capabilities.deliveryRecovery !== true) {
      this.projection.diagnostic(
        "Runtime does not advertise partial-delivery recovery capability",
      );
      this.notify();
      return undefined;
    }
    this.projection.deliveryRecoveryPrepared();
    this.notify();
    return DELIVERY_RECOVERY_DRAFT;
  }

  async forkSession(
    profile: SessionForkModelProfile = "INHERIT",
    sourceVersion = -1,
  ): Promise<boolean> {
    const snapshot = this.projection.snapshot();
    if (snapshot.phase !== "ready" || snapshot.sessionPicker !== undefined
      || snapshot.artifactViewer !== undefined
      || snapshot.approvalGrants !== undefined) {
      this.projection.diagnostic("A session can only be forked while ready");
      this.notify();
      return false;
    }
    if (sourceVersion !== -1
      && (!Number.isSafeInteger(sourceVersion) || sourceVersion < 1)) {
      this.projection.diagnostic(
        "Use /fork [--at <committed-assistant-version>] [--current-model-profile]",
      );
      this.notify();
      return false;
    }
    if (sourceVersion === -1
      && snapshot.sessionCompletion === "INCOMPLETE") {
      this.projection.diagnostic(
        "An incomplete latest tip cannot be branched normally; use /recover, or /fork --at a completed assistant version",
      );
      this.notify();
      return false;
    }
    if (this.initializedResult?.capabilities.sessionFork !== true) {
      this.projection.diagnostic("Runtime does not advertise session-fork capability");
      this.notify();
      return false;
    }
    if (sourceVersion !== -1
      && this.initializedResult.capabilities.sessionHistoricalFork !== true) {
      this.projection.diagnostic(
        "Runtime does not advertise historical session-fork capability",
      );
      this.notify();
      return false;
    }
    if (profile === "CURRENT"
      && this.initializedResult.capabilities.sessionModelProfileFork !== true) {
      this.projection.diagnostic(
        "Runtime does not advertise current-model-profile session-fork capability",
      );
      this.notify();
      return false;
    }
    const sourceSessionId = this.sessionId;
    const targetSessionId = resolveTerminalSessionId("");
    let result: SessionForkResult;
    try {
      result = await this.client.forkSession({ sourceSessionId, targetSessionId, sourceVersion, modelProfile: profile });
    } catch (cause) {
      if (!this.sameView(snapshot)) return false;
      this.projection.diagnostic(
        `Session fork failed: ${cause instanceof Error ? cause.message : String(cause)}`,
      );
      this.notify();
      return false;
    }

    if (!this.sameView(snapshot)) return false;
    // Never carry a completed Run's delivery card, artifacts or final marker into a branch.
    const reuseHistory = sourceVersion === -1 && !snapshot.runId
      && this.projection.committedSessionVersion === result.sourceVersion;
    this.sessionId = result.targetSessionId;
    if (!reuseHistory) this.projection.selectedSession(this.sessionId);
    const branch = this.projection.branchedSession(result, sourceVersion, profile);
    if (!reuseHistory) {
      try {
        if (await this.hydrateSelectedSession(this.sessionId) === undefined) return false;
        this.projection.diagnostic(branch.diagnostic);
      } catch (cause) {
        if (cause instanceof AppProtocolViolation || cause instanceof AppTransportClosed) {
          this.fail(cause);
        } else {
          const reason = cause instanceof Error ? cause.message : String(cause);
          this.projection.diagnostic(`Branch ${result.targetSessionId} created; history refresh failed: ${reason}. Retry /history`);
          this.notify();
        }
        return true;
      }
    }
    this.notify();
    return true;
  }

  async refreshSessionTranscript(): Promise<boolean> {
    const snapshot = this.projection.snapshot();
    if (snapshot.phase !== "ready" || snapshot.sessionPicker !== undefined
      || snapshot.artifactViewer !== undefined
      || snapshot.approvalGrants !== undefined) {
      this.projection.diagnostic("History can only be refreshed while ready");
      this.notify();
      return false;
    }
    if (this.initializedResult?.capabilities.sessionTranscript !== true) {
      this.projection.diagnostic("Runtime does not advertise session-transcript capability");
      this.notify();
      return false;
    }
    try {
      const restored = await this.hydrateSelectedSession(this.sessionId);
      if (restored === undefined) return false;
      if (!restored) {
        this.projection.diagnostic("This session has no committed visible history yet");
        this.notify();
        return false;
      }
      this.notify();
      return true;
    } catch (cause) {
      this.projection.diagnostic(
        `History refresh failed: ${cause instanceof Error ? cause.message : String(cause)}`,
      );
      this.notify();
      return false;
    }
  }

  steer(text: string): Promise<boolean> {
    return this.submitTextControl("steer", text);
  }

  followUp(text: string): Promise<boolean> {
    return this.submitTextControl("followUp", text);
  }

  async openArtifact(artifactIndex: number): Promise<boolean> {
    const snapshot = this.projection.snapshot();
    if (snapshot.phase !== "ready" || snapshot.sessionPicker !== undefined
      || snapshot.artifactViewer !== undefined
      || snapshot.approvalGrants !== undefined) {
      this.projection.diagnostic(
        "Artifacts can only be opened from a completed task while ready",
      );
      this.notify();
      return false;
    }
    if (!Number.isSafeInteger(artifactIndex) || artifactIndex < 1) {
      this.projection.diagnostic("Use /artifact <positive artifact number>");
      this.notify();
      return false;
    }
    const artifact = snapshot.deliveryEvidence?.artifacts[artifactIndex - 1];
    if (artifact === undefined) {
      this.projection.diagnostic(`Artifact ${artifactIndex} was not advertised by this task`);
      this.notify();
      return false;
    }
    if (this.initializedResult?.capabilities.artifactRanges !== true
      || this.initializedResult.negotiated.artifactRanges !== true) {
      this.projection.diagnostic("Runtime did not negotiate artifact range reads");
      this.notify();
      return false;
    }
    this.artifactDecodeState = INITIAL_ARTIFACT_DECODE_STATE;
    this.artifactFrontierOffset = 0;
    return this.readArtifactFrontier(artifactIndex, artifact, true);
  }

  async nextArtifactPage(): Promise<boolean> {
    const viewer = this.projection.snapshot().artifactViewer;
    if (viewer === undefined || this.artifactReadInFlight) return false;
    if (viewer.selectedPage < viewer.pages.length - 1) {
      this.projection.moveArtifactPage(1);
      this.notify();
      return true;
    }
    if (viewer.pages.at(-1)?.endOfArtifact === true) {
      this.projection.diagnostic("The artifact is already at its final byte");
      this.notify();
      return false;
    }
    return this.readArtifactFrontier(
      viewer.artifactIndex,
      viewer.artifact,
      false,
    );
  }

  previousArtifactPage(): boolean {
    const viewer = this.projection.snapshot().artifactViewer;
    if (viewer === undefined || viewer.selectedPage === 0) return false;
    this.projection.moveArtifactPage(-1);
    this.notify();
    return true;
  }

  closeArtifact(): void {
    this.artifactRequestIdentity++;
    this.artifactDecodeState = INITIAL_ARTIFACT_DECODE_STATE;
    this.artifactFrontierOffset = 0;
    this.projection.closeArtifactViewer();
    this.notify();
  }

  async openApprovalGrants(): Promise<void> {
    const snapshot = this.projection.snapshot();
    if (snapshot.phase !== "ready" || snapshot.sessionPicker !== undefined
      || snapshot.artifactViewer !== undefined
      || snapshot.approvalGrants !== undefined) {
      this.projection.diagnostic(
        "Workspace permissions can only be viewed while ready and outside another panel",
      );
      this.notify();
      return;
    }
    if (this.sessionId.length === 0) {
      this.projection.diagnostic("Select a Runtime Session before viewing permissions");
      this.notify();
      return;
    }
    try {
      const result = await this.client.listApprovalGrants({ sessionId: this.sessionId });
      if (!this.sameView(snapshot)) return;
      this.projection.openApprovalGrants(result);
      this.notify();
    } catch (cause) {
      this.projection.diagnostic(
        `Workspace permission query failed: ${cause instanceof Error ? cause.message : String(cause)}`,
      );
      this.notify();
    }
  }

  moveApprovalGrantSelection(delta: number): void {
    this.projection.moveApprovalGrantSelection(delta);
    this.notify();
  }

  async revokeSelectedApprovalGrant(): Promise<boolean> {
    const panel = this.projection.snapshot().approvalGrants;
    const selected = panel?.grants[panel.selectedIndex];
    if (panel === undefined || selected === undefined) return false;
    try {
      const result = await this.client.revokeApprovalGrant({
        sessionId: panel.sessionId,
        scopeId: selected.scopeId,
      });
      if (result.revoked) {
        this.projection.approvalGrantRevoked(result.scopeId);
        this.projection.diagnostic(`Revoked workspace permission ${result.scopeId}`);
      } else {
        const refreshed = await this.client.listApprovalGrants({
          sessionId: panel.sessionId,
        });
        this.projection.openApprovalGrants(refreshed);
        this.projection.diagnostic(
          `Workspace permission ${result.scopeId} was already absent; refreshed Runtime state`,
        );
      }
      this.notify();
      return result.revoked;
    } catch (cause) {
      this.projection.diagnostic(
        `Workspace permission revocation failed: ${cause instanceof Error ? cause.message : String(cause)}`,
      );
      this.notify();
      return false;
    }
  }

  closeApprovalGrants(): void {
    this.projection.closeApprovalGrants();
    this.notify();
  }

  async waitForTerminal(): Promise<TerminalSnapshot> {
    await this.terminalObservation;
    return this.projection.snapshot();
  }

  async respondApproval(
    outcome: ApprovalOutcome,
    scope: ApprovalScope = "ONCE",
    displayedApprovalId?: string,
  ): Promise<void> {
    const pending = this.projection.snapshot().approval;
    if (this.stopping || pending === undefined || pending.submittedOutcome !== undefined
      || (displayedApprovalId !== undefined && displayedApprovalId !== pending.approvalId)
      || this.pendingApprovals.has(pending.approvalId)) return;
    if (scope === "SESSION"
      && (outcome !== "APPROVED" || pending.sessionGrant === undefined)) {
      this.projection.diagnostic(
        "Runtime did not offer a Session scope for this exact approval",
      );
      this.notify();
      return;
    }
    if (scope === "PROJECT"
      && (outcome !== "APPROVED" || pending.projectGrant === undefined)) {
      this.projection.diagnostic(
        "Runtime did not offer a canonical-workspace project scope for this exact approval",
      );
      this.notify();
      return;
    }
    this.pendingApprovals.add(pending.approvalId);
    try {
      const acknowledgement = await this.client.respondApproval({
        approvalId: pending.approvalId,
        outcome,
        scope,
        actor: this.options.actor,
        reason: outcome === "APPROVED" && scope === "SESSION"
          ? `Approved in Longo first-party terminal with Runtime Session scope ${pending.sessionGrant?.scopeId}`
          : outcome === "APPROVED" && scope === "PROJECT"
          ? `Approved in Longo first-party terminal with canonical-workspace project scope ${pending.projectGrant?.scopeId}`
          : outcome === "APPROVED"
          ? "Approved once in Longo first-party terminal"
          : "Denied in Longo first-party terminal",
      });
      if (!acknowledgement.accepted) {
        if (this.projection.snapshot().approval?.approvalId === pending.approvalId) {
          this.projection.diagnostic("Approval was not accepted: " + acknowledgement.reason);
          this.notify();
        }
        return;
      }
      if (this.projection.snapshot().approval?.approvalId === pending.approvalId) {
        this.projection.approvalSubmitted(outcome);
      }
      this.notify();
    } catch (cause) {
      if (cause instanceof AppRemoteError) {
        if (this.projection.snapshot().approval?.approvalId === pending.approvalId) {
          this.projection.diagnostic("Approval response rejected: " + cause.message);
          this.notify();
        }
        return;
      }
      this.fail(cause);
      throw cause;
    } finally {
      this.pendingApprovals.delete(pending.approvalId);
    }
  }

  async cancel(): Promise<void> {
    const runId = this.runId;
    if (this.stopping || runId.length === 0 || runId === this.cancellingRun || this.projection.snapshot().phase !== "running") return;
    this.cancellingRun = runId;
    const isCurrent = () => this.runId === runId && this.projection.snapshot().phase === "running";
    try {
      const result = await this.client.cancelRun({
        runId,
        reason: "Cancelled from Longo terminal",
      });
      // Runtime termination can arrive before its cancellation acknowledgement.
      if (!isCurrent()) return;
      if (!result.accepted) this.cancellingRun = "";
      this.projection.diagnostic(result.reason);
      this.notify();
    } catch (cause) {
      if (!isCurrent()) return;
      this.fail(cause);
    }
  }

  close(): Promise<void> {
    return this.closePromise ??= this.closeOnce();
  }

  private async closeOnce(): Promise<void> {
    this.stopAcceptingInput();
    const uncertain = this.startInFlight ? this.pendingStartInput : undefined;
    const canShutdown = this.initializedResult !== undefined && !this.startInFlight
      && this.projection.snapshot().phase !== "failed";
    this.projection.phase("closing");
    this.notify();
    try {
      const exit = canShutdown ? await this.shutdownRuntime() : await this.client.close();
      if (uncertain !== undefined) {
        throw new Error(unconfirmedStart(uncertain));
      }
      if (exit.code !== 0 || exit.signal !== null) {
        throw new Error("Runtime shutdown failed (exit " + exit.code + ", signal " + exit.signal + ")");
      }
      this.projection.phase("closed");
    } catch (cause) {
      await this.client.close().catch(() => undefined);
      this.fail(cause);
      throw cause;
    }
    this.notify();
  }

  private async shutdownRuntime() {
    // The transport's exit timer starts only once close() is reached. Bound
    // the handshake too, so an unanswered shutdown reaches the close fallback.
    let timer: ReturnType<typeof setTimeout> | undefined;
    try {
      const shutdown = await Promise.race([
        this.client.shutdown(),
        new Promise<never>((_, reject) => {
          timer = setTimeout(() => reject(new Error("Runtime shutdown timed out")),
            this.options.shutdownTimeoutMilliseconds ?? 5_000);
        }),
      ]);
      return shutdown.exit;
    } finally {
      clearTimeout(timer);
    }
  }

  private event(event: AppEvent): void {
    // initialize() attaches the initialized event together with runtimeVersion
    // after the client has verified causal ordering.
    if (event.type === "initialized") return;
    try {
      this.projection.accept(event);
      this.notify();
    } catch (cause) {
      this.fail(cause);
    }
  }

  private async observeTerminal(runId: string): Promise<void> {
    try {
      const terminal = await this.client.waitForTerminal(runId);
      const seed = parseTerminalDeliveryEvidence(terminal.event);
      let deliveryEvidence: TerminalDeliveryEvidence | undefined;
      if (seed !== undefined) {
        const capabilities = this.initializedResult?.capabilities;
        if (capabilities?.workspaceDiffPages !== true
          || this.initializedResult?.negotiated.workspaceDiffPages !== true) {
          deliveryEvidence = unavailableWorkspaceDiff(
            seed,
            "Runtime did not negotiate changed-path pages",
          );
        } else {
          let page: WorkspaceDiffResult | undefined;
          try {
            page = await this.client.readWorkspaceDiff({
              runId,
              cursor: 0,
              maxEntries: capabilities.maxDiffEntries,
            });
          } catch (cause) {
            deliveryEvidence = unavailableWorkspaceDiff(
              seed,
              `Changed-path query failed: ${cause instanceof Error ? cause.message : String(cause)}`,
            );
          }
          if (page !== undefined) {
            deliveryEvidence = attachWorkspaceDiff(seed, page);
          }
        }
      }
      let transcript: SessionTranscriptResult;
      let summary: SessionSummary | undefined;
      try {
        ({ transcript, summary } = await this.readSessionHistory(terminal.event.sessionId, 1));
      } catch (cause) {
        this.projection.admitAuthoritativeTerminal(terminal, deliveryEvidence);
        throw cause;
      }
      this.projection.admitAuthoritativeTerminal(terminal, deliveryEvidence, transcript, summary);
      this.runId = "";
      this.pendingControlInput = undefined;
      this.notify();
    } catch (cause) {
      this.fail(cause);
    }
  }

  private async submitTextControl(
    kind: "steer" | "followUp",
    text: string,
  ): Promise<boolean> {
    const value = normalizeComposerSubmission(text);
    const snapshot = this.projection.snapshot();
    if (value === undefined || this.runId.length === 0 || snapshot.phase !== "running") {
      return false;
    }
    const supported = kind === "steer" ? snapshot.steerAvailable : snapshot.followUpAvailable;
    if (!supported) {
      this.projection.diagnostic(`Runtime does not advertise ${kind} capability`);
      this.notify();
      return false;
    }
    try {
      const prior = this.pendingControlInput;
      const submission = prior !== undefined
        && prior.kind === kind
        && prior.runId === this.runId
        && prior.text === value
        ? prior
        : {
            kind,
            runId: this.runId,
            text: value,
            inputId: `msg_${secureRandomUuid()}`,
          };
      this.pendingControlInput = submission;
      const acknowledgement = kind === "steer"
        ? await this.client.steer({
            runId: this.runId,
            inputId: submission.inputId,
            prompt: plainPromptSubmission(value),
          })
        : await this.client.followUp({
            runId: this.runId,
            inputId: submission.inputId,
            prompt: plainPromptSubmission(value),
          });
      if (!acknowledgement.accepted) {
        this.pendingControlInput = undefined;
        this.projection.diagnostic(`${kind} rejected: ${acknowledgement.reason}`);
        this.notify();
        return false;
      }
      this.pendingControlInput = undefined;
      this.projection.controlSubmitted(acknowledgement.placement, value, acknowledgement.reason);
      this.notify();
      return true;
    } catch (cause) {
      this.projection.diagnostic(
        `${kind} request failed: ${cause instanceof Error ? cause.message : String(cause)}`,
      );
      this.notify();
      return false;
    }
  }

  private canListSessions(): boolean {
    const snapshot = this.projection.snapshot();
    if (snapshot.phase !== "ready" || snapshot.artifactViewer !== undefined
      || snapshot.approvalGrants !== undefined) {
      this.projection.diagnostic(
        "Sessions can only be selected while ready and outside the artifact viewer",
      );
      this.notify();
      return false;
    }
    if (this.initializedResult?.capabilities.sessionList !== true) {
      this.projection.diagnostic("Runtime does not advertise session-list capability");
      this.notify();
      return false;
    }
    return true;
  }

  private async readArtifactFrontier(
    artifactIndex: number,
    artifact: TerminalArtifactViewer["artifact"],
    opening: boolean,
  ): Promise<boolean> {
    const maximum = this.initializedResult?.capabilities.maxArtifactPageBytes;
    if (maximum === undefined || this.artifactReadInFlight) return false;
    this.artifactReadInFlight = true;
    const requestIdentity = ++this.artifactRequestIdentity;
    try {
      const result = await this.client.readArtifact({
        uri: artifact.uri,
        offset: this.artifactFrontierOffset,
        maxBytes: maximum,
      });
      if (requestIdentity !== this.artifactRequestIdentity) return false;
      const projected = projectArtifactPage(
        artifact,
        result,
        this.artifactFrontierOffset,
        this.artifactDecodeState,
      );
      this.artifactDecodeState = projected.state;
      this.artifactFrontierOffset = projected.page.fetchedEndOffset;
      if (opening) {
        this.projection.openArtifactViewer(
          artifactIndex,
          artifact,
          projected.page,
        );
      } else {
        this.projection.appendArtifactPage(projected.page);
      }
      this.notify();
      return true;
    } catch (cause) {
      if (cause instanceof AppRemoteError) {
        this.projection.diagnostic(`Artifact read failed: ${cause.message}`);
        this.notify();
        return false;
      }
      this.fail(cause);
      this.notify();
      throw cause;
    } finally {
      this.artifactReadInFlight = false;
    }
  }

  private async selectSession(session: SessionSummary): Promise<boolean> {
    this.sessionId = session.sessionId;
    this.projection.selectedSession(this.sessionId, session);
    this.notify();
    const loaded = await this.hydrateSelectedSession(this.sessionId, session);
    this.notify();
    return loaded !== undefined && this.sessionId === session.sessionId;
  }

  private async hydrateSelectedSession(sessionId: string, selected?: SessionSummary): Promise<boolean | undefined> {
    const snapshot = this.projection.snapshot();
    const capabilities = this.initializedResult?.capabilities;
    if (capabilities?.sessionTranscript !== true) return false;
    const request = ++this.transcriptRequest;
    const current = () => request === this.transcriptRequest && this.sessionId === sessionId && this.sameView(snapshot);
    let history: { transcript: SessionTranscriptResult; summary?: SessionSummary };
    try {
      history = await this.readSessionHistory(sessionId, capabilities.maxSessionTranscriptItems, selected);
    } catch (cause) {
      if (!current()) return undefined;
      throw cause;
    }
    if (!current()) return undefined;
    const { transcript, summary } = history;
    if (!transcript.found) return false;
    this.projection.restoredSession(
      sessionId,
      transcript.snapshotVersion,
      transcript.items,
      transcript.hasMore,
      summary,
    );
    return true;
  }

  private async readSessionHistory(sessionId: string, maxItems: number, selected?: SessionSummary):
      Promise<{ transcript: SessionTranscriptResult; summary?: SessionSummary }> {
    const transcript = await this.client.readSessionTranscript({ sessionId, maxItems, snapshotVersion: -1, beforeSequence: 0 });
    if (!transcript.found || transcript.snapshotVersion === 0) return { transcript };
    if (selected?.messageCount === transcript.snapshotVersion) return { transcript, summary: selected };
    const capabilities = this.initializedResult?.capabilities;
    if (!capabilities?.sessionLineage) return { transcript };
    let summary;
    try {
      const lineage = await this.client.sessionLineage({ sessionId, limit: capabilities.maxSessionLineageEntries });
      summary = lineage.sessions.find(session => session.sessionId === sessionId);
    } catch (cause) {
      // A family can exceed the host's bounded lineage read while its transcript is still readable.
      if (cause instanceof AppRemoteError) return { transcript };
      throw cause;
    }
    if (summary === undefined || summary.messageCount < transcript.snapshotVersion) return { transcript };
    if (summary.messageCount === transcript.snapshotVersion) return { transcript, summary };
    // The journal advanced between reads. Display the exact cut classified by the host.
    const pinned = await this.client.readSessionTranscript({
      sessionId, maxItems, snapshotVersion: summary.messageCount, beforeSequence: summary.messageCount + 1,
    });
    return { transcript: pinned, summary };
  }

  private sameView(snapshot: TerminalSnapshot): boolean {
    const current = this.projection.snapshot();
    return current.phase === snapshot.phase
      && current.sessionId === snapshot.sessionId
      && current.runId === snapshot.runId;
  }

  private currentPickerRequest(request: number, snapshot: TerminalSnapshot): boolean {
    const current = this.projection.snapshot();
    return request === this.sessionPickerRequest && this.sameView(snapshot)
      && current.sessionPicker === snapshot.sessionPicker
      && !current.approvalGrants && !current.artifactViewer;
  }

  private fail(cause: unknown): void {
    this.projection.failed(cause);
    this.notify();
  }

  private notify(): void {
    for (const listener of this.listeners) listener();
  }
}

function workspaceSearchUnsupported(cause: unknown): boolean {
  return cause instanceof AppRemoteError && (
    (cause.rpcCode === -32602 && cause.reasonCode === "protocol.invalid-params"
      && cause.message === "Unknown params field: workspacePath")
    || (cause.rpcCode === -32004 && cause.reasonCode === "protocol.capability-not-negotiated"
      && cause.message === "The host does not support workspace-scoped task search")
  );
}
