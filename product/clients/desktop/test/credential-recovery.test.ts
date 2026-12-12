import assert from "node:assert/strict";
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, test } from "node:test";
import * as ts from "typescript";
import { launchWithCredentialRecovery } from "../main/credential-recovery.js";
import {
  DesktopCredentialStoreAccessError,
  SecureDesktopCredentialStore,
} from "../main/secure-credential-store.js";

const roots: string[] = [];
afterEach(() => {
  for (const root of roots.splice(0)) rmSync(root, { recursive: true, force: true });
});

async function fixture() {
  const root = mkdtempSync(join(tmpdir(), "longo-credential-recovery-"));
  roots.push(root);
  const directory = join(root, "Longo Code");
  mkdirSync(directory, { mode: 0o700 });
  const backend = {
    available: true,
    failDecryption: false,
    decryptions: 0,
    async isAsyncEncryptionAvailable() { return this.available; },
    getSelectedStorageBackend() { return "gnome_libsecret"; },
    async encryptStringAsync(value: string) {
      return Buffer.from("encrypted:" + Buffer.from(value).toString("base64"), "utf8");
    },
    async decryptStringAsync(value: Buffer) {
      this.decryptions += 1;
      if (this.failDecryption) throw new Error("native-backend-private-canary");
      return {
        result: Buffer.from(value.toString("utf8").slice("encrypted:".length), "base64").toString("utf8"),
        shouldReEncrypt: false,
      };
    },
  };
  const file = join(directory, "credentials-v1.json");
  const store = new SecureDesktopCredentialStore(file, backend, process.platform);
  await store.write("deepseek", "old-fixture-key");
  return { backend, file, store, original: readFileSync(file) };
}

test("an unreadable saved key can reach setup and start after replacement", async () => {
  const f = await fixture();
  assert.equal(await f.store.has("deepseek"), true);
  f.backend.failDecryption = true;
  let recoveries = 0;
  const result = await launchWithCredentialRecovery(
    () => f.store.read("deepseek"),
    async (failure) => {
      recoveries += 1;
      assert.equal(failure.reason, "decryption-failed");
      assert.equal(failure.cause, undefined);
      assert.doesNotMatch(failure.message, /private-canary/u);
      assert.deepEqual(readFileSync(f.file), f.original);
      // This models the existing explicit Save action in Onboarding.
      await f.store.write("deepseek", "replacement-fixture-key");
      f.backend.failDecryption = false;
      return true;
    },
  );
  assert.equal(result, "replacement-fixture-key");
  assert.equal(recoveries, 1);
  assert.equal(f.backend.decryptions, 2);
});

test("canceling credential setup leaves the retained encrypted file unchanged", async () => {
  const f = await fixture();
  f.backend.failDecryption = true;
  let recoveries = 0;
  const result = await launchWithCredentialRecovery(
    () => f.store.read("deepseek"),
    async () => { recoveries += 1; return false; },
  );
  assert.equal(result, undefined);
  assert.equal(recoveries, 1);
  assert.equal(f.backend.decryptions, 1);
  assert.deepEqual(readFileSync(f.file), f.original);
});

test("a settings change launches with fresh configuration after the initial credential failure", async () => {
  const f = await fixture();
  f.backend.failDecryption = true;
  let initialLaunches = 0;
  let freshLaunches = 0;
  const result = await launchWithCredentialRecovery(
    () => { initialLaunches += 1; return f.store.read("deepseek"); },
    async () => true,
    async () => { freshLaunches += 1; return "replacement provider"; },
  );
  assert.equal(result, "replacement provider");
  assert.equal(initialLaunches, 1);
  assert.equal(freshLaunches, 1);
});

test("a second credential failure closes the attempt without another settings loop or deletion", async () => {
  const f = await fixture();
  f.backend.failDecryption = true;
  let recoveries = 0;
  await assert.rejects(launchWithCredentialRecovery(
    () => f.store.read("deepseek"),
    async () => { recoveries += 1; return true; },
  ), DesktopCredentialStoreAccessError);
  assert.equal(recoveries, 1);
  assert.equal(f.backend.decryptions, 2);
  assert.deepEqual(readFileSync(f.file), f.original);
});

test("an unavailable secure backend can be restored through the same explicit recovery action", async () => {
  const f = await fixture();
  f.backend.available = false;
  const result = await launchWithCredentialRecovery(
    () => f.store.read("deepseek"),
    async (failure) => {
      assert.equal(failure.reason, "unavailable");
      assert.deepEqual(readFileSync(f.file), f.original);
      f.backend.available = true;
      return true;
    },
  );
  assert.equal(result, "old-fixture-key");
  assert.equal(f.backend.decryptions, 1);
});

