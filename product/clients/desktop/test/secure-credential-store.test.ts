import assert from "node:assert/strict";
import fs, {
  chmodSync,
  closeSync,
  existsSync,
  fstatSync,
  mkdirSync,
  mkdtempSync,
  openSync,
  readFileSync,
  rmSync,
  statSync,
  symlinkSync,
  writeFileSync,
} from "node:fs";
import { syncBuiltinESMExports } from "node:module";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, test } from "node:test";
import {
  DesktopCredentialStoreTimeoutError,
  OwnerPrivateDesktopCredentialStore,
  SecureDesktopCredentialStore,
  type SafeStorageBackend,
} from "../main/secure-credential-store.js";

const roots: string[] = [];

afterEach(() => {
  while (roots.length > 0) {
    const root = roots.pop();
    if (root !== undefined) rmSync(root, { recursive: true, force: true });
  }
});

function fixture(backend: SafeStorageBackend = new FixtureBackend()) {
  const root = mkdtempSync(join(tmpdir(), "longo-desktop-credential-"));
  roots.push(root);
  const file = join(root, "private", "credentials-v1.json");
  return {
    file,
    store: new SecureDesktopCredentialStore(file, backend, process.platform),
  };
}

describe("Desktop encrypted credential store", () => {
  test("keeps the held credential snapshot valid across a concurrent replacement", async () => {
    const { file, store } = fixture();
    await store.write("deepseek", "first-fixture");
    const selected = readFileSync(file);
    const held = openSync(file, "r");
    let deferred = false;
    try {
      try {
        await store.write("deepseek", "second-fixture");
      } catch (cause) {
        const failure = cause as NodeJS.ErrnoException;
        if (process.platform !== "win32" || failure.syscall !== "rename"
          || (failure.code !== "EBUSY" && failure.code !== "EPERM" && failure.code !== "EACCES")) throw cause;
        deferred = true;
      }
      assert.deepEqual(readFileSync(held), selected);
      assert.equal(await store.read("deepseek"), deferred ? "first-fixture" : "second-fixture");
    } finally {
      closeSync(held);
    }
    if (deferred) await store.write("deepseek", "second-fixture");
    assert.equal(await store.read("deepseek"), "second-fixture");
  });

  // The Bun boundary suite instruments its module loader; Node exposes live fs
  // bindings through syncBuiltinESMExports instead.
  if (!process.versions.bun) test("closes the native credential descriptor on success and malformed JSON", async () => {
    const { file, store } = fixture();
    await store.write("deepseek", "fixture-value");
    const realOpen = fs.openSync;
    const opened: number[] = [];
    try {
      fs.openSync = (path, flags, mode) => {
        const descriptor = realOpen(path, flags, mode);
        if (path === file && typeof flags === "number"
          && (flags & (fs.constants.O_WRONLY | fs.constants.O_RDWR)) === 0) opened.push(descriptor);
        return descriptor;
      };
      syncBuiltinESMExports();
      assert.equal(await store.read("deepseek"), "fixture-value");
      assert.equal(opened.length, 1);
      assert.throws(() => fstatSync(opened[0]!), { code: "EBADF" });
      writeFileSync(file, "{");
      await assert.rejects(store.read("deepseek"), /valid JSON/u);
      assert.equal(opened.length, 2);
      assert.throws(() => fstatSync(opened[1]!), { code: "EBADF" });
    } finally {
      fs.openSync = realOpen;
      syncBuiltinESMExports();
    }
  });

  test("persists only OS-encrypted bytes and never reads a secret through the bridge shape", async () => {
    const { file, store } = fixture();

    await store.write("deepseek", "fixture-secret");

    assert.equal(await store.has("deepseek"), true);
    assert.equal(await store.read("deepseek"), "fixture-secret");
    assert.doesNotMatch(readFileSync(file, "utf8"), /fixture-secret/u);
    if (process.platform !== "win32") assert.equal(statSync(file).mode & 0o777, 0o600);
  });

  test("checks encrypted credential presence without decrypting it", async () => {
    let decryptions = 0;
    let availabilityChecks = 0;
    const backend = new FixtureBackend(
      "gnome_libsecret",
      () => { decryptions += 1; },
      () => { availabilityChecks += 1; },
    );
    const { store } = fixture(backend);

    assert.equal(await store.has("deepseek"), false);
    assert.equal(await store.read("deepseek"), undefined);
    assert.equal(availabilityChecks, 0);
    await store.write("deepseek", "fixture-secret");
    assert.equal(availabilityChecks, 1);
    assert.equal(await store.has("deepseek"), true);
    assert.equal(availabilityChecks, 1);
    assert.equal(decryptions, 0);
    assert.equal(await store.read("deepseek"), "fixture-secret");
    assert.equal(availabilityChecks, 2);
    assert.equal(decryptions, 1);
    await store.remove("deepseek");
    assert.equal(availabilityChecks, 2);
  });

  test("reads the current credential after waiting for the operating-system backend", async () => {
    const backend = new FixtureBackend();
    const { store } = fixture(backend);
    await store.write("deepseek", "old-secret");
    let unlock!: (available: boolean) => void;
    backend.isAsyncEncryptionAvailable = () => new Promise<boolean>((resolve) => { unlock = resolve; });

    const reading = store.read("deepseek");
    await store.remove("deepseek");
    unlock(true);

    assert.equal(await reading, undefined);
  });

  test("atomically replaces and removes one provider credential", async () => {
    const { file, store } = fixture();
    await store.write("deepseek", "first-secret");
    await store.write("deepseek", "second-secret");

    assert.equal(await store.read("deepseek"), "second-secret");
    await store.remove("deepseek");
    assert.equal(await store.has("deepseek"), false);
    assert.equal(existsSync(file), false);
  });

  test("does not resurrect a removed credential when an earlier decryption requests re-encryption", async () => {
    const { file, store, operationStarted, releaseOperation } = delayedReEncryptionFixture();
    await store.write("deepseek", "old-secret");
    const reading = store.read("deepseek").then(() => undefined, () => undefined);
    await operationStarted;

    await store.remove("deepseek");
    assert.equal(existsSync(file), false);
    releaseOperation();
    await reading;

    assert.equal(existsSync(file), false);
    assert.equal(await store.has("deepseek"), false);
  });

  test("does not replace a newer credential when an earlier decryption requests re-encryption", async () => {
    const { store, operationStarted, releaseOperation } = delayedReEncryptionFixture("encrypt");
    await store.write("deepseek", "old-secret");
    const reading = store.read("deepseek").then(() => undefined, () => undefined);
    await operationStarted;

    await store.write("deepseek", "replacement-secret");
    releaseOperation();
    await reading;

    assert.equal(await store.read("deepseek"), "replacement-secret");
  });

  test("removes accidental surrounding paste whitespace before encryption", async () => {
    const { file, store } = fixture();

    await store.write("deepseek", "  fixture-secret\t");

    assert.equal(await store.read("deepseek"), "fixture-secret");
    assert.doesNotMatch(readFileSync(file, "utf8"), /fixture-secret/u);
  });

  test("accepts an OpenAI credential in a provider-bound envelope", async () => {
    const { file, store } = fixture();
    await store.write("openai", "sk-openai-fixture");

    assert.equal(await store.has("openai"), true);
    assert.equal(await store.read("openai"), "sk-openai-fixture");
    assert.match(readFileSync(file, "utf8"), /"provider":"openai"/u);
    assert.doesNotMatch(readFileSync(file, "utf8"), /sk-openai-fixture/u);
  });

  test("accepts a Zhipu credential in a provider-bound envelope", async () => {
    const { file, store } = fixture();
    await store.write("zhipu", "zhipu-fixture-secret");

    assert.equal(await store.has("zhipu"), true);
    assert.equal(await store.read("zhipu"), "zhipu-fixture-secret");
    assert.match(readFileSync(file, "utf8"), /"provider":"zhipu"/u);
    assert.doesNotMatch(readFileSync(file, "utf8"), /zhipu-fixture-secret/u);
  });

  test("fails closed for corrupt, public, and symlinked envelopes", async () => {
    const { file, store } = fixture();
    mkdirSync(join(file, ".."), { recursive: true });
    writeFileSync(file, "not-json", { mode: 0o600 });
    await assert.rejects(store.read("deepseek"));

    if (process.platform !== "win32") {
      chmodSync(file, 0o644);
      await assert.rejects(store.read("deepseek"), /permissions/u);
      rmSync(file);
      const target = join(file, "..", "target.json");
      writeFileSync(target, "{}", { mode: 0o600 });
      symlinkSync(target, file);
      await assert.rejects(store.read("deepseek"), /regular file/u);
    }
  });

  test("rejects Electron Linux plaintext fallback", async () => {
    const backend = new FixtureBackend("basic_text");
    const root = mkdtempSync(join(tmpdir(), "longo-desktop-credential-linux-"));
    roots.push(root);
    const store = new SecureDesktopCredentialStore(join(root, "credentials.json"), backend, "linux");

    assert.equal(await store.available(), false);
    await assert.rejects(store.write("deepseek", "fixture-secret"), /secure operating-system/u);
  });

  test("bounds an operating-system credential backend that never settles", async () => {
    const backend = new FixtureBackend();
    backend.isAsyncEncryptionAvailable = () => new Promise<boolean>(() => {});
    const root = mkdtempSync(join(tmpdir(), "longo-desktop-credential-timeout-"));
    roots.push(root);
    const store = new SecureDesktopCredentialStore(
      join(root, "credentials.json"),
      backend,
      process.platform,
      5,
    );

    await assert.rejects(store.write("deepseek", "fixture-secret"), DesktopCredentialStoreTimeoutError);
  });
});

