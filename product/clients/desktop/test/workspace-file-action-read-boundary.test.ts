/// <reference types="bun-types/test" />
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import * as filesystem from "node:fs";
import { tmpdir } from "node:os";
import { basename, join, relative } from "node:path";
import { mock, test } from "bun:test";
import { resolveWorkspaceForFileAction } from "../main/workspace-file-action.js";

// Keep the real filesystem operations before instrumenting the production reader.
const real = { ...filesystem };
type Metadata = { role: string; path: string; maximum: number };
type Fixture = {
  local: string; managedRoot: string;
  execution: string; owner: string; metadata: Metadata[]; context: {
    sessionId: string; executionEnvironment: "worktree";
  };
};
type OpenRecord = {
  role: string; path: string; fd: number; closeCalls: number; closed: boolean;
  reads: { requested: number; returned: number }[];
};
type Options = {
  shortReads?: boolean; failRead?: string; grow?: string;
  replaceAfterLstat?: string; replaceAfterOpen?: string;
};
const digest = (value: string) => createHash("sha256").update(value).digest("hex");

function withFixture(linked: boolean, body: (fixture: Fixture) => void): void {
  const owned = real.mkdtempSync(join(tmpdir(), "longo-workspace-boundary-"));
  try {
    const root = real.realpathSync(owned);
    const repository = join(root, "repository");
    const local = join(repository, "packages", "game");
    const managedRoot = join(root, "managed");
    const common = linked ? join(root, "shared.git") : join(repository, ".git");
    const sourceGit = linked ? join(common, "worktrees", "source") : common;
    const managedGit = join(common, "worktrees", "managed");
    const context = { sessionId: "read-boundary-session", executionEnvironment: "worktree" as const };
    const checkout = join(managedRoot, digest(repository).slice(0, 4),
      basename(repository) + "-" + digest(context.sessionId).slice(0, 12));
    const execution = join(checkout, "packages", "game");
    for (const directory of [local, execution, sourceGit, managedGit]) {
      real.mkdirSync(directory, { recursive: true });
    }
    const metadata: Metadata[] = [
      { role: "managed-git", path: join(checkout, ".git"), maximum: 8_192 },
      { role: "managed-common", path: join(managedGit, "commondir"), maximum: 4_096 },
      { role: "owner", path: join(managedGit, "longo-session.json"), maximum: 8_192 },
    ];
    real.writeFileSync(metadata[0]!.path, "gitdir: " + managedGit + "\n");
    real.writeFileSync(metadata[1]!.path, "../..\n");
    if (linked) {
      const sourceMarker = join(repository, ".git");
      const sourceCommon = join(sourceGit, "commondir");
      real.writeFileSync(sourceMarker, "gitdir: " + relative(repository, sourceGit) + "\n");
      real.writeFileSync(sourceCommon, "../..\n");
      metadata.push({ role: "source-git", path: sourceMarker, maximum: 8_192 },
        { role: "source-common", path: sourceCommon, maximum: 4_096 });
    }
    const owner = metadata[2]!.path;
    real.writeFileSync(owner, JSON.stringify({
      version: 2, ownerSessionId: context.sessionId, repositoryRoot: repository,
      workspaceRelative: "packages/game", baseBranch: "main", baseCommit: "a".repeat(40),
      sourceDirty: false, taskBranch: "longo/task-" + digest(context.sessionId).slice(0, 12),
    }));
    body({ local, managedRoot, execution, owner, metadata, context });
  } finally {
    real.rmSync(owned, { recursive: true, force: false });
  }
}

