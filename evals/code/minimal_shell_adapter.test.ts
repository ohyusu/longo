import { afterEach, describe, expect, test } from "bun:test";
import { chmod, mkdtemp, mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

const roots: string[] = [];

afterEach(async () => {
  while (roots.length > 0) {
    const root = roots.pop();
    if (root !== undefined) await rm(root, { recursive: true, force: true });
  }
});

describe("minimal shell HarnessBench adapter", () => {
  test("runs a two-turn tool loop without forwarding the Provider credential", async () => {
    const fixture = await fixtureEnvironment();
    let calls = 0;
    const providerToolCallId = "x".repeat(256);
    const commandArguments = JSON.stringify({
      command: "test -z \"${DEEPSEEK_API_KEY:-}\" && printf 'fixed\\n' > result.txt",
    });
    const argumentBoundary = Math.floor(commandArguments.length / 2);
    const server = Bun.serve({
      port: 0,
      fetch: async (request) => {
        expect(request.headers.get("authorization")).toBe("Bearer private-test-key");
        const body = await request.json() as Record<string, unknown>;
        expect(body).toMatchObject({
          model: "deepseek-test",
          max_tokens: 256,
          reasoning_effort: "max",
          thinking: { type: "enabled" },
          stream: true,
          stream_options: { include_usage: true },
        });
        expect(body).not.toHaveProperty("parallel_tool_calls");
        expect(body).not.toHaveProperty("tool_choice");
        calls++;
        if (calls === 1) {
          return eventStreamResponse([
            { choices: [{ delta: { reasoning_content: "private" }, finish_reason: null }] },
            { choices: [{ delta: { tool_calls: [{
                  index: 0,
                  id: providerToolCallId,
                  type: "function",
                  function: {
                    name: "shell",
                    arguments: commandArguments.slice(0, argumentBoundary),
                  },
                }] }, finish_reason: null }],
            },
            { choices: [{ delta: { tool_calls: [{
                  index: 0,
                  function: { arguments: commandArguments.slice(argumentBoundary) },
                }] }, finish_reason: "tool_calls" }],
              usage: {
                prompt_tokens: 11,
                prompt_cache_hit_tokens: 7,
                prompt_cache_miss_tokens: 4,
                completion_tokens: 7,
                completion_tokens_details: { reasoning_tokens: 3 },
              },
            },
          ]);
        }
        expect(JSON.stringify(body)).toContain(providerToolCallId);
        return eventStreamResponse([
          { choices: [{ delta: { content: "done" }, finish_reason: null }] },
          { choices: [{ delta: {}, finish_reason: "stop" }], usage: {
            prompt_tokens: 19,
            prompt_cache_hit_tokens: 10,
            prompt_cache_miss_tokens: 9,
            completion_tokens: 5,
            completion_tokens_details: { reasoning_tokens: 2 },
          } },
        ]);
      },
    });
    try {
      const result = await runAdapter(fixture, `http://127.0.0.1:${server.port}`);
      expect(result.exitCode).toBe(0);
      expect(await readFile(join(fixture.workspace, "result.txt"), "utf8")).toBe("fixed\n");
      const events = await trajectory(fixture.trajectory);
      expect(events.map((event) => event.type)).toEqual([
        "run.started",
        "model.request",
        "model.response",
        "tool.started",
        "tool.finished",
        "model.request",
        "model.response",
        "usage",
        "run.completed",
      ]);
      const elapsed = events.map((event) => {
        if (typeof event.elapsedMs !== "number") throw new Error("missing monotonic event clock");
        return event.elapsedMs;
      });
      expect(elapsed.every((value, index) => index === 0 || value >= elapsed[index - 1]!)).toBe(true);
      expect(events[3]?.toolCallId).toMatch(/^call_[a-f0-9]{64}$/u);
      expect(events[3]).toMatchObject({
        inputKind: "JSON",
        inputCharacters: commandArguments.length,
      });
      expect(events[3]?.inputFingerprint).toMatch(/^[a-f0-9]{64}$/u);
      expect(events[4]).toMatchObject({ toolCallId: events[3]?.toolCallId, tool: "shell" });
      const providerPerformance = events.at(-1)!.providerPerformance as Record<string, unknown>;
      const firstEventP95Ms = providerPerformance.firstEventP95Ms;
      const completionP95Ms = providerPerformance.completionP95Ms;
      if (typeof firstEventP95Ms !== "number" || typeof completionP95Ms !== "number") {
        throw new Error(`Provider performance timings are missing: ${JSON.stringify(providerPerformance)}`);
      }
      expect(completionP95Ms).toBeGreaterThanOrEqual(firstEventP95Ms);
      const runtimeTerminalElapsedMs = events.at(-1)!.runtimeTerminalElapsedMs;
      if (typeof runtimeTerminalElapsedMs !== "number") {
        throw new Error("Missing runtime terminal time");
      }
      expect(Number.isInteger(runtimeTerminalElapsedMs)).toBe(true);
      expect(runtimeTerminalElapsedMs).toBeGreaterThanOrEqual(elapsed.at(-2)!);
      expect(runtimeTerminalElapsedMs).toBeLessThanOrEqual(elapsed.at(-1)!);
      expect(events.at(-1)).toMatchObject({
        runtimeTerminalElapsedMs: events.at(-1)!.elapsedMs,
        providerPerformance: {
          reported: true,
          retryAttempts: 0,
          retryScheduledAttempts: 0,
          retryBackoffMs: 0,
          retryFailureCodes: [],
          firstEventP95Ms,
          completionP95Ms,
        },
      });
      expect(events.at(-2)).toMatchObject({
        inputTokens: 30,
        cachedInputTokens: 17,
        outputTokens: 12,
        reasoningTokens: 5,
        inputTokensReported: true,
        cachedInputTokensReported: true,
        outputTokensReported: true,
        reasoningTokensReported: true,
      });
      expect(events[2]?.firstModelOutputElapsedMs).toBeNumber();
      expect(events[6]?.firstModelOutputElapsedMs).toBeNumber();
      expect(events[2]!.firstModelOutputElapsedMs as number).toBeLessThanOrEqual(
        events[2]!.elapsedMs as number,
      );
    } finally {
      server.stop(true);
    }
  });

  test("retains known usage but reports incomplete totals after a later Provider stream fails", async () => {
    const fixture = await fixtureEnvironment();
    let calls = 0;
    const server = Bun.serve({
      port: 0,
      fetch: () => {
        calls++;
        if (calls === 1) {
          return eventStreamResponse([{
            choices: [{ delta: { tool_calls: [{
              index: 0, id: "first-call", type: "function",
              function: { name: "shell", arguments: JSON.stringify({ command: "printf 'fixed\\n' > result.txt" }) },
            }] }, finish_reason: "tool_calls" }],
            usage: {
              prompt_tokens: 11, prompt_cache_hit_tokens: 7, prompt_cache_miss_tokens: 4,
              completion_tokens: 7, completion_tokens_details: { reasoning_tokens: 3 },
            },
          }]);
        }
        return new Response("data: " + JSON.stringify({
          choices: [{ delta: { content: "incomplete output" }, finish_reason: "stop" }],
        }) + "\n\n", { headers: { "content-type": "text/event-stream" } });
      },
    });
    try {
      const result = await runAdapter(fixture, `http://127.0.0.1:${server.port}`);
      expect(result.exitCode).toBe(1);
      expect(calls).toBe(2);
      expect(await readFile(join(fixture.workspace, "result.txt"), "utf8")).toBe("fixed\n");
      const events = await trajectory(fixture.trajectory);
      expect(events.filter(event => event.type === "model.request")).toHaveLength(2);
      expect(events.filter(event => event.type === "model.response")).toHaveLength(1);
      expect(events.at(-2)).toMatchObject({
        type: "usage", inputTokens: 11, cachedInputTokens: 7, outputTokens: 7, reasoningTokens: 3,
        inputTokensReported: false, cachedInputTokensReported: false,
        outputTokensReported: false, reasoningTokensReported: false, costReported: false,
      });
      expect(events.at(-1)).toMatchObject({ type: "run.failed", usageComplete: false });
    } finally {
      server.stop(true);
    }
  });

  test("does not report zero-token evidence after a rejected request", async () => {
    for (const status of [401, 403, 429]) {
      const fixture = await fixtureEnvironment();
      const server = Bun.serve({
        port: 0,
        fetch: () => new Response("rejected", { status }),
      });
      try {
        const result = await runAdapter(fixture, `http://127.0.0.1:${server.port}`);
        expect(result.exitCode).toBe(1);
        expect(result.stderr).not.toContain("private-test-key");
        const events = await trajectory(fixture.trajectory);
        expect(events.at(-2)).toMatchObject({
          type: "usage",
          inputTokens: 0,
          outputTokens: 0,
          inputTokensReported: false,
          outputTokensReported: false,
          reasoningTokensReported: false,
        });
        expect(events.at(-1)).toMatchObject({
          type: "run.failed",
          reasonCode: "minimal-baseline.failed",
          providerHttpStatus: status,
        });
      } finally {
        server.stop(true);
      }
    }
  });

  test("rejects a truncated SSE response instead of treating partial output as settled", async () => {
    const fixture = await fixtureEnvironment();
    const server = Bun.serve({
      port: 0,
      fetch: () => new Response(
        `data: ${JSON.stringify({
          choices: [{ delta: { content: "partial" }, finish_reason: "stop" }],
          usage: { prompt_tokens: 5, completion_tokens: 1 },
        })}\n\n`,
        { headers: { "content-type": "text/event-stream" } },
      ),
    });
    try {
      const result = await runAdapter(fixture, `http://127.0.0.1:${server.port}`);
      expect(result.exitCode).toBe(1);
      expect(result.stderr).toContain("ended before [DONE]");
      expect(result.stderr).not.toContain("private-test-key");
      const events = await trajectory(fixture.trajectory);
      expect(events.map((event) => event.type)).toEqual([
        "run.started", "model.request", "usage", "run.failed",
      ]);
    } finally {
      server.stop(true);
    }
  });

  test("keeps an inconsistent Provider cache split explicitly unreported", async () => {
    const fixture = await fixtureEnvironment();
    const server = Bun.serve({
      port: 0,
      fetch: () => eventStreamResponse([
        { choices: [{ delta: { content: "done" }, finish_reason: "stop" }], usage: {
          prompt_tokens: 9,
          prompt_cache_hit_tokens: 8,
          prompt_cache_miss_tokens: 2,
          completion_tokens: 1,
        } },
      ]),
    });
    try {
      const result = await runAdapter(fixture, `http://127.0.0.1:${server.port}`);
      expect(result.exitCode).toBe(0);
      const events = await trajectory(fixture.trajectory);
      expect(events.at(-2)).toMatchObject({
        inputTokens: 9,
        cachedInputTokens: 0,
        outputTokens: 1,
        inputTokensReported: true,
        cachedInputTokensReported: false,
        outputTokensReported: true,
      });
      expect(events.at(-1)).toMatchObject({ usageComplete: false });
    } finally {
      server.stop(true);
    }
  });

  test.each([undefined, { cpus: "2", memory: "2g", pids: 256 }])("uses the configured OCI command envelope and confirms cleanup: %j", async (resources) => {
    const fixture = await fixtureEnvironment();
    const runtimeDirectory = join(fixture.root, "runtime");
    const artifactDirectory = join(fixture.root, "agent-artifacts");
    const log = join(fixture.root, "oci.log");
    await mkdir(runtimeDirectory);
    await mkdir(join(artifactDirectory, "execution-home"), { recursive: true });
    const runtime = join(runtimeDirectory, "podman");
    await writeFile(runtime, `#!/bin/sh
set -eu
printf 'secret=%s\\n' "\${DEEPSEEK_API_KEY:-}" >> '${shellQuote(log)}'
printf '%s\\n' "$*" >> '${shellQuote(log)}'
case "$1" in
  run)
    cid=''
    for value in "$@"; do
      case "$value" in --cidfile=*) cid=\${value#--cidfile=} ;; esac
    done
    test -n "$cid"
    printf '%064d' 0 > "$cid"
    printf 'simulated container output\\n'
    ;;
  rm)
    test "$2" = '--force'
    test "$3" = '--volumes'
    test "$4" = "$(printf '%064d' 0)"
    ;;
  *) exit 2 ;;
esac
`, "utf8");
    await chmod(runtime, 0o700);
    let calls = 0;
    const server = Bun.serve({
      port: 0,
      fetch: async () => {
        calls++;
        if (calls === 1) {
          return eventStreamResponse([
            { choices: [{ delta: { tool_calls: [{
                index: 0,
                id: "call-oci",
                type: "function",
                function: { name: "shell", arguments: JSON.stringify({ command: "printf fixed" }) },
              }] }, finish_reason: "tool_calls" }],
              usage: { prompt_tokens: 5, completion_tokens: 4 },
            },
          ]);
        }
        return eventStreamResponse([
          { choices: [{ delta: { content: "done" }, finish_reason: "stop" }],
            usage: { prompt_tokens: 8, completion_tokens: 2 } },
        ]);
      },
    });
    try {
      const result = await runAdapter(fixture, `http://127.0.0.1:${server.port}`, {
        LONGO_COMMAND_CONTAINER_RUNTIME: runtime,
        LONGO_COMMAND_CONTAINER_IMAGE: `registry.example/task@sha256:${"a".repeat(64)}`,
        LONGO_COMMAND_CONTAINER_PLATFORM: "linux/amd64",
        LONGO_COMMAND_CONTAINER_WORKSPACE_PATH: "/testbed",
        LONGO_ARTIFACT_DIRECTORY: artifactDirectory,
        ...(resources === undefined ? {} : {
          LONGO_COMMAND_CONTAINER_CPUS: resources.cpus,
          LONGO_COMMAND_CONTAINER_MEMORY: resources.memory,
          LONGO_COMMAND_CONTAINER_PIDS: String(resources.pids),
        }),
      });
      expect(result.exitCode).toBe(0);
      const invocations = await readFile(log, "utf8");
      expect(invocations).toContain("secret=\n");
      expect(invocations).toContain("run --name=compileflow-baseline-");
      expect(invocations).toContain("--network=none --read-only --cap-drop=ALL");
      const expectedResources = resources ?? { cpus: "4", memory: "12g", pids: 1024 };
      expect(invocations).toContain(`--pids-limit=${expectedResources.pids} --memory=${expectedResources.memory} --cpus=${expectedResources.cpus}`);
      const receipt = JSON.parse(await readFile(join(artifactDirectory, "execution-control", "oci-resource-profile.json"), "utf8"));
      expect(receipt.resources).toEqual(expectedResources);
      expect(receipt.ociArguments).toEqual([`--pids-limit=${expectedResources.pids}`, `--memory=${expectedResources.memory}`, `--cpus=${expectedResources.cpus}`]);
      expect(receipt.containerId).toBe("0".repeat(64));
      expect(invocations).toContain("target=/testbed,rw");
      expect(invocations).toContain("--workdir=/testbed");
      expect(invocations).toContain("--entrypoint=/bin/sh");
      expect(invocations).toContain(`rm --force --volumes ${"0".repeat(64)}`);
      expect(invocations).not.toContain("private-test-key");
    } finally {
      server.stop(true);
    }
  });
});

function eventStreamResponse(chunks: readonly Record<string, unknown>[]): Response {
  const bytes = new TextEncoder().encode(
    chunks.map((chunk) => `data: ${JSON.stringify(chunk)}\r\n\r\n`).join("")
      + "data: [DONE]\r\n\r\n",
  );
  return new Response(new ReadableStream<Uint8Array>({
    start(controller) {
      for (let offset = 0; offset < bytes.length; offset += 7) {
        controller.enqueue(bytes.subarray(offset, Math.min(offset + 7, bytes.length)));
      }
      controller.close();
    },
  }), { headers: { "content-type": "text/event-stream" } });
}

async function fixtureEnvironment(): Promise<{
  readonly root: string;
  readonly workspace: string;
  readonly prompt: string;
  readonly trajectory: string;
}> {
  const root = await mkdtemp(join(tmpdir(), "compileflow-minimal-shell-test-"));
  roots.push(root);
  const workspace = join(root, "workspace");
  await mkdir(workspace);
  const prompt = join(root, "prompt.md");
  const trajectory = join(root, "trajectory.jsonl");
  await writeFile(prompt, "Create result.txt with the word fixed.\n", "utf8");
  return { root, workspace, prompt, trajectory };
}

async function runAdapter(
  fixture: Awaited<ReturnType<typeof fixtureEnvironment>>,
  baseUrl: string,
  extraEnvironment: Readonly<Record<string, string>> = {},
): Promise<{ readonly exitCode: number; readonly stderr: string }> {
  const child = Bun.spawn([
    process.execPath,
    join(import.meta.dir, "minimal_shell_adapter.ts"),
  ], {
    cwd: fixture.workspace,
    env: {
      PATH: process.env.PATH ?? "/usr/bin:/bin",
      HARNESSBENCH_RUN_ID: "minimal-shell-test-run",
      HARNESSBENCH_TASK_ID: "minimal-shell-test-task",
      HARNESSBENCH_WORKSPACE: fixture.workspace,
      HARNESSBENCH_PROMPT_FILE: fixture.prompt,
      HARNESSBENCH_TRAJECTORY_FILE: fixture.trajectory,
      HARNESSBENCH_MODEL_ID: "deepseek-test",
      HARNESSBENCH_EXECUTION_PROFILE: "trusted-fixture-selftest",
      HARNESSBENCH_NETWORK_POLICY: "loopback-only",
      HARNESSBENCH_HARNESS_ID: "minimal-shell-test",
      HARNESSBENCH_HARNESS_REVISION: "test-v1",
      HARNESSBENCH_VARIANT: "one-shell-tool",
      DEEPSEEK_API_KEY: "private-test-key",
      LONGO_BASE_URL: baseUrl,
      LONGO_MAX_OUTPUT_TOKENS: "256",
      LONGO_DEEPSEEK_REASONING_EFFORT: "max",
      ...extraEnvironment,
    },
    stdin: "ignore",
    stdout: "pipe",
    stderr: "pipe",
  });
  const [exitCode, stderr] = await Promise.all([
    child.exited,
    new Response(child.stderr).text(),
    new Response(child.stdout).text(),
  ]);
  return { exitCode, stderr };
}

function shellQuote(value: string): string {
  return value.replaceAll("'", "'\\''");
}

async function trajectory(path: string): Promise<Record<string, unknown>[]> {
  return (await readFile(path, "utf8"))
    .trim()
    .split("\n")
    .map((line) => JSON.parse(line) as Record<string, unknown>);
}
