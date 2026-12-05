import type {
  ArtifactRef,
  ChangeFileView,
  ProjectionSnapshot,
} from "@ohyusu/longo-app-client/projection";
import {
  AppProtocolViolation,
  AppRemoteError,
  AppTransportClosed,
} from "@ohyusu/longo-app-client/client";
import {
  type ArtifactDecodeState,
  type ArtifactPageReadOptions,
  type ProjectedArtifactPage,
} from "@ohyusu/longo-app-client/artifact-viewer";
import { useArtifactNavigation, type ArtifactViewerState } from "./use-artifact-navigation";
import type { PromptReference, ReviewCommentRef } from "@ohyusu/longo-app-client/prompt";
import {
  Check,
  ArrowLeft,
  AlertTriangle,
  ChevronLeft,
  ChevronRight,
  CircleAlert,
  FileCheck2,
  FileCode2,
  FilePlus2,
  FolderSearch,
  ExternalLink,
  LoaderCircle,
  ScrollText,
  MessageSquarePlus,
  RotateCcw,
  X,
} from "lucide-react";
import {
  useCallback,
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import {
  DiffView,
  type DiffLineRange,
} from "@/foundation/diff/diff-view";
import {
  deliverySummary,
  verificationAttemptExplanation,
  verificationKindLabel,
  verificationProductStatusLabel,
} from "@/projection/verification-presentation";
import { Button } from "@/foundation/ui/button";
import { cx } from "@/foundation/ui/cx";
import { createDeferredComponent } from "@/foundation/ui/deferred-component";
import { EmptyState } from "@/foundation/ui/empty-state";
import { Tabs, type TabDefinition } from "@/foundation/ui/tabs";
import type { CommandRegistry } from "@/foundation/commands/command-registry";
import { DiagnosticCopyAction } from "@/product/errors/diagnostic-copy-action";
import { DiagnosticDisclosure } from "@/product/errors/diagnostic-disclosure";
import { technicalFailureEvidence } from "@/product/errors/technical-evidence";
import { projectionCopy, useProductI18n, type ProductI18n } from "@/product/i18n/product-i18n";
import { DeferredFeatureFailure } from "@/product/loading/deferred-feature-failure";
import type {
  WorkspaceFilePreviewView,
  WorkspaceReferenceSearchView,
} from "@/product/composer/reference-picker-dialog";
import {
  isInterruptedTaskOutcome,
  isWorkspaceChangeOutcome,
  taskCompletionReadiness,
} from "./task-completion-readiness";
import { WorkspaceFilesView } from "./workspace-files-view";
import type { WorkspaceFileLink } from "@/foundation/markdown/workspace-file-link";
import { ChangedFileList } from "./changed-file-list";
import { providerUsageHasEvidence } from "./provider-usage-presentation";
import {
  defaultTabForDomain,
  evidenceTab,
  reviewDomain,
  verificationTabTone,
} from "./review-tabs";

const DeferredTaskCompletionCard = createDeferredComponent(
  () => import("./task-completion-card").then((module) => module.TaskCompletionCard),
  {
    pending: () => <div className="h-20 border-b border-[var(--border)]/55" aria-hidden="true" />,
    failed: (_props, retry) => (
      <div className="min-h-20 shrink-0 border-b border-[var(--border)]/55 px-5 py-3">
        <ReviewCardModuleFailure feature="completion" onRetry={retry} />
      </div>
    ),
  },
);
const DeferredUsageEvidenceCard = createDeferredComponent(
  () => import("./usage-evidence-card").then((module) => module.UsageEvidenceCard),
  {
    pending: () => (
      <div className="rounded-xl border bg-[var(--card)]" style={{ minHeight: 220 }} aria-hidden="true" />
    ),
    failed: (_props, retry) => (
      <div className="rounded-xl border bg-[var(--card)] p-3" style={{ minHeight: 220 }}>
        <ReviewCardModuleFailure feature="usage" onRetry={retry} />
      </div>
    ),
  },
);

function ReviewCardModuleFailure({
  feature,
  onRetry,
}: {
  readonly feature: "completion" | "usage";
  readonly onRetry: () => void;
}) {
  const { t } = useProductI18n();
  return <DeferredFeatureFailure
    label={t(feature === "completion" ? "review.completion.label" : "review.usage.title")}
    onRetry={onRetry}
  />;
}

export function ReviewPanel({
  projection,
  outputArtifacts,
  onCreateComment,
  onAddReference,
  draftAvailable = true,
  onSearchReferences,
  onPreviewReference,
  fileTarget,
  onOpenFile,
  onReadArtifactPage,
  onReadDiffPatch,
  onReconcile = () => {},
  reconcilingRowId = "",
  onRevealPath,
  onOpenExternalEditor,
  onOpenReview,
  onPrepareDelivery,
  onRevertChanges,
  onRequestChecks,
  initialSelectedPath,
  pendingReviewFeedbackCount = 0,
  onOpenPendingReviewFeedback,
  draftComments = [],
  tab,
  onTabChange,
  presentation = "panel",
  commandRegistry,
}: {
  readonly projection: ProjectionSnapshot;
  /** UI-selected exact command output; omission shows the current Run output set. */
  readonly outputArtifacts?: readonly ArtifactRef[];
  readonly onCreateComment: (comment: ReviewCommentRef) => void;
  readonly onAddReference: (reference: PromptReference) => void;
  readonly draftAvailable?: boolean;
  readonly onSearchReferences: (
    query: string,
    scope: "workspace",
  ) => Promise<WorkspaceReferenceSearchView>;
  readonly onPreviewReference: (reference: PromptReference) => Promise<WorkspaceFilePreviewView>;
  readonly fileTarget?: WorkspaceFileLink;
  readonly onOpenFile?: (target: WorkspaceFileLink) => Promise<WorkspaceFilePreviewView>;
  readonly onReadArtifactPage: (
    artifact: ArtifactRef,
    offset: number,
    state: ArtifactDecodeState,
    options?: ArtifactPageReadOptions,
  ) => Promise<ProjectedArtifactPage>;
  readonly onReadDiffPatch?: (artifact: ArtifactRef) => Promise<string>;
  readonly onReconcile?: (rowId: string) => void;
  readonly reconcilingRowId?: string;
  readonly onRevealPath?: (path: string) => Promise<void>;
  readonly onOpenExternalEditor?: (path: string) => Promise<void>;
  readonly onOpenReview?: (path?: string) => void;
  readonly onPrepareDelivery?: () => void;
  readonly onRevertChanges?: () => void;
  readonly onRequestChecks?: () => void;
  readonly initialSelectedPath?: string;
  readonly pendingReviewFeedbackCount?: number;
  readonly onOpenPendingReviewFeedback?: () => void;
  readonly draftComments?: readonly ReviewCommentRef[];
  readonly tab: string;
  readonly onTabChange: (tab: string) => void;
  readonly presentation?: "panel" | "workspace" | "sheet";
  readonly commandRegistry?: CommandRegistry;
}) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const selectedSession = projection.sessions.find(
    (session) => session.id === projection.selectedSessionId,
  );
  const [selectedPath, setSelectedPath] = useState(() =>
    projection.changes.some((change) => change.path === initialSelectedPath)
      ? initialSelectedPath ?? ""
      : projection.changes[0]?.path ?? "");
  const selected = projection.changes.find((change) => change.path === selectedPath)
    ?? projection.changes[0];
  const selectedIndex = selected === undefined
    ? -1
    : projection.changes.findIndex((change) => change.path === selected.path);
  const artifactScope = JSON.stringify([projection.selectedSessionId, initialSelectedPath]);
  const artifactNavigation = useArtifactNavigation(artifactScope, onReadArtifactPage);
  const artifactViewer = artifactNavigation.viewer;
  const artifactReturnFocus = useRef<{
    readonly scope: string;
    readonly trigger: HTMLElement;
    restore: boolean;
  } | undefined>(undefined);
  const openArtifact = useCallback((artifact: ArtifactRef, trigger: HTMLElement) => {
    artifactReturnFocus.current = { scope: artifactScope, trigger, restore: false };
    void artifactNavigation.open(artifact);
  }, [artifactNavigation.open, artifactScope]);
  const closeArtifact = useCallback(() => {
    if (artifactReturnFocus.current !== undefined) artifactReturnFocus.current.restore = true;
    artifactNavigation.close();
  }, [artifactNavigation.close]);
  useLayoutEffect(() => {
    if (artifactViewer !== undefined) return;
    const origin = artifactReturnFocus.current;
    artifactReturnFocus.current = undefined;
    if (origin?.restore !== true || origin.scope !== artifactScope || !origin.trigger.isConnected) return;
    // The background is interactive again after this commit. Do not steal focus
    // from another Workbench surface or restore a retired Session's trigger.
    const document = origin.trigger.ownerDocument;
    if (document.activeElement === document.body || document.activeElement === null) {
      origin.trigger.focus({ preventScroll: true });
    }
  }, [artifactScope, artifactViewer]);
  const unknownRows = projection.committedRows.filter((row) => row.kind === "unknown");
  const recoveryRows = projection.committedRows.filter((row) => row.kind === "recovery");
  const resumableRow = [...recoveryRows].reverse().find((row) =>
    row.sessionId === selectedSession?.id && row.prepareAvailable)
    ?? [...unknownRows].reverse().find((row) =>
      row.sessionId === selectedSession?.id && row.reconcileAvailable);
  const outcomeEvidenceCount = new Set([
    ...unknownRows.map((row) => row.sessionId),
    ...recoveryRows.map((row) => row.sessionId),
  ]).size;
  const evidenceCount = outcomeEvidenceCount + uniqueArtifacts([
    ...projection.runArtifacts.artifacts,
    ...projection.verification.artifacts,
    ...projection.committedRows.flatMap((row) => row.kind === "command" ? row.artifacts : []),
    ...unknownRows.flatMap((row) => row.evidence),
  ]).length + (providerUsageHasEvidence(projection.usage) ? 1 : 0);
  const presentedOutputArtifacts = uniqueArtifacts(outputArtifacts ?? [
    ...projection.runArtifacts.artifacts,
    ...projection.verification.artifacts,
    ...projection.committedRows.flatMap((row) => row.kind === "command" ? row.artifacts : []),
  ]).filter((artifact) => artifact.stream === "stdout" || artifact.stream === "stderr");
  const outputCount = (outputArtifacts === undefined
    ? projection.committedRows.filter((row) => row.kind === "command").length
    : 0) + presentedOutputArtifacts.length;
  const hasUnknown = unknownRows.length > 0;
  const verificationTone = hasUnknown
    ? "warning" as const
    : verificationTabTone(projection.verification.status);
  const commentCounts = useMemo(() => {
    const counts = new Map<string, number>();
    for (const comment of draftComments) counts.set(comment.file, (counts.get(comment.file) ?? 0) + 1);
    return counts;
  }, [draftComments]);

  useLayoutEffect(() => {
    if (commandRegistry === undefined || presentation !== "workspace") return;
    const unregister = [
      commandRegistry.register({
        id: "review.previousFile",
        label: t("command.reviewPreviousFile"),
        shortcut: "Mod+Shift+[",
        enabled: () => selectedIndex > 0,
        execute: () => {
          const previous = projection.changes[selectedIndex - 1];
          if (previous !== undefined) setSelectedPath(previous.path);
        },
      }),
      commandRegistry.register({
        id: "review.nextFile",
        label: t("command.reviewNextFile"),
        shortcut: "Mod+Shift+]",
        enabled: () => selectedIndex >= 0 && selectedIndex < projection.changes.length - 1,
        execute: () => {
          const next = projection.changes[selectedIndex + 1];
          if (next !== undefined) setSelectedPath(next.path);
        },
      }),
    ];
    return () => unregister.forEach((dispose) => dispose());
  }, [commandRegistry, presentation, projection.changes, selectedIndex, t]);

  useEffect(() => {
    setSelectedPath(projection.changes.some((change) => change.path === initialSelectedPath)
      ? initialSelectedPath ?? ""
      : projection.changes[0]?.path ?? "");
  }, [initialSelectedPath, projection.selectedSessionId]);

  const diffContent = (
    <DiffTab
      key={JSON.stringify([projection.selectedSessionId, selected?.runId, selected?.path, selected?.patchDigest, selected?.digest])}
      change={selected}
      currentIndex={selectedIndex}
      totalFiles={projection.changes.length}
      previousAvailable={selectedIndex > 0}
      nextAvailable={selectedIndex >= 0 && selectedIndex < projection.changes.length - 1}
      onBack={() => onTabChange("changes")}
      onPrevious={() => {
        const previous = projection.changes[selectedIndex - 1];
        if (previous !== undefined) setSelectedPath(previous.path);
      }}
      onNext={() => {
        const next = projection.changes[selectedIndex + 1];
        if (next !== undefined) setSelectedPath(next.path);
      }}
      showBack={presentation !== "workspace"}
      onCreateComment={onCreateComment}
      draftAvailable={draftAvailable}
      commentActionLabel={presentation === "workspace"
        ? t("review.diff.addToFeedback")
        : t("review.diff.addToTask")}
      {...(onReadDiffPatch === undefined ? {} : { onReadDiffPatch })}
      {...(onRevealPath === undefined ? {} : { onRevealPath })}
      {...(onOpenExternalEditor === undefined ? {} : { onOpenExternalEditor })}
    />
  );
  const taskCompletionVisible = selectedSession !== undefined
    && (selectedSession.taskOutcome === "answered"
      || isWorkspaceChangeOutcome(selectedSession.taskOutcome)
      || (projection.changes.length > 0
        && isInterruptedTaskOutcome(selectedSession.taskOutcome)));
  const evidenceTabs = useMemo<readonly TabDefinition[]>(() => [
    {
      value: "evidence",
      label: t("review.evidence.items"),
      content: (
        <EvidenceTab
          projection={projection}
          onOpenArtifact={openArtifact}
          onReconcile={onReconcile}
          reconcilingRowId={reconcilingRowId}
          showRecoveryAction={!taskCompletionVisible}
        />
      ),
    },
    {
      value: "output",
      label: t("review.output"),
      badge: outputCount,
      content: (
        <OutputTab
          projection={projection}
          artifacts={presentedOutputArtifacts}
          includeCommandRows={outputArtifacts === undefined}
          onOpenArtifact={openArtifact}
        />
      ),
    },
  ], [evidenceCount, onReconcile, openArtifact, outputArtifacts, outputCount, presentedOutputArtifacts, projection, t,
    taskCompletionVisible]);
  const domain = reviewDomain(tab);
  const tabs = useMemo<readonly TabDefinition[]>(() => [
    {
      value: "changes",
      label: t("review.changes"),
      badge: projection.changes.length,
      content: tab === "diff"
        ? diffContent
        : (
            <ChangesView
              changes={projection.changes}
              selectedPath={selected?.path ?? ""}
              onSelect={(path) => {
                setSelectedPath(path);
                if (presentation !== "workspace" && onOpenReview !== undefined) {
                  onOpenReview(path);
                  return;
                }
                onTabChange("diff");
              }}
            />
          ),
    },
    {
      value: "files",
      label: t("review.files"),
      content: (
        <WorkspaceFilesView
          key={`${projection.productHost.workspacePath}:${projection.selectedSessionId}`}
          {...(fileTarget === undefined ? {} : { fileTarget })}
          {...(onOpenFile === undefined ? {} : { openFile: onOpenFile })}
          changes={projection.changes}
          search={onSearchReferences}
          preview={onPreviewReference}
          {...(draftAvailable ? { onAddReference } : {})}
          {...(onRevealPath === undefined ? {} : { onRevealPath })}
          {...(onOpenExternalEditor === undefined ? {} : { onOpenExternalEditor })}
          onOpenChange={(path) => {
            setSelectedPath(path);
            if (presentation !== "workspace" && onOpenReview !== undefined) {
              onOpenReview(path);
              return;
            }
            onTabChange("diff");
          }}
        />
      ),
    },
    {
      value: "verification",
      label: t("review.verify"),
      ...(verificationTone === undefined ? {} : {
        status: verificationTone,
        statusLabel: hasUnknown
          ? t("review.verification.unknownBadge")
          : verificationProductStatusLabel(projection.verification, i18n.locale),
      }),
      content: (
        <VerificationTab
          projection={projection}
          onOpenArtifact={openArtifact}
          {...(onRequestChecks === undefined || taskCompletionVisible ? {} : { onRequestChecks })}
        />
      ),
    },
    {
      value: "evidence",
      label: t("review.evidence"),
      badge: evidenceCount,
      content: (
        <ReviewDomainTabs
          tabs={evidenceTabs}
          value={evidenceTab(tab)}
          onValueChange={onTabChange}
          ariaLabel={t("review.evidence.sections")}
        />
      ),
    },
  ], [diffContent, evidenceCount, evidenceTabs, hasUnknown, i18n.locale, onAddReference, onOpenExternalEditor, onPreviewReference, onRequestChecks, onRevealPath, onSearchReferences, onTabChange, openArtifact, projection, selected, t, tab, taskCompletionVisible, verificationTone]);

  const artifact = artifactViewer !== undefined && (
    <ArtifactViewer
      viewer={artifactViewer}
      onClose={closeArtifact}
      onPrevious={() => void artifactNavigation.move(-1)}
      onNext={() => void artifactNavigation.move(1)}
      onRetry={() => void artifactNavigation.retry()}
    />
  );

  if (presentation === "workspace") {
    return (
      <div className="relative flex min-h-0 flex-1 bg-[var(--workspace)]" data-review-surface>
        {projection.changes.length === 0 ? (
          <div className="min-h-0 flex-1 overflow-auto" inert={artifactViewer !== undefined}>
            <ChangesView changes={[]} selectedPath="" onSelect={() => {}} />
          </div>
        ) : (
          <>
            <aside className="flex w-64 shrink-0 flex-col border-r border-[var(--border)]/60 bg-[var(--sidebar)] max-[760px]:hidden" inert={artifactViewer !== undefined} aria-label={t("review.workspace.changedFiles")}>
              <div className="flex h-10 shrink-0 items-center justify-between border-b border-[var(--border)]/60 px-3">
                <span className="text-xs font-medium text-[var(--muted-foreground)]">{t("review.workspace.changedFiles")}</span>
                <span className="min-w-4 rounded-full bg-[var(--brand-soft)] px-1.5 text-center text-[0.65rem] font-semibold tabular-nums text-[var(--brand)]">
                  {projection.changes.length}
                </span>
              </div>
              <nav className="flex min-h-0 flex-1" aria-label={t("review.workspace.changedFiles")}>
                <ChangedFileList
                  changes={projection.changes}
                  selectedPath={selected?.path ?? ""}
                  onSelect={setSelectedPath}
                  variant="workspace"
                  commentCounts={commentCounts}
                />
              </nav>
            </aside>
            <div className="min-h-0 min-w-0 flex-1 overflow-hidden" inert={artifactViewer !== undefined}>{diffContent}</div>
          </>
        )}
        {artifact}
      </div>
    );
  }

  const ReviewRoot = presentation === "panel" ? "aside" : "div";
  return (
    <ReviewRoot
      data-review-surface
      className={cx(
        "relative flex min-h-0 flex-col bg-[var(--panel)]",
        presentation === "panel"
          ? "w-[var(--review-width)] border-l max-[1099px]:hidden"
          : "w-full",
      )}
      {...(presentation === "panel" ? { "aria-label": t("review.label") } : {})}
    >
      <div className={cx(
        "flex min-h-0 flex-1 flex-col",
        presentation === "sheet" && "mx-auto w-full max-w-[60rem]",
      )} inert={artifactViewer !== undefined}>
      {!taskCompletionVisible && (
        <ReviewAttentionBar
          projection={projection}
          onOpen={() => onTabChange(hasUnknown ? "evidence" : "verification")}
        />
      )}
      {taskCompletionVisible && (
          <DeferredTaskCompletionCard
            session={selectedSession}
            changes={projection.changes}
            verification={projection.verification}
            taskBrief={projection.taskBrief}
            onOpenChanges={onOpenReview === undefined
              ? () => onTabChange("changes")
              : () => onOpenReview()}
            showOpenChanges={tab !== "changes" && tab !== "diff"}
            compactActionLayout={presentation === "panel" ? "stacked" : "inline"}
            onOpenChecks={() => onTabChange("verification")}
            compact
            pendingReviewFeedbackCount={pendingReviewFeedbackCount}
            {...(onOpenPendingReviewFeedback === undefined
              ? {}
              : { onOpenPendingReviewFeedback })}
            {...(onPrepareDelivery === undefined ? {} : { onPrepareDelivery })}
            {...(onRevertChanges === undefined ? {} : { onRevertChanges })}
            {...(onRequestChecks === undefined ? {} : { onRequestChecks })}
            {...(resumableRow === undefined
              ? {}
              : {
                  onResume: () => onReconcile(resumableRow.id),
                  resumePending: reconcilingRowId.length > 0,
                })}
          />
      )}
      <Tabs
        tabs={tabs}
        value={domain}
        onValueChange={(next) => onTabChange(defaultTabForDomain(next))}
        ariaLabel={t("review.sections")}
        panelOverflow="hidden"
      />
      </div>
      {artifact}
    </ReviewRoot>
  );
}

