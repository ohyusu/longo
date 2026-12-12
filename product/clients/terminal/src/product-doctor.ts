import { constants } from "node:fs";
import { access, lstat, stat } from "node:fs/promises";
import { homedir } from "node:os";
import { resolve } from "node:path";
import type { Writable } from "node:stream";
import { bundledRuntimeLaunch, type BundledRuntimeLaunch } from "./args.js";
import {
  availableProductProviders,
  JavaProductConfigurationStore,
  type ProductConfig,
  type ProductConfigCandidate,
  type ProductConfigurationStore,
  type ProductCredentialStore,
  productEnvironmentCredential,
  useStoredProviderCredential,
  providerApiKeyEnvironment,
  productSelectionEnvironment,
} from "./product-config.js";

const DOCTOR_CREDENTIAL = "longo-doctor-offline-placeholder";
const MAX_CREDENTIAL_CHARACTERS = 16_384;
const MAX_DIAGNOSTIC_CHARACTERS = 4_096;
const RUNTIME_DEADLINE_MILLISECONDS = 10_000;

type DoctorCheckStatus = "pass" | "warn" | "fail" | "skip";
type DoctorResultStatus = "ready" | "attention" | "failed";

export interface ProductDoctorCommand {
  readonly json: boolean;
  readonly checkCredential: boolean;
}

export interface ProductRuntimeProbeOptions {
  readonly command: string;
  readonly args?: readonly string[];
  readonly cwd: string;
  readonly environment: Readonly<Record<string, string>>;
}

export interface ProductRuntimeProbeResult {
  readonly runtimeVersion: string;
  readonly sessionStateValidated: true;
}

export type ProductRuntimeProbe = (
  options: ProductRuntimeProbeOptions,
) => Promise<ProductRuntimeProbeResult>;

export interface ProductDoctorOptions {
  readonly environment?: Readonly<NodeJS.ProcessEnv>;
  readonly configPath?: string;
  readonly configurationStore?: ProductConfigurationStore;
  readonly credentialStore?: ProductCredentialStore;
  readonly output?: Writable;
  readonly runtimePath?: string;
  readonly runtimeArgs?: readonly string[];
  readonly runtimeProbe?: ProductRuntimeProbe;
  readonly cwd?: string;
}

interface DoctorCheck {
  readonly id: string;
  readonly label: string;
  readonly status: DoctorCheckStatus;
  readonly summary: string;
  readonly remediation?: string;
}

interface DoctorReport {
  readonly schemaVersion: 1;
  readonly product: "Longo Code";
  readonly status: DoctorResultStatus;
  readonly scope: {
    readonly offline: true;
    readonly networkRequestPerformed: false;
    readonly modelStarted: false;
    readonly localSessionStateValidated: boolean;
    readonly credentialStoreInspectionRequested: boolean;
    readonly credentialStoreReadPerformed: boolean;
  };
  readonly checks: readonly DoctorCheck[];
}

interface SelectedProduct {
  readonly config: ProductConfig;
}

/**
 * Runs a secret-safe offline product preflight. The real Runtime is initialized
 * with a fixed unusable placeholder, so its Java configuration validation is
 * exercised without forwarding a provider credential or starting a model.
 */
