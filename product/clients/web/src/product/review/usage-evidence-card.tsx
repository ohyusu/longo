import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import { ChevronDown, ExternalLink, Gauge } from "lucide-react";
import { useState } from "react";
import { cx } from "@/foundation/ui/cx";
import { createDeferredComponent } from "@/foundation/ui/deferred-component";
import { resolvePlatformBridge } from "@/platform/platform-bridge";
import { useProductI18n, type ProductI18n } from "@/product/i18n/product-i18n";
import { DeferredFeatureFailure } from "@/product/loading/deferred-feature-failure";
import {
  providerContextUsedTokens,
  providerContextUsagePercent,
  providerTokenValue,
} from "./provider-usage-presentation";

const DeferredAuxiliaryProviderUsage = createDeferredComponent(
  () => import("./auxiliary-provider-usage").then((module) => module.AuxiliaryProviderUsage),
  {
    pending: () => null,
    failed: (_props, retry) => (
      <div className="mt-3">
        <UsageDetailModuleFailure feature="auxiliary" onRetry={retry} />
      </div>
    ),
  },
);
const DeferredProviderRetryUsage = createDeferredComponent(
  () => import("./provider-retry-usage").then((module) => module.ProviderRetryUsage),
  {
    pending: () => null,
    failed: (_props, retry) => (
      <div className="mt-3">
        <UsageDetailModuleFailure feature="retry" onRetry={retry} />
      </div>
    ),
  },
);
const DeferredProviderCallUsage = createDeferredComponent(
  () => import("./provider-call-usage").then((module) => module.ProviderCallUsage),
  {
    pending: () => null,
    failed: (_props, retry) => (
      <div className="mt-3">
        <UsageDetailModuleFailure feature="calls" onRetry={retry} />
      </div>
    ),
  },
);

function UsageDetailModuleFailure({
  feature,
  onRetry,
}: {
  readonly feature: "auxiliary" | "retry" | "calls";
  readonly onRetry: () => void;
}) {
  const { t } = useProductI18n();
  const labels = {
    auxiliary: "review.usage.auxiliaryTitle",
    retry: "review.usage.retries",
    calls: "review.usage.callBreakdown",
  } as const;
  return <DeferredFeatureFailure label={t(labels[feature])} onRetry={onRetry} />;
}

