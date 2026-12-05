import type { ReactNode } from "react";
import { cx } from "./cx";

export interface SelectOption<Value extends string> {
  readonly value: Value;
  readonly label: string;
  readonly description?: string;
  readonly metadata?: string;
  readonly group?: string;
}

export interface SelectMenuProps<Value extends string> {
  readonly value: Value;
  readonly options: readonly SelectOption<Value>[];
  readonly ariaLabel: string;
  readonly title?: string;
  readonly leadingIcon?: ReactNode;
  readonly composerModel?: boolean;
  readonly tone?: "default" | "warning";
  readonly disabled?: boolean;
  readonly onValueChange: (value: Value) => void;
}

export function selectTriggerClass(tone: SelectMenuProps<string>["tone"]): string {
  return cx(
    "inline-flex h-7 items-center gap-1 rounded-[var(--radius-sm)] border px-2 text-xs font-medium outline-none transition-colors duration-150 focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55 disabled:cursor-wait disabled:opacity-60",
    tone === "warning"
      ? "border-[var(--warning)]/35 bg-[var(--warning)]/8 text-[var(--warning)] hover:bg-[var(--warning)]/12"
      : "border-[var(--border)]/70 bg-[var(--surface-raised)] text-[var(--muted-foreground)] hover:border-[var(--border-strong)] hover:bg-[var(--accent)] hover:text-[var(--foreground)]",
  );
}
