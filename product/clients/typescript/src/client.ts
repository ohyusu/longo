import { parseRunLimits } from "./run-limits.js";
import { validateSessionWorkspaceResult } from "./session-workspace-validation.js";
import { validateSessionResult } from "./session-protocol-validation.js";
import {
  hasExactKeys,
  isRecord,
  isNonEmptyString,
  violation,
  isIntegerInRange,
  isBoundedText,
  isCanonicalText,
  isBoundedContent,
  isBoundedDisplayText,
  containsUnsafeDisplayCharacters,
  isApprovalReason,
  isIsoInstant,
  compareIsoInstants,
  isWorkspaceRelativePath,
  isBoundedTaskBriefText,
  isSha256,
} from "./protocol-value-validation.js";
import {
  assertGitDeliveryPreviewParams,
  assertWorkspaceRevertPreviewParams,
  assertWorkspaceRevertParams,
  assertWorkspaceRevertPreviewResult,
  assertWorkspaceRevertResult,
  assertGitDeliveryCommitParams,
  assertGitDeliveryPreviewResult,
  assertGitDeliveryCommitResult,
  assertGitPushPreviewParams,
  assertGitPushParams,
  assertGitPushPreviewResult,
  assertGitPushResult,
  assertGitPullRequestPreviewParams,
  assertGitPullRequestParams,
  assertGitPullRequestPreviewResult,
  assertGitPullRequestResult,
} from "./delivery-protocol-validation.js";
import type {
  Acknowledgement,
  AppEvent,
  AppProtocolMethod,
  AppProtocolMethodMap,
  AppResult,
  ApprovalGrantListParams,
  ApprovalGrantListResult,
  ApprovalGrantRevokeParams,
  ApprovalGrantRevokeResult,
  ApprovalRespondParams,
  ArtifactPageResult,
  ArtifactReadParams,
  ClientCapabilities,
  GitDeliveryCommitParams,
  GitDeliveryCommitResult,
  GitDeliveryPreviewParams,
  GitDeliveryPreviewResult,
  GitPushParams,
  GitPushPreviewParams,
  GitPushPreviewResult,
  GitPushResult,
  GitPullRequestParams,
  GitPullRequestPreviewParams,
  GitPullRequestPreviewResult,
  GitPullRequestResult,
  WorkspaceRevertParams,
  WorkspaceRevertPreviewParams,
  WorkspaceRevertPreviewResult,
  WorkspaceRevertResult,
  InitializeResult,
  ManagedWorktreeCreateParams,
  ManagedWorktreeCreateResult,
  ProductPromptDraft,
  ProductPromptSubmission,
  ProductArtifactDeleteParams,
  ProductArtifactDeleteResult,
  ProductArtifactPageResult,
  ProductArtifactReadParams,
  ProductArtifactStageParams,
  ProductArtifactStageResult,
  ProductStateReadParams,
  ProductStateReadResult,
  ProductStateUpdateParams,
  ProductStateUpdateResult,
  ProviderStatusParams,
  ProviderStatusResult,
  ProjectListParams,
  ProjectListResult,
  ProjectTaskSearchParams,
  ProjectTaskSearchResult,
  QuestionAnswerParams,
  TaskBriefReadParams,
  TaskBriefReadResult,
  TaskBriefItem,
  TaskBriefUpdateParams,
  TaskBriefUpdateResult,
  TaskCriterionEvidence,
  TaskCriterionEvidenceResult,
  TerminalCloseParams,
  TerminalCloseResult,
  TerminalListParams,
  TerminalListResult,
  TerminalOpenParams,
  TerminalOpenResult,
  TerminalReadParams,
  TerminalReadResult,
  TerminalResizeParams,
  TerminalResizeResult,
  TerminalSnapshot,
  TerminalWriteParams,
  TerminalWriteResult,
  RunCancelParams,
  RunInputReceipt,
  RunStartParams,
  RunStartedResult,
  RunTextControlParams,
  RuntimeListResult,
  RuntimeSnapshotParams,
  RuntimeSnapshotResult,
  SessionLineageParams,
  SessionLineageResult,
  SessionArchiveParams,
  SessionArchiveResult,
  SessionDeleteParams,
  SessionDeleteResult,
  SessionListParams,
  SessionListResult,
  SessionRenameParams,
  SessionRenameResult,
  SessionForkParams,
  SessionForkResult,
  SessionInputListParams,
  SessionInputListResult,
  SessionInputMutationParams,
  SessionInputMutationResult,
  SessionInputReadParams,
  SessionInputReadResult,
  SessionInputReplaceParams,
  SessionRecoverParams,
  SessionOpenParams,
  SessionOpenResult,
  SessionRunEvidenceParams,
  SessionRunEvidenceResult,
  SessionRunDiffParams,
  SessionRunDiffResult,
  SessionTranscriptParams,
  SessionTranscriptResult,
  SkillCatalogSearchParams,
  SkillCatalogSearchResult,
  ShutdownResult,
  WorkspaceDiffParams,
  WorkspaceDiffResult,
  WorkspaceFilePreviewParams,
  WorkspaceFileOpenParams,
  WorkspaceFilePreviewResult,
  WorkspaceReferenceSearchParams,
  WorkspaceReferenceSearchResult,
  WorkspaceReferenceSearchSessionParams,
  WorkspaceReferenceSearchSessionStopParams,
  WorkspaceReferenceSearchSessionStopResult,
} from "../../protocol/generated/app-protocol.js";
import {
  APP_PROTOCOL_SHA256,
  APP_PROTOCOL_VERSION,
} from "../../protocol/generated/app-protocol.js";

export { APP_PROTOCOL_SHA256 };
import { APP_ERROR_REASONS } from "../../protocol/generated/app-protocol.js";
import {
  AppProtocolViolation,
  AppRemoteError,
  AppTransportClosed,
  AppRequestNotSent,
} from "./errors.js";
import { COMPLETE_RUNTIME_CAPABILITY_KEYS } from "./runtime-capabilities.js";
import {
  assertTerminalDimensions,
  assertTerminalIdentity,
  invalidTerminalResult,
  requireTerminalCapabilities,
} from "./terminal-validation.js";

/** First-party run intent; security admission is explicit at every call site. */
export type RunStartRequest = Omit<RunStartParams, "modelProfileId" | "collaborationMode"> & {
  readonly modelProfileId?: string;
  readonly collaborationMode?: RunStartParams["collaborationMode"];
};
import {
  decodeJsonLines,
  MAX_APP_FRAME_BYTES,
  parseJsonFrame,
} from "./jsonl.js";
import type { AppByteTransport, TransportExit } from "./transport.js";
import { exactTextSha256, secureRandomUuid } from "./crypto.js";
import {
  parseTerminalDeliveryEvidence,
  parseTerminalUsageEvidence,
  type TerminalUsageEvidence,
} from "./delivery-evidence.js";

const UTF8 = new TextEncoder();
const MAX_PENDING_REQUESTS = 4_096;
const MAX_EVENT_LISTENERS = 64;
const MAX_EVENT_IDENTITIES = 10_001;
const MAX_PROCESS_RUNS = 256;
const MAX_MODEL_PROFILES = 96;
const MAX_FINAL_VALUE_CHARACTERS = 67_108_864;
const APP_ERROR_REASON_SET = new Set<string>(APP_ERROR_REASONS);

export const DEFAULT_CLIENT_CAPABILITIES: ClientCapabilities = {
  assistantDeltas: true,
  approvalRequests: true,
  questionRequests: true,
  artifactRanges: true,
  workspaceDiffPages: true,
};

export interface AppClientOptions {
  readonly clientVersion: string;
  readonly capabilities?: ClientCapabilities;
  readonly onDiagnostic?: (message: string, cause?: unknown) => void;
}

export interface InitializedAppClient {
  readonly result: InitializeResult;
  readonly event: AppEvent;
  readonly snapshots: readonly RuntimeSnapshotResult[];
}

export interface TerminalRunEventProjector {
  readonly event: AppEvent;
  readonly finalText?: string;
  readonly structuredOutput?: string;
  readonly usage?: TerminalUsageProjection;
}

export type TerminalUsageProjection = TerminalUsageEvidence;

type ClientState =
  | "NEW"
  | "ATTACHING"
  | "INITIALIZING"
  | "REATTACHING"
  | "READY"
  | "SHUTTING_DOWN"
  | "CLOSING"
  | "CLOSED"
  | "FAILED";

interface PendingRequest {
  writeStarted: boolean;
  readonly method: AppProtocolMethod;
  readonly params: unknown;
  readonly resolve: (value: unknown) => void;
  readonly reject: (cause: unknown) => void;
}

interface Deferred<T> {
  readonly promise: Promise<T>;
  readonly resolve: (value: T) => void;
  readonly reject: (cause: unknown) => void;
}

export class LongoAppClient {
  private readonly transport: AppByteTransport;
  private readonly options: AppClientOptions;
  private readonly pending = new Map<string, PendingRequest>();
  private listeners = new Map<(event: AppEvent) => void, () => void>();
  private readonly eventIds = new Set<string>();
  private readonly eventIdBySequence = new Map<string, string>();
  private readonly runIds = new Set<string>();
  private readonly sequences = new Map<string, number>();
  private readonly terminalValues = new Map<string, RunValueProjection>();
  private readonly terminalResults = new Map<string, TerminalRunEventProjector>();
  private readonly terminalWaiters = new Map<
    string,
    Deferred<TerminalRunEventProjector>
  >();
  private readonly initialized = deferred<AppEvent>();
  private readonly completion = deferred<void>();
  private state: ClientState = "NEW";
  private closePromise: Promise<TransportExit> | undefined;
  private writeTail: Promise<void> = Promise.resolve();
  private initializedEvent: AppEvent | undefined;
  private initializeResponseObserved = false;
  private initializeResult: InitializeResult | undefined;
  private readonly activeRunIds = new Set<string>();
  private readonly reattachEvents: AppEvent[] = [];

  constructor(transport: AppByteTransport, options: AppClientOptions) {
    this.transport = transport;
    this.options = options;
    if (options.clientVersion.trim().length === 0
      || options.clientVersion.length > 128) {
      throw new TypeError("clientVersion must contain 1-128 characters");
    }
    void this.initialized.promise.catch(() => undefined);
    void this.completion.promise.catch(() => undefined);
    void this.consume().catch((cause: unknown) => this.fail(cause));
  }

  async initialize(): Promise<InitializedAppClient> {
    if (this.state !== "NEW") {
      throw new AppProtocolViolation(
        "client.invalid-state",
        `initialize is invalid in state ${this.state}`,
      );
    }
    this.state = "INITIALIZING";
    try {
      const result = await this.request("initialize", {
        protocolVersion: APP_PROTOCOL_VERSION,
        clientVersion: this.options.clientVersion,
        capabilities: this.options.capabilities ?? DEFAULT_CLIENT_CAPABILITIES,
      });
      return await this.completeInitialization(result);
    } catch (cause) {
      this.failStartup(cause);
      throw cause;
    }
  }

  /**
   * Reads this Host's original negotiation without browser storage. A fresh Host
   * may be initialized once; a competing accepted initialize is recovered by one
   * final read-only attach, never by repeating a mutation or replacing authority.
   */
  async initializeOrAttach(): Promise<Pick<InitializedAppClient, "result" | "snapshots">> {
    if (this.state !== "NEW") {
      throw violation("client.invalid-state", `initializeOrAttach is invalid in state ${this.state}`);
    }
    this.state = "ATTACHING";
    try {
      let result: InitializeResult;
      let fresh = false;
      try {
        result = await this.request("runtime/attach", {});
      } catch (cause) {
        if (this.state !== "ATTACHING" || !(cause instanceof AppRemoteError)
          || cause.rpcCode !== -32001 || cause.reasonCode !== "protocol.not-initialized") throw cause;
        try {
          result = await this.request("initialize", {
            protocolVersion: APP_PROTOCOL_VERSION,
            clientVersion: this.options.clientVersion,
            capabilities: this.options.capabilities ?? DEFAULT_CLIENT_CAPABILITIES,
          });
          fresh = true;
        } catch (failure) {
          if (this.state !== "ATTACHING" || !(failure instanceof AppRemoteError)
            || failure.rpcCode !== -32002 || failure.reasonCode !== "protocol.invalid-state") throw failure;
          result = await this.request("runtime/attach", {});
        }
      }
      if (fresh) {
        const initialized = await this.completeInitialization(result);
        return { result: initialized.result, snapshots: initialized.snapshots };
      }
      return { result, snapshots: await this.reattachRuntime() };
    } catch (cause) {
      this.failStartup(cause);
      throw cause;
    }
  }

  private async completeInitialization(result: InitializeResult): Promise<InitializedAppClient> {
    assertInitializeResult(result);
    if (result.protocolVersion !== APP_PROTOCOL_VERSION) {
      throw violation(
        "client.version-mismatch",
        "Runtime returned a different protocol version",
      );
    }
    assertNegotiatedCapabilities(
      result,
      this.options.capabilities ?? DEFAULT_CLIENT_CAPABILITIES,
    );
    this.initializeResult = result;
    const event = this.initializedEvent ?? await this.initialized.promise;
    if (this.state !== "INITIALIZING") {
      throw new AppTransportClosed("App client closed during initialization");
    }
    this.state = "REATTACHING";
    const snapshots = await this.attachRuntimeRuns(result.retainedRunIds);
    return { result, event, snapshots };
  }

  /**
   * Reattaches a newly created presentation client to the same authoritative
   * App Protocol process after a Renderer reload. The caller must bind the
   * retained negotiation to the transport's matching process epoch. It only
   * restores negotiation; reattachRuntime then reads current Run facts from
   * Java rather than trusting browser state.
   */
  resumeInitialization(value: unknown): InitializeResult {
    if (this.state !== "NEW") {
      throw new AppProtocolViolation(
        "client.invalid-state",
        `resumeInitialization is invalid in state ${this.state}`,
      );
    }
    assertInitializeResult(value);
    if (value.protocolVersion !== APP_PROTOCOL_VERSION) {
      throw violation(
        "client.version-mismatch",
        "Retained initialization uses a different protocol version",
      );
    }
    assertNegotiatedCapabilities(
      value,
      this.options.capabilities ?? DEFAULT_CLIENT_CAPABILITIES,
    );
    this.initializeResult = value;
    this.state = "REATTACHING";
    return value;
  }

  /**
   * Rebuilds every process-local Run from Java's stable paged snapshots, then
   * joins live events that arrived after each Run's watermark. Browser storage
   * is never treated as Run authority.
   */
  async reattachRuntime(): Promise<readonly RuntimeSnapshotResult[]> {
    if (this.state !== "REATTACHING") {
      throw new AppProtocolViolation(
        "client.invalid-state",
        `reattachRuntime is invalid in state ${this.state}`,
      );
    }
    try {
      const catalog = await this.request("runtime/list", {});
      return await this.attachRuntimeRuns(catalog.runs.map((run) => run.runId));
    } catch (cause) {
      this.failStartup(cause);
      throw cause;
    }
  }

  private async attachRuntimeRuns(runIds: readonly string[]): Promise<readonly RuntimeSnapshotResult[]> {
    try {
      const snapshots: RuntimeSnapshotResult[] = [];
      for (const runId of runIds) {
        const snapshot = await this.readRuntimeSnapshot(runId);
        if (this.state !== "REATTACHING") {
          throw new AppTransportClosed("App client closed during Runtime attachment");
        }
        this.applyRuntimeSnapshot(snapshot);
        snapshots.push(snapshot);
      }
      const watermarks = new Map(snapshots.map((snapshot) => [snapshot.runId, snapshot.snapshotSequence]));
      const buffered = this.reattachEvents.splice(0);
      if (this.state !== "REATTACHING") {
        throw new AppTransportClosed("App client closed during Runtime attachment");
      }
      this.state = "READY";
      for (const event of buffered) {
        const observed = watermarks.get(event.runId) ?? 0;
        if (event.sequence <= observed) continue;
        this.handleEvent(event);
      }
      return snapshots;
    } catch (cause) {
      this.failStartup(cause);
      throw cause;
    }
  }

  private async readRuntimeSnapshot(runId: string): Promise<RuntimeSnapshotResult> {
    let snapshotSequence = 0;
    let cursor = 0;
    let first: RuntimeSnapshotResult | undefined;
    const events: AppEvent[] = [];
    for (let pageIndex = 0; pageIndex < MAX_EVENT_IDENTITIES; pageIndex++) {
      const page = await this.request("runtime/snapshot", {
        runId,
        snapshotSequence,
        cursor,
        maxEvents: 128,
      });
      if (!page.complete) {
        throw violation(
          "client.runtime-snapshot-incomplete",
          "Java cannot provide a complete bounded Run snapshot",
        );
      }
      if (first === undefined) {
        first = page;
        snapshotSequence = page.snapshotSequence;
      } else if (page.lifecycle !== first.lifecycle
        || page.sessionId !== first.sessionId
        || page.runId !== first.runId
        || page.snapshotSequence !== first.snapshotSequence
        || page.totalEvents !== first.totalEvents) {
        throw violation(
          "client.runtime-snapshot-changed",
          "Runtime snapshot identity changed between pages",
        );
      }
      const previousSequence = events.at(-1)?.sequence ?? 0;
      if (page.events.length > 0 && page.events[0]!.sequence <= previousSequence) {
        throw violation(
          "client.result-invalid",
          "Runtime snapshot event sequence did not advance between pages",
        );
      }
      events.push(...page.events);
      if (events.length > MAX_EVENT_IDENTITIES) {
        throw violation(
          "client.runtime-snapshot-capacity",
          "Runtime snapshot exceeded the client event bound",
        );
      }
      if (page.nextCursor < 0) break;
      cursor = page.nextCursor;
    }
    if (first === undefined || events.length !== first.totalEvents) {
      throw violation(
        "client.runtime-snapshot-truncated",
        "Runtime snapshot pagination did not settle completely",
      );
    }
    return { ...first, cursor: 0, events, nextCursor: -1 };
  }

