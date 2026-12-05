import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdir, mkdtemp, readFile, realpath, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { LongoAppClient, spawnAppServer } from "@ohyusu/longo-app-client";
import {
  resolveWorkspaceEntryForReveal,
  resolveWorkspaceForFileAction,
} from "../main/workspace-file-action.js";

type HostOwnership = { exitConfirmed: boolean };

/** Runs only in the existing current-source Product bundle qualification. */
export async function verifyJavaManagedWorktreeFileActions(runtime: string): Promise<void> {
  const root = await mkdtemp(join(tmpdir(), "longo-desktop-java-worktree-"));
  const repository = join(root, "r".repeat(243));
  const workspace = join(repository, "packages", "game");
  const sessions = join(root, "sessions");
  const managedRoot = join(root, "worktrees");
  const sessionId = "desktop-java-worktree-smoke";
  const canary = "Java-created checkout, Desktop-resolved file\n";
  const ownedHosts: HostOwnership[] = [];
  const failures: unknown[] = [];
  const gitEnvironment = {
    PATH: process.env.PATH ?? "/usr/bin:/bin",
    GIT_CONFIG_NOSYSTEM: "1",
    GIT_CONFIG_GLOBAL: join(root, "git-config"),
    GIT_TERMINAL_PROMPT: "0",
  };
  const git = (directory: string, ...args: readonly string[]): string =>
    execFileSync("git", ["-C", directory, ...args], {
      encoding: "utf8", env: gitEnvironment,
      timeout: 10_000, killSignal: "SIGKILL", maxBuffer: 65_536,
    }).trimEnd();
  try {
    await mkdir(workspace, { recursive: true });
    await mkdir(join(root, "hooks"));
    await writeFile(gitEnvironment.GIT_CONFIG_GLOBAL, "");
    await writeFile(join(workspace, "canary.txt"), canary);
    git(repository, "init", "-b", "main");
    git(repository, "config", "user.name", "Longo Code Smoke");
    git(repository, "config", "user.email", "desktop-smoke@invalid.example");
    git(repository, "config", "core.hooksPath", join(root, "hooks"));
    git(repository, "config", "commit.gpgSign", "false");
    git(repository, "add", "packages/game/canary.txt");
    git(repository, "commit", "-m", "Managed worktree fixture");

    const create = () => {
      const ownership: HostOwnership = { exitConfirmed: false };
      ownedHosts.push(ownership);
      return createWithOwnedHost(runtime, workspace, sessions, sessionId, gitEnvironment, ownership);
    };
    const created = await create();
    // The first owned Host has physically exited before a new Host reads its state.
    const restored = await create();
    assert.equal(restored.workspacePath, created.workspacePath);
    assert.equal(restored.baseCommit, created.baseCommit);
    assert.equal(restored.repositoryRoot, await realpath(repository));
    const context = { sessionId, executionEnvironment: "worktree" };
    const resolved = resolveWorkspaceForFileAction(workspace, managedRoot, context);
    assert.equal(resolved, await realpath(restored.workspacePath));
    assert.ok(resolved);
    const entry = resolveWorkspaceEntryForReveal(resolved, "canary.txt");
    assert.ok(entry);
    assert.equal(await readFile(entry, "utf8"), canary);
    assert.equal(resolveWorkspaceForFileAction(workspace, managedRoot, {
      ...context, sessionId: "another-session",
    }), undefined);

    const ownerPath = resolve(restored.workspacePath,
      git(restored.workspacePath, "rev-parse", "--git-path", "longo-session.json"));
    const originalOwner = await readFile(ownerPath, "utf8");
    const owner = JSON.parse(originalOwner) as Record<string, unknown>;
    try {
      await writeFile(ownerPath, JSON.stringify({ ...owner, ownerSessionId: "another-session" }));
      assert.equal(resolveWorkspaceForFileAction(workspace, managedRoot, context), undefined);
    } finally {
      await writeFile(ownerPath, originalOwner);
    }
    assert.equal(resolveWorkspaceForFileAction(workspace, managedRoot, context), resolved);
  } catch (failure) {
    failures.push(failure);
  } finally {
    if (ownedHosts.some((host) => !host.exitConfirmed)) {
      failures.push(new Error("Managed worktree fixture retained because Host exit was not confirmed: " + root));
    } else {
      try {
        await rm(root, { recursive: true, force: true });
      } catch (failure) {
        failures.push(failure);
      }
    }
  }
  if (failures.length === 1) throw failures[0];
  if (failures.length > 1) {
    throw new AggregateError(failures, "Java managed worktree qualification or cleanup failed");
  }
}

async function createWithOwnedHost(
  runtime: string,
  workspace: string,
  sessions: string,
  sessionId: string,
  gitEnvironment: Readonly<Record<string, string>>,
  ownership: HostOwnership,
): Promise<Awaited<ReturnType<LongoAppClient["createManagedWorktree"]>>> {
  let diagnostics = "";
  const transport = spawnAppServer({
    command: runtime, cwd: workspace,
    env: {
      ...gitEnvironment,
      JAVA_HOME: "/longo/bundled-runtime-only",
      LONGO_WORKSPACE: workspace,
      LONGO_SESSION_DIRECTORY: sessions,
      LONGO_PROVIDER: "deepseek",
      LONGO_MODEL: "deepseek-v4-flash",
      LONGO_BASE_URL: "http://127.0.0.1:1/v1",
      DEEPSEEK_API_KEY: "non-secret-managed-worktree-smoke",
    },
    gracefulExitMilliseconds: 5_000,
    onDiagnostic: (chunk) => { diagnostics = (diagnostics + chunk).slice(-16_384); },
  });
  let client: LongoAppClient | undefined;
  let timer: ReturnType<typeof setTimeout> | undefined;
  let created: Awaited<ReturnType<LongoAppClient["createManagedWorktree"]>> | undefined;
  const failures: unknown[] = [];
  try {
    const ownedClient = new LongoAppClient(transport, {
      clientVersion: "desktop-java-managed-worktree-smoke",
    });
    client = ownedClient;
    created = await Promise.race([
      (async () => {
        await ownedClient.initialize();
        return ownedClient.createManagedWorktree({ sessionId });
      })(),
      new Promise<never>((_resolve, reject) => {
        timer = setTimeout(() => reject(new Error("Managed worktree Host exceeded 30000ms")), 30_000);
      }),
    ]);
  } catch (failure) {
    failures.push(failure);
  } finally {
    clearTimeout(timer);
    try {
      const exit = await (client === undefined ? transport.close() : client.close());
      ownership.exitConfirmed = true;
      assert.deepEqual(exit, { code: 0, signal: null });
    } catch (failure) {
      failures.push(failure);
    }
  }
  if (failures.length > 0) {
    throw new AggregateError(failures, `Java managed worktree qualification failed\n${diagnostics}`);
  }
  assert.ok(created);
  return created;
}