describe("Local directory build credential store", () => {
  test("uses one owner-private atomic envelope without exposing a Renderer read API", async () => {
    const root = mkdtempSync(join(tmpdir(), "longo-desktop-local-credential-"));
    roots.push(root);
    const file = join(root, "private", "credentials-local-v1.json");
    const store = new OwnerPrivateDesktopCredentialStore(file);

    await store.write("deepseek", "fixture-secret");

    assert.equal(await store.has("deepseek"), true);
    assert.equal(await store.read("deepseek"), "fixture-secret");
    assert.match(readFileSync(file, "utf8"), /fixture-secret/u);
    if (process.platform !== "win32") assert.equal(statSync(file).mode & 0o777, 0o600);
    assert.deepEqual(Object.keys(store).sort(), ["file"]);
  });

  test("fails closed for public and symlinked local credential envelopes", async () => {
    if (process.platform === "win32") return;
    const root = mkdtempSync(join(tmpdir(), "longo-desktop-local-credential-invalid-"));
    roots.push(root);
    const file = join(root, "credentials-local-v1.json");
    const store = new OwnerPrivateDesktopCredentialStore(file);
    await store.write("deepseek", "fixture-secret");
    chmodSync(file, 0o644);
    await assert.rejects(store.read("deepseek"), /permissions/u);
    rmSync(file);
    const target = join(root, "target.json");
    writeFileSync(target, '{"schemaVersion":1,"provider":"deepseek","credential":"fixture-secret"}\n', {
      mode: 0o600,
    });
    symlinkSync(target, file);
    await assert.rejects(store.read("deepseek"), /regular file/u);
  });
});

