import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { readFileSync, realpathSync } from "node:fs";
import { access, mkdir, mkdtemp, readFile, realpath, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { after, test } from "node:test";
import { createContext, runInContext } from "node:vm";
import * as ts from "typescript";

const sourceUrl = new URL("./managed-worktree-producer.fixture.ts", import.meta.url);
const sourceBytes = readFileSync(sourceUrl);
const sourceSha256 = createHash("sha256").update(sourceBytes).digest("hex");
const source = ts.createSourceFile(sourceUrl.pathname, sourceBytes.toString("utf8"), ts.ScriptTarget.Latest, true);
const allowedImports = new Set([
  "node:assert/strict", "node:child_process", "node:fs/promises", "node:os", "node:path",
  "@ohyusu/longo-app-client", "../main/workspace-file-action.js",
]);
const imports = source.statements.filter(ts.isImportDeclaration);
assert.equal(imports.length, allowedImports.size);
for (const declaration of imports) {
  assert.ok(ts.isStringLiteral(declaration.moduleSpecifier));
  assert.ok(allowedImports.delete(declaration.moduleSpecifier.text), "Unexpected or duplicate fixture dependency");
}
assert.equal(allowedImports.size, 0);
for (const name of ["verifyJavaManagedWorktreeFileActions", "createWithOwnedHost"]) {
  assert.equal(source.statements.filter((node) =>
    ts.isFunctionDeclaration(node) && node.name?.text === name).length, 1);
}
// The complete current source remains intact except for imports. No owner state,
// business statements, catch/finally, or cleanup algorithm is supplied by the test.
const executable = ts.transpileModule(
  source.statements.filter((node) => !ts.isImportDeclaration(node)).map((node) => node.getFullText(source)).join("\n"),
  { compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS } },
).outputText;
process.stdout.write("[managed-worktree-owner] source-sha256=" + sourceSha256 + "\n");

const disposers: Array<() => Promise<void>> = [];
after(async () => {
  const outcomes = await Promise.allSettled(disposers.map((dispose) => dispose()));
  const failures = outcomes.flatMap((outcome) => outcome.status === "rejected" ? [outcome.reason] : []);
  if (failures.length > 0) throw new AggregateError(failures, "Controlled test-owned directory cleanup failed");
});

type Exit = { code: number | null; signal: string | null };
type Deferred<T> = { promise: Promise<T>; resolve: (value: T) => void };
type Plan = {
  gate?: Deferred<Exit>;
  closeFailure?: { value: unknown };
  initializeFailure?: { value: unknown };
  exit?: Exit;
};
type Outcome = { status: "fulfilled" } | { status: "rejected"; cause: unknown };

function deferred<T>(): Deferred<T> {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((accept) => { resolve = accept; });
  return { promise, resolve };
}

async function bounded<T>(pending: Promise<T>): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  try {
    return await Promise.race([pending, new Promise<never>((_resolve, reject) => {
      timer = setTimeout(() => reject(new Error("Controlled fixture boundary did not settle within 5000ms")), 5_000);
    })]);
  } finally {
    clearTimeout(timer);
  }
}

function leaves(cause: unknown): unknown[] {
  return cause instanceof AggregateError ? cause.errors.flatMap(leaves) : [cause];
}

function failureText(cause: unknown): string {
  if (cause instanceof AggregateError) return [cause.message, ...cause.errors.map(failureText)].join("\n");
  return cause instanceof Error ? cause.message : String(cause);
}

function rejected(outcome: Outcome): unknown {
  assert.ok(outcome.status === "rejected", "Qualification must remain rejected");
  return outcome.cause;
}

