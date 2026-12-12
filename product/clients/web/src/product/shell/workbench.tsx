import type {
  PlatformBridge,
  PlatformLocalePreference,
  ProductProvider,
  RecentWorkspaceView,
} from "@ohyusu/longo-app-client/platform";
import type {
  SessionInputMutationResult,
} from "@ohyusu/longo-app-client/client";
import { secureRandomUuid } from "@ohyusu/longo-app-client/client";
import type { WorkspaceFileLink } from "@/foundation/markdown/workspace-file-link";
import { WorkspaceFileLinkContext } from "@/foundation/markdown/workspace-file-link-context";
import type { ComposerIntent, PromptDraft, PromptReference, ReviewCommentRef } from "@ohyusu/longo-app-client/prompt";
import { createEmptyPromptDraft } from "@ohyusu/longo-app-client/prompt";
import { mergePromptDrafts } from "./prompt-draft-merge";
import type {
  ArtifactRef,
  PendingRunInputView,
  ProjectionSnapshot,
} from "@ohyusu/longo-app-client/projection";
import { ArrowLeft, ChevronDown, Files, Folder, FolderOpen, ListTodo, LoaderCircle, SquareTerminal } from "lucide-react";
import { startTransition, Suspense, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type CSSProperties, type ReactNode, type Ref } from "react";
import { CommandRegistry } from "@/foundation/commands/command-registry";
import { useCommandKeybindings } from "@/foundation/commands/keybindings";
import { modalCommandSurfaceOpen } from "@/foundation/commands/command-surface";
import { sessionNavigationId, writeSessionNavigation } from "@/app/navigation/session-navigation";
import { Button } from "@/foundation/ui/button";
import { createDeferredComponent } from "@/foundation/ui/deferred-component";
import { Sheet } from "@/foundation/ui/sheet";
import { PanelResizeHandle } from "./panel-resize-handle";
import { cx } from "@/foundation/ui/cx";
import { createDeferredDialog } from "@/product/loading/deferred-dialog";
import { AttentionDock } from "@/product/approval/attention-dock";
import { useWorkbenchInteractions } from "./use-workbench-interactions";
import { usePersistDraftBeforeNavigation, useSessionRemoval } from "./use-session-navigation";
import { NotificationCenterGate } from "@/product/notifications/notification-center-gate";
import {
  captureNativeAttention,
  nativeAttentionBadgeCount,
  nativeAttentionEvent,
  type NativeAttentionState,
} from "@/product/notifications/native-attention";
import type { ProductNoticeStore } from "@/product/notifications/product-notice-store";
import { technicalFailureEvidence } from "@/product/errors/technical-evidence";
import {
  loadProductI18n,
  platformReason,
  ProductI18nProvider,
  resolveProductLocale,
  useProductI18nState,
  useProductI18n,
} from "@/product/i18n/product-i18n";
import { ComposerPanel } from "@/product/composer/composer-panel";
import { unavailableModelProfile } from "@/product/model/model-profile-presentation";
import { providerConfigurationRequired } from "@/product/settings/provider-submission-readiness";
import type {
  ReferenceSearchScope,
} from "@/product/composer/reference-picker-dialog";
import { isWorkspaceChangeOutcome, taskCompletionReadiness } from "@/product/review/task-completion-readiness";
import { providerUsageHasEvidence } from "@/product/review/provider-usage-presentation";
import {
  appendReviewCommentToDraft,
  createDefaultProductState,
  detailTabValue,
  normalizeProductPreferences,
  preparedVerificationIdentity,
  productApprovalPolicy,
  productCollaborationMode,
  productDraftExecutionEnvironment,
  productDraftModelProfileId,
  productDetailTab,
  productSubmissionModelProfileId,
  productSubmissionSessionId,
  reviewCommentsInDraft,
  removeReviewCommentFromDraft,
  TASK_RAIL_MAX_WIDTH,
  TASK_RAIL_MIN_WIDTH,
  withPreparedVerificationIdentity,
  withProductApprovalPolicy,
  withProductCollaborationMode,
  withProductDraftExecutionEnvironment,
  withProductDraftModelProfileId,
  withProductSubmissionId,
  type WorkbenchProductState,
} from "@/product/state/product-state";
import {
  acknowledgeDraftRecovery,
  recoverDraft,
  stageDraftRecovery,
} from "@/product/state/draft-recovery-buffer";
import { TimelineView } from "@/product/timeline/timeline-view";
import { canArchiveSession, canSwitchWorkspace, nextTaskSessionId } from "@/product/shell/workspace-switch";
import { ConnectionNotice } from "@/product/shell/connection-notice";
import { NewTaskLanding } from "@/product/shell/new-task-landing";
export { ConnectionNotice } from "@/product/shell/connection-notice";
import {
  CompactWorkbenchFeatureFailure,
  DeferredDockFailure,
  ReviewPanelFallback,
  SessionRailModuleFallback,
  SettingsDialogFallback,
  TaskRailFallback,
  TerminalPanelFallback,
} from "@/product/shell/workbench-fallbacks";
export { TaskRailFallback } from "@/product/shell/workbench-fallbacks";
import {
  currentTaskAttention,
  nativeAttentionCopy,
  preferredReviewTab,
  recentCommandCenterTasks,
  taskRepositoryName,
  workbenchTaskConcurrency,
} from "@/product/shell/workbench-projection";
import {
  ContextStatusRail,
} from "@/product/task/context-status-rail";
import {
  canContinueInFreshTask,
} from "@/product/task/context-handoff";
import { sessionBranchLabel } from "@/product/session/session-presentation";

import {
  platformMenuCommandAdmitted,
  platformMenuCommandId,
} from "@/product/shell/platform-menu-command";
import type { SettingsSection } from "@/product/settings/settings-dialog";
import { useProjectionStore, useProjectionWithoutLiveAssistantText } from "@/projection/react/projection-context";
import { verificationProductStatusLabel } from "@/projection/verification-presentation";
import type {
  ProjectTaskSearchView,
} from "@/projection/app-projection-controller";
import type {
  ComposerAdmissionResult, ComposerAdmissionRetention, WorkbenchActions,
} from "@/product/shell/workbench-actions";
import { sameProductDraft } from "@/app/bootstrap/product-state-persistence";
export type { WorkbenchActions } from "@/product/shell/workbench-actions";

const DeferredSessionRail = createDeferredComponent(
  () => import("@/product/session/session-rail").then((module) => module.SessionRail),
  {
    pending: (props) => <SessionRailModuleFallback presentation={props.presentation ?? "panel"} />,
    failed: (props, onRetry) => <SessionRailModuleFallback presentation={props.presentation ?? "panel"} onRetry={onRetry} />,
  },
);
const COMPACT_LAYOUT_QUERY = "(max-width: 960px)";
// Three simultaneous columns below a 1400px Desktop viewport squeeze the
// Agent task axis below a useful review width. Keep the project rail stable,
// but promote Review to its dedicated workspace until there is enough room
// for both the conversation and evidence pane.
const REVIEW_WORKSPACE_LAYOUT_QUERY = "(max-width: 1399px)";

type ReviewSurface =
  | { readonly kind: "panel" }
  | { readonly kind: "overview" }
  | {
      readonly kind: "diff";
      readonly path?: string;
    };

const GitDeliveryDialog = createDeferredDialog(() => import("@/product/review/git-delivery-dialog")
  .then((module) => module.GitDeliveryDialog));
const WorkspaceRevertDialog = createDeferredDialog(() => import("@/product/review/workspace-revert-dialog")
  .then((module) => module.WorkspaceRevertDialog));
const ProjectPickerDialog = createDeferredDialog(() => import("@/product/session/project-picker-dialog")
  .then((module) => module.ProjectPickerDialog));
const DeferredReviewPanel = createDeferredComponent(
  () => import("@/product/review/review-panel").then((module) => module.ReviewPanel),
  {
    pending: (props) => <ReviewPanelFallback presentation={props.presentation ?? "panel"} />,
    failed: (props, onRetry) => <ReviewPanelFallback presentation={props.presentation ?? "panel"} onRetry={onRetry} />,
  },
);
const DeferredSettingsDialog = createDeferredDialog(
  () => import("@/product/settings/settings-dialog").then((module) => module.SettingsDialog),
  (props) => <SettingsDialogFallback onClose={() => props.onOpenChange(false)} />,
);
const DeferredCommandCenter = createDeferredDialog(() => import("@/product/command/command-center")
  .then((module) => module.CommandCenter));
const DeferredReferencePickerDialog = createDeferredDialog(() => import("@/product/composer/reference-picker-dialog")
  .then((module) => module.ReferencePickerDialog));
