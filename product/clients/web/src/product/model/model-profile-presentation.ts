import type { ProductModelProfileOption } from "@ohyusu/longo-app-client/client";
import type { ProductI18n } from "@/product/i18n/product-i18n";
import { reasoningEffortLabel } from "@/product/i18n/product-i18n";

/** Display-only historical fact when the refreshed Java catalog no longer publishes it. */
export function unavailableModelProfile(
  provider: string,
  model: string,
  reasoningEffort: string,
): ProductModelProfileOption {
  return {
    profileId: `unavailable:${encodeURIComponent(provider)}:${encodeURIComponent(model)}:${encodeURIComponent(reasoningEffort)}`,
    provider,
    model,
    reasoningEffort,
    maxOutputTokens: 0,
    capabilities: {
      contextWindowTokens: 0,
      contextWindowMode: "UNKNOWN",
      promptCacheMode: "UNKNOWN",
      inputModalities: [],
    },
    pricing: {
      available: false,
      currency: "",
      inputPerMillion: "",
      cacheReadPerMillion: "",
      cacheWritePerMillion: "",
      outputPerMillion: "",
      catalogRevision: "",
      source: "",
      rateMode: "UNKNOWN",
    },
  };
}

/** Formats only Java-published model facts; it never assigns task suitability. */
export function modelProfileCapabilityLabel(
  i18n: ProductI18n,
  profile: ProductModelProfileOption,
  options: { readonly includeReasoning?: boolean } = {},
): string {
  const effort = options.includeReasoning === false || profile.reasoningEffort.length === 0
    ? ""
    : productReasoningEffortLabel(i18n, profile.reasoningEffort);
  const cache = promptCacheLabel(i18n, profile.capabilities.promptCacheMode);
  if (profile.capabilities.contextWindowTokens === 0) {
    return effort.length === 0 ? cache : `${effort} · ${cache}`;
  }
  const context = i18n.t("composer.profile.context", {
    tokens: new Intl.NumberFormat(i18n.locale, {
      notation: "compact",
      maximumFractionDigits: 1,
    }).format(profile.capabilities.contextWindowTokens),
    cache,
  });
  return effort.length === 0 ? context : `${effort} · ${context}`;
}

export function modelProfilePricingLabel(
  i18n: ProductI18n,
  profile: ProductModelProfileOption,
): string | undefined {
  if (!profile.pricing.available) return undefined;
  const rate = (value: string) => new Intl.NumberFormat(i18n.locale, {
    style: "currency",
    currency: profile.pricing.currency,
    minimumFractionDigits: 0,
    maximumFractionDigits: 6,
  }).format(Number(value));
  return i18n.t(profile.pricing.rateMode === "SCHEDULED_MAXIMUM"
    ? "composer.profile.pricingMaximum"
    : "composer.profile.pricing", {
    input: rate(profile.pricing.inputPerMillion),
    cache: rate(profile.pricing.cacheReadPerMillion),
    output: rate(profile.pricing.outputPerMillion),
  });
}

export function productModelLabel(model: string): string {
  // Provider packs use a qualified runtime identity (for example
  // `deepseek:deepseek-v4-flash`). That identity is useful in evidence, but
  // the Review surface should speak in the same model vocabulary as Settings.
  const qualified = /^(?:openai-compatible|openai|deepseek|anthropic|zhipu):(.+)$/iu.exec(model);
  const displayModel = qualified?.[1] ?? model;
  const gpt = /^gpt-(\d+(?:\.\d+)?)(?:-(sol|terra|luna))?$/iu.exec(displayModel);
  if (gpt !== null) return `GPT-${gpt[1]}${gpt[2] === undefined ? "" : ` ${titleCase(gpt[2])}`}`;
  if (displayModel.toLowerCase() === "deepseek-flash") return "DeepSeek Flash";
  const deepSeek = /^deepseek-v(\d+(?:\.\d+)?)-(flash|pro)$/iu.exec(displayModel);
  if (deepSeek !== null) return `DeepSeek V${deepSeek[1]} ${titleCase(deepSeek[2]!)}`;
  const glm = /^glm-(\d+(?:\.\d+)?)(?:-(flash))?$/iu.exec(displayModel);
  if (glm !== null) return `GLM-${glm[1]}${glm[2] === undefined ? "" : ` ${titleCase(glm[2])}`}`;
  return displayModel;
}

export function productProviderLabel(i18n: ProductI18n, provider: string): string {
  switch (provider) {
    case "openai": return i18n.t("settings.provider.openai");
    case "openai-compatible": return i18n.t("settings.provider.openaiCompatible");
    case "zhipu": return i18n.t("settings.provider.zhipu");
    case "deepseek": return i18n.t("settings.provider.deepseek");
    default: return provider;
  }
}

function titleCase(value: string): string {
  return `${value.slice(0, 1).toUpperCase()}${value.slice(1).toLowerCase()}`;
}

export function productReasoningEffortLabel(i18n: ProductI18n, value: string): string {
  return reasoningEffortLabel(i18n, value);
}

function promptCacheLabel(
  i18n: ProductI18n,
  mode: ProductModelProfileOption["capabilities"]["promptCacheMode"],
): string {
  switch (mode) {
    case "NONE": return i18n.t("composer.profile.cache.none");
    case "AUTOMATIC_PREFIX": return i18n.t("composer.profile.cache.automatic");
    case "EXPLICIT_BREAKPOINTS": return i18n.t("composer.profile.cache.explicit");
    case "KEYED_PREFIX": return i18n.t("composer.profile.cache.keyed");
    case "UNKNOWN": return i18n.t("composer.profile.cache.unknown");
  }
}