  async startRun(params: RunStartRequest): Promise<RunStartedResult> {
    const request: RunStartParams = {
      ...params,
      collaborationMode: params.collaborationMode ?? "DEFAULT",
      modelProfileId: params.modelProfileId ?? "",
    };
    assertRunStartParams(request);
    if (request.intent === "DELIVERY_RECOVERY"
      && this.initializeResult?.capabilities.deliveryRecovery !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise partial-delivery recovery capability",
      );
    }
    const result = await this.request("run/start", request);
    if (result.outcome === "STARTED"
      && !this.terminalResults.has(result.runId)) {
      this.ensureTerminalWaiter(result.runId);
    }
    return result;
  }

  cancelRun(params: RunCancelParams): Promise<Acknowledgement> {
    return this.request("run/cancel", params);
  }

  steer(params: RunTextControlParams): Promise<RunInputReceipt> {
    assertRunTextControlParams(params);
    return this.request("run/steer", params);
  }

  followUp(params: RunTextControlParams): Promise<RunInputReceipt> {
    assertRunTextControlParams(params);
    return this.request("run/followUp", params);
  }

  respondApproval(params: ApprovalRespondParams): Promise<Acknowledgement> {
    assertApprovalRespondParams(params);
    return this.request("approval/respond", params);
  }

  answerQuestion(params: QuestionAnswerParams): Promise<Acknowledgement> {
    assertQuestionAnswerParams(params);
    if (this.initializeResult?.capabilities.questionRequests !== true
      || this.initializeResult.negotiated.questionRequests !== true) {
      throw new TypeError("question interactions were not negotiated");
    }
    return this.request("question/answer", params);
  }

  listApprovalGrants(
    params: ApprovalGrantListParams,
  ): Promise<ApprovalGrantListResult> {
    assertApprovalGrantListParams(params);
    return this.request("approval/grant/list", params);
  }

  revokeApprovalGrant(
    params: ApprovalGrantRevokeParams,
  ): Promise<ApprovalGrantRevokeResult> {
    assertApprovalGrantRevokeParams(params);
    return this.request("approval/grant/revoke", params);
  }

  readArtifact(params: ArtifactReadParams): Promise<ArtifactPageResult> {
    return this.request("artifact/read", params);
  }

  stageProductArtifact(
    params: ProductArtifactStageParams,
  ): Promise<ProductArtifactStageResult> {
    const capabilities = this.initializeResult?.capabilities;
    if (capabilities?.productArtifacts !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise Product artifact ingress",
      );
    }
    assertProductArtifactStageParams(
      params,
      capabilities.maxProductArtifactBytes,
      capabilities.maxProductArtifactChunkBytes,
    );
    return this.request("product/artifact/stage", params);
  }

  readProductArtifact(
    params: ProductArtifactReadParams,
  ): Promise<ProductArtifactPageResult> {
    const capabilities = this.initializeResult?.capabilities;
    if (capabilities?.productArtifacts !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise Product artifact ingress",
      );
    }
    assertProductArtifactReadParams(
      params,
      capabilities.maxProductArtifactPageBytes,
    );
    return this.request("product/artifact/read", params);
  }

  deleteProductArtifact(
    params: ProductArtifactDeleteParams,
  ): Promise<ProductArtifactDeleteResult> {
    if (this.initializeResult?.capabilities.productArtifacts !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise Product artifact ingress",
      );
    }
    assertProductArtifactDeleteParams(params);
    return this.request("product/artifact/delete", params);
  }

  readWorkspaceDiff(params: WorkspaceDiffParams): Promise<WorkspaceDiffResult> {
    return this.request("workspace/diff", params);
  }

  searchWorkspaceReferences(
    params: WorkspaceReferenceSearchParams,
  ): Promise<WorkspaceReferenceSearchResult> {
    const maximum = this.initializeResult?.capabilities
      .maxWorkspaceReferenceResults;
    if (this.initializeResult?.capabilities.workspaceReferences !== true
      || maximum === undefined) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise Java-authoritative workspace references",
      );
    }
    assertWorkspaceReferenceSearchParams(params, maximum);
    return this.request("workspace/reference/search", params);
  }

  searchWorkspaceReferencesInSession(
    params: WorkspaceReferenceSearchSessionParams,
  ): Promise<WorkspaceReferenceSearchResult> {
    const maximum = this.initializeResult?.capabilities
      .maxWorkspaceReferenceResults;
    if (this.initializeResult?.capabilities.workspaceReferences !== true
      || maximum === undefined) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise Java-authoritative workspace references",
      );
    }
    assertWorkspaceReferenceSearchSessionParams(params, maximum);
    return this.request("workspace/reference/searchSession", params);
  }

  stopWorkspaceReferenceSearch(
    params: WorkspaceReferenceSearchSessionStopParams,
  ): Promise<WorkspaceReferenceSearchSessionStopResult> {
    if (this.initializeResult?.capabilities.workspaceReferences !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise Java-authoritative workspace references",
      );
    }
    assertWorkspaceReferenceSearchSessionStopParams(params);
    return this.request("workspace/reference/searchSession/stop", params);
  }

  previewWorkspaceFile(
    params: WorkspaceFilePreviewParams,
  ): Promise<WorkspaceFilePreviewResult> {
    const capabilities = this.initializeResult?.capabilities;
    if (capabilities?.workspaceFilePreview !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise Java-authoritative workspace file preview",
      );
    }
    assertWorkspaceFilePreviewParams(
      params,
      capabilities.maxWorkspacePreviewLines,
      capabilities.maxWorkspacePreviewBytes,
    );
    return this.request("workspace/file/preview", params);
  }

  openWorkspaceFile(params: WorkspaceFileOpenParams): Promise<WorkspaceFilePreviewResult> {
    const capabilities = this.initializeResult?.capabilities;
    if (capabilities?.workspaceFilePreview !== true) {
      throw violation("client.capability-unavailable", "Workspace file preview is unavailable");
    }
    assertWorkspaceFileOpenParams(params, capabilities.maxWorkspacePreviewLines, capabilities.maxWorkspacePreviewBytes);
    return this.request("workspace/file/open", params);
  }

  createManagedWorktree(
    params: ManagedWorktreeCreateParams,
  ): Promise<ManagedWorktreeCreateResult> {
    if (this.initializeResult?.capabilities.managedWorktrees !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise managed worktrees",
      );
    }
    assertTerminalIdentity(params.sessionId);
    return this.request("workspace/worktree/create", params);
  }

  listTerminals(params: TerminalListParams): Promise<TerminalListResult> {
    this.requireInteractiveTerminals();
    assertTerminalIdentity(params.sessionId);
    return this.request("terminal/list", params);
  }

  openTerminal(params: TerminalOpenParams): Promise<TerminalOpenResult> {
    this.requireInteractiveTerminals();
    assertTerminalIdentity(params.sessionId);
    assertTerminalDimensions(params.columns, params.rows);
    return this.request("terminal/open", params);
  }

  readTerminal(params: TerminalReadParams): Promise<TerminalReadResult> {
    const capabilities = this.requireInteractiveTerminals();
    assertTerminalIdentity(params.terminalId);
    if (!Number.isSafeInteger(params.cursor) || params.cursor < 0
      || !Number.isSafeInteger(params.maxCharacters) || params.maxCharacters < 1
      || params.maxCharacters > capabilities.maxTerminalReadCharacters) {
      throw new TypeError("Invalid terminal read");
    }
    return this.request("terminal/read", params);
  }

  writeTerminal(params: TerminalWriteParams): Promise<TerminalWriteResult> {
    const capabilities = this.requireInteractiveTerminals();
    assertTerminalIdentity(params.terminalId);
    if (params.input.length < 1
      || params.input.length > capabilities.maxTerminalWriteCharacters) {
      throw new TypeError("Invalid terminal input");
    }
    return this.request("terminal/write", params);
  }

  resizeTerminal(params: TerminalResizeParams): Promise<TerminalResizeResult> {
    this.requireInteractiveTerminals();
    assertTerminalIdentity(params.terminalId);
    assertTerminalDimensions(params.columns, params.rows);
    return this.request("terminal/resize", params);
  }

  closeTerminal(params: TerminalCloseParams): Promise<TerminalCloseResult> {
    this.requireInteractiveTerminals();
    assertTerminalIdentity(params.terminalId);
    return this.request("terminal/close", params);
  }

  private requireInteractiveTerminals(): InitializeResult["capabilities"] {
    const capabilities = this.initializeResult?.capabilities;
    if (capabilities?.interactiveTerminals !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise interactive terminals",
      );
    }
    return capabilities;
  }

  searchAgentSkills(
    params: SkillCatalogSearchParams,
  ): Promise<SkillCatalogSearchResult> {
    const capabilities = this.initializeResult?.capabilities;
    if (capabilities?.agentSkills !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise Java-authoritative Agent Skills",
      );
    }
    assertSkillCatalogSearchParams(params, capabilities.maxSkillResults);
    return this.request("skill/catalog/search", params);
  }

  sessionLineage(params: SessionLineageParams): Promise<SessionLineageResult> {
    const maximum = this.initializeResult?.capabilities.maxSessionLineageEntries;
    if (this.initializeResult?.capabilities.sessionLineage !== true
      || maximum === undefined) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise session-lineage capability",
      );
    }
    if (!isBoundedText(params.sessionId, 160)
      || !isIntegerInRange(params.limit, 1, maximum)) {
      throw new TypeError(
        "session/lineage requires a bounded Session identity and limit",
      );
    }
    return this.request("session/lineage", params);
  }

  listSessions(params: SessionListParams): Promise<SessionListResult> {
    const maximum = this.initializeResult?.capabilities.maxSessionListEntries;
    if (this.initializeResult?.capabilities.sessionList !== true
      || maximum === undefined
      || !isIntegerInRange(params.limit, 1, maximum)
      || typeof params.archived !== "boolean"
      || typeof params.cursor !== "string"
      || params.cursor.length > 512
      || (params.cursor.length > 0 && !/^[A-Za-z0-9_-]+$/.test(params.cursor))) {
      throw violation("client.capability-unavailable", "Runtime does not advertise bounded Session listing");
    }
    return this.request("session/list", params);
  }

  listProjects(params: ProjectListParams): Promise<ProjectListResult> {
    const projectMaximum = this.initializeResult?.capabilities.maxProjectListEntries;
    const sessionMaximum = this.initializeResult?.capabilities.maxProjectSessionEntries;
    if (this.initializeResult?.capabilities.projectCatalog !== true
      || projectMaximum === undefined
      || sessionMaximum === undefined
      || !isIntegerInRange(params.projectLimit, 1, projectMaximum)
      || !isIntegerInRange(params.sessionLimit, 1, sessionMaximum)) {
      throw violation("client.capability-unavailable", "Runtime does not advertise a bounded project task catalog");
    }
    return this.request("project/list", params);
  }

  searchProjectTasks(params: ProjectTaskSearchParams): Promise<ProjectTaskSearchResult> {
    const maximum = this.initializeResult?.capabilities.maxSessionListEntries;
    if (this.initializeResult?.capabilities.projectCatalog !== true
      || maximum === undefined
      || !isBoundedDisplayText(params.query, 160, false)
      || params.query !== params.query.trim()
      || (params.workspacePath !== undefined && !isBoundedDisplayText(params.workspacePath, 4_096, false))
      || !isIntegerInRange(params.limit, 1, maximum)
      || typeof params.archived !== "boolean") {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise a searchable project task catalog",
      );
    }
    return this.request("project/taskSearch", params);
  }

  readProviderStatus(params: ProviderStatusParams): Promise<ProviderStatusResult> {
    if (this.initializeResult?.capabilities.providerStatus !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise an explicit Provider status check",
      );
    }
    if (!isRecord(params) || !hasExactKeys(params, [])) {
      throw new TypeError("provider/status does not accept Renderer-supplied fields");
    }
    return this.request("provider/status", params);
  }

  archiveSession(params: SessionArchiveParams): Promise<SessionArchiveResult> {
    if (this.initializeResult?.capabilities.sessionArchive !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise reversible Session archive capability",
      );
    }
    if (!isBoundedText(params.sessionId, 160) || typeof params.archived !== "boolean") {
      throw new TypeError("session/archive requires a bounded Session identity and exact collection state");
    }
    return this.request("session/archive", params);
  }

  deleteSession(params: SessionDeleteParams): Promise<SessionDeleteResult> {
    if (this.initializeResult?.capabilities.sessionDelete !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise irreversible Session deletion",
      );
    }
    if (!isBoundedText(params.sessionId, 160)) {
      throw new TypeError("session/delete requires a bounded Session identity");
    }
    return this.request("session/delete", params);
  }

  renameSession(params: SessionRenameParams): Promise<SessionRenameResult> {
    if (this.initializeResult?.capabilities.sessionRename !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise Session rename capability",
      );
    }
    const title = params.title.replace(/\s+/gu, " ").trim();
    if (!isBoundedText(params.sessionId, 160)
      || !isBoundedDisplayText(title, 160, false)) {
      throw new TypeError(
        "session/rename requires a bounded Session identity and display-safe title",
      );
    }
    return this.request("session/rename", {
      sessionId: params.sessionId,
      title,
    });
  }

  forkSession(params: SessionForkParams): Promise<SessionForkResult> {
    assertSessionForkParams(params);
    if (this.initializeResult?.capabilities.sessionFork !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise session-fork capability",
      );
    }
    if (params.modelProfile === "CURRENT"
      && this.initializeResult.capabilities.sessionModelProfileFork !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise current-model-profile session-fork capability",
      );
    }
    if (params.sourceVersion !== -1
      && this.initializeResult.capabilities.sessionHistoricalFork !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise historical session-fork capability",
      );
    }
    return this.request("session/fork", params);
  }

  recoverSession(params: SessionRecoverParams): Promise<SessionForkResult> {
    assertSessionRecoverParams(params);
    if (this.initializeResult?.capabilities.sessionRecovery !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise session-recovery capability",
      );
    }
    if (params.modelProfile === "CURRENT"
      && this.initializeResult.capabilities.sessionModelProfileFork !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise current-model-profile session-fork capability",
      );
    }
    return this.request("session/recover", params);
  }

  openSession(params: SessionOpenParams): Promise<SessionOpenResult> {
    const initialized = this.initializeResult;
    if (initialized?.capabilities.sessionTranscript !== true
      || initialized.capabilities.sessionInputs !== true
      || initialized.capabilities.sessionRunEvidence !== true
      || initialized.capabilities.taskBrief !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise the complete first-screen Session projection",
      );
    }
    assertSessionOpenParams(params, initialized);
    return this.request("session/open", params);
  }

  readSessionTranscript(
    params: SessionTranscriptParams,
  ): Promise<SessionTranscriptResult> {
    const maximum = this.initializeResult?.capabilities
      .maxSessionTranscriptItems;
    if (this.initializeResult?.capabilities.sessionTranscript !== true
      || maximum === undefined) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise session-transcript capability",
      );
    }
    assertSessionTranscriptParams(params, maximum);
    return this.request("session/transcript", params);
  }

  readSessionInputs(
    params: SessionInputListParams,
  ): Promise<SessionInputListResult> {
    if (this.initializeResult?.capabilities.sessionInputs !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise restart-safe retained Session inputs",
      );
    }
    assertSessionInputListParams(params);
    return this.request("session/input/list", params);
  }

  readSessionInput(
    params: SessionInputReadParams,
  ): Promise<SessionInputReadResult> {
    this.requireSessionInputs();
    assertSessionInputIdentityParams(params, "session/input/read");
    return this.request("session/input/read", params);
  }

  replaceSessionInput(
    params: SessionInputReplaceParams,
  ): Promise<SessionInputMutationResult> {
    this.requireSessionInputs();
    assertSessionInputMutationParams(params, "session/input/replace");
    if (!isProductPromptSubmission(params.prompt)) {
      throw violation(
        "client.params-invalid",
        "session/input/replace requires a bounded non-empty Product prompt",
      );
    }
    return this.request("session/input/replace", params);
  }

  discardSessionInput(
    params: SessionInputMutationParams,
  ): Promise<SessionInputMutationResult> {
    this.requireSessionInputs();
    assertSessionInputMutationParams(params, "session/input/discard");
    return this.request("session/input/discard", params);
  }

  promoteSessionInput(
    params: SessionInputMutationParams,
  ): Promise<SessionInputMutationResult> {
    this.requireSessionInputs();
    assertSessionInputMutationParams(params, "session/input/promote");
    return this.request("session/input/promote", params);
  }

  private requireSessionInputs(): void {
    if (this.initializeResult?.capabilities.sessionInputs !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise restart-safe retained Session inputs",
      );
    }
  }

  readSessionRunEvidence(
    params: SessionRunEvidenceParams,
  ): Promise<SessionRunEvidenceResult> {
    const maximum = this.initializeResult?.capabilities
      .maxSessionRunEvidenceItems;
    if (this.initializeResult?.capabilities.sessionRunEvidence !== true
      || maximum === undefined) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise restart-safe Session run evidence",
      );
    }
    assertSessionRunEvidenceParams(params, maximum);
    return this.request("session/run/evidence", params);
  }

  readSessionRunDiff(
    params: SessionRunDiffParams,
  ): Promise<SessionRunDiffResult> {
    const initialized = this.initializeResult;
    const maximum = initialized?.capabilities.maxDiffEntries;
    if (initialized?.capabilities.sessionRunEvidence !== true
      || initialized.negotiated.workspaceDiffPages !== true
      || maximum === undefined) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise restart-safe Session Diff pages",
      );
    }
    assertSessionRunDiffParams(params, maximum);
    return this.request("session/run/diff", params);
  }

  readProductState(
    params: ProductStateReadParams,
  ): Promise<ProductStateReadResult> {
    if (this.initializeResult?.capabilities.productState !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise Host-persisted product state",
      );
    }
    assertProductStateReadParams(params);
    return this.request("product/state/read", params);
  }

  updateProductState(
    params: ProductStateUpdateParams,
  ): Promise<ProductStateUpdateResult> {
    if (this.initializeResult?.capabilities.productState !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise Host-persisted product state",
      );
    }
    assertProductStateUpdateParams(params);
    return this.request("product/state/update", params);
  }

  readTaskBrief(params: TaskBriefReadParams): Promise<TaskBriefReadResult> {
    if (this.initializeResult?.capabilities.taskBrief !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise Java-authoritative task briefs",
      );
    }
    assertTaskBriefReadParams(params);
    return this.request("task/brief/read", params);
  }

  updateTaskBrief(
    params: TaskBriefUpdateParams,
  ): Promise<TaskBriefUpdateResult> {
    if (this.initializeResult?.capabilities.taskBrief !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise Java-authoritative task briefs",
      );
    }
    assertTaskBriefUpdateParams(params);
    return this.request("task/brief/update", params);
  }

  previewGitDelivery(
    params: GitDeliveryPreviewParams,
  ): Promise<GitDeliveryPreviewResult> {
    const capabilities = this.initializeResult?.capabilities;
    if (capabilities?.gitDelivery !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise Product-owned Git delivery",
      );
    }
    assertGitDeliveryPreviewParams(params);
    return this.request("delivery/git/preview", params);
  }

  commitGitDelivery(
    params: GitDeliveryCommitParams,
  ): Promise<GitDeliveryCommitResult> {
    if (this.initializeResult?.capabilities.gitDelivery !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise Product-owned Git delivery",
      );
    }
    assertGitDeliveryCommitParams(params);
    return this.request("delivery/git/commit", params);
  }

  reconcileGitDelivery(
    params: GitDeliveryCommitParams,
  ): Promise<GitDeliveryCommitResult> {
    if (this.initializeResult?.capabilities.gitDelivery !== true) {
      throw violation(
        "client.capability-unavailable",
        "Runtime does not advertise Product-owned Git delivery",
      );
    }
    assertGitDeliveryCommitParams(params);
    return this.request("delivery/git/reconcile", params);
  }

  previewGitPush(params: GitPushPreviewParams): Promise<GitPushPreviewResult> {
    if (this.initializeResult?.capabilities.gitDelivery !== true) {
      throw violation("client.capability-unavailable", "Runtime does not advertise Product-owned Git delivery");
    }
    assertGitPushPreviewParams(params);
    return this.request("delivery/git/push/preview", params);
  }

  pushGitDelivery(params: GitPushParams): Promise<GitPushResult> {
    if (this.initializeResult?.capabilities.gitDelivery !== true) {
      throw violation("client.capability-unavailable", "Runtime does not advertise Product-owned Git delivery");
    }
    assertGitPushParams(params);
    return this.request("delivery/git/push", params);
  }

  reconcileGitPush(params: GitPushParams): Promise<GitPushResult> {
    if (this.initializeResult?.capabilities.gitDelivery !== true) {
      throw violation("client.capability-unavailable", "Runtime does not advertise Product-owned Git delivery");
    }
    assertGitPushParams(params);
    return this.request("delivery/git/push/reconcile", params);
  }

  previewGitPullRequest(
    params: GitPullRequestPreviewParams,
  ): Promise<GitPullRequestPreviewResult> {
    if (this.initializeResult?.capabilities.gitDelivery !== true) {
      throw violation("client.capability-unavailable", "Runtime does not advertise Product-owned Git delivery");
    }
    assertGitPullRequestPreviewParams(params);
    return this.request("delivery/git/pull-request/preview", params);
  }

  createGitPullRequest(params: GitPullRequestParams): Promise<GitPullRequestResult> {
    if (this.initializeResult?.capabilities.gitDelivery !== true) {
      throw violation("client.capability-unavailable", "Runtime does not advertise Product-owned Git delivery");
    }
    assertGitPullRequestParams(params);
    return this.request("delivery/git/pull-request/create", params);
  }

  reconcileGitPullRequest(params: GitPullRequestParams): Promise<GitPullRequestResult> {
    if (this.initializeResult?.capabilities.gitDelivery !== true) {
      throw violation("client.capability-unavailable", "Runtime does not advertise Product-owned Git delivery");
    }
    assertGitPullRequestParams(params);
    return this.request("delivery/git/pull-request/reconcile", params);
  }

  previewWorkspaceRevert(
    params: WorkspaceRevertPreviewParams,
  ): Promise<WorkspaceRevertPreviewResult> {
    if (this.initializeResult?.capabilities.workspaceChangeRevert !== true) {
      throw violation("client.capability-unavailable",
        "Runtime does not advertise Product-owned workspace restoration");
    }
    assertWorkspaceRevertPreviewParams(params);
    return this.request("workspace/revert/preview", params);
  }

  applyWorkspaceRevert(params: WorkspaceRevertParams): Promise<WorkspaceRevertResult> {
    if (this.initializeResult?.capabilities.workspaceChangeRevert !== true) {
      throw violation("client.capability-unavailable",
        "Runtime does not advertise Product-owned workspace restoration");
    }
    assertWorkspaceRevertParams(params);
    return this.request("workspace/revert/apply", params);
  }

  reconcileWorkspaceRevert(params: WorkspaceRevertParams): Promise<WorkspaceRevertResult> {
    if (this.initializeResult?.capabilities.workspaceChangeRevert !== true) {
      throw violation("client.capability-unavailable",
        "Runtime does not advertise Product-owned workspace restoration");
    }
    assertWorkspaceRevertParams(params);
    return this.request("workspace/revert/reconcile", params);
  }

  waitForTerminal(runId: string): Promise<TerminalRunEventProjector> {
    const observed = this.terminalResults.get(runId);
    if (observed !== undefined) return Promise.resolve(observed);
    if (this.state === "FAILED" || this.state === "CLOSED") {
      // The connection already settled every existing waiter. Reuse that
      // settlement for late observers instead of waiting for impossible events.
      return this.completion.promise.then(() => {
        throw new AppTransportClosed("App client is closed");
      });
    }
    return this.ensureTerminalWaiter(runId).promise;
  }

  /** Subscribe to future dispatches. The reader does not wait for asynchronous observers. */
  onEvent(listener: (event: AppEvent) => void): () => void {
    const existing = this.listeners.get(listener);
    if (existing !== undefined) return existing;
    if (this.listeners.size >= MAX_EVENT_LISTENERS) {
      throw violation(
        "client.listener-capacity",
        "App event listener capacity is exhausted",
      );
    }
    const unsubscribe = () => {
      if (this.listeners.get(listener) !== unsubscribe) return;
      this.listeners = new Map(this.listeners);
      this.listeners.delete(listener);
    };
    // Keep each in-flight dispatch's membership stable without copying on every event.
    this.listeners = new Map(this.listeners).set(listener, unsubscribe);
    return unsubscribe;
  }

  waitUntilClosed(): Promise<void> {
    return this.completion.promise;
  }

  async shutdown(): Promise<{ result: ShutdownResult; exit: TransportExit }> {
    if (this.state !== "READY") {
      throw violation(
        "client.invalid-state",
        `runtime/shutdown is invalid in state ${this.state}`,
      );
    }
    this.state = "SHUTTING_DOWN";
    let result: ShutdownResult;
    try {
      result = await this.request("runtime/shutdown", {});
      if (!isRecord(result) || result.accepted !== true) {
        throw violation(
          "client.result-invalid",
          "runtime/shutdown did not return an accepted result",
        );
      }
    } catch (cause) {
      if (this.state === "SHUTTING_DOWN") {
        this.state = "READY";
      }
      throw cause;
    }
    return { result, exit: await this.close() };
  }

  close(): Promise<TransportExit> {
    if (this.closePromise === undefined) {
      if (this.state !== "FAILED") this.state = "CLOSING";
      this.rejectQueuedWrites();
      // Publish the ownership promise before entering arbitrary transport code.
      this.closePromise = Promise.resolve().then(() => this.transport.close()).then(
        exit => {
          this.finishClosed();
          return exit;
        },
        (cause: unknown) => {
          this.fail(cause);
          throw cause;
        },
      );
    }
    return this.closePromise;
  }

  private rejectQueuedWrites(): void {
    for (const [id, request] of this.pending) {
      if (!request.writeStarted) {
        this.pending.delete(id);
        request.reject(new AppRequestNotSent("App client closed before writing this request"));
      }
    }
  }

  request<M extends AppProtocolMethod>(
    method: M,
    params: AppProtocolMethodMap[M]["params"],
  ): Promise<AppResult<M>> {
    this.assertRequestState(method);
    if (this.pending.size >= MAX_PENDING_REQUESTS) {
      return Promise.reject(violation(
        "client.request-capacity",
        "Pending request capacity is exhausted",
      ));
    }
    const id = `${method === "terminal/read" ? "read" : "req"}_${secureRandomUuid()}`;
    let bytes: Uint8Array;
    let requestParams: unknown;
    try {
      const encoded = JSON.stringify({
        jsonrpc: "2.0",
        id,
        method,
        params,
      });
      bytes = UTF8.encode(`${encoded}\n`);
      if (bytes.length - 1 > MAX_APP_FRAME_BYTES) {
        return Promise.reject(violation(
          "client.request-too-large",
          "App request exceeds the version-one frame byte limit",
        ));
      }
      // Correlate replies with the exact sent values, independent of later caller mutations.
      requestParams = (JSON.parse(encoded) as { readonly params?: unknown }).params;
    } catch (cause) {
      return Promise.reject(new AppProtocolViolation(
        "client.request-not-json",
        "App request cannot be represented as JSON",
        { cause },
      ));
    }
    const result = deferred<AppResult<M>>();
    const pending: PendingRequest = {
      writeStarted: false,
      method,
      params: requestParams,
      resolve: (value) => result.resolve(value as AppResult<M>),
      reject: result.reject,
    };
    this.pending.set(id, pending);
    const write = this.writeTail.then(() => {
      if (!this.pending.has(id)) return;
      pending.writeStarted = true;
      return this.transport.write(bytes);
    });
    this.writeTail = write.catch(() => undefined);
    void write.catch((cause: unknown) => {
      const pending = this.pending.get(id);
      if (pending !== undefined) {
        this.pending.delete(id);
        pending.reject(cause instanceof AppRequestNotSent ? cause : new AppTransportClosed(
          "Could not write app-protocol request",
          { cause },
        ));
      }
      if (!(cause instanceof AppRequestNotSent)) this.fail(cause);
    });
    return result.promise;
  }

  private async consume(): Promise<void> {
    for await (const frame of decodeJsonLines(
      this.transport.readable,
      MAX_APP_FRAME_BYTES,
    )) {
      this.handleFrame(parseJsonFrame(frame));
    }
    if (this.state === "CLOSING" || this.state === "CLOSED") {
      // Pipe EOF may precede the transport's exit result, including a close failure.
      return;
    }
    throw new AppTransportClosed("App-server output closed unexpectedly");
  }

  private handleFrame(frame: unknown): void {
    if (!isRecord(frame) || frame.jsonrpc !== "2.0") {
      throw violation(
        "client.envelope-invalid",
        "Server frame requires a JSON-RPC 2.0 object",
      );
    }
    if ("id" in frame) {
      assertExactKeys(
        frame,
        "result" in frame
          ? ["jsonrpc", "id", "result"]
          : ["jsonrpc", "id", "error"],
      );
      this.handleResponse(frame);
      return;
    }
    assertExactKeys(frame, ["jsonrpc", "method", "params"]);
    if (frame.method !== "run/event") {
      throw violation(
        "client.notification-unknown",
        "Server emitted an unknown notification",
      );
    }
    this.handleEvent(assertAppEvent(frame.params));
  }

  private handleResponse(frame: Readonly<Record<string, unknown>>): void {
    if (typeof frame.id !== "string") {
      if (frame.id === null && "error" in frame) {
        throw assertRemoteError(frame.id, frame.error);
      }
      throw violation(
        "client.response-id-invalid",
        "Server response id is not a string",
      );
    }
    const pending = this.pending.get(frame.id);
    if (pending === undefined) {
      throw violation(
        "client.response-unmatched",
        "Server response does not match a pending request",
      );
    }
    if ("error" in frame) {
      // Validation can fail. Keep settlement ownership until a valid error
      // exists so fail() can reject this request along with every other one.
      const error = assertRemoteError(frame.id, frame.error);
      this.pending.delete(frame.id);
      if (pending.method === "runtime/shutdown"
        && this.state === "SHUTTING_DOWN") {
        this.state = "READY";
      }
      pending.reject(error);
      return;
    }
    if (!("result" in frame)) {
      throw violation(
        "client.response-invalid",
        "Server response contains neither result nor error",
      );
    }
    if (pending.method === "runtime/shutdown") {
      // Make EOF after the physically written acknowledgement a normal close
      // before the promise continuation gets a chance to run.
      this.state = "CLOSING";
    }
    try {
      const result = this.validateResult(pending, frame.result);
      this.pending.delete(frame.id);
      pending.resolve(result);
    } catch (cause) {
      this.pending.delete(frame.id);
      pending.reject(cause);
      throw cause;
    }
  }

  private validateResult(pending: PendingRequest, value: unknown): unknown {
    switch (pending.method) {
      case "session/workspaceReview":
      case "session/deliveryPreview":
      case "session/deliveryCommit":
      case "session/deliveryReconcile":
        return validateSessionWorkspaceResult(pending.method, pending.params, value);
      case "session/authority":
      case "session/creationScope":
      case "session/create":
      case "session/submit":
      case "session/creationCommand":
      case "session/creationReceipt":
      case "session/command":
      case "session/content":
      case "session/snapshot":
      case "session/workspaceReadiness":
      case "turn/read":
      case "turn/modelProgress":
      case "turn/cancel":
      case "turn/pause":
      case "turn/resume":
      case "turn/pauseState":
      case "turn/outputs":
      case "interaction/read":
      case "interaction/respond":
      case "interaction/preparedView":
        return validateSessionResult(pending.method, pending.params, value);
      case "initialize":
        assertInitializeResult(value);
        if (this.state === "ATTACHING") {
          if (this.reattachEvents.length !== 0) {
            throw violation("client.initialized-order-invalid",
              "Fresh initialization contradicted replayed authority events");
          }
          // The next frame can arrive before the request's promise continuation.
          this.state = "INITIALIZING";
        }
        this.initializeResponseObserved = true;
        return value;
      case "runtime/attach":
        assertInitializeResult(value);
        if (value.protocolVersion !== APP_PROTOCOL_VERSION) {
          throw violation("client.version-mismatch", "Attached Runtime uses a different protocol version");
        }
        assertNegotiatedCapabilities(value, this.options.capabilities ?? DEFAULT_CLIENT_CAPABILITIES);
        if (this.state !== "ATTACHING") {
          throw new AppTransportClosed("App client closed during Runtime attachment");
        }
        this.discardReplayedInitialization();
        this.initializeResult = value;
        // Host publication orders all old initialized notifications before this
        // response. Later initialized frames retain the ordinary strict checks.
        this.state = "REATTACHING";
        return value;
      case "runtime/list":
        return assertRuntimeListResult(value, this.initializeResult);
      case "runtime/snapshot":
        return assertRuntimeSnapshotResult(
          value,
          pending.params as RuntimeSnapshotParams,
        );
      case "project/list":
        return assertProjectListResult(
          value,
          pending.params as ProjectListParams,
          this.initializeResult,
        );
      case "project/taskSearch":
        return assertProjectTaskSearchResult(
          value,
          pending.params as ProjectTaskSearchParams,
          this.initializeResult,
        );
      case "provider/status":
        return assertProviderStatusResult(
          value,
          this.initializeResult,
        );
      case "session/list":
        return assertSessionListResult(
          value,
          pending.params as SessionListParams,
          this.initializeResult,
        );
      case "session/rename":
        return assertSessionRenameResult(
          value,
          pending.params as SessionRenameParams,
          this.initializeResult,
        );
      case "session/archive":
        return assertSessionArchiveResult(
          value,
          pending.params as SessionArchiveParams,
          this.initializeResult,
        );
      case "session/delete":
        return assertSessionDeleteResult(
          value,
          pending.params as SessionDeleteParams,
          this.initializeResult,
        );
      case "session/lineage":
        return assertSessionLineageResult(
          value,
          pending.params as SessionLineageParams,
          this.initializeResult,
        );
      case "session/fork":
        return assertSessionForkResult(
          value,
          pending.params as SessionForkParams,
          this.initializeResult,
        );
      case "session/recover":
        return assertSessionForkResult(
          value,
          pending.params as SessionRecoverParams,
          this.initializeResult,
          true,
        );
      case "session/open":
        return assertSessionOpenResult(
          value,
          pending.params as SessionOpenParams,
          this.initializeResult,
        );
      case "session/transcript":
        return assertSessionTranscriptResult(
          value,
          pending.params as SessionTranscriptParams,
          this.initializeResult,
        );
      case "session/input/list":
        return assertSessionInputListResult(
          value,
          pending.params as SessionInputListParams,
          this.initializeResult,
        );
      case "session/input/read":
        return assertSessionInputReadResult(
          value,
          pending.params as SessionInputReadParams,
          this.initializeResult,
        );
      case "session/input/replace":
      case "session/input/discard":
      case "session/input/promote":
        return assertSessionInputMutationResult(
          value,
          pending.params as SessionInputMutationParams,
          this.initializeResult,
        );
      case "session/run/evidence":
        return assertSessionRunEvidenceResult(
          value,
          pending.params as SessionRunEvidenceParams,
          this.initializeResult,
        );
      case "session/run/diff":
        return assertSessionRunDiffResult(
          value,
          pending.params as SessionRunDiffParams,
          this.initializeResult,
        );
      case "product/state/read":
        return assertProductStateReadResult(
          value,
          pending.params as ProductStateReadParams,
          this.initializeResult,
        );
      case "product/state/update":
        return assertProductStateUpdateResult(
          value,
          pending.params as ProductStateUpdateParams,
          this.initializeResult,
        );
      case "task/brief/read":
        return assertTaskBriefReadResult(
          value,
          pending.params as TaskBriefReadParams,
          this.initializeResult,
        );
      case "task/brief/update":
        return assertTaskBriefUpdateResult(
          value,
          pending.params as TaskBriefUpdateParams,
          this.initializeResult,
        );
      case "delivery/git/preview":
        return assertGitDeliveryPreviewResult(
          value,
          pending.params as GitDeliveryPreviewParams,
          this.initializeResult,
        );
      case "delivery/git/commit":
      case "delivery/git/reconcile":
        return assertGitDeliveryCommitResult(
          value,
          pending.params as GitDeliveryCommitParams,
          this.initializeResult,
        );
      case "delivery/git/push/preview":
        return assertGitPushPreviewResult(
          value,
          pending.params as GitPushPreviewParams,
          this.initializeResult,
        );
      case "delivery/git/push":
      case "delivery/git/push/reconcile":
        return assertGitPushResult(
          value,
          pending.params as GitPushParams,
          this.initializeResult,
        );
      case "delivery/git/pull-request/preview":
        return assertGitPullRequestPreviewResult(
          value,
          pending.params as GitPullRequestPreviewParams,
          this.initializeResult,
        );
      case "delivery/git/pull-request/create":
      case "delivery/git/pull-request/reconcile":
        return assertGitPullRequestResult(
          value,
          pending.params as GitPullRequestParams,
          this.initializeResult,
        );
      case "workspace/revert/preview":
        return assertWorkspaceRevertPreviewResult(
          value,
          pending.params as WorkspaceRevertPreviewParams,
          this.initializeResult,
        );
      case "workspace/revert/apply":
      case "workspace/revert/reconcile":
        return assertWorkspaceRevertResult(
          value,
          pending.params as WorkspaceRevertParams,
          this.initializeResult,
        );
      case "product/artifact/stage":
        return assertProductArtifactStageResult(
          value,
          pending.params as ProductArtifactStageParams,
          this.initializeResult,
        );
      case "product/artifact/read":
        return assertProductArtifactPageResult(
          value,
          pending.params as ProductArtifactReadParams,
          this.initializeResult,
        );
      case "product/artifact/delete":
        return assertProductArtifactDeleteResult(
          value,
          pending.params as ProductArtifactDeleteParams,
          this.initializeResult,
        );
      case "workspace/reference/search":
        return assertWorkspaceReferenceSearchResult(
          value,
          pending.params as WorkspaceReferenceSearchParams,
          this.initializeResult,
        );
      case "workspace/reference/searchSession": {
        const params = pending.params as WorkspaceReferenceSearchSessionParams;
        return assertWorkspaceReferenceSearchResult(
          value,
          { sessionId: params.sessionId, query: params.query, kinds: params.kinds, limit: params.limit },
          this.initializeResult,
        );
      }
      case "workspace/reference/searchSession/stop":
        return assertWorkspaceReferenceSearchSessionStopResult(
          value,
          pending.params as WorkspaceReferenceSearchSessionStopParams,
          this.initializeResult,
        );
      case "workspace/file/preview":
        return assertWorkspaceFilePreviewResult(
          value,
          pending.params as WorkspaceFilePreviewParams,
          this.initializeResult,
        );
      case "workspace/file/open": {
        const params = pending.params as WorkspaceFileOpenParams;
        const capabilities = this.initializeResult?.capabilities;
        assertWorkspaceFileOpenParams(params, capabilities?.maxWorkspacePreviewLines ?? 0,
          capabilities?.maxWorkspacePreviewBytes ?? 0);
        if (!isRecord(value) || typeof value.referenceId !== "string"
          || !/^workspace-ref:[a-f0-9]{64}$/u.test(value.referenceId) || !isWorkspaceRelativePath(value.path)) {
          throw violation("client.result-invalid", "Invalid workspace file preview binding");
        }
        return assertWorkspaceFilePreviewResult(value, {
          ...params,
          referenceId: value.referenceId,
          path: value.path,
        }, this.initializeResult);
      }
      case "workspace/worktree/create":
        return assertManagedWorktreeCreateResult(
          value,
          pending.params as ManagedWorktreeCreateParams,
          this.initializeResult,
        );
      case "terminal/list":
        return assertTerminalListResult(
          value,
          pending.params as TerminalListParams,
          this.initializeResult,
        );
      case "terminal/open":
        return assertTerminalOpenResult(
          value,
          pending.params as TerminalOpenParams,
          this.initializeResult,
        );
      case "terminal/read":
        return assertTerminalReadResult(
          value,
          pending.params as TerminalReadParams,
          this.initializeResult,
        );
      case "terminal/write":
        return assertTerminalWriteResult(value, pending.params as TerminalWriteParams);
      case "terminal/resize":
        return assertTerminalResizeResult(value, pending.params as TerminalResizeParams);
      case "terminal/close":
        return assertTerminalCloseResult(value, pending.params as TerminalCloseParams);
      case "skill/catalog/search":
        return assertSkillCatalogSearchResult(
          value,
          pending.params as SkillCatalogSearchParams,
          this.initializeResult,
        );
      case "run/start": {
        const started = assertRunStartedResult(value);
        const requested = pending.params as RunStartParams;
        if (started.inputId !== normalizedInputId(requested.inputId)) {
          throw violation(
            "client.result-invalid",
            "Runtime returned a different task input identity",
          );
        }
        if (started.outcome === "ALREADY_COMMITTED") return started;
        if (this.runIds.size >= MAX_PROCESS_RUNS
          || this.runIds.has(started.runId)) {
          throw violation(
            "client.result-invalid",
            "Runtime returned a duplicate run identity or exceeded the process task bound",
          );
        }
        if (this.activeRunIds.size >= (this.initializeResult?.capabilities.maxActiveRuns ?? 0)) {
          throw violation(
            "client.result-invalid",
            "Runtime exceeded its advertised concurrent Run bound",
          );
        }
        this.runIds.add(started.runId);
        this.activeRunIds.add(started.runId);
        return started;
      }
      case "run/cancel":
      case "approval/respond":
      case "question/answer":
        return assertAcknowledgement(value);
      case "run/steer":
      case "run/followUp":
        return assertRunInputReceipt(
          value,
          (pending.params as RunTextControlParams).inputId,
        );
      case "approval/grant/list":
        return assertApprovalGrantListResult(
          value,
          pending.params as ApprovalGrantListParams,
        );
      case "approval/grant/revoke":
        return assertApprovalGrantRevokeResult(
          value,
          pending.params as ApprovalGrantRevokeParams,
        );
      case "artifact/read":
        return assertArtifactPageResult(
          value,
          pending.params as ArtifactReadParams,
          this.initializeResult,
        );
      case "workspace/diff":
        return assertWorkspaceDiffResult(
          value,
          pending.params as WorkspaceDiffParams,
          this.initializeResult,
        );
      case "runtime/shutdown":
        return assertShutdownResult(value);
    }
  }

  private discardReplayedInitialization(): void {
    let initializationId: string | undefined;
    let retained = 0;
    for (const event of this.reattachEvents) {
      if (event.type === "initialized") {
        if (!event.authoritative || event.runId.length !== 0 || event.sequence !== 1
          || (initializationId !== undefined && initializationId !== event.eventId)) {
          throw violation("client.initialized-invalid", "Replayed initialization is not one authoritative process event");
        }
        initializationId = event.eventId;
      } else {
        this.reattachEvents[retained++] = event;
      }
    }
    this.reattachEvents.length = retained;
  }

  private handleEvent(event: AppEvent): void {
    if (this.state === "ATTACHING"
      || ((this.state === "REATTACHING"
        || (this.state === "INITIALIZING" && this.initializeResponseObserved))
        && event.type !== "initialized")) {
      if (this.reattachEvents.length >= MAX_EVENT_IDENTITIES) {
        throw violation(
          "client.runtime-snapshot-capacity",
          "Live reattachment events exceeded the client bound",
        );
      }
      this.reattachEvents.push(event);
      return;
    }
    const sequenceKey = event.runId.length === 0 ? "$runtime" : event.runId;
    const sequenceIdentity = `${sequenceKey}:${String(event.sequence)}`;
    const replayedEventId = this.eventIdBySequence.get(sequenceIdentity);
    if (replayedEventId !== undefined) {
      if (replayedEventId === event.eventId) return;
      throw violation(
        "client.event-sequence-invalid",
        "Server reused an accepted event sequence with different content",
      );
    }
    const expected = (this.sequences.get(sequenceKey) ?? 0) + 1;
    if (event.sequence !== expected) {
      throw violation(
        "client.event-sequence-invalid",
        `Expected event sequence ${expected}, received ${event.sequence}`,
      );
    }
    this.rememberEventIdentity(event);
    this.sequences.set(sequenceKey, event.sequence);
    if (event.type === "initialized") {
      if (this.initializedEvent !== undefined) {
        throw violation(
          "client.initialized-duplicate",
          "Runtime emitted initialized more than once",
        );
      }
      if (!event.authoritative || event.runId.length !== 0) {
        throw violation(
          "client.initialized-invalid",
          "initialized must be authoritative and process-scoped",
        );
      }
      if (this.state !== "INITIALIZING"
        || !this.initializeResponseObserved) {
        throw violation(
          "client.initialized-order-invalid",
          "initialized must follow the successful initialize response",
        );
      }
      this.initializedEvent = event;
      this.initialized.resolve(event);
    } else {
      if (event.runId.length === 0) {
        throw violation(
          "client.run-event-unscoped",
          "Run event is missing its Runtime run identity",
        );
      }
      if (!this.activeRunIds.has(event.runId)) {
          throw violation(
            "client.run-event-unexpected",
            "Runtime event does not belong to an active Run",
        );
      }
      if (this.terminalResults.has(event.runId)) {
        throw violation(
          "client.event-after-terminal",
          "Runtime emitted an event after the authoritative task-final",
        );
      }
      const values = this.terminalValues.get(event.runId)
        ?? new RunValueProjection();
      this.terminalValues.set(event.runId, values);
      values.accept(event);
      if (event.type === "run/completed" || event.type === "run/failed") {
        if (!event.authoritative) {
          throw violation(
            "client.terminal-not-authoritative",
            "Task-final event is not authoritative",
          );
        }
        const terminal = values.finish(event);
        this.terminalResults.set(event.runId, terminal);
        this.terminalWaiters.get(event.runId)?.resolve(terminal);
        this.activeRunIds.delete(event.runId);
        this.sequences.delete(event.runId);
      }
    }
    this.notifyEventListeners(event);
  }

  private rememberEventIdentity(event: AppEvent): void {
    if (this.eventIds.has(event.eventId)) {
      throw violation(
        "client.event-identity-invalid",
        "Server reused an event identity at a different sequence",
      );
    }
    const scope = event.runId.length === 0 ? "$runtime" : event.runId;
    const sequenceIdentity = `${scope}:${String(event.sequence)}`;
    if (this.eventIdBySequence.has(sequenceIdentity)) {
      throw violation(
        "client.event-sequence-invalid",
        "Server reused an accepted event sequence with different content",
      );
    }
    // The identity bound is a replay/deduplication window, not a lifetime Run
    // event limit. Long streamed responses can legitimately exceed it. Keep
    // the newest accepted identities; a replay older than this window still
    // fails closed on the monotonic sequence check below.
    if (this.eventIds.size >= MAX_EVENT_IDENTITIES) {
      const oldest = this.eventIdBySequence.entries().next().value;
      if (oldest === undefined) {
        throw violation(
          "client.event-capacity",
          "Event replay identity indexes are inconsistent",
        );
      }
      this.eventIdBySequence.delete(oldest[0]);
      this.eventIds.delete(oldest[1]);
    }
    this.eventIds.add(event.eventId);
    this.eventIdBySequence.set(sequenceIdentity, event.eventId);
  }

  private assertRequestState(method: AppProtocolMethod): void {
    const valid = method === "runtime/attach"
      ? this.state === "ATTACHING"
      : method === "initialize"
        ? this.state === "INITIALIZING" || this.state === "ATTACHING"
        : method === "runtime/list" || method === "runtime/snapshot"
          ? this.state === "REATTACHING"
          : method === "runtime/shutdown"
            ? this.state === "SHUTTING_DOWN"
            : this.state === "READY";
    if (!valid) {
      throw violation(
        "client.invalid-state",
        `${method} is invalid in state ${this.state}`,
      );
    }
  }

  private applyRuntimeSnapshot(snapshot: RuntimeSnapshotResult): void {
    if (snapshot.lifecycle === "IDLE") {
      throw violation(
        "client.runtime-snapshot-conflict",
        "Runtime catalog returned an idle Run snapshot",
      );
    }
    if (this.runIds.size >= MAX_PROCESS_RUNS || this.runIds.has(snapshot.runId)) {
      throw violation(
        "client.result-invalid",
        "Runtime snapshot returned a duplicate Run identity",
      );
    }
    this.runIds.add(snapshot.runId);
    this.activeRunIds.add(snapshot.runId);
    for (const event of snapshot.events) {
      this.rememberEventIdentity(event);
      this.applyAttachedRunEvent(event);
    }
    if (this.activeRunIds.has(snapshot.runId)) {
      this.sequences.set(snapshot.runId, snapshot.snapshotSequence);
    }
  }

  private applyAttachedRunEvent(event: AppEvent): void {
    if (!this.activeRunIds.has(event.runId)) {
      throw violation(
        "client.run-event-unexpected",
        "Runtime snapshot event does not belong to its active Run",
      );
    }
    if (this.terminalResults.has(event.runId)) {
      throw violation(
        "client.event-after-terminal",
        "Runtime snapshot emitted an event after the authoritative task-final",
      );
    }
    const values = this.terminalValues.get(event.runId) ?? new RunValueProjection();
    this.terminalValues.set(event.runId, values);
    values.accept(event);
    if (event.type === "run/completed" || event.type === "run/failed") {
      if (!event.authoritative) {
        throw violation(
          "client.terminal-not-authoritative",
          "Task-final snapshot event is not authoritative",
        );
      }
      const terminal = values.finish(event);
      this.terminalResults.set(event.runId, terminal);
      this.terminalWaiters.get(event.runId)?.resolve(terminal);
      this.activeRunIds.delete(event.runId);
      this.sequences.delete(event.runId);
    }
    this.notifyEventListeners(event);
  }

  private ensureTerminalWaiter(
    runId: string,
  ): Deferred<TerminalRunEventProjector> {
    if (!isNonEmptyString(runId)) {
      throw new TypeError("runId must not be empty");
    }
    let waiter = this.terminalWaiters.get(runId);
    if (waiter === undefined) {
      waiter = deferred<TerminalRunEventProjector>();
      void waiter.promise.catch(() => undefined);
      this.terminalWaiters.set(runId, waiter);
    }
    return waiter;
  }

  private notifyEventListeners(event: AppEvent): void {
    for (const [listener, subscription] of this.listeners) {
      if (this.listeners.get(listener) !== subscription) continue;
      try {
        const result: unknown = listener(event);
        if (result !== undefined) {
          void Promise.resolve(result).catch(cause => this.notifyDiagnostic("App event listener failed", cause));
        }
      } catch (cause) {
        this.notifyDiagnostic("App event listener failed", cause);
      }
    }
  }

  private notifyDiagnostic(message: string, cause?: unknown): void {
    try {
      const result: unknown = this.options.onDiagnostic?.(message, cause);
      if (result !== undefined) void Promise.resolve(result).catch(() => undefined);
    } catch {
      // Diagnostic notifications cannot replace protocol results or prevent cleanup.
    }
  }

  private failStartup(cause: unknown): void {
    // Closing can interrupt initialization or attachment. The transport still owns the exit.
    if (this.state === "CLOSING" && (cause instanceof AppRequestNotSent || cause instanceof AppTransportClosed)) return;
    this.fail(cause);
  }

  private fail(cause: unknown): void {
    if (this.state === "FAILED" || this.state === "CLOSED") {
      return;
    }
    this.state = "FAILED";
    const failure = cause instanceof Error
      ? cause
      : new AppProtocolViolation(
        "client.failure",
        "App client failed with a non-Error cause",
      );
    this.rejectQueuedWrites();
    for (const pending of this.pending.values()) {
      pending.reject(failure);
    }
    this.pending.clear();
    this.initialized.reject(failure);
    for (const waiter of this.terminalWaiters.values()) {
      waiter.reject(failure);
    }
    this.completion.reject(failure);
    this.notifyDiagnostic("App protocol client failed", failure);
    void this.close().catch((closeFailure: unknown) => {
      if (closeFailure !== cause) this.notifyDiagnostic("App transport close failed", closeFailure);
    });
  }

  private finishClosed(): void {
    if (this.state === "CLOSED") {
      return;
    }
    const wasFailed = this.state === "FAILED";
    if (!wasFailed) {
      this.state = "CLOSED";
      const failure = new AppTransportClosed("App client is closed");
      this.initialized.reject(failure);
      for (const pending of this.pending.values()) {
        pending.reject(failure);
      }
      this.pending.clear();
      for (const [runId, waiter] of this.terminalWaiters) {
        if (!this.terminalResults.has(runId)) {
          waiter.reject(failure);
        }
      }
      this.completion.resolve();
    }
  }
}

