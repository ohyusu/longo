import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import { cx } from "@/foundation/ui/cx";
import { Tooltip } from "@/foundation/ui/tooltip";
import { useProductI18n } from "@/product/i18n/product-i18n";
import {
  providerContextUsedTokens,
  providerContextUsagePercent,
  providerTokenValue,
  providerUsageAttentionTone,
  providerUsageHasEvidence,
} from "@/product/review/provider-usage-presentation";

export function RunUsageSummary({
  usage,
  onOpen,
}: {
  readonly usage: ProjectionSnapshot["usage"];
  readonly onOpen: () => void;
}) {
  const i18n = useProductI18n();
  if (!providerUsageHasEvidence(usage)) return null;
  const input = BigInt(usage.inputTokens);
  const cacheRead = BigInt(usage.cacheReadInputTokens);
  const output = BigInt(usage.outputTokens);
  const contextUsed = providerContextUsedTokens(usage);
  const contextWindow = BigInt(usage.contextWindowTokens);
  const exactFormatter = new Intl.NumberFormat(i18n.locale);
  const estimate = `${usage.estimatedCostCurrency} ${usage.estimatedCost}`.trim();
  const completeTokenUsage = usage.inputTokensReported && usage.outputTokensReported;
  const baseTitle = completeTokenUsage ? i18n.t(
    usage.costReported
      ? "header.usage.detailWithCost"
      : usage.estimatedCostComplete
        ? "header.usage.detailWithEstimate"
        : "header.usage.detail",
    {
      input: exactFormatter.format(input),
      output: exactFormatter.format(output),
      cost: usage.costReported ? usage.cost : estimate,
    },
  ) : i18n.t("review.usage.summaryTokenDetail", {
    input: providerTokenValue(usage.inputTokens, usage.inputTokensReported, i18n),
    output: providerTokenValue(usage.outputTokens, usage.outputTokensReported, i18n),
  });
  const cacheRate = input === 0n
    ? "0"
    : (Number((cacheRead * 1_000n) / input) / 10).toLocaleString(i18n.locale, {
        maximumFractionDigits: 1,
      });
  const contextPercent = providerContextUsagePercent(usage);
  const contextRate = contextPercent?.toLocaleString(i18n.locale, {
    maximumFractionDigits: 1,
  });
  const attentionTone = providerUsageAttentionTone(usage);
  const ringPercent = Math.max(0, Math.min(100, contextPercent ?? 0));
  const details = [
    baseTitle,
    ...(!completeTokenUsage && usage.costReported
      ? [i18n.t("header.usage.reportedCostDetail", { cost: usage.cost })]
      : !completeTokenUsage && usage.estimatedCostComplete
        ? [i18n.t("header.usage.estimatedCostDetail", { cost: estimate })]
        : []),
    usage.cacheReadInputTokensReported && usage.inputTokensReported
      ? i18n.t("header.usage.cacheDetail", {
          tokens: exactFormatter.format(cacheRead),
          rate: cacheRate,
        })
      : cacheRead > 0n
        ? i18n.t("header.usage.cacheIncomplete", { tokens: exactFormatter.format(cacheRead) })
        : i18n.t("header.usage.cacheUnreported"),
    ...(usage.reasoningOutputTokensReported ? [i18n.t("header.usage.reasoningDetail", {
      tokens: exactFormatter.format(BigInt(usage.reasoningOutputTokens)),
    })] : []),
    ...(contextRate === undefined ? [] : [i18n.t("header.usage.contextDetail", {
      used: exactFormatter.format(contextUsed ?? 0n),
      window: exactFormatter.format(contextWindow),
      rate: contextRate,
    })]),
    ...(usage.providerCalls > 0 ? [i18n.t("header.usage.performanceDetail", {
      calls: usage.providerCalls,
      firstEvent: usage.firstEventP95Millis ?? "—",
      complete: usage.completionP95Millis ?? "—",
    })] : []),
    ...(usage.providerRetryScheduledAttempts > 0 ? [i18n.t("header.usage.retryDetail", {
      started: usage.providerRetryAttempts,
      scheduled: usage.providerRetryScheduledAttempts,
      delay: exactFormatter.format(BigInt(usage.providerRetryBackoffMillis)),
    })] : []),
    ...(usage.unsettledProviderCalls > 0 ? [i18n.t("header.usage.unsettledDetail", {
      count: usage.unsettledProviderCalls,
    })] : []),
  ];
  const title = details.join(" · ");
  return (
    <Tooltip label={title}>
      <button
        type="button"
        className={cx(
          "mr-0.5 hidden size-8 place-items-center rounded-full outline-none transition-colors hover:bg-[var(--accent)] focus-visible:ring-2 focus-visible:ring-[var(--ring)] lg:grid",
          attentionTone === "neutral"
            && "text-[var(--muted-foreground)]",
          attentionTone === "warning"
            && "text-[var(--warning)]",
          attentionTone === "critical"
            && "text-[var(--danger)]",
        )}
        aria-label={i18n.t("header.usage.open")}
        data-run-usage
        data-usage-tone={attentionTone}
        onClick={onOpen}
      >
        <span
          aria-hidden="true"
          className="relative grid size-[1.125rem] place-items-center rounded-full"
          style={{
            background: `conic-gradient(currentColor ${ringPercent}%, color-mix(in srgb, currentColor 18%, transparent) 0)`,
          }}
        >
          <span className="size-[0.7rem] rounded-full bg-[var(--titlebar)]" />
          {attentionTone !== "neutral" && (
            <span className="absolute -right-0.5 -top-0.5 size-1.5 rounded-full bg-current ring-2 ring-[var(--titlebar)]" />
          )}
        </span>
      </button>
    </Tooltip>
  );
}
