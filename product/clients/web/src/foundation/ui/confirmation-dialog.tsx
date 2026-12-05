import type { ReactNode } from "react";
import { Button } from "./button";
import { Dialog } from "./dialog";

/** Source-owned, accessible replacement for browser-native confirm prompts. */
export function ConfirmationDialog({
  open,
  onOpenChange,
  title,
  description,
  closeLabel,
  cancelLabel,
  confirmLabel,
  busy = false,
  destructive = false,
  icon,
  onConfirm,
}: {
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
  readonly title: string;
  readonly description: string;
  readonly closeLabel: string;
  readonly cancelLabel: string;
  readonly confirmLabel: string;
  readonly busy?: boolean;
  readonly destructive?: boolean;
  readonly icon?: ReactNode;
  readonly onConfirm: () => void;
}) {
  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      title={title}
      description={description}
      closeLabel={closeLabel}
      icon={icon}
    >
      <div className="flex justify-end gap-2 border-t border-[var(--border)]/60 p-4">
        <Button variant="ghost" disabled={busy} onClick={() => onOpenChange(false)}>
          {cancelLabel}
        </Button>
        <Button
          variant={destructive ? "danger" : "primary"}
          disabled={busy}
          onClick={onConfirm}
        >
          {confirmLabel}
        </Button>
      </div>
    </Dialog>
  );
}