function ReviewDomainTabs({
  tabs,
  value,
  onValueChange,
  ariaLabel,
}: {
  readonly tabs: readonly TabDefinition[];
  readonly value: string;
  readonly onValueChange: (value: string) => void;
  readonly ariaLabel: string;
}) {
  return (
    <div className="flex h-full min-h-0 flex-col">
      <Tabs
        tabs={tabs}
        value={value}
        onValueChange={onValueChange}
        ariaLabel={ariaLabel}
        variant="secondary"
      />
    </div>
  );
}

function ReviewAttentionBar({
  projection,
  onOpen,
}: {
  readonly projection: ProjectionSnapshot;
  readonly onOpen: () => void;
}) {
  const i18n = useProductI18n();
  const unknown = projection.committedRows.some((row) => row.kind === "unknown");
  const selectedSession = projection.sessions.find(
    (session) => session.id === projection.selectedSessionId,
  );
  const readiness = taskCompletionReadiness(selectedSession?.taskOutcome, projection.verification);
  // The terminal result card already carries the exact check state and action.
  // Keep this compact bar for non-terminal attention and UNKNOWN recovery only.
  if (isWorkspaceChangeOutcome(selectedSession?.taskOutcome) && !unknown) return null;
  const key = unknown
    ? "review.attention.unknown"
    : projection.verification.status === "failed"
      ? "review.attention.failed"
      : projection.verification.relation === "STALE"
        ? "review.attention.stale"
      : projection.verification.status === "unverified"
        ? projection.verification.attempts.length > 0
          ? "review.attention.partial"
          : "review.attention.unverified"
      : projection.verification.status === "partial"
        ? "review.attention.partial"
        : isWorkspaceChangeOutcome(selectedSession?.taskOutcome) && readiness === "needs-checks"
          ? "review.attention.partial"
        : undefined;
  if (key === undefined) return null;
  const danger = projection.verification.status === "failed";
  const toneClass = unknown
    ? "bg-[color-mix(in_srgb,var(--unknown)_7%,transparent)]"
    : danger
      ? "bg-[color-mix(in_srgb,var(--danger)_7%,transparent)]"
      : "bg-[color-mix(in_srgb,var(--warning)_7%,transparent)]";
  const iconClass = unknown
    ? "text-[var(--unknown)]"
    : danger
      ? "text-[var(--danger)]"
      : "text-[var(--warning)]";
  return (
    <button
      type="button"
      className={`flex shrink-0 items-center gap-2 border-b border-[var(--border)]/60 px-3 py-2.5 text-left text-[0.75rem] outline-none transition-colors focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-[var(--ring)]/55 ${toneClass}`}
      onClick={onOpen}
      data-review-attention
    >
      <CircleAlert className={`size-3.5 shrink-0 ${iconClass}`} />
      <span className="min-w-0 flex-1 truncate font-medium">{i18n.t(key)}</span>
      <span className="shrink-0 text-xs text-[var(--muted-foreground)]">
        {i18n.t(unknown ? "review.attention.inspectUnknown" : "review.attention.inspect")}
      </span>
      <ChevronRight className="size-3.5 shrink-0 text-[var(--muted-foreground)]" />
    </button>
  );
}

