/// <reference types="bun-types/test" />
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import * as filesystem from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { mock, test } from "bun:test";
import {
  OwnerPrivateDesktopCredentialStore,
  SecureDesktopCredentialStore,
  type SafeStorageBackend,
} from "../main/secure-credential-store.js";

const real = { ...filesystem };
const maximum = 65_536;
const provider = "openai-compatible" as const;
type Kind = "encrypted" | "owner-private";
type Store = SecureDesktopCredentialStore | OwnerPrivateDesktopCredentialStore;
type Fixture = { id: string; file: string; kind: Kind; store: Store; backend: FixtureBackend };
type OpenRecord = {
  fd: number; flags: number | string; closeCalls: number; closed: boolean;
  checks: { kind: string; mode: number; bytes: number }[];
  reads: { requested: number; returned: number }[];
};
type Options = {
  shortReads?: boolean; grow?: boolean; publicAfterLstat?: boolean;
  replaceBeforeOpen?: boolean; replaceAfterOpen?: boolean; unrelatedDescriptor?: boolean;
  fifoAfterLstat?: boolean; guardBlockingOpen?: boolean;
  failReads?: boolean;
};

class FixtureBackend implements SafeStorageBackend {
  decryptCalls = 0;
  async isAsyncEncryptionAvailable() { return true; }
  getSelectedStorageBackend() { return "gnome_libsecret"; }
  async encryptStringAsync(value: string) { return Buffer.from("sealed:" + value); }
  async decryptStringAsync(value: Buffer) {
    this.decryptCalls += 1;
    const text = value.toString("utf8");
    assert.ok(text.startsWith("sealed:"));
    return { result: text.slice("sealed:".length), shouldReEncrypt: false };
  }
}

const digest = (value: Buffer | string) => createHash("sha256").update(value).digest("hex");
const kindOf = (facts: filesystem.Stats) => facts.isFile() ? "regular"
  : facts.isDirectory() ? "directory" : facts.isFIFO() ? "fifo"
    : facts.isSymbolicLink() ? "symlink" : "other";
function envelope(kind: Kind, credential = "fixture-only-key") {
  return kind === "encrypted"
    ? { schemaVersion: 1, provider, ciphertext: Buffer.from("sealed:" + credential).toString("base64") }
    : { schemaVersion: 1, provider, credential };
}
async function withFixture(id: string, kind: Kind, body: (fixture: Fixture) => Promise<void>) {
  const parent = process.env.LONGO_CREDENTIAL_BOUNDARY_FIXTURE_ROOT;
  const owned = parent === undefined
    ? real.mkdtempSync(join(tmpdir(), "longo-credential-boundary-")) : join(parent, id);
  if (parent !== undefined) real.mkdirSync(owned);
  try {
    const file = join(real.realpathSync(owned), "credential.json");
    const backend = new FixtureBackend();
    const store = kind === "encrypted"
      ? new SecureDesktopCredentialStore(file, backend, process.platform)
      : new OwnerPrivateDesktopCredentialStore(file);
    await store.write(provider, "fixture-only-key");
    await body({ id, file, kind, store, backend });
  } finally {
    real.rmSync(owned, { recursive: true, force: false });
  }
}

function input(fixture: Fixture) {
  if (!real.existsSync(fixture.file)) return { kind: "missing" };
  const facts = real.lstatSync(fixture.file);
  assert.ok(!facts.isFile() || facts.size <= maximum + 2, "fixture allocation remains bounded");
  return { kind: kindOf(facts), mode: facts.mode & 0o777,
    ...(facts.isFile() ? { bytes: facts.size, sha256: digest(real.readFileSync(fixture.file)) } : {}) };
}

