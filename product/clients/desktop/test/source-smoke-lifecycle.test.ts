import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { EventEmitter } from "node:events";
import { readFileSync } from "node:fs";
import { PassThrough } from "node:stream";
import { test } from "node:test";
import { createContext, runInContext } from "node:vm";
import * as ts from "typescript";

const sourceUrl = new URL("../scripts/smoke-source-app.ts", import.meta.url);
const sourceBytes = readFileSync(sourceUrl);
const sourceSha256 = createHash("sha256").update(sourceBytes).digest("hex");
const source = ts.createSourceFile(sourceUrl.pathname, sourceBytes.toString("utf8"), ts.ScriptTarget.Latest, true);
const entries = source.statements.filter(ts.isTryStatement);
assert.equal(entries.length, 1, "Expected exactly one source-smoke entry try");
const entry = entries[0]!;
assert.ok(entry.finallyBlock, "Source-smoke entry must own cleanup");
const entryIndex = source.statements.indexOf(entry);
const resourceNames = new Set(["provider", "projectSwitchProvider"]);
const constants = new Set(["MAX_OUTPUT_BYTES", "TIMEOUT_MS", "DAILY_WORKFLOW_TIMEOUT_MS", "SMOKE_CLEANUP_TIMEOUT_MS"]);

function declaration(name: string): string {
  const found = source.statements.filter((node) => ts.isFunctionDeclaration(node) && node.name?.text === name);
  assert.equal(found.length, 1, "Expected exactly one current source function: " + name);
  return found[0]!.getText(source).replace(/^export\s+/u, "");
}

function pureInitializer(node: ts.Expression | undefined): boolean {
  return node === undefined || ts.isNumericLiteral(node) || ts.isStringLiteral(node)
    || node.kind === ts.SyntaxKind.TrueKeyword || node.kind === ts.SyntaxKind.FalseKeyword
    || node.kind === ts.SyntaxKind.NullKeyword || (ts.isIdentifier(node) && node.text === "undefined");
}

function serveCall(node: ts.Expression | undefined): boolean {
  return node !== undefined && ts.isCallExpression(node) && ts.isPropertyAccessExpression(node.expression)
    && ts.isIdentifier(node.expression.expression) && node.expression.expression.text === "Bun"
    && node.expression.name.text === "serve";
}

function acquisition(node: ts.Statement): boolean {
  if (ts.isVariableStatement(node)) {
    return node.declarationList.declarations.length === 1
      && node.declarationList.declarations.every((item) =>
        ts.isIdentifier(item.name) && resourceNames.has(item.name.text) && serveCall(item.initializer));
  }
  return ts.isExpressionStatement(node) && ts.isBinaryExpression(node.expression)
    && node.expression.operatorToken.kind === ts.SyntaxKind.EqualsToken
    && ts.isIdentifier(node.expression.left) && resourceNames.has(node.expression.left.text)
    && serveCall(node.expression.right);
}

const globalConstants = source.statements.filter((node): node is ts.VariableStatement =>
  ts.isVariableStatement(node) && node.declarationList.declarations.every((item) =>
    ts.isIdentifier(item.name) && constants.has(item.name.text) && pureInitializer(item.initializer)));
const prelude = source.statements.slice(0, entryIndex).filter((node) => {
  if (acquisition(node)) return true;
  return ts.isVariableStatement(node) && (node.declarationList.flags & ts.NodeFlags.Let) !== 0
    && node.declarationList.declarations.every((item) => pureInitializer(item.initializer));
});
const entryAcquisitions = entry.tryBlock.statements.filter(acquisition);
assert.equal(prelude.filter(acquisition).length + entryAcquisitions.length, 2,
  "The seam must execute both actual Provider acquisitions, before or inside the entry try");
