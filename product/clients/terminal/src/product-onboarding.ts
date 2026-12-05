import { createInterface } from "node:readline/promises";
import type { Readable, Writable } from "node:stream";
import {
  availableProductProviders,
  DEEPSEEK_PRODUCT_MODELS,
  ZHIPU_PRODUCT_MODELS,
  JavaProductConfigurationStore,
  MacOsKeychainCredentialStore,
  type ProductConfig,
  type ProductConfigCandidate,
  type ProductConfigurationStore,
  type ProductCredentialStore,
  type ProductProvider,
  productProvider,
  credentialEndpoint,
  productEnvironmentCredential,
  useStoredProviderCredential,
  resolveProductEnvironment,
} from "./product-config.js";
import {
  type ProductDoctorCommand,
  type ProductDoctorOptions,
  runProductDoctor,
} from "./product-doctor.js";

export type TerminalProductCommand =
  | { readonly kind: "run"; readonly argv: readonly string[] }
  | { readonly kind: "configure"; readonly config?: ProductConfigCandidate }
  | { readonly kind: "config-show" }
  | ({ readonly kind: "doctor" } & ProductDoctorCommand)
  | {
    readonly kind: "auth";
    readonly action: "login" | "status" | "logout";
    readonly provider: ProductProvider;
  };

export interface ProductOnboardingOptions {
  readonly environment?: Readonly<NodeJS.ProcessEnv>;
  readonly configPath?: string;
  readonly configurationStore?: ProductConfigurationStore;
  readonly credentialStore?: ProductCredentialStore;
  readonly input?: Readable;
  readonly output?: Writable;
  readonly interactive?: boolean;
}

export function parseTerminalProductCommand(
  argv: readonly string[],
): TerminalProductCommand {
  const first = argv[0];
  if (first === "code") {
    return Object.freeze({ kind: "run", argv: Object.freeze(argv.slice(1)) });
  }
  if (first === "configure") {
    return parseConfigureCommand(argv.slice(1));
  }
  if (first === "config") {
    if (argv.length !== 2 || argv[1] !== "show") {
      throw new Error("Usage: longo config show");
    }
    return Object.freeze({ kind: "config-show" });
  }
  if (first === "auth") {
    if (argv.length !== 3) {
      throw new Error(
        "Usage: longo auth <login|status|logout> <openai|openai-compatible|zhipu|deepseek|anthropic>",
      );
    }
    const action = argv[1];
    if (action !== "login" && action !== "status" && action !== "logout") {
      throw new Error("Auth action must be login, status or logout");
    }
    return Object.freeze({
      kind: "auth",
      action,
      provider: productProvider(argv[2]),
    });
  }
  if (first === "doctor") {
    return parseDoctorCommand(argv.slice(1));
  }
  return Object.freeze({ kind: "run", argv: Object.freeze([...argv]) });
}

export async function prepareProductEnvironment(
  options: ProductOnboardingOptions = {},
): Promise<Readonly<Record<string, string>>> {
  const environment = options.environment ?? process.env;
  const configuration = configurationStore(options, environment);
  const interactive = options.interactive
    ?? (process.stdin.isTTY === true && process.stdout.isTTY === true);
  const output = options.output ?? process.stdout;
  const store = options.credentialStore ?? defaultCredentialStore();
  let config = await configuration.read();
  const providerConfigured = optionalText(
    environment.LONGO_PROVIDER,
  ) !== undefined;
  const modelConfigured = optionalText(
    environment.LONGO_MODEL,
  ) !== undefined;
  if (providerConfigured !== modelConfigured) {
    return resolveProductEnvironment(environment, config, store);
  }
  if (!providerConfigured && config === undefined) {
    if (!interactive) {
      return resolveProductEnvironment(environment, undefined, store);
    }
    config = await configureInteractively({ ...options, configurationStore: configuration });
  }

  const provider = selectedProvider(environment, config);
  const baseUrl = credentialEndpoint(provider, providerConfigured ? environment.LONGO_BASE_URL : config?.baseUrl);
  if (productEnvironmentCredential(environment, provider, baseUrl) === undefined && store !== undefined
    && useStoredProviderCredential(environment, provider)) {
    const existing = await store.read(provider, baseUrl);
    if (existing === undefined && interactive) {
      output.write(
        `No ${provider} credential is stored. macOS Keychain will prompt for it now; the value is never written to Longo config.\n`,
      );
      await store.login(provider, baseUrl);
    }
  }
  return resolveProductEnvironment(environment, config, store);
}

