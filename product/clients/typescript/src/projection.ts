import type {
  GitDeliveryCommitResult,
  GitDeliveryPreviewResult,
  GitPushPreviewResult,
  GitPushResult,
  GitPullRequestPreviewResult,
  GitPullRequestResult,
  SessionContinuation,
  SessionTranscriptPromptAttachment,
  SessionTranscriptPromptReference,
} from "../../protocol/generated/app-protocol.js";
import type {
  ApprovalGrantOffer,
  ApprovalPresentationFacts,
  ApprovalReceiptEvidence,
} from "./approval-evidence.js";
import type { AuxiliaryProviderUsageEvidence, PricingRateBand, ProviderCallEvidence } from "./delivery-evidence.js";
import type { ProductProvider } from "./platform.js";

export type ConnectionStatus =
  | "connecting"
  | "ready"
  | "reconnecting"
  | "resyncing"
  | "closed";

export type WorkbenchPhase =
  | "idle"
  | "running"
  | "waiting-for-approval"
  | "waiting-for-question"
  | "cancelling"
  | "answered"
  | "completed"
  | "partial"
  | "unknown"
  | "cancelled"
  | "failed";

export type EffectiveRunMode = "plan" | "workspace" | "full";

export type ProductTaskOutcomeView =
  | "unavailable"
  | "answered"
  | "changes-ready"
  | "changes-need-verification"
  | "changes-verification-failed"
  | "delivered"
  | "reverted"
  | "incomplete"
  | "unknown"
  | "cancelled"
  | "failed";

/** User-facing inbox lane derived only from Java-owned task facts. */
export type WorkThreadState = "working" | "needs-you" | "ready-for-review" | "done";

export interface ConnectionView {
  readonly status: ConnectionStatus;
  readonly epoch: string;
  readonly sequence: number;
  readonly detail: string;
}

/** Product identity supplied by the Java Host during App Protocol initialize. */
export interface ProductHostView {
  readonly available: boolean;
  readonly workspaceName: string;
  readonly workspacePath: string;
  readonly repository: boolean;
  readonly repositoryRoot: string;
  readonly branch: string;
  readonly dirtyKnown: boolean;
  readonly dirty: boolean;
  readonly provider: string;
  readonly model: string;
  readonly reasoningEffort: string;
  readonly defaultModelProfileId: string;
  readonly modelProfiles: readonly import("../../protocol/generated/app-protocol.js").ProductModelProfileOption[];
}

export interface SessionView {
  readonly id: string;
  readonly title: string;
  readonly executionEnvironment: "local" | "worktree";
  readonly repository: string;
  readonly branch: string;
  readonly updatedAt: string;
  readonly phase: WorkbenchPhase;
  readonly provider: string;
  readonly model: string;
  readonly reasoningEffort: string;
  readonly continuation: SessionContinuation;
  readonly forkedFromSessionId: string;
  readonly forkedFromVersion: number;
  readonly taskOutcome: ProductTaskOutcomeView;
  readonly workThreadState: WorkThreadState;
}

/** Bounded Product navigation directory derived from Java-owned Session metadata. */
export interface ProjectView {
  readonly workspacePath: string;
  readonly name: string;
  readonly updatedAt: string;
  readonly sessions: readonly SessionView[];
}

/** Product name for the existing Session projection; no second task authority. */
export type WorkThreadView = SessionView;

export interface ArtifactRef {
  readonly uri: string;
  readonly label: string;
  readonly mediaType: string;
  readonly bytes?: number;
  readonly digest?: string;
  readonly stream?: "stdout" | "stderr" | "diff";
  /** Exact Java-issued Tool call that produced command output. */
  readonly toolCallId?: string;
  readonly truncated?: boolean;
  /** Optional locale-neutral product copy; `label` remains evidence/fallback text. */
  readonly labelCopy?: ProjectionCopyRef;
}

/**
 * Full terminal artifacts retained for the latest settled Run in the selected
 * Session. The Java Product Host remains authoritative for every artifact;
 * this projection only makes that run-scoped evidence navigable in clients.
 */
export interface RunArtifactSetView {
  readonly runId: string;
  readonly artifacts: readonly ArtifactRef[];
}

/**
 * Locale-neutral presentation intent emitted by a client projection.
 * Renderers own the catalog and must preserve `fallback` facts when a key is
 * unknown. This keeps UI language out of protocol/domain truth.
 */
export interface ProjectionCopyRef {
  readonly key: string;
  readonly variables?: Readonly<Record<string, string | number>>;
}

