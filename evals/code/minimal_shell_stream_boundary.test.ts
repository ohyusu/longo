import { afterEach, expect, test } from "bun:test";
import { mkdtemp, mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

const roots: string[] = [];
afterEach(async () => {
  for (const root of roots.splice(0)) await rm(root, { recursive: true, force: true });
});

test("accepts bare CR event separators over one-byte transport chunks", async () => {
  const result = await runFixture(successStream("\r"), true);
  expect(result.exitCode).toBe(0);
  expect(result.events.at(-1)?.type).toBe("run.completed");
  expect(result.events.at(-2)).toMatchObject({
    type: "usage", inputTokens: 5, outputTokens: 1,
    inputTokensReported: true, outputTokensReported: true,
  });
});

test("keeps split CRLF separators intact", async () => {
  const result = await runFixture(successStream("\r\n"), true);
  expect(result.exitCode).toBe(0);
  expect(result.events.at(-1)?.type).toBe("run.completed");
  expect(result.events.filter((event) => event.type === "model.response")).toHaveLength(1);
});

test("cancels the unread body before reporting malformed JSON", async () => {
  const result = await runFixture(new TextEncoder().encode("data: {broken\n\n"), false);
  expect(result.exitCode).toBe(1);
  expect(result.stderr).toContain("Provider returned invalid JSON");
  expect(result.events.at(-1)).toMatchObject({
    type: "run.failed", reasonCode: "minimal-baseline.failed",
  });
  expect(result.lifecycle).toEqual(["fetched", "cancelled", "process-exit"]);
});

test("cancels malformed UTF-8 without replacing the decode failure", async () => {
  const result = await runFixture(new Uint8Array([0xff]), false, true);
  expect(result.exitCode).toBe(1);
  expect(result.stderr).toMatch(/invalid byte sequence|utf-8|encoded data|encoding/i);
  expect(result.stderr).not.toContain("fixture cancellation failure");
  expect(result.events.at(-1)?.type).toBe("run.failed");
  expect(result.lifecycle).toEqual(["fetched", "cancelled", "process-exit"]);
});

function successStream(newline: string): Uint8Array {
  const chunk = {
    choices: [{ delta: { content: "done" }, finish_reason: "stop" }],
    usage: { prompt_tokens: 5, completion_tokens: 1 },
  };
  return new TextEncoder().encode(
    "data: " + JSON.stringify(chunk) + newline + newline
      + "data: [DONE]" + newline + newline,
  );
}

async function runFixture(bytes: Uint8Array, close: boolean, rejectCancellation = false): Promise<{
  readonly exitCode: number;
  readonly stderr: string;
  readonly events: readonly Record<string, unknown>[];
  readonly lifecycle: readonly string[];
}> {
  const root = await mkdtemp(join(tmpdir(), "longo-minimal-stream-boundary-"));
  roots.push(root);
  const workspace = join(root, "workspace");
  await mkdir(workspace);
  const prompt = join(root, "prompt.txt");
  const trajectory = join(root, "trajectory.jsonl");
  const lifecycle = join(root, "lifecycle.txt");
  const preload = join(root, "provider-fixture.ts");
  await writeFile(prompt, "Return the fixed word done without tools.\n");
  // Replace only the Provider I/O boundary; import and run the unchanged public CLI.
  // The open malformed body has no timer or socket which could accidentally keep the child alive.
  await writeFile(preload, [
    'import { appendFileSync } from "node:fs";',
    "const log = " + JSON.stringify(lifecycle) + ";",
    "const bytes = " + JSON.stringify([...bytes]) + ";",
    "const close = " + JSON.stringify(close) + ";",
    "const rejectCancellation = " + JSON.stringify(rejectCancellation) + ";",
    'process.on("exit", () => appendFileSync(log, "process-exit\\n"));',
    "globalThis.fetch = async (input, options) => {",
    '  if (String(input) !== "http://127.0.0.1:1/chat/completions") throw new Error("unexpected fixture URL");',
    '  if (options?.method !== "POST") throw new Error("unexpected fixture method");',
    '  appendFileSync(log, "fetched\\n");',
    "  return new Response(new ReadableStream({",
    "    start(controller) {",
    "      for (const byte of bytes) controller.enqueue(new Uint8Array([byte]));",
    "      if (close) controller.close();",
    "    },",
    "    async cancel() {",
    "      await Bun.sleep(10);",
    '      appendFileSync(log, "cancelled\\n");',
    '      if (rejectCancellation) throw new Error("fixture cancellation failure");',
    "    },",
    '  }), { headers: { "content-type": "text/event-stream" } });',
    "};",
    "",
  ].join("\n"));
  const child = Bun.spawn([
    process.execPath, "--preload", preload, join(import.meta.dir, "minimal_shell_adapter.ts"),
  ], {
    cwd: workspace,
    env: {
      PATH: "/usr/bin:/bin",
      HARNESSBENCH_RUN_ID: "stream-boundary-run",
      HARNESSBENCH_TASK_ID: "stream-boundary-task",
      HARNESSBENCH_WORKSPACE: workspace,
      HARNESSBENCH_PROMPT_FILE: prompt,
      HARNESSBENCH_TRAJECTORY_FILE: trajectory,
      HARNESSBENCH_MODEL_ID: "offline-model",
      HARNESSBENCH_EXECUTION_PROFILE: "offline-fixture",
      HARNESSBENCH_NETWORK_POLICY: "no-network",
      HARNESSBENCH_HARNESS_ID: "stream-boundary",
      HARNESSBENCH_HARNESS_REVISION: "fixture-v1",
      HARNESSBENCH_VARIANT: "minimal",
      DEEPSEEK_API_KEY: "fixed-non-secret-fixture-value",
      LONGO_BASE_URL: "http://127.0.0.1:1",
      LONGO_MAX_OUTPUT_TOKENS: "256",
      LONGO_DEEPSEEK_REASONING_EFFORT: "max",
    },
    stdin: "ignore", stdout: "pipe", stderr: "pipe",
  });
  const deadline = setTimeout(() => child.kill("SIGKILL"), 5_000);
  try {
    const [exitCode, stderr] = await Promise.all([
      child.exited, new Response(child.stderr).text(), new Response(child.stdout).text(),
    ]);
    return {
      exitCode, stderr,
      events: (await readFile(trajectory, "utf8")).trim().split("\n")
        .map((line) => JSON.parse(line) as Record<string, unknown>),
      lifecycle: (await readFile(lifecycle, "utf8")).trim().split("\n"),
    };
  } finally {
    try { child.kill("SIGKILL"); } catch { /* Already exited. */ }
    await child.exited;
    clearTimeout(deadline);
  }
}
