import assert from "node:assert/strict";
import { test } from "node:test";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { runBoundedCommand } from "../main/bounded-command.js";

const CHILD = String.raw`
const { spawn } = require("node:child_process");
const { writeFileSync } = require("node:fs");
writeFileSync(process.argv[3], String(process.pid), { mode: 0o600 });
setTimeout(() => process.exit(0), 2000).unref();
switch (process.argv[2]) {
  case "normal":
    process.stdout.write('{"ready":');
    process.stderr.write("first ");
    setTimeout(() => {
      process.stdout.write("true}\n");
      process.stderr.write("last\n");
    }, 30);
    break;
  case "delayed-tail":
    process.stdout.write('{"ready":', () => {
      spawn(process.execPath, ["-e", "setTimeout(() => process.stdout.write('true}\\n'), 120)"],
        { stdio: ["ignore", 1, 2] });
      process.exit(0);
    });
    break;
  case "silent":
    setInterval(() => {}, 100);
    break;
  case "overflow":
    process.stdout.write("x".repeat(65537));
    setInterval(() => {}, 100);
    break;
  case "nonzero":
    process.stderr.write("known failure\n", () => process.exit(7));
    break;
  default:
    process.exit(9);
}
`;

async function withChild(
  mode: string,
  check: (script: string, pidFile: string) => Promise<void>,
): Promise<void> {
  const directory = mkdtempSync(join(tmpdir(), "longo-command-" + mode + "-"));
  const script = join(directory, "child.cjs");
  const pidFile = join(directory, "pid");
  writeFileSync(script, CHILD);
  try {
    await check(script, pidFile);
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
}

function expectChildStopped(pidFile: string): void {
  const pid = Number(readFileSync(pidFile, "utf8"));
  assert.ok(Number.isSafeInteger(pid) && pid > 0);
  let code: unknown;
  try { process.kill(pid, 0); } catch (cause) { code = (cause as NodeJS.ErrnoException).code; }
  assert.equal(code, "ESRCH");
}

test("reads both output streams through close before returning", async () => {
  await withChild("normal", async (script, pidFile) => {
    const result = await runBoundedCommand(process.execPath, [script, "normal", pidFile], undefined, {});
    assert.deepEqual(result, { exitCode: 0, stdout: '{"ready":true}\n', stderr: "first last\n" });
    expectChildStopped(pidFile);
  });
});

test("waits for a short-lived wrapper's inherited output tail", async () => {
  await withChild("delayed-tail", async (script, pidFile) => {
    const result = await runBoundedCommand(process.execPath, [script, "delayed-tail", pidFile], undefined, {});
    assert.equal(result.exitCode, 0);
    assert.deepEqual(JSON.parse(result.stdout), { ready: true });
    expectChildStopped(pidFile);
  });
});

test("timeout retains its cause and settles the exact child before rejecting", async () => {
  await withChild("silent", async (script, pidFile) => {
    await assert.rejects(runBoundedCommand(process.execPath, [script, "silent", pidFile], undefined, {}, 500),
      /Product management command timed out/u);
    expectChildStopped(pidFile);
  });
});

test("output overflow retains its cause after forced child cleanup", async () => {
  await withChild("overflow", async (script, pidFile) => {
    await assert.rejects(runBoundedCommand(process.execPath, [script, "overflow", pidFile], undefined, {}),
      /Product management output exceeded its bound/u);
    expectChildStopped(pidFile);
  });
});

test("returns a nonzero exit only after its final diagnostic is read", async () => {
  await withChild("nonzero", async (script, pidFile) => {
    const result = await runBoundedCommand(process.execPath, [script, "nonzero", pidFile], undefined, {});
    assert.deepEqual(result, { exitCode: 7, stdout: "", stderr: "known failure\n" });
    expectChildStopped(pidFile);
  });
});

test("preserves a spawn failure while closing its pipes", async () => {
  const directory = mkdtempSync(join(tmpdir(), "longo-command-missing-"));
  try {
    const failure: unknown = await runBoundedCommand(join(directory, "missing-executable"), [], undefined, {})
      .then(() => undefined, (cause: unknown) => cause);
    assert.ok(failure instanceof Error);
    assert.equal((failure as NodeJS.ErrnoException).code, "ENOENT");
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
});