class RunValueProjection {
  private readonly assistant = new FinalValueProjection("assistant");
  private readonly structured = new FinalValueProjection("structured");

  accept(event: AppEvent): void {
    if (event.type === "assistant/final-chunk") {
      this.assistant.append(event.data);
    } else if (event.type === "assistant/final") {
      this.assistant.mark(event.data);
    } else if (event.type === "structured/final-chunk") {
      this.structured.append(event.data);
    } else if (event.type === "structured/final") {
      this.structured.mark(event.data);
    }
  }

  finish(event: AppEvent): TerminalRunEventProjector {
    const finalTextSha256 = optionalString(event.data, "finalTextSha256");
    const finalTextCharacters = optionalInteger(
      event.data,
      "finalTextCharacters",
    );
    const finalTextChunks = optionalInteger(event.data, "finalTextChunks");
    const finalText = this.assistant.valueIfComplete();
    if (finalTextSha256 !== undefined
      || finalTextCharacters !== undefined
      || finalTextChunks !== undefined) {
      const marker = this.assistant.markerOrThrow();
      if (marker.sha256 !== finalTextSha256
        || marker.characters !== finalTextCharacters
        || marker.chunks !== finalTextChunks) {
        throw violation(
          "client.final-evidence-mismatch",
          "Task-final evidence does not match assistant/final",
        );
      }
    } else if (this.assistant.started()) {
      throw violation(
        "client.final-marker-missing",
        "Task-final arrived before assistant/final",
      );
    }
    if (this.structured.started() && !this.structured.complete()) {
      throw violation(
        "client.structured-marker-missing",
        "Task-final arrived before structured/final",
      );
    }
    const structuredOutput = this.structured.valueIfComplete();
    const usage = optionalTerminalUsage(event.data);
    return {
      event,
      ...(finalText === undefined ? {} : { finalText }),
      ...(structuredOutput === undefined ? {} : { structuredOutput }),
      ...(usage === undefined ? {} : { usage }),
    };
  }
}

interface FinalMarker {
  readonly characters: number;
  readonly chunks: number;
  readonly sha256: string;
}

class FinalValueProjection {
  private readonly kind: string;
  private readonly chunks: string[] = [];
  private characters = 0;
  private marker: FinalMarker | undefined;

  constructor(kind: string) {
    this.kind = kind;
  }

  append(data: Readonly<Record<string, unknown>>): void {
    if (this.marker !== undefined) {
      throw violation(
        "client.final-chunk-after-marker",
        `${this.kind} chunk followed its authoritative marker`,
      );
    }
    const index = requiredInteger(data, "index");
    const text = requiredString(data, "text");
    if (index !== this.chunks.length) {
      throw violation(
        "client.final-chunk-order",
        `${this.kind} chunk index is not contiguous`,
      );
    }
    this.chunks.push(text);
    this.characters += text.length;
    if (this.characters > MAX_FINAL_VALUE_CHARACTERS) {
      throw violation(
        "client.final-value-capacity",
        `${this.kind} final value exceeds the 64 Mi character bound`,
      );
    }
  }

  mark(data: Readonly<Record<string, unknown>>): void {
    if (this.marker !== undefined) {
      throw violation(
        "client.final-marker-duplicate",
        `${this.kind} marker was emitted twice`,
      );
    }
    const marker: FinalMarker = {
      characters: requiredInteger(data, "characters"),
      chunks: requiredInteger(data, "chunks"),
      sha256: requiredString(data, "sha256"),
    };
    const digest = exactTextSha256(this.chunks.join(""));
    if (marker.characters !== this.characters
      || marker.chunks !== this.chunks.length
      || marker.sha256 !== digest) {
      throw violation(
        "client.final-digest-invalid",
        `${this.kind} marker does not match its lossless chunks`,
      );
    }
    this.marker = marker;
  }

  started(): boolean {
    return this.chunks.length > 0 || this.marker !== undefined;
  }

  complete(): boolean {
    return this.marker !== undefined;
  }

  markerOrThrow(): FinalMarker {
    if (this.marker === undefined) {
      throw violation(
        "client.final-marker-missing",
        `${this.kind} authoritative marker is missing`,
      );
    }
    return this.marker;
  }

  valueIfComplete(): string | undefined {
    return this.marker === undefined ? undefined : this.chunks.join("");
  }
}