const probeEntry = ts.factory.updateTryStatement(entry, ts.factory.createBlock([
  ...entryAcquisitions,
  ts.factory.createReturnStatement(ts.factory.createAwaitExpression(
    ts.factory.createCallExpression(ts.factory.createIdentifier("runElectron"), undefined, [
      ts.factory.createObjectLiteralExpression(),
    ]),
  )),
], true), entry.catchClause, entry.finallyBlock);
const printer = ts.createPrinter();
const executable = ts.transpileModule([
  "async function invokeEntry() {",
  ...globalConstants.map((node) => node.getText(source)),
  ...prelude.map((node) => node.getText(source)),
  declaration("runElectron"),
  declaration("smokeTimeoutMs"),
  printer.printNode(ts.EmitHint.Unspecified, probeEntry, source),
  "}",
].join("\n"), { compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS } }).outputText;
process.stdout.write("[source-smoke-lifecycle] source-sha256=" + sourceSha256 + "\n");

class Clock {
  now = 0;
  sequence = 0;
  readonly timers = new Map<number, { at: number; callback: () => void }>();

  setTimeout = (callback: () => void, delay: number): number => {
    const id = ++this.sequence;
    this.timers.set(id, { at: this.now + delay, callback });
    return id;
  };

  clearTimeout = (id: number | undefined): void => {
    if (id !== undefined) this.timers.delete(id);
  };

  nextDelay(): number | undefined {
    const next = [...this.timers.values()].sort((left, right) => left.at - right.at)[0];
    return next === undefined ? undefined : next.at - this.now;
  }

  fireNext(): void {
    const next = [...this.timers.entries()].sort((left, right) => left[1].at - right[1].at || left[0] - right[0])[0];
    assert.ok(next, "Expected a finite scheduled deadline");
    this.timers.delete(next[0]);
    this.now = next[1].at;
    next[1].callback();
  }
}

type Result = { code: number | null; signal: NodeJS.Signals | null; output: string };
type Observation = { status: "pending" } | { status: "fulfilled"; value: Result } | { status: "rejected"; cause: unknown };

function fixture(failSecondAcquisition = false, effects: {
  readonly firstStopFailure?: Error;
  readonly keepSecondStopPending?: boolean;
  readonly diagnosticFailure?: Error;
} = {}) {
  const clock = new Clock();
  const calls: string[] = [];
  const child = Object.assign(new EventEmitter(), {
    pid: 57193,
    exitCode: null as number | null,
    signalCode: null as NodeJS.Signals | null,
    stdout: new PassThrough(),
    stderr: new PassThrough(),
    kill: (signal: string): boolean => { calls.push("kill:" + signal); return false; },
    unref: (): void => { calls.push("child-unref"); },
  });
  let acquisitions = 0;
  const acquisitionFailure = Object.assign(new Error("controlled second Provider acquisition failure"), { code: "EMFILE" });
  let releaseProviderStop = (): void => undefined;
  const providerStopped = new Promise<void>((resolve) => { releaseProviderStop = resolve; });
  const context = {
    Buffer, Error, AggregateError, Promise, Set, Map,
    Date: Object.assign(class extends Date { static override now(): number { return clock.now; } }, Date),
    setTimeout: clock.setTimeout,
    clearTimeout: clock.clearTimeout,
    electronExecutable: "controlled-electron-boundary",
    packageDirectory: "/controlled/source-smoke",
    userData: "/controlled/source-smoke/user-data",
    smokeRoot: "/controlled/source-smoke/root",
    process: {
      platform: process.platform,
      env: {},
      stdout: { write: (_message: string): void => { calls.push("diagnostic"); } },
      stderr: { write: (_message: string): void => {
        calls.push("diagnostic");
        if (effects.diagnosticFailure !== undefined) throw effects.diagnosticFailure;
      } },
    },
    Bun: {
      serve: (_options: unknown) => {
        const number = ++acquisitions;
        calls.push("provider-acquire:" + number);
        if (failSecondAcquisition && number === 2) throw acquisitionFailure;
        return { port: 41000 + number, stop: async (force: boolean): Promise<void> => {
          assert.equal(force, true);
          calls.push("provider-stop:" + number);
          if (number === 1 && effects.firstStopFailure !== undefined) throw effects.firstStopFailure;
          if ((failSecondAcquisition && number === 1) || (effects.keepSecondStopPending && number === 2)) {
            await providerStopped;
          }
        } };
      },
    },
    spawn: (_command: string, _args: readonly string[], _options: unknown) => {
      calls.push("spawn");
      return child;
    },
    newlyObservedReleaseGates: () => [],
    releaseDailyPatchResponse: (): void => { throw new Error("Unexpected Provider release gate"); },
    releaseDailyCandidateResponse: (): void => { throw new Error("Unexpected Provider release gate"); },
    rm: async (path: string): Promise<void> => {
      assert.equal(path, "/controlled/source-smoke/root");
      calls.push("remove-root");
    },
  };
  // Actual source initializers, actual acquisition sites and actual catch/finally
  // run in one shared lexical scope. Only the scenario body and process/clock/
  // stream effects are replaced.
  // No fixture-retention state is supplied by this test.
  const vm = createContext(context);
  runInContext(executable, vm);
  let observation: Observation = { status: "pending" };
  const start = (): void => {
    const pending = runInContext("invokeEntry()", vm) as Promise<Result>;
    void pending.then((value) => { observation = { status: "fulfilled", value }; },
      (cause: unknown) => { observation = { status: "rejected", cause }; });
  };
  const exit = (code = 0): void => {
    calls.push("exit");
    child.exitCode = code;
    child.emit("exit", code, null);
  };
  const close = (code = 0): void => {
    calls.push("close");
    child.stdout.end();
    child.stderr.end();
    child.emit("close", code, null);
  };
  return {
    clock, calls, child, start, exit, close, acquisitionFailure, releaseProviderStop,
    observation: (): Observation => observation,
    dispose: (): void => {
      clock.timers.clear();
      child.removeAllListeners();
      child.stdout.destroy();
      child.stderr.destroy();
    },
  };
}