export type TimelineRow =
  | UserPromptRow
  | AssistantMessageRow
  | WorkGroupRow
  | ChangeRow
  | CommandRow
  | ApprovalRow
  | QuestionRow
  | VerificationRow
  | UnknownOutcomeRow
  | RecoveryRow
  | NoticeRow;

interface TimelineRowBase {
  readonly id: string;
  readonly sessionId: string;
  readonly runId: string;
  readonly occurredAt: string;
}

export interface UserPromptRow extends TimelineRowBase {
  readonly kind: "user-prompt";
  readonly text: string;
  readonly references?: readonly SessionTranscriptPromptReference[];
  readonly attachments?: readonly SessionTranscriptPromptAttachment[];
  readonly structuredInputTruncated?: boolean;
}

/** One Java-accepted input that has not yet entered the canonical Session. */
export interface PendingRunInputView {
  readonly id: string;
  readonly sessionId: string;
  readonly runId: string;
  readonly occurredAt: string;
  readonly placement: "steering" | "follow-up";
  readonly status: "pending" | "claimed" | "reconciling" | "paused" | "not-applied";
  readonly revision?: number;
  readonly preview: string;
  readonly truncated: boolean;
  readonly unsafeCharactersReplaced: boolean;
}

export interface AssistantMessageRow extends TimelineRowBase {
  readonly kind: "assistant";
  /** Commentary remains visible while later tools run; final is the terminal answer. */
  readonly phase: "commentary" | "final";
  readonly markdown: string;
  readonly streaming: boolean;
  /** Exact committed Session version when this row is a safe historical fork boundary. */
  readonly sessionVersion?: number;
}

/** Ephemeral model activity; only bounded Provider-designated status, never hidden reasoning, enters this view. */
export interface ModelActivityView {
  readonly runId: string;
  readonly phase: "waiting" | "reasoning" | "finalizing" | "retrying";
  readonly startedAt: string;
  readonly lastProgressAt: string;
  /** Monotonic provider-reported generation progress when available. */
  readonly progressCharacters?: number;
  readonly summary?: string;
  readonly retryPhase?: "backoff" | "attempt";
  readonly retryAttempt?: number;
  readonly retryMaxAttempts?: number;
  readonly retryDelayMillis?: number;
  readonly retryReason?: "rate-limit" | "unavailable";
}

export interface WorkGroupRow extends TimelineRowBase {
  readonly kind: "work-group";
  readonly label: string;
  readonly labelCopy?: ProjectionCopyRef;
  readonly status: "active" | "complete";
  readonly operations: readonly OperationPresentation[];
}

/**
 * Bounded command observation. It may remain as an ephemeral settled preview,
 * while final authoritative command evidence continues to live in Artifacts.
 */
export interface ToolProgressView {
  readonly phase: "running" | "settling";
  readonly elapsedMillis: number;
  readonly stdoutBytes: number;
  readonly stderrBytes: number;
  readonly stdoutTail: string;
  readonly stderrTail: string;
  readonly stdoutTruncated: boolean;
  readonly stderrTruncated: boolean;
}

export interface OperationPresentation {
  /** Stable Tool call identity used only to update this presentation row. */
  readonly id: string;
  readonly kind: "list" | "read" | "search" | "other";
  readonly label: string;
  readonly labelCopy?: ProjectionCopyRef;
  readonly primaryPath: string;
  readonly summary: string;
  readonly summaryCopy?: ProjectionCopyRef;
  readonly status: "active" | "success" | "failure" | "partial" | "unknown";
  readonly smallFacts: readonly string[];
  readonly artifactRefs: readonly ArtifactRef[];
  readonly progress?: ToolProgressView;
}

export interface ChangeRow extends TimelineRowBase {
  readonly kind: "change";
  readonly changeSetId: string;
  readonly files: number;
  readonly additions: number;
  readonly deletions: number;
  /** False when only digest/path facts survived and line counts must not be fabricated. */
  readonly lineCountsKnown?: boolean;
  readonly paths: readonly string[];
  readonly status: "active" | "applied" | "partial" | "unknown";
  readonly artifact?: ArtifactRef;
}

export interface CommandRow extends TimelineRowBase {
  readonly kind: "command";
  readonly command: string;
  readonly status: "running" | "passed" | "failed" | "unknown";
  readonly durationMs?: number;
  readonly exitCode?: number;
  readonly summary: string;
  readonly summaryCopy?: ProjectionCopyRef;
  readonly artifacts: readonly ArtifactRef[];
}

