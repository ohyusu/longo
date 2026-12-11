import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { describe, test } from "node:test";
import { collectSmokeProcessResult, startupMetricSummary } from "../scripts/smoke-process-result.js";

function run(source: string) {
  return spawn(process.execPath, ["-e", source], {
    stdio: ["ignore", "pipe", "pipe"],
    windowsHide: true,
  });
}

function inheritedOutput(delay: number) {
  const descendant = `setTimeout(() => process.stdout.write("final-receipt\\n"), ${String(delay)})`;
  return run([
    'const { spawn } = require("node:child_process");',
    `const child = spawn(process.execPath, ["-e", ${JSON.stringify(descendant)}], { stdio: ["ignore", "inherit", "inherit"] });`,
    'child.unref();',
    'process.stdout.write("owner-exited\\n");',
  ].join("\n"));
}

describe("Packaged Desktop process evidence", () => {
  test("reports measured startup phases from both line endings without echoing other child output", () => {
    const output = [
      "[desktop-perf] startup-app-ready-ms=18.5",
      "[desktop-smoke] product-launched",
      "[desktop-perf] startup-configuration-ready-ms=190",
      "[desktop-perf] startup-java-host-ready-ms=384",
      "[desktop-perf] startup-renderer-loaded-ms=diagnostic",
      "[desktop-perf] cold-start-ms=1099.1 unrelated text",
      "[desktop-perf] cold-start-ms=1100.7",
      "[desktop-perf] renderer-navigation-visible-ms=802.3",
      "[desktop-perf] renderer-navigation-url=https://example.invalid/",
    ].join("\r\n");
    const expected = "startup-app-ready-ms=18.5 startup-configuration-ready-ms=190 startup-java-host-ready-ms=384 cold-start-ms=1100.7 renderer-navigation-visible-ms=802.3";
    assert.equal(startupMetricSummary(output), expected);
    assert.equal(startupMetricSummary(output.replaceAll("\r\n", "\n")), expected);
    assert.equal(startupMetricSummary("ordinary process output"), "");
  });

  test("retains terminal evidence even after the owner exit event", async () => {
    const child = inheritedOutput(150);
    const observations: string[] = [];
    const result = await collectSmokeProcessResult(child, 5_000, 4_096, (output) => observations.push(output));
    assert.equal(result.code, 0);
    assert.equal(result.signal, null);
    assert.equal(result.output, "owner-exited\nfinal-receipt\n");
    assert.ok(observations.at(-1)?.includes("final-receipt"));
  });

  test("rejects rather than declaring success when an inherited pipe does not retire", async () => {
    await assert.rejects(collectSmokeProcessResult(inheritedOutput(800), 5_000, 4_096, undefined, 50),
      /cleanup failed/u);
  });

  test("rejects bounded output overflow and settles the exact child", async () => {
    const child = run('process.stdout.write("x".repeat(8192)); setInterval(() => {}, 100);');
    await assert.rejects(collectSmokeProcessResult(child, 5_000, 128), /output exceeded its bound/u);
    assert.ok(child.exitCode !== null || child.signalCode !== null);
  });

  test("settles a callback failure rather than abandoning its active child", async () => {
    const child = run('process.stdout.write("receipt"); setInterval(() => {}, 100);');
    await assert.rejects(collectSmokeProcessResult(child, 5_000, 4_096, () => {
      throw new Error("callback failed");
    }), /callback failed/u);
    assert.ok(child.exitCode !== null || child.signalCode !== null);
  });

  test("a process timeout requests stop and waits for owned cleanup", async () => {
    const child = run('setInterval(() => {}, 100);');
    await assert.rejects(collectSmokeProcessResult(child, 100, 4_096), /within 100ms/u);
    assert.ok(child.exitCode !== null || child.signalCode !== null);
  });
});
