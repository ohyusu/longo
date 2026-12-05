import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, test } from "node:test";
import ts from "typescript";
import { publishCredentialAndConfiguration } from "../main/credential-mutations.js";
import { credentialEnvironmentName, credentialFileName, environmentCredential } from "../main/product-credential-scope.js";
import { DesktopCredentialStoreTimeoutError, OwnerPrivateDesktopCredentialStore } from "../main/secure-credential-store.js";
import type { ProductConfigurationInput, ProductConfigurationView, ProductProvider } from "@ohyusu/longo-app-client/platform";

const endpoint = "https://gateway.example.invalid/v1";
const otherEndpoint = "https://another.example.invalid/v1";
const siblingEndpoint = "https://gateway.example.invalid/v2";
const localKey = "local-fixture-only";
const roots: string[] = [];
afterEach(() => { for (const root of roots.splice(0)) rmSync(root, { recursive: true, force: true }); });

type Result = { supported: boolean; reason?: string; value?: unknown };
type EndpointInput = { provider: ProductProvider; model: string; reasoningEffort: ""; apiKey: string; baseUrl: string };
const input = (baseUrl: string, apiKey = ""): EndpointInput => ({
  provider: "openai-compatible", model: "example-model", reasoningEffort: "", baseUrl, apiKey,
});

/** Exercise the actual Electron handlers with a local storage directory and in-memory Host/catalogue sinks. */
function handlers(environment: NodeJS.ProcessEnv = {}) {
  const root = mkdtempSync(join(tmpdir(), "longo-endpoint-credential-"));
  roots.push(root);
  const source = ts.createSourceFile("main.ts", readFileSync(new URL("../main/index.ts", import.meta.url), "utf8"),
    ts.ScriptTarget.Latest, true);
  const names = new Set(["listProductProviderModels", "productProviderCredential", "environmentCredentialConfigured",
    "credentialEnvironmentName", "saveProductConfiguration", "checkProductConfiguration", "desktopCredentialStore",
    "desktopSafeStorageBackend", "javaHostCredentialEnvironment"]);
  const declarations = source.statements.filter((statement) =>
    ts.isFunctionDeclaration(statement) && statement.name !== undefined && names.has(statement.name.text));
  const compiled = ts.transpileModule(declarations.map((statement) => statement.getText(source)).join("\n"), {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.ESNext },
  }).outputText;
  const catalogCalls: string[] = [], statusCalls: string[] = [];
  let published: ProductConfigurationView | null = null;
  let acknowledge = true;
  const supported = (value: unknown) => ({ supported: true, value });
  const scope = {
    process: { env: environment, platform: process.platform, cwd: () => root },
    app: { getPath: () => root }, join, LONGO_LOCAL_DIRECTORY_BUILD: true, safeStorage: {},
    OwnerPrivateDesktopCredentialStore, DesktopCredentialStoreTimeoutError,
    credentialEnvironmentName, credentialFileName, environmentCredential, publishCredentialAndConfiguration,
    supported, unsupported: (reason: string) => ({ supported: false, reason }),
    PRODUCT_PROVIDERS: ["openai-compatible"], BUNDLED_PRODUCT_PROVIDERS: "openai-compatible",
    isProductModelCatalogInput: () => true, isProductConfigurationInput: () => true,
    activeWorkspace: root, productCommandEnvironment: () => ({}),
    productModelCatalogFile: () => join(root, "cache.json"),
    discoverProductModels: async (request: { apiKey?: string; baseUrl: string; resolveApiKey?: () => Promise<string | undefined> }) => {
      if (request.apiKey || await request.resolveApiKey?.()) catalogCalls.push(request.baseUrl);
      return [];
    },
    getProductConfiguration: async () => supported(published),
    resolveConfigurationLaunch: (_action: string, args: string[]) => ({ executable: "memory:write", arguments: args }),
    resolveProviderStatusLaunch: () => ({ executable: "memory:status", arguments: [] }),
    productHostEnvironment: (_environment: unknown, candidate: ProductConfigurationView, keys: Record<string, string>) =>
      ({ ...keys, target: candidate.baseUrl }),
    runBoundedCommand: async (executable: string, args: string[], _cwd: unknown, env: Record<string, string>) => {
      if (executable === "memory:status") {
        assert.ok(env.OPENAI_COMPATIBLE_API_KEY);
        statusCalls.push(env.target!);
      } else {
        if (!acknowledge) return { exitCode: 1, stdout: "" };
        const provider = args[args.indexOf("--provider") + 1] as ProductProvider;
        published = { provider, model: "example-model", reasoningEffort: "", credentialConfigured: true,
          baseUrl: provider === "openai-compatible" ? (args[args.indexOf("--base-url") + 1] ?? "") : "" };
      }
      return { exitCode: 0, stdout: "{}" };
    },
    decodeProviderStatusResult: () => ({ provider: "openai-compatible", model: "example-model" }),
  };
  const methods = new Function(...Object.keys(scope),
    compiled + "\nreturn { listProductProviderModels, checkProductConfiguration, saveProductConfiguration };")(
    ...Object.values(scope),
  ) as {
    listProductProviderModels(value: object): Promise<Result>;
    checkProductConfiguration(value: ProductConfigurationInput | EndpointInput): Promise<Result>;
    saveProductConfiguration(value: ProductConfigurationInput | EndpointInput): Promise<Result>;
  };
  return { ...methods, root, catalogCalls, statusCalls, published: () => published,
    acknowledge: (value: boolean) => { acknowledge = value; } };
}

