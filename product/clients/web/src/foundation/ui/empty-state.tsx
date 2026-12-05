import type { ReactNode } from "react";
import { cx } from "./cx";

export function EmptyState({
  icon,
  title,
  description,
  compact = false,
  className,
}: {
  readonly icon: ReactNode;
  readonly title: string;
  readonly description: string;
  readonly compact?: boolean;
  readonly className?: string;
}) {
  return (
    <div
      className={cx(
        "flex flex-col items-center justify-center px-6 text-center",
        compact ? "min-h-36 py-6" : "min-h-64 py-10",
        className,
      )}
      data-empty-state
    >
      <div className="grid size-10 place-items-center rounded-[var(--radius-lg)] border border-[var(--border)]/70 bg-[var(--card)] text-[var(--brand)] shadow-[var(--shadow-1)] [&>svg]:size-4.5">
        {icon}
      </div>
      <p className="mb-0 mt-3 text-[0.9375rem] font-semibold tracking-[-0.01em]">{title}</p>
      <p className="mb-0 mt-1.5 max-w-[19rem] text-[0.8125rem] leading-5 text-[var(--muted-foreground)]">
        {description}
      </p>
    </div>
  );
}