async function observe(fixture: Fixture, options: Options = {}, operation: "has" | "read" = "has", stage = "case") {
  const before = input(fixture);
  const opened: OpenRecord[] = [];
  const active = new Map<number, OpenRecord>();
  const checks: { kind: string; mode: number; bytes: number }[] = [];
  const attempts: { flags: number | string; blockingGuard: boolean }[] = [];
  const fileReads: { bytes: number; descriptor: boolean }[] = [];
  const mutations: { kind: string; bytes?: number; sha256?: string; mode?: number }[] = [];
  let changed = false;
  let deferredRenameCode: string | undefined;
  let grew = false;
  let readFailed = false;
  let value: boolean | string | undefined;
  let error: unknown;
  const rotate = () => {
    changed = true;
    const old = real.lstatSync(fixture.file, { bigint: true });
    const content = JSON.stringify(envelope(fixture.kind, "replacement-fixture-key")) + "\n";
    const temporary = fixture.file + ".replacement";
    real.writeFileSync(temporary, content, { flag: "wx", mode: 0o600 });
    try {
      real.renameSync(temporary, fixture.file);
    } catch (cause) {
      const failure = cause as NodeJS.ErrnoException;
      if (process.platform !== "win32" || !options.replaceAfterOpen || failure.syscall !== "rename"
        || (failure.code !== "EBUSY" && failure.code !== "EPERM" && failure.code !== "EACCES")) throw cause;
      // Retry this exact rename after the reader closes its handle.
      deferredRenameCode = failure.code;
      mutations.push({ kind: "rename-deferred-" + failure.code });
      return;
    }
    assert.notEqual(real.lstatSync(fixture.file, { bigint: true }).ino, old.ino);
    mutations.push({ kind: "private-atomic-replacement", bytes: Buffer.byteLength(content), sha256: digest(content) });
  };
  const grow = () => {
    if (!options.grow || grew) return;
    grew = true;
    const content = real.readFileSync(fixture.file);
    const payload = Buffer.concat([content, Buffer.alloc(maximum + 2 - content.byteLength, 0x20)]);
    assert.deepEqual(JSON.parse(payload.toString("utf8")), JSON.parse(content.toString("utf8")));
    real.writeFileSync(fixture.file, payload);
    mutations.push({ kind: "valid-json-whitespace-growth", bytes: payload.byteLength, sha256: digest(payload) });
  };
  const instrumented = {
    ...real,
    lstatSync: ((path: filesystem.PathLike, optionsArg?: unknown) => {
      const facts = Reflect.apply(real.lstatSync, real, [path, optionsArg]);
      if (path === fixture.file && facts !== undefined) {
        checks.push({ kind: kindOf(facts), mode: Number(facts.mode) & 0o777, bytes: Number(facts.size) });
        if (!changed && options.publicAfterLstat) {
          changed = true;
          real.chmodSync(fixture.file, 0o644);
          mutations.push({ kind: "mode-after-lstat", mode: real.statSync(fixture.file).mode & 0o777 });
        } else if (!changed && options.replaceBeforeOpen) {
          rotate();
        } else if (!changed && options.fifoAfterLstat) {
          changed = true;
          real.renameSync(fixture.file, fixture.file + ".retained");
          const made = spawnSync("/usr/bin/mkfifo", [fixture.file], { encoding: "utf8", timeout: 5_000 });
          assert.equal(made.status, 0, made.stderr);
          assert.equal(real.lstatSync(fixture.file).isFIFO(), true);
          mutations.push({ kind: "fifo-after-lstat" });
        }
      }
      return facts;
    }) as typeof real.lstatSync,
    openSync: ((path: filesystem.PathLike, flags: string | number, mode?: filesystem.Mode) => {
      if (path !== fixture.file) return real.openSync(path, flags, mode);
      const blockingGuard = options.guardBlockingOpen === true
        && (typeof flags !== "number" || (flags & real.constants.O_NONBLOCK) === 0);
      attempts.push({ flags, blockingGuard });
      // The guard is proved reachable on a regular file before making a FIFO.
      // Legacy blocking open is never called on the FIFO.
      if (blockingGuard) throw new Error("controlled blocking-open attempt");
      const fd = real.openSync(path, flags, mode);
      const record: OpenRecord = { fd, flags, closeCalls: 0, closed: false, checks: [], reads: [] };
      opened.push(record);
      active.set(fd, record);
      return fd;
    }) as typeof real.openSync,
    fstatSync: ((fd: number, optionsArg?: unknown) => {
      const facts = Reflect.apply(real.fstatSync, real, [fd, optionsArg]);
      active.get(fd)?.checks.push({ kind: kindOf(facts), mode: Number(facts.mode) & 0o777, bytes: Number(facts.size) });
      if (active.has(fd) && !changed && options.replaceAfterOpen) rotate();
      if (options.unrelatedDescriptor && active.has(fd)) {
        return Object.assign(Object.create(facts), { ino: BigInt(facts.ino) + 1n });
      }
      return facts;
    }) as typeof real.fstatSync,
    readSync: ((fd: number, buffer: Buffer, offset: number, length: number, position: number | null) => {
      const record = active.get(fd);
      if (!record) return real.readSync(fd, buffer, offset, length, position);
      grow();
      if (options.failReads) { readFailed = true; throw new Error("controlled read failure"); }
      const requested = options.shortReads ? Math.min(length, 7) : length;
      const returned = real.readSync(fd, buffer, offset, requested, position);
      record.reads.push({ requested, returned });
      return returned;
    }) as typeof real.readSync,
    readFileSync: ((path: filesystem.PathOrFileDescriptor, optionsArg?: unknown) => {
      const reached = path === fixture.file || (typeof path === "number" && active.has(path));
      if (reached) {
        grow();
        if (options.failReads) { readFailed = true; throw new Error("controlled read failure"); }
      }
      const result = Reflect.apply(real.readFileSync, real, [path, optionsArg]);
      if (reached) fileReads.push({ bytes: Buffer.isBuffer(result) ? result.byteLength : Buffer.byteLength(result),
        descriptor: typeof path === "number" });
      return result;
    }) as typeof real.readFileSync,
    closeSync: ((fd: number) => {
      const record = active.get(fd);
      if (record) record.closeCalls += 1;
      real.closeSync(fd);
      if (record) { record.closed = true; active.delete(fd); }
    }) as typeof real.closeSync,
  };
  mock.module("node:fs", () => instrumented);
  mock.module("fs", () => instrumented);
  try {
    value = operation === "has" ? await fixture.store.has(provider) : await fixture.store.read(provider);
  } catch (cause) {
    error = cause;
  } finally {
    mock.module("node:fs", () => real);
    mock.module("fs", () => real);
  }
  const observation = { caseId: fixture.id, stage, operation, store: fixture.kind, input: before,
    checks, attempts, opened, fileReads, mutations, changed, grew, readFailed, rejected: error !== undefined,
    resultKind: value === undefined ? "undefined" : typeof value, present: value !== undefined && value !== false,
    backendDecryptCalls: fixture.backend.decryptCalls };
  console.log("CREDENTIAL_READ_BOUNDARY " + JSON.stringify(observation));
  return { ...observation, value, error, deferredRenameCode };
}