export function UsageEvidenceCard({
  usage,
}: {
  readonly usage: ProjectionSnapshot["usage"];
}) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const [detailsOpen, setDetailsOpen] = useState(false);
  const formatter = new Intl.NumberFormat(i18n.locale);
  const tokenValue = (value: string, reported: boolean): string => providerTokenValue(value, reported, i18n);
  const input = BigInt(usage.inputTokens);
  const cacheRead = BigInt(usage.cacheReadInputTokens);
  const nonCacheRead = usage.inputTokensReported && usage.cacheReadInputTokensReported
    ? input - cacheRead
    : undefined;
  const cacheRate = input === 0n
    ? "0"
    : (Number((cacheRead * 1_000n) / input) / 10).toLocaleString(i18n.locale, {
        maximumFractionDigits: 1,
      });
  const requestPrefixValue = usage.requestTransitions === 0
    ? t("review.usage.requestPrefixInitial")
    : t("review.usage.requestPrefixValue", {
        stable: usage.appendOnlyRequestTransitions,
        total: usage.requestTransitions,
      });
  const latestInput = BigInt(usage.latestInputTokens);
  const latestCacheRead = BigInt(usage.latestCacheReadInputTokens);
  const latestCacheRate = latestInput === 0n
    ? "0"
    : (Number((latestCacheRead * 1_000n) / latestInput) / 10).toLocaleString(i18n.locale, {
        maximumFractionDigits: 1,
      });
  const latestTermination = (() => {
    switch (usage.latestCallTerminationKind) {
      case "MODEL_KNOWN_FAILURE": return t("review.usage.termination.MODEL_KNOWN_FAILURE");
      case "MODEL_OUTCOME_UNKNOWN": return t("review.usage.termination.MODEL_OUTCOME_UNKNOWN");
      case "NULL_RESPONSE": return t("review.usage.termination.NULL_RESPONSE");
      case "CALLER_CANCELLED": return t("review.usage.termination.CALLER_CANCELLED");
      case "STAGE_CANCELLED": return t("review.usage.termination.STAGE_CANCELLED");
      case "UNCLASSIFIED_FAILURE": return t("review.usage.termination.UNCLASSIFIED_FAILURE");
      case "UNOBSERVED": return t("review.usage.latestRequestUnsettled");
      case "COMPLETED": return "";
    }
  })();
  const latestRequestValue = !usage.latestCallSettled
    ? usage.latestCallTerminationKind === "UNOBSERVED"
      ? t("review.usage.latestRequestUnsettled")
      : t("review.usage.latestRequestFailure", {
          kind: latestTermination,
          code: usage.latestCallFailureCode,
          stream: usage.latestCallEmittedEvent
            ? t("review.usage.eventObserved")
            : t("review.usage.noEventObserved"),
        })
    : !usage.latestInputTokensReported
      ? t("review.usage.unreported")
      : usage.latestCacheReadInputTokensReported
        ? t("review.usage.latestRequestValue", {
            input: formatter.format(latestInput),
            rate: latestCacheRate,
          })
        : t("review.usage.latestRequestInputOnly", { input: formatter.format(latestInput) });
  const contextWindow = BigInt(usage.contextWindowTokens);
  const contextUsed = providerContextUsedTokens(usage);
  const contextRate = providerContextUsagePercent(usage);
  const cacheModeValue = (() => {
    switch (usage.promptCacheMode) {
      case "NONE": return t("review.usage.cacheMode.NONE");
      case "AUTOMATIC_PREFIX": return t("review.usage.cacheMode.AUTOMATIC_PREFIX");
      case "EXPLICIT_BREAKPOINTS": return t("review.usage.cacheMode.EXPLICIT_BREAKPOINTS");
      case "KEYED_PREFIX": return t("review.usage.cacheMode.KEYED_PREFIX");
      case "UNKNOWN": return t("review.usage.cacheMode.UNKNOWN");
    }
  })();
  const estimatedCostValue = usage.estimatedCostComplete
    ? t("review.usage.estimatedCostValue", {
        currency: usage.estimatedCostCurrency,
        cost: usage.estimatedCost,
      })
    : t("review.usage.unreported");
  const requestShapeReasons = usage.requestShapeChangeReasons.map((reason) => {
    switch (reason) {
      case "system": return t("review.usage.shapeReason.system");
      case "tools": return t("review.usage.shapeReason.tools");
      case "options": return t("review.usage.shapeReason.options");
      case "output_schema": return t("review.usage.shapeReason.output_schema");
      case "history_rewrite": return t("review.usage.shapeReason.history_rewrite");
      default: return reason;
    }
  }).join(i18n.locale === "zh-CN" ? "、" : ", ");
  const detailMetrics = [
    [t("review.usage.input"), tokenValue(usage.inputTokens, usage.inputTokensReported)],
    [t("review.usage.cacheRead"), tokenValue(
      usage.cacheReadInputTokens,
      usage.cacheReadInputTokensReported,
    )],
    [t("review.usage.nonCacheRead"), nonCacheRead === undefined
      ? t("review.usage.unreported")
      : t("review.usage.tokens", { count: formatter.format(nonCacheRead) })],
    [t("review.usage.cacheWrite"), tokenValue(
      usage.cacheWriteInputTokens,
      usage.cacheWriteInputTokensReported,
    )],
    [t("review.usage.output"), tokenValue(usage.outputTokens, usage.outputTokensReported)],
    [t("review.usage.reasoning"), tokenValue(
      usage.reasoningOutputTokens,
      usage.reasoningOutputTokensReported,
    )],
    [t("review.usage.calls"), t("review.usage.callValue", { count: usage.providerCalls })],
    [t("review.usage.latestRequest"), latestRequestValue],
    [t("review.usage.cacheMode"), cacheModeValue],
    [t("review.usage.requestPrefix"), requestPrefixValue],
    [t("review.usage.firstEvent"), usage.firstEventP95Millis === undefined
      ? t("review.usage.unreported")
      : t("review.usage.millis", { count: formatter.format(usage.firstEventP95Millis) })],
    [t("review.usage.complete"), usage.completionP95Millis === undefined
      ? t("review.usage.unreported")
      : t("review.usage.millis", { count: formatter.format(usage.completionP95Millis) })],
    [t("review.usage.cost"), usage.costReported ? usage.cost : t("review.usage.unreported")],
  ] as const;
  const totalTokens = input + BigInt(usage.outputTokens);
  const totalUsageReported = usage.inputTokensReported && usage.outputTokensReported;
  const totalTokensValue = totalUsageReported
    ? t("review.usage.summaryTokenValue", { count: formatter.format(totalTokens) })
    : totalTokens > 0n
      ? t("review.usage.knownMinimumTokens", { count: formatter.format(totalTokens) })
      : t("review.usage.unreported");
  const totalTokensDetail = t("review.usage.summaryTokenDetail", {
    input: tokenValue(usage.inputTokens, usage.inputTokensReported),
    output: tokenValue(usage.outputTokens, usage.outputTokensReported),
  });
  const contextSummaryValue = contextRate === undefined
    ? t("review.usage.unreported")
    : t("review.usage.percent", {
        rate: contextRate.toLocaleString(i18n.locale, { maximumFractionDigits: 1 }),
      });
  const contextSummaryDetail = contextWindow === 0n
    ? t("review.usage.contextUnknownDetail")
    : t("review.usage.contextSummaryDetail", {
        used: contextUsed === undefined ? "—" : formatter.format(contextUsed),
        window: formatter.format(contextWindow),
      });
  const cacheRateReported = usage.cacheReadInputTokensReported && usage.inputTokensReported;
  const cacheSummaryValue = cacheRateReported
    ? t("review.usage.percent", { rate: cacheRate })
    : t("review.usage.unreported");
  const cacheSummaryDetail = usage.cacheReadInputTokensReported
    ? t("review.usage.summaryCacheDetail", { count: formatter.format(cacheRead) })
    : t("review.usage.unreported");
  const costSummaryValue = usage.costReported
    ? usage.cost
    : estimatedCostValue;
  const costSummaryDetail = usage.costReported
    ? t("review.usage.summaryProviderCost")
    : usage.estimatedCostComplete
      ? usage.pricingRateBand.length > 0
        ? t("review.usage.summaryEstimatedCostBand", {
            band: pricingRateBandLabel(t, usage.pricingRateBand),
          })
        : t("review.usage.summaryEstimatedCost")
      : t("review.usage.summaryCostUnknown");
  return (
    <section
      className="@container rounded-xl border bg-[var(--card)] p-4 shadow-[0_1px_0_rgba(0,0,0,0.02)]"
      aria-label={t("review.usage.title")}
      data-provider-usage-evidence
      data-request-prefix-stable={usage.appendOnlyRequestTransitions}
      data-request-prefix-total={usage.requestTransitions}
    >
      <div className="flex items-start gap-2">
        <Gauge className="mt-0.5 size-4 shrink-0 text-[var(--primary)]" aria-hidden="true" />
        <div className="min-w-0">
          <h3 className="m-0 text-xs font-semibold">{t("review.usage.title")}</h3>
          <p className="mb-0 mt-1 text-[0.68rem] leading-4 text-[var(--muted-foreground)]">
            {t("review.usage.description")}
          </p>
        </div>
      </div>
      <dl className="mb-0 mt-4 grid grid-cols-1 gap-2 @min-[22rem]:grid-cols-2 @min-[48rem]:grid-cols-4">
        <UsageSummaryMetric
          label={t("review.usage.summaryTokens")}
          value={totalTokensValue}
          detail={totalTokensDetail}
        />
        <UsageSummaryMetric
          label={t("review.usage.summaryCache")}
          value={cacheSummaryValue}
          detail={cacheSummaryDetail}
          {...(cacheRateReported ? { progress: Number(cacheRate) } : {})}
          tone="success"
        />
        <UsageSummaryMetric
          label={t("review.usage.summaryContext")}
          value={contextSummaryValue}
          detail={contextSummaryDetail}
          {...(contextRate === undefined ? {} : { progress: contextRate })}
          tone={contextRate !== undefined && contextRate >= 85 ? "warning" : "primary"}
        />
        <UsageSummaryMetric
          label={t("review.usage.summaryCost")}
          value={costSummaryValue}
          detail={costSummaryDetail}
        />
      </dl>
      <details
        className="group mt-3 border-t border-[var(--border)]/70 pt-2.5"
        onToggle={(event) => setDetailsOpen(event.currentTarget.open)}
      >
        <summary className="flex cursor-pointer list-none items-center gap-2 rounded-md py-1 text-[0.68rem] font-medium text-[var(--muted-foreground)] outline-none hover:text-[var(--foreground)] focus-visible:ring-2 focus-visible:ring-[var(--ring)] [&::-webkit-details-marker]:hidden">
          <ChevronDown className="size-3.5 transition-transform group-open:rotate-180" aria-hidden="true" />
          {t("review.usage.details")}
        </summary>
        <dl className="mb-0 mt-3 grid grid-cols-[repeat(auto-fit,minmax(9rem,1fr))] gap-x-4 gap-y-3 border-t border-[var(--border)]/60 pt-3">
          {detailMetrics.map(([label, value]) => (
            <div key={label} className="min-w-0">
              <dt className="text-[0.65rem] text-[var(--muted-foreground)]">{label}</dt>
              <dd className="m-0 mt-0.5 truncate text-xs font-medium tabular-nums" title={value}>{value}</dd>
            </div>
          ))}
        </dl>
        {detailsOpen && usage.providerRetryScheduledAttempts > 0 && (
          <DeferredProviderRetryUsage usage={usage} />
        )}
        {detailsOpen && usage.providerCallEvidence.length > 0 && (
          <DeferredProviderCallUsage usage={usage} />
        )}
        {detailsOpen && usage.auxiliaryProviderUsage.length > 0 && (
          <DeferredAuxiliaryProviderUsage usage={usage.auxiliaryProviderUsage} />
        )}
        {usage.estimatedCostComplete && usage.pricingSource.length > 0 && (
          <button
            type="button"
            className="mt-3 inline-flex items-center gap-1 text-[0.68rem] text-[var(--muted-foreground)] underline-offset-4 hover:text-[var(--foreground)] hover:underline focus-visible:rounded-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--ring)]"
            title={usage.pricingCatalogRevision}
            onClick={() => void resolvePlatformBridge().openExternalUrl(usage.pricingSource)}
          >
            {t("review.usage.pricingSource")} <ExternalLink className="size-3" aria-hidden="true" />
          </button>
        )}
        {usage.requestShapeChanges > 0 && (
          <p className="mb-0 mt-3 border-t pt-2 text-[0.65rem] leading-4 text-[var(--muted-foreground)]">
            {t("review.usage.requestShapeChanged", {
              count: usage.requestShapeChanges,
              reasons: requestShapeReasons,
            })}
          </p>
        )}
      </details>
      {usage.unsettledProviderCalls > 0 && (
        <p className="mb-0 mt-3 border-t pt-2 text-[0.68rem] leading-4 text-[var(--warning)]">
          {t("review.usage.unsettled", { count: usage.unsettledProviderCalls })}
        </p>
      )}
    </section>
  );
}

