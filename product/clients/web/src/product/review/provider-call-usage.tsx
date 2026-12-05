import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import { useProductI18n, type ProductI18n } from "@/product/i18n/product-i18n";
import { productModelLabel } from "@/product/model/model-profile-presentation";

export function ProviderCallUsage({
  usage,
}: {
  readonly usage: ProjectionSnapshot["usage"];
}) {
  const { locale, t } = useProductI18n();
  const formatter = new Intl.NumberFormat(locale);
  return (
    <div className="mt-3 border-t border-[var(--border)]/60 pt-3" data-provider-call-evidence>
      <h4 className="m-0 text-[0.68rem] font-semibold">{t("review.usage.callBreakdown")}</h4>
      <ol className="mb-0 mt-2 grid list-none gap-2 p-0">
        {usage.providerCallEvidence.map((call) => {
          const saved = call.contextProjections.reduce(
            (total, projection) => total + BigInt(projection.savedTokenEstimate),
            0n,
          );
          const purpose = call.purpose === "task"
            ? t("review.usage.callPurpose.task")
            : call.purpose === "conversation-compaction"
              ? t("review.usage.callPurpose.conversationCompaction")
              : t("review.usage.callPurpose.other");
          const termination = callTerminationLabel(t, call.terminationKind);
          return (
            <li
              key={`${call.runId}:${call.turnId}:${call.call}`}
              className="rounded-md border border-[var(--border)]/65 bg-[var(--surface-raised)] px-3 py-2"
            >
              <div className="flex flex-wrap items-center gap-x-2 gap-y-1 text-[0.68rem]">
                <span className="font-semibold">
                  {t("review.usage.callIdentity", { call: call.call, model: productModelLabel(call.modelId) })}
                </span>
                <span className="rounded-full bg-[var(--surface-subtle)] px-1.5 py-0.5 text-[0.6rem] text-[var(--muted-foreground)]">
                  {purpose}
                </span>
                <span className={call.outcome === "SETTLED"
                  ? "text-[var(--success)]"
                  : "text-[var(--warning)]"}
                >
                  {termination}
                </span>
              </div>
              <p className="mb-0 mt-1 text-[0.65rem] tabular-nums text-[var(--muted-foreground)]">
                {t("review.usage.callTokens", {
                  input: call.inputTokensReported ? formatter.format(BigInt(call.inputTokens)) : "—",
                  cache: call.cacheReadInputTokensReported
                    ? formatter.format(BigInt(call.cacheReadInputTokens)) : "—",
                  output: call.outputTokensReported ? formatter.format(BigInt(call.outputTokens)) : "—",
                })}
              </p>
              <p className="mb-0 mt-0.5 text-[0.65rem] tabular-nums text-[var(--muted-foreground)]">
                {t("review.usage.callTiming", {
                  ttft: call.firstEventMillisReported ? call.firstEventMillis ?? "—" : "—",
                  completion: call.completionMillis,
                })}
                {call.contextProjectionCount > 0 && ` · ${t("review.usage.callProjection", {
                  count: call.contextProjectionCount,
                  tokens: formatter.format(saved),
                })}`}
              </p>
              {call.estimatedCost !== undefined && (
                <p className="mb-0 mt-0.5 text-[0.65rem] tabular-nums text-[var(--muted-foreground)]">
                  {t("review.usage.callCost", {
                    currency: call.estimatedCostCurrency ?? "",
                    cost: call.estimatedCost,
                    band: pricingRateBandLabel(t, call.estimatedPricingRateBand ?? ""),
                  })}
                </p>
              )}
            </li>
          );
        })}
      </ol>
      {usage.providerCallEvidenceOmitted > 0 && (
        <p className="mb-0 mt-2 text-[0.65rem] text-[var(--warning)]">
          {t("review.usage.callEvidenceOmitted", { count: usage.providerCallEvidenceOmitted })}
        </p>
      )}
    </div>
  );
}

function callTerminationLabel(
  t: ProductI18n["t"],
  kind: ProjectionSnapshot["usage"]["providerCallEvidence"][number]["terminationKind"],
): string {
  switch (kind) {
    case "COMPLETED": return t("review.usage.termination.COMPLETED");
    case "MODEL_KNOWN_FAILURE": return t("review.usage.termination.MODEL_KNOWN_FAILURE");
    case "MODEL_OUTCOME_UNKNOWN": return t("review.usage.termination.MODEL_OUTCOME_UNKNOWN");
    case "NULL_RESPONSE": return t("review.usage.termination.NULL_RESPONSE");
    case "CALLER_CANCELLED": return t("review.usage.termination.CALLER_CANCELLED");
    case "STAGE_CANCELLED": return t("review.usage.termination.STAGE_CANCELLED");
    case "UNCLASSIFIED_FAILURE": return t("review.usage.termination.UNCLASSIFIED_FAILURE");
    case "UNOBSERVED": return t("review.usage.latestRequestUnsettled");
  }
}

function pricingRateBandLabel(
  t: ProductI18n["t"],
  band: ProjectionSnapshot["usage"]["pricingRateBand"],
): string {
  switch (band) {
    case "peak": return t("review.usage.rateBand.peak");
    case "off_peak": return t("review.usage.rateBand.offPeak");
    case "mixed": return t("review.usage.rateBand.mixed");
    case "": return t("review.usage.rateBand.fixed");
  }
}