function ChangesView({
  changes,
  selectedPath,
  onSelect,
}: {
  readonly changes: readonly ChangeFileView[];
  readonly selectedPath: string;
  readonly onSelect: (path: string) => void;
}) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const totals = changes.reduce((value, change) => ({
    additions: value.additions + change.additions,
    deletions: value.deletions + change.deletions,
  }), { additions: 0, deletions: 0 });
  const lineCountsKnown = changes.every((change) => change.lineCountsKnown !== false);
  if (changes.length === 0) {
    return (
      <EmptyState
        icon={<FileCheck2 />}
        title={t("review.changes.emptyTitle")}
        description={t("review.changes.emptyDescription")}
      />
    );
  }
  return (
    <div className="mx-auto w-full max-w-[62rem] px-6 py-5">
      <div className="mb-3 flex items-center gap-2 py-1">
        <h3 className="m-0 text-[1rem] font-semibold tracking-[-0.015em]">{t("review.changes.title")}</h3>
        <p className="m-0 text-[0.8125rem] tabular-nums text-[var(--muted-foreground)]">
          {t("review.fileCount", { count: changes.length })}{lineCountsKnown ? <> · <span className="font-medium text-[var(--success)]">+{totals.additions}</span> <span className="font-medium text-[var(--danger)]">−{totals.deletions}</span></> : ` · ${t("review.lineCountsUnknown")}`}
        </p>
      </div>
      <div className="overflow-hidden rounded-[var(--radius-lg)] border border-[var(--border)]/70 bg-[var(--surface-raised)] shadow-[var(--shadow-1)]">
        <ChangedFileList
          changes={changes}
          selectedPath={selectedPath}
          onSelect={onSelect}
          variant="summary"
        />
      </div>
    </div>
  );
}