export interface ApprovalRow extends TimelineRowBase {
  readonly kind: "approval";
  readonly approvalId: string;
  /** Exact Tool call this governed row continues to represent after approval. */
  readonly toolCallId: string;
  readonly toolName: string;
  readonly title: string;
  readonly titleCopy?: ProjectionCopyRef;
  readonly command: string;
  readonly effect: string;
  readonly scope: string;
  readonly scopeCopy?: ProjectionCopyRef;
  readonly expiresAt: string;
  readonly argumentsSha256: string;
  readonly summary: string;
  readonly summaryCopy?: ProjectionCopyRef;
  readonly targets: readonly string[];
  readonly cautions: readonly string[];
  /** Exact terminal artifacts retained for this governed Tool call. */
  readonly artifactRefs?: readonly ArtifactRef[];
  readonly presentation?: ApprovalPresentationFacts;
  readonly sessionGrant?: ApprovalGrantOffer & { readonly lifetime: "RUNTIME_SESSION" };
  readonly projectGrant?: ApprovalGrantOffer & { readonly lifetime: "PROJECT" };
  readonly status: "pending" | "approved" | "denied" | "expired" | "cancelled";
  /** Admission and execution are distinct phases of one operation identity. */
  readonly executionStatus:
    | "waiting"
    | "running"
    | "succeeded"
    | "failed"
    | "unknown"
    | "not-run";
  /** Java-issued decision receipt; survives restart when Product evidence does. */
  readonly resolution?: ApprovalReceiptEvidence;
  readonly progress?: ToolProgressView;
}

export interface QuestionRow extends TimelineRowBase {
  readonly kind: "question";
  readonly interactionId: string;
  readonly question: string;
  readonly options: readonly string[];
  readonly allowFreeText: boolean;
  readonly expiresAt: string;
  readonly answer?: string;
  readonly status: "pending" | "answered" | "expired" | "cancelled";
}

export interface VerificationRow extends TimelineRowBase {
  readonly kind: "verification";
  readonly label: string;
  readonly status: "running" | "passed" | "failed" | "unverified" | "partial";
  /** False when this records checks from a task that produced no deliverable change set. */
  readonly deliveryRequired?: boolean;
  readonly summary: string;
  /** Stable Java terminal reason; clients localize it at render time. */
  readonly reasonCode?: string;
  /** Exact Java explanation retained when no localized mapping exists. */
  readonly authoritativeSummary?: string;
  readonly artifactRefs: readonly ArtifactRef[];
}

export interface UnknownOutcomeRow extends TimelineRowBase {
  readonly kind: "unknown";
  readonly title: string;
  /** Product-localized title derived from stable Runtime/Product facts. */
  readonly titleCopy?: ProjectionCopyRef;
  readonly explanation: string;
  /** Actionable product guidance; authoritative diagnostics remain separate. */
  readonly explanationCopy?: ProjectionCopyRef;
  /** Localizable workspace and command observations from this specific terminal delivery. */
  readonly deliveryFactCopies?: readonly ProjectionCopyRef[];
  readonly reasonCode?: string;
  readonly authoritativeExplanation?: string;
  /** Stable provider/runtime diagnostic code retained as evidence, not product copy. */
  readonly diagnosticCode?: string;
  /** Bounded authoritative diagnostic retained for explicit inspection. */
  readonly diagnostic?: string;
  readonly evidence: readonly ArtifactRef[];
  readonly reconcileAvailable: boolean;
}

export interface RecoveryRow extends TimelineRowBase {
  readonly kind: "recovery";
  readonly title: string;
  readonly titleCopy?: ProjectionCopyRef;
  readonly summary: string;
  readonly summaryCopy?: ProjectionCopyRef;
  readonly status: "available" | "running" | "reconciled" | "failed";
  readonly prepareAvailable: boolean;
}

export interface NoticeRow extends TimelineRowBase {
  readonly kind: "notice";
  readonly tone: "neutral" | "warning" | "positive";
  readonly title: string;
  readonly titleCopy?: ProjectionCopyRef;
  readonly detail: string;
  readonly detailCopy?: ProjectionCopyRef;
  /** Local product navigation only; never an automatic retry or Runtime command. */
  readonly action?: "configure-provider";
  /** Exact Product Provider admitted for the failed Run, when retained. */
  readonly actionProvider?: ProductProvider;
}

