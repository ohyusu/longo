import type {
  DeepSeekProductModel,
  DeepSeekReasoningEffort,
  OpenAiProductModel,
  ProductConfigurationInput,
  ProductConfigurationView,
  ProductModelCatalogInput,
  ProductProvider,
  ZhipuProductModel,
} from "@ohyusu/longo-app-client/platform";
import { DEEPSEEK_REASONING_EFFORTS } from "@ohyusu/longo-app-client/platform";

export function productEnvironmentConfiguration(): ProductConfigurationView | undefined {
  const provider = process.env.LONGO_PROVIDER?.trim();
  const model = process.env.LONGO_MODEL?.trim();
  if (provider === undefined || provider.length === 0
    || model === undefined || model.length === 0) return undefined;
  const key = provider === "deepseek"
    ? process.env.DEEPSEEK_API_KEY?.trim()
    : provider === "openai"
      ? process.env.OPENAI_API_KEY?.trim()
      : provider === "openai-compatible"
        ? process.env.OPENAI_COMPATIBLE_API_KEY?.trim()
        : provider === "zhipu"
          ? process.env.ZHIPU_API_KEY?.trim()
          : process.env.ANTHROPIC_API_KEY?.trim();
  if (key === undefined || key.length === 0) return undefined;
  if (provider === "deepseek" && isDeepSeekModel(model)) {
    const effort = process.env.LONGO_DEEPSEEK_REASONING_EFFORT?.trim() ?? "auto";
    if (!isDeepSeekReasoningEffort(effort)) return undefined;
    return { provider, model, reasoningEffort: effort, credentialConfigured: true, baseUrl: "" };
  }
  if (provider === "openai" && isOpenAiModel(model)) {
    return { provider, model, reasoningEffort: "", credentialConfigured: true, baseUrl: "" };
  }
  if (provider === "openai-compatible" && isOpenAiModel(model)) {
    const baseUrl = process.env.LONGO_BASE_URL?.trim();
    if (baseUrl === undefined || !isCompatibleBaseUrl(baseUrl)) return undefined;
    return { provider, model, reasoningEffort: "", credentialConfigured: true, baseUrl };
  }
  if (provider === "zhipu" && isZhipuModel(model)) {
    return { provider, model, reasoningEffort: "", credentialConfigured: true, baseUrl: "" };
  }
  return undefined;
}

export function isProductConfigurationInput(value: unknown): value is ProductConfigurationInput {
  return isRecord(value)
    && Object.keys(value).length === (value.provider === "openai-compatible" ? 5 : 4)
    && ((value.provider === "deepseek"
      && isDeepSeekModel(value.model)
      && isDeepSeekReasoningEffort(value.reasoningEffort))
      || (value.provider === "openai" && isOpenAiModel(value.model) && value.reasoningEffort === "")
      || (value.provider === "openai-compatible"
        && isOpenAiModel(value.model)
        && value.reasoningEffort === ""
        && typeof value.baseUrl === "string"
        && isCompatibleBaseUrl(value.baseUrl))
      || (value.provider === "zhipu" && isZhipuModel(value.model) && value.reasoningEffort === ""))
    && typeof value.apiKey === "string"
    && value.apiKey.length <= 16_384
    && value.apiKey.trim() === value.apiKey
    && !/[\r\n\0]/u.test(value.apiKey);
}

export function isProductModelCatalogInput(value: unknown): value is ProductModelCatalogInput {
  return isRecord(value)
    && (Object.keys(value).length === 3 || Object.keys(value).length === 4)
    && isProductProvider(value.provider)
    && (value.provider === "openai-compatible"
      ? typeof value.baseUrl === "string" && isCompatibleBaseUrl(value.baseUrl)
      : value.baseUrl === undefined || value.baseUrl === "")
    && typeof value.apiKey === "string"
    && value.apiKey.length <= 16_384
    && value.apiKey.trim() === value.apiKey
    && !/[\r\n\0]/u.test(value.apiKey)
    && typeof value.forceRefresh === "boolean";
}

export function isProductProvider(value: unknown): value is ProductProvider {
  return value === "deepseek" || value === "openai" || value === "openai-compatible" || value === "zhipu";
}

export function isCompatibleBaseUrl(value: string): boolean {
  if (value.length === 0 || value.length > 2_048 || value.trim() !== value) return false;
  try {
    const url = new URL(value);
    return url.protocol === "https:" && url.username.length === 0 && url.password.length === 0
      && url.search.length === 0 && url.hash.length === 0;
  } catch {
    return false;
  }
}

export function isDeepSeekModel(value: unknown): value is DeepSeekProductModel {
  return isProductModelId(value);
}

export function isDeepSeekReasoningEffort(value: unknown): value is DeepSeekReasoningEffort {
  return typeof value === "string"
    && DEEPSEEK_REASONING_EFFORTS.some((candidate) => candidate === value);
}

export function isOpenAiModel(value: unknown): value is OpenAiProductModel {
  return isProductModelId(value);
}

export function isZhipuModel(value: unknown): value is ZhipuProductModel {
  return isProductModelId(value);
}

export function isRecord(value: unknown): value is Readonly<Record<string, unknown>> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function isProductModelId(value: unknown): value is string {
  return typeof value === "string" && value.length > 0 && value.length <= 256
    && /^[A-Za-z0-9][A-Za-z0-9._:/-]*$/u.test(value);
}