function DiffTab({
  change,
  currentIndex,
  totalFiles,
  previousAvailable,
  nextAvailable,
  onBack,
  onPrevious,
  onNext,
  showBack = true,
  onCreateComment,
  draftAvailable,
  commentActionLabel,
  onReadDiffPatch,
  onRevealPath,
  onOpenExternalEditor,
}: {
  readonly change: ChangeFileView | undefined;
  readonly currentIndex: number;
  readonly totalFiles: number;
  readonly previousAvailable: boolean;
  readonly nextAvailable: boolean;
  readonly onBack: () => void;
  readonly onPrevious: () => void;
  readonly onNext: () => void;
  readonly showBack?: boolean;
  readonly onCreateComment: (comment: ReviewCommentRef) => void;
  readonly draftAvailable: boolean;
  readonly commentActionLabel: string;
  readonly onReadDiffPatch?: (artifact: ArtifactRef) => Promise<string>;
  readonly onRevealPath?: (path: string) => Promise<void>;
  readonly onOpenExternalEditor?: (path: string) => Promise<void>;
}) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const [selectedLines, setSelectedLines] = useState<DiffLineRange | null>(null);
  const [commentText, setCommentText] = useState("");
  const [revealState, setRevealState] = useState<"idle" | "loading" | "success" | "failed">("idle");
  const [revealFailure, setRevealFailure] = useState("");
  const [revealFailureEvidence, setRevealFailureEvidence] = useState("");
  const [openState, setOpenState] = useState<"idle" | "loading" | "success" | "failed">("idle");
  const [openFailure, setOpenFailure] = useState("");
  const [openFailureEvidence, setOpenFailureEvidence] = useState("");
  const diffTab = useRef<HTMLDivElement>(null);
  const patchRequest = useRef(0);
  const [hydratedPatch, setHydratedPatch] = useState(change?.patch ?? "");
  const [patchLoadState, setPatchLoadState] = useState<"idle" | "loading" | "ready" | "failed">(
    change?.patch ? "ready" : "idle",
  );
  const [patchFailureEvidence, setPatchFailureEvidence] = useState("");
  const loadPatch = useCallback(async () => {
    if (change === undefined || change.patch.length > 0 || change.patchAvailable === false) return;
    const request = ++patchRequest.current;
    if (change.patchArtifact === undefined || onReadDiffPatch === undefined) {
      setPatchLoadState("failed");
      return;
    }
    setPatchLoadState("loading");
    setPatchFailureEvidence("");
    try {
      const patch = await onReadDiffPatch(change.patchArtifact);
      if (request !== patchRequest.current) return;
      setHydratedPatch(patch);
      setPatchLoadState("ready");
    } catch (cause) {
      if (request !== patchRequest.current) return;
      setPatchLoadState("failed");
      setPatchFailureEvidence(technicalFailureEvidence(cause));
    }
  }, [change, onReadDiffPatch]);
  useEffect(() => {
    void loadPatch();
    return () => { patchRequest.current++; };
  }, [loadPatch]);
  const attachCommentInput = useCallback((node: HTMLTextAreaElement | null) => {
    if (node === null) return;
    let remainingFrames = 3;
    const focusWithinDiff = () => {
      const active = document.activeElement;
      const root = diffTab.current;
      if (node.isConnected && (active === document.body || (active !== null && root !== null
          && (root.contains(active) || active.contains(root))))) {
        node.focus({ preventScroll: true });
      }
      remainingFrames--;
      if (remainingFrames > 0 && node.isConnected) requestAnimationFrame(focusWithinDiff);
    };
    requestAnimationFrame(focusWithinDiff);
  }, []);

  const closeComment = () => {
    setSelectedLines(null);
    setCommentText("");
  };
  const submitComment = () => {
    const text = commentText.trim();
    if (change === undefined || selectedLines === null || text.length === 0) return;
    onCreateComment(createReviewCommentReference(
      change,
      selectedLines,
      text,
      crypto.randomUUID(),
      reviewRangeLabel(selectedLines, i18n),
    ));
    closeComment();
  };
  if (change === undefined) {
    return (
      <EmptyState
        icon={<FileCode2 />}
        title={t("review.diff.emptyTitle")}
        description={t("review.diff.emptyDescription")}
      />
    );
  }
  if (change.patchAvailable === false) {
    return (
      <div className="p-4">
        <div className="rounded-[var(--radius-lg)] border border-[var(--border)]/70 bg-[var(--card)] p-4 text-[0.875rem] leading-6 shadow-[var(--shadow-1)]">
          <p className="m-0 font-semibold">{t("review.diff.unavailableTitle")}</p>
          <p className="mb-0 mt-2 text-[0.75rem] text-[var(--muted-foreground)]">
            {change.deleted
              ? t("review.diff.deletedEvidence")
              : t("review.diff.digestEvidence", { digest: change.digest })}
          </p>
          {change.patchUnavailableReason ? (
            <p className="mb-0 mt-2 text-[0.75rem] text-[var(--warning)]">
              {projectionCopy(i18n, change.patchUnavailableReasonCopy, change.patchUnavailableReason)}
            </p>
          ) : change.patchUnavailableReasonCopy !== undefined ? (
            <p className="mb-0 mt-2 text-[0.75rem] text-[var(--warning)]">
              {projectionCopy(i18n, change.patchUnavailableReasonCopy, "")}
            </p>
          ) : null}
          {change.patchUnavailableReason
            && change.patchUnavailableReasonCopy !== undefined ? (
              <DiagnosticDisclosure
                evidence={[change.patchUnavailableReasonCode, change.patchUnavailableReason]
                  .filter(Boolean).join("\n")}
                className="mt-3"
              />
            ) : null}
        </div>
      </div>
    );
  }
  const annotation = selectedLines === null ? undefined : {
    line: selectedLines.endLine,
    side: selectedLines.endSide,
    content: (
      <div
        className="border-y border-[var(--primary)]/25 bg-[var(--primary)]/5 p-2.5 font-sans text-[var(--foreground)]"
        data-review-comment-editor
        contentEditable={false}
        onPointerDown={(event) => event.stopPropagation()}
      >
        <div className="mb-2 flex items-center gap-2">
          <MessageSquarePlus className="size-3.5 text-[var(--primary)]" aria-hidden="true" />
          <span className="min-w-0 flex-1 truncate text-xs font-medium">
            {t("review.diff.commentingOn", {
              range: reviewRangeLabel(selectedLines, i18n),
            })}
          </span>
          <Button variant="ghost" size="icon" aria-label={t("review.diff.cancelComment")} onClick={closeComment}>
            <X className="size-3.5" />
          </Button>
        </div>
        <textarea
          ref={attachCommentInput}
          value={commentText}
          maxLength={4_096}
          rows={2}
          aria-label={t("review.diff.commentInput", {
            range: reviewRangeLabel(selectedLines, i18n),
          })}
          placeholder={t("review.diff.commentPlaceholder")}
          className="block min-h-16 w-full resize-y rounded-md border bg-[var(--input)] px-2.5 py-2 text-xs leading-5 outline-none focus-visible:ring-2 focus-visible:ring-[var(--ring)]"
          onChange={(event) => setCommentText(event.target.value)}
          onKeyDown={(event) => {
            if (event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229) return;
            if (event.key === "Escape") {
              event.preventDefault();
              closeComment();
              return;
            }
            if (event.key === "Enter" && (event.metaKey || event.ctrlKey)
              && commentText.trim().length > 0) {
              event.preventDefault();
              submitComment();
            }
          }}
        />
        <div className="mt-2 flex items-center gap-2">
          <span className="min-w-0 flex-1 truncate text-xs text-[var(--muted-foreground)]">
            {t("review.diff.commentShortcut")}
          </span>
          <Button variant="ghost" size="sm" onClick={closeComment}>{t("review.diff.cancel")}</Button>
          <Button variant="primary" size="sm" disabled={commentText.trim().length === 0} onClick={submitComment}>
            {commentActionLabel}
          </Button>
        </div>
      </div>
    ),
  };
  const displayedPatch = change.patch || hydratedPatch;
  return (
    <div ref={diffTab} className="flex min-h-full flex-col">
      <div className="flex h-10 shrink-0 items-center gap-1 border-b px-2">
        {showBack && (
          <Button
            variant="ghost"
            size="icon"
            aria-label={t("review.diff.backToChanges")}
            onClick={onBack}
          ><ArrowLeft className="size-3.5" /></Button>
        )}
        <Button
          variant="ghost"
          size="icon"
          aria-label={t("review.diff.previous")}
          disabled={!previousAvailable}
          onClick={onPrevious}
        ><ChevronLeft className="size-3.5" /></Button>
        <Button
          variant="ghost"
          size="icon"
          aria-label={t("review.diff.next")}
          disabled={!nextAvailable}
          onClick={onNext}
        ><ChevronRight className="size-3.5" /></Button>
        <span className="min-w-0 flex-1 truncate px-1 text-xs">{change.path}</span>
        <span
          className="shrink-0 text-xs tabular-nums text-[var(--muted-foreground)]"
          aria-label={t("review.diff.position", {
            current: currentIndex + 1,
            total: totalFiles,
          })}
        >
          {currentIndex + 1} / {totalFiles}
        </span>
        {draftAvailable && <>
          <span className="hidden text-xs text-[var(--muted-foreground)] min-[1100px]:inline">
            {t("review.diff.selectHint")}
          </span>
          <MessageSquarePlus className="mx-1 size-3.5 shrink-0 text-[var(--muted-foreground)]" aria-hidden="true" />
        </>}
        {onOpenExternalEditor !== undefined && !change.deleted ? (
          <Button
            variant="ghost"
            size="icon"
            disabled={openState === "loading" || revealState === "loading"}
            aria-label={t("review.files.openLocationPath", { path: change.path })}
            title={t("review.files.openExternal")}
            onClick={() => {
              setOpenState("loading");
              setOpenFailure("");
              setOpenFailureEvidence("");
              setRevealState("idle");
              void onOpenExternalEditor(change.path).then(() => {
                setOpenState("success");
              }).catch((cause: unknown) => {
                setOpenState("failed");
                setOpenFailure(t("review.files.openExternalFailed"));
                setOpenFailureEvidence(technicalFailureEvidence(cause));
              });
            }}
          >
            {openState === "loading"
              ? <LoaderCircle className="size-3.5 animate-spin" />
              : <ExternalLink className="size-3.5" />}
          </Button>
        ) : null}
        {onRevealPath !== undefined && !change.deleted ? (
          <Button
            variant="ghost"
            size="icon"
            disabled={revealState === "loading"}
            aria-label={t("review.files.revealPath", { path: change.path })}
            title={t("review.files.reveal")}
            onClick={() => {
              setRevealState("loading");
              setRevealFailure("");
              setRevealFailureEvidence("");
              setOpenState("idle");
              void onRevealPath(change.path).then(() => {
                setRevealState("success");
              }).catch((cause: unknown) => {
                setRevealState("failed");
                setRevealFailure(t("review.files.revealFailed"));
                setRevealFailureEvidence(technicalFailureEvidence(cause));
              });
            }}
          >
            {revealState === "loading"
              ? <LoaderCircle className="size-3.5 animate-spin" />
              : <FolderSearch className="size-3.5" />}
          </Button>
        ) : null}
      </div>
      {revealState !== "idle" ? (
        <div
          className={`m-0 shrink-0 border-b px-3 py-1.5 text-[0.65rem] ${revealState === "failed" ? "text-[var(--warning)]" : "text-[var(--muted-foreground)]"}`}
          role="status"
        >
          <span>{revealState === "loading"
            ? t("review.files.revealing")
            : revealState === "success"
              ? t("review.files.revealed")
              : revealFailure}</span>
          {revealState === "failed" && revealFailureEvidence.length > 0
            ? <DiagnosticCopyAction evidence={revealFailureEvidence} className="ml-2 inline-flex" /> : null}
        </div>
      ) : null}
      {openState !== "idle" ? (
        <div
          className={`m-0 shrink-0 border-b px-3 py-1.5 text-[0.65rem] ${openState === "failed" ? "text-[var(--warning)]" : "text-[var(--muted-foreground)]"}`}
          role="status"
        >
          <span>{openState === "loading"
            ? t("review.files.openingExternal")
            : openState === "success"
              ? t("review.files.openedExternal")
              : openFailure}</span>
          {openState === "failed" && openFailureEvidence.length > 0
            ? <DiagnosticCopyAction evidence={openFailureEvidence} className="ml-2 inline-flex" /> : null}
        </div>
      ) : null}
      <div className="min-h-0 flex-1 overflow-auto">
        {displayedPatch.length === 0 ? (
          <div
            className="grid min-h-full place-items-center p-6 text-center text-sm text-[var(--muted-foreground)]"
            role={patchLoadState === "failed" ? "alert" : "status"}
          >
            <div className="max-w-md">
              {patchLoadState === "loading" || patchLoadState === "idle" ? (
                <><LoaderCircle className="mx-auto mb-3 size-4 animate-spin" aria-hidden="true" />
                  <p className="m-0">{t("review.diff.reading", { path: change.path })}</p></>
              ) : (
                <>
                  <p className="m-0 font-medium text-[var(--foreground)]">{t("review.diff.loadFailed")}</p>
                  <p className="mb-0 mt-1.5 text-xs">{t("review.diff.loadFailedDetail")}</p>
                  {patchFailureEvidence.length > 0
                    ? <DiagnosticDisclosure evidence={patchFailureEvidence} className="mt-3 text-left" />
                    : null}
                  <Button className="mt-3" size="sm" variant="secondary" onClick={() => void loadPatch()}>
                    {t("review.diff.retry")}
                  </Button>
                </>
              )}
            </div>
          </div>
        ) : (
          <DiffView
            patch={displayedPatch}
            emptyLabel={t("review.diff.noVisibleChanges")}
            loadingLabel={t("review.diff.loading")}
            fallbackLabel={t("review.diff.fallback")}
            commentLabel={t("review.diff.comment")}
            {...(annotation === undefined ? {} : { annotation })}
            selectedLines={selectedLines}
            {...(draftAvailable ? { onSelectedLinesChange: (range: DiffLineRange | null) => {
              setSelectedLines(range);
              if (range === null) setCommentText("");
            } } : {})}
          />
        )}
      </div>
    </div>
  );
}