function assertInitializeResult(value: unknown): asserts value is InitializeResult {
  if (isRecord(value) && isRecord(value.capabilities)
    && !hasExactKeys(value.capabilities, COMPLETE_RUNTIME_CAPABILITY_KEYS)) {
    const actual = new Set(Object.keys(value.capabilities));
    const missing = COMPLETE_RUNTIME_CAPABILITY_KEYS.filter((key) => !actual.has(key));
    const expected = new Set<string>(COMPLETE_RUNTIME_CAPABILITY_KEYS);
    const unknown = Object.keys(value.capabilities).filter((key) => !expected.has(key));
    throw violation(
      "client.result-invalid",
      `initialize capability fields differ (missing: ${missing.join(",") || "none"}; unknown: ${unknown.join(",") || "none"})`,
    );
  }
  if (!isRecord(value)
    || !hasExactKeys(value, [
      "protocolVersion",
      "runtimeVersion",
      "lifecycle",
      "negotiated",
      "capabilities",
      "productHost",
      "retainedRunIds",
    ])
    || !isBoundedText(value.protocolVersion, 32)
    || !isBoundedText(value.runtimeVersion, 128)
    || value.lifecycle !== "multi-task-process"
    || !isRecord(value.negotiated)
    || !isClientCapabilities(value.negotiated, true)
    || !isRecord(value.capabilities)
    || !hasExactKeys(value.capabilities, COMPLETE_RUNTIME_CAPABILITY_KEYS)
    || !isClientCapabilities(value.capabilities, false)
    || typeof value.capabilities.planRuns !== "boolean"
    || typeof value.capabilities.projectCatalog !== "boolean"
    || typeof value.capabilities.sessionList !== "boolean"
    || typeof value.capabilities.sessionRename !== "boolean"
    || typeof value.capabilities.sessionArchive !== "boolean"
    || typeof value.capabilities.sessionDelete !== "boolean"
    || typeof value.capabilities.sessionLineage !== "boolean"
    || typeof value.capabilities.sessionFork !== "boolean"
    || typeof value.capabilities.sessionModelProfileFork !== "boolean"
    || typeof value.capabilities.sessionHistoricalFork !== "boolean"
    || typeof value.capabilities.sessionRecovery !== "boolean"
    || typeof value.capabilities.deliveryRecovery !== "boolean"
    || typeof value.capabilities.sessionTranscript !== "boolean"
    || typeof value.capabilities.sessionInputs !== "boolean"
    || typeof value.capabilities.sessionRunEvidence !== "boolean"
    || typeof value.capabilities.productState !== "boolean"
    || typeof value.capabilities.taskBrief !== "boolean"
    || typeof value.capabilities.gitDelivery !== "boolean"
    || typeof value.capabilities.workspaceChangeRevert !== "boolean"
    || typeof value.capabilities.productArtifacts !== "boolean"
    || typeof value.capabilities.workspaceReferences !== "boolean"
    || typeof value.capabilities.workspaceFilePreview !== "boolean"
    || typeof value.capabilities.agentSkills !== "boolean"
    || typeof value.capabilities.providerStatus !== "boolean"
    || typeof value.capabilities.managedWorktrees !== "boolean"
    || typeof value.capabilities.interactiveTerminals !== "boolean"
    || typeof value.capabilities.steer !== "boolean"
    || typeof value.capabilities.followUp !== "boolean"
    || typeof value.capabilities.parallelRuns !== "boolean"
    || value.capabilities.maxFrameBytes !== MAX_APP_FRAME_BYTES
    || !isIntegerInRange(
      value.capabilities.maxArtifactPageBytes,
      1,
      65_536,
    )
    || !isIntegerInRange(value.capabilities.maxDiffEntries, 1, 256)
    || !isIntegerInRange(value.capabilities.maxProjectListEntries, 1, 32)
    || !isIntegerInRange(value.capabilities.maxProjectSessionEntries, 1, 12)
    || !isIntegerInRange(
      value.capabilities.maxSessionListEntries,
      1,
      100,
    )
    || !isIntegerInRange(
      value.capabilities.maxWorkspacePreviewBytes,
      1,
      262_144,
    )
    || !isIntegerInRange(
      value.capabilities.maxWorkspacePreviewLines,
      1,
      1_000,
    )
    || !isIntegerInRange(
      value.capabilities.maxGitDeliveryFiles,
      1,
      256,
    )
    || !isIntegerInRange(
      value.capabilities.maxSessionLineageEntries,
      1,
      512,
    )
    || !isIntegerInRange(
      value.capabilities.maxSessionTranscriptItems,
      1,
      512,
    )
    || !isIntegerInRange(
      value.capabilities.maxSessionRunEvidenceItems,
      1,
      128,
    )
    || !isIntegerInRange(
      value.capabilities.maxProductArtifactBytes,
      1,
      16 * 1_024 * 1_024,
    )
    || !isIntegerInRange(
      value.capabilities.maxProductArtifactChunkBytes,
      1,
      256 * 1_024,
    )
    || !isIntegerInRange(
      value.capabilities.maxProductArtifactPageBytes,
      1,
      64 * 1_024,
    )
    || !isIntegerInRange(
      value.capabilities.maxProductArtifactContextBytes,
      1,
      2 * 1_024 * 1_024,
    )
    || !isIntegerInRange(
      value.capabilities.maxWorkspaceReferenceResults,
      1,
      100,
    )
    || !isIntegerInRange(value.capabilities.maxSkillResults, 1, 100)
    || !isIntegerInRange(value.capabilities.maxActiveSkills, 1, 8)
    || !isIntegerInRange(
      value.capabilities.maxSkillContextBytes,
      1,
      2 * 1_024 * 1_024,
    )
    || !isIntegerInRange(value.capabilities.maxActiveRuns, 1, 8)
    || value.capabilities.maxProcessRuns !== 256
    || value.capabilities.parallelRuns !== (value.capabilities.maxActiveRuns > 1)
    || value.capabilities.maxTerminalSessions !== 4
    || value.capabilities.maxTerminalReadCharacters !== 65_536
    || value.capabilities.maxTerminalWriteCharacters !== 65_536
    || value.capabilities.maxTerminalRetainedCharacters !== 1_048_576
    || !isProductHostInfo(value.productHost)
    || !Array.isArray(value.retainedRunIds)
    || value.retainedRunIds.length > MAX_PROCESS_RUNS
    || value.retainedRunIds.some((id) => !isBoundedText(id, 160))
    || new Set(value.retainedRunIds).size !== value.retainedRunIds.length) {
    throw violation(
      "client.result-invalid",
      "initialize returned an invalid result",
    );
  }
}

function assertRuntimeListResult(
  value: unknown,
  initialized: InitializeResult | undefined,
): RuntimeListResult {
  const maximum = initialized?.capabilities.maxProcessRuns;
  if (!isRecord(value) || !hasExactKeys(value, ["runs"])
    || !Array.isArray(value.runs) || maximum === undefined || value.runs.length > maximum) {
    throw violation("client.result-invalid", "runtime/list returned an invalid Run catalog");
  }
  const runIds = new Set<string>();
  const sessionIds = new Set<string>();
  let active = 0;
  for (const run of value.runs) {
    if (!isRecord(run) || !hasExactKeys(run, ["sessionId", "runId", "lifecycle"])
      || typeof run.sessionId !== "string" || run.sessionId.length > 160
      || run.sessionId !== run.sessionId.trim()
      || !isBoundedText(run.runId, 160)
      || (run.lifecycle !== "RUNNING" && run.lifecycle !== "TERMINAL")
      || runIds.has(run.runId)
      || (run.lifecycle === "RUNNING" && run.sessionId.length > 0 && sessionIds.has(run.sessionId))) {
      throw violation("client.result-invalid", "runtime/list returned inconsistent Run identities");
    }
    runIds.add(run.runId);
    if (run.lifecycle === "RUNNING" && run.sessionId.length > 0) sessionIds.add(run.sessionId);
    if (run.lifecycle === "RUNNING" && ++active > (initialized?.capabilities.maxActiveRuns ?? 0)) {
      throw violation("client.result-invalid", "runtime/list exceeded its advertised active Run bound");
    }
  }
  return value as unknown as RuntimeListResult;
}

function assertRuntimeSnapshotResult(
  value: unknown,
  requested: RuntimeSnapshotParams,
): RuntimeSnapshotResult {
  if (!isRecord(value)
    || !hasExactKeys(value, [
      "lifecycle",
      "sessionId",
      "runId",
      "snapshotSequence",
      "cursor",
      "events",
      "nextCursor",
      "totalEvents",
      "complete",
    ])
    || (value.lifecycle !== "IDLE"
      && value.lifecycle !== "RUNNING"
      && value.lifecycle !== "TERMINAL")
    || typeof value.sessionId !== "string"
    || value.sessionId.length > 160
    || value.sessionId !== value.sessionId.trim()
    || typeof value.runId !== "string"
    || value.runId.length > 160
    || value.runId !== value.runId.trim()
    || value.runId !== requested.runId
    || !Number.isSafeInteger(value.snapshotSequence)
    || (value.snapshotSequence as number) < 0
    || (requested.snapshotSequence !== 0
      && value.snapshotSequence !== requested.snapshotSequence)
    || value.cursor !== requested.cursor
    || !Array.isArray(value.events)
    || value.events.length > requested.maxEvents
    || !Number.isSafeInteger(value.nextCursor)
    || !Number.isSafeInteger(value.totalEvents)
    || (value.totalEvents as number) < 0
    || typeof value.complete !== "boolean") {
    throw violation(
      "client.result-invalid",
      "runtime/snapshot returned an invalid bounded page",
    );
  }
  const cursor = value.cursor as number;
  const totalEvents = value.totalEvents as number;
  const nextCursor = value.nextCursor as number;
  const snapshotSequence = value.snapshotSequence as number;
  const events = value.events.map(assertAppEvent);
  const expectedNext = cursor + events.length;
  if (cursor < 0 || cursor > totalEvents || expectedNext > totalEvents
    || (nextCursor !== -1 && nextCursor !== expectedNext)
    || ((expectedNext < totalEvents) !== (nextCursor >= 0))) {
    throw violation(
      "client.result-invalid",
      "runtime/snapshot returned inconsistent pagination",
    );
  }
  if (value.lifecycle === "IDLE") {
    if (value.sessionId !== "" || value.runId !== "" || snapshotSequence !== 0
      || totalEvents !== 0 || events.length !== 0 || value.complete !== true) {
      throw violation(
        "client.result-invalid",
        "runtime/snapshot returned inconsistent idle state",
      );
    }
  } else if (value.runId.length === 0) {
    throw violation(
      "client.result-invalid",
      "runtime/snapshot omitted the active Run identity",
    );
  }
  let previousSequence = 0;
  const identities = new Set<string>();
  for (const event of events) {
    if (event.runId !== value.runId || event.type === "initialized"
      || event.sequence <= previousSequence || event.sequence > snapshotSequence
      || identities.has(event.eventId)) {
      throw violation(
        "client.result-invalid",
        "runtime/snapshot event causality is inconsistent",
      );
    }
    identities.add(event.eventId);
    previousSequence = event.sequence;
  }
  return value as unknown as RuntimeSnapshotResult;
}

function isProductHostInfo(value: unknown): boolean {
  if (!isRecord(value)
    || !hasExactKeys(value, [
      "available",
      "workspaceName",
      "workspacePath",
      "repository",
      "repositoryRoot",
      "branch",
      "dirtyKnown",
      "dirty",
      "provider",
      "model",
      "reasoningEffort",
      "defaultModelProfileId",
      "modelProfiles",
    ])
    || typeof value.available !== "boolean"
    || typeof value.repository !== "boolean"
    || typeof value.dirtyKnown !== "boolean"
    || typeof value.dirty !== "boolean"
    || !isBoundedDisplayText(value.workspaceName, 512, !value.available)
    || !isBoundedDisplayText(value.workspacePath, 8_192, !value.available)
    || !isBoundedDisplayText(value.repositoryRoot, 8_192, !value.repository)
    || !isBoundedDisplayText(value.branch, 512, true)
    || !isBoundedDisplayText(value.provider, 64, !value.available)
    || !isBoundedDisplayText(value.model, 256, !value.available)
    || !isBoundedDisplayText(value.reasoningEffort, 64, true)
    || (value.defaultModelProfileId !== "" && !isBoundedText(value.defaultModelProfileId, 160))
    || !Array.isArray(value.modelProfiles)
    || value.modelProfiles.length > MAX_MODEL_PROFILES
    || value.modelProfiles.some((option) => !isRecord(option)
      || !hasExactKeys(option, [
        "profileId",
        "provider",
        "model",
        "reasoningEffort",
        "maxOutputTokens",
        "capabilities",
        "pricing",
      ])
      || !isBoundedText(option.profileId, 160)
      || !isBoundedDisplayText(option.provider, 64, false)
      || !isBoundedDisplayText(option.model, 256, false)
      || !isBoundedDisplayText(option.reasoningEffort, 64, true)
      || !isIntegerInRange(option.maxOutputTokens, 1, 1_000_000)
      || !isProductModelCapabilities(option.capabilities)
      || !isProductModelPricing(option.pricing))) return false;
  const profileIds = new Set(value.modelProfiles.map((option) => option.profileId));
  if (profileIds.size !== value.modelProfiles.length) return false;
  if (!value.available) {
    return value.workspaceName.length === 0
      && value.workspacePath.length === 0
      && !value.repository
      && value.repositoryRoot.length === 0
      && value.branch.length === 0
      && !value.dirtyKnown
      && !value.dirty
      && value.provider.length === 0
      && value.model.length === 0
      && value.reasoningEffort.length === 0
      && value.defaultModelProfileId.length === 0
      && value.modelProfiles.length === 0;
  }
  return (value.repository || value.repositoryRoot.length === 0)
    && (value.dirtyKnown || !value.dirty)
    && value.modelProfiles.length > 0
    && profileIds.has(value.defaultModelProfileId);
}

function isProductModelCapabilities(value: unknown): boolean {
  if (!isRecord(value)
    || !hasExactKeys(value, ["contextWindowTokens", "contextWindowMode", "promptCacheMode", "inputModalities"])
    || !isIntegerInRange(value.contextWindowTokens, 0, 100_000_000)
    || typeof value.contextWindowMode !== "string"
    || !["UNKNOWN", "SHARED", "INDEPENDENT"].includes(value.contextWindowMode)
    || typeof value.promptCacheMode !== "string"
    || ![
      "UNKNOWN",
      "NONE",
      "AUTOMATIC_PREFIX",
      "EXPLICIT_BREAKPOINTS",
      "KEYED_PREFIX",
    ].includes(value.promptCacheMode)
    || !Array.isArray(value.inputModalities)
    || value.inputModalities.length < 1
    || value.inputModalities.length > 2
    || value.inputModalities.some((item) => typeof item !== "string" || !["TEXT", "IMAGE"].includes(item))
    || new Set(value.inputModalities).size !== value.inputModalities.length
    || !value.inputModalities.includes("TEXT")) return false;
  return (value.contextWindowTokens === 0) === (value.contextWindowMode === "UNKNOWN");
}

function isProductModelPricing(value: unknown): boolean {
  if (!isRecord(value)
    || !hasExactKeys(value, [
      "available",
      "currency",
      "inputPerMillion",
      "cacheReadPerMillion",
      "cacheWritePerMillion",
      "outputPerMillion",
      "catalogRevision",
      "source",
      "rateMode",
    ])
    || typeof value.available !== "boolean"
    || !isBoundedDisplayText(value.currency, 8, true)
    || !isOptionalCanonicalDecimal(value.inputPerMillion)
    || !isOptionalCanonicalDecimal(value.cacheReadPerMillion)
    || !isOptionalCanonicalDecimal(value.cacheWritePerMillion)
    || !isOptionalCanonicalDecimal(value.outputPerMillion)
    || !isBoundedDisplayText(value.catalogRevision, 96, true)
    || !isBoundedDisplayText(value.source, 2_048, true)
    || typeof value.rateMode !== "string"
    || !["UNKNOWN", "FIXED", "SCHEDULED_MAXIMUM"].includes(value.rateMode)) return false;
  if (!value.available) {
    return value.currency.length === 0
      && value.inputPerMillion.length === 0
      && value.cacheReadPerMillion.length === 0
      && value.cacheWritePerMillion.length === 0
      && value.outputPerMillion.length === 0
      && value.catalogRevision.length === 0
      && value.source.length === 0
      && value.rateMode === "UNKNOWN";
  }
  if (value.currency.length === 0
    || value.inputPerMillion.length === 0
    || value.cacheReadPerMillion.length === 0
    || value.cacheWritePerMillion.length === 0
    || value.outputPerMillion.length === 0
    || value.catalogRevision.length === 0
    || value.rateMode === "UNKNOWN") return false;
  try {
    const source = new URL(value.source);
    return source.protocol === "https:" && source.hostname.length > 0;
  } catch {
    return false;
  }
}

function isOptionalCanonicalDecimal(value: unknown): value is string {
  return value === "" || (typeof value === "string"
    && value.length <= 64
    && /^(?:0|[1-9][0-9]*)(?:\.[0-9]+)?$/.test(value));
}

function isSessionTitle(value: unknown): value is string {
  // Persisted titles follow Java String.trim(), which preserves Unicode space separators.
  return isCanonicalText(value, 160)
    && !containsUnsafeDisplayCharacters(value)
    && !/[\n\t]/u.test(value);
}

function assertSessionListResult(
  value: unknown,
  params: SessionListParams,
  initialized: InitializeResult | undefined,
): SessionListResult {
  const maximum = initialized?.capabilities.maxSessionListEntries;
  if (initialized?.capabilities.sessionList !== true
    || maximum === undefined
    || !isIntegerInRange(params.limit, 1, maximum)
    || !isRecord(value)
    || !hasExactKeys(value, ["sessions", "nextCursor", "totalSessions"])
    || !Array.isArray(value.sessions)
    || value.sessions.length > params.limit
    || value.sessions.length > maximum
    || typeof value.nextCursor !== "string"
    || value.nextCursor.length > 512
    || (value.nextCursor.length > 0 && !/^[A-Za-z0-9_-]+$/.test(value.nextCursor))
    || !isIntegerInRange(value.totalSessions, value.sessions.length, 20_000)
    || (value.sessions.length === 0 && value.nextCursor.length > 0)) {
    throw violation(
      "client.result-invalid",
      "session/list returned an invalid bounded result",
    );
  }
  const identities = new Set<string>();
  let previous: string | undefined;
  let previousIdentity = "";
  for (const session of value.sessions) {
    if (!isRecord(session)
      || !hasExactKeys(session, [
        "sessionId",
        "title",
        "updatedAt",
        "messageCount",
        "provider",
        "model",
        "reasoningEffort",
        "maxOutputTokens",
        "completion",
        "continuation",
        "forkedFromSessionId",
        "forkedFromVersion",
        "taskOutcome",
        "executionEnvironment",
      ])
      || !isBoundedText(session.sessionId, 160)
      || !isSessionTitle(session.title)
      || !isIsoInstant(session.updatedAt)
      || !isIntegerInRange(session.messageCount, 1, Number.MAX_SAFE_INTEGER)
      || !isBoundedDisplayText(session.provider, 64, false)
      || !isBoundedDisplayText(session.model, 256, false)
      || !isBoundedDisplayText(session.reasoningEffort, 64, true)
      || !isIntegerInRange(session.maxOutputTokens, 1, 1_000_000)
      || (session.completion !== "COMPLETED"
        && session.completion !== "INCOMPLETE")
      || (session.continuation !== "NORMAL"
        && session.continuation !== "RECOVERY"
        && session.continuation !== "RECOVERY_REQUIRED")
      || ((session.completion === "COMPLETED")
        !== (session.continuation === "NORMAL"))
      || typeof session.forkedFromSessionId !== "string"
      || session.forkedFromSessionId.length > 160
      || (session.forkedFromSessionId.length === 0
        ? session.forkedFromVersion !== 0
        : session.forkedFromSessionId === session.sessionId
          || !isIntegerInRange(
            session.forkedFromVersion,
            1,
            session.messageCount,
          ))
      || !isSessionTaskProjection(session)
      || (session.executionEnvironment !== "LOCAL" && session.executionEnvironment !== "WORKTREE")
      || identities.has(session.sessionId)) {
      throw violation(
        "client.result-invalid",
        "session/list returned an invalid session summary",
      );
    }
    const updated = session.updatedAt;
    const order = previous === undefined ? -1 : compareIsoInstants(updated, previous);
    if (order > 0 || (order === 0 && session.sessionId <= previousIdentity)) {
      throw violation(
        "client.result-invalid",
        "session/list result is not newest-first",
      );
    }
    previous = updated;
    previousIdentity = session.sessionId;
    identities.add(session.sessionId);
  }
  return value as unknown as SessionListResult;
}

function assertProjectListResult(
  value: unknown,
  params: ProjectListParams,
  initialized: InitializeResult | undefined,
): ProjectListResult {
  const projectMaximum = initialized?.capabilities.maxProjectListEntries;
  const sessionMaximum = initialized?.capabilities.maxProjectSessionEntries;
  if (initialized?.capabilities.projectCatalog !== true
    || projectMaximum === undefined
    || sessionMaximum === undefined
    || !isRecord(value)
    || !hasExactKeys(value, ["projects"])
    || !Array.isArray(value.projects)
    || value.projects.length > params.projectLimit
    || value.projects.length > projectMaximum) {
    throw violation("client.result-invalid", "project/list returned an invalid bounded result");
  }
  const workspaces = new Set<string>();
  const sessions = new Set<string>();
  let previousInactive: string | undefined;
  for (let index = 0; index < value.projects.length; index++) {
    const project = value.projects[index];
    if (!isRecord(project)
      || !hasExactKeys(project, ["workspacePath", "name", "updatedAt", "sessions"])
      || !isBoundedDisplayText(project.workspacePath, 4_096, false)
      || !isBoundedDisplayText(project.name, 256, false)
      || !isIsoInstant(project.updatedAt)
      || !Array.isArray(project.sessions)
      || project.sessions.length > params.sessionLimit
      || project.sessions.length > sessionMaximum
      || workspaces.has(project.workspacePath)) {
      throw violation("client.result-invalid", "project/list returned an invalid project summary");
    }
    assertSessionListResult(
      { sessions: project.sessions, nextCursor: "", totalSessions: project.sessions.length },
      { limit: params.sessionLimit, archived: false, cursor: "" },
      initialized,
    );
    const updated = project.updatedAt;
    if (project.sessions.length > 0
      && project.updatedAt !== (project.sessions[0] as { updatedAt: string }).updatedAt) {
      throw violation("client.result-invalid", "project/list project freshness does not match its newest task");
    }
    if (index > 0 && previousInactive !== undefined
      && compareIsoInstants(updated, previousInactive) > 0) {
      throw violation("client.result-invalid", "project/list inactive projects are not newest-first");
    }
    if (index > 0) previousInactive = updated;
    for (const session of project.sessions as readonly { sessionId: string }[]) {
      if (sessions.has(session.sessionId)) {
        throw violation("client.result-invalid", "project/list repeated a task across projects");
      }
      sessions.add(session.sessionId);
    }
    workspaces.add(project.workspacePath);
  }
  if (value.projects.length > 0
    && initialized?.productHost.available === true
    && (value.projects[0] as { workspacePath: string }).workspacePath !== initialized.productHost.workspacePath) {
    throw violation("client.result-invalid", "project/list did not return the current project first");
  }
  return value as unknown as ProjectListResult;
}

function assertProviderStatusResult(
  value: unknown,
  initialized: InitializeResult | undefined,
): ProviderStatusResult {
  if (initialized?.capabilities.providerStatus !== true
    || !isRecord(value)
    || !hasExactKeys(value, ["provider", "model", "status", "checkedAt"])
    || !isBoundedDisplayText(value.provider, 64, false)
    || !isBoundedDisplayText(value.model, 256, false)
    || (value.status !== "READY"
      && value.status !== "UNAUTHENTICATED"
      && value.status !== "PERMISSION_DENIED"
      && value.status !== "MODEL_UNAVAILABLE"
      && value.status !== "PROVIDER_UNAVAILABLE"
      && value.status !== "UNREACHABLE"
      && value.status !== "INVALID_RESPONSE")
    || !isIsoInstant(value.checkedAt)
    || value.provider !== initialized.productHost.provider
    || value.model !== initialized.productHost.model) {
    throw violation(
      "client.result-invalid",
      "provider/status returned an invalid Java-authoritative result",
    );
  }
  return value as unknown as ProviderStatusResult;
}

function assertProjectTaskSearchResult(
  value: unknown,
  params: ProjectTaskSearchParams,
  initialized: InitializeResult | undefined,
): ProjectTaskSearchResult {
  const maximum = initialized?.capabilities.maxSessionListEntries;
  if (initialized?.capabilities.projectCatalog !== true
    || maximum === undefined
    || !isRecord(value)
    || !hasExactKeys(value, ["matches", "totalMatches", "truncated"])
    || !Array.isArray(value.matches)
    || value.matches.length > params.limit
    || value.matches.length > maximum
    || !isIntegerInRange(value.totalMatches, value.matches.length, 20_000)
    || typeof value.truncated !== "boolean"
    || value.truncated !== (value.totalMatches > value.matches.length)) {
    throw violation("client.result-invalid", "project/taskSearch returned an invalid bounded result");
  }
  const identities = new Set<string>();
  const sessions: unknown[] = [];
  for (const candidate of value.matches) {
    if (!isRecord(candidate)
      || !hasExactKeys(candidate, ["workspacePath", "projectName", "session"])
      || !isBoundedDisplayText(candidate.workspacePath, 4_096, false)
      || (params.workspacePath !== undefined && candidate.workspacePath !== params.workspacePath)
      || !isBoundedDisplayText(candidate.projectName, 256, false)
      || !isRecord(candidate.session)
      || typeof candidate.session.sessionId !== "string") {
      throw violation("client.result-invalid", "project/taskSearch returned an invalid task match");
    }
    const identity = `${candidate.workspacePath}\n${candidate.session.sessionId}`;
    if (identities.has(identity)) {
      throw violation("client.result-invalid", "project/taskSearch repeated a task identity");
    }
    identities.add(identity);
    sessions.push(candidate.session);
  }
  assertSessionListResult(
    { sessions, nextCursor: "", totalSessions: sessions.length },
    { limit: params.limit, archived: params.archived, cursor: "" },
    initialized,
  );
  return value as unknown as ProjectTaskSearchResult;
}

function assertSessionRenameResult(
  value: unknown,
  params: SessionRenameParams,
  initialized: InitializeResult | undefined,
): SessionRenameResult {
  if (initialized?.capabilities.sessionRename !== true
    || !isRecord(value)
    || !hasExactKeys(value, ["renamed", "sessionId", "title"])
    || typeof value.renamed !== "boolean"
    || value.sessionId !== params.sessionId
    || (value.renamed
      ? !isSessionTitle(value.title)
      : value.title !== "")) {
    throw violation(
      "client.result-invalid",
      "session/rename returned an invalid or mismatched result",
    );
  }
  return value as unknown as SessionRenameResult;
}

function assertSessionArchiveResult(
  value: unknown,
  params: SessionArchiveParams,
  initialized: InitializeResult | undefined,
): SessionArchiveResult {
  if (initialized?.capabilities.sessionArchive !== true
    || !isRecord(value)
    || !hasExactKeys(value, ["found", "sessionId", "archived"])
    || typeof value.found !== "boolean"
    || value.sessionId !== params.sessionId
    || value.archived !== params.archived) {
    throw violation(
      "client.result-invalid",
      "session/archive returned an invalid or mismatched result",
    );
  }
  return value as unknown as SessionArchiveResult;
}