export async function runProductDoctor(
  command: ProductDoctorCommand,
  options: ProductDoctorOptions = {},
): Promise<0 | 1> {
  const environment = options.environment ?? process.env;
  const output = options.output ?? process.stdout;
  const cwd = resolve(options.cwd ?? process.cwd());
  const checks: DoctorCheck[] = [];

  let config: ProductConfig | undefined;
  let configuration: ProductConfigurationStore | undefined;
  try {
    configuration = options.configurationStore ?? new JavaProductConfigurationStore({
      environment,
      ...(options.configPath === undefined ? {} : { configPath: options.configPath }),
    });
    config = await configuration.read();
    checks.push(config === undefined
      ? pass("config", "Product configuration", "No configuration file is present")
      : pass(
        "config",
        "Product configuration",
        "Java-authoritative owner-only configuration loaded",
      ));
  } catch (cause) {
    checks.push(fail(
      "config",
      "Product configuration",
      safeMessage(cause, "Configuration could not be read"),
      "Repair its ownership, mode, or schema, then run `longo configure`",
    ));
  }

  const selection = await selectProduct(environment, config, configuration, checks);
  checks.push(pass(
    "provider-packs",
    "Provider packs",
    `${availableProductProviders().join(", ")} installed`,
  ));

  const runtime = await checkRuntimeArtifact(options, checks);
  const workspaceAvailable = await checkWorkspace(environment, cwd, checks);
  let localSessionStateValidated = false;

  const credentialStoreRead = await checkCredential(
    selection,
    environment,
    options.credentialStore,
    command.checkCredential,
    checks,
  );

  if (environment.LONGO_EXECUTION_MODE !== undefined && environment.LONGO_EXECUTION_MODE !== "local") {
    checks.push(fail("runtime", "Runtime preflight", "Offline doctor cannot validate a Managed or unknown execution mode",
      "Verify the selected execution mode and the Managed service separately"));
  } else if (selection === undefined || runtime === undefined || !workspaceAvailable) {
    checks.push(skip(
      "runtime",
      "Runtime preflight",
      "Skipped until product selection, package Runtime, and workspace checks pass",
    ));
  } else {
    const runtimeEnvironment = doctorRuntimeEnvironment(environment, selection.config);
    try {
      const preflight = await (options.runtimeProbe ?? probeRuntime)({
        command: runtime.command,
        args: runtime.args,
        cwd,
        environment: runtimeEnvironment,
      });
      localSessionStateValidated = preflight.sessionStateValidated;
      checks.push(pass(
        "runtime",
        "Runtime preflight",
        `Offline protocol and session-state checks passed (${bounded(preflight.runtimeVersion, 128)})`,
      ));
    } catch (cause) {
      checks.push(fail(
        "runtime",
        "Runtime preflight",
        safeMessage(cause, "Bundled Runtime rejected the product configuration"),
        "Apply the reported configuration fix and rerun `longo doctor`",
      ));
    }
  }

  const report = Object.freeze<DoctorReport>({
    schemaVersion: 1,
    product: "Longo Code",
    status: resultStatus(checks),
    scope: Object.freeze({
      offline: true,
      networkRequestPerformed: false,
      modelStarted: false,
      localSessionStateValidated,
      credentialStoreInspectionRequested: command.checkCredential,
      credentialStoreReadPerformed: credentialStoreRead,
    }),
    checks: Object.freeze(checks),
  });
  output.write(command.json ? `${JSON.stringify(report, null, 2)}\n` : renderText(report));
  return report.status === "failed" ? 1 : 0;
}

async function selectProduct(
  environment: Readonly<NodeJS.ProcessEnv>,
  config: ProductConfig | undefined,
  configuration: ProductConfigurationStore | undefined,
  checks: DoctorCheck[],
): Promise<SelectedProduct | undefined> {
  const provider = optionalText(environment.LONGO_PROVIDER);
  const model = optionalText(environment.LONGO_MODEL);
  if ((provider === undefined) !== (model === undefined)) {
    checks.push(fail(
      "selection",
      "Product selection",
      "LONGO_PROVIDER and LONGO_MODEL must be supplied together",
      "Set both LONGO_PROVIDER and LONGO_MODEL, or unset both",
    ));
    return undefined;
  }
  if (provider !== undefined && model !== undefined) {
    if (configuration === undefined) {
      checks.push(fail(
        "selection",
        "Product selection",
        "Java Product configuration validation is unavailable",
        "Reinstall the complete Longo Code distribution",
      ));
      return undefined;
    }
    const effort = optionalText(
      environment.LONGO_DEEPSEEK_REASONING_EFFORT,
    );
    const candidate: ProductConfigCandidate = {
      provider,
      model,
      ...(effort === undefined ? {} : { deepseekReasoningEffort: effort }),
      ...(provider === "openai-compatible" ? {
        baseUrl: optionalText(environment.LONGO_BASE_URL) ?? "",
        wireApi: "responses",
      } : {}),
    };
    try {
      const selected = await configuration.validate(candidate);
      checks.push(pass(
        "selection",
        "Product selection",
        `${selected.provider}/${selected.model} from environment`,
      ));
      return { config: selected };
    } catch (cause) {
      checks.push(fail(
        "selection",
        "Product selection",
        safeMessage(cause, "Environment selection is invalid"),
        "Use an installed Provider pack and a portable model ID",
      ));
      return undefined;
    }
  }
  if (config === undefined) {
    checks.push(fail(
      "selection",
      "Product selection",
      "No provider and model are configured",
      "Run `longo configure`",
    ));
    return undefined;
  }
  checks.push(pass(
    "selection",
    "Product selection",
    `${config.provider}/${config.model} from product configuration`,
  ));
  return { config };
}