test("normal launch reads the active key once and does not open setup", async () => {
  const f = await fixture();
  const result = await launchWithCredentialRecovery(
    () => f.store.read("deepseek"),
    async () => { assert.fail("setup must not open"); },
  );
  assert.equal(result, "old-fixture-key");
  assert.equal(f.backend.decryptions, 1);
});

test("invalid credential files and unrelated Host failures remain outside recovery", async () => {
  const f = await fixture();
  const recover = async () => { assert.fail("this failure must not open credential recovery"); };
  const hostFailure = new Error("unrelated Host failure");
  await assert.rejects(launchWithCredentialRecovery(async () => { throw hostFailure; }, recover),
    (failure: unknown) => failure === hostFailure);
  writeFileSync(f.file, "synthetic-private-key-not-json", { mode: 0o600 });
  await assert.rejects(launchWithCredentialRecovery(() => f.store.read("deepseek"), recover),
    (failure: unknown) => {
      assert.ok(failure instanceof Error);
      assert.equal(failure.message, "Credential envelope is not valid JSON");
      assert.equal(failure.cause, undefined);
      return true;
    });
  if (process.platform !== "win32") {
    writeFileSync(f.file, f.original);
    chmodSync(f.file, 0o644);
    await assert.rejects(launchWithCredentialRecovery(() => f.store.read("deepseek"), recover), /permissions/u);
    assert.deepEqual(readFileSync(f.file), f.original);
  }
});

const savedConfiguration = Object.freeze({
  provider: "openai-compatible",
  model: "saved-model",
  baseUrl: "https://gateway.example.com/v1",
  wireApi: "responses",
  credentialConfigured: true,
});

function recoveryHandler(response: number, accepted: boolean) {
  const source = ts.createSourceFile("main.ts", readFileSync(
    new URL("../main/index.ts", import.meta.url), "utf8",
  ), ts.ScriptTarget.Latest, true);
  const declaration = source.statements.find((statement) =>
    ts.isFunctionDeclaration(statement) && statement.name?.text === "recoverDesktopCredential");
  assert.ok(declaration !== undefined, "production recovery handler must exist");
  const compiled = ts.transpileModule(declaration.getText(source), {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.ESNext },
  }).outputText;
  let configurationReads = 0;
  let settingsOpened = 0;
  const scope = {
    DESKTOP_SMOKE: false,
    dialog: { showMessageBox: async () => ({ response }) },
    desktopCopy: (key: string) => key,
    getProductConfiguration: async () => {
      configurationReads += 1;
      return { supported: true, value: savedConfiguration };
    },
    supported: (value: unknown) => ({ supported: true, value }),
    showOnboarding: async () => { settingsOpened += 1; return accepted; },
  };
  const run = new Function(...Object.keys(scope),
    "let initialOnboardingConfiguration;\n" + compiled
      + "\nreturn { recoverDesktopCredential, snapshot: () => initialOnboardingConfiguration };");
  const handlers = run(...Object.values(scope)) as {
    recoverDesktopCredential(failure: DesktopCredentialStoreAccessError): Promise<boolean>;
    snapshot(): unknown;
  };
  return { ...handlers, configurationReads: () => configurationReads, settingsOpened: () => settingsOpened };
}

test("the actual settings handoff preserves configuration while requiring a replacement credential", async () => {
  for (const accepted of [true, false]) {
    const f = recoveryHandler(0, accepted);
    assert.equal(await f.recoverDesktopCredential(new DesktopCredentialStoreAccessError("decryption-failed")),
      accepted);
    assert.deepEqual(f.snapshot(), {
      supported: true, value: { ...savedConfiguration, credentialConfigured: false },
    });
    assert.equal(f.configurationReads(), 1);
    assert.equal(f.settingsOpened(), 1);
    assert.equal(savedConfiguration.credentialConfigured, true);
  }
});

test("declining the actual recovery dialog does not open settings or change configuration", async () => {
  const f = recoveryHandler(1, true);
  assert.equal(await f.recoverDesktopCredential(new DesktopCredentialStoreAccessError("unavailable")), false);
  assert.equal(f.configurationReads(), 0);
  assert.equal(f.settingsOpened(), 0);
  assert.equal(f.snapshot(), undefined);
});
