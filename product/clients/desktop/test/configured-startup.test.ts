import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { createContext, runInContext } from "node:vm";
import * as ts from "typescript";
import type { ProductConfigurationView } from "@ohyusu/longo-app-client/platform";
import { credentialEnvironmentName } from "../main/product-credential-scope.js";
import { productHostEnvironment } from "../main/product-host-environment.js";
import { DesktopCredentialStoreAccessError } from "../main/secure-credential-store.js";

const main = ts.createSourceFile("main.ts", readFileSync(new URL("../main/index.ts", import.meta.url), "utf8"),
  ts.ScriptTarget.Latest, true);
const functions = ["prepareProductStartup", "javaHostProcessEnvironment", "hasProductCredential", "javaHostCredentialEnvironment"].map(name => {
  const statement = main.statements.find(node => ts.isFunctionDeclaration(node) && node.name?.text === name);
  assert.ok(statement, name);
  return statement.getText(main);
});
const program = ts.transpileModule([
  "let initialOnboardingConfiguration;",
  ...functions,
  "({ prepareProductStartup, javaHostProcessEnvironment })",
].join("\n"), { compilerOptions: { target: ts.ScriptTarget.ES2022 } }).outputText;

interface Startup {
  prepareProductStartup(): Promise<{ onboardingRequired: boolean; configuration?: ProductConfigurationView }>;
  javaHostProcessEnvironment(workspace: string, selected?: ProductConfigurationView): Promise<NodeJS.ProcessEnv>;
}

function fixture() {
  let model = "saved-model";
  let endpoint = "https://first.example.invalid/v1";
  const keys = new Map([[endpoint, "initial-test-key"]]);
  let configurationReads = 0;
  let beforeRead: (() => void) | undefined;
  const credentialReads: string[] = [];
  const api = runInContext(program, createContext({
    isProviderOnboardingSmoke: () => false,
    productEnvironmentConfiguration: () => undefined,
    resolveConfigurationLaunch: () => ({}),
    getProductConfiguration: async () => {
      configurationReads += 1;
      return { supported: true, value: {
        provider: "openai-compatible", model, reasoningEffort: "", baseUrl: endpoint, credentialConfigured: keys.has(endpoint),
      } };
    },
    supported: (value: unknown) => ({ supported: true, value }),
    environmentCredentialConfigured: () => false,
    desktopCredentialStore: (_provider: string, url: string) => ({ has: async () => keys.has(url) }),
    productProviderCredential: async (_provider: string, url: string) => {
      credentialReads.push(url);
      beforeRead?.();
      beforeRead = undefined;
      return keys.get(url);
    },
    credentialEnvironmentName, productHostEnvironment,
    process: { env: {} },
    app: { getPath: () => "/test" },
    PRODUCT_PROVIDERS: ["openai-compatible"], BUNDLED_PRODUCT_PROVIDERS: "openai-compatible",
  })) as Startup;
  return { api, credentialReads, configurationReads: () => configurationReads,
    beforeRead: (action: () => void) => { beforeRead = action; },
    removeCredential: () => { keys.delete(endpoint); },
    replaceCredential: () => { keys.set(endpoint, "replacement-test-key"); },
    saveSettings: () => {
      model = "replacement-model"; endpoint = "https://second.example.invalid/v1";
      keys.set(endpoint, "other-endpoint-test-key");
    } };
}

test("a configured launch reuses the Java selection and checks for credential removal at spawn", async () => {
  const f = fixture();
  const initial = await f.api.prepareProductStartup();
  assert.equal(initial.onboardingRequired, false);
  assert.ok(initial.configuration?.credentialConfigured);
  f.beforeRead(f.removeCredential);
  const selected = await f.api.javaHostProcessEnvironment("/project", initial.configuration);
  assert.equal(selected.LONGO_MODEL, "saved-model");
  assert.equal(selected.LONGO_CREDENTIAL_STATE, "missing-v1");
  assert.equal(selected.OPENAI_COMPATIBLE_API_KEY, undefined);
  assert.equal(f.configurationReads(), 1);
  assert.deepEqual(f.credentialReads, ["https://first.example.invalid/v1"]);
});

test("after onboarding the Host reads the model and credential selected in settings", async () => {
  const f = fixture();
  f.removeCredential();
  const initial = await f.api.prepareProductStartup();
  assert.equal(initial.onboardingRequired, true);
  assert.equal(initial.configuration, undefined);
  f.saveSettings();
  const selected = await f.api.javaHostProcessEnvironment("/project", initial.configuration);
  assert.equal(selected.LONGO_MODEL, "replacement-model");
  assert.equal(selected.LONGO_BASE_URL, "https://second.example.invalid/v1");
  assert.equal(selected.OPENAI_COMPATIBLE_API_KEY, "other-endpoint-test-key");
  assert.equal(selected.LONGO_CREDENTIAL_STATE, undefined);
  assert.equal(f.configurationReads(), 2);
  assert.deepEqual(f.credentialReads, ["https://second.example.invalid/v1"]);
});

for (const present of [true, false]) {
  test(`uses a key ${present ? "replaced" : "added"} while resolving the child environment`, async () => {
    const f = fixture();
    const initial = await f.api.prepareProductStartup();
    if (!present) f.removeCredential();
    f.beforeRead(f.replaceCredential);
    const env = await f.api.javaHostProcessEnvironment("/project", initial.configuration);
    assert.equal(env.OPENAI_COMPATIBLE_API_KEY, "replacement-test-key");
    assert.equal(env.LONGO_CREDENTIAL_STATE, undefined);
    assert.equal(f.configurationReads(), 1);
  });
}

test("a concurrent model selection keeps each launch bound to its own endpoint and key", async () => {
  const f = fixture();
  const initial = await f.api.prepareProductStartup();
  f.saveSettings();
  const current = await f.api.javaHostProcessEnvironment("/project", initial.configuration);
  const next = await f.api.javaHostProcessEnvironment("/project");
  assert.deepEqual([current.LONGO_MODEL, current.LONGO_BASE_URL, current.OPENAI_COMPATIBLE_API_KEY],
    ["saved-model", "https://first.example.invalid/v1", "initial-test-key"]);
  assert.deepEqual([next.LONGO_MODEL, next.LONGO_BASE_URL, next.OPENAI_COMPATIBLE_API_KEY],
    ["replacement-model", "https://second.example.invalid/v1", "other-endpoint-test-key"]);
});

test("an unreadable active credential still reaches the recovery handler", async () => {
  const f = fixture();
  const initial = await f.api.prepareProductStartup();
  const error = new DesktopCredentialStoreAccessError("decryption-failed");
  f.beforeRead(() => { throw error; });
  await assert.rejects(f.api.javaHostProcessEnvironment("/project", initial.configuration), (cause) => cause === error);
});