async function flush(): Promise<void> {
  for (let index = 0; index < 24; index += 1) await Promise.resolve();
}

function failureText(cause: unknown): string {
  if (cause instanceof AggregateError) return [cause.message, ...cause.errors.map(failureText)].join("\n");
  return cause instanceof Error ? cause.message : String(cause);
}

function fireCleanupDeadline(clock: Clock): void {
  const delay = clock.nextDelay();
  assert.ok(delay !== undefined && delay > 0 && delay <= 10_000,
    "A separate finite cleanup deadline must remain after execution/exit");
  clock.fireNext();
}

test("timeout with a refused kill and no exit settles with the fixture retained", async () => {
  const f = fixture();
  try {
    f.start();
    await flush();
    f.clock.fireNext();
    assert.ok(f.calls.includes("kill:SIGKILL"));
    fireCleanupDeadline(f.clock);
    await flush();
    const outcome = f.observation();
    assert.equal(outcome.status, "rejected");
    if (outcome.status !== "rejected") throw new Error("Expected rejection");
    assert.match(failureText(outcome.cause), /Source Desktop did not become ready/u);
    assert.match(failureText(outcome.cause), /cleanup|did not close|did not stop/u);
    assert.equal(f.calls.includes("remove-root"), false);
    assert.equal(f.child.stdout.destroyed && f.child.stderr.destroyed, true);
  } finally {
    f.dispose();
  }
});

test("exit with open pipes has a bounded cleanup failure and retains the fixture", async () => {
  const f = fixture();
  try {
    f.start();
    await flush();
    f.exit();
    await flush();
    assert.equal(f.observation().status, "pending", "exit does not establish owned pipe closure");
    assert.equal(f.calls.includes("remove-root"), false);
    fireCleanupDeadline(f.clock);
    await flush();
    assert.equal(f.observation().status, "rejected");
    assert.equal(f.calls.includes("remove-root"), false);
    assert.equal(f.child.stdout.destroyed && f.child.stderr.destroyed, true);
  } finally {
    f.dispose();
  }
});