export function createReviewCommentReference(
  change: ChangeFileView,
  range: DiffLineRange,
  text: string,
  id: string,
  rangeLabel: string,
): ReviewCommentRef {
  return {
    id,
    type: "review-comment",
    label: `${change.path}:${rangeLabel}`,
    runId: change.runId,
    patchDigest: change.patchDigest,
    file: change.path,
    side: range.startSide,
    line: range.startLine,
    endSide: range.endSide,
    endLine: range.endLine,
    text: text.trim(),
  };
}

function reviewRangeLabel(range: DiffLineRange, i18n: ProductI18n): string {
  if (range.startSide === range.endSide) {
    const key = range.startSide === "old"
      ? "review.diff.oldRange"
      : "review.diff.newRange";
    return range.startLine === range.endLine
      ? i18n.t(range.startSide === "old" ? "review.diff.oldLine" : "review.diff.newLine", {
          line: range.startLine,
        })
      : i18n.t(key, { start: range.startLine, end: range.endLine });
  }
  return i18n.t("review.diff.crossRange", {
    start: i18n.t(range.startSide === "old" ? "review.diff.oldLine" : "review.diff.newLine", {
      line: range.startLine,
    }),
    end: i18n.t(range.endSide === "old" ? "review.diff.oldLine" : "review.diff.newLine", {
      line: range.endLine,
    }),
  });
}

