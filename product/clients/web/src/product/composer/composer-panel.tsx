import type {
  ComposerIntent,
  PromptAttachment,
  PromptDraft,
  PromptReference,
  ReviewCommentRef,
} from "@ohyusu/longo-app-client/prompt";
import type { SessionView, WorkbenchPhase } from "@ohyusu/longo-app-client/projection";
import type { ProductModelProfileOption } from "@ohyusu/longo-app-client/client";
import { ArrowUpRight, AtSign, CornerDownLeft, GitBranch, ListChecks, LoaderCircle, Monitor, Paperclip, Pencil, Save, Send, ShieldAlert, ShieldCheck, Square, TextQuote, X } from "lucide-react";
import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { CommandRegistry } from "@/foundation/commands/command-registry";
import type { PromptEditorHandle } from "@/foundation/composer/prompt-editor";
import { Button } from "@/foundation/ui/button";
import { cx } from "@/foundation/ui/cx";
import { SelectMenu } from "@/foundation/ui/select";
import { useProductI18n } from "@/product/i18n/product-i18n";
import type { ProductApprovalPolicy } from "@/product/state/product-state";
import { DeferredModelProfileMenu } from "./deferred-model-profile-menu";
import { DeferredPromptEditor } from "./deferred-prompt-editor";
import type {
  ReferenceSearchScope,
  WorkspaceReferenceSearchView,
} from "./reference-picker-dialog";

const ATTACHMENT_STAGE_CONCURRENCY = 4;

export interface PromptAttachmentInput {
  readonly label: string;
  readonly mediaType: string;
  readonly bytes: Uint8Array;
}