function observe(fixture: Fixture, options: Options = {}) {
  const opened: OpenRecord[] = [];
  const active = new Map<number, OpenRecord>();
  const pathnameReads: string[] = [];
  const checks: { role: string; kind: string; bytes: number }[] = [];
  const roleOf = (path: unknown) => fixture.metadata.find((entry) => entry.path === path)?.role ?? "outside-fixture";
  let replaced = false;
  let grew = false;
  let readFailed = false;
  const replace = (path: string) => {
    if (replaced) return;
    replaced = true;
    const before = real.lstatSync(path, { bigint: true });
    const content = real.readFileSync(path);
    real.renameSync(path, path + ".retained");
    real.writeFileSync(path, content, { flag: "wx" });
    const after = real.lstatSync(path, { bigint: true });
    assert.notEqual(before.ino, after.ino);
  };
  const grow = (path: string) => {
    if (path !== options.grow || grew) return;
    grew = true;
    const content = real.readFileSync(path);
    const payload = Buffer.concat([content, Buffer.alloc(8_194 - content.byteLength, 0x20)]);
    // Valid owner JSON followed only by legal JSON whitespace.
    assert.deepEqual(JSON.parse(payload.toString("utf8")), JSON.parse(content.toString("utf8")));
    real.writeFileSync(path, payload);
  };
  const instrumented = {
    ...real,
    lstatSync: ((path: filesystem.PathLike, optionsArg?: unknown) => {
      const facts = Reflect.apply(real.lstatSync, real, [path, optionsArg]);
      const role = roleOf(path);
      if (role !== "outside-fixture") checks.push({ role, bytes: Number(facts.size),
        kind: facts.isFile() ? "regular" : facts.isDirectory() ? "directory"
          : facts.isFIFO() ? "fifo" : facts.isSymbolicLink() ? "symlink" : "other" });
      if (path === options.replaceAfterLstat) replace(String(path));
      return facts;
    }) as typeof real.lstatSync,
    openSync: ((path: filesystem.PathLike, flags: string | number, mode?: filesystem.Mode) => {
      const fd = real.openSync(path, flags, mode);
      const record: OpenRecord = { role: roleOf(path), path: String(path), fd, closeCalls: 0, closed: false, reads: [] };
      opened.push(record);
      active.set(fd, record);
      try {
        if (path === options.replaceAfterOpen) replace(String(path));
        return fd;
      } catch (cause) {
        record.closeCalls += 1;
        real.closeSync(fd);
        record.closed = true;
        active.delete(fd);
        throw cause;
      }
    }) as typeof real.openSync,
    readSync: ((fd: number, buffer: Buffer, offset: number, length: number, position: number | null) => {
      const record = active.get(fd);
      assert.ok(record, "instrumented descriptor is owned by the real reader");
      grow(record.path);
      if (record.path === options.failRead) {
        readFailed = true;
        throw new Error("injected read failure");
      }
      const requested = options.shortReads ? Math.min(length, 7) : length;
      const returned = real.readSync(fd, buffer, offset, requested, position);
      record.reads.push({ requested, returned });
      return returned;
    }) as typeof real.readSync,
    readFileSync: ((path: filesystem.PathOrFileDescriptor) => {
      pathnameReads.push(String(path));
      throw new Error("Workspace metadata must be read through the checked descriptor");
    }) as typeof real.readFileSync,
    closeSync: ((fd: number) => {
      const record = active.get(fd);
      assert.ok(record, "close belongs to the observed descriptor");
      record.closeCalls += 1;
      real.closeSync(fd);
      record.closed = true;
      active.delete(fd);
    }) as typeof real.closeSync,
  };
  mock.module("node:fs", () => ({ ...instrumented, default: instrumented }));
  try {
    const result = resolveWorkspaceForFileAction(fixture.local, fixture.managedRoot, fixture.context);
    return { result, opened, checks, grew, replaced, readFailed };
  } finally {
    // mock.restore() does not remove module mocks. Restore the complete original
    // module explicitly, including when a resolver/assertion fails.
    mock.module("node:fs", () => real);
    assert.deepEqual(pathnameReads, []);
  }
}

function assertClosed(opened: OpenRecord[]): void {
  for (const record of opened) {
    assert.equal(record.closeCalls, 1);
    assert.equal(record.closed, true);
  }
}

for (const linked of [false, true]) {
  test("accepts real " + (linked ? "linked" : "main") + " repository metadata", () => {
    withFixture(linked, (fixture) => {
      const seen = observe(fixture);
      assert.equal(seen.result, fixture.execution);
      const reached = seen.opened.filter((entry) => entry.reads.some((read) => read.returned > 0))
        .map((entry) => entry.role).sort();
      assert.deepEqual(reached, fixture.metadata.map((entry) => entry.role).sort(),
        "all real metadata consumers must be reached");
      assertClosed(seen.opened);
    });
  });
}

test("accepts an owner record at the existing 8192 byte boundary", () => {
  withFixture(false, (fixture) => {
    const original = real.readFileSync(fixture.owner);
    real.writeFileSync(fixture.owner, Buffer.concat([original, Buffer.alloc(8_192 - original.length, 0x20)]));
    const seen = observe(fixture);
    assert.equal(seen.result, fixture.execution);
    assertClosed(seen.opened);
  });
});