function VerificationTab({
  projection,
  onRequestChecks,
  onOpenArtifact,
}: {
  readonly projection: ProjectionSnapshot;
  readonly onRequestChecks?: () => void;
  readonly onOpenArtifact: (artifact: ArtifactRef, trigger: HTMLElement) => void;
}) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const verification = projection.verification;
  const unknown = [...projection.committedRows].reverse().find((row) => row.kind === "unknown");
  const taskActive = verification.status === "idle"
    && verification.attempts.length === 0
    && (projection.phase === "running"
      || projection.phase === "waiting-for-approval"
      || projection.phase === "waiting-for-question"
      || projection.phase === "cancelling");
  const noChangeTask = !verification.required && verification.evidenceComplete;
  const noChecksNeeded = !taskActive && unknown === undefined
    && noChangeTask && verification.attempts.length === 0;
  const noChangeChecksRecorded = !taskActive && unknown === undefined
    && noChangeTask && verification.attempts.length > 0;
  const noChangeCheckPassed = noChangeChecksRecorded && verification.status === "passed";
  const noChangeCheckFailed = noChangeChecksRecorded && verification.status === "failed";
  const ready = verification.status === "passed"
    && verification.relation === "CURRENT"
    && verification.scopeComplete
    && verification.evidenceComplete;
  const stale = verification.relation === "STALE";
  const incompleteCoverage = verification.status === "partial"
    || verification.status === "passed"
    || verification.attempts.length > 0;
  const title = taskActive
    ? t("review.verification.taskActiveTitle")
    : noChecksNeeded
    ? t("review.verification.notRequired")
    : noChangeCheckPassed
      ? t("review.verification.passedTitle")
      : noChangeCheckFailed
        ? t("review.verification.failedTitle")
        : noChangeChecksRecorded
          ? t("review.verification.partialTitle")
    : verification.status === "running"
      ? t("review.verification.runningTitle")
    : stale
      ? t("review.verification.staleTitle")
      : ready
        ? t("review.verification.passedTitle")
        : verification.status === "failed"
          ? t("review.verification.failedTitle")
          : incompleteCoverage
              ? t("review.verification.partialTitle")
              : t("review.verification.notCheckedTitle");
  const summary = taskActive
    ? t("review.verification.taskActiveDetail")
    : noChecksNeeded
    ? t("review.verification.notRequiredDetail")
    : noChangeCheckPassed
      ? t("review.verification.noChangesCheckPassedDetail")
      : noChangeCheckFailed
        ? t("review.verification.noChangesCheckFailedDetail")
        : noChangeChecksRecorded
          ? t("review.verification.noChangesCheckIncompleteDetail")
    : verification.status === "running"
      ? t("review.verification.runningDetail")
    : stale
      ? t("review.verification.staleDetail")
      : ready
        ? t("review.verification.passedDetail")
        : verification.status === "failed"
          ? t("review.verification.failedDetail")
          : incompleteCoverage
              ? t("review.verification.partialDetail")
              : t("review.verification.notCheckedDetail");
  const canRequestChecks = !taskActive && !noChecksNeeded && !ready && verification.status !== "running"
    && onRequestChecks !== undefined;
  const kind = verification.kind === "NONE" || verification.kind === "UNKNOWN"
    ? undefined
    : verificationKindLabel(verification.kind, i18n.locale);
  return (
    <div className="p-3">
      {unknown !== undefined && (
        <div className="mb-3 rounded-lg border border-[var(--warning)]/45 bg-[var(--warning)]/7 p-3" data-unknown-verification-boundary>
          <div className="flex items-center gap-2">
            <AlertTriangle className="size-4 text-[var(--warning)]" aria-hidden="true" />
            <span className="text-xs font-semibold tracking-[0.04em]">
              {unknown.titleCopy === undefined && unknown.title.length === 0
                ? t("timeline.unknownTitle")
                : projectionCopy(i18n, unknown.titleCopy, unknown.title)}
            </span>
            <span className="ml-auto rounded border border-[var(--warning)]/35 px-1.5 py-0.5 text-[0.65rem] text-[var(--warning)]">
              {t("review.verification.unknownBadge")}
            </span>
          </div>
          <p className="mb-0 mt-2 text-sm leading-6 text-[var(--muted-foreground)]">
            {unknown.explanationCopy === undefined
              ? deliverySummary(
                  unknown.reasonCode ?? "code.operation-outcome-unknown",
                  unknown.authoritativeExplanation ?? unknown.explanation,
                  i18n.locale,
                )
              : projectionCopy(i18n, unknown.explanationCopy, unknown.explanation)}
          </p>
          <p className="mb-0 mt-2 text-xs leading-5 text-[var(--muted-foreground)]">
            {t("review.verification.unknownDetail")}
          </p>
        </div>
      )}
      <div className="rounded-[var(--radius-lg)] border border-[var(--border)]/70 bg-[var(--card)] p-3.5 shadow-[var(--shadow-1)]">
        <div className="flex items-center gap-2">
          {taskActive
            ? <LoaderCircle className="size-4 animate-spin text-[var(--muted-foreground)]" />
            : ready || noChecksNeeded || noChangeCheckPassed
            ? <Check className="size-4 text-[var(--success)]" />
            : <CircleAlert className="size-4 text-[var(--warning)]" />}
          <span className="text-[0.875rem] font-semibold tracking-[-0.01em]">{title}</span>
          <span className={cx(
            "ml-auto rounded-[var(--radius-sm)] border px-1.5 py-0.5 text-[0.65rem] font-medium",
            taskActive
              ? "border-[var(--border)]/70 bg-[var(--muted)] text-[var(--muted-foreground)]"
              : noChecksNeeded
              ? "border-[var(--border)]/70 bg-[var(--muted)] text-[var(--muted-foreground)]"
              : ready || noChangeCheckPassed
                ? "border-[color-mix(in_srgb,var(--success)_30%,transparent)] bg-[color-mix(in_srgb,var(--success)_8%,transparent)] text-[var(--success)]"
                : verification.status === "failed"
                  ? "border-[color-mix(in_srgb,var(--danger)_30%,transparent)] bg-[color-mix(in_srgb,var(--danger)_8%,transparent)] text-[var(--danger)]"
                  : verification.required
                    ? "border-[color-mix(in_srgb,var(--warning)_30%,transparent)] bg-[color-mix(in_srgb,var(--warning)_8%,transparent)] text-[var(--warning)]"
                    : "border-[var(--border)]/70 bg-[var(--muted)] text-[var(--muted-foreground)]",
          )}>
            {taskActive
              ? t("review.verification.taskActiveBadge")
              : noChecksNeeded || noChangeChecksRecorded
              ? t("review.verification.noChangesBadge")
              : unknown !== undefined
                ? t("review.verification.history")
              : ready
                ? t("review.verification.readyBadge")
                : verification.required
                ? t("review.verification.required")
                : t("review.verification.notRequired")}
          </span>
        </div>
        <p className="mb-0 mt-2 text-[0.875rem] leading-6 text-[var(--muted-foreground)]">{summary}</p>
        {!noChecksNeeded && (kind !== undefined || canRequestChecks) && (
          <div className="mt-3 flex flex-wrap items-center gap-2 border-t border-[var(--border)]/60 pt-3 text-xs text-[var(--muted-foreground)]">
            {kind !== undefined && (
              <span>{t("review.verification.method")} · <strong className="font-medium text-[var(--foreground)]">{kind}</strong></span>
            )}
            {canRequestChecks && (
              <Button className="ml-auto" size="sm" variant="primary" onClick={onRequestChecks}>
                {t(verification.status === "failed"
                  ? "review.completion.addressFailures"
                  : "review.completion.requestChecks")}
              </Button>
            )}
          </div>
        )}
      </div>
      {verification.attempts.length > 0 && (
        <section className="mt-3" aria-label={t("review.verification.history")}>
          <h3 className="mb-2 mt-0 text-[0.72rem] font-semibold uppercase tracking-[0.055em] text-[var(--muted-foreground)]">
            {t("review.verification.history")}
          </h3>
          <div className="grid gap-2">
            {[...verification.attempts].reverse().map((attempt) => {
              const attemptTone = attempt.outcome === "passed"
                ? "text-[var(--success)]"
                : attempt.outcome === "failed"
                  ? "text-[var(--danger)]"
                  : "text-[var(--warning)]";
              const attemptLabel = t(attempt.outcome === "passed"
                ? "review.verification.attemptPassed"
                : attempt.outcome === "failed"
                  ? "review.verification.attemptFailed"
                  : attempt.outcome === "unknown"
                    ? "review.verification.attemptUnknown"
                    : "review.verification.attemptInsufficient");
              return (
                <article
                  key={attempt.toolCallId}
                  className="rounded-[var(--radius-md)] border border-[var(--border)]/70 bg-[var(--card)] px-3 py-2.5"
                >
                  <div className="flex min-w-0 items-center gap-2">
                    <span className={cx("shrink-0 text-xs font-semibold", attemptTone)}>{attemptLabel}</span>
                    {stale && (
                      <span className="shrink-0 rounded bg-[var(--muted)] px-1.5 py-0.5 text-[0.65rem] text-[var(--muted-foreground)]">
                        {t("review.verification.attemptStale")}
                      </span>
                    )}
                    <span className="ml-auto shrink-0 text-[0.7rem] text-[var(--muted-foreground)]">
                      {formatCheckDuration(i18n, attempt.durationMillis)}
                      {attempt.exitCode === undefined ? "" : ` · ${t("review.verification.exitCode", { code: attempt.exitCode })}`}
                    </span>
                  </div>
                  <code className="mt-2 block overflow-x-auto whitespace-pre text-[0.75rem] leading-5 text-[var(--foreground)]">
                    {attempt.command}
                  </code>
                  {attempt.outcome === "not-accepted" && (
                    <p className="mb-0 mt-1.5 text-[0.72rem] leading-5 text-[var(--muted-foreground)]">
                      {verificationAttemptExplanation(
                        attempt.reasonCode,
                        attempt.authoritativeExplanation,
                        i18n.locale,
                      )}
                    </p>
                  )}
                  {(attempt.commandTruncated || attempt.artifacts.length > 0) && (
                    <div className="mt-2 flex items-center gap-2">
                      {attempt.commandTruncated && (
                        <span className="text-[0.7rem] text-[var(--muted-foreground)]">
                          {t("review.verification.commandTruncated")}
                        </span>
                      )}
                      {attempt.artifacts[0] !== undefined && (
                        <Button
                          className="ml-auto"
                          size="sm"
                          variant="ghost"
                          onClick={(event) => onOpenArtifact(attempt.artifacts[0]!, event.currentTarget)}
                        >
                          {t("review.verification.viewOutput")}
                        </Button>
                      )}
                    </div>
                  )}
                </article>
              );
            })}
          </div>
        </section>
      )}
    </div>
  );
}

function formatCheckDuration(i18n: ProductI18n, durationMillis: number): string {
  if (durationMillis < 1_000) return i18n.t("review.verification.duration.millis", { count: durationMillis });
  if (durationMillis < 60_000) {
    const seconds = (durationMillis / 1_000).toFixed(durationMillis < 10_000 ? 1 : 0);
    return i18n.t("review.verification.duration.seconds", { count: seconds });
  }
  const totalSeconds = Math.round(durationMillis / 1_000);
  const minutes = Math.floor(totalSeconds / 60);
  const seconds = totalSeconds % 60;
  return seconds === 0
    ? i18n.t("review.verification.duration.minutes", { count: minutes })
    : i18n.t("review.verification.duration.minutesSeconds", { minutes, seconds });
}

