import { secureRandomUuid } from "@ohyusu/longo-app-client/client";
import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import { ListChecks, Pencil, Plus, Target, Trash2 } from "lucide-react";
import { useEffect, useState } from "react";
import { Button } from "@/foundation/ui/button";
import { Dialog } from "@/foundation/ui/dialog";
import { useProductI18n } from "@/product/i18n/product-i18n";

type TaskBrief = ProjectionSnapshot["taskBrief"];

interface TaskBriefBarProps {
  readonly brief: TaskBrief;
  readonly editingDisabled: boolean;
  readonly onSave: (brief: TaskBrief) => Promise<boolean>;
  readonly presentation?: "bar" | "button";
}

export function TaskBriefBar(props: TaskBriefBarProps) {
  // The owner of open/saving state must retire with its original Session,
  // including an A -> B -> A navigation while the original save is pending.
  return <SessionTaskBriefBar key={props.brief.sessionId} {...props} />;
}

function SessionTaskBriefBar({
  brief,
  editingDisabled,
  onSave,
  presentation = "bar",
}: TaskBriefBarProps) {
  const { t } = useProductI18n();
  const [open, setOpen] = useState(false);
  if (brief.revision === 0 || brief.objective.length === 0) return null;

  if (presentation === "button") {
    return (
      <>
        <Button
          variant="ghost"
          size="sm"
          aria-label={t("taskBrief.open")}
          title={brief.objective}
          onClick={() => setOpen(true)}
        >
          <Target className="size-4" aria-hidden="true" />
          <span>{t("taskBrief.title")}</span>
        </Button>
        <TaskBriefDialog
          key={brief.sessionId}
          brief={brief}
          open={open}
          editingDisabled={editingDisabled}
          onOpenChange={setOpen}
          onSave={onSave}
        />
      </>
    );
  }

  return (
    <>
      <section data-task-brief className="shrink-0 border-b border-[var(--border)]/60 bg-[var(--workspace)] px-5 py-2.5" aria-labelledby="task-brief-title">
        <div className="mx-auto flex max-w-[58rem] items-center gap-2.5">
          <span className="grid size-6 shrink-0 place-items-center rounded-[var(--radius-sm)] bg-[var(--brand-soft)] text-[var(--brand)]">
            <Target className="size-3.5" aria-hidden="true" />
          </span>
          <div className="flex min-w-0 flex-1 items-center gap-2.5">
            <h2 id="task-brief-title" className="shrink-0 text-xs font-medium text-[var(--muted-foreground)]">
              {t("taskBrief.title")}
            </h2>
            <p className="m-0 min-w-0 flex-1 truncate text-[0.8125rem] font-medium" title={brief.objective}>{brief.objective}</p>
            <div className="hidden shrink-0 items-center gap-2.5 text-xs tabular-nums text-[var(--muted-foreground)] lg:flex">
              <span className="inline-flex items-center gap-1">
                <ListChecks className="size-3" aria-hidden="true" />
                {t("taskBrief.criteriaCount", { count: brief.successCriteria.length })}
              </span>
              {brief.constraints.length > 0 && (
                <span>{t("taskBrief.constraintsCount", { count: brief.constraints.length })}</span>
              )}
            </div>
          </div>
          <Button
            variant="ghost"
            size="sm"
            disabled={editingDisabled}
            title={editingDisabled ? t("taskBrief.editAfterRun") : t("taskBrief.edit")}
            onClick={() => setOpen(true)}
          >
            <Pencil className="size-3.5" aria-hidden="true" />
            {t("taskBrief.edit")}
          </Button>
        </div>
      </section>
      <TaskBriefDialog
        key={brief.sessionId}
        brief={brief}
        open={open}
        editingDisabled={editingDisabled}
        onOpenChange={setOpen}
        onSave={onSave}
      />
    </>
  );
}

function TaskBriefDialog({
  brief,
  open,
  editingDisabled,
  onOpenChange,
  onSave,
}: {
  readonly brief: TaskBrief;
  readonly open: boolean;
  readonly editingDisabled: boolean;
  readonly onOpenChange: (open: boolean) => void;
  readonly onSave: (brief: TaskBrief) => Promise<boolean>;
}) {
  const { t } = useProductI18n();
  const [draft, setDraft] = useState(brief);
  const [saving, setSaving] = useState(false);
  const readOnly = editingDisabled || saving;
  useEffect(() => {
    if (open && !saving && draft.revision !== brief.revision) setDraft(brief);
  }, [brief, draft.revision, open, saving]);

  const save = async () => {
    if (draft.objective.trim().length === 0 || saving) return;
    setSaving(true);
    try {
      const normalized = {
        ...draft,
        objective: draft.objective.trim(),
        successCriteria: draft.successCriteria
          .map((item) => ({ ...item, text: item.text.trim() }))
          .filter((item) => item.text.length > 0),
        constraints: draft.constraints
          .map((item) => ({ ...item, text: item.text.trim() }))
          .filter((item) => item.text.length > 0),
      };
      if (await onSave(normalized)) onOpenChange(false);
    } finally {
      setSaving(false);
    }
  };

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      title={t(editingDisabled ? "taskBrief.dialogViewTitle" : "taskBrief.dialogTitle")}
      description={t(editingDisabled ? "taskBrief.dialogViewDescription" : "taskBrief.dialogDescription")}
      closeLabel={t("common.close")}
      icon={<Target className="size-4" aria-hidden="true" />}
    >
      <div data-task-brief-dialog className="space-y-5 p-4">
        <label className="block text-[0.75rem] font-medium">
          {t("taskBrief.objective")}
          <textarea
            className="mt-2 min-h-24 w-full resize-y rounded-[var(--radius)] border border-[var(--border)]/70 bg-[var(--background)] px-3 py-2 text-[0.875rem] leading-6 outline-none transition-colors focus:border-[var(--ring)] focus-visible:ring-2 focus-visible:ring-[var(--brand)]/15"
            maxLength={8_192}
            readOnly={readOnly}
            value={draft.objective}
            onChange={(event) => setDraft({ ...draft, objective: event.target.value })}
          />
        </label>
        <TaskBriefItemEditor
          title={t("taskBrief.successCriteria")}
          addLabel={t("taskBrief.addCriterion")}
          placeholder={t("taskBrief.criterionPlaceholder")}
          values={draft.successCriteria}
          allowEvidenceBinding
          readOnly={readOnly}
          onChange={(successCriteria) => setDraft({ ...draft, successCriteria })}
        />
        <TaskBriefItemEditor
          title={t("taskBrief.constraints")}
          addLabel={t("taskBrief.addConstraint")}
          placeholder={t("taskBrief.constraintPlaceholder")}
          values={draft.constraints}
          readOnly={readOnly}
          onChange={(constraints) => setDraft({ ...draft, constraints })}
        />
      </div>
      <footer className="flex justify-end gap-2 border-t border-[var(--border)]/60 p-4">
        <Button variant="ghost" onClick={() => onOpenChange(false)}>
          {t(editingDisabled ? "common.close" : "common.cancel")}
        </Button>
        {!editingDisabled && (
          <Button variant="primary" disabled={saving || draft.objective.trim().length === 0} onClick={() => void save()}>
            {saving ? t("taskBrief.saving") : t("taskBrief.save")}
          </Button>
        )}
      </footer>
    </Dialog>
  );
}

