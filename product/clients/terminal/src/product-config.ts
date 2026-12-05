import { createHash } from "node:crypto";
import { existsSync } from "node:fs";
import { userInfo } from "node:os";
import { basename, dirname, isAbsolute, resolve } from "node:path";

const MAX_CONFIG_OUTPUT_BYTES = 65_536;
const MAX_DIAGNOSTIC_BYTES = 4_096;
const MAX_SECRET_CHARACTERS = 16_384;
const CONFIGURATION_DEADLINE_MILLISECONDS = 10_000;
const KEYCHAIN_OPERATION_TIMEOUT_MILLISECONDS = 15_000;
const PROVIDERS = ["deepseek", "openai", "openai-compatible", "zhipu", "anthropic"] as const;
export const DEEPSEEK_PRODUCT_MODELS = [
  "deepseek-flash",
  "deepseek-v4-pro",
  "deepseek-v4-flash",
] as const;
export const ZHIPU_PRODUCT_MODELS = ["glm-5.2", "glm-4.7-flash"] as const;
declare const LONGO_PRODUCT_PROVIDERS:
  readonly string[] | undefined;
const AVAILABLE_PROVIDERS = bundledProductProviders();
const UNCONFIGURED_SENTINEL = "Longo product is not configured.";
const PRODUCT_CONFIGURATION_MAIN =
  "io.github.ohyusu.longo.producthost.configuration.ProductConfigurationMain";

export type ProductProvider = typeof PROVIDERS[number];
export type DeepSeekReasoningEffort = "auto" | "off" | "low" | "high" | "max";

export interface ProductConfig {
  readonly schemaVersion: 1;
  readonly provider: ProductProvider;
  readonly model: string;
  readonly deepseekReasoningEffort?: DeepSeekReasoningEffort;
  readonly baseUrl?: string;
  readonly wireApi?: "responses";
}

export interface ProductConfigCandidate {
  readonly provider: string;
  readonly model: string;
  readonly deepseekReasoningEffort?: string;
  readonly baseUrl?: string;
  readonly wireApi?: string;
}

export interface ProductCredentialStore {
  read(provider: ProductProvider, baseUrl?: string): Promise<string | undefined>;
  login(provider: ProductProvider, baseUrl?: string): Promise<void>;
  remove(provider: ProductProvider, baseUrl?: string): Promise<boolean>;
}

export interface ProductConfigurationStore {
  read(): Promise<ProductConfig | undefined>;
  validate(candidate: ProductConfigCandidate): Promise<ProductConfig>;
  write(candidate: ProductConfigCandidate): Promise<ProductConfig>;
}

export interface ProductConfigurationLaunch {
  readonly command: string;
  readonly args: readonly string[];
}

export interface ProductConfigurationProcessResult {
  readonly exitCode: number;
  readonly stdout: string;
  readonly stderr: string;
}

export type ProductConfigurationRunner = (
  launch: ProductConfigurationLaunch,
  args: readonly string[],
  environment: Readonly<Record<string, string>>,
) => Promise<ProductConfigurationProcessResult>;

/**
 * Thin process client for the Java-owned non-secret configuration boundary.
 * It owns no file I/O, schema rules, model catalog, or publication semantics.
 */
export class JavaProductConfigurationStore implements ProductConfigurationStore {
  private readonly environment: Readonly<Record<string, string>>;
  private readonly launch: ProductConfigurationLaunch;
  private readonly runner: ProductConfigurationRunner;

  constructor(options: {
    readonly environment?: Readonly<NodeJS.ProcessEnv>;
    readonly configPath?: string;
    readonly launch?: ProductConfigurationLaunch;
    readonly runner?: ProductConfigurationRunner;
  } = {}) {
    this.environment = productConfigurationEnvironment(
      options.environment ?? process.env,
      options.configPath,
    );
    this.launch = options.launch ?? bundledProductConfigurationLaunch();
    this.runner = options.runner ?? runProductConfigurationProcess;
  }

  async read(): Promise<ProductConfig | undefined> {
    const output = await this.invoke(["show"]);
    return output === UNCONFIGURED_SENTINEL
      ? undefined
      : decodeAuthoritativeProductConfig(output);
  }