for (const role of ["owner", "managed-git", "source-git", "managed-common"]) {
  test("rejects oversized " + role + " metadata before any content read", () => {
    withFixture(true, (fixture) => {
      const target = fixture.metadata.find((entry) => entry.role === role)!;
      const original = real.readFileSync(target.path);
      real.writeFileSync(target.path,
        Buffer.concat([original, Buffer.alloc(target.maximum + 2 - original.length, 0x20)]));
      const seen = observe(fixture);
      assert.equal(seen.result, undefined);
      assert.ok(seen.checks.some((entry) => entry.role === role && entry.kind === "regular"),
        "the oversized target must actually reach its native lstat");
      assert.equal(seen.opened.some((entry) => entry.path === target.path), false);
      assertClosed(seen.opened);
    });
  });
}

for (const kind of ["directory", "fifo"] as const) {
  test.skipIf(kind === "fifo" && process.platform === "win32")(
    "rejects a real " + kind + " owner without attempting to read it", () => {
      withFixture(false, (fixture) => {
        const control = observe(fixture);
        assert.equal(control.result, fixture.execution);
        assert.ok(control.opened.some((entry) => entry.path === fixture.owner));
        real.unlinkSync(fixture.owner);
        if (kind === "directory") real.mkdirSync(fixture.owner);
        else {
          const fifo = spawnSync("mkfifo", [fixture.owner], { encoding: "utf8", timeout: 1_000 });
          assert.equal(fifo.status, 0, String(fifo.error ?? fifo.stderr));
        }
        const seen = observe(fixture);
        assert.equal(seen.result, undefined);
        assert.ok(seen.checks.some((entry) => entry.role === "owner" && entry.kind === kind),
          "the real nonregular owner must reach its native lstat");
        assert.equal(seen.opened.some((entry) => entry.path === fixture.owner), false);
        assertClosed(seen.opened);
      });
    });
}

test("rejects a real owner inode replaced after its initial lstat", () => {
  withFixture(false, (fixture) => {
    const seen = observe(fixture, { replaceAfterLstat: fixture.owner });
    assert.equal(seen.replaced, true);
    assert.equal(seen.result, undefined);
    assertClosed(seen.opened);
  });
});

test("caps actual bytes when valid owner JSON grows during reading", () => {
  withFixture(false, (fixture) => {
    const seen = observe(fixture, { grow: fixture.owner });
    assert.equal(seen.grew, true);
    assert.equal(seen.result, undefined);
    const bytes = seen.opened.filter((entry) => entry.path === fixture.owner)
      .flatMap((entry) => entry.reads).reduce((sum, read) => sum + read.returned, 0);
    assert.ok(bytes <= 8_193, "actual owner bytes must stop at limit + 1; saw " + String(bytes));
    assertClosed(seen.opened);
  });
});

test("completes real short reads across all linked metadata consumers", () => {
  withFixture(true, (fixture) => {
    const seen = observe(fixture, { shortReads: true });
    assert.equal(seen.result, fixture.execution);
    assert.deepEqual(seen.opened.map((entry) => entry.path).sort(), fixture.metadata.map((entry) => entry.path).sort());
    for (const record of seen.opened) {
      assert.ok(record.reads.length >= 2);
      assert.ok(record.reads.every((read) => read.requested <= 7));
      assert.equal(record.reads.reduce((sum, read) => sum + read.returned, 0), real.statSync(record.path).size);
    }
    assertClosed(seen.opened);
  });
});

test("closes every acquired descriptor after an actual read path throws", () => {
  withFixture(false, (fixture) => {
    const seen = observe(fixture, { failRead: fixture.owner });
    assert.equal(seen.readFailed, true);
    assert.equal(seen.result, undefined);
    assertClosed(seen.opened);
  });
});

test("rejects a name replaced after opening while closing the original descriptor", () => {
  withFixture(false, (fixture) => {
    const seen = observe(fixture, { replaceAfterOpen: fixture.owner });
    assert.equal(seen.replaced, true);
    assert.equal(seen.result, undefined);
    assertClosed(seen.opened);
  });
});

test.skipIf(process.platform === "win32")("retains rejection of a symlink owner", () => {
  withFixture(false, (fixture) => {
    real.renameSync(fixture.owner, fixture.owner + ".retained");
    real.symlinkSync(fixture.owner + ".retained", fixture.owner);
    const seen = observe(fixture);
    assert.equal(seen.result, undefined);
    assertClosed(seen.opened);
  });
});

test("retains rejection of malformed owner JSON", () => {
  withFixture(false, (fixture) => {
    real.writeFileSync(fixture.owner, '{"version":2');
    const seen = observe(fixture);
    assert.equal(seen.result, undefined);
    assertClosed(seen.opened);
  });
});