async function checkRuntimeArtifact(
  options: ProductDoctorOptions,
  checks: DoctorCheck[],
): Promise<BundledRuntimeLaunch | undefined> {
  try {
    const runtime = options.runtimePath === undefined
      ? bundledRuntimeLaunch(false, options.environment ?? process.env)
      : { command: options.runtimePath, args: [] };
    const metadata = await lstat(runtime.command);
    if (!metadata.isFile() || metadata.isSymbolicLink()) {
      throw new Error("Bundled Runtime launcher is not a real regular file");
    }
    await access(runtime.command, process.platform === "win32" ? constants.F_OK : constants.X_OK);
    checks.push(pass(
      "package",
      "Product package",
      "Bundled Runtime launcher is present and executable",
    ));
    return { command: runtime.command, args: options.runtimeArgs ?? runtime.args };
  } catch {
    checks.push(fail(
      "package",
      "Product package",
      "Bundled Runtime launcher or package configuration is missing, invalid, or not executable",
      "Reinstall the complete Longo Code distribution",
    ));
    return undefined;
  }
}

async function checkWorkspace(
  environment: Readonly<NodeJS.ProcessEnv>,
  cwd: string,
  checks: DoctorCheck[],
): Promise<boolean> {
  const configured = optionalText(environment.LONGO_WORKSPACE);
  try {
    const workspace = resolve(cwd, configured ?? ".");
    const metadata = await stat(workspace);
    if (!metadata.isDirectory()) throw new Error("not a directory");
    await access(workspace, constants.R_OK | constants.W_OK);
    checks.push(pass(
      "workspace",
      "Workspace",
      "Workspace is an accessible readable and writable directory",
    ));
    return true;
  } catch {
    checks.push(fail(
      "workspace",
      "Workspace",
      "Workspace is missing, not a directory, or not readable and writable",
      "Run from the intended project or repair LONGO_WORKSPACE access",
    ));
    return false;
  }
}

async function checkCredential(
  selection: SelectedProduct | undefined,
  environment: Readonly<NodeJS.ProcessEnv>,
  store: ProductCredentialStore | undefined,
  inspectStore: boolean,
  checks: DoctorCheck[],
): Promise<boolean> {
  if (selection === undefined) {
    checks.push(skip(
      "credential",
      "Provider credential",
      "Skipped until a provider is selected",
    ));
    return false;
  }
  const provider = selection.config.provider;
  const keyName = providerApiKeyEnvironment(provider);
  const fromEnvironment = productEnvironmentCredential(environment, provider, selection.config.baseUrl);
  if (fromEnvironment !== undefined) {
    if (!validCredential(fromEnvironment)) {
      checks.push(fail(
        "credential",
        "Provider credential",
        `${keyName} is not a bounded single-line credential`,
        `Replace or unset ${keyName}`,
      ));
      return false;
    }
    checks.push(pass(
      "credential",
      "Provider credential",
      `${keyName} is present and shape-valid; its value was not printed`,
    ));
    return false;
  }
  if (!useStoredProviderCredential(environment, provider)) {
    checks.push(fail("credential", "Provider credential",
      "The provider endpoint override requires an explicit environment credential",
      `Set ${keyName} alongside LONGO_BASE_URL`,
    ));
    return false;
  }
  if (!inspectStore) {
    checks.push(warn(
      "credential",
      "Provider credential",
      "Environment credential is absent; the system credential store was not read",
      `Run \`longo doctor --check-credential\` or \`longo auth status ${provider}\``,
    ));
    return false;
  }
  if (store === undefined) {
    checks.push(fail(
      "credential",
      "Provider credential",
      "No environment credential or supported system credential store is available",
      `Set ${keyName}`,
    ));
    return false;
  }
  try {
    const credential = await store.read(provider, selection.config.baseUrl);
    if (credential === undefined) {
      checks.push(fail(
        "credential",
        "Provider credential",
        "No credential is stored for the selected provider",
        `Run \`longo auth login ${provider}\` or set ${keyName}`,
      ));
      return true;
    }
    if (!validCredential(credential)) {
      checks.push(fail(
        "credential",
        "Provider credential",
        "The stored credential is not a bounded single-line value",
        `Run \`longo auth logout ${provider}\`, then log in again`,
      ));
      return true;
    }
    checks.push(pass(
      "credential",
      "Provider credential",
      "A shape-valid system credential is stored; its value was not printed",
    ));
    return true;
  } catch {
    checks.push(fail(
      "credential",
      "Provider credential",
      "System credential lookup failed",
      `Run \`longo auth status ${provider}\` after repairing credential-store access`,
    ));
    return true;
  }
}