function assertSessionDeleteResult(
  value: unknown,
  params: SessionDeleteParams,
  initialized: InitializeResult | undefined,
): SessionDeleteResult {
  if (initialized?.capabilities.sessionDelete !== true
    || !isRecord(value)
    || !hasExactKeys(value, ["deleted", "sessionId", "cleanupPending"])
    || typeof value.deleted !== "boolean"
    || typeof value.cleanupPending !== "boolean"
    || value.sessionId !== params.sessionId) {
    throw violation(
      "client.result-invalid",
      "session/delete returned an invalid or mismatched result",
    );
  }
  return value as unknown as SessionDeleteResult;
}

function assertSessionLineageResult(
  value: unknown,
  params: SessionLineageParams,
  initialized: InitializeResult | undefined,
): SessionLineageResult {
  const maximum = initialized?.capabilities.maxSessionLineageEntries;
  if (initialized?.capabilities.sessionLineage !== true
    || maximum === undefined
    || !isIntegerInRange(params.limit, 1, maximum)
    || !isRecord(value)
    || !hasExactKeys(value, [
      "found",
      "selectedSessionId",
      "rootSessionId",
      "totalSessions",
      "truncated",
      "sessions",
    ])
    || typeof value.found !== "boolean"
    || value.selectedSessionId !== params.sessionId
    || typeof value.rootSessionId !== "string"
    || value.rootSessionId.length > 160
    || !isIntegerInRange(value.totalSessions, 0, Number.MAX_SAFE_INTEGER)
    || typeof value.truncated !== "boolean"
    || !Array.isArray(value.sessions)
    || value.sessions.length > params.limit
    || value.sessions.length > maximum) {
    throw violation(
      "client.result-invalid",
      "session/lineage returned invalid bounded family facts",
    );
  }
  if (!value.found) {
    if (value.rootSessionId !== ""
      || value.totalSessions !== 0
      || value.truncated
      || value.sessions.length !== 0) {
      throw violation(
        "client.result-invalid",
        "session/lineage returned invalid missing-session facts",
      );
    }
    return value as unknown as SessionLineageResult;
  }
  if (!isBoundedText(value.rootSessionId, 160)
    || value.sessions.length === 0
    || value.totalSessions < value.sessions.length
    || value.truncated !== (value.totalSessions > value.sessions.length)) {
    throw violation(
      "client.result-invalid",
      "session/lineage returned inconsistent family bounds",
    );
  }
  const identities = new Set<string>();
  let selected = false;
  for (let index = 0; index < value.sessions.length; index++) {
    const session = value.sessions[index];
    if (!isRecord(session)
      || !hasExactKeys(session, [
        "sessionId",
        "title",
        "updatedAt",
        "messageCount",
        "provider",
        "model",
        "reasoningEffort",
        "maxOutputTokens",
        "completion",
        "continuation",
        "forkedFromSessionId",
        "forkedFromVersion",
        "taskOutcome",
        "executionEnvironment",
      ])
      || !isBoundedText(session.sessionId, 160)
      || !isSessionTitle(session.title)
      || !isIsoInstant(session.updatedAt)
      || !isIntegerInRange(session.messageCount, 1, Number.MAX_SAFE_INTEGER)
      || !isBoundedDisplayText(session.provider, 64, false)
      || !isBoundedDisplayText(session.model, 256, false)
      || !isBoundedDisplayText(session.reasoningEffort, 64, true)
      || !isIntegerInRange(session.maxOutputTokens, 1, 1_000_000)
      || (session.completion !== "COMPLETED"
        && session.completion !== "INCOMPLETE")
      || (session.continuation !== "NORMAL"
        && session.continuation !== "RECOVERY"
        && session.continuation !== "RECOVERY_REQUIRED")
      || ((session.completion === "COMPLETED")
        !== (session.continuation === "NORMAL"))
      || typeof session.forkedFromSessionId !== "string"
      || session.forkedFromSessionId.length > 160
      || (session.forkedFromSessionId.length === 0
        ? session.forkedFromVersion !== 0
        : session.forkedFromSessionId === session.sessionId
          || !isIntegerInRange(
            session.forkedFromVersion,
            1,
            session.messageCount,
          ))
      || !isSessionTaskProjection(session)
      || (session.executionEnvironment !== "LOCAL" && session.executionEnvironment !== "WORKTREE")
      || identities.has(session.sessionId)) {
      throw violation(
        "client.result-invalid",
        "session/lineage returned an invalid Session summary",
      );
    }
    if (index === 0) {
      if (session.sessionId !== value.rootSessionId
        || session.forkedFromSessionId !== "") {
        throw violation(
          "client.result-invalid",
          "session/lineage did not begin with its root",
        );
      }
    } else if (session.forkedFromSessionId === ""
      || !identities.has(session.forkedFromSessionId)) {
      throw violation(
        "client.result-invalid",
        "session/lineage is not parent-closed and parent-before-child",
      );
    }
    identities.add(session.sessionId);
    selected ||= session.sessionId === value.selectedSessionId;
  }
  if (!selected) {
    throw violation(
      "client.result-invalid",
      "session/lineage omitted the selected Session",
    );
  }
  return value as unknown as SessionLineageResult;
}

function isSessionTaskProjection(value: Record<string, unknown>): boolean {
  const outcome = value.taskOutcome;
  if (outcome !== "UNAVAILABLE" && outcome !== "ANSWERED"
    && outcome !== "CHANGES_READY" && outcome !== "CHANGES_NEED_VERIFICATION"
    && outcome !== "CHANGES_VERIFICATION_FAILED" && outcome !== "DELIVERED" && outcome !== "REVERTED"
    && outcome !== "INCOMPLETE" && outcome !== "UNKNOWN"
    && outcome !== "CANCELLED"
    && outcome !== "FAILED") return false;
  return true;
}

function assertSessionForkResult(
  value: unknown,
  params: SessionForkParams | SessionRecoverParams,
  initialized: InitializeResult | undefined,
  recovery = false,
): SessionForkResult {
  if ((recovery
      ? initialized?.capabilities.sessionRecovery
      : initialized?.capabilities.sessionFork) !== true
    || !isRecord(value)
    || !hasExactKeys(value, [
      "sourceSessionId",
      "targetSessionId",
      "sourceVersion",
      "provider",
      "model",
      "reasoningEffort",
      "maxOutputTokens",
      "createdAt",
    ])
    || value.sourceSessionId !== params.sourceSessionId
    || value.targetSessionId !== params.targetSessionId
    || params.sourceSessionId === params.targetSessionId
    || (params.modelProfile !== "INHERIT" && params.modelProfile !== "CURRENT")
    || (params.modelProfile === "CURRENT"
      && initialized?.capabilities.sessionModelProfileFork !== true)
    || ("sourceVersion" in params && params.sourceVersion !== -1
      && initialized?.capabilities.sessionHistoricalFork !== true)
    || !isIntegerInRange(value.sourceVersion, 1, Number.MAX_SAFE_INTEGER)
    || ("sourceVersion" in params && params.sourceVersion !== -1
      && value.sourceVersion !== params.sourceVersion)
    || !isBoundedDisplayText(value.provider, 64, false)
    || !isBoundedDisplayText(value.model, 256, false)
    || !isBoundedDisplayText(value.reasoningEffort, 64, true)
    || !isIntegerInRange(value.maxOutputTokens, 1, 1_000_000)
    || !isIsoInstant(value.createdAt)) {
    throw violation(
      "client.result-invalid",
      "session/fork returned invalid or mismatched lineage",
    );
  }
  return value as unknown as SessionForkResult;
}

function assertSessionRecoverParams(params: SessionRecoverParams): void {
  if (!isBoundedText(params.sourceSessionId, 160)
    || !isBoundedText(params.targetSessionId, 160)
    || params.sourceSessionId === params.targetSessionId
    || (params.modelProfile !== "INHERIT" && params.modelProfile !== "CURRENT")) {
    throw violation(
      "client.params-invalid",
      "session/recover requires distinct bounded identities and a closed profile",
    );
  }
}

function assertRunStartParams(params: RunStartParams): void {
  if (!isRecord(params)
    || !hasExactKeys(params, ["prompt", "inputId", "sessionId", "intent", "approvalPolicy", "collaborationMode", "modelProfileId", "metadata"])
    || !isProductPromptSubmission(params.prompt)
    || !isBoundedText(params.inputId, 160)
    || (params.sessionId !== "" && !isBoundedText(params.sessionId, 160))
    || (params.intent !== "NORMAL"
      && params.intent !== "RECOVERY"
      && params.intent !== "DELIVERY_RECOVERY")
    || (params.intent !== "NORMAL" && params.sessionId === "")
    || (params.approvalPolicy !== "REQUEST_APPROVAL"
      && params.approvalPolicy !== "AUTO_REVIEW"
      && params.approvalPolicy !== "FULL_ACCESS")
    || (params.collaborationMode !== "DEFAULT" && params.collaborationMode !== "PLAN")
    || (params.intent !== "NORMAL" && params.collaborationMode !== "DEFAULT")
    || (params.modelProfileId !== "" && !isBoundedText(params.modelProfileId, 160))
    || (params.intent !== "NORMAL" && params.modelProfileId !== "")
    || !isRecord(params.metadata)
    || Object.keys(params.metadata).length > 32
    || Object.entries(params.metadata).some(([key, value]) =>
      !isBoundedText(key, 128) || !isBoundedText(value, 1_024))) {
    throw violation(
      "client.params-invalid",
      "run/start requires bounded input, collaboration mode, approval policy, Session identity, and metadata",
    );
  }
}

function assertRunTextControlParams(params: RunTextControlParams): void {
  if (!isRecord(params)
    || !hasExactKeys(params, ["runId", "inputId", "prompt"])
    || !isBoundedText(params.runId, 160)
    || !isBoundedText(params.inputId, 160)
    || !isProductPromptSubmission(params.prompt)) {
    throw violation(
      "client.params-invalid",
      "run text control requires active Run/input identities and bounded non-blank content",
    );
  }
}

function assertSessionForkParams(params: SessionForkParams): void {
  if (!isBoundedText(params.sourceSessionId, 160)
    || !isBoundedText(params.targetSessionId, 160)
    || params.sourceSessionId === params.targetSessionId
    || (params.modelProfile !== "INHERIT" && params.modelProfile !== "CURRENT")
    || (params.sourceVersion !== -1
      && !isIntegerInRange(
        params.sourceVersion,
        1,
        Number.MAX_SAFE_INTEGER,
      ))) {
    throw violation(
      "client.params-invalid",
      "session/fork requires distinct identities and latest or exact safe source version",
    );
  }
}

function assertSessionTranscriptParams(
  params: SessionTranscriptParams,
  maximum: number,
): void {
  const initial = params.snapshotVersion === -1
    && params.beforeSequence === 0;
  const bound = isIntegerInRange(
    params.snapshotVersion,
    0,
    Number.MAX_SAFE_INTEGER - 1,
  ) && isIntegerInRange(
    params.beforeSequence,
    1,
    params.snapshotVersion + 1,
  );
  if (!isBoundedText(params.sessionId, 160)
    || (!initial && !bound)
    || !isIntegerInRange(params.maxItems, 1, maximum)) {
    throw violation(
      "client.params-invalid",
      "session/transcript requires a bounded initial or snapshot cursor",
    );
  }
}

function assertSessionOpenParams(
  params: SessionOpenParams,
  initialized: InitializeResult | undefined,
): void {
  const transcriptMaximum = initialized?.capabilities.maxSessionTranscriptItems;
  const evidenceMaximum = initialized?.capabilities.maxSessionRunEvidenceItems;
  if (!isBoundedText(params.sessionId, 160)
    || transcriptMaximum === undefined
    || evidenceMaximum === undefined
    || !isIntegerInRange(params.maxTranscriptItems, 1, transcriptMaximum)
    || !isIntegerInRange(params.maxEvidenceItems, 1, evidenceMaximum)) {
    throw violation(
      "client.params-invalid",
      "session/open requires one bounded Session identity and bounded first-screen windows",
    );
  }
}

function assertSessionOpenResult(
  value: unknown,
  params: SessionOpenParams,
  initialized: InitializeResult | undefined,
): SessionOpenResult {
  assertSessionOpenParams(params, initialized);
  if (initialized?.capabilities.sessionTranscript !== true
    || initialized.capabilities.sessionInputs !== true
    || initialized.capabilities.sessionRunEvidence !== true
    || initialized.capabilities.taskBrief !== true
    || !isRecord(value)
    || !hasExactKeys(value, [
      "sessionId",
      "transcript",
      "inputs",
      "brief",
      "criterionEvidence",
      "evidence",
    ])
    || value.sessionId !== params.sessionId) {
    throw violation(
      "client.result-invalid",
      "session/open returned an unavailable or mismatched first-screen projection",
    );
  }
  const transcript = assertSessionTranscriptResult(value.transcript, {
    sessionId: params.sessionId,
    snapshotVersion: -1,
    beforeSequence: 0,
    maxItems: params.maxTranscriptItems,
  }, initialized);
  const inputs = assertSessionInputListResult(value.inputs, {
    sessionId: params.sessionId,
  }, initialized);
  const brief = assertTaskBriefReadResult(value.brief, {
    sessionId: params.sessionId,
  }, initialized);
  const evidence = assertSessionRunEvidenceResult(value.evidence, transcript.found ? {
    sessionId: params.sessionId,
    snapshotVersion: transcript.snapshotVersion,
    beforeVersion: 0,
    maxItems: params.maxEvidenceItems,
  } : {
    sessionId: params.sessionId,
    snapshotVersion: -1,
    beforeVersion: 0,
    maxItems: params.maxEvidenceItems,
  }, initialized);
  const criterionEvidence = assertTaskCriterionEvidenceResult(value.criterionEvidence, brief, evidence);
  if (transcript.found !== evidence.found
    || (transcript.found && transcript.snapshotVersion !== evidence.snapshotVersion)) {
    throw violation(
      "client.result-invalid",
      "session/open returned evidence from a different Session snapshot",
    );
  }
  return {
    sessionId: params.sessionId,
    transcript,
    inputs,
    brief,
    criterionEvidence,
    evidence,
  };
}