test("normal close retains the post-exit output tail and then removes the fixture", async () => {
  const f = fixture();
  try {
    f.start();
    await flush();
    f.child.stdout.write("head:");
    f.exit();
    await flush();
    f.child.stdout.write("tail");
    f.child.stderr.write(":diagnostic");
    f.close();
    await flush();
    const outcome = f.observation();
    assert.equal(outcome.status, "fulfilled");
    if (outcome.status !== "fulfilled") throw new Error("Expected successful close");
    assert.equal(outcome.value.code, 0);
    assert.equal(outcome.value.signal, null);
    assert.equal(outcome.value.output, "head:tail:diagnostic");
    assert.ok(f.calls.indexOf("remove-root") > f.calls.indexOf("close"));
    assert.deepEqual(f.calls.filter((call) => call.startsWith("provider-stop:")),
      ["provider-stop:1", "provider-stop:2"]);
    assert.equal(f.clock.timers.size, 0);
  } finally {
    f.dispose();
  }
});

test("a second Provider acquisition failure releases the first through the real entry", async () => {
  const f = fixture(true);
  try {
    f.start();
    await flush();
    assert.equal(f.calls.includes("spawn"), false);
    assert.deepEqual(f.calls.filter((call) => call.startsWith("provider-stop:")), ["provider-stop:1"]);
    assert.equal(f.observation().status, "pending", "Provider stop completion must be observed");
    const cleanupDelay = f.clock.nextDelay();
    assert.ok(cleanupDelay !== undefined && cleanupDelay > 0 && cleanupDelay <= 10_000,
      "Provider cleanup must have a finite independent budget");
    assert.equal(f.calls.includes("remove-root"), false);
    f.releaseProviderStop();
    await flush();
    const outcome = f.observation();
    assert.equal(outcome.status, "rejected");
    if (outcome.status !== "rejected") throw new Error("Expected acquisition failure");
    assert.match(failureText(outcome.cause), /controlled second Provider acquisition failure/u);
    assert.equal(f.calls.includes("remove-root"), false);
    assert.equal(f.clock.timers.size, 0);
  } finally {
    f.dispose();
  }
});

test("Provider rejection before a second stop times out preserves both cleanup facts and the primary", async () => {
  const stopFailure = new Error("controlled first Provider stop failure");
  const f = fixture(false, { firstStopFailure: stopFailure, keepSecondStopPending: true });
  try {
    f.start();
    await flush();
    f.clock.fireNext();
    f.exit();
    f.close();
    await flush();
    assert.equal(f.observation().status, "pending");
    fireCleanupDeadline(f.clock);
    await flush();
    const outcome = f.observation();
    assert.equal(outcome.status, "rejected");
    if (outcome.status !== "rejected") throw new Error("Expected cleanup failure");
    const facts = failureText(outcome.cause);
    assert.match(facts, /Source Desktop did not become ready/u);
    assert.match(facts, /controlled first Provider stop failure/u);
    assert.match(facts, /Source Desktop Provider cleanup did not settle/u);
    assert.equal(f.calls.includes("remove-root"), false);
    assert.equal(f.clock.timers.size, 0);
  } finally {
    f.dispose();
  }
});

test("a retained-root diagnostic failure preserves the primary failure and diagnostic cause", async () => {
  const diagnosticFailure = new Error("controlled retained-root diagnostic failure");
  const f = fixture(false, { diagnosticFailure });
  try {
    f.start();
    await flush();
    f.clock.fireNext();
    f.exit();
    f.close();
    await flush();
    const outcome = f.observation();
    assert.equal(outcome.status, "rejected");
    if (outcome.status !== "rejected") throw new Error("Expected diagnostic failure");
    const facts = failureText(outcome.cause);
    assert.match(facts, /Source Desktop did not become ready/u);
    assert.match(facts, /controlled retained-root diagnostic failure/u);
    assert.equal(f.calls.includes("remove-root"), false);
    assert.equal(f.clock.timers.size, 0);
  } finally {
    f.dispose();
  }
});
