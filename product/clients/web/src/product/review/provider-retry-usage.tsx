import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import { useProductI18n } from "@/product/i18n/product-i18n";

export function ProviderRetryUsage({
  usage,
}: {
  readonly usage: ProjectionSnapshot["usage"];
}) {
  const i18n = useProductI18n();
  const reasons = Array.from(new Set(usage.providerRetryFailureCodes.map((code) => {
    if (code.endsWith("_HTTP_429")) return i18n.t("review.usage.retryReason.rateLimit");
    if (code.endsWith("_CONNECT_FAILED") || code.endsWith("_CONNECT_TIMEOUT")) {
      return i18n.t("review.usage.retryReason.unavailable");
    }
    return i18n.t("review.usage.retryReason.transient");
  })));
  const reasonList = (reasons.length > 0
    ? reasons
    : [i18n.t("review.usage.retryReason.transient")])
    .join(i18n.locale === "zh-CN" ? "、" : ", ");
  return (
    <section
      className="mt-3 rounded-md bg-[var(--surface-subtle)] px-3 py-2 text-[0.65rem] leading-4"
      data-provider-retry-usage
      aria-label={i18n.t("review.usage.retries")}
    >
      <div className="flex flex-wrap items-baseline justify-between gap-x-3 gap-y-1">
        <h4 className="m-0 font-semibold">{i18n.t("review.usage.retries")}</h4>
        <span className="font-medium tabular-nums">
          {i18n.t("review.usage.retryValue", {
            started: usage.providerRetryAttempts,
            scheduled: usage.providerRetryScheduledAttempts,
          })}
        </span>
      </div>
      <p className="mb-0 mt-1 text-[var(--muted-foreground)]">
        {i18n.t("review.usage.retryDetail", {
          delay: new Intl.NumberFormat(i18n.locale).format(BigInt(usage.providerRetryBackoffMillis)),
          reasons: reasonList,
        })}
      </p>
    </section>
  );
}