function assertClosed(opened: OpenRecord[]) {
  for (const record of opened) {
    assert.equal(record.closeCalls, 1);
    assert.equal(record.closed, true);
    assert.throws(() => real.fstatSync(record.fd), { code: "EBADF" });
  }
}
function bytesRead(seen: Awaited<ReturnType<typeof observe>>) {
  return seen.fileReads.reduce((sum, read) => sum + read.bytes, 0)
    + seen.opened.flatMap((record) => record.reads).reduce((sum, read) => sum + read.returned, 0);
}

for (const kind of ["encrypted", "owner-private"] as const) {
  test("accepts an exact 65536-byte valid " + kind + " envelope through has and read", async () => {
    await withFixture("exact-limit-" + kind, kind, async (fixture) => {
      const content = real.readFileSync(fixture.file);
      real.writeFileSync(fixture.file, Buffer.concat([content, Buffer.alloc(maximum - content.byteLength, 0x20)]));
      const presence = await observe(fixture, {}, "has", "presence");
      assert.equal(presence.value, true);
      assert.equal(presence.backendDecryptCalls, 0);
      assert.equal(bytesRead(presence), maximum);
      assertClosed(presence.opened);
      const read = await observe(fixture, {}, "read", "read");
      assert.equal(read.value, "fixture-only-key");
      assert.equal(bytesRead(read), maximum);
      assertClosed(read.opened);
    });
  });
  test("caps valid JSON growth after fstat for " + kind, async () => {
    await withFixture("growth-" + kind, kind, async (fixture) => {
      const seen = await observe(fixture, { grow: true });
      assert.equal(seen.grew, true);
      assert.equal(seen.opened.length, 1);
      assert.ok(seen.opened[0]!.checks.some((check) => check.kind === "regular" && check.bytes < maximum));
      assert.ok(bytesRead(seen) <= maximum + 1, "actual read exceeded cap + 1: " + String(bytesRead(seen)));
      assert.equal(seen.rejected, true);
      assertClosed(seen.opened);
    });
  });
  test.skipIf(process.platform === "win32")("checks the opened descriptor permissions for " + kind, async () => {
    await withFixture("public-after-lstat-" + kind, kind, async (fixture) => {
      const seen = await observe(fixture, { publicAfterLstat: true });
      assert.equal(seen.changed, true);
      assert.equal(seen.checks[0]!.mode, 0o600);
      assert.equal(seen.opened.length, 1);
      assert.equal(seen.opened[0]!.checks[0]!.mode, 0o644);
      assert.equal(bytesRead(seen), 0);
      assert.equal(seen.rejected, true);
      assertClosed(seen.opened);
    });
  });
  test("completes actual short reads for " + kind, async () => {
    await withFixture("short-reads-" + kind, kind, async (fixture) => {
      const seen = await observe(fixture, { shortReads: true });
      assert.equal(seen.value, true);
      assert.equal(seen.opened.length, 1);
      if (seen.opened[0]!.reads.length > 0) {
        assert.ok(seen.opened[0]!.reads.length >= 2);
        assert.ok(seen.opened[0]!.reads.every((read) => read.requested <= 7));
        assert.equal(bytesRead(seen), real.statSync(fixture.file).size);
      } else {
        assert.equal(seen.fileReads.length, 1); // Legacy positive control, not short-read coverage.
      }
      assertClosed(seen.opened);
    });
  });
}