export interface ChangeFileView {
  readonly path: string;
  /** Exact active or terminal Run whose Java-owned snapshot owns this changed path. */
  readonly runId: string;
  readonly baselineDigest?: string;
  readonly additions: number;
  readonly deletions: number;
  readonly patch: string;
  /** Immutable Java-issued patch resource; the Renderer hydrates it only when selected. */
  readonly patchArtifact?: ArtifactRef;
  readonly digest: string;
  /** SHA-256 of the exact retained unified patch, empty only when unavailable. */
  readonly patchDigest: string;
  /** False when Java has advertised only changed-path/digest evidence. */
  readonly lineCountsKnown?: boolean;
  /** False when the authoritative Runtime has not advertised patch content. */
  readonly patchAvailable?: boolean;
  /** Why Java could not provide, or the client could not hydrate, the patch. */
  readonly patchUnavailableReason?: string;
  /** Stable locale-neutral cause supplied by Java, or a client-owned cause. */
  readonly patchUnavailableReasonCode?: string;
  /** Locale-neutral product copy selected from the stable cause. */
  readonly patchUnavailableReasonCopy?: ProjectionCopyRef;
  /** Authoritative deletion fact; digest is `absent` when true. */
  readonly deleted?: boolean;
}

export interface VerificationView {
  readonly status: "idle" | "running" | "passed" | "failed" | "unverified" | "partial";
  readonly summary: string;
  /** Stable Java terminal reason; clients localize it at render time. */
  readonly reasonCode?: string;
  /** Exact Java explanation retained when no localized mapping exists. */
  readonly authoritativeSummary?: string;
  readonly required: boolean;
  readonly relation: "NONE" | "CURRENT" | "STALE" | "UNKNOWN";
  readonly kind: string;
  readonly commandDigest: string;
  readonly workspaceDigest: string;
  readonly currentWorkspaceDigest: string;
  readonly scopeComplete: boolean;
  readonly evidenceComplete: boolean;
  readonly artifacts: readonly ArtifactRef[];
  readonly attempts: readonly VerificationAttemptView[];
}

export interface VerificationAttemptView {
  readonly toolCallId: string;
  readonly command: string;
  readonly commandTruncated: boolean;
  readonly outcome: "passed" | "failed" | "not-accepted" | "unknown";
  readonly exitCode?: number;
  readonly durationMillis: number;
  readonly kind: string;
  readonly commandDigest: string;
  readonly reasonCode: string;
  readonly authoritativeExplanation: string;
  readonly artifacts: readonly ArtifactRef[];
}

/** Latest Java-settled cumulative usage for the selected Agent Run. */
export interface RunUsageView {
  readonly runId: string;
  readonly inputTokens: string;
  readonly cacheReadInputTokens: string;
  readonly cacheWriteInputTokens: string;
  readonly outputTokens: string;
  readonly reasoningOutputTokens: string;
  readonly cost: string;
  /** Product catalog estimate captured when the Provider call settled. */
  readonly estimatedCost: string;
  readonly estimatedCostCurrency: string;
  readonly estimatedCostComplete: boolean;
  readonly pricingCatalogRevision: string;
  /** HTTPS catalog source captured with the occurrence-time estimate. */
  readonly pricingSource: string;
  /** Occurrence-time rate selection; mixed means calls crossed schedule bands. */
  readonly pricingRateBand: PricingRateBand;
  /** Latest exact rating instant; aggregates spanning calls may leave it empty. */
  readonly pricingRatedAt: string;
  /** Exact model-catalog window captured with this Run; zero means unknown. */
  readonly contextWindowTokens: string;
  readonly contextWindowMode: "UNKNOWN" | "SHARED" | "INDEPENDENT";
  readonly promptCacheMode: "UNKNOWN" | "NONE" | "AUTOMATIC_PREFIX" | "EXPLICIT_BREAKPOINTS" | "KEYED_PREFIX";
  readonly inputTokensReported: boolean;
  readonly cacheReadInputTokensReported: boolean;
  readonly cacheWriteInputTokensReported: boolean;
  readonly outputTokensReported: boolean;
  readonly reasoningOutputTokensReported: boolean;
  /** Usage of the latest Provider call, distinct from the Run aggregate above. */
  readonly latestCallSettled: boolean;
  readonly latestCallTerminationKind:
    | "UNOBSERVED"
    | "COMPLETED"
    | "MODEL_KNOWN_FAILURE"
    | "MODEL_OUTCOME_UNKNOWN"
    | "NULL_RESPONSE"
    | "CALLER_CANCELLED"
    | "STAGE_CANCELLED"
    | "UNCLASSIFIED_FAILURE";
  /** Stable adapter code only; provider messages and response IDs are never projected here. */
  readonly latestCallFailureCode: string;
  readonly latestCallEmittedEvent: boolean;
  readonly latestCallProviderResponseObserved: boolean;
  readonly latestCallCancellationRequested: boolean;
  readonly latestInputTokens: string;
  readonly latestCacheReadInputTokens: string;
  readonly latestCacheWriteInputTokens: string;
  readonly latestOutputTokens: string;
  readonly latestReasoningOutputTokens: string;
  readonly latestInputTokensReported: boolean;
  readonly latestCacheReadInputTokensReported: boolean;
  readonly latestCacheWriteInputTokensReported: boolean;
  readonly latestOutputTokensReported: boolean;
  readonly latestReasoningOutputTokensReported: boolean;
  readonly costReported: boolean;
  readonly complete: boolean;
  readonly providerCalls: number;
  readonly unsettledProviderCalls: number;
  /** Retry attempts that actually entered the Provider after the first attempt. */
  readonly providerRetryAttempts: number;
  /** Retry waits admitted by Java; may exceed started attempts if the task stopped during backoff. */
  readonly providerRetryScheduledAttempts: number;
  /** Sum of admitted policy delays, not measured elapsed time. */
  readonly providerRetryBackoffMillis: string;
  readonly providerRetryFailureCodes: readonly string[];
  /** Consecutive request comparisons; the first request has no transition. */
  readonly requestTransitions: number;
  readonly appendOnlyRequestTransitions: number;
  readonly requestShapeChanges: number;
  /** Content-free stable reason codes such as tools or history_rewrite. */
  readonly requestShapeChangeReasons: readonly string[];
  readonly firstEventP95Millis?: number;
  readonly completionP95Millis?: number;
  readonly providerCallEvidenceLimit: number;
  readonly providerCallEvidenceOmitted: number;
  readonly providerCallEvidenceComplete: boolean;
  readonly providerCallEvidence: readonly ProviderCallEvidence[];
  /** Product metadata calls are visible but never folded into Coding Run totals. */
  readonly auxiliaryProviderUsage: readonly AuxiliaryProviderUsageEvidence[];
}