function assertSessionTranscriptResult(
  value: unknown,
  params: SessionTranscriptParams,
  initialized: InitializeResult | undefined,
): SessionTranscriptResult {
  const maximum = initialized?.capabilities.maxSessionTranscriptItems;
  if (initialized?.capabilities.sessionTranscript !== true
    || maximum === undefined) {
    throw violation(
      "client.result-invalid",
      "session/transcript result arrived without a negotiated capability",
    );
  }
  assertSessionTranscriptParams(params, maximum);
  if (!isRecord(value)
    || !hasExactKeys(value, [
      "sessionId",
      "found",
      "snapshotVersion",
      "beforeSequence",
      "items",
      "hasMore",
      "nextBeforeSequence",
    ])
    || value.sessionId !== params.sessionId
    || typeof value.found !== "boolean"
    || !Array.isArray(value.items)
    || value.items.length > params.maxItems
    || value.items.length > maximum
    || typeof value.hasMore !== "boolean") {
    throw violation(
      "client.result-invalid",
      "session/transcript returned an invalid bounded envelope",
    );
  }
  if (!value.found) {
    if (value.snapshotVersion !== 0
      || value.beforeSequence !== 0
      || value.items.length !== 0
      || value.hasMore
      || value.nextBeforeSequence !== 0) {
      throw violation(
        "client.result-invalid",
        "session/transcript returned an inconsistent missing result",
      );
    }
    return value as unknown as SessionTranscriptResult;
  }
  if (!isIntegerInRange(
    value.snapshotVersion,
    0,
    Number.MAX_SAFE_INTEGER - 1,
  )
    || !isIntegerInRange(
      value.beforeSequence,
      1,
      value.snapshotVersion + 1,
    )
    || (params.snapshotVersion === -1
      ? value.beforeSequence !== value.snapshotVersion + 1
      : value.snapshotVersion !== params.snapshotVersion
        || value.beforeSequence !== params.beforeSequence)) {
    throw violation(
      "client.result-invalid",
      "session/transcript returned a mismatched snapshot cursor",
    );
  }
  const identities = new Set<string>();
  let previous = 0;
  let contentBytes = 0;
  let toolCallCount = 0;
  for (const item of value.items) {
    if (!isRecord(item)
      || !hasExactKeys(item, [
        "sequence",
        "runId",
        "messageId",
        "role",
        "content",
        "contentTruncated",
        "unsafeCharactersReplaced",
        "promptReferences",
        "promptAttachments",
        "structuredInputTruncated",
        "toolCalls",
        "toolCallsTruncated",
        "inResponseTo",
        "toolName",
        "toolOutcome",
        "toolErrorCode",
        "createdAt",
      ])
      || !isIntegerInRange(item.sequence, 1, value.snapshotVersion)
      || item.sequence <= previous
      || item.sequence >= value.beforeSequence
      || !isBoundedText(item.runId, 160)
      || !isBoundedText(item.messageId, 160)
      || identities.has(item.messageId)
      || (item.role !== "USER"
        && item.role !== "ASSISTANT"
        && item.role !== "TOOL")
      || !isBoundedContent(item.content, 32_768)
      || containsUnsafeDisplayCharacters(item.content)
      || typeof item.contentTruncated !== "boolean"
      || typeof item.unsafeCharactersReplaced !== "boolean"
      || !Array.isArray(item.promptReferences)
      || item.promptReferences.length > 256
      || !Array.isArray(item.promptAttachments)
      || item.promptAttachments.length > 32
      || typeof item.structuredInputTruncated !== "boolean"
      || !Array.isArray(item.toolCalls)
      || item.toolCalls.length > 64
      || typeof item.toolCallsTruncated !== "boolean"
      || !(item.inResponseTo === "" || isCanonicalText(item.inResponseTo, 160))
      || !isBoundedDisplayText(item.toolName, 128, true)
      || !isBoundedDisplayText(item.toolOutcome, 64, true)
      || !isBoundedDisplayText(item.toolErrorCode, 128, true)
      || !isIsoInstant(item.createdAt)) {
      throw violation(
        "client.result-invalid",
        "session/transcript returned an unsafe or malformed item",
      );
    }
    const toolIdentities = new Set<string>();
    for (const reference of item.promptReferences) {
      if (!isRecord(reference)
        || !hasExactKeys(reference, ["type", "label"])
        || !isBoundedDisplayText(reference.type, 64, false)
        || !isBoundedDisplayText(reference.label, 512, false)) {
        throw violation(
          "client.result-invalid",
          "session/transcript returned an invalid structured reference",
        );
      }
    }
    for (const attachment of item.promptAttachments) {
      if (!isRecord(attachment)
        || !hasExactKeys(attachment, ["kind", "label", "mediaType", "bytes"])
        || !isBoundedDisplayText(attachment.kind, 64, false)
        || !isBoundedDisplayText(attachment.label, 512, false)
        || typeof attachment.mediaType !== "string"
        || !/^[a-z0-9][a-z0-9!#$&^_.+-]{0,126}\/[a-z0-9][a-z0-9!#$&^_.+-]{0,126}$/u
          .test(attachment.mediaType)
        || !isIntegerInRange(attachment.bytes, 1, 16 * 1_024 * 1_024)) {
        throw violation(
          "client.result-invalid",
          "session/transcript returned an invalid structured attachment",
        );
      }
    }
    for (const call of item.toolCalls) {
      if (!isRecord(call)
        || !hasExactKeys(call, ["toolCallId", "toolName", "argumentsJson", "argumentsTruncated"])
        || !isCanonicalText(call.toolCallId, 160)
        || toolIdentities.has(call.toolCallId)
        || !isBoundedDisplayText(call.toolName, 128, false)
        || typeof call.argumentsJson !== "string"
        || typeof call.argumentsTruncated !== "boolean"
        || (call.argumentsTruncated
          ? call.argumentsJson !== ""
          : !isBoundedContent(call.argumentsJson, 16 * 1_024))
        || UTF8.encode(call.argumentsJson).length > 16 * 1_024) {
        throw violation(
          "client.result-invalid",
          "session/transcript returned an invalid Tool identity",
        );
      }
      contentBytes += UTF8.encode(call.argumentsJson).length;
      toolIdentities.add(call.toolCallId);
    }
    const validShape = item.role === "USER"
      ? item.content.length > 0
        && item.toolCalls.length === 0
        && !item.toolCallsTruncated
        && item.inResponseTo.length === 0
        && item.toolName.length === 0
        && item.toolOutcome.length === 0
        && item.toolErrorCode.length === 0
      : item.role === "ASSISTANT"
        ? item.promptReferences.length === 0
          && item.promptAttachments.length === 0
          && !item.structuredInputTruncated
          && item.inResponseTo.length === 0
          && item.toolName.length === 0
          && item.toolOutcome.length === 0
          && item.toolErrorCode.length === 0
          && (item.content.length > 0 || item.toolCalls.length > 0)
        : item.promptReferences.length === 0
          && item.promptAttachments.length === 0
          && !item.structuredInputTruncated
          && item.content.length === 0
          && item.toolCalls.length === 0
          && !item.toolCallsTruncated
          && item.inResponseTo.length > 0
          && item.toolName.length > 0
          && item.toolOutcome.length > 0;
    if (!validShape) {
      throw violation(
        "client.result-invalid",
        "session/transcript returned a role-inconsistent item",
      );
    }
    const itemBytes = UTF8.encode(item.content).length;
    if (itemBytes > 32 * 1_024) {
      throw violation(
        "client.result-invalid",
        "session/transcript item exceeds its UTF-8 byte budget",
      );
    }
    contentBytes += itemBytes;
    toolCallCount += item.toolCalls.length;
    previous = item.sequence;
    identities.add(item.messageId);
  }
  if (contentBytes > 256 * 1_024
    || toolCallCount > 512
    || (value.hasMore
      ? value.items.length === 0
        || value.nextBeforeSequence !== value.items[0]?.sequence
      : value.nextBeforeSequence !== 0)) {
    throw violation(
      "client.result-invalid",
      "session/transcript returned an invalid continuation cursor",
    );
  }
  return value as unknown as SessionTranscriptResult;
}

function assertSessionInputListParams(params: SessionInputListParams): void {
  if (!isBoundedText(params.sessionId, 160)) {
    throw violation(
      "client.params-invalid",
      "session/input/list requires a bounded Session identity",
    );
  }
}

function assertSessionInputListResult(
  value: unknown,
  params: SessionInputListParams,
  initialized: InitializeResult | undefined,
): SessionInputListResult {
  if (initialized?.capabilities.sessionInputs !== true) {
    throw violation(
      "client.result-invalid",
      "session/input/list result arrived without a negotiated capability",
    );
  }
  assertSessionInputListParams(params);
  if (!isRecord(value)
    || !hasExactKeys(value, ["sessionId", "items"])
    || value.sessionId !== params.sessionId
    || !Array.isArray(value.items)
    || value.items.length > 1_024) {
    throw violation(
      "client.result-invalid",
      "session/input/list returned an invalid bounded envelope",
    );
  }
  const identities = new Set<string>();
  for (const item of value.items) {
    if (!isSessionInputItem(item, false)
      || identities.has(item.inputId)) {
      throw violation(
        "client.result-invalid",
        "session/input/list returned an unsafe or malformed item",
      );
    }
    identities.add(item.inputId);
  }
  return value as unknown as SessionInputListResult;
}

function assertSessionInputIdentityParams(
  params: SessionInputReadParams,
  method: string,
): void {
  if (!isBoundedText(params.sessionId, 160)
    || !isBoundedText(params.inputId, 160)) {
    throw violation(
      "client.params-invalid",
      `${method} requires bounded Session and input identities`,
    );
  }
}

function assertSessionInputMutationParams(
  params: SessionInputMutationParams,
  method: string,
): void {
  assertSessionInputIdentityParams(params, method);
  if (!isIntegerInRange(params.expectedRevision, 1, Number.MAX_SAFE_INTEGER)) {
    throw violation(
      "client.params-invalid",
      `${method} requires a positive safe expected revision`,
    );
  }
}

function assertSessionInputReadResult(
  value: unknown,
  params: SessionInputReadParams,
  initialized: InitializeResult | undefined,
): SessionInputReadResult {
  if (initialized?.capabilities.sessionInputs !== true) {
    throw violation(
      "client.result-invalid",
      "session/input/read result arrived without a negotiated capability",
    );
  }
  assertSessionInputIdentityParams(params, "session/input/read");
  if (!isRecord(value)
    || !hasExactKeys(value, [
      "sessionId",
      "inputId",
      "structurePreserved",
      "prompt",
    ])
    || value.sessionId !== params.sessionId
    || value.inputId !== params.inputId
    || typeof value.structurePreserved !== "boolean"
    || !isProductPromptSubmission(value.prompt)) {
    throw violation(
      "client.result-invalid",
      "session/input/read returned an invalid Product prompt snapshot",
    );
  }
  return value as unknown as SessionInputReadResult;
}

function assertSessionInputMutationResult(
  value: unknown,
  params: SessionInputMutationParams,
  initialized: InitializeResult | undefined,
): SessionInputMutationResult {
  if (initialized?.capabilities.sessionInputs !== true) {
    throw violation(
      "client.result-invalid",
      "Session input mutation arrived without a negotiated capability",
    );
  }
  assertSessionInputMutationParams(params, "session/input mutation");
  if (!isRecord(value)
    || !hasExactKeys(value, ["sessionId", "inputId", "outcome", "current"])
    || value.sessionId !== params.sessionId
    || value.inputId !== params.inputId
    || (value.outcome !== "APPLIED"
      && value.outcome !== "NOT_FOUND"
      && value.outcome !== "REVISION_CONFLICT"
      && value.outcome !== "NOT_EDITABLE"
      && value.outcome !== "INVALID_TRANSITION")
    || !Array.isArray(value.current)
    || value.current.length > 1
    || (value.outcome === "NOT_FOUND"
      ? value.current.length !== 0
      : value.current.length !== 1)
    || (value.current.length === 1
      && (!isSessionInputItem(value.current[0], true)
        || value.current[0].inputId !== params.inputId))) {
    throw violation(
      "client.result-invalid",
      "Session input mutation returned an inconsistent authoritative outcome",
    );
  }
  return value as unknown as SessionInputMutationResult;
}

function isSessionInputItem(value: unknown, allowTerminal: boolean): value is {
  readonly inputId: string;
  readonly targetRunId: string;
  readonly placement: "STEERING" | "FOLLOW_UP";
  readonly status: "PENDING" | "CLAIMED" | "RECONCILING" | "PAUSED"
    | "NOT_APPLIED" | "CONSUMED" | "DISCARDED";
  readonly revision: number;
  readonly preview: string;
  readonly previewTruncated: boolean;
  readonly unsafeCharactersReplaced: boolean;
  readonly createdAt: string;
  readonly updatedAt: string;
} {
  return isRecord(value)
    && hasExactKeys(value, [
      "inputId",
      "targetRunId",
      "placement",
      "status",
      "revision",
      "preview",
      "previewTruncated",
      "unsafeCharactersReplaced",
      "createdAt",
      "updatedAt",
    ])
    && isBoundedText(value.inputId, 160)
    && isBoundedText(value.targetRunId, 160)
    && (value.placement === "STEERING" || value.placement === "FOLLOW_UP")
    && (value.status === "PENDING"
      || value.status === "CLAIMED"
      || value.status === "RECONCILING"
      || value.status === "PAUSED"
      || value.status === "NOT_APPLIED"
      || (allowTerminal
        && (value.status === "CONSUMED" || value.status === "DISCARDED")))
    && isIntegerInRange(value.revision, 1, Number.MAX_SAFE_INTEGER)
    && isBoundedContent(value.preview, 4_096)
    && value.preview.length > 0
    && !containsUnsafeDisplayCharacters(value.preview)
    && typeof value.previewTruncated === "boolean"
    && typeof value.unsafeCharactersReplaced === "boolean"
    && isIsoInstant(value.createdAt)
    && isIsoInstant(value.updatedAt)
    && compareIsoInstants(value.updatedAt, value.createdAt) >= 0;
}

function assertSessionRunEvidenceParams(
  params: SessionRunEvidenceParams,
  maximum: number,
): void {
  const initial = params.snapshotVersion === -1
    && params.beforeVersion === 0;
  const fixed = isIntegerInRange(
    params.snapshotVersion,
    0,
    Number.MAX_SAFE_INTEGER - 1,
  ) && (params.beforeVersion === 0 || isIntegerInRange(
    params.beforeVersion,
    params.snapshotVersion === 0 ? 1 : 2,
    params.snapshotVersion + 1,
  ));
  if (!isBoundedText(params.sessionId, 160)
    || (!initial && !fixed)
    || !isIntegerInRange(params.maxItems, 1, maximum)) {
    throw violation(
      "client.params-invalid",
      "session/run/evidence requires a bounded initial or snapshot cursor",
    );
  }
}

function assertSessionRunEvidenceResult(
  value: unknown,
  params: SessionRunEvidenceParams,
  initialized: InitializeResult | undefined,
): SessionRunEvidenceResult {
  const maximum = initialized?.capabilities.maxSessionRunEvidenceItems;
  if (initialized?.capabilities.sessionRunEvidence !== true
    || maximum === undefined) {
    throw violation(
      "client.result-invalid",
      "Session run evidence arrived without its capability",
    );
  }
  assertSessionRunEvidenceParams(params, maximum);
  if (!isRecord(value)
    || !hasExactKeys(value, [
      "sessionId",
      "found",
      "snapshotVersion",
      "beforeVersion",
      "items",
      "hasMore",
      "nextBeforeVersion",
    ])
    || value.sessionId !== params.sessionId
    || typeof value.found !== "boolean"
    || !Array.isArray(value.items)
    || value.items.length > params.maxItems
    || value.items.length > maximum
    || typeof value.hasMore !== "boolean") {
    throw violation(
      "client.result-invalid",
      "Session run evidence returned an invalid bounded envelope",
    );
  }
  if (!value.found) {
    if (value.snapshotVersion !== 0
      || value.beforeVersion !== 0
      || value.items.length !== 0
      || value.hasMore
      || value.nextBeforeVersion !== 0) {
      throw violation(
        "client.result-invalid",
        "Session run evidence returned an inconsistent missing result",
      );
    }
    return value as unknown as SessionRunEvidenceResult;
  }
  if (!isIntegerInRange(value.snapshotVersion, 0, Number.MAX_SAFE_INTEGER - 1)
    || !isIntegerInRange(
      value.beforeVersion,
      value.snapshotVersion === 0 ? 1 : 2,
      value.snapshotVersion + 1,
    )
    || (params.snapshotVersion !== -1
      && value.snapshotVersion !== params.snapshotVersion)
    || value.beforeVersion !== (params.beforeVersion === 0
      ? value.snapshotVersion + 1
      : params.beforeVersion)) {
    throw violation(
      "client.result-invalid",
      "Session run evidence returned a mismatched snapshot cursor",
    );
  }
  let previous = 0;
  const identities = new Set<string>();
  for (const item of value.items) {
    if (!isRecord(item)
      || !hasExactKeys(item, [
        "sessionVersion",
        "runId",
        "occurredAt",
        "terminalType",
        "data",
      ])
      || !isIntegerInRange(item.sessionVersion, 1, value.snapshotVersion)
      || item.sessionVersion <= previous
      || item.sessionVersion >= value.beforeVersion
      || !isBoundedText(item.runId, 160)
      || identities.has(item.runId)
      || !isIsoInstant(item.occurredAt)
      || (item.terminalType !== "COMPLETED"
        && item.terminalType !== "FAILED")
      || !isTerminalEvidenceData(item.data)) {
      throw violation(
        "client.result-invalid",
        "Session run evidence returned an invalid item",
      );
    }
    const terminalEvent: AppEvent = {
      schemaVersion: 1,
      eventId: `restored-${item.runId}`,
      sessionId: params.sessionId,
      runId: item.runId,
      turnId: "",
      toolCallId: "",
      sequence: 1,
      occurredAt: item.occurredAt,
      type: item.terminalType === "COMPLETED"
        ? "run/completed"
        : "run/failed",
      authoritative: true,
      data: item.data,
    };
    try {
      if (parseTerminalDeliveryEvidence(terminalEvent) === undefined) {
        throw new Error("terminal status is absent");
      }
    } catch {
      throw violation(
        "client.result-invalid",
        "Session run evidence contains inconsistent terminal facts",
      );
    }
    previous = item.sessionVersion;
    identities.add(item.runId);
  }
  if (value.hasMore
    ? value.items.length === 0
      || value.nextBeforeVersion !== value.items[0]?.sessionVersion
    : value.nextBeforeVersion !== 0) {
    throw violation(
      "client.result-invalid",
      "Session run evidence returned an invalid continuation cursor",
    );
  }
  return value as unknown as SessionRunEvidenceResult;
}

function assertSessionRunDiffParams(
  params: SessionRunDiffParams,
  maximum: number,
): void {
  if (!isRecord(params)
    || !hasExactKeys(params, [
      "sessionId",
      "sessionVersion",
      "runId",
      "cursor",
      "maxEntries",
    ])
    || !isBoundedText(params.sessionId, 160)
    || !isIntegerInRange(
      params.sessionVersion,
      1,
      Number.MAX_SAFE_INTEGER - 1,
    )
    || !isBoundedText(params.runId, 160)
    || !isIntegerInRange(params.cursor, 0, Number.MAX_SAFE_INTEGER)
    || !isIntegerInRange(params.maxEntries, 1, maximum)) {
    throw violation(
      "client.params-invalid",
      "session/run/diff requires exact run identity and a bounded cursor",
    );
  }
}

function assertSessionRunDiffResult(
  value: unknown,
  params: SessionRunDiffParams,
  initialized: InitializeResult | undefined,
): SessionRunDiffResult {
  const maximum = initialized?.capabilities.maxDiffEntries;
  if (initialized?.capabilities.sessionRunEvidence !== true
    || initialized.negotiated.workspaceDiffPages !== true
    || maximum === undefined) {
    throw violation(
      "client.result-invalid",
      "Session run Diff arrived without its capabilities",
    );
  }
  assertSessionRunDiffParams(params, maximum);
  if (!isRecord(value)
    || !hasExactKeys(value, [
      "sessionId",
      "sessionVersion",
      "runId",
      "found",
      "cursor",
      "entries",
      "nextCursor",
      "totalEntries",
      "truncated",
    ])
    || value.sessionId !== params.sessionId
    || value.sessionVersion !== params.sessionVersion
    || value.runId !== params.runId
    || value.cursor !== params.cursor
    || typeof value.found !== "boolean"
    || !Array.isArray(value.entries)
    || value.entries.length > params.maxEntries
    || value.entries.length > maximum
    || typeof value.truncated !== "boolean") {
    throw violation(
      "client.result-invalid",
      "session/run/diff returned a mismatched bounded envelope",
    );
  }
  if (!value.found) {
    if (value.entries.length !== 0
      || value.nextCursor !== -1
      || value.totalEntries !== 0
      || value.truncated) {
      throw violation(
        "client.result-invalid",
        "session/run/diff returned inconsistent missing evidence",
      );
    }
    return value as unknown as SessionRunDiffResult;
  }
  if (!isIntegerInRange(value.totalEntries, 0, Number.MAX_SAFE_INTEGER)
    || (!isIntegerInRange(value.nextCursor, 0, Number.MAX_SAFE_INTEGER)
      && value.nextCursor !== -1)) {
    throw violation(
      "client.result-invalid",
      "session/run/diff returned invalid result bounds",
    );
  }
  let previousPath = "";
  for (const entry of value.entries) {
    if (!isDiffEntry(entry)
      // App Protocol ordering is Java String.compareTo / ECMAScript string
      // relational ordering: deterministic UTF-16 code-unit order. A
      // locale-aware collation can invert mixed-case paths and reject an
      // authoritative Java page differently on each client machine.
      || (previousPath !== "" && entry.path <= previousPath)) {
      throw violation(
        "client.result-invalid",
        "session/run/diff returned an invalid or unordered entry",
      );
    }
    previousPath = entry.path;
  }
  const end = params.cursor + value.entries.length;
  if (end > value.totalEntries
    || value.nextCursor !== (end < value.totalEntries ? end : -1)) {
    throw violation(
      "client.result-invalid",
      "session/run/diff returned a non-contiguous cursor",
    );
  }
  return value as unknown as SessionRunDiffResult;
}

function isTerminalEvidenceData(value: unknown): value is Readonly<Record<string, import("../../protocol/generated/app-protocol.js").JsonValue>> {
  if (!isRecord(value)) return false;
  const presentationKeys = [
    ...(value.provider === undefined ? [] : ["provider"]),
    ...(value.model === undefined ? [] : ["model"]),
    ...(value.reasoningEffort === undefined ? [] : ["reasoningEffort"]),
    ...(value.maxOutputTokens === undefined ? [] : ["maxOutputTokens"]),
    ...(value.approvalPolicy === undefined ? [] : ["approvalPolicy"]),
    ...(value.collaborationMode === undefined ? [] : ["collaborationMode"]),
    ...(value.executionEnvironment === undefined ? [] : ["executionEnvironment"]),
    ...(value.runLimits === undefined ? [] : ["runLimits"]),
  ];
  if (!hasExactKeys(value, [
      "taskBriefRevision",
      "status",
      "reasonCode",
      "explanation",
      "runtimeTermination",
      "runtimeReasonCode",
      "runtimeReason",
      "eventProjectionComplete",
      "usage",
      "finalTextSha256",
      "finalTextCharacters",
      "finalTextChunks",
      "changeCount",
      "changeEvidenceTruncated",
      "verification",
      "execution",
      "artifacts",
      "approvalReceipts",
      ...presentationKeys,
    ])
    || !isIntegerInRange(value.taskBriefRevision, 0, Number.MAX_SAFE_INTEGER)
    || (value.provider !== undefined && !isBoundedDisplayText(value.provider, 64, false))
    || (value.model !== undefined && !isBoundedDisplayText(value.model, 256, false))
    || (value.reasoningEffort !== undefined
      && !isBoundedDisplayText(value.reasoningEffort, 64, true))
    || (value.maxOutputTokens !== undefined
      && !isIntegerInRange(value.maxOutputTokens, 1, 1_000_000))
    || (value.approvalPolicy !== undefined
      && value.approvalPolicy !== "REQUEST_APPROVAL"
      && value.approvalPolicy !== "AUTO_REVIEW"
      && value.approvalPolicy !== "FULL_ACCESS")
    || (value.collaborationMode !== undefined && value.collaborationMode !== "DEFAULT" && value.collaborationMode !== "PLAN")
    || (value.executionEnvironment !== undefined
      && value.executionEnvironment !== "LOCAL"
      && value.executionEnvironment !== "WORKTREE")
    || !isRecord(value.usage)
    || !hasTerminalUsageKeys(value.usage)
    || !isBoundedDisplayText(value.runtimeReasonCode, 256, true)
    || !isBoundedDisplayText(value.runtimeReason, 8_192, true)
    || typeof value.eventProjectionComplete !== "boolean"
    || !/^[a-f0-9]{64}$/.test(String(value.finalTextSha256))
    || !isIntegerInRange(value.finalTextCharacters, 0, 4_194_304)
    || !isIntegerInRange(value.finalTextChunks, 0, 86)
    || !/^[0-9]+$/.test(String(value.usage.inputTokens))
    || !/^[0-9]+$/.test(String(value.usage.outputTokens))
    || !isBoundedDisplayText(value.usage.cost, 128, false)
    || typeof value.usage.inputTokensReported !== "boolean"
    || typeof value.usage.outputTokensReported !== "boolean"
    || typeof value.usage.costReported !== "boolean"
    || typeof value.usage.complete !== "boolean") return false;
  try {
    parseRunLimits(value.runLimits);
    parseTerminalUsageEvidence(value.usage as Readonly<Record<string, import("../../protocol/generated/app-protocol.js").JsonValue>>);
  } catch {
    return false;
  }
  return true;
}

function hasTerminalUsageKeys(value: Readonly<Record<string, unknown>>): boolean {
  const base = [
    "inputTokens", "outputTokens", "cost", "inputTokensReported",
    "outputTokensReported", "costReported", "complete",
  ];
  if (value.providerCalls === undefined) return hasExactKeys(value, base);
  const provider = [
    "cacheReadInputTokens", "cacheWriteInputTokens", "reasoningOutputTokens",
    "cacheReadInputTokensReported", "cacheWriteInputTokensReported", "reasoningOutputTokensReported",
    "latestCallSettled", "latestInputTokens", "latestCacheReadInputTokens",
    "latestCacheWriteInputTokens", "latestOutputTokens", "latestReasoningOutputTokens",
    "latestInputTokensReported", "latestCacheReadInputTokensReported",
    "latestCacheWriteInputTokensReported", "latestOutputTokensReported",
    "latestReasoningOutputTokensReported", "providerCalls", "settledProviderCalls",
    "unsettledProviderCalls", "providerNormalizationFailures",
    "providerRetryAttempts", "providerRetryScheduledAttempts", "providerRetryBackoffMillis", "providerRetryFailureCodes",
    "requestTransitions",
    "appendOnlyRequestTransitions", "requestShapeChanges", "requestShapeChangeReasons",
    "contextWindowTokens", "contextWindowMode", "promptCacheMode",
    "providerCallEvidenceLimit", "providerCallEvidenceOmitted",
    "providerCallEvidenceComplete", "providerCallEvidence",
  ];
  const optional = [
    ...(value.toolInputModes === undefined ? [] : ["toolInputModes"]),
    ...(value.latestCallTerminationKind === undefined ? [] : [
      "latestCallTerminationKind", "latestCallFailureCode", "latestCallEmittedEvent",
      "latestCallProviderResponseObserved", "latestCallCancellationRequested",
    ]),
    ...(value.estimatedCost === undefined ? [] : [
      "estimatedCost", "estimatedCostCurrency", "estimatedCostComplete",
      "estimatedPricingCatalogRevision", "estimatedPricingSource",
      ...(value.estimatedPricingRateBand === undefined ? [] : ["estimatedPricingRateBand"]),
      ...(value.estimatedPricingRatedAt === undefined ? [] : ["estimatedPricingRatedAt"]),
    ]),
    ...(value.latestEstimatedCost === undefined ? [] : [
      "latestEstimatedCost", "latestEstimatedCostCurrency", "latestEstimatedCostComplete",
      "latestEstimatedPricingCatalogRevision", "latestEstimatedPricingSource",
      ...(value.latestEstimatedPricingRateBand === undefined ? [] : ["latestEstimatedPricingRateBand"]),
      ...(value.latestEstimatedPricingRatedAt === undefined ? [] : ["latestEstimatedPricingRatedAt"]),
    ]),
    ...(value.firstEventP95Millis === undefined ? [] : ["firstEventP95Millis"]),
    ...(value.completionP95Millis === undefined ? [] : ["completionP95Millis"]),
    ...(value.contextProjectionDecisions === undefined ? [] : [
      "contextProjectionDecisions", "contextProjectionApplications", "projectedToolResults",
      "contextProjectionInputTokenEstimate", "contextProjectionOutputTokenEstimate",
      "contextProjectionSavedTokenEstimate", "contextProjectionSourceRefsTruncated",
      "latestContextProjectionInputSha256", "latestContextProjectionOutputSha256",
    ]),
    ...(value.latestContextManifestDigest === undefined ? [] : [
      "latestContextManifestDigest", "latestContextManifestSources",
      "latestContextManifestMessages", "latestContextManifestContextMessages",
      "latestContextManifestProjectionTaggedMessages", "latestContextManifestToolDefinitions",
    ]),
    ...(value.auxiliaryProviderUsage === undefined ? [] : ["auxiliaryProviderUsage"]),
  ];
  return hasExactKeys(value, [...base, ...provider, ...optional]);
}

function assertProductStateReadParams(params: ProductStateReadParams): void {
  if (!isRecord(params)
    || !hasExactKeys(params, ["sessionId"])
    || typeof params.sessionId !== "string"
    || params.sessionId.length > 160) {
    throw violation(
      "client.params-invalid",
      "product/state/read requires one bounded draft slot",
    );
  }
}

function assertProductStateUpdateParams(
  params: ProductStateUpdateParams,
): void {
  if (!isRecord(params)
    || !hasExactKeys(params, [
      "expectedRevision",
      "sessionId",
      "preferences",
      "draft",
    ])
    || !isIntegerInRange(
      params.expectedRevision,
      0,
      Number.MAX_SAFE_INTEGER,
    )
    || typeof params.sessionId !== "string"
    || params.sessionId.length > 160
    || !isProductUiPreferences(params.preferences)
    || !isProductPromptDraft(params.draft)) {
    throw violation(
      "client.params-invalid",
      "product/state/update requires bounded preferences, draft and revision",
    );
  }
}

function assertProductStateReadResult(
  value: unknown,
  params: ProductStateReadParams,
  initialized: InitializeResult | undefined,
): ProductStateReadResult {
  assertProductStateReadParams(params);
  if (initialized?.capabilities.productState !== true
    || !isRecord(value)
    || !hasExactKeys(value, [
      "revision",
      "sessionId",
      "preferences",
      "draft",
    ])
    || !isIntegerInRange(value.revision, 0, Number.MAX_SAFE_INTEGER)
    || value.sessionId !== params.sessionId
    || !isProductUiPreferences(value.preferences)
    || !isProductPromptDraft(value.draft)) {
    throw violation(
      "client.result-invalid",
      "product/state/read returned invalid or mismatched Host state",
    );
  }
  return value as unknown as ProductStateReadResult;
}

function assertProductStateUpdateResult(
  value: unknown,
  params: ProductStateUpdateParams,
  initialized: InitializeResult | undefined,
): ProductStateUpdateResult {
  assertProductStateUpdateParams(params);
  if (!isRecord(value)
    || !hasExactKeys(value, ["applied", "state"])
    || typeof value.applied !== "boolean") {
    throw violation(
      "client.result-invalid",
      "product/state/update returned an invalid compare-and-set receipt",
    );
  }
  const state = assertProductStateReadResult(
    value.state,
    { sessionId: params.sessionId },
    initialized,
  );
  if (value.applied
    ? state.revision !== params.expectedRevision + 1
    : state.revision === params.expectedRevision) {
    throw violation(
      "client.result-invalid",
      "product/state/update returned an inconsistent revision",
    );
  }
  return value as unknown as ProductStateUpdateResult;
}

function assertTaskBriefReadParams(params: TaskBriefReadParams): void {
  if (!isRecord(params)
    || !hasExactKeys(params, ["sessionId"])
    || !isCanonicalText(params.sessionId, 160)) {
    throw violation(
      "client.params-invalid",
      "task/brief/read requires one bounded Session identity",
    );
  }
}

function isTaskBriefItem(value: unknown): boolean {
  return isRecord(value)
    && hasExactKeys(value, ["id", "text", "evidenceBinding"])
    && typeof value.id === "string"
    && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,95}$/.test(value.id)
    && isBoundedTaskBriefText(value.text, 1_024, false)
    && (value.evidenceBinding === "NONE" || value.evidenceBinding === "CURRENT_VERIFICATION");
}

function isTaskBriefItems(value: unknown): value is readonly TaskBriefItem[] {
  if (!Array.isArray(value) || value.length > 32 || !value.every(isTaskBriefItem)) return false;
  const ids = value.map((item) => String((item as Readonly<Record<string, unknown>>).id));
  return new Set(ids).size === ids.length;
}

function isTaskBriefConstraints(value: unknown): boolean {
  return isTaskBriefItems(value)
    && value.every((item) => item.evidenceBinding === "NONE");
}

function assertTaskBriefUpdateParams(params: TaskBriefUpdateParams): void {
  if (!isRecord(params)
    || !hasExactKeys(params, [
      "sessionId",
      "expectedRevision",
      "objective",
      "successCriteria",
      "constraints",
    ])
    || !isCanonicalText(params.sessionId, 160)
    || !isIntegerInRange(params.expectedRevision, 0, Number.MAX_SAFE_INTEGER)
    || !isBoundedTaskBriefText(params.objective, 8_192, false)
    || !isTaskBriefItems(params.successCriteria)
    || !isTaskBriefConstraints(params.constraints)) {
    throw violation(
      "client.params-invalid",
      "task/brief/update requires a bounded task contract and revision",
    );
  }
}

function assertTaskBriefReadResult(
  value: unknown,
  params: TaskBriefReadParams,
  initialized: InitializeResult | undefined,
): TaskBriefReadResult {
  assertTaskBriefReadParams(params);
  if (initialized?.capabilities.taskBrief !== true
    || !isRecord(value)
    || !hasExactKeys(value, [
      "sessionId",
      "revision",
      "objective",
      "successCriteria",
      "constraints",
      "updatedAt",
    ])
    || value.sessionId !== params.sessionId
    || !isIntegerInRange(value.revision, 0, Number.MAX_SAFE_INTEGER)
    || !isBoundedTaskBriefText(value.objective, 8_192, value.revision === 0)
    || !isTaskBriefItems(value.successCriteria)
    || !isTaskBriefConstraints(value.constraints)
    || typeof value.updatedAt !== "string"
    || (value.revision === 0
      ? value.objective !== "" || value.updatedAt !== ""
        || !Array.isArray(value.successCriteria) || value.successCriteria.length !== 0
        || !Array.isArray(value.constraints) || value.constraints.length !== 0
      : !isIsoInstant(value.updatedAt))) {
    throw violation(
      "client.result-invalid",
      "task/brief/read returned an invalid or mismatched task contract",
    );
  }
  return value as unknown as TaskBriefReadResult;
}

function isTaskCriterionEvidence(value: unknown): value is TaskCriterionEvidence {
  if (!isRecord(value)
    || !hasExactKeys(value, [
      "criterionId",
      "status",
      "reasonCode",
      "runId",
      "occurredAt",
      "commandDigest",
      "workspaceDigest",
    ])
    || typeof value.criterionId !== "string"
    || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,95}$/.test(value.criterionId)
    || (value.status !== "VERIFIED" && value.status !== "UNKNOWN")
    || typeof value.reasonCode !== "string"
    || !/^criterion\.[a-z0-9-]+$/.test(value.reasonCode)
    || !isBoundedDisplayText(value.runId, 160, true)
    || (value.occurredAt !== "" && !isIsoInstant(value.occurredAt))
    || typeof value.commandDigest !== "string"
    || typeof value.workspaceDigest !== "string") return false;
  if (value.status === "VERIFIED") {
    return value.reasonCode === "criterion.current-verification"
      && value.runId.length > 0
      && value.occurredAt.length > 0
      && isSha256(value.commandDigest)
      && isSha256(value.workspaceDigest);
  }
  return value.commandDigest === "" && value.workspaceDigest === "";
}

function assertTaskCriterionEvidenceResult(
  value: unknown,
  brief: TaskBriefReadResult,
  evidence: SessionRunEvidenceResult,
): TaskCriterionEvidenceResult {
  const latestRunId = evidence.items.at(-1)?.runId ?? "";
  if (!isRecord(value)
    || !hasExactKeys(value, ["sessionId", "briefRevision", "runId", "criteria"])
    || value.sessionId !== brief.sessionId
    || value.briefRevision !== brief.revision
    || value.runId !== latestRunId
    || !Array.isArray(value.criteria)
    || value.criteria.length !== brief.successCriteria.length
    || !value.criteria.every(isTaskCriterionEvidence)
    || value.criteria.some((item, index) => item.criterionId !== brief.successCriteria[index]?.id)
    || (brief.revision === 0 && (value.runId !== "" || value.criteria.length !== 0))) {
    throw violation(
      "client.result-invalid",
      "session/open returned criterion evidence for a different Task Brief or Run",
    );
  }
  return value as unknown as TaskCriterionEvidenceResult;
}

