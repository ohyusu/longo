import { Menu as BaseMenu } from "@base-ui/react/menu";
import { Check, ChevronDown } from "lucide-react";
import type { ReactNode } from "react";

export interface ActionMenuOption {
  readonly id: string;
  readonly label: string;
  readonly description?: string;
  readonly selected?: boolean;
  readonly disabled?: boolean;
  readonly onSelect: () => void;
}

export function ActionMenu({
  label,
  ariaLabel,
  disabled = false,
  options,
  icon,
  side = "top",
}: {
  readonly label: string;
  readonly ariaLabel: string;
  readonly disabled?: boolean;
  readonly options: readonly ActionMenuOption[];
  readonly icon?: ReactNode;
  readonly side?: "top" | "bottom";
}) {
  if (options.length === 0) return null;
  return (
    <BaseMenu.Root disabled={disabled}>
      <BaseMenu.Trigger
        className={icon === undefined
          ? "inline-flex h-7 shrink-0 items-center justify-center gap-1 whitespace-nowrap rounded-[var(--radius)] border border-[var(--border)]/70 bg-[var(--surface-raised)] px-2.5 text-[0.8125rem] font-medium text-[var(--foreground)] outline-none transition-colors duration-150 hover:border-[var(--border-strong)] hover:bg-[var(--accent)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55 focus-visible:ring-offset-2 focus-visible:ring-offset-[var(--background)] disabled:pointer-events-none disabled:opacity-45"
          : "inline-grid size-7 shrink-0 place-items-center rounded-[var(--radius-sm)] text-[var(--muted-foreground)] outline-none transition-colors duration-150 hover:bg-[var(--accent)] hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55 disabled:pointer-events-none disabled:opacity-45"}
        aria-label={ariaLabel}
        title={ariaLabel}
      >
        {icon ?? (
          <>
            {label}
            <ChevronDown aria-hidden="true" className="size-3" />
          </>
        )}
      </BaseMenu.Trigger>
      <BaseMenu.Portal>
        <ActionMenuPopup side={side} options={options} />
      </BaseMenu.Portal>
    </BaseMenu.Root>
  );
}

// The portal mounts its contents only while the menu is open.
function ActionMenuPopup({ side, options }: {
  readonly side: "top" | "bottom";
  readonly options: readonly ActionMenuOption[];
}) {
  return (
    <BaseMenu.Positioner side={side} align="end" sideOffset={6} collisionPadding={12} className="z-50 outline-none">
      <BaseMenu.Popup className="w-[min(22rem,calc(100vw-1.5rem))] origin-[var(--transform-origin)] rounded-[var(--radius-lg)] border border-[var(--border)]/70 bg-[var(--popover)] p-1 text-[var(--popover-foreground)] shadow-[var(--shadow-3)] outline-none">
        {options.map((option) => (
          <BaseMenu.Item
            key={option.id}
            className="cursor-default rounded-[var(--radius-sm)] px-2.5 py-2 outline-none transition-colors data-[disabled]:pointer-events-none data-[disabled]:opacity-45 data-[highlighted]:bg-[var(--accent)]"
            disabled={option.disabled}
            label={option.label}
            onClick={option.onSelect}
            aria-current={option.selected ? "true" : undefined}
          >
            <span className="flex items-start gap-2">
              <span className="min-w-0 flex-1">
                <span className="block text-[0.8125rem] font-medium">{option.label}</span>
                {option.description !== undefined && (
                  <span className="mt-0.5 block text-xs leading-4 text-[var(--muted-foreground)]">
                    {option.description}
                  </span>
                )}
              </span>
              {option.selected && <Check aria-hidden="true" className="mt-0.5 size-3.5 shrink-0 text-[var(--brand)]" />}
            </span>
          </BaseMenu.Item>
        ))}
      </BaseMenu.Popup>
    </BaseMenu.Positioner>
  );
}