async function fixture(plans: readonly Plan[], cleanupFailure?: Error) {
  const testRoot = await mkdtemp(join(tmpdir(), "longo-worktree-owner-test-"));
  let ownedRoot: string | undefined;
  let pending: Promise<Outcome> | undefined;
  const calls: string[] = [];
  const closing = plans.map(() => deferred<void>());
  let launches = 0;
  let realmExit!: (value: Exit) => Exit;
  disposers.push(async () => {
    for (const plan of plans) plan.gate?.resolve({ code: 0, signal: null });
    if (pending !== undefined) await bounded(pending);
    // Test-owned cleanup, after every controlled boundary settles. This is never
    // counted as a successful cleanup by the fixture under review.
    await rm(testRoot, { recursive: true, force: true });
  });

  type Host = { number: number; workspace: string; close: () => Promise<Exit> };

  const exports: { verifyJavaManagedWorktreeFileActions?: (runtime: string) => Promise<void> } = {};
  const context = createContext({
    exports, assert, Error, AggregateError, Promise, Set, Map,
    setTimeout, clearTimeout, process: { env: { PATH: "" } },
    join, resolve, tmpdir, mkdir, readFile, realpath, writeFile,
    mkdtemp: async (prefix: string): Promise<string> => {
      assert.equal(prefix, join(tmpdir(), "longo-desktop-java-worktree-"));
      assert.equal(ownedRoot, undefined);
      ownedRoot = await mkdtemp(join(testRoot, "fixture-"));
      return ownedRoot;
    },
    rm: async (path: string, options: { recursive: boolean; force: boolean }): Promise<void> => {
      assert.equal(path, ownedRoot);
      assert.equal(options.recursive, true);
      assert.equal(options.force, true);
      calls.push("remove-root");
      if (cleanupFailure !== undefined) throw cleanupFailure;
      await rm(path, options);
    },
    execFileSync: (command: string, args: readonly string[]): string => {
      // No command is launched. Worktree/Git behavior is outside this owner test.
      assert.equal(command, "git");
      assert.equal(args[0], "-C");
      return args[2] === "rev-parse" ? ".controlled-owner.json\n" : "";
    },
    spawnAppServer: (options: {
      command: string; cwd: string; gracefulExitMilliseconds: number;
      onDiagnostic: (chunk: string) => void;
    }): Host => {
      assert.equal(options.command, "controlled-bundled-host");
      assert.equal(options.gracefulExitMilliseconds, 5_000);
      const number = ++launches;
      const plan = plans[number - 1];
      assert.ok(plan, "Unexpected additional Host launch");
      calls.push("spawn:" + number);
      options.onDiagnostic("controlled Host " + number + " diagnostics\n");
      return {
        number, workspace: options.cwd,
        close: async (): Promise<Exit> => {
          calls.push("close:" + number);
          closing[number - 1]!.resolve();
          if (plan.closeFailure !== undefined) throw plan.closeFailure.value;
          const value = plan.gate === undefined ? plan.exit ?? { code: 0, signal: null } : await plan.gate.promise;
          calls.push("close-fulfilled:" + number);
          return realmExit(value);
        },
      };
    },
    LongoAppClient: class {
      constructor(private readonly host: Host) {}
      async initialize(): Promise<void> {
        calls.push("initialize:" + this.host.number);
        const failure = plans[this.host.number - 1]!.initializeFailure;
        if (failure !== undefined) throw failure.value;
      }
      async createManagedWorktree(input: { sessionId: string }) {
        calls.push("create:" + this.host.number);
        await writeFile(join(this.host.workspace, ".controlled-owner.json"),
          JSON.stringify({ ownerSessionId: input.sessionId }));
        return {
          workspacePath: await realpath(this.host.workspace),
          repositoryRoot: await realpath(resolve(this.host.workspace, "../..")),
          baseCommit: "controlled-same-receipt",
        };
      }
      close(): Promise<Exit> { return this.host.close(); }
    },
    resolveWorkspaceForFileAction: (workspace: string, _managedRoot: string, owner: { sessionId: string }) => {
      // Controlled resolver boundary: this test does not qualify the real resolver.
      const saved = JSON.parse(readFileSync(join(workspace, ".controlled-owner.json"), "utf8")) as { ownerSessionId: string };
      return saved.ownerSessionId === owner.sessionId ? realpathSync(workspace) : undefined;
    },
    resolveWorkspaceEntryForReveal: (workspace: string, entry: string) => {
      assert.equal(entry, "canary.txt");
      return join(workspace, entry);
    },
  });
  // Return plain exit values in the fixture's realm so the real strict assertion
  // compares their fields without an unrelated VM prototype mismatch.
  realmExit = runInContext("(value) => ({ ...value })", context) as (value: Exit) => Exit;
  runInContext(executable, context);
  assert.equal(typeof exports.verifyJavaManagedWorktreeFileActions, "function");

  return {
    calls,
    start(): void {
      assert.equal(pending, undefined);
      pending = exports.verifyJavaManagedWorktreeFileActions!("controlled-bundled-host")
        .then((): Outcome => ({ status: "fulfilled" }), (cause: unknown): Outcome => ({ status: "rejected", cause }));
    },
    async waitForClose(number: number): Promise<void> { await bounded(closing[number - 1]!.promise); },
    async finish(): Promise<Outcome> { assert.ok(pending); return bounded(pending); },
    root(): string { assert.ok(ownedRoot); return ownedRoot; },
    async rootExists(): Promise<boolean> {
      assert.ok(ownedRoot);
      try { await access(ownedRoot); return true; }
      catch (cause) {
        if (cause instanceof Error && "code" in cause && cause.code === "ENOENT") return false;
        throw cause;
      }
    },
  };
}

