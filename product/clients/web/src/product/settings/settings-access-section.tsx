import { useSettingsI18n } from "@/product/i18n/settings-surface-i18n";
import type { ApprovalGrantSummary } from "@ohyusu/longo-app-client/client";
import { ShieldCheck, Trash2 } from "lucide-react";
import { Button } from "@/foundation/ui/button";
import { type ProductI18n } from "@/product/i18n/product-i18n";

export function SettingsAccessSection({
  grants,
  grantStatus,
  revokingGrant,
  onRevoke,
  onRetry,
}: {
  readonly grants?: readonly ApprovalGrantSummary[] | null;
  readonly grantStatus: string;
  readonly revokingGrant?: string;
  readonly onRevoke: (scopeId: string) => Promise<void>;
  readonly onRetry: () => void;
}) {
  const i18n = useSettingsI18n();
  const { t } = i18n;
  return (
    <section aria-labelledby="approval-grants-title">
      <h2 id="approval-grants-title" className="mb-4 flex items-center gap-2 text-sm font-semibold">
        <ShieldCheck className="size-3.5 text-[var(--primary)]" /> {t("settings.grants")}
      </h2>
      <p className="mb-3 mt-0 text-xs leading-5 text-[var(--muted-foreground)]">
        {t("settings.grantsDescription")}
      </p>
      {grants === undefined ? (
        <div className="rounded-lg border bg-[var(--card)] p-3 text-xs text-[var(--muted-foreground)]">
          {t("settings.grantsLoading")}
        </div>
      ) : grants === null ? (
        <div className="rounded-lg border border-[var(--warning)]/35 bg-[var(--warning)]/5 p-3 text-xs" role="alert">
          <p className="m-0 leading-5">{grantStatus}</p>
          <Button className="mt-3" size="sm" variant="secondary" disabled={revokingGrant !== undefined} onClick={onRetry}>
            {t("settings.grantsRetry")}
          </Button>
        </div>
      ) : grants.length === 0 ? (
        <div className="rounded-lg border border-dashed p-3 text-xs text-[var(--muted-foreground)]">
          {t("settings.grantsEmpty")}
        </div>
      ) : (
        <div className="grid gap-2">
          {grants.map((grant) => (
            <div key={grant.scopeId} className="flex items-start gap-3 rounded-lg border bg-[var(--card)] p-3">
              <ShieldCheck className="mt-0.5 size-3.5 shrink-0 text-[var(--success)]" />
              <div className="min-w-0 flex-1">
                <p className="m-0 truncate text-xs font-medium">{grantDisplayLabel(grant, t)}</p>
                <p className="mb-0 mt-1 text-xs text-[var(--muted-foreground)]">
                  {grantLifetimeLabel(grant.lifetime, t)} · {grantKindLabel(grant.kind, t)} · {grantActorLabel(grant.actor, t)} · {formatGrantTime(grant.grantedAt, i18n)}
                </p>
                <details className="mt-1 text-[0.65rem] text-[var(--muted-foreground)]">
                  <summary className="w-fit cursor-pointer rounded outline-none hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)]">
                    {t("settings.showTechnicalId")}
                  </summary>
                  <code className="mt-1 block break-all font-mono text-[0.6rem]">{grant.scopeId}</code>
                </details>
              </div>
              <Button
                variant="ghost"
                size="sm"
                disabled={revokingGrant !== undefined}
                onClick={() => void onRevoke(grant.scopeId)}
              >
                <Trash2 className="size-3.5" />
                {revokingGrant === grant.scopeId ? t("settings.revoking") : t("settings.revoke")}
              </Button>
            </div>
          ))}
        </div>
      )}
      {grants !== null && <p className="mb-0 mt-3 text-xs text-[var(--muted-foreground)]" role="status">{grantStatus}</p>}
    </section>
  );
}

function grantLifetimeLabel(value: ApprovalGrantSummary["lifetime"], t: ProductI18n["t"]): string {
  return value === "PROJECT" ? t("settings.grant.project") : t("settings.grant.session");
}

function grantDisplayLabel(grant: ApprovalGrantSummary, t: ProductI18n["t"]): string {
  return grant.kind === "TOOL" ? t("settings.grant.toolAccess") : t("settings.grant.exactAccess");
}

function grantKindLabel(value: ApprovalGrantSummary["kind"], t: ProductI18n["t"]): string {
  return value === "TOOL" ? t("settings.grant.tool") : t("settings.grant.exact");
}

function grantActorLabel(value: string, t: ProductI18n["t"]): string {
  return value === "local-user" ? t("settings.currentUser") : value;
}

function formatGrantTime(value: string, i18n: ProductI18n): string {
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return i18n.t("settings.authorityTime");
  return new Intl.DateTimeFormat(i18n.locale, {
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
  }).format(date);
}
