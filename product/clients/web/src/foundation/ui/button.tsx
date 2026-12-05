import { Button as BaseButton } from "@base-ui/react/button";
import type { ComponentProps } from "react";
import { cx } from "./cx";

export interface ButtonProps extends ComponentProps<typeof BaseButton> {
  readonly variant?: "primary" | "secondary" | "ghost" | "danger";
  readonly size?: "sm" | "md" | "icon";
}

export function Button({
  className,
  variant = "secondary",
  size = "md",
  ...props
}: ButtonProps) {
  return (
    <BaseButton
      className={cx(
        "inline-flex shrink-0 items-center justify-center gap-2 whitespace-nowrap rounded-[var(--radius)] border text-sm font-medium outline-none transition-[background-color,border-color,color,box-shadow,opacity,transform] duration-150",
        "focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55 focus-visible:ring-offset-1 focus-visible:ring-offset-[var(--background)] active:translate-y-px",
        "disabled:pointer-events-none disabled:opacity-45",
        variant === "primary" && "border-transparent bg-[var(--primary)] text-[var(--primary-foreground)] shadow-[var(--shadow-1)] hover:brightness-[1.07] active:brightness-[0.94]",
        variant === "secondary" && "border-[var(--border)]/70 bg-[var(--surface-raised)] text-[var(--foreground)] shadow-[var(--shadow-1)] hover:border-[var(--border-strong)] hover:bg-[var(--accent)]",
        variant === "ghost" && "border-transparent bg-transparent text-[var(--muted-foreground)] hover:bg-[var(--accent)] hover:text-[var(--foreground)]",
        variant === "danger" && "border-transparent bg-[var(--danger)] text-white shadow-[var(--shadow-1)] hover:brightness-110",
        size === "sm" && "h-7 px-2.5 text-xs",
        size === "md" && "h-9 px-3.5",
        size === "icon" && "size-8 p-0",
        typeof className === "string" ? className : undefined,
      )}
      {...props}
    />
  );
}