function doctorRuntimeEnvironment(
  base: Readonly<NodeJS.ProcessEnv>,
  selected: ProductConfig,
): Readonly<Record<string, string>> {
  const environment: Record<string, string> = {};
  const portableProcessKeys = new Set([
    "HOME",
    "LANG",
    "LC_ALL",
    "PATH",
    "TMPDIR",
    "USER",
    "XDG_STATE_HOME",
  ]);
  const productConfigurationKeys = new Set([
    "LONGO_ARTIFACT_DIRECTORY",
    "LONGO_AVAILABLE_PROVIDERS",
    "LONGO_BASE_URL",
    "LONGO_COMMAND_CONTAINER_IMAGE",
    "LONGO_COMMAND_CONTAINER_PLATFORM",
    "LONGO_COMMAND_CONTAINER_RUNTIME",
    "LONGO_COMMAND_CONTAINER_WORKSPACE_PATH",
    "LONGO_COMMAND_TIMEOUT_SECONDS",
    "LONGO_DEEPSEEK_REASONING_EFFORT",
    "LONGO_MAX_OUTPUT_TOKENS",
    "LONGO_MODEL",
    "LONGO_MODEL_TIMEOUT_SECONDS",
    "LONGO_EXECUTION_MODE",
    "LONGO_PROVIDER",
    "LONGO_SESSION_DIRECTORY",
    "LONGO_WORKSPACE",
  ]);
  for (const [key, value] of Object.entries(base)) {
    if (value !== undefined
      && (portableProcessKeys.has(key)
        || productConfigurationKeys.has(key))) {
      environment[key] = value;
    }
  }
  for (const provider of ["openai", "deepseek", "anthropic"] as const) {
    delete environment[providerApiKeyEnvironment(provider)];
  }
  Object.assign(environment, productSelectionEnvironment(selected));
  if (selected.provider !== "deepseek") {
    delete environment.LONGO_DEEPSEEK_REASONING_EFFORT;
  }
  environment[providerApiKeyEnvironment(selected.provider)] = DOCTOR_CREDENTIAL;
  return Object.freeze(environment);
}

async function probeRuntime(
  options: ProductRuntimeProbeOptions,
): Promise<ProductRuntimeProbeResult> {
  const { LongoAppClient, spawnAppServer } = await import(
    "@ohyusu/longo-app-client"
  );
  let diagnostics = "";
  const transport = spawnAppServer({
    command: options.command,
    ...(options.args === undefined ? {} : { args: options.args }),
    cwd: options.cwd,
    env: options.environment,
    gracefulExitMilliseconds: 2_000,
    onDiagnostic: (chunk) => {
      diagnostics = boundedTail(diagnostics + chunk, MAX_DIAGNOSTIC_CHARACTERS);
    },
  });
  const client = new LongoAppClient(transport, {
    clientVersion: "longo-doctor/1",
    onDiagnostic: (message) => {
      diagnostics = boundedTail(`${diagnostics}${message}\n`, MAX_DIAGNOSTIC_CHARACTERS);
    },
  });
  try {
    const initialized = client.initialize();
    void initialized.catch(() => undefined);
    const result = await withinDeadline(initialized, RUNTIME_DEADLINE_MILLISECONDS);
    await withinDeadline(
      client.listSessions({ limit: 1, archived: false, cursor: "" }),
      RUNTIME_DEADLINE_MILLISECONDS,
    );
    const shutdown = client.shutdown();
    void shutdown.catch(() => undefined);
    const stopped = await withinDeadline(shutdown, RUNTIME_DEADLINE_MILLISECONDS);
    if (stopped.exit.code !== 0 || stopped.exit.signal !== null) {
      throw new Error("Bundled Runtime did not exit cleanly after its offline handshake");
    }
    return Object.freeze({
      runtimeVersion: result.result.runtimeVersion,
      sessionStateValidated: true,
    });
  } catch (cause) {
    const detail = safeRuntimeDiagnostics(diagnostics);
    throw new Error(
      detail.length === 0
        ? "Bundled Runtime rejected the offline protocol handshake"
        : `Bundled Runtime rejected the offline protocol handshake: ${detail}`,
      { cause },
    );
  } finally {
    await client.close().catch(() => undefined);
  }
}

