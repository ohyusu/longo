import assert from "node:assert/strict";
import {
  chmodSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  realpathSync,
  rmSync,
  statSync,
  symlinkSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { afterEach, describe, test } from "node:test";
import {
  admitWorkspaceOpen,
  canonicalWorkspaceDirectory,
  MAX_RECENT_WORKSPACES,
  readRecentWorkspace,
  readRecentWorkspaces,
  resolveRecentWorkspace,
  resolveRecentWorkspaceLaunch,
  writeRecentWorkspace,
} from "../main/workspace-state.js";

import { sessionJournal } from "../main/session-journal.js";

const roots: string[] = [];

afterEach(() => {
  while (roots.length > 0) {
    const root = roots.pop();
    if (root !== undefined) rmSync(root, { recursive: true, force: true });
  }
});

function fixture(): { readonly root: string; readonly workspace: string; readonly state: string } {
  const root = mkdtempSync(join(tmpdir(), "longo-workspace-state-"));
  roots.push(root);
  const workspace = join(root, "workspace");
  mkdirSync(workspace);
  return { root, workspace, state: join(root, "state", "workspace.json") };
}

describe("Desktop recent workspace state", () => {
  test("persists a canonical MRU project and restores it with private permissions", () => {
    const { workspace, state } = fixture();
    const openedAt = new Date("2026-08-23T00:00:00.000Z");
    const canonical = writeRecentWorkspace(state, workspace, { openedAt });

    assert.equal(canonical, realpathSync.native(workspace));
    assert.equal(readRecentWorkspace(state), canonical);
    assert.deepEqual(JSON.parse(readFileSync(state, "utf8")), {
      version: 1,
      workspaces: [{ path: canonical, lastOpenedAt: openedAt.toISOString(), sessionId: null }],
    });
    if (process.platform !== "win32") {
      assert.equal(statSync(state).mode & 0o777, 0o600);
    }
  });

  test("orders projects by last open, deduplicates paths, and publishes atomically", () => {
    const { root, workspace, state } = fixture();
    const second = join(root, "second");
    mkdirSync(second);
    writeRecentWorkspace(state, workspace, { openedAt: new Date("2026-08-23T00:00:00.000Z") });
    writeRecentWorkspace(state, second, { openedAt: new Date("2026-08-23T00:01:00.000Z") });
    writeRecentWorkspace(state, workspace, { openedAt: new Date("2026-08-23T00:02:00.000Z") });

    assert.deepEqual(readRecentWorkspaces(state).map((entry) => entry.path), [
      realpathSync.native(workspace),
      realpathSync.native(second),
    ]);
    assert.equal(resolveRecentWorkspace(state, realpathSync.native(second)), realpathSync.native(second));
    assert.equal(resolveRecentWorkspace(state, join(root, "unissued")), undefined);
    assert.equal(resolveRecentWorkspace(state, { path: second }), undefined);
    assert.equal(
      statSync(join(root, "state")).isDirectory(),
      true,
    );
  });

  test("requires exact native confirmation for Java-catalog paths outside the MRU", () => {
    const { root, workspace, state } = fixture();
    const older = join(root, "older-project");
    const other = join(root, "other-project");
    mkdirSync(older);
    mkdirSync(other);
    writeRecentWorkspace(state, workspace);

    assert.deepEqual(admitWorkspaceOpen(state, workspace), {
      status: "authorized",
      path: realpathSync.native(workspace),
    });
    assert.deepEqual(admitWorkspaceOpen(state, older), {
      status: "confirmation-required",
      path: realpathSync.native(older),
    });
    assert.deepEqual(admitWorkspaceOpen(state, older, older), {
      status: "authorized",
      path: realpathSync.native(older),
    });
    assert.deepEqual(admitWorkspaceOpen(state, older, other), {
      status: "confirmation-mismatch",
    });
    assert.deepEqual(admitWorkspaceOpen(state, join(root, "missing")), {
      status: "unavailable",
    });
  });

  test("ignores stale, corrupt, oversized, symlinked, and future-version state", () => {
    const { root, workspace, state } = fixture();
    mkdirSync(resolve(state, ".."), { recursive: true });

    writeFileSync(state, "not-json", "utf8");
    assert.equal(readRecentWorkspace(state), undefined);
    writeFileSync(state, JSON.stringify({ version: 2, workspaces: [] }), "utf8");
    assert.equal(readRecentWorkspace(state), undefined);
    writeFileSync(state, "x".repeat(16_385), "utf8");
    assert.equal(readRecentWorkspace(state), undefined);

    rmSync(state);
    const target = join(root, "linked-state.json");
    writeFileSync(target, JSON.stringify({ version: 1, workspace }), "utf8");
    symlinkSync(target, state);
    assert.equal(readRecentWorkspace(state), undefined);

    rmSync(workspace, { recursive: true });
    assert.equal(canonicalWorkspaceDirectory(workspace), undefined);
  });

  test("rejects files, relative paths, control characters, and unreadable state", () => {
    const { root, state } = fixture();
    const file = join(root, "file.txt");
    writeFileSync(file, "x", "utf8");
    assert.equal(canonicalWorkspaceDirectory(file), undefined);
    assert.equal(canonicalWorkspaceDirectory("relative/workspace"), undefined);
    assert.equal(canonicalWorkspaceDirectory(`${root}\nworkspace`), undefined);
    assert.equal(readRecentWorkspace(join(root, "missing.json")), undefined);

    if (process.platform !== "win32") {
      mkdirSync(resolve(state, ".."), { recursive: true });
      writeFileSync(state, JSON.stringify({
        version: 1,
        workspaces: [{ path: root, lastOpenedAt: "2026-08-23T00:00:00.000Z", sessionId: null }],
      }), "utf8");
      chmodSync(state, 0o000);
      // Root-owned CI can still read mode 000; shape and stale-path tests cover
      // the fail-closed parser independently of the current process privilege.
      assert.ok(
        readRecentWorkspace(state) === realpathSync.native(root)
          || readRecentWorkspace(state) === undefined,
      );
    }
  });

  test("bounds the catalog and drops missing projects without disturbing valid entries", () => {
    const { root, workspace, state } = fixture();
    const paths = [workspace];
    for (let index = 0; index < MAX_RECENT_WORKSPACES + 2; index++) {
      const path = join(root, `workspace-${String(index)}`);
      mkdirSync(path);
      paths.push(path);
      writeRecentWorkspace(state, path, { openedAt: new Date(1_775_000_000_000 + index * 1_000) });
    }
    assert.equal(readRecentWorkspaces(state).length, MAX_RECENT_WORKSPACES);
    const newest = realpathSync.native(paths.at(-1)!);
    assert.equal(readRecentWorkspace(state), newest);

    rmSync(paths.at(-2)!, { recursive: true });
    const remaining = readRecentWorkspaces(state);
    assert.equal(remaining.some((entry) => entry.path === paths.at(-2)), false);
    assert.equal(remaining[0]?.path, newest);
  });

  test("keeps self-written escaped POSIX workspace paths within the readable byte budget",
    { skip: process.platform === "win32" }, () => {
      const { root, state } = fixture();
      const paths: string[] = [];
      const segment = '"'.repeat(160);
      const openedAt = new Date("2026-08-23T00:00:00.000Z");
      for (let index = 0; index < MAX_RECENT_WORKSPACES; index++) {
        const path = join(root, `project-${String(index)}`, segment, segment, segment, segment);
        mkdirSync(path, { recursive: true });
        const canonical = realpathSync.native(path);
        assert.ok(Buffer.byteLength(canonical, "utf8") < 1_024);
        paths.push(canonical);
      }
      const oversized = JSON.stringify({
        version: 1,
        workspaces: paths.map((path) => ({
          path, lastOpenedAt: openedAt.toISOString(), sessionId: null,
        })),
      });
      assert.ok(Buffer.byteLength(oversized, "utf8") > 16_384);
      for (let index = 0; index < paths.length; index++) {
        const canonical = writeRecentWorkspace(state, paths[index]!, { openedAt });
        const retained = readRecentWorkspaces(state);
        assert.equal(retained[0]?.path, canonical,
          `self-written state must remain readable (bytes=${String(statSync(state).size)})`);
        assert.ok(statSync(state).size <= 16_384);
        assert.deepEqual(retained.map((entry) => entry.path),
          paths.slice(0, index + 1).reverse().slice(0, retained.length));
      }
      assert.ok(readRecentWorkspaces(state).length < MAX_RECENT_WORKSPACES);
    });

  test("fails closed for malformed catalog entries and timestamps", () => {
    const { workspace, state } = fixture();
    mkdirSync(resolve(state, ".."), { recursive: true });
    for (const workspaces of [
      [{ path: workspace, lastOpenedAt: "not-a-time", sessionId: null }],
      [{ path: workspace, lastOpenedAt: "2026-08-23T00:00:00.000Z", sessionId: null, extra: true }],
      Array.from({ length: MAX_RECENT_WORKSPACES + 1 }, () => ({
        path: workspace,
        lastOpenedAt: "2026-08-23T00:00:00.000Z",
        sessionId: null,
      })),
    ]) {
      writeFileSync(state, JSON.stringify({ version: 1, workspaces }), "utf8");
      assert.deepEqual(readRecentWorkspaces(state), []);
    }
  });

  test("persists only a bounded opaque task launch hint and clears it explicitly", () => {
    const { workspace, state } = fixture();
    writeRecentWorkspace(state, workspace, {
      sessionId: "session:review-12",
      openedAt: new Date("2026-08-23T00:00:00.000Z"),
    });
    assert.equal(readRecentWorkspaces(state)[0]?.sessionId, "session:review-12");

    writeRecentWorkspace(state, workspace, {
      openedAt: new Date("2026-08-23T00:01:00.000Z"),
    });
    assert.equal(readRecentWorkspaces(state)[0]?.sessionId, null);
    assert.throws(
      () => writeRecentWorkspace(state, workspace, { sessionId: "bad task/id" }),
      /launch hint is invalid/u,
    );
  });

  test("restores the exact task hint when an explicit workspace is reopened", () => {
    const { root, workspace, state } = fixture();
    const other = join(root, "other");
    mkdirSync(other);
    writeRecentWorkspace(state, other, { sessionId: "session-other" });
    writeRecentWorkspace(state, workspace, { sessionId: "session-selected" });

    const selected = resolveRecentWorkspaceLaunch(state, realpathSync.native(workspace));
    assert.equal(selected?.path, realpathSync.native(workspace));
    assert.equal(selected?.sessionId, "session-selected");
    assert.equal(
      resolveRecentWorkspaceLaunch(state, realpathSync.native(other))?.sessionId,
      "session-other",
    );
    assert.equal(resolveRecentWorkspaceLaunch(state, join(root, "missing")), undefined);
    assert.equal(resolveRecentWorkspaceLaunch(state, { path: workspace }), undefined);
  });
});

test("a new Desktop host reads only its own workspace and authenticated parent journals", () => {
  const { root, workspace } = fixture();
  const key = "compileflow.original-session-intents.v1.owner";
  const retained = JSON.stringify([{ original: { commandKey: "first" } }]);
  sessionJournal(root, workspace, key, retained);
  assert.equal(sessionJournal(root, workspace, key), retained);
  assert.equal(sessionJournal(root, workspace, key + "2"), null);
  assert.equal(sessionJournal(root, root, key), null);
  assert.throws(() => sessionJournal(root, workspace, key + "/other", retained));
  assert.throws(() => sessionJournal(root, workspace, key, "x".repeat(4_194_305)));
  assert.equal(sessionJournal(root, workspace, key), retained);
});
