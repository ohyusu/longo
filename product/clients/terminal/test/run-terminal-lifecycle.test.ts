import { expect, test } from "bun:test";
import { fileURLToPath } from "node:url";

test.each(["exit-before-selection", "normal", "superseded"])("startup intent obeys %s", phase => {
  const result = Bun.spawnSync([
    process.execPath, fileURLToPath(new URL("./run-terminal-lifecycle.fixture.ts", import.meta.url)), phase,
  ], { stdout: "pipe", stderr: "pipe" });
  expect(result.exitCode).toBe(0);
  expect(JSON.parse(result.stdout.toString())).toMatchObject({
    failure: "", started: phase === "normal" ? 1 : 0, closed: { controller: 1, transport: 1 },
  });
});

test.each(["client", "controller", "renderer", "style", "root", "render", "initialize", "start-and-close", "close", "unmount", "destroy", "ok"])(
  "terminal startup and teardown release every acquired resource (%s)",
  (phase) => {
    // Each child has its own module mocks; native OpenTUI state and other tests stay independent.
    const result = Bun.spawnSync([
      process.execPath, fileURLToPath(new URL("./run-terminal-lifecycle.fixture.ts", import.meta.url)), phase,
    ], { stdout: "pipe", stderr: "pipe" });
    expect(result.exitCode).toBe(0);
    const { closed, failure } = JSON.parse(result.stdout.toString()) as {
      closed: Record<string, number>; failure: string;
    };
    expect(failure).toBe(phase === "ok" ? "" : phase === "start-and-close" ? "start failed" : phase);
    expect(closed.transport).toBe(1);
    expect(closed.client).toBe(phase === "client" ? 0 : 1);
    expect(closed.controller).toBe(["client", "controller"].includes(phase) ? 0 : 1);
    expect(closed.renderer).toBe(["client", "controller", "renderer"].includes(phase) ? 0 : 1);
    expect(closed.style).toBe(["client", "controller", "renderer", "style"].includes(phase) ? 0 : 1);
    expect(closed.root).toBe(["client", "controller", "renderer", "style", "root"].includes(phase) ? 0 : 1);
  },
);