export function ComposerPanel({
  phase,
  continuation,
  registry,
  draft,
  draftIdentity,
  focusRequest = 0,
  promptHistory = [],
  onIntent,
  onCancel,
  cancelPending = false,
  onRequestReference,
  onSearchReferences,
  registerReferenceInserter,
  onStageLargePaste,
  onStageTextAttachment,
  maxTextAttachmentBytes = 262_144,
  onDeleteAttachment,
  onDraftChange,
  onRemoveReviewComment,
  approvalPolicy = "request-approval",
  onApprovalPolicyChange,
  collaborationMode = "default",
  onCollaborationModeChange,
  editingInput,
  onSaveInputEdit = async () => false,
  onCancelInputEdit = () => {},
  modelProfiles = [],
  selectedModelProfileId = "",
  selectedModelProfileOverride,
  selectedModelProfileAvailable,
  onModelProfileChange,
  existingSessionModelProfile = false,
  executionEnvironment = "local",
  onExecutionEnvironmentChange,
  executionEnvironmentChanging = false,
  backgroundTask,
  backgroundTaskBlocksSubmission = true,
  showBackgroundTaskNotice = true,
  presentation = "dock",
}: {
  readonly phase: WorkbenchPhase;
  readonly continuation: SessionView["continuation"];
  readonly registry: CommandRegistry;
  readonly draft: PromptDraft;
  readonly draftIdentity: string;
  readonly focusRequest?: number;
  readonly promptHistory?: readonly string[];
  readonly onIntent: (intent: ComposerIntent) => Promise<boolean>;
  readonly onCancel: () => void;
  readonly cancelPending?: boolean;
  readonly onRequestReference: () => void;
  readonly onSearchReferences: (
    query: string,
    scope?: ReferenceSearchScope,
  ) => Promise<WorkspaceReferenceSearchView>;
  readonly registerReferenceInserter: (
    inserter: ((reference: PromptReference) => void) | undefined,
  ) => void;
  readonly onStageLargePaste: (text: string) => Promise<PromptAttachment | undefined>;
  readonly maxTextAttachmentBytes?: number;
  readonly onStageTextAttachment: (
    input: PromptAttachmentInput,
  ) => Promise<PromptAttachment | undefined>;
  readonly onDeleteAttachment: (attachment: PromptAttachment) => Promise<void>;
  readonly onDraftChange: (draft: PromptDraft) => void;
  readonly onRemoveReviewComment?: (comment: ReviewCommentRef) => void;
  readonly approvalPolicy?: ProductApprovalPolicy;
  readonly onApprovalPolicyChange?: (policy: ProductApprovalPolicy) => void;
  readonly collaborationMode?: "default" | "plan";
  readonly onCollaborationModeChange?: (mode: "default" | "plan") => void;
  readonly editingInput?: {
    readonly id: string;
    readonly placement: "steering" | "follow-up";
    readonly structurePreserved: boolean;
  };
  readonly onSaveInputEdit?: (draft: PromptDraft) => Promise<boolean>;
  readonly onCancelInputEdit?: () => void;
  /** Java-projected effective profile; display only, never a browser authority. */
  readonly model?: string;
  readonly reasoningEffort?: string;
  readonly modelProfiles?: readonly ProductModelProfileOption[];
  readonly selectedModelProfileId?: string;
  /** Display-only historical fact when the exact Java catalog profile is gone. */
  readonly selectedModelProfileOverride?: ProductModelProfileOption;
  readonly selectedModelProfileAvailable?: boolean;
  readonly onModelProfileChange?: (profileId: string) => void;
  readonly existingSessionModelProfile?: boolean;
  readonly executionEnvironment?: "local" | "worktree";
  readonly onExecutionEnvironmentChange?: (environment: "local" | "worktree") => void;
  readonly executionEnvironmentChanging?: boolean;
  readonly backgroundTask?: {
    readonly title: string;
    readonly phase: "running" | "cancelling" | "waiting-for-approval" | "waiting-for-question";
    readonly onOpen: () => void;
  };
  /**
   * False only when the Java-advertised concurrency bound and workspace
   * isolation allow this task to proceed alongside the background task.
   */
  readonly backgroundTaskBlocksSubmission?: boolean;
  readonly showBackgroundTaskNotice?: boolean;
  readonly presentation?: "dock" | "landing";
}) {
  const i18n = useProductI18n();
  const editorRef = useRef<PromptEditorHandle>(null);
  const attachmentInputRef = useRef<HTMLInputElement>(null);
  const attachmentDragDepth = useRef(0);
  const submitting = useRef(false);
  const stagingAttachments = useRef(0);
  const inFlightAttachmentBytes = useRef(0);
  const attachmentGeneration = useRef(0);
  const draftRef = useRef(draft);
  draftRef.current = draft;
  const draftIdentityRef = useRef(draftIdentity);
  draftIdentityRef.current = draftIdentity;
  const reviewComments = useMemo(() => draft.parts.flatMap((part) => part.type === "reference"
    && part.reference.type === "review-comment" ? [part.reference] : []), [draft.parts]);
  const [submittingIntent, setSubmittingIntent] = useState<
    "send" | "steer" | "queue" | "interrupt-and-send"
  >();
  const [attachmentStageCount, setAttachmentStageCount] = useState(0);
  const [attachmentPreparationFailures, setAttachmentPreparationFailures] = useState(0);
  const [attachmentLimitOmissions, setAttachmentLimitOmissions] = useState(0);
  const [previewedAttachmentId, setPreviewedAttachmentId] = useState("");
  const [attachmentDropActive, setAttachmentDropActive] = useState(false);
  const hasContent = draft.parts.some((part) => part.type === "reference"
    || (part.type === "text" && part.text.trim().length > 0))
    || draft.attachments.length > 0;
  const activelyRunning = phase === "running";
  const waitingForApproval = phase === "waiting-for-approval";
  const waitingForQuestion = phase === "waiting-for-question";
  const waitingForInteraction = waitingForApproval || waitingForQuestion;
  const running = activelyRunning || waitingForInteraction;
  // An active Run owns the interaction surface. A retained recovery marker
  // describes how this Session was admitted; it must never reappear as a
  // second primary action while that recovery Run is already executing.
  const recoveryRequired = !running && continuation === "RECOVERY_REQUIRED";
  const preparedRecovery = !running && continuation === "RECOVERY";
  const busy = submittingIntent !== undefined || attachmentStageCount > 0;
  const editing = editingInput !== undefined;
  const prominentPrimaryAction = editing || running || preparedRecovery;
  const blockedByBackgroundTask = backgroundTask !== undefined && backgroundTaskBlocksSubmission;
  const composerStatusLabel = submittingIntent !== undefined
    ? i18n.t(submittingIntent === "queue" || submittingIntent === "steer" || submittingIntent === "interrupt-and-send"
      ? "composer.acceptingGuidance"
      : "composer.confirming")
    : editing
      ? i18n.t(editingInput?.placement === "steering" ? "inputDock.steering" : "inputDock.followUp")
      : waitingForApproval
        ? i18n.t("session.phase.approval")
        : waitingForQuestion
          ? i18n.t("session.phase.question")
          : recoveryRequired
            ? i18n.t("session.recoveryRequired")
            : preparedRecovery
              ? i18n.t("session.recovery")
              : undefined;
  const selectedModelProfile = selectedModelProfileOverride ?? modelProfiles.find(
    (profile) => profile.profileId === selectedModelProfileId,
  );
  const selectedProfileAvailable = selectedModelProfileAvailable
    ?? (selectedModelProfile !== undefined && modelProfiles.some(
      (profile) => profile.profileId === selectedModelProfile.profileId,
    ));
  const canStart = hasContent || preparedRecovery;
  const referenceTypeahead = useMemo(() => ({
    search: async (query: string, kind: "workspace" | "skill") =>
      (await onSearchReferences(query, kind)).references,
    copy: {
      workspaceTitle: i18n.t("reference.typeahead.workspace"),
      skillTitle: i18n.t("reference.typeahead.skill"),
      searching: i18n.t("reference.searching"),
      prompt: i18n.t("reference.typeahead.prompt"),
      noResults: i18n.t("reference.noResult"),
      failed: i18n.t("reference.failed"),
      keyboardHint: i18n.t("reference.typeahead.keyboard"),
    },
  }), [i18n, onSearchReferences]);

  useEffect(() => {
    registerReferenceInserter((reference) =>
      editorRef.current?.insertReference(reference));
    return () => registerReferenceInserter(undefined);
  }, [registerReferenceInserter]);

  useEffect(() => {
    submitting.current = false;
    setSubmittingIntent(undefined);
  }, [draftIdentity]);

  useLayoutEffect(() => {
    stagingAttachments.current = 0;
    setAttachmentStageCount(0);
    setAttachmentPreparationFailures(0);
    setAttachmentLimitOmissions(0);
    setPreviewedAttachmentId("");
    attachmentDragDepth.current = 0;
    setAttachmentDropActive(false);
    // Navigation (including away and back) invalidates only unfinished local
    // preparation, never attachments already acknowledged into a saved draft.
    return () => { attachmentGeneration.current++; };
  }, [draftIdentity]);

  const submit = useCallback(async (type: "send" | "steer" | "queue" | "interrupt-and-send") => {
    const canSubmitEmptyRecovery = type === "send" && preparedRecovery;
    if ((!hasContent && !canSubmitEmptyRecovery) || recoveryRequired || blockedByBackgroundTask || submitting.current
      || stagingAttachments.current > 0) return;
    const submittedDraft = draft;
    const submittedIdentity = draftIdentity;
    submitting.current = true;
    setSubmittingIntent(type);
    try {
      const admission = onIntent({
        type: canSubmitEmptyRecovery ? "recover" : type,
        draft: submittedDraft,
      });
      // Lock the exact submitted draft immediately, then let React commit that
      // boundary before consuming a synchronously available receipt. A real
      // Host request is already in flight and pays no extra latency; local
      // bridges cannot collapse lock and unlock into one long browser task.
      await new Promise<void>((resolve) => window.setTimeout(resolve, 0));
      if (!await admission || draftIdentityRef.current !== submittedIdentity) return;
      editorRef.current?.clear();
      onDraftChange({ version: 1, parts: [], attachments: [], metadata: draft.metadata });
    } finally {
      if (draftIdentityRef.current === submittedIdentity) {
        submitting.current = false;
        setSubmittingIntent(undefined);
      }
    }
  }, [blockedByBackgroundTask, draft, draftIdentity, hasContent, onDraftChange, onIntent, preparedRecovery, recoveryRequired]);

  const saveInputEdit = useCallback(async () => {
    if (!editing || !hasContent || submitting.current
      || stagingAttachments.current > 0) return;
    const submittedIdentity = draftIdentity;
    submitting.current = true;
    setSubmittingIntent("queue");
    try {
      await onSaveInputEdit(draft);
    } finally {
      if (draftIdentityRef.current === submittedIdentity) {
        submitting.current = false;
        setSubmittingIntent(undefined);
      }
    }
  }, [draft, draftIdentity, editing, hasContent, onSaveInputEdit]);

  // Native keyboard events may arrive after DOM commit but before passive
  // effects. Publish commands with that same commit, never the prior draft.
  useLayoutEffect(() => {
    const unregister = [
      registry.register({
        id: "composer.focus",
        label: i18n.t("composer.command.focus"),
        shortcut: "Mod+L",
        enabled: () => true,
        execute: () => editorRef.current?.focus(),
      }),
      registry.register({
        id: "composer.send",
        label: i18n.t("composer.command.send"),
        enabled: () => !editing && canStart && !running && !recoveryRequired && !blockedByBackgroundTask && !busy,
        execute: () => submit("send"),
      }),
      registry.register({
        id: "composer.steer",
        label: i18n.t("composer.command.steer"),
        enabled: () => !editing && hasContent && activelyRunning && !busy,
        execute: () => submit("steer"),
      }),
      registry.register({
        id: "composer.interruptAndSend",
        label: i18n.t("composer.command.interruptAndSend"),
        enabled: () => !editing && hasContent && activelyRunning && !busy,
        execute: () => submit("interrupt-and-send"),
      }),
      registry.register({
        id: "composer.queue",
        label: i18n.t("composer.command.queue"),
        enabled: () => !editing && hasContent && running && !busy,
        execute: () => submit("queue"),
      }),
      registry.register({
        id: "composer.saveInputEdit",
        label: i18n.t("composer.inputEdit.save"),
        enabled: () => editing && hasContent && !busy,
        execute: saveInputEdit,
      }),
      registry.register({
        id: "composer.insertReference",
        label: i18n.t("composer.command.reference"),
        enabled: () => !busy,
        execute: onRequestReference,
      }),
      registry.register({
        id: "composer.attach",
        label: i18n.t("composer.attachment"),
        enabled: () => !busy,
        execute: () => attachmentInputRef.current?.click(),
      }),
      registry.register({
        id: "run.cancel",
        label: i18n.t("composer.command.stop"),
        shortcut: "Esc",
        enabled: () => !editing && running && !cancelPending,
        execute: onCancel,
      }),
    ];
    return () => unregister.forEach((dispose) => dispose());
  }, [activelyRunning, blockedByBackgroundTask, busy, canStart, cancelPending, editing, hasContent, i18n, onCancel, onRequestReference, recoveryRequired, registry, running, saveInputEdit, submit]);

  const beginAttachmentStage = useCallback(() => {
    stagingAttachments.current++;
    setAttachmentStageCount(stagingAttachments.current);
    return attachmentGeneration.current;
  }, []);
  const endAttachmentStage = useCallback((generation: number) => {
    if (generation !== attachmentGeneration.current) return;
    stagingAttachments.current = Math.max(0, stagingAttachments.current - 1);
    setAttachmentStageCount(stagingAttachments.current);
  }, []);

  const commitDraft = useCallback((next: PromptDraft) => {
    draftRef.current = next;
    onDraftChange(next);
  }, [onDraftChange]);

  const appendAttachments = useCallback((incoming: readonly PromptAttachment[]) => {
    if (incoming.length === 0) return [];
    const current = draftRef.current;
    const existing = new Set(current.attachments.map((attachment) => attachment.id));
    const unique = incoming.filter((attachment) => !existing.has(attachment.id));
    const available = Math.max(0, 32 - current.attachments.length);
    const accepted = unique.slice(0, available);
    const rejected = unique.slice(available);
    if (accepted.length > 0) {
      commitDraft({
        ...current,
        attachments: [...current.attachments, ...accepted],
      });
    }
    return rejected;
  }, [commitDraft]);

  const stageLargePaste = useCallback(async (text: string) => {
    const generation = beginAttachmentStage();
    try {
      const attachment = await onStageLargePaste(text);
      if (attachment === undefined) return;
      const rejected = generation === attachmentGeneration.current ? appendAttachments([attachment]) : [attachment];
      if (rejected.length > 0) await onDeleteAttachment(attachment);
    } finally {
      endAttachmentStage(generation);
    }
  }, [appendAttachments, beginAttachmentStage, endAttachmentStage, onDeleteAttachment, onStageLargePaste]);

  const primaryCommand = editing
    ? "composer.saveInputEdit"
    : waitingForInteraction
      ? "composer.queue"
      : activelyRunning ? "composer.steer" : "composer.send";
  const primaryLabel = editing
    ? submittingIntent !== undefined
      ? i18n.t("composer.inputEdit.saving")
      : i18n.t("composer.inputEdit.save")
    : submittingIntent !== undefined
      ? i18n.t(running ? "composer.acceptingGuidance" : "composer.confirming")
      : recoveryRequired
        ? i18n.t("composer.createRecovery")
        : preparedRecovery
          ? i18n.t("composer.recover")
          : waitingForInteraction
            ? i18n.t("composer.followUp")
            : activelyRunning
              ? i18n.t("composer.steerNow")
              : i18n.t("composer.send");
  const previewedAttachment = draft.attachments.find(
    (attachment) => attachment.id === previewedAttachmentId,
  );
  const stageSelectedFiles = useCallback(async (files: FileList | null) => {
    if (files === null || files.length === 0) return;
    const available = Math.max(0, 32 - draftRef.current.attachments.length);
    const selected = Array.from(files).slice(0, available);
    setAttachmentLimitOmissions(Math.max(0, files.length - selected.length));
    if (selected.length === 0) return;
    const generation = beginAttachmentStage();
    setAttachmentPreparationFailures(0);
    try {
      const prepared = await stageAttachmentFiles(selected, onStageTextAttachment,
        () => generation === attachmentGeneration.current, maxTextAttachmentBytes,
        (size) => {
          if (inFlightAttachmentBytes.current + size > maxTextAttachmentBytes * ATTACHMENT_STAGE_CONCURRENCY) return false;
          inFlightAttachmentBytes.current += size;
          return true;
        }, (size) => { inFlightAttachmentBytes.current -= size; });
      const current = generation === attachmentGeneration.current;
      if (current) setAttachmentPreparationFailures(prepared.failures);
      const rejected = current ? appendAttachments(prepared.attachments) : prepared.attachments;
      await Promise.all(rejected.map((attachment) => onDeleteAttachment(attachment)));
    } finally {
      endAttachmentStage(generation);
    }
  }, [appendAttachments, beginAttachmentStage, endAttachmentStage, onDeleteAttachment, onStageTextAttachment, maxTextAttachmentBytes]);

  const resetAttachmentDrag = useCallback(() => {
    attachmentDragDepth.current = 0;
    setAttachmentDropActive(false);
  }, []);

  useEffect(() => {
    if (!busy && draft.attachments.length < 32) return;
    resetAttachmentDrag();
  }, [busy, draft.attachments.length, resetAttachmentDrag]);

  const filePayload = (types: readonly string[] | DOMStringList): boolean =>
    Array.from(types).includes("Files");

  const placeholder = recoveryRequired
    ? i18n.t("composer.placeholder.recoveryRequired")
    : editing
      ? i18n.t("composer.inputEdit.placeholder")
      : preparedRecovery
        ? i18n.t("composer.placeholder.recovery")
        : waitingForApproval
          ? i18n.t("composer.placeholder.approvalWait")
          : waitingForQuestion
            ? i18n.t("composer.placeholder.questionWait")
            : activelyRunning
              ? i18n.t("composer.placeholder.running")
              : i18n.t("composer.placeholder.idle");

  return (
    <section
      className={cx(
        "shrink-0",
        presentation === "dock"
          ? "bg-[var(--workspace)] px-4 pb-4 pt-2 sm:px-8"
          : "w-full bg-transparent p-0",
      )}
      aria-label={i18n.t("composer.label")}
      aria-busy={busy}
      data-composer-draft-identity={draftIdentity}
      data-composer-submitting={submittingIntent}
      onDragEnter={(event) => {
        if (!filePayload(event.dataTransfer.types)) return;
        event.preventDefault();
        attachmentDragDepth.current++;
        if (!busy && draft.attachments.length < 32) setAttachmentDropActive(true);
      }}
      onDragOver={(event) => {
        if (!filePayload(event.dataTransfer.types)) return;
        event.preventDefault();
        event.dataTransfer.dropEffect = busy || draft.attachments.length >= 32 ? "none" : "copy";
      }}
      onDragLeave={(event) => {
        if (!filePayload(event.dataTransfer.types)) return;
        attachmentDragDepth.current = Math.max(0, attachmentDragDepth.current - 1);
        if (attachmentDragDepth.current === 0) setAttachmentDropActive(false);
      }}
      onDrop={(event) => {
        if (!filePayload(event.dataTransfer.types)) return;
        event.preventDefault();
        resetAttachmentDrag();
        if (!busy && draft.attachments.length < 32) void stageSelectedFiles(event.dataTransfer.files);
      }}
      onPasteCapture={(event) => {
        if (event.clipboardData.files.length === 0) return;
        event.preventDefault();
        if (!busy && draft.attachments.length < 32) void stageSelectedFiles(event.clipboardData.files);
      }}
    >
      <div className={cx(
        "@container relative mx-auto overflow-hidden rounded-[var(--radius-xl)] border border-[var(--border)]/65 bg-[var(--surface-raised)] shadow-[var(--composer-shadow)]",
        "max-w-[48rem]",
      )} data-composer-surface data-attachment-drop-active={attachmentDropActive || undefined}>
        {attachmentDropActive ? (
          <div
            className="pointer-events-none absolute inset-1 z-30 grid place-items-center rounded-[calc(var(--radius-xl)_-_0.25rem)] border-2 border-dashed border-[var(--brand)] bg-[color-mix(in_srgb,var(--surface-raised)_92%,var(--brand))]"
            role="status"
            aria-live="polite"
            data-attachment-drop-target
          >
            <div className="flex items-center gap-2 rounded-full bg-[var(--surface-raised)] px-4 py-2 text-sm font-medium text-[var(--foreground)] shadow-lg">
              <Paperclip className="size-4 text-[var(--brand)]" aria-hidden="true" />
              {i18n.t("composer.dropAttachment")}
            </div>
          </div>
        ) : null}
        {editingInput !== undefined ? (
          <div className="flex items-start gap-2.5 border-b border-[var(--brand)]/25 bg-[var(--brand-soft)] px-3 py-2.5" data-input-edit-boundary>
            <Pencil className="mt-0.5 size-4 shrink-0 text-[var(--brand)]" aria-hidden="true" />
            <div className="min-w-0">
              <p className="m-0 text-[0.75rem] font-semibold">{i18n.t("composer.inputEdit.title")}</p>
              <p className="mb-0 mt-0.5 text-xs leading-5 text-[var(--muted-foreground)]">
                {i18n.t(editingInput.structurePreserved
                  ? "composer.inputEdit.detail"
                  : "composer.inputEdit.canonicalFallback")}
              </p>
            </div>
          </div>
        ) : null}
        {backgroundTask !== undefined && showBackgroundTaskNotice ? (
          <div className="flex items-center gap-2.5 border-b border-[var(--brand)]/25 bg-[var(--brand-soft)] px-3 py-2" data-background-task-boundary>
            <LoaderCircle className="size-3.5 shrink-0 animate-spin text-[var(--brand)]" aria-hidden="true" />
            <p className="m-0 min-w-0 flex-1 truncate text-[0.75rem] text-[var(--muted-foreground)]">
              {i18n.t(
                !backgroundTaskBlocksSubmission
                  ? "composer.backgroundTask.parallel"
                  : backgroundTask.phase === "waiting-for-approval"
                  ? "composer.backgroundTask.approval"
                  : backgroundTask.phase === "waiting-for-question"
                    ? "composer.backgroundTask.question"
                    : "composer.backgroundTask",
                { title: backgroundTask.title },
              )}
            </p>
          </div>
        ) : null}
        {preparedRecovery ? (
          <div className="flex items-start gap-2.5 border-b border-[var(--warning)]/25 bg-[color-mix(in_srgb,var(--warning)_6%,transparent)] px-3 py-2.5" data-recovery-boundary>
            <ShieldCheck className="mt-0.5 size-4 shrink-0 text-[var(--warning)]" />
            <div className="min-w-0">
              <p className="m-0 text-[0.75rem] font-semibold">{i18n.t("composer.recovery.title")}</p>
              <p className="mb-0 mt-0.5 text-xs leading-5 text-[var(--muted-foreground)]">
                {i18n.t("composer.recovery.detail")}
              </p>
            </div>
          </div>
        ) : null}
        {reviewComments.length > 0 && onRemoveReviewComment !== undefined ? (
          <div className="flex flex-wrap gap-2 border-b border-[var(--border)]/60 p-2">
            {reviewComments.map((comment) => (
              <div key={comment.id} className="flex min-w-0 max-w-full items-center gap-2 rounded-[var(--radius-sm)] border border-[var(--border)]/70 bg-[var(--muted)] px-2 py-1.5 text-[0.75rem]">
                <span className="min-w-0 truncate" title={comment.text}>{comment.label}</span>
                <button
                  type="button"
                  aria-label={i18n.t("composer.remove", { label: comment.label })}
                  className="shrink-0"
                  disabled={busy}
                  onClick={() => onRemoveReviewComment(comment)}
                >
                  <X className="size-3.5" />
                </button>
              </div>
            ))}
          </div>
        ) : null}
        {draft.attachments.length > 0 && (
          <div className="flex flex-wrap gap-2 border-b border-[var(--border)]/60 p-2">
            {draft.attachments.map((attachment) => (
              <div key={attachment.id} className="flex min-w-0 max-w-full items-center gap-2 rounded-[var(--radius-sm)] border border-[var(--border)]/70 bg-[var(--muted)] px-2 py-1.5 text-[0.75rem]" data-composer-attachment>
                <TextQuote className="size-3.5 shrink-0 text-[var(--brand)]" />
                <span className="min-w-0 truncate" title={attachmentLabel(attachment, i18n)}>{attachmentLabel(attachment, i18n)}</span>
                <button
                  type="button"
                  className="shrink-0 text-[var(--muted-foreground)] transition-colors hover:text-[var(--foreground)]"
                  disabled={busy}
                  onClick={() => setPreviewedAttachmentId((current) =>
                    current === attachment.id ? "" : attachment.id)}
                >
                  {previewedAttachmentId === attachment.id ? i18n.t("composer.collapse") : i18n.t("composer.preview")}
                </button>
                <button
                  type="button"
                  aria-label={i18n.t("composer.remove", { label: attachmentLabel(attachment, i18n) })}
                  className="shrink-0"
                  disabled={busy}
                  onClick={() => {
                    setPreviewedAttachmentId((current) =>
                      current === attachment.id ? "" : current);
                    const current = draftRef.current;
                    commitDraft({
                      ...current,
                      attachments: current.attachments.filter((candidate) => candidate.id !== attachment.id),
                    });
                    void onDeleteAttachment(attachment);
                  }}
                >
                  <X className="size-3.5" />
                </button>
              </div>
            ))}
            {previewedAttachment !== undefined && (
              <pre className="basis-full whitespace-pre-wrap rounded-[var(--radius-sm)] border border-[var(--border)]/60 bg-[var(--background)] p-2 font-[var(--font-mono)] text-[0.6875rem] text-[var(--muted-foreground)]">
                {previewedAttachment.preview || i18n.t("composer.noPreview")}
              </pre>
            )}
          </div>
        )}
        {attachmentPreparationFailures > 0 && (
          <p
            role="alert"
            className="m-0 border-b border-[var(--border)]/60 px-3 py-2 text-xs text-[var(--danger)]"
          >
            {i18n.t("composer.attachmentPreparationFailed", {
              count: attachmentPreparationFailures,
            })}
          </p>
        )}
        {attachmentLimitOmissions > 0 && (
          <p
            role="status"
            className="m-0 border-b border-[var(--border)]/60 px-3 py-2 text-xs text-[var(--warning)]"
          >
            {i18n.t("composer.attachmentLimitReached", {
              count: attachmentLimitOmissions,
            })}
          </p>
        )}
        <div className="relative">
            <DeferredPromptEditor
              key={draftIdentity}
              ref={editorRef}
              initialDraft={draft}
              focusRequest={focusRequest}
              disabled={busy}
              ariaLabel={i18n.t("composer.label")}
              placeholder={placeholder}
              onDraftChange={onDraftChange}
              onSubmitRequest={() => void registry.execute(primaryCommand)}
              onAlternateSubmitRequest={() => void registry.execute(
                editing ? primaryCommand : running ? "composer.queue" : primaryCommand,
              )}
              onLargePaste={(text) => void stageLargePaste(text)}
              history={promptHistory}
              referenceTypeahead={referenceTypeahead}
            />
        </div>
        <div className="flex min-w-0 flex-wrap items-center gap-1 gap-y-2 bg-[var(--surface-raised)] px-3 pb-2.5 pt-1.5" data-composer-toolbar>
          <div className="flex min-w-0 flex-wrap items-center gap-1 @max-[44rem]:basis-full" data-composer-tools>
            <Button
              variant="ghost"
              size="icon"
              aria-label={i18n.t("composer.reference")}
              disabled={busy}
              onClick={() => void registry.execute("composer.insertReference")}
            >
              <AtSign className="size-4" />
            </Button>
            <input
              ref={attachmentInputRef}
              type="file"
              multiple
              accept="text/*,.md,.markdown,.json,.jsonl,.xml,.yaml,.yml,.csv,.tsv,.log,.diff,.patch,.properties,.toml"
              className="hidden"
              data-attachment-input
              onChange={(event) => {
                void stageSelectedFiles(event.target.files).finally(() => {
                  event.target.value = "";
                });
              }}
            />
            <Button
              variant="ghost"
              size="icon"
              aria-label={i18n.t("composer.attachment")}
              title={i18n.t("composer.attachmentHelp")}
              disabled={busy || draft.attachments.length >= 32}
              onClick={() => attachmentInputRef.current?.click()}
            >
              <Paperclip className="size-4" />
            </Button>
            {composerStatusLabel !== undefined ? (
              <span
                className="ml-1 whitespace-nowrap rounded-[var(--radius-sm)] border border-[var(--border)]/70 bg-[var(--muted)] px-2 py-1 text-xs font-medium text-[var(--muted-foreground)] @max-[44rem]:hidden"
                data-composer-mode
                {...(submittingIntent === undefined ? {} : { role: "status", "aria-live": "polite" })}
              >
                {composerStatusLabel}
              </span>
            ) : null}
            {onExecutionEnvironmentChange === undefined ? (
              <span
                className="ml-1 inline-flex items-center gap-1 whitespace-nowrap rounded-[var(--radius-sm)] px-1.5 py-1 text-xs text-[var(--muted-foreground)]"
                data-composer-environment={executionEnvironment}
                role="img"
                aria-label={i18n.t(executionEnvironment === "worktree" ? "environment.worktree" : "environment.local")}
                title={i18n.t(executionEnvironment === "worktree"
                  ? "environment.worktreeHelp"
                  : "environment.localHelp")}
              >
                {executionEnvironment === "worktree"
                  ? <GitBranch aria-hidden="true" className="size-3.5" />
                  : <Monitor aria-hidden="true" className="size-3.5" />}
                <span className="@max-[44rem]:hidden">
                  {i18n.t(executionEnvironment === "worktree"
                    ? "environment.worktree"
                    : "environment.local")}
                </span>
              </span>
            ) : (
              <span className="ml-1" data-composer-environment={executionEnvironment}>
                <SelectMenu
                  loadErrorLabel={i18n.t("composer.selector.loadFailed")}
                  value={executionEnvironment}
                  options={[
                    {
                      value: "local",
                      label: i18n.t("environment.local"),
                      description: i18n.t("environment.localHelp"),
                    },
                    {
                      value: "worktree",
                      label: i18n.t("environment.worktree"),
                      description: i18n.t("environment.worktreeHelp"),
                    },
                  ]}
                  ariaLabel={i18n.t("environment.select")}
                  title={i18n.t(executionEnvironment === "worktree"
                    ? "environment.worktreeHelp"
                    : "environment.localHelp")}
                  leadingIcon={executionEnvironmentChanging
                    ? <LoaderCircle aria-hidden="true" className="size-3.5 animate-spin" />
                    : executionEnvironment === "worktree"
                      ? <GitBranch aria-hidden="true" className="size-3.5" />
                      : <Monitor aria-hidden="true" className="size-3.5" />}
                  disabled={executionEnvironmentChanging}
                  onValueChange={onExecutionEnvironmentChange}
                />
              </span>
            )}
            {!editing && !recoveryRequired && !preparedRecovery
              && onCollaborationModeChange !== undefined ? (
              <SelectMenu
                loadErrorLabel={i18n.t("composer.selector.loadFailed")}
                value={collaborationMode}
                options={[
                  {
                    value: "default",
                    label: i18n.t("composer.mode.default"),
                    description: i18n.t("composer.mode.defaultHelp"),
                  },
                  {
                    value: "plan",
                    label: i18n.t("composer.mode.plan"),
                    description: i18n.t("composer.mode.planHelp"),
                  },
                ]}
                ariaLabel={i18n.t("composer.mode")}
                title={i18n.t(collaborationMode === "plan"
                  ? "composer.mode.planHelp"
                  : "composer.mode.defaultHelp")}
                leadingIcon={collaborationMode === "plan"
                  ? <ListChecks aria-hidden="true" className="size-3.5" />
                  : <Pencil aria-hidden="true" className="size-3.5" />}
                onValueChange={onCollaborationModeChange}
              />
            ) : null}
            {!editing && !recoveryRequired && !preparedRecovery
              && onApprovalPolicyChange !== undefined ? (
              <SelectMenu
                loadErrorLabel={i18n.t("composer.selector.loadFailed")}
                value={approvalPolicy}
                options={[
                  {
                    value: "request-approval",
                    label: i18n.t("composer.permission.onRequest"),
                    description: i18n.t("composer.permission.onRequestHelp"),
                  },
                  {
                    value: "auto-review",
                    label: i18n.t("composer.permission.autoReview"),
                    description: i18n.t("composer.permission.autoReviewHelp"),
                  },
                  {
                    value: "full-access",
                    label: i18n.t("composer.permission.fullAccess"),
                    description: i18n.t("composer.permission.fullAccessHelp"),
                  },
                ]}
                ariaLabel={i18n.t("composer.permission")}
                title={i18n.t(approvalPolicy === "full-access"
                  ? "composer.permission.fullAccessHelp"
                  : approvalPolicy === "auto-review"
                    ? "composer.permission.autoReviewHelp"
                    : "composer.permission.onRequestHelp")}
                leadingIcon={approvalPolicy === "full-access"
                  ? <ShieldAlert aria-hidden="true" className="size-3.5" />
                  : <ShieldCheck aria-hidden="true" className="size-3.5" />}
                tone={approvalPolicy === "full-access" ? "warning" : "default"}
                onValueChange={onApprovalPolicyChange}
              />
            ) : null}
          </div>
          <span
            className={cx(
              "min-w-0 flex-1 truncate whitespace-nowrap px-1 text-xs text-[var(--muted-foreground)] @max-[44rem]:hidden",
              attachmentStageCount > 0 || editing || activelyRunning || waitingForApproval || waitingForQuestion
                ? "block"
                : "hidden",
            )}
            data-composer-shortcuts
          >
            {attachmentStageCount > 0
              ? i18n.t("composer.preparingAttachment")
              : i18n.t(editing
                ? "composer.inputEdit.shortcut"
                : waitingForApproval
                  ? "composer.shortcut.approvalWait"
                : waitingForQuestion
                  ? "composer.shortcut.questionWait"
                  : activelyRunning ? "composer.shortcut.running" : "composer.shortcut.idle")}
          </span>
          {selectedModelProfile !== undefined && onModelProfileChange !== undefined ? (
            <DeferredModelProfileMenu
              profiles={modelProfiles}
              selectedProfile={selectedModelProfile}
              selectedProfileAvailable={selectedProfileAvailable}
              existingSession={existingSessionModelProfile}
              onProfileChange={onModelProfileChange}
            />
          ) : null}
          <div className={cx(
            "ml-auto flex max-w-full shrink-0 flex-wrap items-center justify-end gap-1",
            (editing || (running && hasContent) || preparedRecovery) && "@max-[44rem]:basis-full",
          )} data-composer-actions>
            {editing ? (
              <Button variant="ghost" size="sm" disabled={busy} onClick={onCancelInputEdit} title={i18n.t("composer.inputEdit.cancel")} aria-label={i18n.t("composer.inputEdit.cancel")}>
                <X className="size-3.5" />
                <span className="@max-[44rem]:hidden">{i18n.t("composer.inputEdit.cancel")}</span>
              </Button>
            ) : running && (
              <Button
                variant="ghost"
                size="sm"
                data-composer-action={running && hasContent ? "interrupt-and-send" : "stop"}
                aria-label={i18n.t(cancelPending ? "session.phase.cancelling" : running && hasContent ? "composer.interruptAndSend" : "composer.stop")}
                disabled={cancelPending}
                title={running && hasContent
                  ? i18n.t("composer.interruptAndSendHelp")
                  : i18n.t("composer.command.stop")}
                onClick={() => void (running && hasContent
                  ? submit("interrupt-and-send")
                  : onCancel())}
              >
                {cancelPending
                  ? <LoaderCircle className="size-3 animate-spin" aria-hidden="true" />
                  : <Square className="size-3 fill-current" />}
                <span className={running && hasContent ? undefined : "@max-[44rem]:hidden"}>{i18n.t(cancelPending
                  ? "session.phase.cancelling"
                  : running && hasContent
                    ? "composer.interruptAndSend"
                    : "composer.stop")}</span>
              </Button>
            )}
            {!editing && activelyRunning && (
              <Button
                variant="secondary"
                size="sm"
                data-composer-action="follow-up"
                disabled={!hasContent || busy}
                aria-label={i18n.t("composer.followUp")}
                title={i18n.t("composer.followUpHelp")}
                onClick={() => void submit("queue")}
              >
                <CornerDownLeft className="size-3.5" />
                <span className={hasContent ? undefined : "@max-[44rem]:hidden"}>{submittingIntent === "queue"
                  ? i18n.t("composer.acceptingGuidance")
                  : i18n.t("composer.followUp")}</span>
              </Button>
            )}
            {backgroundTask !== undefined && showBackgroundTaskNotice ? (
              <Button variant="secondary" size="sm" onClick={backgroundTask.onOpen}>
                {i18n.t("composer.backgroundTask.openExact")}
                <ArrowUpRight className="size-3.5" aria-hidden="true" />
              </Button>
            ) : null}
            {blockedByBackgroundTask || recoveryRequired ? null : <Button
              variant="primary"
              size={prominentPrimaryAction ? "sm" : "icon"}
              className={prominentPrimaryAction ? undefined : "rounded-full"}
              data-composer-action={editing
                ? "save-edit"
                : activelyRunning
                  ? "steer"
                  : waitingForInteraction
                    ? "follow-up"
                    : "send"}
              aria-label={primaryLabel}
              title={activelyRunning
                ? i18n.t("composer.steerNowHelp")
                : waitingForInteraction
                  ? i18n.t("composer.followUpHelp")
                  : primaryLabel}
              disabled={editing ? !hasContent || busy : !canStart || recoveryRequired || blockedByBackgroundTask || busy}
              onClick={() => void registry.execute(primaryCommand)}
            >
              {submittingIntent !== undefined
                ? <LoaderCircle className="size-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
                : editing
                  ? <Save className="size-3.5" />
                  : waitingForInteraction
                    ? <CornerDownLeft className="size-3.5" />
                    : <Send className="size-3.5" />}
              <span className={prominentPrimaryAction ? undefined : "sr-only"}>{primaryLabel}</span>
            </Button>}
          </div>
        </div>
      </div>
    </section>
  );
}

