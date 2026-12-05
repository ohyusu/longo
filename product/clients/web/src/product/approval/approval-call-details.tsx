import { ChevronDown, Fingerprint } from "lucide-react";
import { useState, type ReactNode } from "react";
import { governedEffectLabel, useProductI18n } from "@/product/i18n/product-i18n";

export function ApprovalCallDetails({
  toolName,
  command,
  argumentsSha256,
  effect,
  expiresAt,
  children,
}: {
  readonly toolName: string;
  readonly command: string;
  readonly argumentsSha256: string;
  readonly effect: string;
  readonly expiresAt: string;
  readonly children?: ReactNode;
}) {
  const i18n = useProductI18n();
  const [open, setOpen] = useState(false);
  return (
    <details
      className="group text-xs text-[var(--muted-foreground)]"
      open={open}
      onToggle={(event) => setOpen(event.currentTarget.open)}
    >
      <summary className="flex w-fit cursor-pointer list-none items-center gap-1.5 rounded-md px-1 py-1 outline-none hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]">
        <ChevronDown aria-hidden="true" className="size-3 transition-transform group-open:rotate-180" />
        {command.length > 0 ? i18n.t("approval.details.full") : i18n.t("approval.details.fingerprint")}
      </summary>
      {open && <div className="mt-1.5 rounded-lg border bg-black/20 p-2.5">
        {command.length > 0 ? (
          <code className="block max-h-40 overflow-auto whitespace-pre-wrap break-all font-mono text-[0.7rem] leading-5 text-[var(--foreground)]">
            {command}
          </code>
        ) : (
          <p className="m-0 text-xs leading-5">
            {i18n.t("approval.details.outsideWindow")}
          </p>
        )}
        <div className="mt-2 flex flex-wrap items-center gap-x-3 gap-y-1 border-t pt-2 text-xs">
          <span>
            {i18n.t("approval.details.toolIdentity")} <code className="font-mono text-[var(--foreground)]">{toolName}</code>
          </span>
          <span className="flex items-center gap-1">
            <Fingerprint aria-hidden="true" className="size-3" />
            SHA-256 {argumentsSha256.slice(0, 12)}…
          </span>
          <span>{governedEffectLabel(i18n, effect)}</span>
          <span>{formatExpiry(expiresAt, i18n)}</span>
        </div>
        {children !== undefined && (
          <div className="mt-2 border-t pt-2" data-approval-settlement-evidence>
            {children}
          </div>
        )}
      </div>}
    </details>
  );
}

/**
 * A settled approval is evidence, not another copy of the Tool call.
 * Keep the exact arguments in the pending decision surface where a person
 * needs them to make an informed choice; after settlement expose only the
 * stable identity and decision receipt. This also prevents large patches or
 * full file contents from entering the Timeline DOM.
 */
export function ApprovalSettlementDetails({
  toolName,
  argumentsSha256,
  effect,
  children,
}: {
  readonly toolName: string;
  readonly argumentsSha256: string;
  readonly effect: string;
  readonly children?: ReactNode;
}) {
  const i18n = useProductI18n();
  return (
    <details className="group text-xs text-[var(--muted-foreground)]">
      <summary className="flex w-fit cursor-pointer list-none items-center gap-1.5 rounded-md py-1 outline-none hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]">
        <ChevronDown aria-hidden="true" className="size-3 transition-transform group-open:rotate-180" />
        {i18n.t("approval.details.authorizationRecord")}
      </summary>
      <div className="mt-1.5 rounded-[var(--radius)] border border-[var(--border)]/60 bg-[var(--muted)]/35 p-2.5">
        <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-[0.6875rem]">
          <span>
            {i18n.t("approval.details.toolIdentity")} <code className="font-mono text-[var(--foreground)]">{toolName}</code>
          </span>
          <span className="flex items-center gap-1">
            <Fingerprint aria-hidden="true" className="size-3" />
            {i18n.t("approval.details.callIdentity")} {argumentsSha256.slice(0, 12)}…
          </span>
          <span>{governedEffectLabel(i18n, effect)}</span>
        </div>
        {children !== undefined && (
          <div className="mt-2 border-t border-[var(--border)]/60 pt-2" data-approval-settlement-evidence>
            {children}
          </div>
        )}
      </div>
    </details>
  );
}

function formatExpiry(value: string, i18n: ReturnType<typeof useProductI18n>): string {
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return i18n.t("approval.expiryAuthority");
  return i18n.t("approval.expires", { time: new Intl.DateTimeFormat(i18n.locale, {
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
  }).format(date) });
}