function UsageSummaryMetric({
  label,
  value,
  detail,
  progress,
  tone = "primary",
}: {
  readonly label: string;
  readonly value: string;
  readonly detail: string;
  readonly progress?: number;
  readonly tone?: "primary" | "success" | "warning";
}) {
  const boundedProgress = progress === undefined ? undefined : Math.max(0, Math.min(100, progress));
  return (
    <div className="min-w-0 rounded-lg border border-[var(--border)]/65 bg-[var(--surface-raised)] px-3 py-2.5">
      <dt className="text-[0.65rem] font-medium text-[var(--muted-foreground)]">{label}</dt>
      <dd className="m-0 mt-1 truncate text-sm font-semibold tabular-nums tracking-[-0.01em]" title={value}>
        {value}
      </dd>
      <p className="mb-0 mt-1 truncate text-[0.65rem] tabular-nums text-[var(--muted-foreground)]" title={detail}>
        {detail}
      </p>
      {boundedProgress !== undefined && (
        <span className="mt-2 block h-1 overflow-hidden rounded-full bg-[var(--muted)]" aria-hidden="true">
          <span
            className={cx(
              "block h-full rounded-full",
              tone === "success" && "bg-[var(--success)]",
              tone === "warning" && "bg-[var(--warning)]",
              tone === "primary" && "bg-[var(--primary)]",
            )}
            style={{ width: `${boundedProgress}%` }}
          />
        </span>
      )}
    </div>
  );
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