function TaskBriefItemEditor({
  title,
  addLabel,
  placeholder,
  values,
  allowEvidenceBinding = false,
  readOnly,
  onChange,
}: {
  readonly title: string;
  readonly addLabel: string;
  readonly placeholder: string;
  readonly values: TaskBrief["successCriteria"];
  readonly allowEvidenceBinding?: boolean;
  readonly readOnly: boolean;
  readonly onChange: (values: TaskBrief["successCriteria"]) => void;
}) {
  const { t } = useProductI18n();
  return (
    <fieldset>
      <div className="flex items-center justify-between gap-3">
        <legend className="text-[0.75rem] font-semibold">{title}</legend>
        {!readOnly && (
          <Button
            variant="ghost"
            size="sm"
            disabled={values.length >= 32}
            onClick={() => onChange([...values, newTaskBriefItem()])}
          >
            <Plus className="size-3.5" aria-hidden="true" />
            {addLabel}
          </Button>
        )}
      </div>
      <div className="mt-2 space-y-2">
        {values.length === 0 && <p className="text-[0.75rem] text-[var(--muted-foreground)]">{t("taskBrief.none")}</p>}
        {values.map((item, index) => (
          <div key={item.id} className="flex items-center gap-2">
            <span className="w-5 shrink-0 text-right text-xs tabular-nums text-[var(--muted-foreground)]">
              {index + 1}
            </span>
            <input
              className="h-9 min-w-0 flex-1 rounded-[var(--radius)] border border-[var(--border)]/70 bg-[var(--background)] px-3 text-[0.8125rem] outline-none transition-colors focus:border-[var(--ring)] focus-visible:ring-2 focus-visible:ring-[var(--brand)]/15"
              maxLength={1_024}
              placeholder={placeholder}
              readOnly={readOnly}
              value={item.text}
              onChange={(event) => onChange(values.map((candidate) => candidate.id === item.id
                ? { ...candidate, text: event.target.value }
                : candidate))}
            />
            {allowEvidenceBinding && (
              <label className="flex shrink-0 items-center gap-1.5 text-[0.6875rem] text-[var(--muted-foreground)]">
                <input
                  type="checkbox"
                  data-task-criterion-evidence-binding="current-verification"
                  checked={item.evidenceBinding === "CURRENT_VERIFICATION"}
                  disabled={readOnly}
                  onChange={(event) => onChange(values.map((candidate) => candidate.id === item.id
                    ? {
                        ...candidate,
                        evidenceBinding: event.target.checked ? "CURRENT_VERIFICATION" : "NONE",
                        evidenceStatus: "UNKNOWN",
                        evidenceReasonCode: event.target.checked
                          ? "criterion.run-evidence-missing"
                          : "criterion.unbound",
                        evidenceRunId: "",
                        evidenceOccurredAt: "",
                        evidenceCommandDigest: "",
                        evidenceWorkspaceDigest: "",
                      }
                    : candidate))}
                />
                {t("taskBrief.criterion.currentChecks")}
              </label>
            )}
            {!readOnly && (
              <Button
                variant="ghost"
                size="icon"
                aria-label={t("taskBrief.removeItem")}
                onClick={() => onChange(values.filter((candidate) => candidate.id !== item.id))}
              >
                <Trash2 className="size-3.5" aria-hidden="true" />
              </Button>
            )}
          </div>
        ))}
      </div>
    </fieldset>
  );
}

function newTaskBriefItem(): TaskBrief["successCriteria"][number] {
  return {
    id: `item:${secureRandomUuid()}`,
    text: "",
    evidenceBinding: "NONE",
    evidenceStatus: "UNKNOWN",
    evidenceReasonCode: "criterion.unbound",
    evidenceRunId: "",
    evidenceOccurredAt: "",
    evidenceCommandDigest: "",
    evidenceWorkspaceDigest: "",
  };
}
