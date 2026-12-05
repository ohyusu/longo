import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import type { ProductI18n } from "@/product/i18n/product-i18n";

type ProviderUsage = ProjectionSnapshot["usage"];

export type ProviderUsageAttentionTone = "neutral" | "warning" | "critical";

export function providerUsageHasEvidence(usage: ProviderUsage): boolean {
  return usage.runId.length > 0 && (usage.providerCalls > 0
    || usage.unsettledProviderCalls > 0
    || usage.inputTokensReported
    || usage.cacheReadInputTokensReported
    || usage.cacheWriteInputTokensReported
    || usage.outputTokensReported
    || usage.reasoningOutputTokensReported
    || usage.costReported
    || usage.estimatedCostComplete);
}

export function providerTokenValue(value: string, reported: boolean, i18n: ProductI18n): string {
  const tokens = BigInt(value);
  const count = new Intl.NumberFormat(i18n.locale).format(tokens);
  if (reported) return i18n.t("review.usage.tokens", { count });
  return tokens > 0n
    ? i18n.t("review.usage.knownMinimumTokens", { count })
    : i18n.t("review.usage.unreported");
}

export function providerContextUsagePercent(usage: ProviderUsage): number | undefined {
  const used = providerContextUsedTokens(usage);
  if (used === undefined) return undefined;
  const contextWindow = BigInt(usage.contextWindowTokens);
  if (contextWindow === 0n) return undefined;
  return Number((used * 1_000n) / contextWindow) / 10;
}

export function providerContextUsedTokens(usage: ProviderUsage): bigint | undefined {
  if (!usage.latestInputTokensReported) return undefined;
  if (usage.contextWindowMode === "INDEPENDENT") return BigInt(usage.latestInputTokens);
  if (usage.contextWindowMode !== "SHARED" || !usage.latestOutputTokensReported) return undefined;
  return BigInt(usage.latestInputTokens) + BigInt(usage.latestOutputTokens);
}

export function providerUsageAttentionTone(usage: ProviderUsage): ProviderUsageAttentionTone {
  const contextPercent = providerContextUsagePercent(usage);
  if (contextPercent !== undefined && contextPercent >= 95) return "critical";
  if (usage.unsettledProviderCalls > 0 || (contextPercent !== undefined && contextPercent >= 85)) {
    return "warning";
  }
  return "neutral";
}