async function withinDeadline<T>(promise: Promise<T>, milliseconds: number): Promise<T> {
  let cancel = (): void => {};
  try {
    return await Promise.race([
      promise,
      new Promise<T>((_resolve, reject) => {
        const timer = setTimeout(
          () => reject(new Error("Offline Runtime preflight exceeded 10 seconds")),
          milliseconds,
        );
        cancel = () => clearTimeout(timer);
        const unref = (timer as unknown as { unref?: () => void }).unref;
        unref?.call(timer);
      }),
    ]);
  } finally {
    cancel();
  }
}

function validCredential(value: string): boolean {
  return value.length > 0 && value.length <= MAX_CREDENTIAL_CHARACTERS
    && !/[\r\n\0]/u.test(value);
}

function resultStatus(checks: readonly DoctorCheck[]): DoctorResultStatus {
  if (checks.some((check) => check.status === "fail")) return "failed";
  return checks.some((check) => check.status === "warn") ? "attention" : "ready";
}

function renderText(report: DoctorReport): string {
  let rendered = "Longo Code doctor (offline; no model or network request)\n";
  for (const check of report.checks) {
    rendered += `[${check.status.toUpperCase()}] ${check.label}: ${check.summary}\n`;
    if (check.remediation !== undefined) {
      rendered += `       Fix: ${check.remediation}\n`;
    }
  }
  rendered += report.status === "ready"
    ? "Result: ready for local product startup; provider connectivity was not tested.\n"
    : report.status === "attention"
      ? "Result: offline checks passed with attention items; provider connectivity was not tested.\n"
      : "Result: failed; apply the listed fixes before starting Longo Code.\n";
  return rendered;
}

function pass(id: string, label: string, summary: string): DoctorCheck {
  return Object.freeze({ id, label, status: "pass", summary });
}

function warn(
  id: string,
  label: string,
  summary: string,
  remediation: string,
): DoctorCheck {
  return Object.freeze({ id, label, status: "warn", summary, remediation });
}

function fail(
  id: string,
  label: string,
  summary: string,
  remediation: string,
): DoctorCheck {
  return Object.freeze({ id, label, status: "fail", summary, remediation });
}

function skip(id: string, label: string, summary: string): DoctorCheck {
  return Object.freeze({ id, label, status: "skip", summary });
}

function safeMessage(cause: unknown, fallback: string): string {
  const message = cause instanceof Error ? cause.message : fallback;
  return bounded(redactHome(message), 1_536) || fallback;
}

function safeRuntimeDiagnostics(value: string): string {
  return bounded(
    redactHome(value)
      .replaceAll(DOCTOR_CREDENTIAL, "<redacted>")
      .replace(/[\x00-\x08\x0B\x0C\x0E-\x1F\x7F]/gu, "�")
      .trim()
      .replace(/\s+/gu, " "),
    1_536,
  );
}

function redactHome(value: string): string {
  const home = homedir();
  return home.length === 0 ? value : value.replaceAll(home, "~");
}

function bounded(value: string, maximum: number): string {
  return value.length <= maximum ? value : value.slice(0, maximum);
}

function boundedTail(value: string, maximum: number): string {
  return value.length <= maximum ? value : value.slice(value.length - maximum);
}

function optionalText(value: string | undefined): string | undefined {
  const trimmed = value?.trim();
  return trimmed === undefined || trimmed.length === 0 ? undefined : trimmed;
}
