import { Check, Copy, TriangleAlert } from "lucide-react";
import { useCallback, useEffect, useRef, useState } from "react";
import { cx } from "@/foundation/ui/cx";
import { useProductI18n } from "@/product/i18n/product-i18n";
import { boundedTechnicalEvidence } from "./technical-evidence";

/**
 * Keeps diagnostic text out of ordinary product surfaces while still giving
 * support one explicit, user-initiated way to obtain the bounded evidence.
 */
export function DiagnosticCopyAction({
  evidence,
  className,
}: {
  readonly evidence: string;
  readonly className?: string;
}) {
  const { t } = useProductI18n();
  const [state, setState] = useState<"idle" | "copied" | "failed">("idle");
  const resetTimer = useRef<number | undefined>(undefined);
  const safeEvidence = boundedTechnicalEvidence(evidence);
  useEffect(() => () => window.clearTimeout(resetTimer.current), []);
  const copy = useCallback(async () => {
    window.clearTimeout(resetTimer.current);
    try {
      if (navigator.clipboard?.writeText === undefined) throw new Error("Clipboard unavailable");
      await navigator.clipboard.writeText(safeEvidence);
      setState("copied");
    } catch {
      setState("failed");
    }
    resetTimer.current = window.setTimeout(() => setState("idle"), 2_000);
  }, [safeEvidence]);
  if (safeEvidence.length === 0) return null;
  const label = t(state === "copied"
    ? "diagnostic.copied"
    : state === "failed" ? "diagnostic.copyFailed" : "diagnostic.copy");
  const Icon = state === "copied" ? Check : state === "failed" ? TriangleAlert : Copy;
  return (
    <button
      type="button"
      className={cx(
        "inline-flex min-h-7 items-center gap-1.5 rounded-md px-1.5 text-xs text-[var(--muted-foreground)] outline-none hover:bg-[var(--accent)] hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55",
        state === "copied" && "text-[var(--success)]",
        state === "failed" && "text-[var(--danger)]",
        className,
      )}
      aria-label={label}
      title={label}
      data-diagnostic-copy={state}
      onClick={() => void copy()}
    >
      <Icon className="size-3.5" aria-hidden="true" />
      <span>{label}</span>
    </button>
  );
}
