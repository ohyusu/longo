import { Tabs as BaseTabs } from "@base-ui/react/tabs";
import type { ReactNode } from "react";

export interface TabDefinition {
  readonly value: string;
  readonly label: string;
  readonly badge?: number;
  readonly status?: "positive" | "warning" | "danger";
  readonly statusLabel?: string;
  readonly content: ReactNode;
}

export function Tabs({
  tabs,
  value,
  onValueChange,
  ariaLabel,
  variant = "primary",
  panelOverflow = "auto",
}: {
  readonly tabs: readonly TabDefinition[];
  readonly value: string;
  readonly onValueChange: (value: string) => void;
  readonly ariaLabel: string;
  readonly variant?: "primary" | "secondary";
  readonly panelOverflow?: "auto" | "hidden";
}) {
  const secondary = variant === "secondary";
  return (
    <BaseTabs.Root value={value} onValueChange={onValueChange} className="flex min-h-0 flex-1 flex-col">
      <BaseTabs.List
        aria-label={ariaLabel}
        className={secondary
          ? "flex h-11 shrink-0 items-center gap-1 overflow-x-auto border-b border-[var(--border)]/60 bg-[var(--card)]/35 px-4 [scrollbar-width:none] [&::-webkit-scrollbar]:hidden"
          : "relative mt-2 flex h-11 shrink-0 items-end gap-3 overflow-x-auto border-b border-[var(--border)]/60 px-5 [scrollbar-width:none] [&::-webkit-scrollbar]:hidden"}
      >
        {tabs.map((tab) => (
          <BaseTabs.Tab
            key={tab.value}
            value={tab.value}
            data-tab-value={tab.value}
            aria-label={tab.statusLabel === undefined
              ? tab.label
              : `${tab.label} · ${tab.statusLabel}`}
            className={secondary
              ? "h-7 rounded-[var(--radius-sm)] px-2.5 text-[0.8125rem] font-medium text-[var(--muted-foreground)] outline-none transition-colors duration-150 hover:bg-[var(--accent)]/55 hover:text-[var(--foreground)] data-[active]:bg-[var(--accent)] data-[active]:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55"
              : "relative z-10 h-10 px-1.5 text-[0.8125rem] font-medium text-[var(--muted-foreground)] outline-none transition-colors duration-150 hover:text-[var(--foreground)] data-[active]:font-semibold data-[active]:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55"}
          >
            <span className="inline-flex items-center gap-1.5 whitespace-nowrap">
              {tab.status !== undefined && (
                <span
                  aria-hidden="true"
                  className={`size-1.5 rounded-full ${tabStatusTone(tab.status)}`}
                  data-tab-status={tab.status}
                />
              )}
              {tab.label}
              {tab.badge !== undefined && tab.badge > 0 && (
                <span className="rounded-full bg-[var(--brand-soft)] px-1.5 py-0.5 text-[0.625rem] font-semibold tabular-nums text-[var(--brand)]">
                  {tab.badge}
                </span>
              )}
            </span>
          </BaseTabs.Tab>
        ))}
        {!secondary && (
          <BaseTabs.Indicator className="absolute bottom-0 h-0.5 rounded-full bg-[var(--brand)] transition-all duration-150" />
        )}
      </BaseTabs.List>
      {tabs.map((tab) => (
        <BaseTabs.Panel
          key={tab.value}
          value={tab.value}
          data-tab-panel-value={tab.value}
          className={`min-h-0 flex-1 outline-none ${panelOverflow === "hidden" ? "overflow-hidden" : "overflow-auto"}`}
        >
          {tab.content}
        </BaseTabs.Panel>
      ))}
    </BaseTabs.Root>
  );
}

function tabStatusTone(status: NonNullable<TabDefinition["status"]>): string {
  if (status === "positive") return "bg-[var(--success)]";
  if (status === "danger") return "bg-[var(--danger)]";
  return "bg-[var(--warning)]";
}