async function stageAttachmentFiles(
  files: readonly File[],
  stage: (input: PromptAttachmentInput) => Promise<PromptAttachment | undefined>,
  isCurrent: () => boolean,
  maxBytes: number,
  reserve: (size: number) => boolean,
  release: (size: number) => void,
): Promise<{ readonly attachments: readonly PromptAttachment[]; readonly failures: number }> {
  const results: Array<PromptAttachment | undefined> = new Array(files.length);
  let failures = 0;
  let next = 0;
  const worker = async () => {
    while (isCurrent()) {
      const index = next++;
      if (index >= files.length) return;
      const file = files[index];
      if (file === undefined) return;
      if (!Number.isSafeInteger(file.size) || file.size < 1 || file.size > maxBytes || !reserve(file.size)) {
        failures++;
        continue;
      }
      try {
        const bytes = new Uint8Array(await file.arrayBuffer());
        if (!isCurrent()) return;
        if (bytes.byteLength !== file.size || bytes.byteLength > maxBytes) throw new Error("Attachment size changed");
        results[index] = await stage({
          label: file.name,
          mediaType: file.type || "text/plain",
          bytes,
        });
      } catch {
        failures++;
      } finally {
        release(file.size);
      }
    }
  };
  await Promise.all(Array.from(
    { length: Math.min(ATTACHMENT_STAGE_CONCURRENCY, files.length) },
    worker,
  ));
  return {
    attachments: results.filter((attachment): attachment is PromptAttachment => attachment !== undefined),
    failures,
  };
}

function attachmentLabel(
  attachment: PromptAttachment,
  i18n: ReturnType<typeof useProductI18n>,
): string {
  return attachment.kind === "pasted-text"
    ? i18n.t("composer.pastedText", {
      bytes: i18n.t("unit.bytes", { count: attachment.bytes }),
    })
    : attachment.label;
}