  async validate(candidate: ProductConfigCandidate): Promise<ProductConfig> {
    return decodeAuthoritativeProductConfig(
      await this.invoke(configurationArguments("validate", candidate)),
    );
  }

  async write(candidate: ProductConfigCandidate): Promise<ProductConfig> {
    return decodeAuthoritativeProductConfig(
      await this.invoke(configurationArguments("write", candidate)),
    );
  }

  private async invoke(args: readonly string[]): Promise<string> {
    const result = await this.runner(this.launch, args, this.environment);
    if (result.exitCode !== 0) {
      throw new Error(boundedDiagnostic(result.stderr, "Java Product configuration failed"));
    }
    const output = result.stdout.trim();
    if (Buffer.byteLength(output, "utf8") > MAX_CONFIG_OUTPUT_BYTES) {
      throw new Error("Java Product configuration output exceeds 64 KiB");
    }
    if (output.length === 0) {
      throw new Error("Java Product configuration returned no result");
    }
    return output;
  }
}

export function bundledProductConfigurationLaunch(
  executable = process.execPath,
  platform = process.platform,
): ProductConfigurationLaunch {
  const runtimeRoot = resolve(dirname(executable), "runtime");
  const command = resolve(
    runtimeRoot,
    "jre",
    "bin",
    platform === "win32" ? "java.exe" : "java",
  );
  if (!existsSync(command)) {
    throw new Error(
      `Bundled Java Product configuration entrypoint is missing at ${command}`,
    );
  }
  return Object.freeze({
    command,
    args: Object.freeze([
      "-Xms16m",
      "-Xmx4g",
      "-Xshare:on",
      "-XX:+UseSerialGC",
      "-XX:TieredStopAtLevel=1",
      "-Dfile.encoding=UTF-8",
      "-Djava.awt.headless=true",
      "-cp",
      resolve(runtimeRoot, "lib", "*"),
      PRODUCT_CONFIGURATION_MAIN,
    ]),
  });
}

/** Projects the Java-validated, non-secret selection for every terminal launch path. */
export function productSelectionEnvironment(config: ProductConfig): Readonly<Record<string, string>> {
  return Object.freeze({
    LONGO_PROVIDER: config.provider,
    LONGO_MODEL: config.model,
    ...(config.provider === "deepseek"
      ? { LONGO_DEEPSEEK_REASONING_EFFORT: config.deepseekReasoningEffort ?? "auto" }
      : {}),
    ...(config.provider === "openai-compatible"
      ? { LONGO_BASE_URL: config.baseUrl ?? "" }
      : {}),
  });
}

export async function resolveProductEnvironment(
  base: Readonly<NodeJS.ProcessEnv>,
  config: ProductConfig | undefined,
  credentialStore: ProductCredentialStore | undefined,
): Promise<Readonly<Record<string, string>>> {
  const environment: Record<string, string> = {};
  for (const [key, value] of Object.entries(base)) {
    if (value !== undefined) environment[key] = value;
  }
  for (const provider of PROVIDERS) {
    delete environment[providerApiKeyEnvironment(provider)];
  }
  environment.LONGO_AVAILABLE_PROVIDERS = availableProductProviders().join(",");
  const environmentProvider = optionalText(base.LONGO_PROVIDER);
  const environmentModel = optionalText(base.LONGO_MODEL);
  if ((environmentProvider === undefined) !== (environmentModel === undefined)) {
    throw new Error(
      "LONGO_PROVIDER and LONGO_MODEL must be supplied together",
    );
  }

  let provider: ProductProvider;
  if (environmentProvider !== undefined && environmentModel !== undefined) {
    provider = productProvider(environmentProvider);
    environment.LONGO_PROVIDER = provider;
    environment.LONGO_MODEL = boundedModel(environmentModel);
  } else {
    if (config === undefined) {
      throw new Error(
        "No product configuration exists; run `longo configure` in an interactive terminal",
      );
    }
    provider = config.provider;
    Object.assign(environment, productSelectionEnvironment(config));
  }

  const keyName = providerApiKeyEnvironment(provider);
  const baseUrl = credentialEndpoint(provider, environment.LONGO_BASE_URL);
  if (baseUrl !== undefined) environment.LONGO_BASE_URL = baseUrl;
  let credential = productEnvironmentCredential(base, provider, baseUrl);
  if (credential === undefined && credentialStore !== undefined && useStoredProviderCredential(base, provider)) {
    credential = await credentialStore.read(provider, baseUrl);
  }
  if (credential === undefined) {
    // Desktop onboarding intentionally launches the Java Product Host before
    // a credential exists. Preserve that explicit no-credential state across
    // the terminal launcher boundary instead of turning it into an interactive
    // CLI failure. The Java Host will keep Provider calls closed until setup
    // completes.
    if (base.LONGO_DESKTOP_LAUNCH === "1"
      && base.LONGO_CREDENTIAL_STATE === "missing-v1") {
      delete environment[keyName];
      environment.LONGO_CREDENTIAL_STATE = "missing-v1";
      return Object.freeze(environment);
    }
    if (!useStoredProviderCredential(base, provider)) {
      throw new Error(`Set ${keyName} alongside LONGO_BASE_URL for this provider override`);
    }
    throw new Error(
      `No ${provider} credential is available; run \`longo auth login ${provider}\` or set ${keyName}`,
    );
  }
  if (credential.length > MAX_SECRET_CHARACTERS || /[\r\n\0]/u.test(credential)) {
    throw new Error(`${keyName} is not a bounded single-line credential`);
  }
  environment[keyName] = credential;
  return Object.freeze(environment);
}