/** Session-owned task contract persisted and revisioned by the Java Product Host. */
export interface TaskBriefView {
  readonly sessionId: string;
  readonly revision: number;
  readonly objective: string;
  readonly successCriteria: readonly {
    readonly id: string;
    readonly text: string;
    readonly evidenceBinding: "NONE" | "CURRENT_VERIFICATION";
    readonly evidenceStatus: "VERIFIED" | "UNKNOWN";
    readonly evidenceReasonCode: string;
    readonly evidenceRunId: string;
    readonly evidenceOccurredAt: string;
    readonly evidenceCommandDigest: string;
    readonly evidenceWorkspaceDigest: string;
  }[];
  readonly constraints: readonly {
    readonly id: string;
    readonly text: string;
    readonly evidenceBinding: "NONE" | "CURRENT_VERIFICATION";
    readonly evidenceStatus: "VERIFIED" | "UNKNOWN";
    readonly evidenceReasonCode: string;
    readonly evidenceRunId: string;
    readonly evidenceOccurredAt: string;
    readonly evidenceCommandDigest: string;
    readonly evidenceWorkspaceDigest: string;
  }[];
  readonly updatedAt: string;
}

/** Validated Product-owned Git handoff responses projected from Java authority. */
export interface GitDeliveryView {
  readonly phase:
    | "idle"
    | "previewing"
    | "ready"
    | "committing"
    | "unconfirmed"
    | "settled"
    | "reconciling";
  readonly operationId: string;
  readonly preview: GitDeliveryPreviewResult | null;
  readonly result: GitDeliveryCommitResult | null;
  readonly error: string;
  readonly push: GitPushView;
  readonly pullRequest: GitPullRequestView;
}

export interface GitPushView {
  readonly phase: "idle" | "previewing" | "ready" | "pushing" | "unconfirmed" | "settled" | "reconciling";
  readonly operationId: string;
  readonly preview: GitPushPreviewResult | null;
  readonly result: GitPushResult | null;
  readonly error: string;
}

export interface GitPullRequestView {
  readonly phase: "idle" | "previewing" | "ready" | "creating" | "unconfirmed" | "settled" | "reconciling";
  readonly operationId: string;
  readonly preview: GitPullRequestPreviewResult | null;
  readonly result: GitPullRequestResult | null;
  readonly error: string;
}