test("changing a custom gateway protects the stored key during discovery, checking and blank-key save", async () => {
  const fixture = handlers();
  assert.equal((await fixture.saveProductConfiguration(input(endpoint, localKey))).supported, true);
  for (const target of [otherEndpoint, siblingEndpoint]) {
    await fixture.listProductProviderModels({ ...input(target), forceRefresh: true });
    assert.equal((await fixture.checkProductConfiguration(input(target))).reason, "desktop.credentialMissing");
    assert.equal((await fixture.saveProductConfiguration(input(target))).reason, "desktop.credentialMissing");
    assert.equal(fixture.published()?.baseUrl, endpoint);
  }
  assert.deepEqual(fixture.catalogCalls, []);
  assert.deepEqual(fixture.statusCalls, []);
  const equivalent = "https://GATEWAY.example.invalid:443/v1/";
  await fixture.listProductProviderModels({ ...input(equivalent), forceRefresh: true });
  assert.equal((await fixture.checkProductConfiguration(input(equivalent))).supported, true);
  assert.equal((await fixture.saveProductConfiguration(input(equivalent))).supported, true);
  assert.deepEqual(fixture.catalogCalls, [equivalent]);
  assert.deepEqual(fixture.statusCalls, [equivalent]);
});

test("an environment key requires its explicit HTTPS endpoint for discovery, checking and saving", async () => {
  for (const bound of [endpoint, undefined]) {
    const fixture = handlers({ OPENAI_COMPATIBLE_API_KEY: localKey, LONGO_BASE_URL: bound });
    const target = bound === undefined ? endpoint : otherEndpoint;
    await fixture.listProductProviderModels({ ...input(target), forceRefresh: true });
    assert.equal((await fixture.checkProductConfiguration(input(target))).reason, "desktop.credentialMissing");
    assert.equal((await fixture.saveProductConfiguration(input(target))).reason, "desktop.credentialMissing");
    assert.deepEqual(fixture.catalogCalls, []); assert.deepEqual(fixture.statusCalls, []);
    if (bound !== undefined) {
      assert.equal((await fixture.checkProductConfiguration(input(endpoint))).supported, true);
      assert.deepEqual(fixture.statusCalls, [endpoint]);
    }
  }
});

test("an unscoped old compatible credential is retained without sending it to a proposed endpoint", async () => {
  const fixture = handlers();
  const unscoped = new OwnerPrivateDesktopCredentialStore(join(fixture.root, "credentials-local-openai-compatible-v1.json"));
  await unscoped.write("openai-compatible", localKey);
  await fixture.listProductProviderModels({ ...input(endpoint), forceRefresh: true });
  assert.equal((await fixture.checkProductConfiguration(input(endpoint))).reason, "desktop.credentialMissing");
  assert.equal((await fixture.saveProductConfiguration(input(endpoint))).reason, "desktop.credentialMissing");
  assert.deepEqual(fixture.catalogCalls, []); assert.equal(await unscoped.read("openai-compatible"), localKey);
  assert.equal((await fixture.saveProductConfiguration(input(endpoint, "replacement-fixture-key"))).supported, true);
  assert.equal(await unscoped.read("openai-compatible"), localKey);
});

test("a new gateway write with missing acknowledgement keeps the previous endpoint's credential", async () => {
  const fixture = handlers();
  await fixture.saveProductConfiguration(input(endpoint, localKey));
  fixture.acknowledge(false);
  assert.equal((await fixture.saveProductConfiguration(input(otherEndpoint, "new-fixture-key"))).reason,
    "desktop.productConfigSaveUnknown");
  assert.equal(fixture.published()?.baseUrl, endpoint);
  const store = (url: string) => new OwnerPrivateDesktopCredentialStore(join(fixture.root, credentialFileName("openai-compatible", url, true)));
  assert.equal(await store(endpoint).read("openai-compatible"), localKey);
  assert.equal(await store(otherEndpoint).read("openai-compatible"), "new-fixture-key");
  fixture.acknowledge(true);
  assert.equal((await fixture.saveProductConfiguration(input(otherEndpoint))).supported, true);
});

test("official providers retain existing credential files and environment identities", () => {
  for (const [provider, suffix, key] of [
    ["deepseek", "", "DEEPSEEK_API_KEY"], ["openai", "-openai", "OPENAI_API_KEY"], ["zhipu", "-zhipu", "ZHIPU_API_KEY"],
  ] as const) {
    assert.equal(credentialFileName(provider, undefined, true), `credentials-local${suffix}-v1.json`);
    assert.equal(credentialFileName(provider, undefined, false), `credentials${suffix}-v1.json`);
    assert.equal(environmentCredential({ [key]: localKey }, provider), localKey);
  }
});