export class MacOsKeychainCredentialStore implements ProductCredentialStore {
  private readonly account: string;
  private readonly command: string;
  private readonly operationTimeoutMilliseconds: number;

  constructor(
    account = process.env.USER?.trim() || userInfo().username,
    command = "/usr/bin/security",
    operationTimeoutMilliseconds = KEYCHAIN_OPERATION_TIMEOUT_MILLISECONDS,
  ) {
    if (account.length === 0 || account.length > 256 || /[\r\n\0]/u.test(account)) {
      throw new Error("A bounded local account identity is required for Keychain");
    }
    if (!Number.isSafeInteger(operationTimeoutMilliseconds)
      || operationTimeoutMilliseconds < 1) {
      throw new Error("Keychain operation timeout must be a positive safe integer");
    }
    this.account = account;
    this.command = command;
    this.operationTimeoutMilliseconds = operationTimeoutMilliseconds;
  }

  async read(provider: ProductProvider, baseUrl?: string): Promise<string | undefined> {
    this.requireDarwin();
    const result = await this.capture([
      "find-generic-password",
      "-w",
      "-a",
      this.account,
      "-s",
      keychainService(provider, baseUrl),
    ]);
    if (result.exitCode === 44) return undefined;
    if (result.exitCode !== 0) {
      throw new Error(`macOS Keychain lookup failed with exit ${result.exitCode}`);
    }
    const credential = result.stdout.trim();
    if (credential.length === 0 || credential.length > MAX_SECRET_CHARACTERS
      || /[\r\n\0]/u.test(credential)) {
      throw new Error("macOS Keychain returned an invalid credential");
    }
    return credential;
  }

  async login(provider: ProductProvider, baseUrl?: string): Promise<void> {
    this.requireDarwin();
    const child = Bun.spawn([
      this.command,
      "add-generic-password",
      "-U",
      "-a",
      this.account,
      "-s",
      keychainService(provider, baseUrl),
      "-w",
    ], { stdin: "inherit", stdout: "inherit", stderr: "inherit" });
    const exitCode = await child.exited;
    if (exitCode !== 0) {
      throw new Error(`macOS Keychain login failed with exit ${exitCode}`);
    }
  }

  async remove(provider: ProductProvider, baseUrl?: string): Promise<boolean> {
    this.requireDarwin();
    const result = await this.capture([
      "delete-generic-password",
      "-a",
      this.account,
      "-s",
      keychainService(provider, baseUrl),
    ]);
    if (result.exitCode === 44) return false;
    if (result.exitCode !== 0) {
      throw new Error(`macOS Keychain removal failed with exit ${result.exitCode}`);
    }
    return true;
  }

