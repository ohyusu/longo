import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { execFileSync } from "node:child_process";
import {
  mkdtempSync,
  mkdirSync,
  readFileSync,
  realpathSync,
  rmSync,
  symlinkSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { basename, dirname, join, relative, resolve } from "node:path";
import { afterEach, describe, test } from "node:test";
import {
  openWorkspaceEntry,
  resolveWorkspaceEntryForReveal,
  resolveWorkspaceForFileAction,
} from "../main/workspace-file-action.js";

const temporaryDirectories: string[] = [];

afterEach(() => {
  for (const directory of temporaryDirectories.splice(0)) {
    rmSync(directory, { recursive: true, force: true });
  }
});

describe("Desktop workspace file reveal boundary", () => {
  for (const [linkedSource, longRepositoryName] of [[false, false], [true, false], [false, true]] as const) {
    test(`binds file actions from a ${linkedSource ? "linked" : "main"} source checkout${longRepositoryName ? " with a long repository name" : ""}`, { timeout: 15_000 }, () => {
      let repository = fixture();
      if (longRepositoryName) {
        repository = join(repository, "r".repeat(243));
        mkdirSync(repository);
      }
      let localWorkspace = join(repository, "packages", "game");
      mkdirSync(localWorkspace, { recursive: true });
      writeFileSync(join(localWorkspace, "snake.ts"), "export const source = 'local';\n");
      git(repository, "init", "-b", "main");
      git(repository, "config", "user.name", "Longo Test");
      git(repository, "config", "user.email", "longo@example.invalid");
      git(repository, "add", ".");
      git(repository, "commit", "-m", "Base");
      if (linkedSource) {
        const linked = join(fixture(), "linked-source");
        git(repository, "worktree", "add", "--detach", linked, "HEAD");
        repository = realpathSync(linked);
        localWorkspace = join(repository, "packages", "game");
        const privateGit = resolve(repository, git(repository, "rev-parse", "--git-dir"));
        writeFileSync(join(repository, ".git"), `gitdir: ${relative(repository, privateGit)}\n`);
      }

      const sessionId = "task-worktree-file-action";
      const managedRoot = join(fixture(), "worktrees");
      mkdirSync(managedRoot);
      const repositoryDigest = sha256(realpathSync(repository));
      const sessionDigest = sha256(sessionId);
      const repositoryName = basename(repository).toLowerCase()
        .replace(/[^a-z0-9._-]+/gu, "-")
        .replace(/^-+|-+$/gu, "") || "workspace";
      const checkout = join(
        managedRoot,
        repositoryDigest.slice(0, 4),
        `${repositoryName.slice(0, 64)}-${sessionDigest.slice(0, 12)}`,
      );
      if (longRepositoryName) assert.equal(basename(checkout).length, 77);
      mkdirSync(join(managedRoot, repositoryDigest.slice(0, 4)));
      const taskBranch = `longo/task-${sessionDigest.slice(0, 12)}`;
      git(repository, "worktree", "add", "--no-checkout", "-b", taskBranch, checkout, "HEAD");
      git(checkout, "reset", "--hard", "--quiet", "HEAD");
      const baseCommit = git(checkout, "rev-parse", "--verify", "HEAD");
      const ownerPath = resolve(checkout, git(checkout, "rev-parse", "--git-path", "longo-session.json"));
      writeFileSync(ownerPath, JSON.stringify({
        version: 2,
        ownerSessionId: sessionId,
        repositoryRoot: realpathSync(repository),
        workspaceRelative: "packages/game",
        baseBranch: "main",
        baseCommit,
        sourceDirty: false,
        taskBranch,
      }));
      const worktreeWorkspace = join(checkout, "packages", "game");
      writeFileSync(join(worktreeWorkspace, "snake.ts"), "export const source = 'worktree';\n");

      const selected = resolveWorkspaceForFileAction(localWorkspace, managedRoot, {
        sessionId,
        executionEnvironment: "worktree",
      });
      assert.equal(selected, realpathSync(worktreeWorkspace));
      const foreignOwner = join(dirname(ownerPath), "other-session.json");
      const original = readFileSync(ownerPath, "utf8");
      const resolveOwner = () => resolveWorkspaceForFileAction(localWorkspace, managedRoot, {
        sessionId, executionEnvironment: "worktree",
      });
      writeFileSync(foreignOwner, original);
      assert.equal(resolveOwner(), undefined);
      rmSync(ownerPath);
      assert.equal(resolveOwner(), undefined);
      writeFileSync(ownerPath, original);
      rmSync(foreignOwner);
      symlinkSync(join(dirname(ownerPath), "absent-owner"), foreignOwner);
      assert.equal(resolveOwner(), undefined);
      rmSync(foreignOwner);
      for (const branch of ["other/task-" + sessionDigest.slice(0, 12), "longo/task-000000000000"]) {
        writeFileSync(ownerPath, JSON.stringify({ ...JSON.parse(original), taskBranch: branch }));
        assert.equal(resolveOwner(), undefined);
      }
      writeFileSync(ownerPath, original);
      assert.equal(resolveOwner(), selected);
      const selectedFile = resolveWorkspaceEntryForReveal(selected!, "snake.ts");
      assert.equal(readFileSync(selectedFile!, "utf8"), "export const source = 'worktree';\n");
      assert.equal(resolveWorkspaceForFileAction(localWorkspace, managedRoot, {
        sessionId,
        executionEnvironment: "local",
      }), realpathSync(localWorkspace));

      // Git's relative commondir is based on the private Git directory, whereas
      // rev-parse output is resolved against its own checkout working directory.
      const privateGit = dirname(ownerPath);
      const commonPointer = join(privateGit, "commondir");
      const originalCommon = readFileSync(commonPointer, "utf8");
      const common = realpathSync(resolve(privateGit, originalCommon.trim()));
      assert.equal(common, realpathSync(resolve(repository, git(repository, "rev-parse", "--git-common-dir"))));
      writeFileSync(commonPointer, `${common}\n`);
      assert.equal(resolveWorkspaceForFileAction(localWorkspace, managedRoot, {
        sessionId, executionEnvironment: "worktree",
      }), realpathSync(worktreeWorkspace));

      const foreignRepository = fixture();
      git(foreignRepository, "init", "-b", "main");
      writeFileSync(commonPointer, `${realpathSync(join(foreignRepository, ".git"))}\n`);
      assert.equal(resolveWorkspaceForFileAction(localWorkspace, managedRoot, {
        sessionId, executionEnvironment: "worktree",
      }), undefined);
      for (const invalid of ["", "../..\nextra\n", "../..\0\n", "x".repeat(4_097)]) {
        writeFileSync(commonPointer, invalid);
        assert.equal(resolveWorkspaceForFileAction(localWorkspace, managedRoot, {
          sessionId, executionEnvironment: "worktree",
        }), undefined);
      }
      rmSync(commonPointer);
      assert.equal(resolveWorkspaceForFileAction(localWorkspace, managedRoot, {
        sessionId, executionEnvironment: "worktree",
      }), undefined);
      const redirected = join(fixture(), "commondir");
      writeFileSync(redirected, originalCommon);
      symlinkSync(redirected, commonPointer);
      assert.equal(resolveWorkspaceForFileAction(localWorkspace, managedRoot, {
        sessionId, executionEnvironment: "worktree",
      }), undefined);
      rmSync(commonPointer);
      writeFileSync(commonPointer, originalCommon);
      const originalOwner = readFileSync(ownerPath, "utf8");

      writeFileSync(ownerPath, JSON.stringify({
        version: 2,
        ownerSessionId: "another-task",
        repositoryRoot: realpathSync(repository),
        workspaceRelative: "packages/game",
        baseBranch: "main",
        baseCommit,
        sourceDirty: false,
        taskBranch,
      }));
      assert.equal(resolveWorkspaceForFileAction(localWorkspace, managedRoot, {
        sessionId,
        executionEnvironment: "worktree",
      }), undefined);
      writeFileSync(ownerPath, originalOwner);
      rmSync(worktreeWorkspace, { recursive: true, force: true });
      symlinkSync(localWorkspace, worktreeWorkspace);
      assert.equal(resolveWorkspaceForFileAction(localWorkspace, managedRoot, {
        sessionId, executionEnvironment: "worktree",
      }), undefined);
    });
  }

  test("accepts existing regular files and directories under the canonical workspace", () => {
    const workspace = fixture();
    mkdirSync(join(workspace, "src"));
    writeFileSync(join(workspace, "src", "Main.java"), "final class Main {}\n");

    assert.equal(
      resolveWorkspaceEntryForReveal(workspace, "src/Main.java"),
      realpathSync(join(workspace, "src", "Main.java")),
    );
    assert.equal(
      resolveWorkspaceEntryForReveal(workspace, "src"),
      realpathSync(join(workspace, "src")),
    );
  });

  test("rejects absolute, traversal, ambiguous, missing and control-character paths", () => {
    const workspace = fixture();
    writeFileSync(join(workspace, "visible.txt"), "visible\n");
    for (const candidate of [
      "",
      ".",
      "../outside.txt",
      "nested/../visible.txt",
      "nested//visible.txt",
      "/etc/passwd",
      "C:\\Windows\\System32",
      "visible.txt\nignored",
      "missing.txt",
    ]) {
      assert.equal(resolveWorkspaceEntryForReveal(workspace, candidate), undefined, candidate);
    }
  });

  test("rejects symlinks even when their current target remains inside the workspace", () => {
    const workspace = fixture();
    mkdirSync(join(workspace, "real"));
    writeFileSync(join(workspace, "real", "Main.java"), "final class Main {}\n");
    symlinkSync(join(workspace, "real"), join(workspace, "linked"));

    assert.equal(resolveWorkspaceEntryForReveal(workspace, "linked/Main.java"), undefined);
  });

  test("opens only a revalidated entry and preserves the OS settlement", async () => {
    const workspace = fixture();
    writeFileSync(join(workspace, "Main.java"), "final class Main {}\n");
    const opened: string[] = [];
    assert.equal(await openWorkspaceEntry(workspace, "Main.java", async (entry) => {
      opened.push(entry);
      return "";
    }), "opened");
    assert.deepEqual(opened, [realpathSync(join(workspace, "Main.java"))]);
    assert.equal(await openWorkspaceEntry(workspace, "../outside", async () => ""), "invalid");
    assert.equal(await openWorkspaceEntry(workspace, "Main.java", async () => "No application"), "failed");
    assert.equal(await openWorkspaceEntry(workspace, "Main.java", async () => {
      throw new Error("OS handler failed");
    }), "failed");
  });
});

function fixture(): string {
  const directory = mkdtempSync(join(tmpdir(), "longo-reveal-"));
  temporaryDirectories.push(directory);
  return directory;
}

function git(directory: string, ...arguments_: readonly string[]): string {
  return execFileSync("git", ["-C", directory, ...arguments_], {
    encoding: "utf8",
    env: {
      ...process.env,
      GIT_CONFIG_NOSYSTEM: "1",
      GIT_CONFIG_GLOBAL: "/dev/null",
    },
  }).trim();
}

function sha256(value: string): string {
  return createHash("sha256").update(value, "utf8").digest("hex");
}
