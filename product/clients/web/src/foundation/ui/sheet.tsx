import { Dialog as BaseDialog } from "@base-ui/react/dialog";
import { X } from "lucide-react";
import type { CSSProperties, ReactNode } from "react";
import { cx } from "./cx";

export function Sheet({
  open,
  onOpenChange,
  side,
  title,
  description,
  closeLabel,
  width = "min(92vw, 24rem)",
  children,
}: {
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
  readonly side: "left" | "right";
  readonly title: string;
  readonly description: string;
  readonly closeLabel: string;
  readonly width?: string;
  readonly children: ReactNode;
}) {
  return (
    <BaseDialog.Root open={open} onOpenChange={onOpenChange}>
      <BaseDialog.Portal>
        <BaseDialog.Backdrop className="fixed inset-0 z-40 bg-black/40 backdrop-blur-sm" />
        <BaseDialog.Viewport className="fixed inset-0 z-50">
          <BaseDialog.Popup
            className={cx(
              "absolute inset-y-0 flex flex-col overflow-hidden border-[var(--border)]/70 bg-[var(--popover)] text-[var(--popover-foreground)] shadow-[var(--shadow-3)] outline-none",
              side === "left" ? "left-0 border-y-0 border-l-0" : "right-0 border-y-0 border-r-0",
            )}
            style={{ width } as CSSProperties}
          >
            <div className="flex h-12 shrink-0 items-center gap-3 border-b border-[var(--border)]/60 px-3">
              <span className="min-w-0 flex-1">
                <BaseDialog.Title className="block truncate text-[0.9375rem] font-semibold tracking-[-0.01em]">{title}</BaseDialog.Title>
                <BaseDialog.Description className="sr-only">{description}</BaseDialog.Description>
              </span>
              <BaseDialog.Close
                className="grid size-8 place-items-center rounded-[var(--radius-sm)] text-[var(--muted-foreground)] outline-none transition-colors hover:bg-[var(--accent)] hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]"
                aria-label={closeLabel}
              >
                <X aria-hidden="true" className="size-4" />
              </BaseDialog.Close>
            </div>
            <div className="flex min-h-0 flex-1">{children}</div>
          </BaseDialog.Popup>
        </BaseDialog.Viewport>
      </BaseDialog.Portal>
    </BaseDialog.Root>
  );
}
