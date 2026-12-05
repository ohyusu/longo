import { afterEach, describe, expect, test } from "bun:test";
import { chmod, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  JavaProductConfigurationStore,
  keychainService,
  MacOsKeychainCredentialStore,
  type ProductConfigurationProcessResult,
  type ProductConfigurationRunner,
  type ProductCredentialStore,
  type ProductProvider,
  resolveProductEnvironment,
} from "../src/product-config.js";

const roots: string[] = [];
const launch = Object.freeze({ command: "/java", args: Object.freeze(["product-config"]) });

afterEach(async () => {
  await Promise.all(roots.splice(0).map((root) =>
    rm(root, { recursive: true, force: true })));
});

describe("Java-owned product configuration client", () => {
  test("accepts every Java-authoritative DeepSeek reasoning effort", async () => {
    for (const effort of ["auto", "off", "low", "high", "max"] as const) {
      const configured = {
        schemaVersion: 1 as const,
        provider: "deepseek" as const,
        model: "deepseek-v4-flash",
        deepseekReasoningEffort: effort,
      };
      const store = storeWith(async () => result(JSON.stringify(configured)));
      await expect(store.read()).resolves.toEqual(configured);
    }
  });

  test("routes show, validate and write through one exact Java process boundary", async () => {
    const calls: Array<{
      readonly args: readonly string[];
      readonly environment: Readonly<Record<string, string>>;
    }> = [];
    const configured = JSON.stringify({
      schemaVersion: 1,
      provider: "deepseek",
      model: "deepseek-v4-pro",
      deepseekReasoningEffort: "max",
    });
    const runner: ProductConfigurationRunner = async (_launch, args, environment) => {
      calls.push({ args: [...args], environment });
      return result(args[0] === "show" && calls.length === 1
        ? "Longo product is not configured.\n"
        : `${configured}\n`);
    };
    const store = new JavaProductConfigurationStore({
      environment: {
        PATH: "/usr/bin",
        DEEPSEEK_API_KEY: "credential-canary-never-forward",
        LONGO_PRIVATE_TOKEN: "private-canary-never-forward",
      },
      configPath: "/tmp/longo-config/config.json",
      launch,
      runner,
    });

    expect(await store.read()).toBeUndefined();
    expect(await store.validate({
      provider: "deepseek",
      model: "deepseek-v4-pro",
      deepseekReasoningEffort: "max",
    })).toEqual(JSON.parse(configured));
    expect(await store.write({
      provider: "deepseek",
      model: "deepseek-v4-pro",
      deepseekReasoningEffort: "max",
    })).toEqual(JSON.parse(configured));
    expect(calls.map((call) => call.args)).toEqual([
      ["show"],
      ["validate", "--provider", "deepseek", "--model", "deepseek-v4-pro", "--reasoning-effort", "max"],
      ["write", "--provider", "deepseek", "--model", "deepseek-v4-pro", "--reasoning-effort", "max"],
    ]);
    expect(calls[0]?.environment.LONGO_CONFIG_DIRECTORY)
      .toBe("/tmp/longo-config");
    expect(calls[0]?.environment.LONGO_AVAILABLE_PROVIDERS)
      .toContain("deepseek");
    expect(calls[0]?.environment.DEEPSEEK_API_KEY).toBeUndefined();
    expect(calls[0]?.environment.LONGO_PRIVATE_TOKEN).toBeUndefined();
  });

  test("fails closed on Java rejection and malformed transport output", async () => {
    const rejected = storeWith(async () => result("", "catalog rejected\n", 2));
    await expect(rejected.write({ provider: "deepseek", model: "unlisted" }))
      .rejects.toThrow("catalog rejected");

    const malformed = storeWith(async () => result(JSON.stringify({
      schemaVersion: 1,
      provider: "deepseek",
      model: "deepseek-v4-pro",
      deepseekReasoningEffort: "high",
      surprise: true,
    })));
    await expect(malformed.read()).rejects.toThrow("unexpected transport fields");
    expect(() => new JavaProductConfigurationStore({
      configPath: "relative/config.json",
      launch,
      runner: async () => result(""),
    })).toThrow("absolute config.json");
  });

  test("resolves an atomic selection and injects only the selected credential", async () => {
    const store = new FakeCredentialStore({ deepseek: "private-value" });
    const resolved = await resolveProductEnvironment({}, {
      schemaVersion: 1,
      provider: "deepseek",
      model: "deepseek-v4-pro",
      deepseekReasoningEffort: "max",
    }, store);
    expect(resolved.LONGO_PROVIDER).toBe("deepseek");
    expect(resolved.LONGO_MODEL).toBe("deepseek-v4-pro");
    expect(resolved.LONGO_DEEPSEEK_REASONING_EFFORT).toBe("max");
    expect(resolved.DEEPSEEK_API_KEY).toBe("private-value");
    expect(store.reads).toEqual(["deepseek"]);

    await expect(resolveProductEnvironment({
      LONGO_PROVIDER: "deepseek",
    }, undefined, store)).rejects.toThrow("supplied together");
  });

  test("injects only the selected Zhipu credential", async () => {
    const store = new FakeCredentialStore({ zhipu: "private-zhipu-value", openai: "not-selected" });
    const resolved = await resolveProductEnvironment({}, {
      schemaVersion: 1,
      provider: "zhipu",
      model: "glm-5.2",
    }, store);

    expect(resolved.LONGO_PROVIDER).toBe("zhipu");
    expect(resolved.LONGO_MODEL).toBe("glm-5.2");
    expect(resolved.ZHIPU_API_KEY).toBe("private-zhipu-value");
    expect(resolved.OPENAI_API_KEY).toBeUndefined();
    expect(store.reads).toEqual(["zhipu"]);
  });

  test("environment selection and credential override persisted preferences", async () => {
    const store = new FakeCredentialStore({ deepseek: "not-selected" });
    const resolved = await resolveProductEnvironment({
      LONGO_PROVIDER: "anthropic",
      LONGO_MODEL: "claude-explicit",
      ANTHROPIC_API_KEY: "environment-secret",
      DEEPSEEK_API_KEY: "unselected-secret",
      OPENAI_API_KEY: "unselected-secret",
    }, {
      schemaVersion: 1,
      provider: "deepseek",
      model: "deepseek-v4-pro",
      deepseekReasoningEffort: "max",
    }, store);
    expect(resolved.ANTHROPIC_API_KEY).toBe("environment-secret");
    expect(resolved.DEEPSEEK_API_KEY).toBeUndefined();
    expect(resolved.OPENAI_API_KEY).toBeUndefined();
    expect(store.reads).toEqual([]);
  });

  test("binds a compatible credential to the complete gateway URL", async () => {
    const provider = "openai-compatible" as const;
    const endpoint = "https://gateway.invalid/tenant/a";
    const other = "https://gateway.invalid/tenant/b";
    const configured = { schemaVersion: 1 as const, provider, model: "fixture", baseUrl: endpoint };
    const slot = keychainService(provider, endpoint);
    expect(slot).toBe(keychainService(provider, "https://GATEWAY.invalid:443/tenant/a/"));
    expect(slot).not.toBe("longo-openai-compatible");
    for (const url of [other, "https://gateway.invalid:9443/tenant/a", "https://different.invalid/tenant/a"]) {
      expect(keychainService(provider, url)).not.toBe(slot);
    }
    for (const url of [undefined, "http://gateway.invalid", "https://user@host.invalid/v1", endpoint + "?query"]) {
      expect(() => keychainService(provider, url)).toThrow();
    }
    const reads: Array<string | undefined> = [];
    const store: ProductCredentialStore = {
      read: async (_provider, baseUrl) => {
        reads.push(baseUrl);
        return baseUrl === endpoint ? "stored-fixture-a" : undefined;
      },
      login: async () => { throw new Error("unexpected login"); },
      remove: async () => { throw new Error("unexpected remove"); },
    };
    const explicit = { LONGO_BASE_URL: "https://GATEWAY.invalid:443/tenant/a/", OPENAI_COMPATIBLE_API_KEY: "explicit-fixture-a" };
    expect((await resolveProductEnvironment(explicit, configured, store)).OPENAI_COMPATIBLE_API_KEY).toBe("explicit-fixture-a");
    expect(reads).toEqual([]);
    expect((await resolveProductEnvironment({ OPENAI_COMPATIBLE_API_KEY: "unbound-fixture" }, configured, store))
      .OPENAI_COMPATIBLE_API_KEY).toBe("stored-fixture-a");
    await expect(resolveProductEnvironment(explicit, { ...configured, baseUrl: other }, store)).rejects.toThrow("No openai-compatible credential");
    expect(reads).toEqual([endpoint, other]);
  });

  test("requires an explicit key when overriding a built-in provider endpoint", async () => {
    const environment = { LONGO_PROVIDER: "deepseek", LONGO_MODEL: "fixture", LONGO_BASE_URL: "https://gateway.invalid/v1" };
    const store = new FakeCredentialStore({ deepseek: "default-fixture" });
    await expect(resolveProductEnvironment(environment, undefined, store)).rejects.toThrow("DEEPSEEK_API_KEY");
    expect((await resolveProductEnvironment({ ...environment, DEEPSEEK_API_KEY: "explicit-fixture" }, undefined, store))
      .DEEPSEEK_API_KEY).toBe("explicit-fixture");
    expect(store.reads).toEqual([]);
  });

  test("fails closed with an actionable credential command", async () => {
    const store = new FakeCredentialStore({});
    await expect(resolveProductEnvironment({}, {
      schemaVersion: 1,
      provider: "deepseek",
      model: "deepseek-v4-pro",
      deepseekReasoningEffort: "max",
    }, store)).rejects.toThrow("longo auth login deepseek");
    await expect(resolveProductEnvironment({
      LONGO_PROVIDER: "deepseek",
      LONGO_MODEL: "deepseek-v4-pro",
      DEEPSEEK_API_KEY: "line-one\nline-two",
    }, undefined, store)).rejects.toThrow("single-line credential");
  });

  test("preserves the Desktop missing-credential boundary without forwarding stale keys", async () => {
    const resolved = await resolveProductEnvironment({
      LONGO_DESKTOP_LAUNCH: "1",
      LONGO_CREDENTIAL_STATE: "missing-v1",
      LONGO_PROVIDER: "deepseek",
      LONGO_MODEL: "deepseek-v4-flash",
      DEEPSEEK_API_KEY: "",
      OPENAI_API_KEY: "stale-openai",
    }, undefined, new FakeCredentialStore({}));
    expect(resolved.LONGO_CREDENTIAL_STATE).toBe("missing-v1");
    expect(resolved.DEEPSEEK_API_KEY).toBeUndefined();
    expect(resolved.OPENAI_API_KEY).toBeUndefined();
  });

  test("uses exact no-shell Keychain argv and keeps the secret off argv", async () => {
    if (process.platform !== "darwin") return;
    const root = await temporaryRoot();
    const executable = join(root, "fake-security");
    const argumentsFile = `${executable}.args`;
    await writeFile(executable, `#!/bin/sh
printf '%s\\n' "$@" > "$0.args"
if [ "$1" = find-generic-password ]; then printf '%s\\n' private-value; fi
`, { mode: 0o700 });
    await chmod(executable, 0o700);
    const store = new MacOsKeychainCredentialStore("local-account", executable);

    await store.login("deepseek");
    const loginArguments = (await readFile(argumentsFile, "utf8")).trim().split("\n");
    expect(loginArguments).toEqual([
      "add-generic-password", "-U", "-a", "local-account",
      "-s", "longo-deepseek", "-w",
    ]);
    expect(loginArguments).not.toContain("private-value");
    expect(await store.read("deepseek")).toBe("private-value");
    expect(keychainService("deepseek")).toBe("longo-deepseek");
  });

  test("bounds a non-responsive Keychain lookup and terminates its process", async () => {
    if (process.platform !== "darwin") return;
    const root = await temporaryRoot();
    const executable = join(root, "stalled-security");
    await writeFile(executable, `#!/usr/bin/env bun
setInterval(() => {}, 1_000);
`, { mode: 0o700 });
    await chmod(executable, 0o700);
    const store = new MacOsKeychainCredentialStore("local-account", executable, 25);
    const started = Date.now();

    await expect(store.read("deepseek"))
      .rejects.toThrow("macOS Keychain did not respond within 25ms");
    expect(Date.now() - started).toBeLessThan(1_000);
  });
});

function result(
  stdout: string,
  stderr = "",
  exitCode = 0,
): ProductConfigurationProcessResult {
  return Object.freeze({ exitCode, stdout, stderr });
}

function storeWith(runner: ProductConfigurationRunner): JavaProductConfigurationStore {
  return new JavaProductConfigurationStore({ launch, runner });
}

class FakeCredentialStore implements ProductCredentialStore {
  readonly reads: ProductProvider[] = [];
  private readonly credentials: Partial<Record<ProductProvider, string>>;

  constructor(credentials: Partial<Record<ProductProvider, string>>) {
    this.credentials = { ...credentials };
  }

  async read(provider: ProductProvider): Promise<string | undefined> {
    this.reads.push(provider);
    return this.credentials[provider];
  }

  async login(provider: ProductProvider): Promise<void> {
    this.credentials[provider] = "new-private-value";
  }

  async remove(provider: ProductProvider): Promise<boolean> {
    const existed = this.credentials[provider] !== undefined;
    delete this.credentials[provider];
    return existed;
  }
}

async function temporaryRoot(): Promise<string> {
  const root = await mkdtemp(join(tmpdir(), "longo-product-config-client-"));
  roots.push(root);
  return root;
}
