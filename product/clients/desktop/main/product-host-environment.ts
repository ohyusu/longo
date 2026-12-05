import type { ProductConfigurationView } from "@ohyusu/longo-app-client/platform";
import { join } from "node:path";
import { productExecutionMode } from "../../../../scripts/product-execution-mode.js";

// The current UI-state schema is intentionally isolated from pre-release
// layouts. Session history remains independent and is never migrated through
// Renderer-owned compatibility code.
const PRODUCT_STATE_DIRECTORY = "product-state-v2";
const CREDENTIAL_PROVIDERS = {
  DEEPSEEK_API_KEY: "deepseek",
  OPENAI_API_KEY: "openai",
  OPENAI_COMPATIBLE_API_KEY: "openai-compatible",
  ZHIPU_API_KEY: "zhipu",
} as const;

/**
 * Builds the complete process boundary for the one Java-authoritative Product Host.
 *
 * The configuration value has already been decoded by the Java-owned
 * ProductConfigurationMain. Electron projects those facts into the child
 * process; it does not interpret or persist a second model configuration.
 */
export function productHostEnvironment(
  inherited: NodeJS.ProcessEnv,
  configuration: ProductConfigurationView,
  credentialEnvironment: Readonly<Record<string, string>>,
  userDataDirectory: string,
  workspace: string,
  availableProviders: string,
): NodeJS.ProcessEnv {
  const environment: NodeJS.ProcessEnv = {
    ...inherited,
    LONGO_EXECUTION_MODE: productExecutionMode(inherited.LONGO_EXECUTION_MODE),
    LONGO_PROVIDER: configuration.provider,
    LONGO_MODEL: configuration.model,
    LONGO_AVAILABLE_PROVIDERS: availableProviders,
    LONGO_DESKTOP_LAUNCH: "1",
    LONGO_WORKSPACE: workspace,
    LONGO_SESSION_DIRECTORY: productSessionDirectory(inherited, userDataDirectory),
    LONGO_PRODUCT_STATE_FILE: retainedOrDefault(
      inherited.LONGO_PRODUCT_STATE_FILE,
      join(userDataDirectory, PRODUCT_STATE_DIRECTORY, "ui-v2.json"),
    ),
  };
  const expectedCredential = credentialEnvironmentName(configuration.provider);
  for (const name of [...Object.keys(CREDENTIAL_PROVIDERS), "ANTHROPIC_API_KEY"] as const) {
    delete environment[name];
  }
  const bundledProviders = new Set(availableProviders.split(",").map((provider) => provider.trim()));
  for (const [name, value] of Object.entries(credentialEnvironment)) {
    const provider = CREDENTIAL_PROVIDERS[name as keyof typeof CREDENTIAL_PROVIDERS];
    if (provider === undefined || !bundledProviders.has(provider) || value.trim().length === 0) {
      throw new Error("The Product Host credential boundary accepts only non-empty bundled Provider credentials");
    }
    environment[name] = value;
  }
  if (configuration.provider === "openai-compatible") {
    environment.LONGO_BASE_URL = configuration.baseUrl ?? "";
  } else if (smokeLoopbackProviderBaseUrl(inherited) !== undefined) {
    // Packaged/source smoke tests exercise the official Provider adapters
    // against a disposable loopback server. This exception is deliberately
    // unavailable to normal launches and can never route credentials off-box.
    environment.LONGO_BASE_URL = smokeLoopbackProviderBaseUrl(inherited);
  } else {
    delete environment.LONGO_BASE_URL;
  }
  if (configuration.provider === "deepseek") {
    environment.LONGO_DEEPSEEK_REASONING_EFFORT = configuration.reasoningEffort;
  } else {
    delete environment.LONGO_DEEPSEEK_REASONING_EFFORT;
  }
  if (configuration.credentialConfigured) {
    if (environment[expectedCredential] === undefined) {
      throw new Error("The configured Provider credential is missing from the Product Host boundary");
    }
    delete environment.LONGO_CREDENTIAL_STATE;
  } else {
    environment.LONGO_CREDENTIAL_STATE = "missing-v1";
    if (environment[expectedCredential] !== undefined) {
      throw new Error("A missing-credential Product Host launch cannot carry its active Provider credential");
    }
  }
  return environment;
}

export function productSessionDirectory(
  inherited: NodeJS.ProcessEnv,
  userDataDirectory: string,
): string {
  return retainedOrDefault(
    inherited.LONGO_SESSION_DIRECTORY,
    join(userDataDirectory, PRODUCT_STATE_DIRECTORY, "sessions"),
  );
}

export function productManagedWorktreeDirectory(
  inherited: NodeJS.ProcessEnv,
  userDataDirectory: string,
): string {
  return join(productSessionDirectory(inherited, userDataDirectory), "..", "worktrees");
}

function smokeLoopbackProviderBaseUrl(environment: NodeJS.ProcessEnv): string | undefined {
  if (environment.LONGO_DESKTOP_SMOKE?.trim().length === 0
    || environment.LONGO_DESKTOP_SMOKE === undefined) return undefined;
  const candidate = environment.LONGO_BASE_URL?.trim();
  if (candidate === undefined || candidate.length === 0) return undefined;
  try {
    const parsed = new URL(candidate);
    if (parsed.protocol !== "http:" || parsed.hostname !== "127.0.0.1"
      || parsed.port.length === 0 || parsed.username.length > 0 || parsed.password.length > 0
      || parsed.search.length > 0 || parsed.hash.length > 0) return undefined;
    return candidate;
  } catch {
    return undefined;
  }
}

function credentialEnvironmentName(provider: ProductConfigurationView["provider"]): string {
  return provider === "openai" ? "OPENAI_API_KEY"
    : provider === "openai-compatible" ? "OPENAI_COMPATIBLE_API_KEY"
      : provider === "zhipu" ? "ZHIPU_API_KEY" : "DEEPSEEK_API_KEY";
}

function retainedOrDefault(value: string | undefined, fallback: string): string {
  const exact = value?.trim();
  return exact === undefined || exact.length === 0 ? fallback : exact;
}
