import { Dialog as BaseDialog } from "@base-ui/react/dialog";
import { X } from "lucide-react";
import type { ReactNode, RefObject } from "react";

export function Dialog({
  open,
  onOpenChange,
  title,
  description,
  closeLabel,
  icon,
  initialFocus,
  size = "default",
  children,
}: {
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
  readonly title: string;
  readonly description: string;
  readonly closeLabel: string;
  readonly icon?: ReactNode;
  readonly initialFocus?: RefObject<HTMLElement | null>;
  readonly size?: "default" | "wide";
  readonly children: ReactNode;
}) {
  return (
    <BaseDialog.Root open={open} modal="trap-focus" onOpenChange={onOpenChange}>
      <BaseDialog.Portal>
        <BaseDialog.Backdrop className="fixed inset-0 z-40 bg-black/55 backdrop-blur-sm" />
        <BaseDialog.Viewport className="fixed inset-0 z-50 grid place-items-center overflow-y-auto p-4">
          <BaseDialog.Popup
            initialFocus={initialFocus}
            finalFocus={(closeType) => closeType === "keyboard"}
            className={`flex max-h-[calc(100dvh-2rem)] w-full flex-col overflow-hidden rounded-[var(--radius-xl)] border border-[var(--border)]/70 bg-[var(--popover)] text-[var(--popover-foreground)] shadow-[var(--shadow-3)] outline-none ${size === "wide" ? "max-w-[52rem]" : "max-w-[38rem]"}`}
          >
            <div className="flex shrink-0 items-start gap-3 border-b border-[var(--border)]/60 p-4">
              {icon !== undefined && (
                <div className="grid size-9 shrink-0 place-items-center rounded-[var(--radius)] bg-[var(--brand-soft)] text-[var(--brand)]">
                  {icon}
                </div>
              )}
              <div className="min-w-0 flex-1">
                <BaseDialog.Title className="text-[0.9375rem] font-semibold tracking-[-0.01em]">{title}</BaseDialog.Title>
                <BaseDialog.Description className="mt-1 text-[0.8125rem] leading-5 text-[var(--muted-foreground)]">
                  {description}
                </BaseDialog.Description>
              </div>
              <BaseDialog.Close
                className="grid size-8 shrink-0 place-items-center rounded-[var(--radius-sm)] text-[var(--muted-foreground)] transition-colors hover:bg-[var(--accent)] hover:text-[var(--foreground)]"
                aria-label={closeLabel}
              >
                <X className="size-4" />
              </BaseDialog.Close>
            </div>
            <div className="min-h-0 overflow-y-auto" data-dialog-scroll>
              {children}
            </div>
          </BaseDialog.Popup>
        </BaseDialog.Viewport>
      </BaseDialog.Portal>
    </BaseDialog.Root>
  );
}