export async function runProductManagementCommand(
  command: Exclude<TerminalProductCommand, { readonly kind: "run" }>,
  options: ProductOnboardingOptions & ProductDoctorOptions = {},
): Promise<0 | 1> {
  const environment = options.environment ?? process.env;
  const output = options.output ?? process.stdout;
  const interactive = options.interactive
    ?? (process.stdin.isTTY === true && process.stdout.isTTY === true);
  const store = options.credentialStore
    ?? (command.kind === "doctor" && !command.checkCredential
      ? undefined
      : defaultCredentialStore());
  if (command.kind === "doctor") {
    return runProductDoctor(command, {
      ...options,
      ...(store === undefined ? {} : { credentialStore: store }),
    });
  }
  if (command.kind === "config-show") {
    const configuration = configurationStore(options, environment);
    const config = await configuration.read();
    output.write(config === undefined
      ? "Longo product is not configured.\n"
      : `${JSON.stringify(config, null, 2)}\n`);
    return 0;
  }
  if (command.kind === "configure") {
    if (command.config === undefined && !interactive) {
      throw new Error("`longo configure` requires an interactive terminal");
    }
    const configuration = configurationStore(options, environment);
    const config = command.config ?? await configureInteractively({
      ...options,
      configurationStore: configuration,
    });
    const stored = command.config === undefined
      ? config as ProductConfig
      : await configuration.write(command.config);
    output.write(
      `Configured ${stored.provider}/${stored.model}; no API key was written to Longo config.\n`,
    );
    const baseUrl = credentialEndpoint(stored.provider, stored.baseUrl);
    if (interactive && store !== undefined && useStoredProviderCredential(environment, stored.provider)
      && productEnvironmentCredential(environment, stored.provider, baseUrl) === undefined
      && await store.read(stored.provider, baseUrl) === undefined) {
      output.write(
        `No ${stored.provider} credential is stored. macOS Keychain will prompt for it now.\n`,
      );
      await store.login(stored.provider, baseUrl);
    }
    return 0;
  }

  if (store === undefined) {
    throw new Error(
      "System credential commands are not available in this package on the current platform; use the provider API-key environment variable",
    );
  }
  const baseUrl = command.provider === "openai-compatible"
    ? credentialEndpoint(command.provider, optionalText(environment.LONGO_BASE_URL)
      ?? (await configurationStore(options, environment).read())?.baseUrl)
    : undefined;
  switch (command.action) {
    case "login":
      if (!interactive) {
        throw new Error("`longo auth login` requires an interactive terminal");
      }
      await store.login(command.provider, baseUrl);
      if (await store.read(command.provider, baseUrl) === undefined) {
        throw new Error("Credential store did not retain the new provider credential");
      }
      output.write(`Stored ${command.provider} credential in the system credential store.\n`);
      return 0;
    case "status":
      output.write(await store.read(command.provider, baseUrl) === undefined
        ? `${command.provider}: not configured\n`
        : `${command.provider}: configured in the system credential store\n`);
      return 0;
    case "logout":
      output.write(await store.remove(command.provider, baseUrl)
        ? `Removed ${command.provider} credential from the system credential store.\n`
        : `${command.provider}: no stored credential existed\n`);
      return 0;
  }
}

function parseDoctorCommand(argv: readonly string[]): TerminalProductCommand {
  let json = false;
  let checkCredential = false;
  for (const argument of argv) {
    switch (argument) {
      case "--json":
        if (json) throw new Error("--json may appear only once");
        json = true;
        break;
      case "--check-credential":
        if (checkCredential) {
          throw new Error("--check-credential may appear only once");
        }
        checkCredential = true;
        break;
      default:
        throw new Error(
          "Usage: longo doctor [--json] [--check-credential]",
        );
    }
  }
  return Object.freeze({ kind: "doctor", json, checkCredential });
}

function parseConfigureCommand(argv: readonly string[]): TerminalProductCommand {
  if (argv.length === 0) return Object.freeze({ kind: "configure" });
  let provider: string | undefined;
  let model: string | undefined;
  let effort: string | undefined;
  let baseUrl: string | undefined;
  for (let index = 0; index < argv.length; index++) {
    const argument = argv[index];
    const value = (): string => {
      const next = argv[++index];
      if (next === undefined || next.length === 0 || next.length > 16_384) {
        throw new Error(`${argument} requires a bounded non-empty value`);
      }
      return next;
    };
    switch (argument) {
      case "--provider":
        if (provider !== undefined) throw new Error("--provider may appear only once");
        provider = value();
        break;
      case "--model":
        if (model !== undefined) throw new Error("--model may appear only once");
        model = value();
        break;
      case "--reasoning-effort":
        if (effort !== undefined) {
          throw new Error("--reasoning-effort may appear only once");
        }
        effort = value();
        break;
      case "--base-url":
        if (baseUrl !== undefined) throw new Error("--base-url may appear only once");
        baseUrl = value();
        break;
      default:
        throw new Error(`Unknown configure argument: ${argument}`);
    }
  }
  const candidate: ProductConfigCandidate = {
    provider: provider ?? "",
    model: model ?? "",
    ...(effort === undefined ? {} : { deepseekReasoningEffort: effort }),
    ...(baseUrl === undefined ? {} : { baseUrl, wireApi: "responses" }),
  };
  return Object.freeze({
    kind: "configure",
    config: Object.freeze(candidate),
  });
}