function assertTaskBriefUpdateResult(
  value: unknown,
  params: TaskBriefUpdateParams,
  initialized: InitializeResult | undefined,
): TaskBriefUpdateResult {
  assertTaskBriefUpdateParams(params);
  if (!isRecord(value)
    || !hasExactKeys(value, ["applied", "brief"])
    || typeof value.applied !== "boolean") {
    throw violation(
      "client.result-invalid",
      "task/brief/update returned an invalid compare-and-set receipt",
    );
  }
  const brief = assertTaskBriefReadResult(
    value.brief,
    { sessionId: params.sessionId },
    initialized,
  );
  if (value.applied
    ? brief.revision !== params.expectedRevision + 1
    : brief.revision === params.expectedRevision) {
    throw violation(
      "client.result-invalid",
      "task/brief/update returned an inconsistent revision",
    );
  }
  return value as unknown as TaskBriefUpdateResult;
}

function assertProductArtifactStageParams(
  params: ProductArtifactStageParams,
  maximumBytes: number,
  maximumChunkBytes: number,
): void {
  if (!isRecord(params)
    || !hasExactKeys(params, [
      "uploadId",
      "kind",
      "scope",
      "sessionId",
      "label",
      "mediaType",
      "totalBytes",
      "sha256",
      "offset",
      "data",
    ])
    || (params.uploadId !== ""
      && !/^product-upload:[a-f0-9]{32}$/u.test(params.uploadId))
    || !isProductArtifactKind(params.kind)
    || (params.scope !== "DRAFT"
      && params.scope !== "SESSION"
      && params.scope !== "WORKSPACE")
    || typeof params.sessionId !== "string"
    || params.sessionId.length > 160
    || ((params.scope === "SESSION") !== (params.sessionId.length > 0))
    || !isBoundedDisplayText(params.label, 512, false)
    || typeof params.mediaType !== "string"
    || !/^[a-z0-9][a-z0-9!#$&^_.+-]{0,126}\/[a-z0-9][a-z0-9!#$&^_.+-]{0,126}$/u
      .test(params.mediaType)
    || !isIntegerInRange(params.totalBytes, 1, maximumBytes)
    || typeof params.sha256 !== "string"
    || !/^[a-f0-9]{64}$/u.test(params.sha256)
    || !isIntegerInRange(params.offset, 0, params.totalBytes - 1)
    || (params.uploadId === "" && params.offset !== 0)
    || typeof params.data !== "string") {
    throw violation(
      "client.params-invalid",
      "product/artifact/stage requires exact bounded upload metadata",
    );
  }
  const decoded = decodeCanonicalBase64(
    params.data,
    "client.params-invalid",
    "product/artifact/stage data is not canonical base64",
  );
  if (decoded.length < 1
    || decoded.length > maximumChunkBytes
    || params.offset + decoded.length > params.totalBytes) {
    throw violation(
      "client.params-invalid",
      "product/artifact/stage chunk exceeds its negotiated byte bounds",
    );
  }
}

function assertProductArtifactStageResult(
  value: unknown,
  params: ProductArtifactStageParams,
  initialized: InitializeResult | undefined,
): ProductArtifactStageResult {
  const capabilities = initialized?.capabilities;
  if (capabilities?.productArtifacts !== true) {
    throw violation(
      "client.result-invalid",
      "Runtime returned Product upload progress without advertising ingress",
    );
  }
  assertProductArtifactStageParams(
    params,
    capabilities.maxProductArtifactBytes,
    capabilities.maxProductArtifactChunkBytes,
  );
  const received = params.offset + decodeCanonicalBase64(params.data).length;
  if (!isRecord(value)
    || !hasExactKeys(value, [
      "uploadId",
      "receivedBytes",
      "complete",
      "artifactId",
      "artifactUri",
      "expiresAt",
      "preview",
    ])
    || typeof value.uploadId !== "string"
    || !/^product-upload:[a-f0-9]{32}$/u.test(value.uploadId)
    || (params.uploadId !== "" && value.uploadId !== params.uploadId)
    || value.receivedBytes !== received
    || typeof value.complete !== "boolean"
    || value.complete !== (received === params.totalBytes)
    || typeof value.artifactId !== "string"
    || typeof value.artifactUri !== "string"
    || typeof value.expiresAt !== "string"
    || !isBoundedContent(value.preview, 2_048)) {
    throw violation(
      "client.result-invalid",
      "product/artifact/stage returned inconsistent upload progress",
    );
  }
  if (value.complete) {
    if (!/^product-artifact:[a-f0-9]{32}$/u.test(value.artifactId)
      || !/^product-artifact:\/\/[a-f0-9]{32}$/u.test(value.artifactUri)
      || value.artifactId.slice("product-artifact:".length)
        !== value.artifactUri.slice("product-artifact://".length)
      || !isIsoInstant(value.expiresAt)) {
      throw violation(
        "client.result-invalid",
        "Committed Product artifact identity is inconsistent",
      );
    }
  } else if (value.artifactId !== ""
    || value.artifactUri !== ""
    || value.expiresAt !== ""
    || value.preview !== "") {
    throw violation(
      "client.result-invalid",
      "Incomplete Product upload exposed committed artifact facts",
    );
  }
  return value as unknown as ProductArtifactStageResult;
}

function assertProductArtifactReadParams(
  params: ProductArtifactReadParams,
  maximumPageBytes: number,
): void {
  if (!isRecord(params)
    || !hasExactKeys(params, ["uri", "offset", "maxBytes"])
    || typeof params.uri !== "string"
    || !/^product-artifact:\/\/[a-f0-9]{32}$/u.test(params.uri)
    || !isIntegerInRange(params.offset, 0, Number.MAX_SAFE_INTEGER)
    || !isIntegerInRange(params.maxBytes, 1, maximumPageBytes)) {
    throw violation(
      "client.params-invalid",
      "product/artifact/read requires an opaque identity and bounded range",
    );
  }
}

function assertProductArtifactPageResult(
  value: unknown,
  params: ProductArtifactReadParams,
  initialized: InitializeResult | undefined,
): ProductArtifactPageResult {
  const capabilities = initialized?.capabilities;
  if (capabilities?.productArtifacts !== true) {
    throw violation(
      "client.result-invalid",
      "Runtime returned a Product artifact page without advertising ingress",
    );
  }
  assertProductArtifactReadParams(
    params,
    capabilities.maxProductArtifactPageBytes,
  );
  if (!isRecord(value)
    || !hasExactKeys(value, [
      "uri",
      "sha256",
      "totalBytes",
      "offset",
      "data",
      "endOfArtifact",
      "expiresAt",
    ])
    || value.uri !== params.uri
    || typeof value.sha256 !== "string"
    || !/^[a-f0-9]{64}$/u.test(value.sha256)
    || !isIntegerInRange(
      value.totalBytes,
      1,
      capabilities.maxProductArtifactBytes,
    )
    || value.offset !== params.offset
    || typeof value.data !== "string"
    || typeof value.endOfArtifact !== "boolean"
    || !isIsoInstant(value.expiresAt)) {
    throw violation(
      "client.result-invalid",
      "product/artifact/read returned invalid integrity facts",
    );
  }
  const decoded = decodeCanonicalBase64(value.data);
  const end = params.offset + decoded.length;
  if (decoded.length < 1
    || decoded.length > params.maxBytes
    || end > value.totalBytes
    || value.endOfArtifact !== (end === value.totalBytes)) {
    throw violation(
      "client.result-invalid",
      "product/artifact/read returned an inconsistent page range",
    );
  }
  return value as unknown as ProductArtifactPageResult;
}

function assertProductArtifactDeleteParams(
  params: ProductArtifactDeleteParams,
): void {
  if (!isRecord(params)
    || !hasExactKeys(params, ["uri"])
    || typeof params.uri !== "string"
    || !/^product-artifact:\/\/[a-f0-9]{32}$/u.test(params.uri)) {
    throw violation(
      "client.params-invalid",
      "product/artifact/delete requires one opaque Product identity",
    );
  }
}

function assertProductArtifactDeleteResult(
  value: unknown,
  params: ProductArtifactDeleteParams,
  initialized: InitializeResult | undefined,
): ProductArtifactDeleteResult {
  assertProductArtifactDeleteParams(params);
  if (initialized?.capabilities.productArtifacts !== true
    || !isRecord(value)
    || !hasExactKeys(value, ["uri", "deleted"])
    || value.uri !== params.uri
    || typeof value.deleted !== "boolean") {
    throw violation(
      "client.result-invalid",
      "product/artifact/delete returned an invalid receipt",
    );
  }
  return value as unknown as ProductArtifactDeleteResult;
}

function assertWorkspaceReferenceSearchParams(
  params: WorkspaceReferenceSearchParams,
  maximum: number,
): void {
  if (!isRecord(params)
    || !hasExactKeys(params, ["sessionId", "query", "kinds", "limit"])
    || !isBoundedDisplayText(params.sessionId, 160, true)
    || !isBoundedDisplayText(params.query, 256, false)
    || !Array.isArray(params.kinds)
    || params.kinds.length < 1
    || params.kinds.length > 2
    || new Set(params.kinds).size !== params.kinds.length
    || params.kinds.some((kind) => kind !== "FILE" && kind !== "DIRECTORY")
    || !isIntegerInRange(params.limit, 1, maximum)) {
    throw violation(
      "client.params-invalid",
      "workspace/reference/search requires a bounded query, closed kinds and limit",
    );
  }
}

function assertWorkspaceReferenceSearchSessionParams(
  params: WorkspaceReferenceSearchSessionParams,
  maximum: number,
): void {
  if (!isRecord(params)
    || !hasExactKeys(params, ["sessionId", "searchSessionId", "query", "kinds", "limit"])
    || !isBoundedDisplayText(params.sessionId, 160, true)
    || typeof params.searchSessionId !== "string"
    || !/^workspace-search:[a-f0-9]{32}$/u.test(params.searchSessionId)) {
    throw violation(
      "client.params-invalid",
      "workspace reference search session requires one opaque Product identity",
    );
  }
  assertWorkspaceReferenceSearchParams({
    sessionId: params.sessionId,
    query: params.query,
    kinds: params.kinds,
    limit: params.limit,
  }, maximum);
}

function assertWorkspaceReferenceSearchSessionStopParams(
  params: WorkspaceReferenceSearchSessionStopParams,
): void {
  if (!isRecord(params)
    || !hasExactKeys(params, ["sessionId", "searchSessionId"])
    || !isBoundedDisplayText(params.sessionId, 160, true)
    || typeof params.searchSessionId !== "string"
    || !/^workspace-search:[a-f0-9]{32}$/u.test(params.searchSessionId)) {
    throw violation(
      "client.params-invalid",
      "workspace reference search session stop requires one opaque Product identity",
    );
  }
}

function assertWorkspaceReferenceSearchSessionStopResult(
  value: unknown,
  params: WorkspaceReferenceSearchSessionStopParams,
  initialized: InitializeResult | undefined,
): WorkspaceReferenceSearchSessionStopResult {
  assertWorkspaceReferenceSearchSessionStopParams(params);
  if (initialized?.capabilities.workspaceReferences !== true
    || !isRecord(value)
    || !hasExactKeys(value, ["searchSessionId", "stopped"])
    || value.searchSessionId !== params.searchSessionId
    || typeof value.stopped !== "boolean") {
    throw violation(
      "client.result-invalid",
      "workspace reference search session returned an invalid release receipt",
    );
  }
  return value as unknown as WorkspaceReferenceSearchSessionStopResult;
}

function assertWorkspaceReferenceSearchResult(
  value: unknown,
  params: WorkspaceReferenceSearchParams,
  initialized: InitializeResult | undefined,
): WorkspaceReferenceSearchResult {
  const maximum = initialized?.capabilities.maxWorkspaceReferenceResults;
  if (initialized?.capabilities.workspaceReferences !== true
    || maximum === undefined) {
    throw violation(
      "client.result-invalid",
      "Runtime returned workspace references without advertising the capability",
    );
  }
  assertWorkspaceReferenceSearchParams(params, maximum);
  if (!isRecord(value)
    || !hasExactKeys(value, [
      "query",
      "coverage",
      "totalMatches",
      "truncated",
      "truncationReasons",
      "candidates",
    ])
    || value.query !== params.query
    || (value.coverage !== "COMPLETE" && value.coverage !== "PARTIAL")
    || !isIntegerInRange(value.totalMatches, 0, Number.MAX_SAFE_INTEGER)
    || typeof value.truncated !== "boolean"
    || !Array.isArray(value.truncationReasons)
    || value.truncationReasons.length > 16
    || value.truncationReasons.some((reason) =>
      typeof reason !== "string" || !/^[A-Z][A-Z0-9_]{0,63}$/u.test(reason))
    || !Array.isArray(value.candidates)
    || value.candidates.length > params.limit
    || value.candidates.length > maximum
    || value.totalMatches < value.candidates.length
    || (value.coverage === "PARTIAL"
      && (!value.truncated || value.truncationReasons.length === 0))
    || (!value.truncated && (value.totalMatches !== value.candidates.length
      || value.truncationReasons.length !== 0))) {
    throw violation(
      "client.result-invalid",
      "workspace/reference/search returned an inconsistent bounded result",
    );
  }
  const identities = new Set<string>();
  for (const candidate of value.candidates) {
    if (!isRecord(candidate)
      || !hasExactKeys(candidate, ["id", "kind", "path", "label", "bytes"])
      || typeof candidate.id !== "string"
      || !/^workspace-ref:[a-f0-9]{64}$/u.test(candidate.id)
      || (candidate.kind !== "FILE" && candidate.kind !== "DIRECTORY")
      || !params.kinds.includes(candidate.kind)
      || !isWorkspaceRelativePath(candidate.path)
      || !isBoundedDisplayText(candidate.label, 512, false)
      || !isIntegerInRange(candidate.bytes, -1, Number.MAX_SAFE_INTEGER)
      || (candidate.kind === "FILE"
        ? candidate.bytes < 0
        : candidate.bytes !== -1)
      || identities.has(candidate.id)) {
      throw violation(
        "client.result-invalid",
        "workspace/reference/search returned an invalid candidate",
      );
    }
    identities.add(candidate.id);
  }
  return value as unknown as WorkspaceReferenceSearchResult;
}

function assertSkillCatalogSearchParams(
  params: SkillCatalogSearchParams,
  maximum: number,
): void {
  if (!isRecord(params)
    || !hasExactKeys(params, ["query", "limit"])
    || !isBoundedDisplayText(params.query, 256, true)
    || !isIntegerInRange(params.limit, 1, maximum)) {
    throw violation(
      "client.params-invalid",
      "skill/catalog/search requires a bounded optional query and limit",
    );
  }
}

function assertSkillCatalogSearchResult(
  value: unknown,
  params: SkillCatalogSearchParams,
  initialized: InitializeResult | undefined,
): SkillCatalogSearchResult {
  const maximum = initialized?.capabilities.maxSkillResults;
  if (initialized?.capabilities.agentSkills !== true
    || maximum === undefined) {
    throw violation(
      "client.result-invalid",
      "Runtime returned Agent Skills without advertising the capability",
    );
  }
  assertSkillCatalogSearchParams(params, maximum);
  if (!isRecord(value)
    || !hasExactKeys(value, [
      "query",
      "catalogDigest",
      "coverage",
      "totalMatches",
      "truncated",
      "truncationReasons",
      "candidates",
    ])
    || value.query !== params.query
    || typeof value.catalogDigest !== "string"
    || !/^[a-f0-9]{64}$/u.test(value.catalogDigest)
    || (value.coverage !== "COMPLETE" && value.coverage !== "PARTIAL")
    || !isIntegerInRange(value.totalMatches, 0, Number.MAX_SAFE_INTEGER)
    || typeof value.truncated !== "boolean"
    || !Array.isArray(value.truncationReasons)
    || value.truncationReasons.length > 16
    || value.truncationReasons.some((reason) =>
      typeof reason !== "string" || !/^[A-Z][A-Z0-9_]{0,63}$/u.test(reason))
    || !Array.isArray(value.candidates)
    || value.candidates.length > params.limit
    || value.candidates.length > maximum
    || value.totalMatches < value.candidates.length
    || (!value.truncated && value.totalMatches !== value.candidates.length)
    || (value.coverage === "PARTIAL"
      && value.truncationReasons.length === 0)
    || (value.coverage === "COMPLETE" && !value.truncated
      && value.truncationReasons.length !== 0)
    || (value.truncated && value.truncationReasons.length === 0)) {
    throw violation(
      "client.result-invalid",
      "skill/catalog/search returned an inconsistent bounded result",
    );
  }
  const identities = new Set<string>();
  const names = new Set<string>();
  for (const candidate of value.candidates) {
    if (!isRecord(candidate)
      || !hasExactKeys(candidate, [
        "id",
        "skillId",
        "label",
        "description",
        "version",
        "packageDigest",
        "scope",
        "resourceCount",
      ])
      || typeof candidate.id !== "string"
      || !/^skill-ref:[a-f0-9]{64}$/u.test(candidate.id)
      || typeof candidate.skillId !== "string"
      || !/^[a-z0-9]+(?:-[a-z0-9]+)*$/u.test(candidate.skillId)
      || candidate.skillId.length > 64
      || !isBoundedDisplayText(candidate.label, 128, false)
      || !isBoundedDisplayText(candidate.description, 1_024, false)
      || !isBoundedDisplayText(candidate.version, 128, false)
      || typeof candidate.packageDigest !== "string"
      || !/^[a-f0-9]{64}$/u.test(candidate.packageDigest)
      || (candidate.scope !== "PROJECT" && candidate.scope !== "USER")
      || !isIntegerInRange(candidate.resourceCount, 0, 10_000)
      || identities.has(candidate.id)
      || names.has(candidate.skillId)) {
      throw violation(
        "client.result-invalid",
        "skill/catalog/search returned an invalid candidate",
      );
    }
    identities.add(candidate.id);
    names.add(candidate.skillId);
  }
  return value as unknown as SkillCatalogSearchResult;
}

function assertWorkspaceFileOpenParams(params: WorkspaceFileOpenParams, maximumLines: number, maximumBytes: number): void {
  if (!isRecord(params)
    || !hasExactKeys(params, ["sessionId", "path", "startLine", "maxLines", "maxBytes"])
    || !isBoundedDisplayText(params.sessionId, 160, true)
    || !isBoundedDisplayText(params.path, 4096, false)
    || /[\u0000-\u001f\u007f]/u.test(params.path)
    || !isIntegerInRange(params.startLine, 1, 2_147_483_647)
    || !isIntegerInRange(params.maxLines, 1, maximumLines)
    || !isIntegerInRange(params.maxBytes, 1, maximumBytes)) {
    throw violation("client.params-invalid", "workspace/file/open requires a path and bounded window");
  }
}

function assertWorkspaceFilePreviewParams(
  params: WorkspaceFilePreviewParams,
  maximumLines: number,
  maximumBytes: number,
): void {
  if (!isRecord(params)
    || !hasExactKeys(params, [
      "sessionId",
      "referenceId",
      "path",
      "startLine",
      "maxLines",
      "maxBytes",
    ])
    || !isBoundedDisplayText(params.sessionId, 160, true)
    || typeof params.referenceId !== "string"
    || !/^workspace-ref:[a-f0-9]{64}$/u.test(params.referenceId)
    || !isWorkspaceRelativePath(params.path)
    || !isIntegerInRange(params.startLine, 1, Number.MAX_SAFE_INTEGER)
    || !isIntegerInRange(params.maxLines, 1, maximumLines)
    || !isIntegerInRange(params.maxBytes, 1, maximumBytes)) {
    throw violation(
      "client.params-invalid",
      "workspace/file/preview requires an integrity-bound file and bounded window",
    );
  }
}

function assertWorkspaceFilePreviewResult(
  value: unknown,
  params: WorkspaceFilePreviewParams,
  initialized: InitializeResult | undefined,
): WorkspaceFilePreviewResult {
  const capabilities = initialized?.capabilities;
  if (capabilities?.workspaceFilePreview !== true) {
    throw violation(
      "client.result-invalid",
      "Runtime returned a workspace preview without advertising the capability",
    );
  }
  assertWorkspaceFilePreviewParams(
    params,
    capabilities.maxWorkspacePreviewLines,
    capabilities.maxWorkspacePreviewBytes,
  );
  if (!isRecord(value)
    || !hasExactKeys(value, [
      "referenceId",
      "path",
      "sha256",
      "totalBytes",
      "startLine",
      "endLine",
      "totalLines",
      "truncated",
      "content",
    ])
    || value.referenceId !== params.referenceId
    || value.path !== params.path
    || typeof value.sha256 !== "string"
    || !/^[a-f0-9]{64}$/u.test(value.sha256)
    || !isIntegerInRange(value.totalBytes, 0, Number.MAX_SAFE_INTEGER)
    || !isIntegerInRange(value.startLine, 1, Number.MAX_SAFE_INTEGER)
    || !isIntegerInRange(value.endLine, 0, Number.MAX_SAFE_INTEGER)
    || !isIntegerInRange(value.totalLines, 0, Number.MAX_SAFE_INTEGER)
    || value.endLine > value.totalLines
    || value.startLine !== Math.min(params.startLine, value.totalLines + 1)
    || value.endLine - value.startLine + 1 > params.maxLines
    || (value.endLine > 0 && value.endLine < value.startLine - 1)
    || typeof value.truncated !== "boolean"
    || typeof value.content !== "string"
    || UTF8.encode(value.content).length > params.maxBytes) {
    throw violation(
      "client.result-invalid",
      "workspace/file/preview returned inconsistent integrity or window facts",
    );
  }
  return value as unknown as WorkspaceFilePreviewResult;
}

function assertManagedWorktreeCreateResult(
  value: unknown,
  params: ManagedWorktreeCreateParams,
  initialized: InitializeResult | undefined,
): ManagedWorktreeCreateResult {
  if (initialized?.capabilities.managedWorktrees !== true
    || !isRecord(value)
    || !hasExactKeys(value, [
      "sessionId",
      "workspacePath",
      "repositoryRoot",
      "baseBranch",
      "baseCommit",
      "sourceDirty",
    ])
    || value.sessionId !== params.sessionId
    || !isAbsoluteDisplayPath(value.workspacePath)
    || !isAbsoluteDisplayPath(value.repositoryRoot)
    || !isBoundedDisplayText(value.baseBranch, 512, true)
    || typeof value.baseCommit !== "string"
    || !/^[a-f0-9]{40,64}$/u.test(value.baseCommit)
    || typeof value.sourceDirty !== "boolean") {
    throw violation(
      "client.result-invalid",
      "Runtime returned invalid managed-worktree identity",
    );
  }
  return value as unknown as ManagedWorktreeCreateResult;
}

function isAbsoluteDisplayPath(value: unknown): value is string {
  return isBoundedDisplayText(value, 8_192, false)
    && (value.startsWith("/") || value.startsWith("\\\\") || /^[A-Za-z]:[\\/]/u.test(value));
}

function assertTerminalSnapshot(value: unknown, sessionId?: string): TerminalSnapshot {
  if (!isRecord(value)
    || !hasExactKeys(value, ["terminalId", "sessionId", "title", "status", "outputCursor", "exitCode"])
    || typeof value.terminalId !== "string" || value.terminalId.trim().length === 0
    || value.terminalId.length > 160
    || typeof value.sessionId !== "string" || value.sessionId.trim().length === 0
    || value.sessionId.length > 160
    || (sessionId !== undefined && value.sessionId !== sessionId)
    || typeof value.title !== "string" || value.title.trim().length === 0 || value.title.length > 160
    || (value.status !== "RUNNING" && value.status !== "EXITED")
    || !isIntegerInRange(value.outputCursor, 0, Number.MAX_SAFE_INTEGER)
    || !isIntegerInRange(value.exitCode, -1, Number.MAX_SAFE_INTEGER)
    || (value.status === "RUNNING" && value.exitCode !== -1)
    || (value.status === "EXITED" && value.exitCode < 0)) {
      throw invalidTerminalResult();
  }
  return value as unknown as TerminalSnapshot;
}

function assertTerminalListResult(
  value: unknown,
  params: TerminalListParams,
  initialized: InitializeResult | undefined,
): TerminalListResult {
  const capabilities = requireTerminalCapabilities(initialized);
  if (!isRecord(value) || !hasExactKeys(value, ["terminals"])
    || !Array.isArray(value.terminals)
    || value.terminals.length > capabilities.maxTerminalSessions) {
    throw invalidTerminalResult();
  }
  const identities = new Set<string>();
  for (const item of value.terminals) {
    const terminal = assertTerminalSnapshot(item, params.sessionId);
    if (identities.has(terminal.terminalId)) {
      throw invalidTerminalResult();
    }
    identities.add(terminal.terminalId);
  }
  return value as unknown as TerminalListResult;
}

function assertTerminalOutputResult(
  value: unknown,
  terminal: TerminalSnapshot,
  requestedCursor: number,
  maxCharacters: number,
): void {
  if (!isRecord(value) || typeof value.output !== "string" || value.output.length > maxCharacters
    || !isIntegerInRange(value.nextCursor, 0, terminal.outputCursor)
    || typeof value.truncated !== "boolean") {
    throw invalidTerminalResult();
  }
  const start = value.nextCursor - value.output.length;
  if (start < requestedCursor || value.truncated !== (start > requestedCursor)) {
    throw invalidTerminalResult();
  }
}

function assertTerminalOpenResult(
  value: unknown,
  params: TerminalOpenParams,
  initialized: InitializeResult | undefined,
): TerminalOpenResult {
  const capabilities = requireTerminalCapabilities(initialized);
  if (!isRecord(value) || !hasExactKeys(value, ["terminal", "output", "nextCursor", "truncated"])) {
    throw invalidTerminalResult();
  }
  const terminal = assertTerminalSnapshot(value.terminal, params.sessionId);
  assertTerminalOutputResult(value, terminal, 0, capabilities.maxTerminalReadCharacters);
  return value as unknown as TerminalOpenResult;
}

function assertTerminalReadResult(
  value: unknown,
  params: TerminalReadParams,
  initialized: InitializeResult | undefined,
): TerminalReadResult {
  requireTerminalCapabilities(initialized);
  if (!isRecord(value) || !hasExactKeys(value, ["terminal", "output", "nextCursor", "truncated"])) {
    throw invalidTerminalResult();
  }
  const terminal = assertTerminalSnapshot(value.terminal);
  if (terminal.terminalId !== params.terminalId) {
    throw invalidTerminalResult();
  }
  assertTerminalOutputResult(value, terminal, params.cursor, params.maxCharacters);
  return value as unknown as TerminalReadResult;
}

function assertTerminalWriteResult(value: unknown, params: TerminalWriteParams): TerminalWriteResult {
  if (!isRecord(value) || !hasExactKeys(value, ["terminalId", "accepted"])
    || value.terminalId !== params.terminalId || typeof value.accepted !== "boolean") {
    throw invalidTerminalResult();
  }
  return value as unknown as TerminalWriteResult;
}

function assertTerminalResizeResult(value: unknown, params: TerminalResizeParams): TerminalResizeResult {
  if (!isRecord(value) || !hasExactKeys(value, ["terminalId", "columns", "rows", "accepted"])
    || value.terminalId !== params.terminalId || value.columns !== params.columns || value.rows !== params.rows
    || typeof value.accepted !== "boolean") {
    throw invalidTerminalResult();
  }
  return value as unknown as TerminalResizeResult;
}

function assertTerminalCloseResult(value: unknown, params: TerminalCloseParams): TerminalCloseResult {
  if (!isRecord(value) || !hasExactKeys(value, ["terminalId", "closed"])
    || value.terminalId !== params.terminalId || typeof value.closed !== "boolean") {
    throw invalidTerminalResult();
  }
  return value as unknown as TerminalCloseResult;
}

function isProductUiPreferences(value: unknown): boolean {
  return isRecord(value)
    && hasExactKeys(value, [
      "theme",
      "locale",
      "notifyWhenUnfocused",
      "sessionWidth",
      "reviewWidth",
      "lastDetailTab",
      "transcriptMode",
    ])
    && (value.theme === "SYSTEM"
      || value.theme === "LIGHT"
      || value.theme === "DARK")
    && typeof value.locale === "string"
    && value.locale.length <= 32
    && (value.locale.length === 0
      || /^[A-Za-z]{2,8}(?:[_-][A-Za-z0-9]{2,8})*$/u.test(value.locale))
    && typeof value.notifyWhenUnfocused === "boolean"
    && isIntegerInRange(value.sessionWidth, 160, 480)
    && isIntegerInRange(value.reviewWidth, 280, 960)
    && (value.lastDetailTab === "CHANGES"
      || value.lastDetailTab === "DIFF"
      || value.lastDetailTab === "FILES"
      || value.lastDetailTab === "VERIFICATION"
      || value.lastDetailTab === "EVIDENCE"
      || value.lastDetailTab === "OUTPUT")
    && (value.transcriptMode === "NORMAL"
      || value.transcriptMode === "SUMMARY"
      || value.transcriptMode === "DIAGNOSTICS");
}

function isProductPromptDraft(value: unknown): value is ProductPromptDraft {
  if (!isRecord(value)
    || !hasExactKeys(value, [
      "version",
      "parts",
      "attachments",
      "metadata",
    ])
    || value.version !== 1
    || !Array.isArray(value.parts)
    || value.parts.length > 256
    || !Array.isArray(value.attachments)
    || value.attachments.length > 32
    || !isBoundedStringMap(value.metadata, 32, 128, 1_024, 8_192)) {
    return false;
  }
  let characters = 0;
  for (const part of value.parts) {
    if (!isRecord(part)
      || !hasExactKeys(part, [
        "kind",
        "text",
        "referenceType",
        "referenceId",
        "referenceLabel",
        "attributes",
      ])
      || (part.kind !== "TEXT" && part.kind !== "REFERENCE")
      || !isBoundedContent(part.text, 65_536)
      || typeof part.referenceType !== "string"
      || part.referenceType.length > 64
      || typeof part.referenceId !== "string"
      || part.referenceId.length > 256
      || !isBoundedDisplayText(part.referenceLabel, 512, true)
      || !isBoundedStringMap(part.attributes, 24, 64, 4_096, 32_768)
      || (part.kind === "TEXT"
        ? part.text.length === 0
          || part.referenceType.length !== 0
          || part.referenceId.length !== 0
          || part.referenceLabel.length !== 0
          || Object.keys(part.attributes).length !== 0
        : part.text.length !== 0
          || part.referenceType.length === 0
          || part.referenceId.length === 0
          || part.referenceLabel.length === 0)) {
      return false;
    }
    characters += part.text.length
      + part.referenceType.length
      + part.referenceId.length
      + part.referenceLabel.length
      + Object.entries(part.attributes).reduce(
        (total, [key, item]) => total + key.length + item.length,
        0,
      );
  }
  for (const attachment of value.attachments) {
    if (!isRecord(attachment)
      || !hasExactKeys(attachment, [
        "id",
        "kind",
        "label",
        "mediaType",
        "bytes",
        "artifactUri",
        "preview",
      ])
      || typeof attachment.id !== "string"
      || !/^product-artifact:[a-f0-9]{32}$/u.test(attachment.id)
      || !isProductArtifactKind(attachment.kind)
      || !isBoundedDisplayText(attachment.label, 512, false)
      || typeof attachment.mediaType !== "string"
      || !/^[a-z0-9][a-z0-9!#$&^_.+-]{0,126}\/[a-z0-9][a-z0-9!#$&^_.+-]{0,126}$/u
        .test(attachment.mediaType)
      || !isIntegerInRange(
        attachment.bytes,
        1,
        16 * 1_024 * 1_024,
      )
      || typeof attachment.artifactUri !== "string"
      || !/^product-artifact:\/\/[a-f0-9]{32}$/u
        .test(attachment.artifactUri)
      || attachment.id.slice("product-artifact:".length)
        !== attachment.artifactUri.slice("product-artifact://".length)
      || !isBoundedContent(attachment.preview, 2_048)) {
      return false;
    }
    characters += attachment.label.length
      + attachment.mediaType.length
      + attachment.artifactUri.length
      + attachment.preview.length;
  }
  return characters <= 262_144;
}

function isProductArtifactKind(value: unknown): value is string {
  return value === "pasted-text"
    || value === "image"
    || value === "binary"
    || value === "report";
}

function isProductPromptSubmission(
  value: unknown,
): value is ProductPromptSubmission {
  return isProductPromptDraft(value)
    && (value.parts.length > 0 || value.attachments.length > 0);
}

function isBoundedStringMap(
  value: unknown,
  maximumEntries: number,
  maximumKey: number,
  maximumValue: number,
  maximumCharacters: number,
): value is Readonly<Record<string, string>> {
  if (!isRecord(value)
    || Object.keys(value).length > maximumEntries) return false;
  let characters = 0;
  for (const [key, item] of Object.entries(value)) {
    if (!isBoundedText(key, maximumKey)
      || !isBoundedContent(item, maximumValue)) return false;
    characters += key.length + item.length;
  }
  return characters <= maximumCharacters;
}

function assertNegotiatedCapabilities(
  value: InitializeResult,
  offered: ClientCapabilities,
): void {
  for (const name of [
    "assistantDeltas",
    "approvalRequests",
    "questionRequests",
    "artifactRanges",
    "workspaceDiffPages",
  ] as const) {
    if (value.negotiated[name] && !offered[name]) {
      throw violation(
        "client.capability-escalation",
        `Runtime negotiated unoffered capability ${name}`,
      );
    }
    if (value.negotiated[name] && !value.capabilities[name]) {
      throw violation(
        "client.capability-inconsistent",
        `Runtime negotiated unsupported capability ${name}`,
      );
    }
  }
}

function assertRunStartedResult(value: unknown): RunStartedResult {
  if (!isRecord(value)
    || !hasExactKeys(value, ["runId", "inputId", "outcome"])
    || !isBoundedText(value.runId, 160)
    || !isBoundedText(value.inputId, 160)
    || (value.outcome !== "STARTED"
      && value.outcome !== "ALREADY_COMMITTED")) {
    throw violation(
      "client.result-invalid",
      "run/start returned no valid run/input identity and outcome",
    );
  }
  return value as unknown as RunStartedResult;
}

function assertAcknowledgement(value: unknown): Acknowledgement {
  if (!isRecord(value)
    || !hasExactKeys(value, ["accepted", "reason"])
    || typeof value.accepted !== "boolean"
    || !isBoundedText(value.reason, 1_024)) {
    throw violation(
      "client.result-invalid",
      "Control method returned an invalid acknowledgement",
    );
  }
  return value as unknown as Acknowledgement;
}

function normalizedInputId(value: string): string {
  // AppProtocolValues.text uses Java String.trim, which removes only <= U+0020.
  return value.replace(/^[\u0000-\u0020]+|[\u0000-\u0020]+$/gu, "");
}

function assertRunInputReceipt(
  value: unknown,
  expectedInputId: string,
): RunInputReceipt {
  if (!isRecord(value)
    || !hasExactKeys(value, ["accepted", "reason", "inputId", "placement"])
    || typeof value.accepted !== "boolean"
    || !isBoundedText(value.reason, 1_024)
    || !isBoundedText(value.inputId, 160)
    || value.inputId !== normalizedInputId(expectedInputId)
    || (value.placement !== "STEERING" && value.placement !== "FOLLOW_UP")) {
    throw violation(
      "client.result-invalid",
      "Run input control returned an invalid identity receipt",
    );
  }
  return value as unknown as RunInputReceipt;
}

function assertApprovalRespondParams(params: ApprovalRespondParams): void {
  if (!isBoundedText(params.approvalId, 160)
    || (params.outcome !== "APPROVED" && params.outcome !== "DENIED")
    || (params.scope !== "ONCE"
      && params.scope !== "SESSION"
      && params.scope !== "PROJECT")
    || (params.outcome === "DENIED" && params.scope !== "ONCE")
    || !isBoundedDisplayText(params.actor, 160, false)
    || !isApprovalReason(params.reason)) {
    throw new TypeError("approval response must contain a valid exact decision and scope");
  }
}

function assertQuestionAnswerParams(params: QuestionAnswerParams): void {
  // Human content follows CodeQuestionProvider's Java String.isBlank/NUL bounds, without normalization.
  if (!isBoundedText(params.interactionId, 160)
    || !isBoundedContent(params.answer, 4_096)
    || params.answer.includes("\0")
    || /^[\u0009-\u000d\u001c-\u0020\u1680\u2000-\u2006\u2008-\u200a\u2028\u2029\u205f\u3000]*$/u.test(params.answer)) {
    throw new TypeError("question answer must identify one pending interaction and contain bounded text");
  }
}

function assertApprovalGrantListParams(params: ApprovalGrantListParams): void {
  if (!isBoundedText(params.sessionId, 160)) {
    throw new TypeError("sessionId must identify one approval-grant owner");
  }
}

function assertApprovalGrantRevokeParams(
  params: ApprovalGrantRevokeParams,
): void {
  assertApprovalGrantListParams(params);
  if (!/^grant_[a-f0-9]{32}$/u.test(params.scopeId)) {
    throw new TypeError("scopeId must be a Runtime-issued approval grant");
  }
}

function assertApprovalGrantListResult(
  value: unknown,
  params: ApprovalGrantListParams,
): ApprovalGrantListResult {
  if (!isRecord(value)
    || !hasExactKeys(value, ["sessionId", "grants"])
    || value.sessionId !== params.sessionId
    || !Array.isArray(value.grants)
    || value.grants.length > 128) {
    throw violation(
      "client.result-invalid",
      "approval/grant/list returned invalid bounded Session grants",
    );
  }
  const identities = new Set<string>();
  for (const grant of value.grants) {
    if (!isRecord(grant)
      || !hasExactKeys(grant, [
        "scopeId",
        "kind",
        "label",
        "actor",
        "grantedAt",
        "lifetime",
      ])
      || typeof grant.scopeId !== "string"
      || !/^grant_[a-f0-9]{32}$/u.test(grant.scopeId)
      || identities.has(grant.scopeId)
      || (grant.kind !== "TOOL" && grant.kind !== "EXACT_CALL")
      || !isBoundedText(grant.label, 512)
      || containsUnsafeDisplayCharacters(grant.label)
      || !isBoundedText(grant.actor, 160)
      || containsUnsafeDisplayCharacters(grant.actor)
      || !isIsoInstant(grant.grantedAt)
      || (grant.lifetime !== "RUNTIME_SESSION"
        && grant.lifetime !== "PROJECT")) {
      throw violation(
        "client.result-invalid",
        "approval/grant/list returned a malformed grant receipt",
      );
    }
    identities.add(grant.scopeId);
  }
  return value as unknown as ApprovalGrantListResult;
}

function assertApprovalGrantRevokeResult(
  value: unknown,
  params: ApprovalGrantRevokeParams,
): ApprovalGrantRevokeResult {
  if (!isRecord(value)
    || !hasExactKeys(value, ["sessionId", "scopeId", "revoked"])
    || value.sessionId !== params.sessionId
    || value.scopeId !== params.scopeId
    || typeof value.revoked !== "boolean") {
    throw violation(
      "client.result-invalid",
      "approval/grant/revoke returned a mismatched receipt",
    );
  }
  return value as unknown as ApprovalGrantRevokeResult;
}

function assertShutdownResult(value: unknown): ShutdownResult {
  if (!isRecord(value)
    || !hasExactKeys(value, ["accepted"])
    || value.accepted !== true) {
    throw violation(
      "client.result-invalid",
      "runtime/shutdown did not return an accepted result",
    );
  }
  return value as unknown as ShutdownResult;
}

function assertArtifactPageResult(
  value: unknown,
  params: ArtifactReadParams,
  initialized: InitializeResult | undefined,
): ArtifactPageResult {
  const maximum = initialized?.capabilities.maxArtifactPageBytes;
  if (maximum === undefined
    || !isRecord(value)
    || !hasExactKeys(value, [
      "uri",
      "digest",
      "totalBytes",
      "offset",
      "encoding",
      "data",
      "endOfArtifact",
    ])
    || value.uri !== params.uri
    || typeof value.uri !== "string"
    || !/^artifact:\/\/[a-f0-9]{32}$/.test(value.uri)
    || typeof value.digest !== "string"
    || !/^[a-f0-9]{64}$/.test(value.digest)
    || !isIntegerInRange(value.totalBytes, 0, Number.MAX_SAFE_INTEGER)
    || value.offset !== params.offset
    || !isIntegerInRange(value.offset, 0, Number.MAX_SAFE_INTEGER)
    || value.encoding !== "base64"
    || typeof value.data !== "string"
    || typeof value.endOfArtifact !== "boolean") {
    throw violation("client.result-invalid", "artifact/read returned an invalid page");
  }
  const decoded = decodeCanonicalBase64(value.data);
  const end = (value.offset as number) + decoded.length;
  if (decoded.length > params.maxBytes
    || decoded.length > maximum
    || end > (value.totalBytes as number)
    || value.endOfArtifact !== (end === value.totalBytes)
    || (decoded.length === 0 && !value.endOfArtifact)) {
    throw violation(
      "client.result-invalid",
      "artifact/read page range is inconsistent",
    );
  }
  return value as unknown as ArtifactPageResult;
}

function isDiffEntry(
  entry: unknown,
): entry is WorkspaceDiffResult["entries"][number] {
  return isRecord(entry)
    && hasExactKeys(entry, [
      "path",
      "baselineDigest",
      "digest",
      "additions",
      "deletions",
      "patchUri",
      "patchDigest",
      "patchBytes",
      "patchAvailable",
      "unavailableReasonCode",
      "unavailableReason",
    ])
    && isBoundedText(entry.path, 4_096)
    && typeof entry.baselineDigest === "string"
    && (entry.baselineDigest === "absent"
      || /^[a-f0-9]{64}$/.test(entry.baselineDigest))
    && typeof entry.digest === "string"
    && (entry.digest === "absent" || /^[a-f0-9]{64}$/.test(entry.digest))
    && entry.baselineDigest !== entry.digest
    && typeof entry.patchAvailable === "boolean"
    && typeof entry.patchUri === "string"
    && typeof entry.patchDigest === "string"
    && isIntegerInRange(entry.patchBytes, 0, 16 * 1_024 * 1_024)
    && typeof entry.unavailableReasonCode === "string"
    && entry.unavailableReasonCode.length <= 128
    && typeof entry.unavailableReason === "string"
    && entry.unavailableReason.length <= 256
    && (entry.patchAvailable
      ? isIntegerInRange(entry.additions, 0, Number.MAX_SAFE_INTEGER)
        && isIntegerInRange(entry.deletions, 0, Number.MAX_SAFE_INTEGER)
        && /^artifact:\/\/[a-f0-9]{32}$/.test(entry.patchUri)
        && /^[a-f0-9]{64}$/.test(entry.patchDigest)
        && entry.patchBytes >= 1
        && entry.unavailableReasonCode.length === 0
        && entry.unavailableReason.length === 0
      : entry.additions === -1
        && entry.deletions === -1
        && entry.patchUri.length === 0
        && entry.patchDigest.length === 0
        && entry.patchBytes === 0
        && /^[a-z][a-z0-9]*(?:[.-][a-z0-9]+)*$/.test(entry.unavailableReasonCode)
        && entry.unavailableReason.trim().length > 0);
}

function assertWorkspaceDiffResult(
  value: unknown,
  params: WorkspaceDiffParams,
  initialized: InitializeResult | undefined,
): WorkspaceDiffResult {
  const maximum = initialized?.capabilities.maxDiffEntries;
  if (maximum === undefined
    || !isRecord(value)
    || !hasExactKeys(value, [
      "runId",
      "cursor",
      "entries",
      "nextCursor",
      "totalEntries",
      "truncated",
    ])
    || value.runId !== params.runId
    || value.cursor !== params.cursor
    || !Array.isArray(value.entries)
    || !isIntegerInRange(value.cursor, 0, Number.MAX_SAFE_INTEGER)
    || !isIntegerInRange(value.totalEntries, 0, Number.MAX_SAFE_INTEGER)
    || (!isIntegerInRange(value.nextCursor, 0, Number.MAX_SAFE_INTEGER)
      && value.nextCursor !== -1)
    || typeof value.truncated !== "boolean"
    || value.entries.length > params.maxEntries
    || value.entries.length > maximum) {
    throw violation(
      "client.result-invalid",
      "workspace/diff returned an invalid page",
    );
  }
  for (const entry of value.entries) {
    if (!isDiffEntry(entry)) {
      throw violation(
        "client.result-invalid",
        "workspace/diff returned an invalid entry",
      );
    }
  }
  const expected = (value.cursor as number) + value.entries.length;
  const total = value.totalEntries as number;
  if (expected > total
    || value.nextCursor !== (expected < total ? expected : -1)) {
    throw violation(
      "client.result-invalid",
      "workspace/diff cursor is inconsistent",
    );
  }
  return value as unknown as WorkspaceDiffResult;
}

function assertRemoteError(id: string | null, value: unknown): AppRemoteError {
  if (!isRecord(value)
    || !hasExactKeys(value, ["code", "message", "data"])
    || !Number.isSafeInteger(value.code)
    || !isBoundedText(value.message, 2_048)
    || !isRecord(value.data)
    || !hasExactKeys(value.data, ["reasonCode"])
    || typeof value.data.reasonCode !== "string"
    || !APP_ERROR_REASON_SET.has(value.data.reasonCode)) {
    throw violation(
      "client.error-invalid",
      "Server returned an invalid error envelope",
    );
  }
  return new AppRemoteError(
    id,
    value.code as number,
    value.data.reasonCode as (typeof APP_ERROR_REASONS)[number],
    value.message,
  );
}

function assertAppEvent(value: unknown): AppEvent {
  if (!isRecord(value)) {
    throw violation("client.event-invalid", "run/event params are not an object");
  }
  assertExactKeys(value, [
    "schemaVersion",
    "eventId",
    "sessionId",
    "runId",
    "turnId",
    "toolCallId",
    "sequence",
    "occurredAt",
    "type",
    "authoritative",
    "data",
  ]);
  if (value.schemaVersion !== 1
    || !isNonEmptyString(value.eventId)
    || typeof value.sessionId !== "string"
    || typeof value.runId !== "string"
    || typeof value.turnId !== "string"
    || typeof value.toolCallId !== "string"
    || !Number.isSafeInteger(value.sequence)
    || (value.sequence as number) < 1
    || !isIsoInstant(value.occurredAt)
    || !isNonEmptyString(value.type)
    || typeof value.authoritative !== "boolean"
    || !isRecord(value.data)) {
    throw violation("client.event-invalid", "run/event params failed validation");
  }
  return value as unknown as AppEvent;
}

function assertExactKeys(
  value: Readonly<Record<string, unknown>>,
  expected: readonly string[],
): void {
  const actual = Object.keys(value).sort();
  const wanted = [...expected].sort();
  if (actual.length !== wanted.length
    || actual.some((key, index) => key !== wanted[index])) {
    throw violation(
      "client.envelope-fields-invalid",
      "Server frame contains missing or unknown envelope fields",
    );
  }
}

function isClientCapabilities(
  value: Readonly<Record<string, unknown>>,
  exact: boolean,
): boolean {
  const names = [
    "assistantDeltas",
    "approvalRequests",
    "questionRequests",
    "artifactRanges",
    "workspaceDiffPages",
  ] as const;
  return (!exact || hasExactKeys(value, names))
    && names.every((name) => typeof value[name] === "boolean");
}

function decodeCanonicalBase64(
  value: string,
  reasonCode = "client.result-invalid",
  message = "Artifact page is not canonical base64",
): Uint8Array {
  if (value.length % 4 !== 0
    || !/^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/
      .test(value)) {
    throw violation(reasonCode, message);
  }
  const padding = value.endsWith("==") ? 2 : value.endsWith("=") ? 1 : 0;
  if ((padding === 2
      && (base64Value(value.charCodeAt(value.length - 3)) & 0x0f) !== 0)
    || (padding === 1
      && (base64Value(value.charCodeAt(value.length - 2)) & 0x03) !== 0)) {
    throw violation(reasonCode, message);
  }
  const decoded = new Uint8Array((value.length / 4) * 3 - padding);
  let output = 0;
  for (let offset = 0; offset < value.length; offset += 4) {
    const first = base64Value(value.charCodeAt(offset));
    const second = base64Value(value.charCodeAt(offset + 1));
    const third = value[offset + 2] === "="
      ? 0 : base64Value(value.charCodeAt(offset + 2));
    const fourth = value[offset + 3] === "="
      ? 0 : base64Value(value.charCodeAt(offset + 3));
    const bits = (first << 18) | (second << 12) | (third << 6) | fourth;
    if (output < decoded.length) decoded[output++] = bits >>> 16;
    if (output < decoded.length) decoded[output++] = bits >>> 8;
    if (output < decoded.length) decoded[output++] = bits;
  }
  return decoded;
}

function base64Value(code: number): number {
  if (code >= 65 && code <= 90) return code - 65;
  if (code >= 97 && code <= 122) return code - 71;
  if (code >= 48 && code <= 57) return code + 4;
  return code === 43 ? 62 : 63;
}

function requiredString(
  value: Readonly<Record<string, unknown>>,
  key: string,
): string {
  const field = value[key];
  if (typeof field !== "string") {
    throw violation("client.event-data-invalid", `${key} must be a string`);
  }
  return field;
}

function requiredInteger(
  value: Readonly<Record<string, unknown>>,
  key: string,
): number {
  const field = value[key];
  if (!Number.isSafeInteger(field) || (field as number) < 0) {
    throw violation(
      "client.event-data-invalid",
      `${key} must be a non-negative safe integer`,
    );
  }
  return field as number;
}

function optionalString(
  value: Readonly<Record<string, unknown>>,
  key: string,
): string | undefined {
  return key in value ? requiredString(value, key) : undefined;
}

function optionalInteger(
  value: Readonly<Record<string, unknown>>,
  key: string,
): number | undefined {
  return key in value ? requiredInteger(value, key) : undefined;
}

function optionalTerminalUsage(
  data: Readonly<Record<string, unknown>>,
): TerminalUsageProjection | undefined {
  const value = data.usage;
  if (value === undefined) return undefined;
  if (!isRecord(value)) {
    throw violation(
      "client.terminal-usage-invalid",
      "Task-final usage evidence is malformed or internally inconsistent",
    );
  }
  try {
    return parseTerminalUsageEvidence(
      value as Readonly<Record<string, import("../../protocol/generated/app-protocol.js").JsonValue>>,
    );
  } catch {
    throw violation(
      "client.terminal-usage-invalid",
      "Task-final usage evidence is malformed or internally inconsistent",
    );
  }
}

function deferred<T>(): Deferred<T> {
  let resolve!: (value: T) => void;
  let reject!: (cause: unknown) => void;
  const promise = new Promise<T>((accepted, rejected) => {
    resolve = accepted;
    reject = rejected;
  });
  return { promise, resolve, reject };
}