export interface ProjectionSnapshot {
  readonly revision: number;
  readonly connection: ConnectionView;
  readonly productHost: ProductHostView;
  readonly projects: readonly ProjectView[];
  readonly sessions: readonly SessionView[];
  readonly archivedSessions: readonly SessionView[];
  readonly sessionDirectory: SessionDirectoryView;
  readonly selectedSessionId: string;
  readonly phase: WorkbenchPhase;
  readonly modelActivity?: ModelActivityView;
  readonly effectiveMode: EffectiveRunMode;
  readonly committedRows: readonly TimelineRow[];
  readonly liveAssistant?: AssistantMessageRow;
  readonly pendingInputs: readonly PendingRunInputView[];
  readonly pendingApprovals: readonly ApprovalRow[];
  readonly pendingQuestions: readonly QuestionRow[];
  readonly taskBrief: TaskBriefView;
  readonly changes: readonly ChangeFileView[];
  readonly runArtifacts: RunArtifactSetView;
  readonly verification: VerificationView;
  readonly usage: RunUsageView;
  readonly gitDelivery: GitDeliveryView;
}

export interface SessionDirectoryView {
  readonly activeTotal: number;
  readonly activeNextCursor: string;
  readonly archivedTotal: number;
  readonly archivedNextCursor: string;
}

export interface ProjectionStoreOptions {
  readonly scheduleVolatileCommit?: (commit: () => void) => void;
}

const EMPTY_VERIFICATION: VerificationView = Object.freeze({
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
  artifacts: Object.freeze([]),
  attempts: Object.freeze([]),
});

const EMPTY_USAGE: RunUsageView = Object.freeze({
  runId: "",
  inputTokens: "0",
  cacheReadInputTokens: "0",
  cacheWriteInputTokens: "0",
  outputTokens: "0",
  reasoningOutputTokens: "0",
  cost: "0",
  estimatedCost: "0",
  estimatedCostCurrency: "",
  estimatedCostComplete: false,
  pricingCatalogRevision: "",
  pricingSource: "",
  pricingRateBand: "",
  pricingRatedAt: "",
  contextWindowTokens: "0",
  contextWindowMode: "UNKNOWN",
  promptCacheMode: "UNKNOWN",
  inputTokensReported: false,
  cacheReadInputTokensReported: false,
  cacheWriteInputTokensReported: false,
  outputTokensReported: false,
  reasoningOutputTokensReported: false,
  latestCallSettled: false,
  latestCallTerminationKind: "UNOBSERVED",
  latestCallFailureCode: "",
  latestCallEmittedEvent: false,
  latestCallProviderResponseObserved: false,
  latestCallCancellationRequested: false,
  latestInputTokens: "0",
  latestCacheReadInputTokens: "0",
  latestCacheWriteInputTokens: "0",
  latestOutputTokens: "0",
  latestReasoningOutputTokens: "0",
  latestInputTokensReported: false,
  latestCacheReadInputTokensReported: false,
  latestCacheWriteInputTokensReported: false,
  latestOutputTokensReported: false,
  latestReasoningOutputTokensReported: false,
  costReported: false,
  complete: false,
  providerCalls: 0,
  unsettledProviderCalls: 0,
  providerRetryAttempts: 0,
  providerRetryScheduledAttempts: 0,
  providerRetryBackoffMillis: "0",
  providerRetryFailureCodes: Object.freeze([]),
  requestTransitions: 0,
  appendOnlyRequestTransitions: 0,
  requestShapeChanges: 0,
  requestShapeChangeReasons: Object.freeze([]),
  providerCallEvidenceLimit: 0,
  providerCallEvidenceOmitted: 0,
  providerCallEvidenceComplete: true,
  providerCallEvidence: Object.freeze([]),
  auxiliaryProviderUsage: Object.freeze([]),
});

const EMPTY_TASK_BRIEF: TaskBriefView = Object.freeze({
  sessionId: "",
  revision: 0,
  objective: "",
  successCriteria: Object.freeze([]),
  constraints: Object.freeze([]),
  updatedAt: "",
});

const EMPTY_GIT_DELIVERY: GitDeliveryView = Object.freeze({
  phase: "idle",
  operationId: "",
  preview: null,
  result: null,
  error: "",
  push: Object.freeze({
    phase: "idle",
    operationId: "",
    preview: null,
    result: null,
    error: "",
  }),
  pullRequest: Object.freeze({
    phase: "idle",
    operationId: "",
    preview: null,
    result: null,
    error: "",
  }),
});

const EMPTY_RUN_ARTIFACTS: RunArtifactSetView = Object.freeze({
  runId: "",
  artifacts: Object.freeze([]),
});

