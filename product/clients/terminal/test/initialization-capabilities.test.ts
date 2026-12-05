import { expect, test } from "bun:test";
import { fileURLToPath } from "node:url";

test("actual Terminal startup configuration sends only implemented question capabilities", () => {
  const result = Bun.spawnSync([
    process.execPath,
    fileURLToPath(new URL("./initialization-capabilities.fixture.ts", import.meta.url)),
  ], { stdout: "pipe", stderr: "pipe" });
  expect(result.exitCode).toBe(0);
  const frame = JSON.parse(result.stdout.toString()) as {
    method: string; params: { capabilities: Record<string, boolean> };
  };
  expect(frame.method).toBe("initialize");
  expect(frame.params.capabilities.questionRequests).toBe(false);
  expect(frame.params.capabilities.approvalRequests).toBe(true);
});