  private async capture(
    args: readonly string[],
  ): Promise<{ readonly exitCode: number; readonly stdout: string }> {
    const child = Bun.spawn([this.command, ...args], {
      stdin: "ignore",
      stdout: "pipe",
      stderr: "pipe",
    });
    let timedOut = false;
    const timeout = setTimeout(() => {
      timedOut = true;
      child.kill(9);
    }, this.operationTimeoutMilliseconds);
    try {
      const [exitCode, stdout] = await Promise.all([
        child.exited,
        readBounded(child.stdout, MAX_SECRET_CHARACTERS + 1),
        readBounded(child.stderr, MAX_DIAGNOSTIC_BYTES),
      ]);
      if (timedOut) {
        throw new Error(
          `macOS Keychain did not respond within ${this.operationTimeoutMilliseconds}ms`,
        );
      }
      return { exitCode, stdout };
    } catch (failure) {
      try {
        child.kill(9);
      } catch {
        // A child that already exited does not replace the output failure.
      }
      await child.exited.catch(() => undefined);
      throw failure;
    } finally {
      clearTimeout(timeout);
    }
  }

  private requireDarwin(): void {
    if (process.platform !== "darwin") {
      throw new Error(
        "The current product package supports system credential storage on macOS only; use the provider API-key environment variable on this platform",
      );
    }
  }
}

export function productProvider(value: unknown): ProductProvider {
  if (typeof value !== "string" || !PROVIDERS.includes(value as ProductProvider)) {
    throw new Error("Provider must be openai, openai-compatible, zhipu, deepseek or anthropic");
  }
  const provider = value as ProductProvider;
  if (!AVAILABLE_PROVIDERS.includes(provider)) {
    throw new Error(
      `${provider} Provider pack is not installed; available: ${AVAILABLE_PROVIDERS.join(", ")}`,
    );
  }
  return provider;
}

export function availableProductProviders(): readonly ProductProvider[] {
  return AVAILABLE_PROVIDERS;
}

export function providerApiKeyEnvironment(provider: ProductProvider): string {
  switch (provider) {
    case "openai": return "OPENAI_API_KEY";
    case "openai-compatible": return "OPENAI_COMPATIBLE_API_KEY";
    case "zhipu": return "ZHIPU_API_KEY";
    case "deepseek": return "DEEPSEEK_API_KEY";
    case "anthropic": return "ANTHROPIC_API_KEY";
  }
}

