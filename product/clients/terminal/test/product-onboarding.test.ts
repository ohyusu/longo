import { afterEach, describe, expect, test } from "bun:test";
import { chmod, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { PassThrough, Writable } from "node:stream";
import type {
  DeepSeekReasoningEffort,
  ProductConfig,
  ProductConfigCandidate,
  ProductConfigurationStore,
  ProductCredentialStore,
  ProductProvider,
} from "../src/product-config.js";
import {
  configureInteractively,
  parseTerminalProductCommand,
  prepareProductEnvironment,
  runProductManagementCommand,
} from "../src/product-onboarding.js";

const roots: string[] = [];

afterEach(async () => {
  await Promise.all(roots.splice(0).map((root) =>
    rm(root, { recursive: true, force: true })));
});

describe("product onboarding", () => {
  test("routes code and bounded management commands without a second runtime", () => {
    expect(parseTerminalProductCommand(["code", "--resume"])).toEqual({
      kind: "run",
      argv: ["--resume"],
    });
    expect(parseTerminalProductCommand(["--continue"])).toEqual({
      kind: "run",
      argv: ["--continue"],
    });
    expect(parseTerminalProductCommand(["configure"])).toEqual({
      kind: "configure",
    });
    expect(parseTerminalProductCommand([
      "configure",
      "--provider", "deepseek",
      "--model", "deepseek-v4-pro",
      "--reasoning-effort", "max",
    ])).toEqual({
      kind: "configure",
      config: {
        provider: "deepseek",
        model: "deepseek-v4-pro",
        deepseekReasoningEffort: "max",
      },
    });
    expect(parseTerminalProductCommand(["config", "show"]))
      .toEqual({ kind: "config-show" });
    expect(parseTerminalProductCommand(["auth", "status", "deepseek"]))
      .toEqual({ kind: "auth", action: "status", provider: "deepseek" });
    expect(parseTerminalProductCommand([
      "doctor", "--json", "--check-credential",
    ])).toEqual({ kind: "doctor", json: true, checkCredential: true });
    expect(() => parseTerminalProductCommand(["auth", "export", "deepseek"]))
      .toThrow("login, status or logout");
    expect(() => parseTerminalProductCommand(["doctor", "--online"]))
      .toThrow("Usage: longo doctor");
    expect(() => parseTerminalProductCommand(["configure", "extra"]))
      .toThrow("Unknown configure argument");
  });

  test("loads preferences, performs one interactive system login and injects memory only", async () => {
    const configuration = new FakeProductConfigurationStore({
      schemaVersion: 1,
      provider: "deepseek",
      model: "deepseek-v4-pro",
      deepseekReasoningEffort: "max",
    });
    const store = new FakeCredentialStore();
    const output = new TextOutput();
    const environment = await prepareProductEnvironment({
      environment: {},
      configurationStore: configuration,
      credentialStore: store,
      output,
      interactive: true,
    });

    expect(store.logins).toEqual(["deepseek"]);
    expect(environment.DEEPSEEK_API_KEY).toBe("new-private-value");
    expect(output.text).toContain("never written to Longo config");
    expect(output.text).not.toContain("new-private-value");
  });

  test("first-run setup defaults to DeepSeek V4.1 Flash with automatic reasoning", async () => {
    const configuration = new FakeProductConfigurationStore();
    const output = new TextOutput();
    const input = new PassThrough();
    const configured = configureInteractively({
      configurationStore: configuration,
      input,
      output,
      interactive: true,
    });
    const answers = [10, 20, 30].map((milliseconds) => setTimeout(() => {
      input.write("\n");
    }, milliseconds));
    const config = await configured;
    for (const answer of answers) clearTimeout(answer);
    input.destroy();
    expect(config).toEqual({
      schemaVersion: 1,
      provider: "deepseek",
      model: "deepseek-flash",
      deepseekReasoningEffort: "auto",
    });
    expect(output.text).toContain("first-run setup");
  });

  test("reports and removes credentials without printing their value", async () => {
    const store = new FakeCredentialStore({ deepseek: "private-value" });
    const output = new TextOutput();
    await runProductManagementCommand({
      kind: "auth",
      action: "status",
      provider: "deepseek",
    }, { credentialStore: store, output, interactive: false });
    await runProductManagementCommand({
      kind: "auth",
      action: "logout",
      provider: "deepseek",
    }, { credentialStore: store, output, interactive: false });
    expect(output.text).toContain("configured in the system credential store");
    expect(output.text).toContain("Removed deepseek credential");
    expect(output.text).not.toContain("private-value");
  });

  test("scopes compatible setup, auth and doctor to the selected gateway", async () => {
    const provider = "openai-compatible" as const;
    const first = "https://gateway.invalid/a";
    const second = "https://gateway.invalid/b";
    const config: ProductConfig = { schemaVersion: 1, provider, model: "fixture", baseUrl: first, wireApi: "responses" };
    const stored = new Map<string | undefined, string>([[undefined, "old-unbound-fixture"]]);
    const accesses: Array<string | undefined> = [];
    const store: ProductCredentialStore = {
      read: async (_provider, url) => { accesses.push(url); return stored.get(url); },
      login: async (_provider, url) => { stored.set(url, "scoped-fixture"); },
      remove: async (_provider, url) => stored.delete(url),
    };
    const configuration: ProductConfigurationStore = {
      read: async () => config, validate: async () => config, write: async () => config,
    };
    const options = { credentialStore: store, configurationStore: configuration, environment: {}, output: new TextOutput(), interactive: true };
    await runProductManagementCommand({ kind: "configure", config }, options);
    expect(stored.get(first)).toBe("scoped-fixture");
    const alternative = { ...options, environment: { LONGO_BASE_URL: second } };
    await runProductManagementCommand({ kind: "auth", provider, action: "status" }, alternative);
    expect(options.output.text).toContain("openai-compatible: not configured");
    await runProductManagementCommand({ kind: "auth", provider, action: "login" }, alternative);
    expect(stored.get(second)).toBe("scoped-fixture");
    await runProductManagementCommand({ kind: "auth", provider, action: "logout" }, alternative);
    expect(stored.has(second)).toBeFalse();
    expect(stored.get(first)).toBe("scoped-fixture");
    expect(stored.get(undefined)).toBe("old-unbound-fixture");
    expect((await prepareProductEnvironment({ ...options, environment: {
      OPENAI_COMPATIBLE_API_KEY: "wrong-fixture", LONGO_BASE_URL: second,
    } })).OPENAI_COMPATIBLE_API_KEY).toBe("scoped-fixture");
    const fixture = await doctorFixture();
    const readsBefore = accesses.length;
    expect(await runProductManagementCommand({ kind: "doctor", json: true, checkCredential: true }, {
      ...options, environment: { LONGO_WORKSPACE: fixture.root, OPENAI_COMPATIBLE_API_KEY: "wrong-fixture", LONGO_BASE_URL: second },
      runtimePath: fixture.runtime, runtimeProbe: async () => ({ runtimeVersion: "fixture", sessionStateValidated: true }),
    })).toBe(0);
    expect(accesses.slice(readsBefore)).toEqual([first]);
    expect(accesses).not.toContain(undefined);
    expect(options.output.text).not.toContain("scoped-fixture");
  });

  test("requires a TTY for secret entry and configuration", async () => {
    const store = new FakeCredentialStore();
    await expect(runProductManagementCommand({
      kind: "auth",
      action: "login",
      provider: "deepseek",
    }, { credentialStore: store, interactive: false })).rejects
      .toThrow("interactive terminal");
    await expect(runProductManagementCommand({
      kind: "configure",
    }, { credentialStore: store, interactive: false })).rejects
      .toThrow("interactive terminal");
  });

  test("writes and shows non-secret configuration without a TTY", async () => {
    const configuration = new FakeProductConfigurationStore();
    const output = new TextOutput();
    const parsed = parseTerminalProductCommand([
      "configure",
      "--provider", "deepseek",
      "--model", "deepseek-v4-pro",
      "--reasoning-effort", "max",
    ]);
    if (parsed.kind === "run") throw new Error("Expected management command");
    await runProductManagementCommand(parsed, {
      configurationStore: configuration,
      credentialStore: new FakeCredentialStore(),
      output,
      interactive: false,
    });
    await runProductManagementCommand({ kind: "config-show" }, {
      configurationStore: configuration,
      credentialStore: new FakeCredentialStore(),
      output,
      interactive: false,
    });
    expect(output.text).toContain("deepseek-v4-pro");
    expect(output.text).toContain("no API key was written");
  });

  test("rejects a partial environment selection before creating config", async () => {
    const configuration = new FakeProductConfigurationStore();
    await expect(prepareProductEnvironment({
      environment: { LONGO_PROVIDER: "deepseek" },
      configurationStore: configuration,
      credentialStore: new FakeCredentialStore(),
      interactive: true,
    })).rejects.toThrow("supplied together");
    expect(await configuration.read()).toBeUndefined();
  });

  test("offline doctor never validates Managed as a local runtime", async () => {
    const fixture = await doctorFixture();
    const output = new TextOutput();
    let probed = false;
    const result = await runProductManagementCommand({ kind: "doctor", json: true, checkCredential: false }, {
      environment: { LONGO_WORKSPACE: fixture.root, LONGO_EXECUTION_MODE: "managed" },
      configurationStore: fixture.configuration, runtimePath: fixture.runtime, output, interactive: false,
      runtimeProbe: async () => { probed = true; throw new Error("unexpected runtime"); },
    });
    expect(result).toBe(1);
    expect(output.text).toContain("Offline doctor cannot validate");
    expect(probed).toBeFalse();
  });

  test("doctor uses a placeholder for the real Runtime preflight and never forwards the secret", async () => {
    const fixture = await doctorFixture();
    const output = new TextOutput();
    let runtimeEnvironment: Readonly<Record<string, string>> | undefined;
    const result = await runProductManagementCommand({
      kind: "doctor",
      json: true,
      checkCredential: false,
    }, {
      environment: {
        LONGO_WORKSPACE: fixture.root,
        DEEPSEEK_API_KEY: "private-environment-value",
        AWS_SECRET_ACCESS_KEY: "private-unrelated-value",
        LONGO_PRIVATE_TOKEN: "private-prefixed-value",
      },
      configurationStore: fixture.configuration,
      runtimePath: fixture.runtime,
      runtimeProbe: async (options) => {
        runtimeEnvironment = options.environment;
        return {
          runtimeVersion: "doctor-fixture-runtime",
          sessionStateValidated: true,
        };
      },
      output,
      interactive: false,
    });

    const report = JSON.parse(output.text) as {
      status: string;
      scope: Record<string, boolean>;
      checks: Array<{ id: string; status: string }>;
    };
    expect(result).toBe(0);
    expect(report.status).toBe("ready");
    expect(report.scope.networkRequestPerformed).toBeFalse();
    expect(report.scope.modelStarted).toBeFalse();
    expect(report.scope.localSessionStateValidated).toBeTrue();
    expect(report.scope.credentialStoreReadPerformed).toBeFalse();
    expect(report.checks.find((check) => check.id === "runtime")?.status)
      .toBe("pass");
    expect(runtimeEnvironment?.DEEPSEEK_API_KEY).toBeDefined();
    expect(runtimeEnvironment?.DEEPSEEK_API_KEY)
      .not.toBe("private-environment-value");
    expect(runtimeEnvironment?.AWS_SECRET_ACCESS_KEY).toBeUndefined();
    expect(runtimeEnvironment?.LONGO_PRIVATE_TOKEN).toBeUndefined();
    expect(output.text).not.toContain("private-environment-value");
    expect(output.text).not.toContain("private-unrelated-value");
    expect(output.text).not.toContain("private-prefixed-value");
  });

  test.each(["stored", "environment"])("doctor preserves the compatible endpoint from %s selection", async (source) => {
    const fixture = await doctorFixture();
    const config: ProductConfig = {
      schemaVersion: 1, provider: "openai-compatible", model: "custom-model",
      baseUrl: "https://example.com/custom/v1/", wireApi: "responses",
    };
    const configuration: ProductConfigurationStore = {
      read: async () => source === "stored" ? config : undefined,
      validate: async (candidate) => {
        expect(candidate).toMatchObject({
          provider: config.provider, model: config.model, baseUrl: config.baseUrl, wireApi: "responses",
        });
        return config;
      },
      write: async () => { throw new Error("Doctor must not write configuration"); },
    };
    let probed = false;
    const result = await runProductManagementCommand({
      kind: "doctor", json: true, checkCredential: false,
    }, {
      environment: {
        LONGO_WORKSPACE: fixture.root,
        ...(source === "environment" ? {
          LONGO_PROVIDER: config.provider,
          LONGO_MODEL: config.model,
          LONGO_BASE_URL: config.baseUrl!,
        } : {}),
      },
      configurationStore: configuration,
      runtimePath: fixture.runtime,
      runtimeProbe: async ({ environment }) => {
        probed = true;
        expect(environment.LONGO_PROVIDER).toBe(config.provider);
        expect(environment.LONGO_MODEL).toBe(config.model);
        expect(environment.LONGO_BASE_URL).toBe(config.baseUrl);
        return { runtimeVersion: "doctor-compatible-fixture", sessionStateValidated: true };
      },
      output: new TextOutput(),
      interactive: false,
    });
    expect(result).toBe(0);
    expect(probed).toBeTrue();
  });

  test("reports a missing default bundled Runtime in doctor JSON", async () => {
    const fixture = await doctorFixture();
    await writeFile(join(fixture.root, "EXECUTION_MODES"), "local\nmanaged\n");
    const output = new TextOutput();
    const store = new FakeCredentialStore({ deepseek: "private-doctor-sentinel" });
    const executable = process.execPath;
    let probed = false;
    try {
      process.execPath = join(fixture.root, "longo");
      const result = await runProductManagementCommand({
        kind: "doctor", json: true, checkCredential: false,
      }, {
        environment: { LONGO_WORKSPACE: fixture.root },
        configurationStore: fixture.configuration,
        credentialStore: store,
        runtimeProbe: async () => {
          probed = true;
          throw new Error("Missing package must not start Runtime");
        },
        output,
        interactive: false,
      });
      expect(result).toBe(1);
      const report = JSON.parse(output.text);
      expect(report).toMatchObject({
        schemaVersion: 1, status: "failed",
        scope: { networkRequestPerformed: false, modelStarted: false, credentialStoreReadPerformed: false },
      });
      expect(report.checks).toContainEqual(expect.objectContaining({ id: "package", status: "fail" }));
      expect(report.checks).toContainEqual(expect.objectContaining({ id: "runtime", status: "skip" }));
      expect(probed).toBeFalse();
      expect(store.reads).toEqual([]);
      expect(output.text).not.toContain("private-doctor-sentinel");
    } finally {
      process.execPath = executable;
    }
  });

  test("doctor leaves the credential store untouched unless inspection is explicit", async () => {
    const fixture = await doctorFixture();
    const store = new FakeCredentialStore({ deepseek: "private-store-value" });
    const output = new TextOutput();
    const result = await runProductManagementCommand({
      kind: "doctor",
      json: false,
      checkCredential: false,
    }, {
      environment: { LONGO_WORKSPACE: fixture.root },
      configurationStore: fixture.configuration,
      runtimePath: fixture.runtime,
      runtimeProbe: async () => ({
        runtimeVersion: "doctor-fixture-runtime",
        sessionStateValidated: true,
      }),
      credentialStore: store,
      output,
      interactive: false,
    });

    expect(result).toBe(0);
    expect(store.reads).toEqual([]);
    expect(output.text).toContain("[WARN] Provider credential");
    expect(output.text).toContain("doctor --check-credential");
    expect(output.text).not.toContain("private-store-value");
  });

  test("doctor explicitly checks stored credential shape and fails closed before Runtime when selection is incomplete", async () => {
    const fixture = await doctorFixture();
    const store = new FakeCredentialStore({ deepseek: "private-store-value" });
    const successfulOutput = new TextOutput();
    expect(await runProductManagementCommand({
      kind: "doctor",
      json: true,
      checkCredential: true,
    }, {
      environment: { LONGO_WORKSPACE: fixture.root },
      configurationStore: fixture.configuration,
      runtimePath: fixture.runtime,
      runtimeProbe: async () => ({
        runtimeVersion: "doctor-fixture-runtime",
        sessionStateValidated: true,
      }),
      credentialStore: store,
      output: successfulOutput,
      interactive: false,
    })).toBe(0);
    expect(store.reads).toEqual(["deepseek"]);
    expect(successfulOutput.text).not.toContain("private-store-value");
    expect(JSON.parse(successfulOutput.text).scope)
      .toMatchObject({ credentialStoreReadPerformed: true });

    let probed = false;
    const failedOutput = new TextOutput();
    expect(await runProductManagementCommand({
      kind: "doctor",
      json: true,
      checkCredential: false,
    }, {
      environment: {
        LONGO_PROVIDER: "deepseek",
        LONGO_WORKSPACE: fixture.root,
      },
      configurationStore: fixture.configuration,
      runtimePath: fixture.runtime,
      runtimeProbe: async () => {
        probed = true;
        return {
          runtimeVersion: "unreachable",
          sessionStateValidated: true,
        };
      },
      credentialStore: store,
      output: failedOutput,
      interactive: false,
    })).toBe(1);
    expect(probed).toBeFalse();
    expect(JSON.parse(failedOutput.text).status).toBe("failed");
    expect(failedOutput.text).toContain("supplied together");
  });
});

class FakeCredentialStore implements ProductCredentialStore {
  readonly logins: ProductProvider[] = [];
  readonly reads: ProductProvider[] = [];
  private readonly credentials: Partial<Record<ProductProvider, string>>;

  constructor(credentials: Partial<Record<ProductProvider, string>> = {}) {
    this.credentials = { ...credentials };
  }

  async read(provider: ProductProvider): Promise<string | undefined> {
    this.reads.push(provider);
    return this.credentials[provider];
  }

  async login(provider: ProductProvider): Promise<void> {
    this.logins.push(provider);
    this.credentials[provider] = "new-private-value";
  }

  async remove(provider: ProductProvider): Promise<boolean> {
    const existed = this.credentials[provider] !== undefined;
    delete this.credentials[provider];
    return existed;
  }
}

class TextOutput extends Writable {
  text = "";

  override _write(
    chunk: string | Buffer,
    _encoding: BufferEncoding,
    callback: (error?: Error | null) => void,
  ): void {
    this.text += chunk.toString();
    callback();
  }
}

async function temporaryRoot(): Promise<string> {
  const root = await mkdtemp(join(tmpdir(), "longo-onboarding-"));
  roots.push(root);
  return root;
}

async function doctorFixture(): Promise<{
  readonly root: string;
  readonly configuration: ProductConfigurationStore;
  readonly runtime: string;
}> {
  const root = await temporaryRoot();
  const runtime = join(root, "longo-app-server");
  const configuration = new FakeProductConfigurationStore({
    schemaVersion: 1,
    provider: "deepseek",
    model: "deepseek-v4-pro",
    deepseekReasoningEffort: "max",
  });
  await writeFile(runtime, "fixture", { mode: 0o700 });
  await chmod(runtime, 0o700);
  return { root, configuration, runtime };
}

class FakeProductConfigurationStore implements ProductConfigurationStore {
  private config: ProductConfig | undefined;

  constructor(config?: ProductConfig) {
    this.config = config;
  }

  async read(): Promise<ProductConfig | undefined> {
    return this.config;
  }

  async validate(candidate: ProductConfigCandidate): Promise<ProductConfig> {
    return normalizeCandidate(candidate);
  }

  async write(candidate: ProductConfigCandidate): Promise<ProductConfig> {
    this.config = normalizeCandidate(candidate);
    return this.config;
  }
}

function normalizeCandidate(candidate: ProductConfigCandidate): ProductConfig {
  if (candidate.provider !== "deepseek" && candidate.provider !== "openai") {
    throw new Error("Provider pack is not installed");
  }
  return Object.freeze({
    schemaVersion: 1,
    provider: candidate.provider,
    model: candidate.model,
    ...(candidate.provider === "deepseek"
      ? { deepseekReasoningEffort: normalizeReasoningEffort(candidate.deepseekReasoningEffort) }
      : {}),
  });
}

function normalizeReasoningEffort(value: string | undefined): DeepSeekReasoningEffort {
  if (value === "auto" || value === "off" || value === "low" || value === "high" || value === "max") {
    return value;
  }
  throw new Error("DeepSeek reasoning effort is invalid");
}
