import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { createContext, runInContext } from "node:vm";
import * as ts from "typescript";
import type { ProductConfigurationView } from "@ohyusu/longo-app-client/platform";

const main = ts.createSourceFile("main.ts", readFileSync(new URL("../main/index.ts", import.meta.url), "utf8"),
  ts.ScriptTarget.Latest, true);
const functions = ["prepareProductStartup", "javaHostProcessEnvironment", "hasProductCredential"].map(name => {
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
  javaHostProcessEnvironment(workspace: string, selected?: ProductConfigurationView): Promise<ProductConfigurationView>;
}

function fixture() {
  let model = "saved-model";
  let credentialPresent = true;
  let configurationReads = 0;
  const credentialReads: string[] = [];
  const api = runInContext(program, createContext({
    isProviderOnboardingSmoke: () => false,
    productEnvironmentConfiguration: () => undefined,
    resolveConfigurationLaunch: () => ({}),
    getProductConfiguration: async () => {
      configurationReads += 1;
      return { supported: true, value: {
        provider: "openai", model, reasoningEffort: "", baseUrl: "", credentialConfigured: credentialPresent,
      } };
    },
    environmentCredentialConfigured: () => false,
    desktopCredentialStore: () => ({ has: async () => credentialPresent }),
    javaHostCredentialEnvironment: async (configuration: ProductConfigurationView) => {
      credentialReads.push(configuration.model);
      return {};
    },
    productHostEnvironment: (_env: unknown, selected: ProductConfigurationView) => selected,
    process: { env: {} },
    app: { getPath: () => "/test" },
    BUNDLED_PRODUCT_PROVIDERS: "openai",
  })) as Startup;
  return { api, credentialReads, configurationReads: () => configurationReads,
    removeCredential: () => { credentialPresent = false; },
    saveSettings: () => { model = "replacement-model"; credentialPresent = true; } };
}

test("a configured launch reuses the Java selection and checks for credential removal at spawn", async () => {
  const f = fixture();
  const initial = await f.api.prepareProductStartup();
  assert.equal(initial.onboardingRequired, false);
  assert.ok(initial.configuration?.credentialConfigured);
  f.removeCredential();
  const selected = await f.api.javaHostProcessEnvironment("/project", initial.configuration);
  assert.equal(selected.model, "saved-model");
  assert.equal(selected.credentialConfigured, false);
  assert.equal(f.configurationReads(), 1);
  assert.deepEqual(f.credentialReads, ["saved-model"]);
});

test("after onboarding the Host reads the model and credential selected in settings", async () => {
  const f = fixture();
  f.removeCredential();
  const initial = await f.api.prepareProductStartup();
  assert.equal(initial.onboardingRequired, true);
  assert.equal(initial.configuration, undefined);
  f.saveSettings();
  const selected = await f.api.javaHostProcessEnvironment("/project", initial.configuration);
  assert.equal(selected.model, "replacement-model");
  assert.equal(selected.credentialConfigured, true);
  assert.equal(f.configurationReads(), 2);
  assert.deepEqual(f.credentialReads, ["replacement-model"]);
});