function compatibleEndpoint(value: string | undefined): string | undefined {
  const raw = value?.trim();
  if (!raw || raw.length > 2_048 || !/^https?:\/\//iu.test(raw) || /[\s\\?#]/u.test(raw)) return undefined;
  try {
    const url = new URL(raw);
    const loopback = ["localhost", "127.0.0.1", "[::1]"].includes(url.hostname);
    if (url.username || url.password || (url.protocol !== "https:" && !loopback)) return undefined;
    return url.href.replace(/\/+$/u, "");
  } catch {
    return undefined;
  }
}

export function credentialEndpoint(provider: ProductProvider, value: string | undefined): string | undefined {
  if (provider !== "openai-compatible") return undefined;
  const endpoint = compatibleEndpoint(value);
  if (!endpoint) throw new Error("Configure a valid compatible Base URL before using its credential");
  return endpoint;
}

/** A custom override of a built-in provider requires its own explicit environment key. */
export function useStoredProviderCredential(environment: Readonly<NodeJS.ProcessEnv>, provider: ProductProvider): boolean {
  return provider === "openai-compatible" || optionalText(environment.LONGO_BASE_URL) === undefined;
}

export function productEnvironmentCredential(
  environment: Readonly<NodeJS.ProcessEnv>, provider: ProductProvider, baseUrl?: string,
): string | undefined {
  if (provider === "openai-compatible") {
    const target = compatibleEndpoint(baseUrl);
    if (!target || target !== compatibleEndpoint(environment.LONGO_BASE_URL)) return undefined;
  }
  return optionalText(environment[providerApiKeyEnvironment(provider)]);
}

/** Keychain service for the provider and, for custom gateways, its complete endpoint. */
export function keychainService(provider: ProductProvider, baseUrl?: string): string {
  const endpoint = credentialEndpoint(provider, baseUrl);
  return endpoint === undefined ? `longo-${provider}`
    : `longo-${provider}-${createHash("sha256").update(endpoint).digest("hex")}`;
}

function configurationArguments(
  command: "validate" | "write",
  candidate: ProductConfigCandidate,
): readonly string[] {
  const args = [command, "--provider", candidate.provider, "--model", candidate.model];
  if (candidate.deepseekReasoningEffort !== undefined) {
    args.push("--reasoning-effort", candidate.deepseekReasoningEffort);
  }
  if (candidate.baseUrl !== undefined) args.push("--base-url", candidate.baseUrl);
  if (candidate.wireApi !== undefined) args.push("--wire-api", candidate.wireApi);
  return Object.freeze(args);
}

function productConfigurationEnvironment(
  base: Readonly<NodeJS.ProcessEnv>,
  configPath: string | undefined,
): Readonly<Record<string, string>> {
  const environment: Record<string, string> = {};
  const inherited = new Set([
    "APPDATA",
    "LONGO_CONFIG_DIRECTORY",
    "HOME",
    "LANG",
    "LC_ALL",
    "LOCALAPPDATA",
    "PATH",
    "SystemRoot",
    "TEMP",
    "TMP",
    "TMPDIR",
    "USERPROFILE",
    "WINDIR",
    "XDG_CONFIG_HOME",
  ]);
  for (const [key, value] of Object.entries(base)) {
    if (value !== undefined && inherited.has(key)) environment[key] = value;
  }
  environment.LONGO_AVAILABLE_PROVIDERS = AVAILABLE_PROVIDERS.join(",");
  if (configPath !== undefined) {
    if (!isAbsolute(configPath) || basename(configPath) !== "config.json") {
      throw new Error("Product configuration override must be an absolute config.json path");
    }
    environment.LONGO_CONFIG_DIRECTORY = dirname(resolve(configPath));
  }
  return Object.freeze(environment);
}

function decodeAuthoritativeProductConfig(value: string): ProductConfig {
  let decoded: unknown;
  try {
    decoded = JSON.parse(value) as unknown;
  } catch (cause) {
    throw new Error("Java Product configuration returned invalid JSON", { cause });
  }
  if (!isRecord(decoded) || decoded.schemaVersion !== 1) {
    throw new Error("Java Product configuration returned an invalid schema envelope");
  }
  const keys = Object.keys(decoded);
  const provider = decoded.provider;
  const model = decoded.model;
  const effort = decoded.deepseekReasoningEffort;
  const baseUrl = decoded.baseUrl;
  const wireApi = decoded.wireApi;
  if (typeof provider !== "string" || !PROVIDERS.includes(provider as ProductProvider)
    || typeof model !== "string" || model.length === 0 || model.length > 256
    || (effort !== undefined
      && effort !== "auto"
      && effort !== "off"
      && effort !== "low"
      && effort !== "high"
      && effort !== "max")) {
    throw new Error("Java Product configuration returned an invalid transport value");
  }
  if (provider === "openai-compatible"
    && (typeof baseUrl !== "string" || baseUrl.length === 0 || baseUrl.length > 2_048 || wireApi !== "responses")) {
    throw new Error("Java Product configuration returned an invalid compatible endpoint");
  }
  const allowed = provider === "deepseek"
    ? ["deepseekReasoningEffort", "model", "provider", "schemaVersion"]
    : provider === "openai-compatible"
      ? ["baseUrl", "model", "provider", "schemaVersion", "wireApi"]
      : ["model", "provider", "schemaVersion"];
  if (keys.sort().join("\0") !== allowed.join("\0")) {
    throw new Error("Java Product configuration returned unexpected transport fields");
  }
  return Object.freeze({
    schemaVersion: 1,
    provider: provider as ProductProvider,
    model,
    ...(effort === undefined ? {} : { deepseekReasoningEffort: effort }),
    ...(provider === "openai-compatible" ? { baseUrl: baseUrl as string, wireApi: "responses" as const } : {}),
  });
}

async function runProductConfigurationProcess(
  launch: ProductConfigurationLaunch,
  args: readonly string[],
  environment: Readonly<Record<string, string>>,
): Promise<ProductConfigurationProcessResult> {
  const ownedGroup = process.platform !== "win32";
  const child = Bun.spawn([launch.command, ...launch.args, ...args], {
    env: environment,
    stdin: "ignore",
    stdout: "pipe",
    stderr: "pipe",
    detached: ownedGroup,
  });
  const cancellation = new AbortController();
  const stdout = readBounded(child.stdout, MAX_CONFIG_OUTPUT_BYTES, cancellation.signal);
  const stderr = readBounded(child.stderr, MAX_DIAGNOSTIC_BYTES, cancellation.signal);
  let deadline: ReturnType<typeof setTimeout> | undefined;
  try {
    const [exitCode, output, diagnostic] = await Promise.race([
      Promise.all([child.exited, stdout, stderr]),
      new Promise<never>((_resolve, reject) => {
        deadline = setTimeout(() => reject(new Error(
          "Java Product configuration did not complete within "
            + CONFIGURATION_DEADLINE_MILLISECONDS + "ms",
        )), CONFIGURATION_DEADLINE_MILLISECONDS);
      }),
    ]);
    return Object.freeze({ exitCode, stdout: output, stderr: diagnostic });
  } catch (failure) {
    try {
      // The leader may have exited while its descendants still hold our pipes.
      if (ownedGroup) process.kill(-child.pid, "SIGKILL");
      else child.kill(9);
    } catch {
      // Cleanup cannot replace the original timeout, decoding, or output failure.
    }
    cancellation.abort();
    let settled = false;
    void Promise.allSettled([child.exited, stdout, stderr]).then(() => {
      settled = true;
    });
    const cleanupDeadline = performance.now() + 2_000;
    while (performance.now() < cleanupDeadline) {
      let groupActive = false;
      if (ownedGroup) {
        try {
          process.kill(-child.pid, 0);
          groupActive = true;
        } catch (cause) {
          groupActive = (cause as NodeJS.ErrnoException).code !== "ESRCH";
        }
      }
      if (settled && !groupActive) break;
      await new Promise((resolve) => setTimeout(resolve, 10));
    }
    throw failure;
  } finally {
    clearTimeout(deadline);
  }
}

function boundedModel(value: string): string {
  if (value.length > 256 || /[\r\n\0]/u.test(value)) {
    throw new Error("Model is not a bounded single-line value");
  }
  return value;
}

function optionalText(value: string | undefined): string | undefined {
  const trimmed = value?.trim();
  return trimmed === undefined || trimmed.length === 0 ? undefined : trimmed;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function boundedDiagnostic(value: string, fallback: string): string {
  const normalized = value.replace(/[\p{Cc}\p{Cf}]/gu, "�").trim();
  return normalized.length === 0 ? fallback : normalized.slice(0, MAX_DIAGNOSTIC_BYTES);
}

async function readBounded(
  stream: ReadableStream<Uint8Array>,
  maximumBytes: number,
  cancellation?: AbortSignal,
): Promise<string> {
  const reader = stream.getReader();
  const cancel = (): void => { void reader.cancel().catch(() => undefined); };
  cancellation?.addEventListener("abort", cancel, { once: true });
  if (cancellation?.aborted) cancel();
  const decoder = new TextDecoder("utf8", { fatal: true });
  let value = "";
  let bytes = 0;
  try {
    for (;;) {
      const result = await reader.read();
      if (result.done) break;
      bytes += result.value.byteLength;
      if (bytes > maximumBytes) throw new Error("Process output exceeds its safe bound");
      value += decoder.decode(result.value, { stream: true });
    }
    value += decoder.decode();
    return value;
  } finally {
    cancellation?.removeEventListener("abort", cancel);
    reader.releaseLock();
  }
}

function bundledProductProviders(): readonly ProductProvider[] {
  const configured = typeof LONGO_PRODUCT_PROVIDERS === "undefined"
    ? ["deepseek", "openai", "openai-compatible", "zhipu", "anthropic"]
    : LONGO_PRODUCT_PROVIDERS;
  const result: ProductProvider[] = [];
  for (const provider of configured) {
    if (!PROVIDERS.includes(provider as ProductProvider) || result.includes(provider as ProductProvider)) {
      throw new Error("Bundled Product Provider manifest is invalid");
    }
    result.push(provider as ProductProvider);
  }
  if (result.length === 0) throw new Error("Bundled Product Provider manifest is empty");
  return Object.freeze(result);
}