function EvidenceTab({
  projection,
  onOpenArtifact,
  onReconcile,
  reconcilingRowId,
  showRecoveryAction,
}: {
  readonly projection: ProjectionSnapshot;
  readonly onOpenArtifact: (artifact: ArtifactRef, trigger: HTMLElement) => void;
  readonly onReconcile: (rowId: string) => void;
  readonly reconcilingRowId: string;
  /** The TaskCompletionCard owns the one primary recovery action when visible. */
  readonly showRecoveryAction: boolean;
}) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const unknownRows = projection.committedRows.filter((row) => row.kind === "unknown");
  const recoveryRows = projection.committedRows.filter((row) => row.kind === "recovery");
  const artifacts = uniqueArtifacts([
    ...projection.runArtifacts.artifacts,
    ...projection.verification.artifacts,
    ...projection.committedRows.flatMap((row) => row.kind === "command" ? row.artifacts : []),
    ...unknownRows.flatMap((row) => row.evidence),
  ]);
  const unmatchedRecoveryRows = recoveryRows.filter((recovery) =>
    !unknownRows.some((unknown) => unknown.sessionId === recovery.sessionId));
  return (
    <div className="grid gap-2 p-3">
      {providerUsageHasEvidence(projection.usage) && (
        <DeferredUsageEvidenceCard usage={projection.usage} />
      )}
      {unknownRows.map((unknown) => (
        <OutcomeEvidenceCard
          key={unknown.id}
          unknown={unknown}
          recovery={recoveryRows.find((row) => row.sessionId === unknown.sessionId)}
          onOpenArtifact={onOpenArtifact}
          onReconcile={onReconcile}
          reconcilingRowId={reconcilingRowId}
          showRecoveryAction={showRecoveryAction}
        />
      ))}
      {unmatchedRecoveryRows.map((recovery) => (
        <RecoveryEvidenceCard
          key={recovery.id}
          recovery={recovery}
          onReconcile={onReconcile}
          reconcilingRowId={reconcilingRowId}
          showRecoveryAction={showRecoveryAction}
        />
      ))}
      {artifacts.length === 0 && unknownRows.length === 0 && recoveryRows.length === 0
        && !providerUsageHasEvidence(projection.usage) ? (
        <EmptyState
          icon={<FilePlus2 />}
          title={t("review.evidence.emptyTitle")}
          description={t("review.evidence.emptyDescription")}
        />
      ) : artifacts.map((artifact) => (
        <button
          key={artifact.uri}
          type="button"
          onClick={(event) => onOpenArtifact(artifact, event.currentTarget)}
          className="flex items-center gap-2 rounded-lg border bg-[var(--card)] p-3 text-left outline-none hover:bg-[var(--accent)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]"
        >
          <FilePlus2 className="size-4 text-[var(--primary)]" />
          <span className="min-w-0 flex-1">
            <span className="block truncate text-xs font-medium">{artifactLabel(artifact, i18n)}</span>
            <span className="mt-1 block text-[0.68rem] text-[var(--muted-foreground)]">
              {artifact.mediaType} · {t("unit.bytes", { count: artifact.bytes ?? 0 })}{artifact.truncated ? ` · ${t("artifact.truncated")}` : ""}
            </span>
          </span>
        </button>
      ))}
    </div>
  );
}

function OutcomeEvidenceCard({
  unknown,
  recovery,
  onOpenArtifact,
  onReconcile,
  reconcilingRowId,
  showRecoveryAction,
}: {
  readonly unknown: Extract<ProjectionSnapshot["committedRows"][number], { kind: "unknown" }>;
  readonly recovery: Extract<ProjectionSnapshot["committedRows"][number], { kind: "recovery" }> | undefined;
  readonly onOpenArtifact: (artifact: ArtifactRef, trigger: HTMLElement) => void;
  readonly onReconcile: (rowId: string) => void;
  readonly reconcilingRowId: string;
  readonly showRecoveryAction: boolean;
}) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const title = unknown.titleCopy === undefined && unknown.title.length === 0
    ? t("timeline.unknownTitle")
    : projectionCopy(i18n, unknown.titleCopy, unknown.title);
  const explanation = unknown.explanationCopy === undefined
    ? unknown.reasonCode === undefined
      ? deliverySummary("operation.outcome-unknown", unknown.explanation, i18n.locale)
      : deliverySummary(
          unknown.reasonCode,
          unknown.authoritativeExplanation ?? unknown.explanation,
          i18n.locale,
        )
    : projectionCopy(i18n, unknown.explanationCopy, unknown.explanation);
  return (
    <section className="rounded-lg border border-[var(--warning)]/45 bg-[var(--warning)]/7 p-3" data-outcome-evidence>
      <div className="flex items-center gap-2">
        <AlertTriangle className="size-4 shrink-0 text-[var(--warning)]" aria-hidden="true" />
        <h3 className="m-0 text-xs font-semibold">{title}</h3>
        <span className="ml-auto text-[0.68rem] font-medium text-[var(--warning)]">{t("timeline.noRetry")}</span>
      </div>
      <p className="mb-0 mt-2 text-sm leading-6 text-[var(--muted-foreground)]">
        {explanation}
      </p>
      {(unknown.diagnosticCode || unknown.diagnostic) && (
        <DiagnosticDisclosure
          evidence={[unknown.diagnosticCode, unknown.diagnostic].filter(Boolean).join("\n")}
          className="mt-3"
        />
      )}
      {recovery !== undefined && (
        <div className="mt-3 rounded-lg border bg-[var(--card)]/70 p-2.5">
          <p className="m-0 text-xs font-semibold">{projectionCopy(i18n, recovery.titleCopy, recovery.title)}</p>
          <p className="mb-0 mt-1 text-xs leading-5 text-[var(--muted-foreground)]">
            {projectionCopy(i18n, recovery.summaryCopy, recovery.summary)}
          </p>
        </div>
      )}
      <div className="mt-3 flex flex-wrap gap-2">
        {showRecoveryAction
          && (recovery?.prepareAvailable || (recovery === undefined && unknown.reconcileAvailable)) && (
          <Button
            size="sm"
            onClick={() => onReconcile(recovery?.id ?? unknown.id)}
            disabled={reconcilingRowId.length > 0}
          >
            {reconcilingRowId.length > 0
              ? <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />
              : <RotateCcw className="size-3.5" aria-hidden="true" />}
            {t(reconcilingRowId.length > 0
              ? "timeline.recovery.status.running"
              : recovery === undefined ? "timeline.createRecovery" : "timeline.createRecoverySession")}
          </Button>
        )}
        {unknown.evidence.map((artifact) => (
          <Button key={artifact.uri} size="sm" variant="secondary" onClick={(event) => onOpenArtifact(artifact, event.currentTarget)}>
            <FilePlus2 className="size-3.5" aria-hidden="true" />
            {artifactLabel(artifact, i18n)}
          </Button>
        ))}
      </div>
    </section>
  );
}

function RecoveryEvidenceCard({
  recovery,
  onReconcile,
  reconcilingRowId,
  showRecoveryAction,
}: {
  readonly recovery: Extract<ProjectionSnapshot["committedRows"][number], { kind: "recovery" }>;
  readonly onReconcile: (rowId: string) => void;
  readonly reconcilingRowId: string;
  readonly showRecoveryAction: boolean;
}) {
  const i18n = useProductI18n();
  return (
    <section className="rounded-lg border bg-[var(--card)] p-3" data-recovery-evidence>
      <div className="flex items-center gap-2">
        <RotateCcw className="size-4 text-[var(--primary)]" aria-hidden="true" />
        <h3 className="m-0 text-xs font-semibold">{projectionCopy(i18n, recovery.titleCopy, recovery.title)}</h3>
      </div>
      <p className="mb-0 mt-2 text-xs leading-5 text-[var(--muted-foreground)]">
        {projectionCopy(i18n, recovery.summaryCopy, recovery.summary)}
      </p>
      {showRecoveryAction && recovery.prepareAvailable && (
        <Button size="sm" className="mt-3" onClick={() => onReconcile(recovery.id)} disabled={reconcilingRowId.length > 0}>
          {reconcilingRowId.length > 0
            ? <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />
            : <RotateCcw className="size-3.5" aria-hidden="true" />}
          {i18n.t(reconcilingRowId.length > 0
            ? "timeline.recovery.status.running"
            : "timeline.createRecoverySession")}
        </Button>
      )}
    </section>
  );
}

