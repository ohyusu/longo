import { Trash2 } from "lucide-react";
import { useState } from "react";
import { ConfirmationDialog } from "@/foundation/ui/confirmation-dialog";
import { useProductI18n } from "@/product/i18n/product-i18n";

export function SessionDeleteDialog({
  sessionId,
  title,
  removesWorktree,
  onOpenChange,
  onDelete,
}: {
  readonly sessionId: string;
  readonly title: string;
  readonly removesWorktree: boolean;
  readonly onOpenChange: (open: boolean) => void;
  readonly onDelete: (sessionId: string) => Promise<boolean>;
}) {
  const { t } = useProductI18n();
  const [busy, setBusy] = useState(false);
  return (
    <ConfirmationDialog
      open
      onOpenChange={(open) => !busy && onOpenChange(open)}
      title={t("session.delete.title", { title: title || t("session.untitled") })}
      description={t(removesWorktree
        ? "session.delete.worktreeDescription"
        : "session.delete.localDescription")}
      closeLabel={t("common.close")}
      cancelLabel={t("common.cancel")}
      confirmLabel={t(busy ? "session.delete.deleting" : "session.delete.confirm")}
      busy={busy}
      destructive
      icon={<Trash2 aria-hidden="true" className="size-5" />}
      onConfirm={() => {
        setBusy(true);
        void (async () => {
          try {
            if (await onDelete(sessionId)) {
              onOpenChange(false);
              return;
            }
          } catch {
            // The owning action presents the authoritative failure notice. The
            // dialog only restores retryability and never assumes deletion.
          }
          setBusy(false);
        })();
      }}
    />
  );
}