export function createEmptyProjectionSnapshot(): ProjectionSnapshot {
  return Object.freeze({
    revision: 0,
    connection: Object.freeze({
      status: "connecting",
      epoch: "",
      sequence: 0,
      detail: "",
    }),
    productHost: Object.freeze({
      available: false,
      workspaceName: "",
      workspacePath: "",
      repository: false,
      repositoryRoot: "",
      branch: "",
      dirtyKnown: false,
      dirty: false,
      provider: "",
      model: "",
      reasoningEffort: "",
      defaultModelProfileId: "",
      modelProfiles: Object.freeze([]),
    }),
    projects: Object.freeze([]),
    sessions: Object.freeze([]),
    archivedSessions: Object.freeze([]),
    sessionDirectory: Object.freeze({
      activeTotal: 0,
      activeNextCursor: "",
      archivedTotal: 0,
      archivedNextCursor: "",
    }),
    selectedSessionId: "",
    phase: "idle",
    effectiveMode: "workspace",
    committedRows: Object.freeze([]),
    pendingInputs: Object.freeze([]),
    pendingApprovals: Object.freeze([]),
    pendingQuestions: Object.freeze([]),
    taskBrief: EMPTY_TASK_BRIEF,
    changes: Object.freeze([]),
    runArtifacts: EMPTY_RUN_ARTIFACTS,
    verification: EMPTY_VERIFICATION,
    usage: EMPTY_USAGE,
    gitDelivery: EMPTY_GIT_DELIVERY,
  });
}

/**
 * UI-neutral read model for first-party clients. It consumes authoritative
 * Product projections and owns no Agent, effect, approval, or verification
 * decision. React connects through useSyncExternalStore.
 */
export class ProjectionStore {
  private snapshotValue: ProjectionSnapshot;
  private readonly listeners = new Set<() => void>();
  private readonly scheduleVolatileCommit: (commit: () => void) => void;
  private pendingLiveMarkdown = "";
  private pendingLiveRunId: string | undefined;
  private liveCommitScheduled = false;
  private liveGeneration = 0;

  constructor(
    initial: ProjectionSnapshot = createEmptyProjectionSnapshot(),
    options: ProjectionStoreOptions = {},
  ) {
    this.snapshotValue = freezeSnapshot(initial);
    this.scheduleVolatileCommit = options.scheduleVolatileCommit
      ?? ((commit) => commit());
  }

  readonly getSnapshot = (): ProjectionSnapshot => this.snapshotValue;

  readonly subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  };

  replaceAuthoritative(snapshot: ProjectionSnapshot): void {
    const current = this.snapshotValue.connection;
    const incoming = snapshot.connection;
    if (current.epoch.length > 0 && incoming.epoch === current.epoch
      && incoming.sequence < current.sequence) {
      throw new Error("Authoritative projection cursor moved backwards");
    }
    this.pendingLiveMarkdown = "";
    this.pendingLiveRunId = undefined;
    this.liveCommitScheduled = false;
    this.liveGeneration++;
    this.publish(freezeSnapshot({
      ...snapshot,
      revision: this.snapshotValue.revision + 1,
    }));
  }

  appendAssistantDelta(
    identity: Omit<AssistantMessageRow, "markdown">,
    delta: string,
  ): void {
    if (delta.length === 0) return;
    // One volatile frame cannot combine text from different Runs.
    if (this.liveCommitScheduled && this.pendingLiveRunId !== identity.runId) {
      this.clearLiveAssistant(this.pendingLiveRunId);
    }
    this.pendingLiveMarkdown += delta;
    if (this.liveCommitScheduled) return;
    this.pendingLiveRunId = identity.runId;
    this.liveCommitScheduled = true;
    const generation = this.liveGeneration;
    this.scheduleVolatileCommit(() => {
      if (generation !== this.liveGeneration) return;
      this.liveCommitScheduled = false;
      const markdown = this.pendingLiveMarkdown;
      this.pendingLiveMarkdown = "";
      this.pendingLiveRunId = undefined;
      const current = this.snapshotValue.liveAssistant;
      const liveAssistant: AssistantMessageRow = Object.freeze({
        ...identity,
        kind: "assistant",
        streaming: true,
        markdown: (current?.id === identity.id ? current.markdown : "") + markdown,
      });
      this.publish(freezeSnapshot({
        ...this.snapshotValue,
        revision: this.snapshotValue.revision + 1,
        liveAssistant,
      }));
    });
  }

  commitLiveAssistant(committed: AssistantMessageRow): void {
    this.pendingLiveMarkdown = "";
    this.pendingLiveRunId = undefined;
    this.liveCommitScheduled = false;
    this.liveGeneration++;
    const { liveAssistant: _liveAssistant, ...withoutLiveAssistant } = this.snapshotValue;
    this.publish(freezeSnapshot({
      ...withoutLiveAssistant,
      revision: this.snapshotValue.revision + 1,
      committedRows: Object.freeze([
        ...this.snapshotValue.committedRows,
        Object.freeze({ ...committed, streaming: false }),
      ]),
    }));
  }

  /** Drops unfinished renderer-only text, optionally limited to its exact Run. */
  clearLiveAssistant(runId?: string): void {
    // The displayed row and a not-yet-published frame may belong to different
    // Runs. Retiring one must leave the other frame and its scheduler intact.
    if (runId === undefined || this.pendingLiveRunId === runId) {
      this.pendingLiveMarkdown = "";
      this.pendingLiveRunId = undefined;
      this.liveCommitScheduled = false;
      this.liveGeneration++;
    }
    if (this.snapshotValue.liveAssistant === undefined
      || (runId !== undefined && this.snapshotValue.liveAssistant.runId !== runId)) return;
    const { liveAssistant: _liveAssistant, ...withoutLiveAssistant } = this.snapshotValue;
    this.publish(freezeSnapshot({
      ...withoutLiveAssistant,
      revision: this.snapshotValue.revision + 1,
    }));
  }

  /** Applies a display projection derived from validated Java authority facts. */
  applyAuthoritative(
    update: (current: ProjectionSnapshot) => ProjectionSnapshot,
  ): void {
    this.publish(freezeSnapshot({
      ...update(this.snapshotValue),
      revision: this.snapshotValue.revision + 1,
    }));
  }

  private publish(snapshot: ProjectionSnapshot): void {
    this.snapshotValue = snapshot;
    for (const listener of this.listeners) listener();
  }
}