function delayedReEncryptionFixture(stage: "decrypt" | "encrypt" = "decrypt") {
  const backend = new FixtureBackend();
  const decrypt = backend.decryptStringAsync.bind(backend);
  const encrypt = backend.encryptStringAsync.bind(backend);
  let enterOperation!: () => void;
  let releaseOperation!: () => void;
  const operationStarted = new Promise<void>((resolve) => { enterOperation = resolve; });
  const released = new Promise<void>((resolve) => { releaseOperation = resolve; });
  let first = true;
  backend.decryptStringAsync = async (encrypted) => {
    const decoded = await decrypt(encrypted);
    if (!first) return decoded;
    first = false;
    if (stage === "decrypt") {
      enterOperation();
      await released;
    }
    return { ...decoded, shouldReEncrypt: true };
  };
  let encryptions = 0;
  backend.encryptStringAsync = async (plainText) => {
    encryptions += 1;
    if (stage === "encrypt" && encryptions === 2) {
      enterOperation();
      await released;
    }
    return encrypt(plainText);
  };
  return { ...fixture(backend), operationStarted, releaseOperation };
}

class FixtureBackend implements SafeStorageBackend {
  constructor(
    private readonly selected = "gnome_libsecret",
    private readonly onDecrypt: () => void = () => {},
    private readonly onAvailability: () => void = () => {},
  ) {}

  async isAsyncEncryptionAvailable(): Promise<boolean> {
    this.onAvailability();
    return true;
  }

  async encryptStringAsync(plainText: string): Promise<Buffer> {
    return Buffer.from(`encrypted:${Buffer.from(plainText).toString("base64")}`, "utf8");
  }

  async decryptStringAsync(encrypted: Buffer): Promise<{
    readonly result: string;
    readonly shouldReEncrypt: boolean;
  }> {
    this.onDecrypt();
    const value = encrypted.toString("utf8");
    assert.match(value, /^encrypted:/u);
    return {
      result: Buffer.from(value.slice("encrypted:".length), "base64").toString("utf8"),
      shouldReEncrypt: false,
    };
  }

  getSelectedStorageBackend(): string {
    return this.selected;
  }
}