const DeferredRunUsageSummary = createDeferredComponent(
  () => import("@/product/shell/run-usage-summary").then((module) => module.RunUsageSummary),
  {
    pending: () => null,
    failed: (_props, onRetry) => <CompactWorkbenchFeatureFailure feature="usage" onRetry={onRetry} />,
  },
);
const DeferredPendingInputDock = createDeferredComponent(
  () => import("@/product/composer/pending-input-dock").then((module) => module.PendingInputDock),
  {
    pending: () => null,
    failed: (_props, onRetry) => <DeferredDockFailure feature="inputDock.label" onRetry={onRetry} />,
  },
);
const DeferredTaskBriefBar = createDeferredComponent(
  () => import("@/product/task/task-brief").then((module) => module.TaskBriefBar),
  {
    pending: () => null,
    failed: (_props, onRetry) => <CompactWorkbenchFeatureFailure feature="goal" onRetry={onRetry} />,
  },
);
const DeferredQuestionDock = createDeferredComponent(
  () => import("@/product/interaction/question-dock").then((module) => module.QuestionDock),
  {
    pending: () => null,
    failed: (_props, onRetry) => <DeferredDockFailure feature="question.dock.title" onRetry={onRetry} />,
  },
);
const DeferredTerminalPanel = createDeferredComponent(
  () => import("@/product/terminal/terminal-panel").then((module) => module.TerminalPanel),
  {
    pending: (props) => <TerminalPanelFallback onClose={props.onClose} />,
    failed: (props, onRetry) => <TerminalPanelFallback onClose={props.onClose} onRetry={onRetry} />,
  },
);
export function Workbench({
  platform,
  actions,
  notices,
}: {
  readonly platform: PlatformBridge;
  readonly actions: WorkbenchActions;
  readonly notices: ProductNoticeStore;
}) {
  const projection = useProjectionWithoutLiveAssistantText();
  const projectionStore = useProjectionStore();
  const registry = useMemo(() => new CommandRegistry(), []);
  const [productState, setProductState] = useState(
    () => createDefaultProductState(projection.selectedSessionId),
  );
  const [draftIdentity, setDraftIdentity] = useState("initial:0");
  const [composerFocusIdentity, setComposerFocusIdentity] = useState("");
  const pendingComposerFocusSessionId = useRef<string | null>(null);
  const pendingNewSessionDraft = useRef<PromptDraft | undefined>(undefined);
  const [productStateHydrated, setProductStateHydrated] = useState(false);
  const [productStateAvailable, setProductStateAvailable] = useState(true);
  const [productStateRetry, setProductStateRetry] = useState(0);
  const [productStateRetrying, setProductStateRetrying] = useState(false);
  const lastProductStateSessionId = useRef<string | undefined>(undefined);
  const [productStateDirty, setProductStateDirty] = useState(false);
  const [productStateSaveRetry, setProductStateSaveRetry] = useState(0);
  const productStateSaveRetryAttempt = useRef(0);
  const draftRecoveryToken = useRef<string | undefined>(undefined);
  const acceptedComposerClear = useRef(false);
  const providerConfiguration = useRef<ReturnType<PlatformBridge["getProductConfiguration"]> | undefined>(undefined);
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [settingsSection, setSettingsSection] = useState<SettingsSection>("model");
  const [settingsProvider, setSettingsProvider] = useState<ProductProvider>();
  const [commandPaletteOpen, setCommandPaletteOpen] = useState(false);
  const [projectPickerOpen, setProjectPickerOpen] = useState(false);
  const [switchingSessionId, setSwitchingSessionId] = useState("");
  const [referencePickerOpen, setReferencePickerOpen] = useState(false);
  // One UI-owned review navigation state. Whether it renders inline or takes
  // over the task canvas is responsive presentation, never a second review
  // state machine.
  const [reviewSurface, setReviewSurface] = useState<ReviewSurface>();
  const [outputSelection, setOutputSelection] = useState<{
    readonly sessionId: string;
    readonly artifacts: readonly ArtifactRef[];
  }>();
  const [fileTarget, setFileTarget] = useState<WorkspaceFileLink>();
  const [terminalOpen, setTerminalOpen] = useState(false);
  const reviewWorkspace = reviewSurface?.kind === "overview" || reviewSurface?.kind === "diff"
    ? reviewSurface.kind
    : undefined;
  const reviewPanelOpen = reviewSurface?.kind === "panel";
  const [compactPane, setCompactPane] = useState<"tasks">();
  const [taskRailCollapsed, setTaskRailCollapsed] = useState(false);
  const [compactLayout, setCompactLayout] = useState(
    () => window.matchMedia(COMPACT_LAYOUT_QUERY).matches,
  );
  const openSettings = useCallback((section: SettingsSection = "model", provider?: ProductProvider) => {
    setSettingsSection(section);
    setSettingsProvider(provider);
    setSettingsOpen(true);
  }, []);
  useEffect(() => {
    if (platform.host !== "desktop") return;
    const preload = () => {
      providerConfiguration.current ??= platform.getProductConfiguration();
    };
    const idleId = window.requestIdleCallback(preload, { timeout: 1_500 });
    return () => window.cancelIdleCallback(idleId);
  }, [platform]);
  const [reviewWorkspaceLayout, setReviewWorkspaceLayout] = useState(
    () => window.matchMedia(REVIEW_WORKSPACE_LAYOUT_QUERY).matches,
  );

  useEffect(() => {
    const sessionId = projection.selectedSessionId;
    const detailTab = detailTabValue(productState.preferences.lastDetailTab);
    // Diff is a demand-loaded evidence object. Opening Review for checks,
    // files, evidence, or output must not pull every hunk into the first
    // frame; only the Changes/Diff surface owns that read.
    if (reviewSurface === undefined || sessionId.length === 0
      || (reviewSurface.kind !== "diff" && detailTab !== "changes")) return;
    void actions.ensureSessionDiff?.();
    return () => actions.releaseSessionDiff?.(sessionId);
  }, [actions, projection.selectedSessionId, reviewSurface, productState.preferences.lastDetailTab]);
  const [gitDeliveryOpen, setGitDeliveryOpen] = useState(false);
  const [workspaceRevertOpen, setWorkspaceRevertOpen] = useState(false);
  const [hostPlatform, setHostPlatform] = useState("");
  const [recentProjects, setRecentProjects] = useState<readonly RecentWorkspaceView[]>([]);
  const [workspaceTransitioning, setWorkspaceTransitioning] = useState(false);
  const [worktreeCreating, setWorktreeCreating] = useState(false);
  const worktreeDiscard = useRef<{
    readonly draftSessionId: string;
    readonly reservedSessionId: string | undefined;
    readonly completion: Promise<boolean>;
  } | undefined>(undefined);
  const [historyHasMore, setHistoryHasMore] = useState(actions.loadEarlierSessionHistory !== undefined);
  const [historyLoading, setHistoryLoading] = useState(false);
  const [sessionDirectoryLoading, setSessionDirectoryLoading] = useState<"active" | "archived" | "">("");
  const [inputEdit, setInputEdit] = useState<{
    readonly input: PendingRunInputView;
    readonly draft: PromptDraft;
    readonly structurePreserved: boolean;
  }>();
  const inputActionGeneration = useRef(0);
  const inputEditRef = useRef(inputEdit);
  inputEditRef.current = inputEdit;
  const loadGeneration = useRef(0);
  const localeLoadGeneration = useRef(0);
  const editGeneration = useRef(0);
  const projectionRef = useRef(projection);
  projectionRef.current = projection;
  const selectedSessionIdRef = useRef(projection.selectedSessionId);
  selectedSessionIdRef.current = projection.selectedSessionId;
  const sessionSelectionGeneration = useRef(0);
  const beginSessionNavigation = useCallback(() => {
    actions.cancelPendingSessionSelection?.();
    return ++sessionSelectionGeneration.current;
  }, [actions]);
  const referenceInserter = useRef<((reference: PromptReference) => void) | undefined>(undefined);
  const reviewTrigger = useRef<HTMLButtonElement>(null);
  const reviewHeading = useRef<HTMLHeadingElement>(null);
  const nativeAttentionBaseline = useRef<NativeAttentionState | undefined>(undefined);
  // Provider progress replaces the Projection while attention is unchanged.
  // Keep native effects stable across those high-frequency status updates.
  const nativeAttention = useMemo(
    () => captureNativeAttention(projection),
    [projection.pendingApprovals, projection.pendingQuestions, projection.sessions],
  );
  const nativeBadgeCount = useMemo(
    () => nativeAttentionBadgeCount(projection),
    [projection.pendingApprovals, projection.pendingQuestions, projection.sessions],
  );
  const historyLoadInFlight = useRef(false);
  const resolvedLocale = resolveProductLocale(
    productState.preferences.locale,
    navigator.language,
  );
  const localeState = useProductI18nState(resolvedLocale);
  const i18n = localeState.i18n;
  const terminalActions = actions.terminal;
  const gitDeliveryActions = actions.gitDelivery;
  const workspaceRevertActions = actions.workspaceRevert;
  const sessionArchiveSupported = actions.archiveSession !== undefined;
  const gitDeliverySupported = gitDeliveryActions !== undefined;
  const workspaceRevertSupported = workspaceRevertActions !== undefined;
  const managedWorktreesSupported = actions.createManagedWorktree !== undefined;
  const worktreeSelectionSupported = managedWorktreesSupported;
  const newTaskExecutionEnvironment = useMemo(
    () => productDraftExecutionEnvironment(productState.draft),
    [productState.draft],
  );
  const interactiveTerminalsSupported = terminalActions !== undefined;
  useCommandKeybindings(registry);

  useEffect(() => {
    if (!localeState.loadFailed) return;
    notices.push({
      title: i18n.t("notification.localeLoadFailed"),
      titleCopy: { key: "notification.localeLoadFailed" },
      detail: i18n.t("notification.localeLoadFailedDetail"),
      detailCopy: { key: "notification.localeLoadFailedDetail" },
      tone: "warning",
    });
  }, [i18n, localeState.loadFailed, localeState.requestedLocale, notices]);

  useEffect(() => {
    if (reviewWorkspace === undefined) return;
    const frame = requestAnimationFrame(() => {
      const active = document.activeElement;
      const userIsEditing = active instanceof HTMLInputElement
        || active instanceof HTMLTextAreaElement
        || active instanceof HTMLSelectElement
        || active?.getAttribute("contenteditable") === "true";
      if (!userIsEditing) {
        reviewHeading.current?.focus({ preventScroll: true });
      }
    });
    return () => cancelAnimationFrame(frame);
  }, [reviewWorkspace]);

  useEffect(() => {
    const generation = ++loadGeneration.current;
    const sessionId = projection.selectedSessionId;
    const sessionChanged = lastProductStateSessionId.current !== sessionId;
    lastProductStateSessionId.current = sessionId;
    // Task-scoped interaction surfaces must never survive an authoritative
    // Session identity change. Mature Agent workbenches scope their right
    // panel by thread; closing the ephemeral surfaces is the minimal version
    // of the same contract and prevents stale review or approval context from
    // appearing beside a newly selected task.
    if (sessionChanged) {
      productStateSaveRetryAttempt.current = 0;
      setProductStateRetrying(false);
      setReviewSurface(undefined);
      setReferencePickerOpen(false);
      setFileTarget(undefined);
      setGitDeliveryOpen(false);
      setWorkspaceRevertOpen(false);
      setCompactPane(undefined);
      setInputEdit(undefined);
      setProductStateHydrated(false);
      setProductStateAvailable(true);
      setProductStateDirty(false);
      draftRecoveryToken.current = undefined;
      setProductState((current) => ({
        ...createDefaultProductState(sessionId),
        // Preferences are workspace-wide Product truth while the draft is
        // task-scoped. Retain the last confirmed presentation during loading.
        preferences: current.preferences,
      }));
    }
    historyLoadInFlight.current = false;
    setHistoryLoading(false);
    setHistoryHasMore(actions.loadEarlierSessionHistory !== undefined && sessionId.length > 0);
    void actions.loadProductState(sessionId).then((loaded) => {
      if (generation !== loadGeneration.current
        || loaded.sessionId !== sessionId) return;
      const preferences = normalizeProductPreferences(loaded.preferences);
      let normalized = preferences === loaded.preferences
        ? loaded
        : { ...loaded, preferences };
      const recovered = recoverDraft(window.sessionStorage, sessionId, loaded.revision);
      if (recovered !== undefined) {
        normalized = { ...normalized, draft: recovered.draft };
        draftRecoveryToken.current = recovered.token;
      }
      const stagedNewSessionDraft = sessionId.length === 0
        ? pendingNewSessionDraft.current
        : undefined;
      if (stagedNewSessionDraft !== undefined) {
        normalized = {
          ...normalized,
          draft: mergePromptDrafts(normalized.draft, stagedNewSessionDraft),
        };
        pendingNewSessionDraft.current = undefined;
      }
      setProductState(normalized);
      setProductStateAvailable(true);
      setProductStateRetrying(false);
      // Persist the product-safe presentation floor through the existing
      // Java-owned preference CAS. This is not Session or Agent state.
      setProductStateDirty(normalized !== loaded
        || recovered !== undefined
        || stagedNewSessionDraft !== undefined);
      const nextDraftIdentity = `${sessionId || "new"}:${generation}`;
      setDraftIdentity(nextDraftIdentity);
      if (pendingComposerFocusSessionId.current === sessionId) {
        pendingComposerFocusSessionId.current = null;
        setComposerFocusIdentity(nextDraftIdentity);
      }
      setProductStateHydrated(true);
    }).catch(() => {
      // Do not convert an unreadable authoritative draft into an empty one.
      // Keep the task evidence visible, but gate all Product State writes
      // until a retry retrieves its actual revision and content.
      if (generation !== loadGeneration.current) return;
      const fallback = createDefaultProductState(sessionId);
      setProductState((current) => ({
        ...fallback,
        preferences: current.preferences,
      }));
      setProductStateDirty(false);
      setProductStateAvailable(false);
      setProductStateRetrying(false);
      const nextDraftIdentity = `${sessionId || "new"}:${generation}`;
      setDraftIdentity(nextDraftIdentity);
      if (pendingComposerFocusSessionId.current === sessionId) {
        pendingComposerFocusSessionId.current = null;
        setComposerFocusIdentity(nextDraftIdentity);
      }
      setProductStateHydrated(true);
    });
  }, [actions, productStateRetry, projection.selectedSessionId]);

  const loadEarlierSessionHistory = useCallback(() => {
    if (actions.loadEarlierSessionHistory === undefined
      || !historyHasMore || historyLoadInFlight.current) return;
    const generation = loadGeneration.current;
    const sessionId = selectedSessionIdRef.current;
    const stillSelected = () => generation === loadGeneration.current
      && sessionId === selectedSessionIdRef.current;
    historyLoadInFlight.current = true;
    setHistoryLoading(true);
    void actions.loadEarlierSessionHistory().then((result) => {
      if (!stillSelected()) return;
      setHistoryHasMore(result.hasMore);
    }, () => {
      if (!stillSelected()) return;
      setHistoryHasMore(true);
    }).finally(() => {
      if (!stillSelected()) return;
      historyLoadInFlight.current = false;
      setHistoryLoading(false);
    });
  }, [actions, historyHasMore]);

  useEffect(() => {
    if (!productStateDirty) productStateSaveRetryAttempt.current = 0;
  }, [productStateDirty]);

  useEffect(() => {
    if (!productStateHydrated || !productStateDirty) return;
    const sessionId = projection.selectedSessionId;
    const loadedGeneration = loadGeneration.current;
    const editedGeneration = editGeneration.current;
    const recoveryToken = draftRecoveryToken.current;
    let current = true;
    let retryTimer = 0;
    const scheduleRetry = () => {
      if (!current
        || loadedGeneration !== loadGeneration.current
        || sessionId !== projection.selectedSessionId
        || editedGeneration !== editGeneration.current) return;
      const attempt = Math.min(productStateSaveRetryAttempt.current + 1, 5);
      productStateSaveRetryAttempt.current = attempt;
      const delay = Math.min(8_000, 500 * 2 ** (attempt - 1));
      retryTimer = window.setTimeout(() => {
        if (current) setProductStateSaveRetry((value) => value + 1);
      }, delay);
    };
    const timer = window.setTimeout(() => {
      void actions.saveProductState(productState).then((saved) => {
        // Cleanup cancels timers, not acknowledgements of writes already sent.
        if (loadedGeneration !== loadGeneration.current || sessionId !== selectedSessionIdRef.current
          || (saved !== undefined && saved.sessionId !== sessionId)) return;
        if (saved === undefined) {
          // The App client has already projected the diagnostic. Keep the
          // recoverable draft dirty and retry quietly with bounded backoff;
          // a transient reconnect must not strand Java on an old revision.
          scheduleRetry();
          return;
        }
        productStateSaveRetryAttempt.current = 0;
        if (recoveryToken !== undefined) {
          acknowledgeDraftRecovery(
            window.sessionStorage,
            sessionId,
            recoveryToken,
            saved.revision,
          );
          if (draftRecoveryToken.current === recoveryToken) {
            draftRecoveryToken.current = undefined;
          }
        }
        if (current && editedGeneration === editGeneration.current) {
          setProductState(saved);
          setProductStateDirty(false);
        } else {
          setProductState((latest) => latest.sessionId === sessionId && latest.revision < saved.revision
            ? { ...latest, revision: saved.revision } : latest);
        }
      }, scheduleRetry);
    }, 350);
    return () => {
      current = false;
      window.clearTimeout(timer);
      window.clearTimeout(retryTimer);
    };
  }, [actions, productState, productStateDirty, productStateHydrated, productStateSaveRetry,
    projection.selectedSessionId]);

  useEffect(() => {
    const media = window.matchMedia(COMPACT_LAYOUT_QUERY);
    const apply = () => setCompactLayout(media.matches);
    apply();
    media.addEventListener("change", apply);
    return () => media.removeEventListener("change", apply);
  }, []);

  useEffect(() => {
    const media = window.matchMedia(REVIEW_WORKSPACE_LAYOUT_QUERY);
    const apply = () => setReviewWorkspaceLayout(media.matches);
    apply();
    media.addEventListener("change", apply);
    return () => media.removeEventListener("change", apply);
  }, []);

  // The inline Review pane is hidden below 1400px. Preserve an already-open
  // review across Electron window resizing by moving it into the full Review
  // workspace instead of leaving an expanded header control with no surface.
  useEffect(() => {
    if (!reviewWorkspaceLayout || !reviewPanelOpen) return;
    setReviewSurface({ kind: "overview" });
  }, [reviewPanelOpen, reviewWorkspaceLayout]);

  useEffect(() => {
    const media = window.matchMedia("(prefers-color-scheme: dark)");
    let transitionFrame = 0;
    const apply = () => {
      const theme = productState.preferences.theme === "SYSTEM"
        ? media.matches ? "dark" : "light"
        : productState.preferences.theme.toLowerCase();
      const root = document.documentElement;
      if (root.dataset.theme !== theme) {
        root.dataset.themeSwitching = "true";
        root.dataset.theme = theme;
        cancelAnimationFrame(transitionFrame);
        transitionFrame = requestAnimationFrame(() => {
          // Keep transitions suppressed through the first painted frame. A
          // single rAF can re-enable button color transitions before the new
          // CSS variables have settled, producing a visible theme flash and a
          // transient low-contrast state during startup.
          transitionFrame = requestAnimationFrame(() => {
            delete root.dataset.themeSwitching;
          });
        });
      }
    };
    apply();
    media.addEventListener("change", apply);
    return () => {
      cancelAnimationFrame(transitionFrame);
      delete document.documentElement.dataset.themeSwitching;
      media.removeEventListener("change", apply);
    };
  }, [productState.preferences.theme]);

  useLayoutEffect(() => {
    document.documentElement.lang = i18n.locale;
  }, [i18n.locale]);

  useEffect(() => {
    if (i18n.locale !== resolvedLocale) return;
    const nativePreference: PlatformLocalePreference = productState.preferences.locale.length === 0
      ? ""
      : resolvedLocale;
    void platform.setProductLocale(resolvedLocale, nativePreference);
  }, [i18n.locale, platform, productState.preferences.locale, resolvedLocale]);

  useEffect(() => {
    let current = true;
    void platform.getPlatform().then((result) => {
      if (current && result.supported) setHostPlatform(result.value.toLowerCase());
    });
    return () => {
      current = false;
    };
  }, [platform]);

  useEffect(() => {
    if (platform.host !== "desktop") return;
    let current = true;
    void platform.listRecentWorkspaces().then((result) => {
      if (current && result.supported) setRecentProjects(result.value);
    });
    return () => {
      current = false;
    };
  }, [platform, projection.productHost.workspacePath]);

  const persistDraftBeforeNavigation = usePersistDraftBeforeNavigation({
    actions, productState, enabled: productStateAvailable && productStateHydrated,
    dirty: productStateDirty, draftRecoveryToken, loadGeneration, setProductState,
  });

  const draftNavigationBlocked = useCallback(() => {
    notices.push({
      title: i18n.t("notification.productStateSave"),
      detail: i18n.t("project.draftSaveBlocked"),
      tone: "warning",
    });
  }, [i18n, notices]);

  const discardPendingWorktree = useCallback(async (): Promise<boolean> => {
    const pending = worktreeDiscard.current;
    if (pending !== undefined) {
      return newTaskExecutionEnvironment.kind === "worktree"
        && pending.draftSessionId === productState.sessionId
        && pending.reservedSessionId === newTaskExecutionEnvironment.sessionId
        ? pending.completion : false;
    }
    if (worktreeCreating) return false;
    if (newTaskExecutionEnvironment.kind === "local") return true;
    if (newTaskExecutionEnvironment.sessionId !== undefined && actions.deleteSession === undefined) return false;
    setWorktreeCreating(true);
    const localState = {
      ...productState,
      draft: withProductDraftExecutionEnvironment(productState.draft, { kind: "local" }),
    };
    // Navigation may change while cleanup waits on Java. Keep one operation
    // for this draft slot and reservation; selection generation owns its callers.
    const completion = (async (): Promise<boolean> => {
      let worktreeDeleted = newTaskExecutionEnvironment.sessionId === undefined;
      try {
        if (newTaskExecutionEnvironment.sessionId !== undefined) {
          const deleted = await actions.deleteSession?.(newTaskExecutionEnvironment.sessionId);
          if (deleted !== true) throw new Error("Managed worktree deletion was not acknowledged");
          worktreeDeleted = true;
        }
        const saved = await actions.saveProductState(localState, productState.draft);
        if (saved === undefined) throw new Error("Local execution choice was not persisted");
        setProductState(saved);
        setProductStateDirty(false);
        return true;
      } catch {
        // The runtime projects the exact deletion failure. This notice keeps
        // the environment selector honest without discarding the reservation.
        if (worktreeDeleted && newTaskExecutionEnvironment.sessionId !== undefined) {
          draftRecoveryToken.current = stageDraftRecovery(
            window.sessionStorage,
            localState.sessionId,
            localState.revision,
            localState.draft,
          );
          setProductState(localState);
          setProductStateDirty(true);
        }
      }
      notices.push({
        title: i18n.t("worktree.createFailed"),
        detail: i18n.t("worktree.discardFailed"),
        tone: "warning",
      });
      return false;
    })().finally(() => {
      if (worktreeDiscard.current?.completion !== completion) return;
      worktreeDiscard.current = undefined;
      setWorktreeCreating(false);
    });
    worktreeDiscard.current = {
      draftSessionId: productState.sessionId,
      reservedSessionId: newTaskExecutionEnvironment.sessionId,
      completion,
    };
    return completion;
  }, [actions, i18n, newTaskExecutionEnvironment, notices, productState, worktreeCreating]);

  const openProject = useCallback(async (path: string, sessionId?: string): Promise<boolean> => {
    if (!await persistDraftBeforeNavigation()) {
      draftNavigationBlocked();
      return false;
    }
    if (!await discardPendingWorktree()) return false;
    try {
      const result = await platform.openWorkspace(path, sessionId);
      if (result.supported) return result.value !== null;
      notices.push({
        title: i18n.t("project.openFailed"),
        detail: platformReason(i18n, result.reason),
        tone: "warning",
      });
    } catch {
      notices.push({
        title: i18n.t("project.openFailed"),
        detail: i18n.t("project.openFailedDetail"),
        tone: "warning",
      });
    }
    return false;
  }, [discardPendingWorktree, draftNavigationBlocked, i18n, notices, persistDraftBeforeNavigation, platform]);

  const selectProject = useCallback(async (): Promise<boolean> => {
    if (!await persistDraftBeforeNavigation()) {
      draftNavigationBlocked();
      return false;
    }
    if (!await discardPendingWorktree()) return false;
    try {
      const result = await platform.selectWorkspace();
      if (result.supported) return result.value !== null;
      notices.push({
        title: i18n.t("project.openFailed"),
        detail: platformReason(i18n, result.reason),
        tone: "warning",
      });
    } catch {
      notices.push({
        title: i18n.t("project.openFailed"),
        detail: i18n.t("project.openFailedDetail"),
        tone: "warning",
      });
    }
    return false;
  }, [discardPendingWorktree, draftNavigationBlocked, i18n, notices, persistDraftBeforeNavigation, platform]);

  const updateDraft = useCallback((draft: PromptDraft) => {
    if (!productStateAvailable) return;
    editGeneration.current++;
    setProductState((current) => {
      draftRecoveryToken.current = stageDraftRecovery(
        window.sessionStorage,
        current.sessionId,
        current.revision,
        draft,
      );
      return { ...current, draft };
    });
    setProductStateDirty(true);
  }, [productStateAvailable]);

  const createManagedWorktree = useCallback(async (): Promise<boolean> => {
    if (!managedWorktreesSupported || actions.createManagedWorktree === undefined
      || worktreeCreating) return false;
    if (newTaskExecutionEnvironment.kind === "worktree") return true;
    if (!await persistDraftBeforeNavigation()) {
      draftNavigationBlocked();
      return false;
    }
    if (selectedSessionIdRef.current === "" && productStateHydrated && productStateAvailable) {
      // The new-task slot is already mounted. No navigation effect will consume a staged choice.
      updateDraft(withProductDraftExecutionEnvironment(productState.draft, { kind: "worktree" }));
    } else {
      pendingComposerFocusSessionId.current = "";
      pendingNewSessionDraft.current = withProductDraftExecutionEnvironment(
        createEmptyPromptDraft(),
        { kind: "worktree" },
      );
      actions.newSession();
    }
    if (sessionNavigationId() !== undefined) writeSessionNavigation("", "push");
    const nextDraftIdentity = `worktree-choice:${secureRandomUuid()}`;
    setDraftIdentity(nextDraftIdentity);
    setComposerFocusIdentity(nextDraftIdentity);
    notices.push({
      title: i18n.t("worktree.ready"),
      detail: i18n.t("worktree.readyDetail"),
      tone: "neutral",
    });
    return true;
  }, [actions, draftNavigationBlocked, i18n, managedWorktreesSupported, newTaskExecutionEnvironment, notices,
    persistDraftBeforeNavigation, productState.draft, productStateAvailable, productStateHydrated, updateDraft, worktreeCreating]);

  const revealCurrentWorkspace = useCallback(async () => {
    try {
      const result = await platform.revealWorkspace();
      if (result.supported) return;
      notices.push({
        title: i18n.t("header.openLocationFailed"),
        detail: platformReason(i18n, result.reason),
        tone: "warning",
      });
    } catch {
      notices.push({
        title: i18n.t("header.openLocationFailed"),
        detail: i18n.t("header.openLocationFailedDetail"),
        tone: "warning",
      });
    }
  }, [i18n, notices, platform]);

  const changeNewTaskExecutionEnvironment = useCallback((environment: "local" | "worktree") => {
    if (projection.selectedSessionId.length > 0
      || environment === newTaskExecutionEnvironment.kind || worktreeCreating) return;
    if (environment === "worktree") {
      if (!worktreeSelectionSupported) return;
      // The choice belongs to the recoverable task draft. Java still creates
      // and validates the exact checkout only at submission.
      updateDraft(withProductDraftExecutionEnvironment(productState.draft, { kind: "worktree" }));
      return;
    }
    void discardPendingWorktree();
  }, [discardPendingWorktree, newTaskExecutionEnvironment.kind, productState.draft,
    projection.selectedSessionId, updateDraft, worktreeCreating, worktreeSelectionSupported]);
  const visibleDraft = inputEdit?.draft ?? productState.draft;
  const updateVisibleDraft = useCallback((draft: PromptDraft) => {
    if (inputEdit !== undefined) {
      setInputEdit((current) => current === undefined
        ? current
        : { ...current, draft });
      return;
    }
    const hasContent = draft.parts.length > 0 || draft.attachments.length > 0;
    if (!hasContent && acceptedComposerClear.current) {
      // The successful submit path already adopted the Host receipt for this
      // exact clear. Composer still clears its editor after onIntent resolves;
      // do not turn that acknowledgement into a second Workbench render and
      // a redundant persistence revision.
      acceptedComposerClear.current = false;
      return;
    }
    const editedDraft = withPreparedVerificationIdentity(draft);
    updateDraft(hasContent
      ? withProductSubmissionId(editedDraft, `msg_${secureRandomUuid()}`)
      : editedDraft);
  }, [inputEdit, updateDraft]);
  const persistedDraftModelProfileId = availableModelProfileId(
    projection.productHost.modelProfiles,
    productDraftModelProfileId(productState.draft),
  );
  const effectiveNewTaskModelProfileId = persistedDraftModelProfileId
    || availableModelProfileId(
      projection.productHost.modelProfiles,
      productSubmissionModelProfileId(productState.draft),
    )
    || projection.productHost.defaultModelProfileId;
  const persistAcceptedComposerClear = useCallback((
    sourceState: WorkbenchProductState,
    clearState: WorkbenchProductState,
    scopeIsCurrent: () => boolean,
    onPersisted?: (state: WorkbenchProductState) => void,
  ) => {
    const retryClearLocally = () => {
      // The Host already accepted the Run. Keep the Composer empty locally
      // and retry the Product State clear through the normal debounce path;
      // the persisted sourceState still contains the exact input identity
      // needed for crash recovery until that retry succeeds.
      if (!scopeIsCurrent()) return;
      setProductState({
        ...sourceState,
        draft: clearState.draft,
      });
      setProductStateDirty(true);
    };
    void actions.saveProductState(clearState, sourceState.draft).then((clearedState) => {
      if (clearedState === undefined) {
        retryClearLocally();
        return;
      }
      onPersisted?.(clearedState);
      if (!scopeIsCurrent()) return;
      startTransition(() => {
        setProductState((current) => current.sessionId === clearedState.sessionId
          ? clearedState
          : current);
        setProductStateDirty(false);
      });
    }, retryClearLocally);
  }, [actions]);
  const completeComposerAdmission = useCallback(async (
    sourceState: WorkbenchProductState,
    scopeIsCurrent: () => boolean,
    modelProfileId: string,
    admit: (retention: ComposerAdmissionRetention) => Promise<ComposerAdmissionResult>,
  ): Promise<boolean> => {
    let recoveryToken = draftRecoveryToken.current;
    const result = await admit({
      sourceState,
      retain: async (prepared, expectedDraft) => {
        if (!scopeIsCurrent() || prepared.sessionId !== sourceState.sessionId) return undefined;
        // This recovery buffer mirrors the original Product State slot. It is
        // not permission to dispatch: Runtime still requires the Java receipt.
        recoveryToken = stageDraftRecovery(window.sessionStorage, prepared.sessionId,
          prepared.revision, prepared.draft);
        draftRecoveryToken.current = recoveryToken;
        setProductState(prepared);
        setProductStateDirty(false);
        try {
          const saved = await actions.saveProductState(prepared, expectedDraft);
          if (scopeIsCurrent()) {
            if (saved !== undefined && sameProductDraft(saved.draft, prepared.draft)) {
              setProductState(saved);
              setProductStateDirty(false);
            } else setProductStateDirty(true);
          }
          // An edit/navigation during the write must not dispatch a stale draft.
          return scopeIsCurrent() ? saved : undefined;
        } catch (cause) {
          if (scopeIsCurrent()) setProductStateDirty(true);
          throw cause;
        }
      },
    });
    if (result.outcome !== "accepted") return false;
    const clearBase = withProductApprovalPolicy(createEmptyPromptDraft(), productApprovalPolicy(result.state.draft));
    const clearDraft = sourceState.sessionId.length > 0
      ? withProductDraftModelProfileId(clearBase, modelProfileId) : clearBase;
    const clearState = { ...result.state, draft: clearDraft };
    if (scopeIsCurrent()) {
      setProductState(clearState);
      setProductStateDirty(false);
      acceptedComposerClear.current = true;
    }
    // A late receipt settles only the exact original slot, never the editor
    // selected while the request was in flight.
    persistAcceptedComposerClear(result.state, clearState, scopeIsCurrent, (cleared) => {
      if (recoveryToken === undefined) return;
      acknowledgeDraftRecovery(window.sessionStorage, cleared.sessionId, recoveryToken, cleared.revision);
      if (scopeIsCurrent() && draftRecoveryToken.current === recoveryToken) draftRecoveryToken.current = undefined;
    });
    return true;
  }, [actions, persistAcceptedComposerClear]);

  const submitComposerIntent = useCallback(async (intent: ComposerIntent) => {
    if (!productStateAvailable) return false;
    acceptedComposerClear.current = false;
    const submitSessionId = projection.selectedSessionId;
    const submitLoadGeneration = loadGeneration.current;
    const submitEditGeneration = editGeneration.current;
    // Late receipts can settle their task, but cannot write to a newer editor.
    const submissionIsCurrent = () => submitSessionId === selectedSessionIdRef.current
      && submitLoadGeneration === loadGeneration.current
      && submitEditGeneration === editGeneration.current;
    if (platform.host === "desktop") {
      try {
        providerConfiguration.current ??= platform.getProductConfiguration();
        if (providerConfigurationRequired(await providerConfiguration.current)) {
          notices.push({
            title: i18n.t("composer.providerSetupRequired"),
            detail: i18n.t("composer.providerSetupRequiredDetail"),
            tone: "warning",
          });
          openSettings("model");
          return false;
        }
      } catch {
        // An unavailable native read must not become another client-side gate.
        // The Product Host remains authoritative and will return the exact
        // task admission failure if the submission cannot proceed.
      }
    }
    if (!submissionIsCurrent()) return false;
    // Resolve the workspace choice here; Runtime freezes the concrete request
    // and waits for the original Product State slot before dispatch.
    const retainedSubmissionModelProfileId = productSubmissionModelProfileId(intent.draft);
    const retainedSessionId = productSubmissionSessionId(intent.draft);
    let resolvedExecutionEnvironment = productDraftExecutionEnvironment(intent.draft);
    const reservedSessionId = resolvedExecutionEnvironment.kind === "worktree"
      ? resolvedExecutionEnvironment.sessionId
      : undefined;
    const sessionId = nextTaskSessionId(
      reservedSessionId === undefined || retainedSessionId === reservedSessionId ? retainedSessionId : "",
      projection.selectedSessionId,
      reservedSessionId,
      () => `session_${secureRandomUuid()}`,
    );
    if (projection.selectedSessionId.length === 0
      && resolvedExecutionEnvironment.kind === "worktree"
      && resolvedExecutionEnvironment.sessionId === undefined) {
      if (actions.createManagedWorktree === undefined) {
        notices.push({
          title: i18n.t("worktree.unavailable"),
          detail: i18n.t("worktree.unavailableDetail"),
          tone: "warning",
        });
        return false;
      }
      setWorktreeCreating(true);
      try {
        const created = await actions.createManagedWorktree(sessionId);
        if (!submissionIsCurrent()) return false;
        resolvedExecutionEnvironment = {
          kind: "worktree",
          sessionId: created.sessionId,
        };
      } catch (cause) {
        notices.push({
          title: i18n.t("worktree.createFailed"),
          detail: technicalFailureEvidence(cause),
          detailCopy: { key: "worktree.createFailedDetail" },
          tone: "warning",
        });
        return false;
      } finally {
        setWorktreeCreating(false);
      }
    }
    const projectedSession = projection.sessions.find(
      (session) => session.id === projection.selectedSessionId,
    );
    const projectedModelProfileId = projectedSession === undefined ? "" : projection.productHost.modelProfiles.find(
      (profile) => profile.provider === projectedSession.provider
        && profile.model === projectedSession.model
        && profile.reasoningEffort === projectedSession.reasoningEffort,
    )?.profileId ?? "";
    const requestedModelProfileId = availableModelProfileId(
      projection.productHost.modelProfiles,
      productDraftModelProfileId(intent.draft),
    ) || availableModelProfileId(
      projection.productHost.modelProfiles,
      retainedSubmissionModelProfileId,
    )
      || (projection.selectedSessionId.length === 0
        ? projection.productHost.defaultModelProfileId
        : projectedModelProfileId || projection.productHost.defaultModelProfileId);
    const executionDraft = projection.selectedSessionId.length === 0
      ? withProductDraftExecutionEnvironment(intent.draft, resolvedExecutionEnvironment)
      : intent.draft;
    return completeComposerAdmission(productState, submissionIsCurrent, requestedModelProfileId,
      (retention) => actions.submitComposerIntent({ ...intent, draft: executionDraft }, {
        ...retention, sessionId, modelProfileId: requestedModelProfileId,
      }));
  }, [actions, completeComposerAdmission, i18n, notices, openSettings,
    platform, productState, productStateAvailable, projection]);
  const reconcileComposer = useCallback(async (rowId: string) => {
    if (!productStateAvailable) return false;
    const sessionId = projection.selectedSessionId;
    const loaded = loadGeneration.current;
    const edited = editGeneration.current;
    return completeComposerAdmission(productState, () => sessionId === selectedSessionIdRef.current
      && loaded === loadGeneration.current && edited === editGeneration.current,
    productDraftModelProfileId(productState.draft) || effectiveNewTaskModelProfileId,
    (retention) => actions.reconcile(rowId, retention));
  }, [actions, completeComposerAdmission, effectiveNewTaskModelProfileId,
    productState, productStateAvailable, projection.selectedSessionId]);
  const {
    approve, deny, answerQuestion, reconcile, cancelRun,
    approvalDecision, submittingQuestionId, reconcilingRowId, cancelPending,
  } = useWorkbenchInteractions(projection, actions, reconcileComposer);
  const registerReferenceInserter = useCallback((
    inserter: ((reference: PromptReference) => void) | undefined,
  ) => {
    referenceInserter.current = inserter;
  }, []);

  const inputMutationNotice = useCallback((
    outcome: SessionInputMutationResult["outcome"],
  ) => {
    if (outcome === "APPLIED") return;
    notices.push({
      title: i18n.t("inputDock.actionRejected"),
      detail: i18n.t(outcome === "REVISION_CONFLICT"
        ? "inputDock.conflict"
        : outcome === "NOT_EDITABLE"
          ? "inputDock.alreadyClaimed"
          : outcome === "NOT_FOUND"
            ? "inputDock.noLongerAvailable"
            : "inputDock.invalidAction"),
      tone: outcome === "NOT_FOUND" ? "neutral" : "warning",
    });
  }, [i18n, notices]);

  const inputMutationUnconfirmed = useCallback((cause: unknown) => {
    notices.push({
      title: i18n.t("inputDock.actionUnconfirmed"),
      detail: technicalFailureEvidence(cause),
      detailCopy: { key: "inputDock.recheckBeforeRetry" },
      tone: "warning",
    });
  }, [i18n, notices]);
  const refreshSessionInputList = useCallback(async () => {
    await actions.refreshSessionInputs(projection.selectedSessionId);
  }, [actions, projection.selectedSessionId]);

  const editSessionInput = useCallback(async (input: PendingRunInputView) => {
    const generation = loadGeneration.current;
    const action = ++inputActionGeneration.current;
    const current = () => selectedSessionIdRef.current === input.sessionId
      && loadGeneration.current === generation && inputActionGeneration.current === action;
    if (!current()) return;
    try {
      const retained = await actions.readSessionInputDraft(input.sessionId, input.id);
      if (!current()) return;
      if (retained === undefined) {
        inputMutationNotice("NOT_FOUND");
        return;
      }
      setInputEdit({ input, ...retained });
      const nextDraftIdentity = `input:${input.id}:${input.revision}`;
      setDraftIdentity(nextDraftIdentity);
      setComposerFocusIdentity(nextDraftIdentity);
    } catch (cause) {
      if (!current()) return;
      notices.push({
        title: i18n.t("inputDock.actionRejected"),
        detail: technicalFailureEvidence(cause),
        detailCopy: { key: "inputDock.invalidAction" },
        tone: "warning",
      });
    }
  }, [actions, i18n, inputMutationNotice, notices, registry]);

  const saveSessionInputEdit = useCallback(async (draft: PromptDraft) => {
    const editing = inputEdit;
    if (editing === undefined) return false;
    const generation = loadGeneration.current;
    const current = () => selectedSessionIdRef.current === editing.input.sessionId
      && loadGeneration.current === generation && inputEditRef.current === editing;
    if (!current()) return false;
    try {
      const result = await actions.replaceSessionInput(
        editing.input.sessionId,
        editing.input.id,
        editing.input.revision ?? 1,
        draft,
      );
      if (!current()) return result.outcome === "APPLIED";
      if (result.outcome === "APPLIED") {
        setInputEdit(undefined);
        setDraftIdentity(`draft:${editGeneration.current}`);
        return true;
      }
      inputMutationNotice(result.outcome);
      const retained = result.current[0];
      if (retained !== undefined && result.outcome === "REVISION_CONFLICT") {
        setInputEdit((value) => value !== editing ? value : {
          ...value,
          input: { ...value.input, revision: retained.revision },
        });
      }
      return false;
    } catch (cause) {
      if (!current()) return false;
      inputMutationUnconfirmed(cause);
      return false;
    }
  }, [actions, inputEdit, inputMutationNotice, inputMutationUnconfirmed]);

  const discardSessionInput = useCallback(async (input: PendingRunInputView) => {
    const generation = loadGeneration.current;
    const editing = inputEditRef.current;
    const current = () => selectedSessionIdRef.current === input.sessionId && loadGeneration.current === generation;
    if (!current()) return;
    try {
      const result = await actions.discardSessionInput(
        input.sessionId,
        input.id,
        input.revision ?? 1,
      );
      if (!current()) return;
      inputMutationNotice(result.outcome);
      if (result.outcome === "APPLIED" && editing?.input.id === input.id && inputEditRef.current === editing) {
        setInputEdit(undefined);
        setDraftIdentity(`draft:${editGeneration.current}`);
      }
    } catch (cause) {
      if (current()) inputMutationUnconfirmed(cause);
    }
  }, [actions, inputEdit?.input.id, inputMutationNotice, inputMutationUnconfirmed]);

  const promoteSessionInput = useCallback(async (input: PendingRunInputView) => {
    const generation = loadGeneration.current;
    const current = () => selectedSessionIdRef.current === input.sessionId && loadGeneration.current === generation;
    if (!current()) return;
    try {
      const result = await actions.promoteSessionInput(
        input.sessionId,
        input.id,
        input.revision ?? 1,
      );
      if (current()) inputMutationNotice(result.outcome);
    } catch (cause) {
      if (current()) inputMutationUnconfirmed(cause);
    }
  }, [actions, inputMutationNotice, inputMutationUnconfirmed]);

  const restoreSessionInput = useCallback(async (input: PendingRunInputView) => {
    const generation = loadGeneration.current;
    const draftGeneration = editGeneration.current;
    const action = ++inputActionGeneration.current;
    const current = () => selectedSessionIdRef.current === input.sessionId
      && loadGeneration.current === generation && inputActionGeneration.current === action;
    if (!current() || productState.sessionId !== input.sessionId) return;
    try {
      const retained = await actions.readSessionInputDraft(input.sessionId, input.id);
      if (!current() || editGeneration.current !== draftGeneration) return;
      if (retained === undefined) {
        inputMutationNotice("NOT_FOUND");
        return;
      }
      const restoredDraft = mergePromptDrafts(productState.draft, retained.draft);
      const saved = await actions.saveProductState({
        ...productState,
        draft: restoredDraft,
      });
      if (saved === undefined) {
        throw new Error(i18n.t("inputDock.restoreSaveFailed"));
      }
      if (!current() || editGeneration.current !== draftGeneration) return;
      const nextDraftIdentity = `restored:${input.id}:${draftGeneration + 1}`;
      setProductState(saved);
      setProductStateDirty(false);
      editGeneration.current++;
      setDraftIdentity(nextDraftIdentity);
      // Draft adoption is already confirmed. Cleanup has its own exact mutation outcome.
      await discardSessionInput(input);
      if (!current()) return;
      if (!retained.structurePreserved) {
        notices.push({
          title: i18n.t("inputDock.restoredCanonical"),
          detail: i18n.t("inputDock.restoredCanonicalDetail"),
          tone: "neutral",
        });
      }
      setComposerFocusIdentity(nextDraftIdentity);
    } catch (cause) {
      if (!current()) return;
      notices.push({
        title: i18n.t("inputDock.restoreFailed"),
        detail: technicalFailureEvidence(cause),
        detailCopy: { key: "inputDock.invalidAction" },
        tone: "warning",
      });
    }
  }, [actions, discardSessionInput, i18n, inputMutationNotice, notices, productState, registry]);
  const insertComposerReference = useCallback((reference: PromptReference) => {
    referenceInserter.current?.(reference);
  }, []);
  const insertComposerReferenceAndReturn = useCallback((reference: PromptReference) => {
    updateVisibleDraft(mergePromptDrafts(visibleDraft, {
      ...createEmptyPromptDraft(),
      parts: [{ type: "reference", reference }],
    }));
    const nextDraftIdentity = `review-reference:${++editGeneration.current}`;
    setDraftIdentity(nextDraftIdentity);
    setReviewSurface(undefined);
    setComposerFocusIdentity(nextDraftIdentity);
  }, [registry, updateVisibleDraft, visibleDraft]);
  const revealWorkspacePath = useCallback(async (path: string) => {
    const selected = projection.sessions.find((session) => session.id === projection.selectedSessionId);
    const result = await platform.revealFile(path, {
      sessionId: projection.selectedSessionId,
      executionEnvironment: selected?.executionEnvironment ?? "local",
    });
    if (!result.supported) throw new Error(platformReason(i18n, result.reason));
  }, [i18n, platform, projection.selectedSessionId, projection.sessions]);
  const openWorkspacePathExternally = useCallback(async (path: string) => {
    const selected = projection.sessions.find((session) => session.id === projection.selectedSessionId);
    const result = await platform.openInExternalEditor(path, {
      sessionId: projection.selectedSessionId,
      executionEnvironment: selected?.executionEnvironment ?? "local",
    });
    if (!result.supported) throw new Error(platformReason(i18n, result.reason));
  }, [i18n, platform, projection.selectedSessionId, projection.sessions]);
  const executionSessionId = projection.selectedSessionId
    || (newTaskExecutionEnvironment.kind === "worktree" ? newTaskExecutionEnvironment.sessionId : "");
  const searchWorkspaceReferences = useCallback((query: string, scope: ReferenceSearchScope = "all") =>
    actions.searchReferences(query, scope, executionSessionId), [actions, executionSessionId]);
  const previewWorkspaceReference = useCallback((reference: PromptReference) =>
    actions.previewReference(reference, executionSessionId), [actions, executionSessionId]);
  const openWorkspaceFile = useCallback((target: WorkspaceFileLink) => {
    if (actions.openWorkspaceFile === undefined) return Promise.reject(new Error("Workspace preview unavailable"));
    return actions.openWorkspaceFile(target, executionSessionId);
  }, [actions, executionSessionId]);
  const updateDetailTab = useCallback((tab: string) => {
    editGeneration.current++;
    setProductState((current) => ({
      ...current,
      preferences: {
        ...current.preferences,
        lastDetailTab: productDetailTab(tab),
      },
    }));
    if (productStateAvailable) setProductStateDirty(true);
  }, [productStateAvailable]);
  const changeReviewTab = useCallback((tab: string) => {
    if (tab === "output") setOutputSelection(undefined);
    updateDetailTab(tab);
  }, [updateDetailTab]);
  const openTimelineOutput = useCallback((artifacts: readonly ArtifactRef[]) => {
    if (artifacts.length === 0) return;
    setOutputSelection({
      sessionId: projection.selectedSessionId,
      artifacts,
    });
    updateDetailTab("output");
    setReviewSurface({ kind: reviewWorkspaceLayout ? "overview" : "panel" });
  }, [projection.selectedSessionId, reviewWorkspaceLayout, updateDetailTab]);
  const openTimelineProviderSettings = useCallback((provider?: ProductProvider) => {
    openSettings("model", provider);
  }, [openSettings]);
  const openReviewDiff = useCallback((path?: string) => {
    void actions.ensureSessionDiff?.();
    updateDetailTab("diff");
    setReviewSurface({ kind: "diff", ...(path === undefined ? {} : { path }) });
  }, [actions, updateDetailTab]);
  const openMarkdownFile = useCallback((target: WorkspaceFileLink) => {
    setFileTarget(target);
    updateDetailTab("files");
    setReviewSurface({ kind: reviewWorkspaceLayout ? "overview" : "panel" });
  }, [reviewWorkspaceLayout, updateDetailTab]);
  const filePreviewProps = {
    ...(fileTarget === undefined ? {} : { fileTarget }),
    ...(actions.openWorkspaceFile === undefined ? {} : { onOpenFile: openWorkspaceFile }),
  };
  const selectedOutputArtifacts = outputSelection?.sessionId === projection.selectedSessionId
    ? outputSelection.artifacts
    : undefined;
  const updatePreferences = useCallback((preferences: WorkbenchProductState["preferences"]) => {
    const normalized = normalizeProductPreferences(preferences);
    const previous = productState.preferences;
    const changes: Partial<WorkbenchProductState["preferences"]> = {
      ...(normalized.theme === previous.theme ? {} : { theme: normalized.theme }),
      ...(normalized.locale === previous.locale ? {} : { locale: normalized.locale }),
      ...(normalized.notifyWhenUnfocused === previous.notifyWhenUnfocused
        ? {} : { notifyWhenUnfocused: normalized.notifyWhenUnfocused }),
      ...(normalized.sessionWidth === previous.sessionWidth ? {} : { sessionWidth: normalized.sessionWidth }),
      ...(normalized.reviewWidth === previous.reviewWidth ? {} : { reviewWidth: normalized.reviewWidth }),
      ...(normalized.lastDetailTab === previous.lastDetailTab ? {} : { lastDetailTab: normalized.lastDetailTab }),
      ...(normalized.transcriptMode === previous.transcriptMode ? {} : { transcriptMode: normalized.transcriptMode }),
    };
    if (Object.keys(changes).length === 0) return;
    const commit = () => {
      editGeneration.current++;
      setProductState((current) => ({
        ...current,
        preferences: normalizeProductPreferences({ ...current.preferences, ...changes }),
      }));
      if (productStateAvailable) setProductStateDirty(true);
    };
    if (changes.locale === undefined) {
      commit();
      return;
    }
    const generation = ++localeLoadGeneration.current;
    const requestedLocale = resolveProductLocale(changes.locale, navigator.language);
    void loadProductI18n(requestedLocale).then(() => {
      if (generation === localeLoadGeneration.current) commit();
    }, () => {
      if (generation !== localeLoadGeneration.current) return;
      notices.push({
        title: i18n.t("notification.localeLoadFailed"),
        titleCopy: { key: "notification.localeLoadFailed" },
        detail: i18n.t("notification.localeLoadFailedDetail"),
        detailCopy: { key: "notification.localeLoadFailedDetail" },
        tone: "warning",
      });
    });
  }, [i18n, notices, productState.preferences, productStateAvailable]);
  const updatePanelWidth = useCallback((
    key: "sessionWidth" | "reviewWidth",
    value: number,
  ) => {
    editGeneration.current++;
    setProductState((current) => ({
      ...current,
      preferences: { ...current.preferences, [key]: value },
    }));
    if (productStateAvailable) setProductStateDirty(true);
  }, [productStateAvailable]);
  const selectSession = useCallback(async (
    sessionId: string,
    navigation: "push" | "none" = "push",
  ): Promise<boolean> => {
    if (sessionId === projection.selectedSessionId && switchingSessionId.length === 0) return true;
    const preserveComposerFocus = document.activeElement instanceof HTMLElement
      && document.activeElement.closest("[data-composer-input='true']") !== null;
    pendingComposerFocusSessionId.current = preserveComposerFocus ? sessionId : null;
    const generation = beginSessionNavigation();
    setSwitchingSessionId(sessionId);
    const persisted = await persistDraftBeforeNavigation();
    if (generation !== sessionSelectionGeneration.current) return false;
    if (!persisted) {
      setSwitchingSessionId("");
      if (navigation === "push") writeSessionNavigation(projectionStore.getSnapshot().selectedSessionId, "replace");
      return false;
    }
    const discarded = await discardPendingWorktree();
    if (generation !== sessionSelectionGeneration.current) return false;
    if (!discarded) {
      setSwitchingSessionId("");
      if (navigation === "push") writeSessionNavigation(projectionStore.getSnapshot().selectedSessionId, "replace");
      return false;
    }
    const accepted = await actions.selectSession(sessionId);
    // Session hydration is asynchronous and users can select another task
    // before an older request settles. Only the latest navigation intent may
    // clear the visible transition, publish a warning, or mutate browser
    // history; the Projection coordinator independently rejects stale data.
    if (generation !== sessionSelectionGeneration.current) return accepted;
    setSwitchingSessionId((current) => current === sessionId ? "" : current);
    if (!accepted) {
      if (navigation === "push") writeSessionNavigation(projectionStore.getSnapshot().selectedSessionId, "replace");
      if (pendingComposerFocusSessionId.current === sessionId) {
        pendingComposerFocusSessionId.current = null;
      }
      notices.push({
        title: i18n.t("session.switchFailed"),
        detail: i18n.t("session.switchFailedDetail"),
        tone: "warning",
      });
    } else if (navigation === "push") writeSessionNavigation(sessionId, "push");
    return accepted;
  }, [actions, beginSessionNavigation, discardPendingWorktree, i18n, notices, persistDraftBeforeNavigation,
    projection.selectedSessionId, projectionStore, switchingSessionId]);
  const { archiveSession, deleteSession } = useSessionRemoval(
    actions, beginSessionNavigation, sessionSelectionGeneration, persistDraftBeforeNavigation,
  );
  const latestSelectSession = useRef(selectSession);
  const selectAfterMutation = useCallback(async (sessionId: string, changed: () => Promise<string | undefined>) => {
    const generation = beginSessionNavigation();
    pendingComposerFocusSessionId.current = null;
    setSwitchingSessionId(sessionId);
    try {
      const target = await changed();
      if (target === undefined || generation !== sessionSelectionGeneration.current) return false;
      // Drafts can change while the Host is creating or restoring the task.
      const selection = latestSelectSession.current(target);
      const selectionGeneration = sessionSelectionGeneration.current;
      return await selection && selectionGeneration === sessionSelectionGeneration.current;
    } finally {
      if (generation === sessionSelectionGeneration.current) {
        setSwitchingSessionId((current) => current === sessionId ? "" : current);
      }
    }
  }, [beginSessionNavigation]);
  const restoreAndSelectSession = useCallback((id: string): Promise<boolean> =>
    selectAfterMutation(id, async () => await actions.archiveSession?.(id, false) ? id : undefined),
  [actions, selectAfterMutation]);
  const forkAndSelectSession = useCallback((id: string, version?: number): Promise<boolean> =>
    selectAfterMutation(id, async () => actions.forkSession?.(id, version)), [actions, selectAfterMutation]);
  const searchCommandCenterTasks = useCallback(
    (query: string) => actions.searchProjectTasks(query, false),
    [actions],
  );
  const searchCommandCenterReferences = useCallback(
    (query: string) => searchWorkspaceReferences(query, "workspace"),
    [searchWorkspaceReferences],
  );
  const openCommandCenterTask = useCallback(async (task: ProjectTaskSearchView) => {
    if (task.current) await selectSession(task.session.id);
    else await openProject(task.workspacePath, task.session.id);
  }, [openProject, selectSession]);
  useEffect(() => platform.onNotificationActivated((sessionId) => {
    const current = projection.sessions.find((session) => session.id === sessionId);
    if (current !== undefined) {
      void selectSession(sessionId);
      return;
    }
    const project = projection.projects.find((candidate) =>
      candidate.sessions.some((session) => session.id === sessionId));
    if (project !== undefined) void openProject(project.workspacePath, sessionId);
  }), [openProject, platform, projection.projects, projection.sessions, selectSession]);
  useEffect(() => {
    if (platform.host !== "desktop") return;
    const current = nativeAttention;
    const previous = nativeAttentionBaseline.current;
    nativeAttentionBaseline.current = current;
    void platform.setBadge(nativeBadgeCount);
    if (previous === undefined
      || !productState.preferences.notifyWhenUnfocused
      || document.hasFocus()) return;
    const event = nativeAttentionEvent(previous, current);
    if (event === undefined) return;
    const copy = nativeAttentionCopy(event, i18n);
    void platform.showNotification(copy.title, copy.body, event.sessionId);
  }, [i18n, nativeAttention, nativeBadgeCount, platform,
    productState.preferences.notifyWhenUnfocused]);
  const startNewSession = useCallback(async (
    navigation: "push" | "none" = "push",
    focusComposer = true,
    draft?: PromptDraft,
  ) => {
    const generation = beginSessionNavigation();
    setSwitchingSessionId("");
    if (!await persistDraftBeforeNavigation() || generation !== sessionSelectionGeneration.current) return false;
    if (!await discardPendingWorktree() || generation !== sessionSelectionGeneration.current) return false;
    pendingComposerFocusSessionId.current = focusComposer ? "" : null;
    pendingNewSessionDraft.current = draft === undefined
      ? undefined
      : withProductDraftExecutionEnvironment(draft, { kind: "local" });
    actions.newSession();
    if (navigation === "push" && sessionNavigationId() !== undefined) writeSessionNavigation("", "push");
    return true;
  }, [actions, beginSessionNavigation, discardPendingWorktree, persistDraftBeforeNavigation]);
  const continueInFreshTask = useCallback(async () => {
    const { createContextHandoffDraft } = await import("@/product/task/context-handoff-draft");
    const draft = createContextHandoffDraft(projectionRef.current, i18n.locale);
    if (draft === undefined) return;
    startNewSession("push", true, draft);
  }, [i18n.locale, startNewSession]);
  useEffect(() => {
    const selected = projection.selectedSessionId;
    if (selected.length > 0 && sessionNavigationId() !== selected) {
      writeSessionNavigation(selected, "replace");
    }
    // Establish the initial history entry only. Later Projection changes are
    // paired with the explicit navigation actions below.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);
  useEffect(() => {
    const restoreHistoryEntry = async () => {
      const sessionId = sessionNavigationId() ?? "";
      if (sessionId === selectedSessionIdRef.current) {
        // Forward can return to the visible task while Back is awaiting the Host.
        beginSessionNavigation();
        pendingComposerFocusSessionId.current = null;
        setSwitchingSessionId("");
        return;
      }
      const restored = sessionId ? selectSession(sessionId, "none") : startNewSession("none", false);
      const generation = sessionSelectionGeneration.current;
      if (!await restored && generation === sessionSelectionGeneration.current) {
        writeSessionNavigation(selectedSessionIdRef.current, "replace");
      }
    };
    window.addEventListener("popstate", restoreHistoryEntry);
    return () => window.removeEventListener("popstate", restoreHistoryEntry);
  }, [beginSessionNavigation, selectSession, startNewSession]);
  const loadMoreSessionDirectory = useCallback(async (archived: boolean): Promise<void> => {
    if (sessionDirectoryLoading.length > 0) return;
    setSessionDirectoryLoading(archived ? "archived" : "active");
    try {
      await actions.loadMoreSessions(archived);
    } finally {
      setSessionDirectoryLoading("");
    }
  }, [actions, sessionDirectoryLoading]);

  // Commands read render-synchronous Projection facts: task switches are
  // exact without rebuilding the command set for each volatile text frame.
  useLayoutEffect(() => {
    const selectRelativeSession = (delta: -1 | 1) => {
      const currentProjection = projectionRef.current;
      const sessions = currentProjection.sessions;
      if (sessions.length < 2) return;
      const current = sessions.findIndex((session) => session.id === currentProjection.selectedSessionId);
      const next = current < 0
        ? 0
        : (current + delta + sessions.length) % sessions.length;
      const session = sessions[next];
      if (session !== undefined) selectSession(session.id);
    };
    const unregister = [
      registry.register({
        id: "session.new",
        label: i18n.t("session.command.new"),
        shortcut: "Mod+N",
        enabled: () => true,
        execute: () => { void startNewSession(); },
      }),
      registry.register({
        id: "session.handoff",
        label: i18n.t("session.command.handoff"),
        enabled: () => canContinueInFreshTask(projectionRef.current),
        execute: continueInFreshTask,
      }),
      registry.register({
        id: "session.search",
        label: i18n.t("session.command.search"),
        enabled: () => true,
        execute: () => setCommandPaletteOpen(true),
      }),
      registry.register({
        id: "session.next",
        label: i18n.t("session.command.next"),
        shortcut: "Mod+]",
        enabled: () => projectionRef.current.sessions.length > 1,
        execute: () => selectRelativeSession(1),
      }),
      registry.register({
        id: "session.previous",
        label: i18n.t("session.command.previous"),
        shortcut: "Mod+[",
        enabled: () => projectionRef.current.sessions.length > 1,
        execute: () => selectRelativeSession(-1),
      }),
      registry.register({
        id: "session.archive",
        label: i18n.t("session.archive.command"),
        enabled: () => sessionArchiveSupported
          && projectionRef.current.selectedSessionId.length > 0
          && canArchiveSession(projectionRef.current.phase),
        execute: async () => {
          await archiveSession(projectionRef.current.selectedSessionId, true);
        },
      }),
      registry.register({
        id: "review.open",
        label: i18n.t("command.reviewOpen"),
        shortcut: "Mod+Shift+R",
        enabled: () => {
          const currentProjection = projectionRef.current;
          return currentProjection.changes.length > 0
            || currentProjection.sessions.some((session) => session.id === currentProjection.selectedSessionId
              && isWorkspaceChangeOutcome(session.taskOutcome));
        },
        execute: () => {
          void actions.ensureSessionDiff?.();
          updateDetailTab("diff");
          setReviewSurface({ kind: "diff" });
        },
      }),
      registry.register({
        id: "terminal.toggle",
        label: i18n.t("terminal.command.toggle"),
        shortcut: "Mod+`",
        enabled: () => interactiveTerminalsSupported
          && terminalActions !== undefined
          && projectionRef.current.selectedSessionId.length > 0,
        execute: () => setTerminalOpen((open) => !open),
      }),
      registry.register({
        id: "project.switch",
        label: i18n.t("command.projectSwitch"),
        // Keep the project surface discoverable while a task is active. The
        // picker explains why switching is temporarily unavailable; hiding
        // the entry behind a disabled command made a safety boundary look
        // like a broken feature.
        enabled: () => platform.host === "desktop",
        execute: () => setProjectPickerOpen(true),
      }),
      registry.register({
        id: "project.newWorktree",
        label: i18n.t("worktree.newTask"),
        enabled: () => managedWorktreesSupported
          && actions.createManagedWorktree !== undefined
          && !worktreeCreating,
        execute: () => void createManagedWorktree(),
      }),
      registry.register({
        id: "project.reveal",
        label: i18n.t("command.projectReveal"),
        enabled: () => platform.host === "desktop" && projectionRef.current.productHost.available,
        execute: revealCurrentWorkspace,
      }),
      registry.register({
        id: "app.settings",
        label: i18n.t("command.settings"),
        enabled: () => true,
        execute: () => openSettings(),
      }),
      registry.register({
        id: "app.updates",
        label: i18n.t("settings.updateCheck"),
        enabled: () => platform.host === "desktop",
        execute: () => openSettings("updates"),
      }),
      registry.register({
        id: "app.commandPalette",
        label: i18n.t("commandPalette.open"),
        shortcut: "Mod+K",
        enabled: () => true,
        execute: () => setCommandPaletteOpen(true),
      }),
    ];
    return () => unregister.forEach((dispose) => dispose());
  }, [actions, archiveSession, continueInFreshTask, createManagedWorktree, i18n, interactiveTerminalsSupported,
    managedWorktreesSupported, openSettings, platform, registry, revealCurrentWorkspace, selectSession,
    sessionArchiveSupported, startNewSession, terminalActions, updateDetailTab, worktreeCreating]);

  useEffect(() => platform.onMenuCommand((command) => {
    if (!platformMenuCommandAdmitted(command, modalCommandSurfaceOpen(), settingsOpen)) return;
    void registry.execute(platformMenuCommandId(command));
  }), [platform, registry, settingsOpen]);

  useEffect(() => platform.onWorkspaceTransition((transition) => {
    if (transition.status === "started") {
      setWorkspaceTransitioning(true);
      return;
    }
    setWorkspaceTransitioning(false);
    notices.push({
      title: i18n.t("project.transitionFailed"),
      detail: i18n.t("project.transitionFailedDetail"),
      tone: "warning",
    });
  }), [i18n, notices, platform]);

  const selectedSession = projection.sessions.find(
    (session) => session.id === projection.selectedSessionId,
  );
  const selectedSessionWorkspaceName = selectedSession?.repository.length
    ? taskRepositoryName(selectedSession.repository)
    : projection.productHost.workspaceName;
  const selectedSessionBranch = selectedSession === undefined
    ? projection.productHost.branch
    : sessionBranchLabel(i18n, selectedSession);
  const productStateReady = productStateHydrated
    && productState.sessionId === projection.selectedSessionId;
  const commandCenterRecentTasks = useMemo(
    () => recentCommandCenterTasks(projection),
    [projection.productHost.workspaceName, projection.productHost.workspacePath,
      projection.projects, projection.sessions],
  );
  const targetExecutionEnvironment = selectedSession?.executionEnvironment ?? newTaskExecutionEnvironment.kind;
  const { activeTasks, selectedActiveTask, backgroundTask, backgroundTaskBlocksSubmission }
    = workbenchTaskConcurrency(
    projection.sessions,
    projection.selectedSessionId,
    targetExecutionEnvironment,
    actions.maxActiveRuns ?? 1,
  );
  const reviewFeedback = useMemo(
    () => reviewCommentsInDraft(visibleDraft),
    [visibleDraft],
  );
  const pendingReviewFeedbackCount = useMemo(() => {
    return new Set(reviewFeedback.map((comment) => comment.id)).size;
  }, [reviewFeedback]);
  const reviewReadiness = taskCompletionReadiness(
    selectedSession?.taskOutcome,
    projection.verification,
  );
  const selectedSessionAttention = currentTaskAttention(reviewReadiness);
  const prepareGitDelivery = useCallback(async (): Promise<boolean> => {
    if (selectedActiveTask !== undefined || pendingReviewFeedbackCount > 0) return false;
    const sessionId = projection.selectedSessionId;
    const runId = projection.changes.find((change) => change.runId.length > 0)?.runId ?? "";
    if (sessionId.length === 0 || runId.length === 0) return false;
    setGitDeliveryOpen(true);
    return gitDeliveryActions?.preview(sessionId, runId) ?? false;
  }, [gitDeliveryActions, pendingReviewFeedbackCount, projection.changes,
    projection.selectedSessionId, selectedActiveTask]);
  const prepareWorkspaceRevert = useCallback(() => {
    if (!workspaceRevertSupported || selectedActiveTask !== undefined || pendingReviewFeedbackCount > 0) return;
    if (projection.selectedSessionId.length === 0
      || (projection.changes.find((change) => change.runId.length > 0)?.runId ?? "").length === 0) return;
    setWorkspaceRevertOpen(true);
  }, [pendingReviewFeedbackCount, projection.changes, projection.selectedSessionId, selectedActiveTask,
    workspaceRevertSupported]);
  const promptHistory = useMemo(() => {
    const recent: string[] = [];
    for (let index = projection.committedRows.length - 1; index >= 0; index--) {
      const row = projection.committedRows[index];
      if (row?.kind !== "user-prompt") continue;
      const text = row.text.trim();
      if (text.length === 0 || recent.at(-1) === text) continue;
      recent.push(text);
      if (recent.length === 100) break;
    }
    return Object.freeze(recent);
  }, [projection.committedRows]);
  const updateApprovalPolicy = useCallback((
    policy: "request-approval" | "auto-review" | "full-access",
  ) => {
    updateDraft(withProductApprovalPolicy(productState.draft, policy));
  }, [productState.draft, updateDraft]);
  const updateCollaborationMode = useCallback((mode: "default" | "plan") => {
    updateDraft(withProductCollaborationMode(productState.draft, mode));
  }, [productState.draft, updateDraft]);
  const prepareVerificationRequest = useCallback(() => {
    const runId = projection.changes.find((change) => change.runId.length > 0)?.runId ?? "";
    const identity = `${projection.selectedSessionId}:${runId}`;
    const requestDraft: PromptDraft = {
      ...createEmptyPromptDraft(),
      parts: [{ type: "text", text: i18n.t("review.completion.requestChecksPrompt") }],
    };
    const prepared = preparedVerificationIdentity(productState.draft) === identity
      ? productState.draft
      : withPreparedVerificationIdentity(
          mergePromptDrafts(productState.draft, requestDraft),
          identity,
        );
    const nextDraft = prepared;
    setReviewSurface(undefined);
    // Keep the prepared identity while the generated request remains
    // untouched so repeated entry points cannot append it twice. A real
    // Composer edit clears that identity through updateVisibleDraft.
    updateDraft(nextDraft);
    const nextDraftIdentity = `verification:${identity}:${editGeneration.current}`;
    setDraftIdentity(nextDraftIdentity);
    setComposerFocusIdentity(nextDraftIdentity);
  }, [i18n, productState.draft, projection.changes, projection.selectedSessionId, updateDraft]);
  const returnToTask = useCallback(() => {
    setReviewSurface(undefined);
    requestAnimationFrame(() => reviewTrigger.current?.focus());
  }, []);
  const returnToPendingReviewFeedback = useCallback(() => {
    setReviewSurface(undefined);
    requestAnimationFrame(() => void registry.execute("composer.focus"));
  }, [registry]);
  const queueReviewFeedback = useCallback((comment: ReviewCommentRef) => {
    updateVisibleDraft(appendReviewCommentToDraft(
        visibleDraft,
        comment,
        i18n.t("review.feedback.prompt"),
      ));
    setDraftIdentity(`review-feedback:${editGeneration.current}`);
  }, [i18n, updateVisibleDraft, visibleDraft]);
  const editReviewFeedback = useCallback(() => {
    if (reviewFeedback.length === 0) return;
    returnToPendingReviewFeedback();
  }, [returnToPendingReviewFeedback, reviewFeedback]);
  const removeReviewFeedback = useCallback((comment: ReviewCommentRef) => {
    updateVisibleDraft(removeReviewCommentFromDraft(
      visibleDraft,
      comment.id,
      i18n.t("review.feedback.prompt"),
    ));
    setDraftIdentity(`review-feedback-remove:${++editGeneration.current}`);
  }, [i18n, updateVisibleDraft, visibleDraft]);
  useEffect(() => {
    void platform.setWindowTitle(selectedSession === undefined
      ? "Longo Code"
      : `${selectedSession.title} — Longo Code`);
  }, [platform, selectedSession]);

  const isNewTask = selectedSession === undefined
    && projection.selectedSessionId.length === 0
    && projection.phase === "idle"
    && projection.committedRows.length === 0
    && projection.liveAssistant === undefined
    && projection.pendingApprovals.length === 0
    && projection.pendingQuestions.length === 0
    && projection.pendingInputs.length === 0;
  const draftHasContent = visibleDraft.parts.some((part) => part.type === "reference"
    || (part.type === "text" && part.text.trim().length > 0))
    || visibleDraft.attachments.length > 0;
  const applyNewTaskStarter = useCallback((text: string) => {
    if (!productStateReady) return;
    // A suggested prompt edits content only. Preserve the chosen checkout (including a
    // reservation), model and collaboration mode, while invalidating prior admission.
    updateDraft(withProductSubmissionId({
      ...productState.draft,
      parts: [{ type: "text", text }],
    }, ""));
    const nextDraftIdentity = `new-task-starter:${++editGeneration.current}`;
    setDraftIdentity(nextDraftIdentity);
    setComposerFocusIdentity(nextDraftIdentity);
  }, [productStateReady, productState.draft, updateDraft]);
  const projectedComposerModelProfileId = selectedSession === undefined
    ? effectiveNewTaskModelProfileId
    : projection.productHost.modelProfiles.find((profile) =>
      profile.provider === selectedSession.provider
      && profile.model === selectedSession.model
      && profile.reasoningEffort === selectedSession.reasoningEffort)?.profileId ?? "";
  const composerModelProfileId = persistedDraftModelProfileId || projectedComposerModelProfileId;
  const catalogComposerModelProfile = projection.productHost.modelProfiles.find(
    (profile) => profile.profileId === composerModelProfileId,
  );
  const composerModelProfile = catalogComposerModelProfile ?? (selectedSession === undefined
    ? undefined
    : unavailableModelProfile(
      selectedSession.provider,
      selectedSession.model,
      selectedSession.reasoningEffort,
    ));
  const changeComposerModelProfile = useCallback((profileId: string) => {
    updateDraft(withProductDraftModelProfileId(productState.draft, profileId));
  }, [productState.draft, updateDraft]);
  const renderComposer = (presentation: "dock" | "landing") => !productStateAvailable ? (
    <div className="mx-auto flex w-full max-w-[48rem] items-center justify-between gap-3 border-t border-[var(--border)] px-4 py-4 text-sm" role="status">
      <span className="min-w-0 text-[var(--muted-foreground)]">{i18n.t("notification.productStateUnavailable")}</span>
      <Button variant="secondary" size="sm" disabled={productStateRetrying} onClick={() => {
        setProductStateRetrying(true);
        setProductStateRetry((count) => count + 1);
      }}>
        {productStateRetrying && <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />}
        {i18n.t(productStateRetrying ? "notification.productStateRetrying" : "notification.productStateRetry")}
      </Button>
    </div>
  ) : (
    <ComposerPanel
      phase={projection.phase}
      continuation={selectedSession?.continuation ?? "NORMAL"}
      registry={registry}
      draft={visibleDraft}
      draftIdentity={draftIdentity}
      focusRequest={composerFocusIdentity === draftIdentity ? 1 : 0}
      promptHistory={promptHistory}
      onIntent={submitComposerIntent}
      onCancel={() => void cancelRun()}
      cancelPending={cancelPending}
      onRequestReference={() => setReferencePickerOpen(true)}
      onSearchReferences={searchWorkspaceReferences}
      registerReferenceInserter={registerReferenceInserter}
      onStageLargePaste={actions.stageLargePaste}
      onStageTextAttachment={actions.stageTextAttachment}
      maxTextAttachmentBytes={actions.maxTextAttachmentBytes ?? 262_144}
      onDeleteAttachment={inputEdit === undefined
        ? actions.deletePromptAttachment
        : async () => {}}
      onDraftChange={updateVisibleDraft}
      onRemoveReviewComment={removeReviewFeedback}
      approvalPolicy={productApprovalPolicy(productState.draft)}
      onApprovalPolicyChange={updateApprovalPolicy}
      collaborationMode={productCollaborationMode(productState.draft)}
      {...(actions.planRuns === true ? { onCollaborationModeChange: updateCollaborationMode } : {})}
      model={composerModelProfile?.model ?? selectedSession?.model ?? projection.productHost.model}
      reasoningEffort={composerModelProfile?.reasoningEffort
        ?? selectedSession?.reasoningEffort
        ?? projection.productHost.reasoningEffort}
      modelProfiles={projection.productHost.modelProfiles}
      selectedModelProfileId={composerModelProfileId}
      {...(composerModelProfile === undefined ? {} : {
        selectedModelProfileOverride: composerModelProfile,
        selectedModelProfileAvailable: catalogComposerModelProfile !== undefined,
      })}
      onModelProfileChange={changeComposerModelProfile}
      existingSessionModelProfile={selectedSession !== undefined}
      executionEnvironment={selectedSession?.executionEnvironment ?? newTaskExecutionEnvironment.kind}
      {...(selectedSession === undefined
        && (worktreeSelectionSupported || newTaskExecutionEnvironment.kind === "worktree") ? {
        onExecutionEnvironmentChange: changeNewTaskExecutionEnvironment,
        executionEnvironmentChanging: worktreeCreating,
      } : {})}
      {...(backgroundTask === undefined ? {} : {
        backgroundTask: {
          title: backgroundTask.title,
          phase: backgroundTask.phase,
          onOpen: () => selectSession(backgroundTask.id),
        },
        backgroundTaskBlocksSubmission,
        showBackgroundTaskNotice: presentation === "landing"
          || backgroundTask.phase === "running"
          || backgroundTask.phase === "cancelling",
      })}
      {...(inputEdit === undefined ? {} : {
        editingInput: {
          id: inputEdit.input.id,
          placement: inputEdit.input.placement,
          structurePreserved: inputEdit.structurePreserved,
        },
      })}
      onSaveInputEdit={saveSessionInputEdit}
      onCancelInputEdit={() => {
        inputActionGeneration.current++;
        setInputEdit(undefined);
        setDraftIdentity(`draft:${editGeneration.current}`);
      }}
      presentation={presentation}
    />
  );
  const renderTaskControlDock = (reviewVisible: boolean) => (
    <ContextStatusRail
      projection={projection}
      reviewVisible={reviewVisible}
      approval={projection.pendingApprovals.length > 0 ? (
        <AttentionDock
          approvals={projection.pendingApprovals}
          pendingDecision={approvalDecision}
          onApprove={(approvalId, scope, reason) => void approve(approvalId, scope, reason)}
          onDeny={deny}
        />
      ) : null}
      question={projection.pendingQuestions.length > 0 ? (
        <Suspense fallback={null}>
          <DeferredQuestionDock
            questions={projection.pendingQuestions}
            submittingInteractionId={submittingQuestionId}
            onAnswer={(interactionId, answer) => void answerQuestion(interactionId, answer)}
          />
        </Suspense>
      ) : null}
      pendingInput={projection.pendingInputs.length > 0 ? (
        <Suspense fallback={null}>
          <DeferredPendingInputDock
            key={projection.selectedSessionId}
            inputs={projection.pendingInputs}
            allowPromote={projection.phase === "running"}
            {...(productStateReady && productStateAvailable ? {
              onEdit: editSessionInput, onRestore: restoreSessionInput,
            } : {})}
            onPromote={promoteSessionInput}
            onDiscard={discardSessionInput}
            onRefresh={refreshSessionInputList}
          />
        </Suspense>
      ) : null}
      {...(backgroundTask === undefined ? {} : {
        backgroundTask: {
          title: backgroundTask.title,
          phase: backgroundTask.phase,
          onOpen: () => void selectSession(backgroundTask.id),
        },
      })}
      onOpenReview={(tab) => {
        if (tab === "changes") {
          void actions.ensureSessionDiff?.();
          updateDetailTab("diff");
          setReviewSurface({ kind: "diff" });
          return;
        }
        if (tab !== undefined) updateDetailTab(tab);
        setReviewSurface({ kind: "overview" });
      }}
      {...(productStateAvailable ? { onRequestChecks: prepareVerificationRequest } : {})}
      {...(gitDeliverySupported && selectedActiveTask === undefined && pendingReviewFeedbackCount === 0
        ? { onContinueDelivery: () => void prepareGitDelivery() }
        : {})}
      onReconcile={(rowId) => void reconcile(rowId)}
      reconcilingRowId={reconcilingRowId}
      onContinueFreshTask={continueInFreshTask}
    />
  );
  const reviewTerminalButton = interactiveTerminalsSupported && terminalActions !== undefined ? (
    <Button
      variant={terminalOpen ? "secondary" : "ghost"}
      size="icon"
      aria-label={i18n.t(terminalOpen ? "terminal.hide" : "terminal.open")}
      aria-expanded={terminalOpen}
      aria-controls="longo-terminal-panel"
      data-terminal-open={terminalOpen}
      onClick={() => setTerminalOpen((open) => !open)}
    >
      <SquareTerminal aria-hidden="true" className="size-4" />
    </Button>
  ) : null;

  // Navigation must persist the latest committed draft. Keep its handlers current
  // without rebuilding the entire task directory for each Composer keystroke.
  const railNavigation = useRef({ archiveSession, deleteSession, restoreAndSelectSession, openProject, createManagedWorktree });
  useLayoutEffect(() => {
    latestSelectSession.current = selectSession;
    railNavigation.current = { archiveSession, deleteSession, restoreAndSelectSession, openProject, createManagedWorktree };
  }, [archiveSession, deleteSession, selectSession, restoreAndSelectSession, openProject, createManagedWorktree]);
  const taskRail = useMemo(() => (
    <Suspense fallback={(
      <TaskRailFallback
        label={i18n.t("work.navigation")}
        monogram={i18n.t("product.monogram")}
        productName={i18n.t("product.name")}
        newTaskLabel={i18n.t("session.new")}
        projectLabel={i18n.t("project.heading")}
        taskLabel={i18n.t("session.heading")}
        loadingLabel={i18n.t("session.list.loadingMore")}
      />
    )}><DeferredSessionRail
      sessions={projection.sessions}
      archivedSessions={projection.archivedSessions}
      activeSessionTotal={projection.sessionDirectory.activeTotal}
      archivedSessionTotal={projection.sessionDirectory.archivedTotal}
      activeSessionsHaveMore={projection.sessionDirectory.activeNextCursor.length > 0
        && projection.sessions.length < projection.sessionDirectory.activeTotal}
      archivedSessionsHaveMore={projection.sessionDirectory.archivedNextCursor.length > 0
        && projection.archivedSessions.length < projection.sessionDirectory.archivedTotal}
      sessionDirectoryLoading={sessionDirectoryLoading.length > 0}
      onLoadMoreSessions={loadMoreSessionDirectory}
      onSearchProjectTasks={actions.searchProjectTasks}
      selectedSessionId={projection.selectedSessionId}
      {...(selectedSessionAttention === undefined ? {} : { selectedSessionAttention })}
      onSelect={(sessionId) => void latestSelectSession.current(sessionId)}
      {...(actions.prefetchSession === undefined
        ? {} : { onPrefetch: actions.prefetchSession })}
      switchingSessionId={switchingSessionId}
      onNew={() => void registry.execute("session.new")}
      {...(actions.renameSession === undefined ? {} : { onRename: actions.renameSession })}
      {...(actions.forkSession === undefined ? {} : { onFork: forkAndSelectSession })}
      {...(actions.archiveSession === undefined ? {} : {
        onArchive: (id: string, archived: boolean) => railNavigation.current.archiveSession(id, archived),
        onRestoreAndSelect: (sessionId: string) => railNavigation.current.restoreAndSelectSession(sessionId),
      })}
      {...(actions.deleteSession === undefined ? {} : { onDelete: (id: string) => railNavigation.current.deleteSession(id) })}
      archiveDisabled={(session) => !canArchiveSession(session.phase)}
      deleteDisabled={(session) => !canArchiveSession(session.phase)}
      searchOpen={false}
      searchLabel={i18n.t("commandCenter.title")}
      onSearchOpenChange={(open) => {
        if (open) setCommandPaletteOpen(true);
      }}
      project={{
        name: projection.productHost.available
          ? projection.productHost.workspaceName
          : i18n.t("header.loadingWorkspace"),
        repository: projection.productHost.workspacePath,
        branch: projection.productHost.branch,
        ...(projection.productHost.dirtyKnown
          ? { dirty: projection.productHost.dirty }
          : {}),
      }}
      projects={projection.projects}
      {...(platform.host === "desktop" ? {
        recentProjects,
        onOpenRecentProject: (path: string, sessionId?: string) => railNavigation.current.openProject(path, sessionId),
        onSwitchProject: () => setProjectPickerOpen(true),
        ...(managedWorktreesSupported && actions.createManagedWorktree !== undefined ? {
          onNewWorktree: () => void railNavigation.current.createManagedWorktree(),
          worktreeCreating,
        } : {}),
        projectSwitchDisabled: !canSwitchWorkspace(projection.sessions),
        projectTransitioning: workspaceTransitioning,
      } : {})}
      onOpenSettings={() => openSettings()}
    /></Suspense>
  ), [actions, forkAndSelectSession, i18n, loadMoreSessionDirectory, managedWorktreesSupported, openSettings, platform.host,
    projection.sessions, projection.archivedSessions, projection.sessionDirectory, projection.selectedSessionId,
    projection.productHost, projection.projects, recentProjects, registry, selectedSessionAttention,
    sessionDirectoryLoading, switchingSessionId, workspaceTransitioning, worktreeCreating]);

  return (
    <ProductI18nProvider locale={i18n.locale}>
    <WorkspaceFileLinkContext.Provider value={actions.openWorkspaceFile === undefined ? undefined : openMarkdownFile}>
    <main
      className="flex h-full min-h-0 flex-col bg-[var(--workspace)]"
      data-host={platform.host}
      data-platform={hostPlatform}
      data-product-state-ready={productStateReady}
      style={{
        "--session-width": `${normalizeProductPreferences(productState.preferences).sessionWidth}px`,
        "--review-width": `${productState.preferences.reviewWidth}px`,
        visibility: productStateReady ? "visible" : "hidden",
      } as CSSProperties}
    >
      <div className="flex min-h-0 flex-1">
        {!compactLayout && !taskRailCollapsed && taskRail}
        {!compactLayout && !taskRailCollapsed && (
          <PanelResizeHandle
            label={i18n.t("resize.sessions")}
            value={normalizeProductPreferences(productState.preferences).sessionWidth}
            min={TASK_RAIL_MIN_WIDTH}
            max={TASK_RAIL_MAX_WIDTH}
            direction={1}
            onChange={(value) => updatePanelWidth("sessionWidth", value)}
          />
        )}
        <div data-workbench-content className="flex min-h-0 min-w-0 flex-1 flex-col">
        {reviewWorkspace === undefined && <WorkbenchHeader
          projection={projection}
          taskBriefAction={projection.taskBrief.revision > 0
            && projection.taskBrief.objective.length > 0 ? (
            <Suspense fallback={null}>
            <DeferredTaskBriefBar
              presentation="button"
              brief={projection.taskBrief}
              editingDisabled={projection.phase === "running" || projection.phase === "waiting-for-approval" || projection.phase === "waiting-for-question" || projection.phase === "cancelling"}
              onSave={actions.updateTaskBrief}
            />
            </Suspense>
          ) : null}
          reviewButtonRef={reviewTrigger}
          compactLayout={compactLayout}
          taskRailCollapsed={taskRailCollapsed}
          reviewPanelOpen={reviewPanelOpen}
          terminalOpen={terminalOpen}
          terminalSupported={interactiveTerminalsSupported && terminalActions !== undefined}
          openLocationVisible={platform.host === "desktop" && projection.productHost.available}
          onOpenLocation={() => void revealCurrentWorkspace()}
          onToggleTasks={() => {
            if (compactLayout) {
              setCompactPane("tasks");
              return;
            }
            setTaskRailCollapsed((collapsed) => !collapsed);
          }}
          onSwitchTask={() => {
            setCommandPaletteOpen(true);
            if (compactLayout) {
              return;
            }
          }}
          onOpenUsage={() => {
            updateDetailTab("evidence");
            if (reviewWorkspaceLayout) {
              setReviewSurface({ kind: "overview" });
              return;
            }
            setReviewSurface((surface) => surface?.kind === "panel"
              ? undefined
              : { kind: "panel" });
          }}
          onToggleReview={() => {
            if (reviewPanelOpen) {
              setReviewSurface(undefined);
              return;
            }
            // Enter the concern that actually exists. UNKNOWN/recovery must
            // never strand the user in an empty Changes tab.
            const preferredTab = preferredReviewTab(projection);
            if (preferredTab === "changes") void actions.ensureSessionDiff?.();
            updateDetailTab(preferredTab);
            if (reviewWorkspaceLayout) {
              setReviewSurface({ kind: "overview" });
              return;
            }
            setReviewSurface({ kind: "panel" });
          }}
          onToggleTerminal={() => setTerminalOpen((open) => !open)}
        />}
        {reviewWorkspace === "diff" ? (
          <section className="flex min-h-0 min-w-0 flex-1 flex-col" aria-label={i18n.t("review.workspace.label")}>
            <header className="flex h-[3.25rem] shrink-0 items-center gap-3 border-b px-5">
              <Button
                variant="ghost"
                size="sm"
                onClick={() => {
                  updateDetailTab("changes");
                  setReviewSurface({ kind: "overview" });
                }}
              >
                <ArrowLeft className="size-3.5" aria-hidden="true" />
                {i18n.t("review.workspace.backToReview")}
              </Button>
              <span className="min-w-0 flex-1">
                <h1
                  ref={reviewHeading}
                  tabIndex={-1}
                  title={selectedSession?.title ?? i18n.t("review.workspace.label")}
                  className="m-0 block truncate text-sm font-semibold outline-none"
                >
                  {selectedSession?.title ?? i18n.t("review.workspace.label")}
                </h1>
                <span className="block truncate text-xs text-[var(--muted-foreground)]">
                  {projection.changes.some((change) => change.lineCountsKnown === false)
                    ? i18n.t("review.fileCount", { count: projection.changes.length }) + " · " + i18n.t("review.lineCountsUnknown")
                    : i18n.t("review.workspace.files", {
                    count: projection.changes.length,
                    additions: projection.changes.reduce((total, change) => total + change.additions, 0),
                    deletions: projection.changes.reduce((total, change) => total + change.deletions, 0),
                  })}
                </span>
              </span>
              {reviewFeedback.length > 0 && (
                <Button variant="primary" size="sm" onClick={editReviewFeedback}>
                  {i18n.t("review.feedback.edit", { count: reviewFeedback.length })}
                </Button>
              )}
              {(projection.verification.status === "running"
                || projection.verification.status === "passed"
                || projection.verification.status === "failed"
                || projection.verification.attempts.length > 0) && (
                <span className="hidden text-xs text-[var(--muted-foreground)] sm:inline">
                  {i18n.t("review.workspace.checks", {
                    status: verificationProductStatusLabel(projection.verification, i18n.locale),
                  })}
                </span>
              )}
              {reviewTerminalButton}
              {isWorkspaceChangeOutcome(selectedSession?.taskOutcome) && selectedSession?.taskOutcome !== "delivered"
                && reviewReadiness !== "ready"
                && projection.verification.status !== "running" && (
                <Button variant="primary" size="sm" onClick={prepareVerificationRequest}>
                  {i18n.t(reviewReadiness === "blocked"
                    ? "review.completion.addressFailures"
                    : "review.completion.requestChecks")}
                </Button>
              )}
              {isWorkspaceChangeOutcome(selectedSession?.taskOutcome)
                && selectedSession?.taskOutcome !== "reverted"
                && reviewReadiness === "ready"
                && pendingReviewFeedbackCount === 0
                && gitDeliverySupported
                && selectedActiveTask === undefined && (
                <Button variant="primary" size="sm" onClick={() => void prepareGitDelivery()}>
                  {i18n.t(selectedSession?.taskOutcome === "delivered"
                    ? "delivery.continue" : "delivery.action")}
                </Button>
              )}
              {workspaceRevertSupported && selectedActiveTask === undefined && pendingReviewFeedbackCount === 0
                && isWorkspaceChangeOutcome(selectedSession?.taskOutcome)
                && selectedSession?.taskOutcome !== "delivered"
                && selectedSession?.taskOutcome !== "reverted" && (
                <Button variant="ghost" size="sm" onClick={prepareWorkspaceRevert}>
                  {i18n.t("revert.action")}
                </Button>
              )}
            </header>
            <Suspense fallback={<ReviewPanelFallback presentation="workspace" />}>
            <DeferredReviewPanel
              presentation="workspace"
              draftAvailable={productStateAvailable}
              {...filePreviewProps}
              commandRegistry={registry}
              projection={projection}
              {...(selectedOutputArtifacts === undefined ? {} : { outputArtifacts: selectedOutputArtifacts })}
              {...(reviewSurface?.kind === "diff" && reviewSurface.path !== undefined
                ? { initialSelectedPath: reviewSurface.path }
                : {})}
              onReconcile={(rowId) => void reconcile(rowId)}
              reconcilingRowId={reconcilingRowId}
              onCreateComment={queueReviewFeedback}
              draftComments={reviewFeedback}
              pendingReviewFeedbackCount={pendingReviewFeedbackCount}
              onOpenPendingReviewFeedback={returnToPendingReviewFeedback}
              onAddReference={insertComposerReference}
              onSearchReferences={searchWorkspaceReferences}
              onPreviewReference={previewWorkspaceReference}
              onReadArtifactPage={actions.readArtifactPage}
              {...(actions.readDiffPatch === undefined ? {} : { onReadDiffPatch: actions.readDiffPatch })}
              {...(platform.host === "desktop" ? {
                onRevealPath: revealWorkspacePath,
                onOpenExternalEditor: openWorkspacePathExternally,
              } : {})}
              tab={detailTabValue(productState.preferences.lastDetailTab)}
              onTabChange={(nextTab) => {
                changeReviewTab(nextTab);
                if (nextTab === "changes") {
                  void actions.ensureSessionDiff?.();
                  setReviewSurface({ kind: "overview" });
                }
              }}
            />
            </Suspense>
            {renderTaskControlDock(true)}
            {renderComposer("dock")}
          </section>
        ) : reviewWorkspace === "overview" ? (
          <section className="flex min-h-0 min-w-0 flex-1 flex-col" aria-label={i18n.t("review.label")}>
            <header className="flex h-[3.25rem] shrink-0 items-center gap-3 border-b px-5">
              <Button variant="ghost" size="sm" onClick={returnToTask}>
                <ArrowLeft className="size-3.5" aria-hidden="true" />
                {i18n.t("review.workspace.back")}
              </Button>
              <span className="min-w-0 flex-1">
                <h1
                  ref={reviewHeading}
                  tabIndex={-1}
                  className="m-0 block truncate text-sm font-semibold tracking-[-0.015em] outline-none"
                >
                  {selectedSession?.title ?? i18n.t("review.label")}
                </h1>
                <span className="mt-0.5 block truncate text-xs text-[var(--muted-foreground)]">
                  {i18n.t("review.label")}
                  {selectedSessionWorkspaceName.length > 0
                    ? ` · ${selectedSessionWorkspaceName}${selectedSessionBranch.length > 0
                      ? ` · ${selectedSessionBranch}`
                      : ""}`
                    : ""}
                </span>
              </span>
              {reviewTerminalButton}
            </header>
            <Suspense fallback={<ReviewPanelFallback presentation="sheet" />}>
            <DeferredReviewPanel
              presentation="sheet"
              draftAvailable={productStateAvailable}
              {...filePreviewProps}
              projection={projection}
              {...(selectedOutputArtifacts === undefined ? {} : { outputArtifacts: selectedOutputArtifacts })}
              onReconcile={(rowId) => void reconcile(rowId)}
              reconcilingRowId={reconcilingRowId}
              onCreateComment={insertComposerReferenceAndReturn}
              onAddReference={insertComposerReferenceAndReturn}
              onSearchReferences={searchWorkspaceReferences}
              onPreviewReference={previewWorkspaceReference}
              onReadArtifactPage={actions.readArtifactPage}
              {...(actions.readDiffPatch === undefined ? {} : { onReadDiffPatch: actions.readDiffPatch })}
              onOpenReview={openReviewDiff}
              pendingReviewFeedbackCount={pendingReviewFeedbackCount}
              onOpenPendingReviewFeedback={returnToPendingReviewFeedback}
              {...(gitDeliverySupported && selectedActiveTask === undefined && pendingReviewFeedbackCount === 0
                ? { onPrepareDelivery: () => void prepareGitDelivery() }
                : {})}
              {...(workspaceRevertSupported && selectedActiveTask === undefined && pendingReviewFeedbackCount === 0
                ? { onRevertChanges: prepareWorkspaceRevert }
                : {})}
              {...(productStateAvailable ? { onRequestChecks: prepareVerificationRequest } : {})}
              {...(platform.host === "desktop" ? {
                onRevealPath: revealWorkspacePath,
                onOpenExternalEditor: openWorkspacePathExternally,
              } : {})}
              tab={detailTabValue(productState.preferences.lastDetailTab)}
              onTabChange={changeReviewTab}
            />
            </Suspense>
            {renderTaskControlDock(true)}
            {renderComposer("dock")}
          </section>
        ) : isNewTask ? (
          <section className="flex min-w-0 flex-1 flex-col" aria-label={i18n.t("newTask.region")}>
            <ConnectionNotice projection={projection} />
            <NewTaskLanding
              workspaceName={projection.productHost.available
                ? projection.productHost.workspaceName
                : i18n.t("header.loadingWorkspace")}
              branch={projection.productHost.branch}
              showStarters={!draftHasContent}
              onStarter={applyNewTaskStarter}
              onBrowse={() => setReferencePickerOpen(true)}
            >
              {renderComposer("landing")}
            </NewTaskLanding>
          </section>
        ) : (
        <div className="flex min-h-0 min-w-0 flex-1" data-task-workspace>
          <section className="flex min-w-0 flex-1 flex-col" aria-label={i18n.t("workbench.label")}>
            <ConnectionNotice projection={projection} />
            <TimelineView
              projection={projection}
              onOpenProviderSettings={openTimelineProviderSettings}
              mode={productState.preferences.transcriptMode}
              onOpenOutput={openTimelineOutput}
              onOpenReview={openReviewDiff}
              {...(actions.sessionHistoricalFork && actions.forkSession !== undefined && selectedActiveTask === undefined ? {
                onBranchFromVersion: forkAndSelectSession,
              } : {})}
              {...(historyHasMore ? { onLoadEarlier: loadEarlierSessionHistory } : {})}
              loadingEarlier={historyLoading}
            />
            {renderTaskControlDock(reviewPanelOpen)}
            {renderComposer("dock")}
          </section>
          {reviewPanelOpen && (
            <>
              <PanelResizeHandle
                label={i18n.t("resize.review")}
                value={productState.preferences.reviewWidth}
                min={320}
                max={720}
                direction={-1}
                onChange={(value) => updatePanelWidth("reviewWidth", value)}
              />
              <Suspense fallback={<ReviewPanelFallback presentation="panel" />}>
            <DeferredReviewPanel
              presentation="panel"
              draftAvailable={productStateAvailable}
                {...filePreviewProps}
                projection={projection}
                {...(selectedOutputArtifacts === undefined ? {} : { outputArtifacts: selectedOutputArtifacts })}
                onReconcile={(rowId) => void reconcile(rowId)}
                reconcilingRowId={reconcilingRowId}
                onCreateComment={insertComposerReference}
                onAddReference={insertComposerReference}
                onSearchReferences={searchWorkspaceReferences}
                onPreviewReference={previewWorkspaceReference}
                onReadArtifactPage={actions.readArtifactPage}
                {...(actions.readDiffPatch === undefined ? {} : { onReadDiffPatch: actions.readDiffPatch })}
                onOpenReview={openReviewDiff}
                pendingReviewFeedbackCount={pendingReviewFeedbackCount}
                onOpenPendingReviewFeedback={returnToPendingReviewFeedback}
                {...(gitDeliverySupported && selectedActiveTask === undefined && pendingReviewFeedbackCount === 0
                  ? { onPrepareDelivery: () => void prepareGitDelivery() }
                  : {})}
                {...(workspaceRevertSupported && selectedActiveTask === undefined && pendingReviewFeedbackCount === 0
                  ? { onRevertChanges: prepareWorkspaceRevert }
                  : {})}
                {...(productStateAvailable ? { onRequestChecks: prepareVerificationRequest } : {})}
                {...(platform.host === "desktop" ? {
                  onRevealPath: revealWorkspacePath,
                  onOpenExternalEditor: openWorkspacePathExternally,
                } : {})}
                tab={detailTabValue(productState.preferences.lastDetailTab)}
                onTabChange={changeReviewTab}
              />
              </Suspense>
            </>
          )}
        </div>
        )}
        {terminalOpen && projection.selectedSessionId.length > 0 && terminalActions !== undefined && (
          <Suspense fallback={<TerminalPanelFallback onClose={() => setTerminalOpen(false)} />}>
            <DeferredTerminalPanel
              key={projection.selectedSessionId}
              sessionId={projection.selectedSessionId}
              actions={terminalActions}
              onClose={() => setTerminalOpen(false)}
            />
          </Suspense>
        )}
        </div>
      </div>
      {compactPane === "tasks" && <Suspense fallback={null}>
      <Sheet
        open={compactPane === "tasks"}
        onOpenChange={(open) => !open && setCompactPane(undefined)}
        side="left"
        title={i18n.t("session.heading")}
        description={i18n.t("sheet.tasks.description")}
        closeLabel={i18n.t("common.close")}
      >
        <DeferredSessionRail
          presentation="sheet"
          sessions={projection.sessions}
          archivedSessions={projection.archivedSessions}
          activeSessionTotal={projection.sessionDirectory.activeTotal}
          archivedSessionTotal={projection.sessionDirectory.archivedTotal}
          activeSessionsHaveMore={projection.sessionDirectory.activeNextCursor.length > 0
            && projection.sessions.length < projection.sessionDirectory.activeTotal}
          archivedSessionsHaveMore={projection.sessionDirectory.archivedNextCursor.length > 0
            && projection.archivedSessions.length < projection.sessionDirectory.archivedTotal}
          sessionDirectoryLoading={sessionDirectoryLoading.length > 0}
          onLoadMoreSessions={loadMoreSessionDirectory}
          onSearchProjectTasks={actions.searchProjectTasks}
          selectedSessionId={projection.selectedSessionId}
          {...(selectedSessionAttention === undefined ? {} : { selectedSessionAttention })}
          onSelect={(sessionId) => {
            void selectSession(sessionId);
            setCompactPane(undefined);
          }}
          {...(actions.prefetchSession === undefined
            ? {} : { onPrefetch: actions.prefetchSession })}
          switchingSessionId={switchingSessionId}
          onNew={() => {
            void registry.execute("session.new");
            setCompactPane(undefined);
          }}
          {...(actions.renameSession === undefined ? {} : { onRename: actions.renameSession })}
          {...(actions.forkSession === undefined ? {} : { onFork: forkAndSelectSession })}
          {...(actions.archiveSession === undefined ? {} : {
            onArchive: (id: string, archived: boolean) => railNavigation.current.archiveSession(id, archived),
            onRestoreAndSelect: async (sessionId: string) => {
              const accepted = await restoreAndSelectSession(sessionId);
              if (accepted) setCompactPane((current) => current === "tasks" ? undefined : current);
              return accepted;
            },
          })}
          {...(actions.deleteSession === undefined ? {} : { onDelete: (id: string) => railNavigation.current.deleteSession(id) })}
          archiveDisabled={(session) => !canArchiveSession(session.phase)}
          deleteDisabled={(session) => !canArchiveSession(session.phase)}
          searchOpen={false}
          searchLabel={i18n.t("commandCenter.title")}
          onSearchOpenChange={(open) => {
            if (open) {
              setCompactPane(undefined);
              setCommandPaletteOpen(true);
            }
          }}
          project={{
            name: projection.productHost.available ? projection.productHost.workspaceName : i18n.t("header.loadingWorkspace"),
            repository: projection.productHost.workspacePath,
            branch: projection.productHost.branch,
            ...(projection.productHost.dirtyKnown ? { dirty: projection.productHost.dirty } : {}),
          }}
          projects={projection.projects}
          {...(platform.host === "desktop" ? {
            recentProjects,
            onOpenRecentProject: openProject,
            onSwitchProject: () => setProjectPickerOpen(true),
            ...(managedWorktreesSupported && actions.createManagedWorktree !== undefined ? {
              onNewWorktree: () => {
                setCompactPane(undefined);
                void createManagedWorktree();
              },
              worktreeCreating,
            } : {}),
            projectSwitchDisabled: !canSwitchWorkspace(projection.sessions),
            projectTransitioning: workspaceTransitioning,
          } : {})}
          onOpenSettings={() => {
            setCompactPane(undefined);
            openSettings();
          }}
        />
      </Sheet>
      </Suspense>}
      {settingsOpen && <Suspense fallback={<SettingsDialogFallback onClose={() => setSettingsOpen(false)} />}>
      <DeferredSettingsDialog
        platform={platform}
        open={settingsOpen}
        initialSection={settingsSection}
        {...(settingsProvider === undefined ? {} : { initialProvider: settingsProvider })}
        onOpenChange={setSettingsOpen}
        preferences={productState.preferences}
        onPreferencesChange={updatePreferences}
        runtimeProfile={projection.productHost}
        {...(selectedSession === undefined ? {} : {
          activeSessionProfile: {
            provider: selectedSession.provider,
            model: selectedSession.model,
            reasoningEffort: selectedSession.reasoningEffort,
          },
        })}
        configurationRestartBlocked={activeTasks.length > 0}
        sessionId={projection.selectedSessionId}
        listApprovalGrants={actions.listApprovalGrants}
        revokeApprovalGrant={actions.revokeApprovalGrant}
        {...(actions.checkProviderStatus === undefined
          ? {}
          : { checkProviderStatus: actions.checkProviderStatus })}
      />
      </Suspense>}
      {platform.host === "desktop" && projectPickerOpen && (
        <Suspense fallback={null}>
          <ProjectPickerDialog
            open={projectPickerOpen}
            onOpenChange={setProjectPickerOpen}
            current={{
              path: projection.productHost.workspacePath,
              name: projection.productHost.workspaceName,
              branch: projection.productHost.branch,
            }}
            recentProjects={recentProjects}
            projects={projection.projects}
            disabled={!canSwitchWorkspace(projection.sessions) || workspaceTransitioning}
            onOpenProject={openProject}
            onBrowse={selectProject}
          />
        </Suspense>
      )}
      {commandPaletteOpen && <Suspense fallback={null}>
      <DeferredCommandCenter
        registry={registry}
        open={commandPaletteOpen}
        onOpenChange={setCommandPaletteOpen}
        recentTasks={commandCenterRecentTasks}
        searchTasks={searchCommandCenterTasks}
        searchReferences={searchCommandCenterReferences}
        canOpenOtherProjects={platform.host === "desktop"}
        onOpenTask={openCommandCenterTask}
        onSelectReference={insertComposerReferenceAndReturn}
      />
      </Suspense>}
      {gitDeliveryOpen && gitDeliveryActions !== undefined && (
        <Suspense fallback={null}>
          <GitDeliveryDialog
            open
            onOpenChange={setGitDeliveryOpen}
            delivery={projection.gitDelivery}
            executionEnvironment={selectedSession?.executionEnvironment ?? "local"}
            onCommit={gitDeliveryActions.commit}
            onRefresh={prepareGitDelivery}
            onReconcile={gitDeliveryActions.reconcile}
            onPreviewPush={gitDeliveryActions.previewPush}
            onPush={gitDeliveryActions.push}
            onReconcilePush={gitDeliveryActions.reconcilePush}
            onPreviewPullRequest={gitDeliveryActions.previewPullRequest}
            onCreatePullRequest={gitDeliveryActions.createPullRequest}
            onReconcilePullRequest={gitDeliveryActions.reconcilePullRequest}
            onDone={() => {
              setGitDeliveryOpen(false);
              setReviewSurface(undefined);
            }}
          />
        </Suspense>
      )}
      {workspaceRevertOpen && workspaceRevertActions !== undefined && (() => {
        const runId = projection.changes.find((change) => change.runId.length > 0)?.runId ?? "";
        return runId.length === 0 ? null : (
          <Suspense fallback={null}>
            <WorkspaceRevertDialog
              sessionId={projection.selectedSessionId}
              runId={runId}
              onOpenChange={setWorkspaceRevertOpen}
              onPreview={workspaceRevertActions.preview}
              onApply={workspaceRevertActions.apply}
              onReconcile={workspaceRevertActions.reconcile}
              onDone={() => {
                setWorkspaceRevertOpen(false);
                setReviewSurface(undefined);
                void actions.selectSession(projection.selectedSessionId);
              }}
            />
          </Suspense>
        );
      })()}
      {referencePickerOpen && <Suspense fallback={null}>
      <DeferredReferencePickerDialog
        open={referencePickerOpen}
        onOpenChange={setReferencePickerOpen}
        search={searchWorkspaceReferences}
        preview={previewWorkspaceReference}
        onSelect={(reference) => {
          referenceInserter.current?.(reference);
          setReferencePickerOpen(false);
        }}
      />
      </Suspense>}
      <NotificationCenterGate store={notices} />
    </main>
    </WorkspaceFileLinkContext.Provider>
    </ProductI18nProvider>
  );
}

function availableModelProfileId(
  profiles: ProjectionSnapshot["productHost"]["modelProfiles"],
  profileId: string,
): string {
  return profileId.length > 0 && profiles.some((profile) => profile.profileId === profileId)
    ? profileId
    : "";
}

function WorkbenchHeader({
  projection,
  taskBriefAction,
  reviewButtonRef,
  compactLayout,
  taskRailCollapsed,
  reviewPanelOpen,
  terminalOpen,
  terminalSupported,
  openLocationVisible,
  onToggleTasks,
  onOpenLocation,
  onSwitchTask,
  onOpenUsage,
  onToggleReview,
  onToggleTerminal,
}: {
  readonly projection: ProjectionSnapshot;
  readonly taskBriefAction: ReactNode;
  readonly reviewButtonRef: Ref<HTMLButtonElement>;
  readonly compactLayout: boolean;
  readonly taskRailCollapsed: boolean;
  readonly reviewPanelOpen: boolean;
  readonly terminalOpen: boolean;
  readonly terminalSupported: boolean;
  readonly openLocationVisible: boolean;
  readonly onToggleTasks: () => void;
  readonly onOpenLocation: () => void;
  readonly onSwitchTask: () => void;
  readonly onOpenUsage: () => void;
  readonly onToggleReview: () => void;
  readonly onToggleTerminal: () => void;
}) {
  const i18n = useProductI18n();
  const host = projection.productHost;
  const selectedTask = projection.sessions.find((session) => session.id === projection.selectedSessionId);
  const taskRailOpen = !compactLayout && !taskRailCollapsed;
  const attentionTaskCount = projection.sessions.filter(
    (session) => session.workThreadState === "needs-you",
  ).length;
  const taskRailLabel = i18n.t(
    attentionTaskCount > 0
      ? taskRailOpen
        ? "header.hideTasksWithAttention"
        : "header.openTasksWithAttention"
      : taskRailOpen
        ? "header.hideTasks"
        : "header.openTasks",
    { count: attentionTaskCount },
  );
  return (
    <header
      data-workbench-header
      className="flex h-[var(--header-height)] shrink-0 items-center gap-3 border-b border-[var(--border)]/50 bg-[var(--titlebar)]/92 px-5 backdrop-blur-xl"
    >
      <button
        type="button"
        className="flex min-w-0 items-center gap-2.5 rounded-[var(--radius)] px-1 py-1 text-left outline-none transition-colors duration-150 hover:bg-[var(--accent)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55"
        title={host.workspacePath || undefined}
        aria-label={i18n.t("header.switchTask")}
        onClick={onSwitchTask}
      >
        <span className="grid size-6 shrink-0 place-items-center text-[var(--muted-foreground)]">
          <Folder aria-hidden="true" className="size-4" />
        </span>
        <span className="min-w-0">
          <h1 className="m-0 truncate text-sm font-semibold tracking-[-0.015em]">
            {selectedTask?.title || i18n.t("header.newTask")}
          </h1>
          <span className="mt-0.5 block truncate text-xs text-[var(--muted-foreground)]">
            {selectedTask?.repository.length
              ? taskRepositoryName(selectedTask.repository)
              : host.workspaceName}
            {(selectedTask === undefined ? host.branch : sessionBranchLabel(i18n, selectedTask)).length > 0
              ? ` · ${selectedTask === undefined ? host.branch : sessionBranchLabel(i18n, selectedTask)}`
              : ""}
          </span>
        </span>
        <ChevronDown aria-hidden="true" className="size-3.5 shrink-0 text-[var(--muted-foreground)]" />
      </button>
      <div className="ml-auto flex items-center gap-1 text-[var(--muted-foreground)]">
        {selectedTask !== undefined
          && providerUsageHasEvidence(projection.usage) && (
          <Suspense fallback={null}>
            <DeferredRunUsageSummary usage={projection.usage} onOpen={onOpenUsage} />
          </Suspense>
        )}
        {openLocationVisible && (
          <Button
            variant="secondary"
            size="sm"
            aria-label={i18n.t("header.openLocation")}
            onClick={onOpenLocation}
          >
            <FolderOpen aria-hidden="true" className="size-4" />
            <span className="hidden sm:inline">{i18n.t("header.openLocation")}</span>
          </Button>
        )}
        {selectedTask !== undefined && terminalSupported && (
          <Button
            variant={terminalOpen ? "secondary" : "ghost"}
            size="icon"
            aria-label={i18n.t(terminalOpen ? "terminal.hide" : "terminal.open")}
            aria-expanded={terminalOpen}
            aria-controls="longo-terminal-panel"
            data-terminal-open={terminalOpen}
            onClick={onToggleTerminal}
          >
            <SquareTerminal aria-hidden="true" className="size-4" />
          </Button>
        )}
        <Button
          className={cx("relative", !taskRailCollapsed && "min-[1440px]:hidden")}
          variant="ghost"
          size="icon"
          aria-label={taskRailLabel}
          title={taskRailLabel}
          data-task-rail-collapsed={taskRailCollapsed}
          onClick={onToggleTasks}
        >
          <ListTodo aria-hidden="true" className="size-4" />
          {attentionTaskCount > 0 && (
            <span className="absolute right-1 top-1 size-1.5 rounded-full bg-[var(--warning)]" aria-hidden="true" />
          )}
        </Button>
        {selectedTask !== undefined && (
          <Button
            ref={reviewButtonRef}
            className="relative"
            variant="secondary"
            size="sm"
            aria-label={i18n.t(reviewPanelOpen
              ? "header.closeReview"
              : projection.changes.length > 0
                ? "header.openReview"
                : "header.openReviewGeneral")}
            aria-expanded={reviewPanelOpen}
            aria-controls="review-panel"
            data-review-panel-open={reviewPanelOpen}
            onClick={onToggleReview}
          >
            <Files aria-hidden="true" className="size-4" />
            <span className="hidden sm:inline">{i18n.t(projection.changes.length > 0
              ? "review.changes"
              : "review.open")}</span>
            {projection.changes.length > 0 && (
              <span
                className="min-w-4 rounded-full bg-[var(--brand-soft)] px-1.5 text-center text-[0.65rem] font-semibold leading-4 text-[var(--brand)] tabular-nums"
                aria-label={i18n.t("header.reviewCount", { count: projection.changes.length })}
              >
                {projection.changes.length > 9 ? "9+" : projection.changes.length}
              </span>
            )}
          </Button>
        )}
        {taskBriefAction}
      </div>
    </header>
  );
}
