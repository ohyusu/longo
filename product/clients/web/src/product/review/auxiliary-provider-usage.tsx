import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import { useProductI18n } from "@/product/i18n/product-i18n";
import { productModelLabel } from "@/product/model/model-profile-presentation";

export function AuxiliaryProviderUsage({
  usage,
}: {
  readonly usage: ProjectionSnapshot["usage"]["auxiliaryProviderUsage"];
}) {
  const { locale, t } = useProductI18n();
  const formatter = new Intl.NumberFormat(locale);
  return (
    <div className="mt-3 border-t border-[var(--border)]/60 pt-3" data-auxiliary-provider-usage>
      <h4 className="m-0 text-[0.68rem] font-semibold">{t("review.usage.auxiliaryTitle")}</h4>
      <p className="mb-0 mt-1 text-[0.65rem] leading-4 text-[var(--muted-foreground)]">
        {t("review.usage.auxiliaryDescription")}
      </p>
      <ul className="mb-0 mt-2 grid list-none gap-2 p-0">
        {usage.map((entry) => {
          const input = entry.inputTokensReported ? formatter.format(BigInt(entry.inputTokens)) : "—";
          const output = entry.outputTokensReported ? formatter.format(BigInt(entry.outputTokens)) : "—";
          const cost = entry.estimatedCostComplete
            ? t("review.usage.estimatedCostValue", {
                currency: entry.estimatedCostCurrency ?? "",
                cost: entry.estimatedCost ?? "",
              })
            : t("review.usage.unreported");
          return (
            <li
              key={entry.purpose}
              className="rounded-md border border-[var(--border)]/65 bg-[var(--surface-raised)] px-3 py-2"
            >
              <div className="flex flex-wrap items-center gap-x-2 gap-y-1 text-[0.68rem]">
                <span className="font-semibold">{t("review.usage.auxiliary.sessionTitle")}</span>
                {entry.modelId.length > 0 && (
                  <span className="text-[var(--muted-foreground)]">{productModelLabel(entry.modelId)}</span>
                )}
                <span className={entry.status === "SETTLED"
                  ? "text-[var(--success)]"
                  : entry.status === "IN_FLIGHT" || entry.status === "QUEUED"
                    ? "text-[var(--primary)]"
                    : "text-[var(--warning)]"}
                >
                  {t(`review.usage.auxiliary.status.${entry.status}`)}
                </span>
              </div>
              <p className="mb-0 mt-1 text-[0.65rem] tabular-nums text-[var(--muted-foreground)]">
                {t("review.usage.auxiliaryFacts", { input, output, cost })}
              </p>
            </li>
          );
        })}
      </ul>
    </div>
  );
}
