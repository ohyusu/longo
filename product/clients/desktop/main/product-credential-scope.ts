import type { ProductProvider } from "@ohyusu/longo-app-client/platform";
import { createHash } from "node:crypto";
import { isCompatibleBaseUrl } from "./product-configuration.js";

function compatibleEndpoint(value: string | undefined): string | undefined {
  if (value === undefined || !isCompatibleBaseUrl(value)) return undefined;
  return new URL(value).href.replace(/\/+$/u, "");
}

export function credentialEnvironmentName(provider: ProductProvider): string {
  return provider === "openai" ? "OPENAI_API_KEY"
    : provider === "openai-compatible" ? "OPENAI_COMPATIBLE_API_KEY"
      : provider === "zhipu" ? "ZHIPU_API_KEY" : "DEEPSEEK_API_KEY";
}

/** A custom gateway may use an environment credential only with its explicitly supplied endpoint. */
export function environmentCredential(
  environment: Readonly<NodeJS.ProcessEnv>, provider: ProductProvider, baseUrl?: string,
): string | undefined {
  if (provider === "openai-compatible") {
    const target = compatibleEndpoint(baseUrl);
    if (target === undefined || target !== compatibleEndpoint(environment.LONGO_BASE_URL?.trim())) return undefined;
  }
  const value = environment[credentialEnvironmentName(provider)]?.trim();
  return value === undefined || value.length === 0 ? undefined : value;
}

export function credentialFileName(
  provider: ProductProvider, baseUrl: string | undefined, localDirectory: boolean,
): string {
  const prefix = localDirectory ? "credentials-local" : "credentials";
  if (provider === "openai-compatible") {
    const endpoint = compatibleEndpoint(baseUrl);
    if (endpoint === undefined) throw new Error("A valid compatible provider endpoint is required");
    // Old provider-only slots have no proof of the endpoint that received the key.
    const digest = createHash("sha256").update(endpoint, "utf8").digest("hex");
    return `${prefix}-openai-compatible-${digest}-v1.json`;
  }
  const suffix = provider === "deepseek" ? "" : `-${provider}`;
  return `${prefix}${suffix}-v1.json`;
}