function OutputTab({
  projection,
  artifacts,
  includeCommandRows,
  onOpenArtifact,
}: {
  readonly projection: ProjectionSnapshot;
  readonly artifacts: readonly ArtifactRef[];
  readonly includeCommandRows: boolean;
  readonly onOpenArtifact: (artifact: ArtifactRef, trigger: HTMLElement) => void;
}) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const commands = includeCommandRows
    ? projection.committedRows.filter((row) => row.kind === "command")
    : [];
  return (
    <div className="grid gap-2 p-3">
      {commands.length === 0 && artifacts.length === 0 ? (
        <EmptyState
          icon={<ScrollText />}
          title={t("review.output.emptyTitle")}
          description={t("review.output.emptyDescription")}
        />
      ) : null}
      {commands.map((command) => (
        <div key={command.id} className="rounded-lg border bg-[var(--card)] p-3">
          <div className="flex items-center gap-2">
            <ScrollText className="size-4 text-[var(--primary)]" />
            <code className="min-w-0 flex-1 truncate text-xs">{command.command}</code>
          </div>
          <p className="mb-0 mt-2 text-xs text-[var(--muted-foreground)]">
            {projectionCopy(i18n, command.summaryCopy, command.summary)}
          </p>
        </div>
      ))}
      {artifacts.map((artifact) => {
        const command = artifactCommand(projection, artifact, i18n);
        return (
          <button
            key={artifact.uri}
            type="button"
            onClick={(event) => onOpenArtifact(artifact, event.currentTarget)}
            className="rounded-lg border bg-[var(--card)] p-3 text-left outline-none hover:bg-[var(--accent)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]"
          >
            <div className="flex items-center gap-2">
              <ScrollText className="size-4 text-[var(--primary)]" />
              <span className="min-w-0 flex-1 truncate text-xs font-medium">{artifactLabel(artifact, i18n)}</span>
              <span className={artifact.stream === "stderr" ? "text-[0.68rem] text-[var(--warning)]" : "text-[0.68rem] text-[var(--primary)]"}>
                {artifact.stream}
              </span>
            </div>
            {command.length > 0 && (
              <code className="mt-2 block truncate text-[0.72rem] text-[var(--foreground)]" data-output-command>
                {command}
              </code>
            )}
            <p className="mb-0 mt-2 text-xs text-[var(--muted-foreground)]">
              {t("unit.bytes", { count: artifact.bytes ?? 0 })} · {t("artifact.onDemand")}
            </p>
          </button>
        );
      })}
    </div>
  );
}

function ArtifactViewer({
  viewer,
  onClose,
  onPrevious,
  onNext,
  onRetry,
}: {
  readonly viewer: ArtifactViewerState;
  readonly onClose: () => void;
  readonly onPrevious: () => void;
  readonly onNext: () => void;
  readonly onRetry: () => void;
}) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const page = viewer.page;
  const atFrontier = viewer.selectedPage === viewer.pageCount - 1;
  const failure = viewer.error === undefined || viewer.selectedPage !== viewer.failureOrigin
    ? undefined : artifactFailurePresentation(viewer.error, i18n);
  return (
    <section className="absolute inset-0 z-30 flex min-h-0 flex-col bg-[var(--background)]" aria-label={t("artifact.viewer")}
      data-artifact-cached-pages={viewer.cache.size} data-artifact-cached-text-bytes={viewer.cache.retainedTextBytes}
      onKeyDown={(event) => {
        if (event.key !== "Escape" || event.defaultPrevented) return;
        event.preventDefault();
        event.stopPropagation();
        onClose();
      }}>
      <header className="flex h-11 shrink-0 items-center gap-2 border-b px-3">
        <ScrollText className="size-4 text-[var(--primary)]" />
        <span className="min-w-0 flex-1 truncate text-xs font-semibold">{artifactLabel(viewer.artifact, i18n)}</span>
        <Button autoFocus variant="ghost" size="icon" aria-label={t("artifact.close")} onClick={onClose}>
          <X className="size-4" />
        </Button>
      </header>
      <div className="flex min-h-0 flex-1 flex-col">
        {viewer.loading && page === undefined ? (
          <div className="grid flex-1 place-items-center text-sm text-[var(--muted-foreground)]">
            <span className="flex items-center gap-2"><LoaderCircle className="size-4 animate-spin" />{t("artifact.loading")}</span>
          </div>
        ) : viewer.error !== undefined && page === undefined ? (
          <div className="m-3 rounded-lg border border-[var(--warning)]/40 bg-[var(--warning)]/5 p-3 text-sm text-[var(--foreground)]">
            <div className="flex items-center gap-2 font-semibold">
              <CircleAlert className="size-4" />{t("artifact.unsafe")}
            </div>
            <p className="mb-0 mt-2 leading-6 text-[var(--muted-foreground)]">{failure?.message}</p>
            {failure !== undefined && failure.technicalEvidence.length > 0 && (
              <DiagnosticDisclosure evidence={failure.technicalEvidence} className="mt-2" />
            )}
            <Button size="sm" variant="ghost" className="mt-3" onClick={onRetry}>{t("artifact.retry")}</Button>
          </div>
        ) : page !== undefined ? (
          <pre className="m-0 min-h-0 flex-1 overflow-auto whitespace-pre-wrap break-words p-3 font-mono text-xs leading-5 text-[var(--foreground)]">
            {page.content}
          </pre>
        ) : null}
      </div>
      <footer className="flex h-11 shrink-0 items-center gap-2 border-t px-2 text-[0.68rem] text-[var(--muted-foreground)]">
        <span>{artifactFormatLabel(page?.format, i18n)}</span>
        <span>·</span>
        <span>{page === undefined ? "0" : `${page.displayStartOffset}–${page.displayEndOffset}`} / {t("unit.bytes", { count: viewer.artifact.bytes ?? 0 })}</span>
        {failure !== undefined && page !== undefined ? <span className="truncate text-[var(--warning)]">· {failure.message}</span> : null}
        <span className="ml-auto">{t("artifact.page", { page: viewer.selectedPage + 1 })}</span>
        <Button size="sm" variant="ghost" disabled={viewer.selectedPage === 0 || viewer.loading} onClick={onPrevious}>{t("artifact.previous")}</Button>
        <Button
          size="sm"
          variant="ghost"
          disabled={viewer.loading || page === undefined || (failure === undefined && atFrontier && viewer.endOfArtifact)}
          onClick={failure !== undefined && page !== undefined ? onRetry : onNext}
        >
          {t(viewer.loading ? "artifact.reading" : failure !== undefined && page !== undefined ? "artifact.retry" : "artifact.next")}
        </Button>
      </footer>
    </section>
  );
}

function uniqueArtifacts(artifacts: readonly ArtifactRef[]): readonly ArtifactRef[] {
  const byUri = new Map<string, ArtifactRef>();
  for (const artifact of artifacts) byUri.set(artifact.uri, artifact);
  return [...byUri.values()];
}

function artifactLabel(artifact: ArtifactRef, i18n: ProductI18n): string {
  if (artifact.labelCopy !== undefined) return projectionCopy(i18n, artifact.labelCopy, artifact.label);
  if (artifact.stream === "stdout") return i18n.t("artifact.stdout");
  if (artifact.stream === "stderr") return i18n.t("artifact.stderr");
  return artifact.label;
}

function artifactCommand(
  projection: ProjectionSnapshot,
  artifact: ArtifactRef,
  i18n: ProductI18n,
): string {
  if (artifact.toolCallId === undefined) return "";
  const attempt = projection.verification.attempts.find(
    (candidate) => candidate.toolCallId === artifact.toolCallId,
  );
  if (attempt !== undefined) return attempt.command;
  for (const row of projection.committedRows) {
    if (row.kind === "work-group") {
      const operation = row.operations.find(
        (candidate) => candidate.id === artifact.toolCallId,
      );
      if (operation !== undefined) {
        return operation.primaryPath
          || projectionCopy(i18n, operation.labelCopy, operation.label);
      }
    }
    if (row.kind === "approval" && row.toolCallId === artifact.toolCallId) {
      return row.targets[0] ?? row.summary;
    }
  }
  return "";
}

function artifactFormatLabel(
  format: "UTF8" | "HEX" | undefined,
  i18n: ProductI18n,
): string {
  return format === "HEX"
    ? i18n.t("review.artifact.format.hex")
    : i18n.t("review.artifact.format.text");
}

function artifactFailurePresentation(cause: unknown, i18n: ProductI18n): {
  readonly message: string;
  readonly technicalEvidence: string;
} {
  let message: string;
  if (cause instanceof AppRemoteError) {
    if (cause.reasonCode === "protocol.artifact-not-found") {
      message = i18n.t("artifact.error.notFound");
    } else if (cause.reasonCode === "protocol.invalid-state") {
      message = i18n.t("artifact.error.invalidState");
    } else {
      message = i18n.t("artifact.error.rejected");
    }
  } else if (cause instanceof AppProtocolViolation) {
    message = i18n.t("artifact.error.protocol");
  } else if (cause instanceof AppTransportClosed) {
    message = i18n.t("artifact.error.transport");
  } else {
    message = i18n.t("artifact.error.unknown");
  }
  return { message, technicalEvidence: technicalFailureEvidence(cause) };
}
