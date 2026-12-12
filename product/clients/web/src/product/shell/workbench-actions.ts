import type {
  ApprovalGrantSummary,
  ApprovalScope,
  ManagedWorktreeCreateResult,
  ProviderStatusResult,
  SessionInputMutationResult,
  WorkspaceRevertParams,
  WorkspaceRevertPreviewResult,
  WorkspaceRevertResult,
} from "@ohyusu/longo-app-client/client";
import type {
  ArtifactDecodeState,
  ArtifactPageReadOptions,
  ProjectedArtifactPage,
} from "@ohyusu/longo-app-client/artifact-viewer";
import type {
  ComposerIntent,
  PromptAttachment,
  PromptDraft,
  PromptReference,
} from "@ohyusu/longo-app-client/prompt";
import type {
  ArtifactRef,
  ProjectionSnapshot,
} from "@ohyusu/longo-app-client/projection";
import type { WorkspaceFileLink } from "@/foundation/markdown/workspace-file-link";
import type { PromptAttachmentInput } from "@/product/composer/composer-panel";
import type {
  ReferenceSearchScope,
  WorkspaceFilePreviewView,
  WorkspaceReferenceSearchView,
} from "@/product/composer/reference-picker-dialog";
import type { WorkbenchProductState } from "@/product/state/product-state";
import type { ProjectTaskSearchPageView } from "@/projection/app-projection-controller";
import type { TerminalPanelActions } from "@/product/terminal/terminal-panel";

export interface ComposerAdmissionRetention {
  readonly sourceState: WorkbenchProductState;
  /** Must return the exact Java-confirmed draft before any admission is sent. */
  readonly retain: (
    state: WorkbenchProductState,
    expectedDraft?: PromptDraft,
  ) => Promise<WorkbenchProductState | undefined>;
}

export interface ComposerAdmissionOptions extends ComposerAdmissionRetention {
  readonly sessionId: string;
  readonly modelProfileId: string;
}

export interface ComposerAdmissionResult {
  readonly outcome: "accepted" | "unconfirmed" | "rejected" | "not-sent";
  /** The original Product State slot, including the latest exact request binding. */
  readonly state: WorkbenchProductState;
}