function freezeSnapshot(snapshot: ProjectionSnapshot): ProjectionSnapshot {
  const verification = Object.isFrozen(snapshot.verification)
    ? snapshot.verification
    : Object.freeze({
        ...snapshot.verification,
        artifacts: freezeArray(snapshot.verification.artifacts),
        attempts: Object.freeze(snapshot.verification.attempts.map((attempt) => Object.freeze({
          ...attempt,
          artifacts: freezeArray(attempt.artifacts),
        }))),
      });
  const gitDelivery = Object.isFrozen(snapshot.gitDelivery)
    ? snapshot.gitDelivery
    : Object.freeze({
        ...snapshot.gitDelivery,
        preview: snapshot.gitDelivery.preview === null
          ? null
          : Object.freeze({
              ...snapshot.gitDelivery.preview,
              files: freezeArray(snapshot.gitDelivery.preview.files),
              receipt: freezeArray(snapshot.gitDelivery.preview.receipt),
            }),
        result: snapshot.gitDelivery.result === null
          ? null
          : Object.freeze({
              ...snapshot.gitDelivery.result,
              receipt: freezeArray(snapshot.gitDelivery.result.receipt),
            }),
      });
  const runArtifacts = Object.isFrozen(snapshot.runArtifacts)
    ? snapshot.runArtifacts
    : Object.freeze({
        ...snapshot.runArtifacts,
        artifacts: freezeArray(snapshot.runArtifacts.artifacts),
      });
  const value: ProjectionSnapshot = {
    ...snapshot,
    ...(snapshot.modelActivity === undefined
      ? {}
      : { modelActivity: freezeRecord(snapshot.modelActivity) }),
    connection: freezeRecord(snapshot.connection),
    productHost: freezeRecord(snapshot.productHost),
    sessions: freezeArray(snapshot.sessions),
    archivedSessions: freezeArray(snapshot.archivedSessions),
    sessionDirectory: freezeRecord(snapshot.sessionDirectory),
    committedRows: freezeArray(snapshot.committedRows),
    pendingInputs: freezeArray(snapshot.pendingInputs),
    pendingApprovals: freezeArray(snapshot.pendingApprovals),
    pendingQuestions: freezeArray(snapshot.pendingQuestions),
    taskBrief: Object.isFrozen(snapshot.taskBrief)
      ? snapshot.taskBrief
      : Object.freeze({
          ...snapshot.taskBrief,
          successCriteria: freezeArray(snapshot.taskBrief.successCriteria),
          constraints: freezeArray(snapshot.taskBrief.constraints),
        }),
    changes: freezeArray(snapshot.changes),
    runArtifacts,
    verification,
    usage: freezeRecord(snapshot.usage),
    gitDelivery,
  };
  return Object.freeze(value);
}

function freezeArray<T>(value: readonly T[]): readonly T[] {
  return Object.isFrozen(value) ? value : Object.freeze([...value]);
}

function freezeRecord<T extends object>(value: T): T {
  return Object.isFrozen(value) ? value : Object.freeze({ ...value });
}