export async function configureInteractively(
  options: ProductOnboardingOptions = {},
): Promise<ProductConfig> {
  const environment = options.environment ?? process.env;
  const configuration = configurationStore(options, environment);
  const input = options.input ?? process.stdin;
  const output = options.output ?? process.stdout;
  const terminal = createInterface({ input, output, terminal: true });
  try {
    output.write("Longo Code first-run setup\n");
    const provider = await promptProvider(terminal);
    const model = await promptModel(terminal, provider);
    let candidate: ProductConfigCandidate;
    if (provider === "deepseek") {
      const effort = await promptChoice(
        terminal,
        "Reasoning effort [auto/off/low/high/max] (auto): ",
        ["auto", "off", "low", "high", "max"] as const,
        "auto",
      );
      candidate = {
        provider,
        model,
        deepseekReasoningEffort: effort,
      };
    } else if (provider === "openai-compatible") {
      const baseUrl = await promptBaseUrl(terminal);
      candidate = { provider, model, baseUrl, wireApi: "responses" };
    } else {
      candidate = { provider, model };
    }
    return await configuration.write(candidate);
  } finally {
    terminal.close();
  }
}

async function promptBaseUrl(
  terminal: ReturnType<typeof createInterface>,
): Promise<string> {
  for (;;) {
    const answer = (await terminal.question("API Base URL (HTTPS): ")).trim();
    try {
      const url = new URL(answer);
      if (url.protocol === "https:" && url.username.length === 0 && url.password.length === 0
        && url.search.length === 0 && url.hash.length === 0) {
        return answer.replace(/\/+$/u, "");
      }
    } catch {
      // Fall through to the actionable prompt below.
    }
    terminal.write("Enter an HTTPS Base URL without credentials, query parameters, or a fragment.\n");
  }
}

function defaultCredentialStore(): ProductCredentialStore | undefined {
  return process.platform === "darwin"
    ? new MacOsKeychainCredentialStore()
    : undefined;
}

function selectedProvider(
  environment: Readonly<NodeJS.ProcessEnv>,
  config: ProductConfig | undefined,
): ProductProvider {
  const fromEnvironment = optionalText(environment.LONGO_PROVIDER);
  if (fromEnvironment !== undefined) return productProvider(fromEnvironment);
  if (config !== undefined) return config.provider;
  throw new Error("No product provider is configured");
}

async function promptProvider(
  terminal: ReturnType<typeof createInterface>,
): Promise<ProductProvider> {
  const available = availableProductProviders();
  if (available.length === 1) {
    terminal.write(`Provider: ${available[0]} (installed product pack)\n`);
    return available[0]!;
  }
  const label = available.join("/");
  for (;;) {
    const answer = (await terminal.question(
      `Provider [${label}] (${available[0]}): `,
    )).trim() || available[0]!;
    try {
      return productProvider(answer);
    } catch {
      terminal.write(`Choose ${available.join(" or ")}.\n`);
    }
  }
}

async function promptModel(
  terminal: ReturnType<typeof createInterface>,
  provider: ProductProvider,
): Promise<string> {
  const fallback = provider === "deepseek"
    ? DEEPSEEK_PRODUCT_MODELS[0]
    : ["openai", "openai-compatible"].includes(provider) ? "gpt-5.6-terra" : provider === "zhipu" ? ZHIPU_PRODUCT_MODELS[0] : "";
  for (;;) {
    const suffix = fallback.length === 0 ? ": " : ` (${fallback}): `;
    const answer = (await terminal.question(`Model${suffix}`)).trim() || fallback;
    if (answer.length > 0 && answer.length <= 256 && /^[A-Za-z0-9][A-Za-z0-9._:/-]*$/u.test(answer)) return answer;
    terminal.write("Enter a portable provider model ID.\n");
  }
}

function configurationStore(
  options: ProductOnboardingOptions,
  environment: Readonly<NodeJS.ProcessEnv>,
): ProductConfigurationStore {
  return options.configurationStore ?? new JavaProductConfigurationStore({
    environment,
    ...(options.configPath === undefined ? {} : { configPath: options.configPath }),
  });
}

async function promptChoice<const T extends readonly string[]>(
  terminal: ReturnType<typeof createInterface>,
  prompt: string,
  choices: T,
  fallback: T[number],
): Promise<T[number]> {
  for (;;) {
    const answer = (await terminal.question(prompt)).trim() || fallback;
    if (choices.includes(answer)) return answer as T[number];
    terminal.write(`Choose ${choices.join(" or ")}.\n`);
  }
}

function optionalText(value: string | undefined): string | undefined {
  const trimmed = value?.trim();
  return trimmed === undefined || trimmed.length === 0 ? undefined : trimmed;
}