/** Product actions supplied by the Java-authoritative App Protocol adapter. */
export interface WorkbenchActions {
  readonly maxActiveRuns?: number;
  readonly planRuns?: boolean;
  readonly selectSession: (sessionId: string) => Promise<boolean>;
  readonly cancelPendingSessionSelection?: () => void;
  readonly prefetchSession?: (sessionId: string) => void;
  readonly ensureSessionDiff?: () => Promise<boolean>;
  readonly releaseSessionDiff?: (sessionId: string) => void;
  readonly newSession: () => void;
  readonly sessionHistoricalFork?: boolean;
  readonly forkSession?: (sourceSessionId: string, sourceVersion?: number) => Promise<string | undefined>;
  readonly loadMoreSessions: (archived: boolean) => Promise<boolean>;
  readonly searchProjectTasks: (query: string, archived: boolean) => Promise<ProjectTaskSearchPageView>;
  readonly loadEarlierSessionHistory?: () => Promise<{ readonly hasMore: boolean }>;
  readonly renameSession?: (sessionId: string, title: string) => Promise<boolean>;
  readonly archiveSession?: (sessionId: string, archived: boolean) => Promise<boolean>;
  readonly deleteSession?: (sessionId: string) => Promise<boolean>;
  readonly updateTaskBrief: (brief: ProjectionSnapshot["taskBrief"]) => Promise<boolean>;
  readonly gitDelivery?: {
    readonly preview: (sessionId: string, runId: string) => Promise<boolean>;
    readonly commit: (message: string) => Promise<boolean>;
    readonly reconcile: () => Promise<boolean>;
    readonly previewPush: () => Promise<boolean>;
    readonly push: () => Promise<boolean>;
    readonly reconcilePush: () => Promise<boolean>;
    readonly previewPullRequest: () => Promise<boolean>;
    readonly createPullRequest: (title: string, body: string, draft: boolean) => Promise<boolean>;
    readonly reconcilePullRequest: () => Promise<boolean>;
  };
  readonly workspaceRevert?: {
    readonly preview: (sessionId: string, runId: string) => Promise<WorkspaceRevertPreviewResult>;
    readonly apply: (params: WorkspaceRevertParams) => Promise<WorkspaceRevertResult>;
    readonly reconcile: (params: WorkspaceRevertParams) => Promise<WorkspaceRevertResult>;
  };
  readonly submitComposerIntent: (intent: ComposerIntent, options: ComposerAdmissionOptions) => Promise<ComposerAdmissionResult>;
  readonly cancelRun: () => Promise<boolean>;
  /** Re-observes the original inbox; never repeats an input mutation. */
  readonly refreshSessionInputs: (sessionId: string) => Promise<boolean>;
  readonly readSessionInputDraft: (
    sessionId: string,
    inputId: string,
  ) => Promise<{
    readonly draft: PromptDraft;
    readonly structurePreserved: boolean;
  } | undefined>;
  readonly replaceSessionInput: (
    sessionId: string,
    inputId: string,
    expectedRevision: number,
    draft: PromptDraft,
  ) => Promise<SessionInputMutationResult>;
  readonly discardSessionInput: (
    sessionId: string,
    inputId: string,
    expectedRevision: number,
  ) => Promise<SessionInputMutationResult>;
  readonly promoteSessionInput: (
    sessionId: string,
    inputId: string,
    expectedRevision: number,
  ) => Promise<SessionInputMutationResult>;
  readonly approve: (approvalId: string, scope: ApprovalScope, reason: string) => Promise<boolean>;
  readonly deny: (approvalId: string, reason: string) => Promise<boolean>;
  readonly answerQuestion: (interactionId: string, answer: string) => Promise<boolean>;
  readonly listApprovalGrants: (sessionId: string) => Promise<readonly ApprovalGrantSummary[]>;
  readonly revokeApprovalGrant: (sessionId: string, scopeId: string) => Promise<boolean>;
  readonly checkProviderStatus?: () => Promise<ProviderStatusResult>;
  readonly reconcile: (rowId: string, retention: ComposerAdmissionRetention) => Promise<ComposerAdmissionResult>;
  readonly searchReferences: (
    query: string,
    scope?: ReferenceSearchScope,
    sessionId?: string,
  ) => Promise<WorkspaceReferenceSearchView>;
  readonly previewReference: (
    reference: PromptReference,
    sessionId?: string,
  ) => Promise<WorkspaceFilePreviewView>;
  readonly stageLargePaste: (text: string) => Promise<PromptAttachment | undefined>;
  readonly openWorkspaceFile?: (
    target: WorkspaceFileLink,
    sessionId?: string,
  ) => Promise<WorkspaceFilePreviewView>;
  /** Current negotiated limit, applied before browser file allocation. */
  readonly maxTextAttachmentBytes?: number;
  readonly stageTextAttachment: (
    input: PromptAttachmentInput,
  ) => Promise<PromptAttachment | undefined>;
  readonly deletePromptAttachment: (attachment: PromptAttachment) => Promise<void>;
  readonly readArtifactPage: (
    artifact: ArtifactRef,
    offset: number,
    state: ArtifactDecodeState,
    options?: ArtifactPageReadOptions,
  ) => Promise<ProjectedArtifactPage>;
  readonly readDiffPatch?: (artifact: ArtifactRef) => Promise<string>;
  readonly loadProductState: (sessionId: string) => Promise<WorkbenchProductState>;
  readonly saveProductState: (
    state: WorkbenchProductState,
    expectedDraft?: PromptDraft,
  ) => Promise<WorkbenchProductState | undefined>;
  readonly createManagedWorktree?: (sessionId: string) => Promise<ManagedWorktreeCreateResult>;
  readonly terminal?: TerminalPanelActions;
}