test("keeps missing envelope presence false for both public stores", async () => {
  for (const kind of ["encrypted", "owner-private"] as const) {
    await withFixture("missing-" + kind, kind, async (fixture) => {
      real.unlinkSync(fixture.file);
      const seen = await observe(fixture);
      assert.equal(seen.value, false);
      assert.equal(seen.attempts.length, 0);
      assert.equal(seen.backendDecryptCalls, 0);
    });
  }
});

test.skipIf(process.platform === "win32" || typeof real.constants.O_NONBLOCK !== "number" || real.constants.O_NONBLOCK === 0)(
  "rejects a FIFO substituted after lstat without a blocking open", async () => {
    await withFixture("fifo-after-lstat", "encrypted", async (fixture) => {
      const preflight = await observe(fixture, { guardBlockingOpen: true }, "has", "regular-file-preflight");
      assert.equal(preflight.attempts.length, 1, "real open binding must be intercepted before creating a FIFO");
      assertClosed(preflight.opened);
      const seen = await observe(fixture, { guardBlockingOpen: true, fifoAfterLstat: true });
      assert.equal(seen.changed, true);
      assert.equal(seen.attempts.length, 1);
      assert.equal(seen.attempts[0]!.blockingGuard, false, "legacy blocking open reached safely; no hang was executed");
      assert.equal(seen.opened.length, 1);
      assert.equal(seen.opened[0]!.checks[0]!.kind, "fifo");
      assert.equal(bytesRead(seen), 0);
      assert.equal(seen.rejected, true);
      assertClosed(seen.opened);
    });
  },
);

test("rejects a directory before attempting an open", async () => {
  await withFixture("directory", "encrypted", async (fixture) => {
    real.unlinkSync(fixture.file);
    real.mkdirSync(fixture.file, { mode: 0o700 });
    const seen = await observe(fixture);
    assert.equal(seen.checks[0]!.kind, "directory");
    assert.equal(seen.rejected, true);
    assert.equal(seen.attempts.length, 0);
  });
});

test("closes the real descriptor when reading throws", async () => {
  await withFixture("read-error", "encrypted", async (fixture) => {
    const seen = await observe(fixture, { failReads: true });
    assert.equal(seen.opened.length, 1);
    assert.equal(seen.readFailed, true);
    assert.equal(seen.rejected, true);
    assertClosed(seen.opened);
  });
});

test("closes the real descriptor on malformed JSON", async () => {
  await withFixture("invalid-json", "encrypted", async (fixture) => {
    real.writeFileSync(fixture.file, '{"schemaVersion":1');
    const seen = await observe(fixture);
    assert.equal(seen.opened.length, 1);
    assert.equal(seen.rejected, true);
    assertClosed(seen.opened);
  });
});

test("retains a valid private atomic replacement observed before open", async () => {
  await withFixture("atomic-replacement", "encrypted", async (fixture) => {
    const seen = await observe(fixture, { replaceBeforeOpen: true }, "read");
    assert.equal(seen.changed, true);
    assert.equal(seen.value, "replacement-fixture-key");
    assert.equal(seen.opened.length, 1);
    if (process.platform !== "win32") assert.equal(seen.opened[0]!.checks[0]!.mode & 0o077, 0);
    assertClosed(seen.opened);
  });
});

test("reads the selected private envelope across an atomic replacement after open", async () => {
  await withFixture("rotation-after-open", "encrypted", async (fixture) => {
    const seen = await observe(fixture, { replaceAfterOpen: true }, "read");
    assert.ifError(seen.error);
    assert.equal(seen.changed, true);
    assert.equal(seen.value, "fixture-only-key");
    assertClosed(seen.opened);
    if (seen.deferredRenameCode !== undefined) {
      assert.equal(await fixture.store.read(provider), "fixture-only-key");
      real.renameSync(fixture.file + ".replacement", fixture.file);
    } else {
      assert.ok(seen.mutations.some((mutation) => mutation.kind === "private-atomic-replacement"));
    }
    assert.equal(await fixture.store.read(provider), "replacement-fixture-key");
  });
});

test("rejects an unbound envelope descriptor before reading or decrypting", async () => {
  for (const kind of ["encrypted", "owner-private"] as const) {
    await withFixture("unbound-descriptor-" + kind, kind, async (fixture) => {
      const seen = await observe(fixture, { unrelatedDescriptor: true }, "read");
      assert.equal(seen.rejected, true);
      assert.equal(seen.opened.length, 1);
      assert.equal(bytesRead(seen), 0);
      assert.equal(seen.backendDecryptCalls, 0);
      assertClosed(seen.opened);
    });
  }
});
