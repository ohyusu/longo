import { PencilLine } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import { Button } from "@/foundation/ui/button";
import { Dialog } from "@/foundation/ui/dialog";
import { useProductI18n } from "@/product/i18n/product-i18n";

export function SessionRenameDialog({
  open,
  title,
  onOpenChange,
  onRename,
}: {
  readonly open: boolean;
  readonly title: string;
  readonly onOpenChange: (open: boolean) => void;
  readonly onRename: (title: string) => Promise<boolean>;
}) {
  const { t } = useProductI18n();
  const [draft, setDraft] = useState(title);
  const [submitting, setSubmitting] = useState(false);
  const [failed, setFailed] = useState(false);
  const input = useRef<HTMLInputElement>(null);

  useEffect(() => {
    if (!open) return;
    setDraft(title);
    setFailed(false);
  }, [open, title]);

  const normalized = draft.replace(/\s+/gu, " ").trim();
  const submit = async () => {
    if (normalized.length === 0 || normalized.length > 160 || submitting) return;
    setSubmitting(true);
    setFailed(false);
    try {
      const renamed = await onRename(normalized);
      if (renamed) onOpenChange(false);
      else setFailed(true);
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <Dialog
      open={open}
      onOpenChange={(next) => !submitting && onOpenChange(next)}
      title={t("session.rename.title")}
      description={t("session.rename.description")}
      closeLabel={t("common.close")}
      icon={<PencilLine aria-hidden="true" className="size-4" />}
      initialFocus={input}
    >
      <form
        className="space-y-4 p-4"
        onSubmit={(event) => {
          event.preventDefault();
          void submit();
        }}
      >
        <label className="block space-y-1.5">
          <span className="text-xs font-medium">{t("session.rename.label")}</span>
          <input
            ref={input}
            value={draft}
            maxLength={160}
            disabled={submitting}
            onChange={(event) => {
              setDraft(event.target.value);
              setFailed(false);
            }}
            onFocus={(event) => event.currentTarget.select()}
            aria-invalid={failed || undefined}
            aria-describedby={failed ? "session-rename-error" : undefined}
            className="h-9 w-full rounded-md border bg-[var(--input)] px-3 text-sm outline-none focus:ring-2 focus:ring-[var(--ring)] disabled:opacity-60"
          />
        </label>
        {failed && (
          <p id="session-rename-error" role="alert" className="text-xs text-[var(--danger)]">
            {t("session.rename.failed")}
          </p>
        )}
        <div className="flex justify-end gap-2">
          <Button type="button" variant="ghost" disabled={submitting} onClick={() => onOpenChange(false)}>
            {t("common.cancel")}
          </Button>
          <Button type="submit" disabled={normalized.length === 0 || normalized.length > 160 || submitting}>
            {submitting ? t("session.rename.saving") : t("session.rename.save")}
          </Button>
        </div>
      </form>
    </Dialog>
  );
}
