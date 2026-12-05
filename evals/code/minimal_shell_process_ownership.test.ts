import { expect, test } from "bun:test";
import { mkdtemp, mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

type Failure = "stdout" | "stderr" | "none";

for (const stream of ["stdout", "stderr"] as const) {
  test(`settles its owned shell before reporting a ${stream} reader failure`, async () => {
    const result = await runFixture(stream);
    expect(result.terminal).toBe("run.failed");
    expect(result.explanation).toContain(`fixture ${stream} reader failure`);
    expect(result.childAliveAtTerminal).toBe(false);
    expect(result.exitCode).toBe(1);
  }, 10_000);
}

test("keeps successful local shell output and exit semantics", async () => {
  const result = await runFixture("none");
  expect(result.terminal).toBe("run.completed");
  expect(result.childAliveAtTerminal).toBe(false);
  expect(result.exitCode).toBe(0);
}, 10_000);

function alive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch (cause) {
    if ((cause as NodeJS.ErrnoException).code === "ESRCH") return false;
    throw cause;
  }
}

async function runFixture(failure: Failure): Promise<{
  readonly terminal: string;
  readonly explanation: string;
  readonly childAliveAtTerminal: boolean;
  readonly exitCode: number;
}> {
  const root = await mkdtemp(join(tmpdir(), "longo-minimal-shell-process-owner-"));
  let adapter: ReturnType<typeof Bun.spawn> | undefined;
  let ownedPid: number | undefined;
  let deadline: ReturnType<typeof setTimeout> | undefined;
  try {
    const workspace = join(root, "workspace");
    await mkdir(workspace);
    const prompt = join(root, "prompt.txt");
    const trajectory = join(root, "trajectory.jsonl");
    const pidFile = join(root, "owned-shell.pid");
    const preload = join(root, "provider-and-reader-fixture.ts");
    await writeFile(prompt, "Use the shell once and finish.\n");
    await writeFile(preload, [
      'import { writeFileSync } from "node:fs";',
      "const failure = " + JSON.stringify(failure) + ";",
      "const pidFile = " + JSON.stringify(pidFile) + ";",
      "const spawn = Bun.spawn.bind(Bun);",
      "Bun.spawn = (argv, options) => {",
      '  if (argv[0] !== "/bin/sh" || argv[1] !== "-lc") throw new Error("unexpected fixture child");',
      "  const child = spawn(argv, options);",
      '  writeFileSync(pidFile, String(child.pid), { flag: "wx" });',
      "  const broken = () => new ReadableStream({",
      '    start(controller) { controller.error(new Error("fixture " + failure + " reader failure")); },',
      "  });",
      "  return {",
      '    stdout: failure === "stdout" ? broken() : child.stdout,',
      '    stderr: failure === "stderr" ? broken() : child.stderr,',
      "    exited: child.exited,",
      "    kill: (signal) => child.kill(signal),",
      "  };",
      "};",
      "let calls = 0;",
      "globalThis.fetch = async (input, options) => {",
      '  if (String(input) !== "http://127.0.0.1:1/chat/completions" || options?.method !== "POST")',
      '    throw new Error("unexpected fixture provider I/O");',
      "  calls++;",
      "  let chunk;",
      "  if (calls === 1) {",
      '    const command = failure === "none" ? "printf owned-control" : "exec /bin/sleep 20";',
      '    chunk = { choices: [{ delta: { tool_calls: [{ index: 0, id: "owned-call", type: "function",',
      '      function: { name: "shell", arguments: JSON.stringify({ command }) }',
      '    }] }, finish_reason: "tool_calls" }] };',
      "  } else {",
      '    if (failure !== "none" || calls !== 2) throw new Error("unexpected fixture continuation");',
      "    const request = JSON.parse(options.body);",
      '    const result = JSON.parse(request.messages.at(-1).content);',
      '    if (result.stdout !== "owned-control" || result.exitCode !== 0 || result.timedOut)',
      '      throw new Error("successful shell result changed");',
      '    chunk = { choices: [{ delta: { content: "done" }, finish_reason: "stop" }] };',
      "  }",
      '  return new Response("data: " + JSON.stringify(chunk) + "\\n\\ndata: [DONE]\\n\\n",',
      '    { headers: { "content-type": "text/event-stream" } });',
      "};",
      "",
    ].join("\n"));
    adapter = Bun.spawn([
      process.execPath, "--preload", preload, join(import.meta.dir, "minimal_shell_adapter.ts"),
    ], {
      cwd: workspace,
      env: {
        PATH: "/usr/bin:/bin",
        HARNESSBENCH_RUN_ID: "process-owner-run",
        HARNESSBENCH_TASK_ID: "process-owner-task",
        HARNESSBENCH_WORKSPACE: workspace,
        HARNESSBENCH_PROMPT_FILE: prompt,
        HARNESSBENCH_TRAJECTORY_FILE: trajectory,
        HARNESSBENCH_MODEL_ID: "offline-model",
        HARNESSBENCH_EXECUTION_PROFILE: "offline-fixture",
        HARNESSBENCH_NETWORK_POLICY: "no-network",
        HARNESSBENCH_HARNESS_ID: "process-owner",
        HARNESSBENCH_HARNESS_REVISION: "fixture-v1",
        HARNESSBENCH_VARIANT: "minimal",
        DEEPSEEK_API_KEY: "fixed-non-secret-fixture-value",
        LONGO_BASE_URL: "http://127.0.0.1:1",
        LONGO_MAX_OUTPUT_TOKENS: "256",
        LONGO_DEEPSEEK_REASONING_EFFORT: "max",
      },
      stdin: "ignore", stdout: "pipe", stderr: "pipe",
    });
    const captured = Promise.all([
      new Response(adapter.stdout).text(),
      new Response(adapter.stderr).text(),
    ]);
    deadline = setTimeout(() => adapter?.kill("SIGKILL"), 5_000);
    const limit = performance.now() + 4_000;
    let terminal: Record<string, unknown> | undefined;
    while (performance.now() < limit && terminal === undefined) {
      try {
        const text = await readFile(trajectory, "utf8");
        const completeLines = text.split("\n").slice(0, -1);
        terminal = completeLines.map((line) => JSON.parse(line) as Record<string, unknown>)
          .find((event) => event.type === "run.failed" || event.type === "run.completed");
      } catch (cause) {
        if ((cause as NodeJS.ErrnoException).code !== "ENOENT") throw cause;
      }
      if (terminal === undefined) await Bun.sleep(5);
    }
    if (terminal === undefined) throw new Error("Fixture observed no bounded terminal event");
    ownedPid = Number(await readFile(pidFile, "utf8"));
    if (!Number.isSafeInteger(ownedPid) || ownedPid <= 1) throw new Error("Invalid owned child PID");
    // Observe before fixture compensation; a leaked live child must not pass.
    const childAliveAtTerminal = alive(ownedPid);
    process.stdout.write("LONGO_OWNED_SHELL_TRIAL " + JSON.stringify({
      failure, terminal: terminal.type, childAliveAtTerminal,
    }) + "\n");
    if (childAliveAtTerminal) process.kill(ownedPid, "SIGKILL");
    const exitCode = await adapter.exited;
    await captured;
    return {
      terminal: String(terminal.type),
      explanation: String(terminal.explanation ?? ""),
      childAliveAtTerminal,
      exitCode,
    };
  } finally {
    try {
      if (ownedPid === undefined) {
        try {
          const value = Number(await readFile(join(root, "owned-shell.pid"), "utf8"));
          if (Number.isSafeInteger(value) && value > 1) ownedPid = value;
        } catch (cause) {
          if ((cause as NodeJS.ErrnoException).code !== "ENOENT") throw cause;
        }
      }
      if (ownedPid !== undefined && alive(ownedPid)) process.kill(ownedPid, "SIGKILL");
    } finally {
      try {
        if (adapter !== undefined) {
          try { adapter.kill("SIGKILL"); } catch { /* Already exited. */ }
          await adapter.exited;
        }
      } finally {
        if (deadline !== undefined) clearTimeout(deadline);
        await rm(root, { recursive: true, force: true });
      }
    }
  }
}