test("waits for each fulfilled close before second launch and removes root only after both", { timeout: 10_000 }, async () => {
  const first = deferred<Exit>();
  const second = deferred<Exit>();
  const f = await fixture([{ gate: first }, { gate: second }]);
  f.start();
  await f.waitForClose(1);
  assert.equal(f.calls.filter((call) => call.startsWith("spawn:")).length, 1);
  assert.equal(f.calls.includes("remove-root"), false);
  first.resolve({ code: 0, signal: null });
  await f.waitForClose(2);
  assert.ok(f.calls.indexOf("close-fulfilled:1") < f.calls.indexOf("spawn:2"));
  assert.equal(f.calls.includes("remove-root"), false);
  second.resolve({ code: 0, signal: null });
  assert.equal((await f.finish()).status, "fulfilled");
  assert.ok(f.calls.indexOf("close-fulfilled:2") < f.calls.indexOf("remove-root"));
  assert.equal(await f.rootExists(), false);
});

test("retains root when the second close rejects after the first Host already stopped", { timeout: 10_000 }, async () => {
  const denied = Object.assign(new Error("controlled close rejection"), { code: "EPERM" });
  const f = await fixture([{}, { closeFailure: { value: denied } }]);
  f.start();
  const cause = rejected(await f.finish());
  assert.ok(f.calls.indexOf("close-fulfilled:1") < f.calls.indexOf("spawn:2"));
  assert.equal(await f.rootExists(), true);
  assert.equal(f.calls.includes("remove-root"), false);
  assert.ok(leaves(cause).includes(denied));
  assert.ok(failureText(cause).includes(f.root()));
  assert.match(failureText(cause), /controlled Host 2 diagnostics/u);
});

test("preserves initialize throw undefined and original close rejection with retained-root diagnostic", { timeout: 10_000 }, async () => {
  const denied = new Error("controlled close rejection after initialization failure");
  const f = await fixture([{ initializeFailure: { value: undefined }, closeFailure: { value: denied } }]);
  f.start();
  const cause = rejected(await f.finish());
  assert.equal(await f.rootExists(), true);
  assert.equal(f.calls.includes("remove-root"), false);
  assert.ok(leaves(cause).includes(undefined));
  assert.ok(leaves(cause).includes(denied));
  assert.ok(failureText(cause).includes(f.root()));
});

test("removes root after nonzero fulfilled exit while keeping qualification rejected", { timeout: 10_000 }, async () => {
  const f = await fixture([{ exit: { code: 7, signal: null } }]);
  f.start();
  const cause = rejected(await f.finish());
  assert.equal(f.calls.filter((call) => call.startsWith("spawn:")).length, 1);
  assert.ok(f.calls.indexOf("close-fulfilled:1") < f.calls.indexOf("remove-root"));
  assert.equal(await f.rootExists(), false);
  assert.ok(leaves(cause).some((error) => error instanceof Error && error.name === "AssertionError"));
});

test("preserves original initialize failure and cleanup failure after confirmed exit", { timeout: 10_000 }, async () => {
  const primary = new Error("controlled initialization failure");
  const cleanup = new Error("controlled directory removal failure");
  const f = await fixture([{ initializeFailure: { value: primary } }], cleanup);
  f.start();
  const cause = rejected(await f.finish());
  assert.ok(f.calls.indexOf("close-fulfilled:1") < f.calls.indexOf("remove-root"));
  assert.equal(await f.rootExists(), true);
  assert.ok(leaves(cause).includes(primary));
  assert.ok(leaves(cause).includes(cleanup));
});
