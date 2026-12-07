import { afterAll, beforeAll, describe, expect, test } from "bun:test";
import { spawnSync } from "node:child_process";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

let directory: string;
let clientUrl: string;
let node: string;

beforeAll(async () => {
  const executable = Bun.which("node");
  if (executable === null) throw new Error("Node is required to verify the Node process transport");
  node = executable;
  directory = await mkdtemp(join(tmpdir(), "compileflow-process-transport-"));
  const build = await Bun.build({
    entrypoints: [fileURLToPath(new URL("../src/index.ts", import.meta.url))],
    outdir: directory,
    naming: "client.mjs",
    target: "node",
    format: "esm",
  });
  if (!build.success) throw new AggregateError(build.logs, "Public SDK entry did not build");
  clientUrl = pathToFileURL(join(directory, "client.mjs")).href;
});

afterAll(async () => {
  if (directory !== undefined) await rm(directory, { recursive: true, force: true });
});

function runConsumer(childSource: string, body: string, options: {
  command?: string;
  diagnostic?: string;
  expectedCloseError?: string;
} = {}) {
  const script = `
    import assert from "node:assert/strict";
    import { spawnAppServer } from ${JSON.stringify(clientUrl)};
    const transport = spawnAppServer({
      command: ${options.command ?? "process.execPath"},
      args: ["-e", ${JSON.stringify(childSource)}],
      gracefulExitMilliseconds: 100,
      onDiagnostic: ${options.diagnostic ?? "chunk => process.stderr.write(chunk)"},
    });
    try {
      ${body}
    } finally {
      if (${options.expectedCloseError !== undefined}) {
        await assert.rejects(transport.close(), { code: ${JSON.stringify(options.expectedCloseError)} });
      } else {
        await transport.close();
      }
    }
  `;
  return spawnSync(node, ["--unhandled-rejections=strict", "--input-type=module", "-e", script], {
    encoding: "utf8",
    timeout: 8_000,
  });
}

describe("Node process transport ownership", () => {
  test("continues draining diagnostics when a consumer callback throws", () => {
    const result = runConsumer(
      "process.stderr.write('starting'); process.stdout.write('ready');",
      `let output = "";
       for await (const chunk of transport.readable) output += new TextDecoder().decode(chunk);
       assert.equal(output, "ready");
       assert.deepEqual(await transport.exit, { code: 0, signal: null });`,
      { diagnostic: "() => { throw new Error('diagnostic unavailable'); }" },
    );
    expect(result.error).toBeUndefined();
    expect(result.status).toBe(0);
    expect(result.stderr).toBe("");
  });

  test("keeps draining stderr while async diagnostics are pending or rejecting", () => {
    const result = runConsumer(
      `process.stderr.write("first");
       process.stdin.once("data", () => {
         process.stderr.write("second", () => {
           process.stdout.write("ready", () => process.exit(0));
         });
       });`,
      `let output = "";
       for await (const chunk of transport.readable) output += new TextDecoder().decode(chunk);
       assert.equal(output, "ready");
       assert.deepEqual(await transport.exit, { code: 0, signal: null });`,
      { diagnostic: `async chunk => {
          if (chunk === "first") {
            await transport.write(new Uint8Array([1]));
            await new Promise(() => {});
          } else {
            assert.equal(chunk, "second");
            await Promise.resolve();
            process.stdout.write("second-diagnostic-observed");
            throw new Error("asynchronous diagnostic unavailable");
          }
        }` },
    );
    expect(result.error).toBeUndefined();
    expect(result.stderr).toBe("");
    expect(result.status).toBe(0);
    expect(result.stdout).toBe("second-diagnostic-observed");
  });

  test("retains a startup failure for callers that await exit or close later", () => {
    const result = runConsumer(
      "",
      `await new Promise(resolve => setTimeout(resolve, 25));
       let original;
       await assert.rejects(transport.exit, error => {
         original = error;
         return error.code === "ENOENT";
       });
       await assert.rejects(transport.close(), error => error === original);`,
      { command: JSON.stringify(join(directory, "missing-runtime")), expectedCloseError: "ENOENT" },
    );
    expect(result.error).toBeUndefined();
    expect(result.status).toBe(0);
    expect(result.stderr).toBe("");
  });

  test("returns the original stdin error without terminating the consumer", () => {
    const result = runConsumer(
      String.raw`
        require("node:fs").closeSync(0);
        process.stdout.write("ready\n");
        setTimeout(() => process.exit(0), 2_000);
      `,
      String.raw`
        const reader = transport.readable[Symbol.asyncIterator]();
        let ready = "";
        while (!ready.includes("\n")) {
          const chunk = await reader.next();
          assert.equal(chunk.done, false, "Child closed before readiness");
          ready += new TextDecoder().decode(chunk.value);
        }
        assert.equal(ready, "ready\n");
        let original;
        await assert.rejects(transport.write(new Uint8Array(4_096)), error => {
          original = error;
          return error.code === "EPIPE";
        });
        await assert.rejects(
          transport.write(new Uint8Array(1)),
          error => error === original,
        );
        const closing = transport.close();
        assert.equal(transport.close(), closing, "Process has one close owner");
        await closing;
        process.stdout.write("write-failure-observed\n");
      `,
    );
    expect(result.error).toBeUndefined();
    expect(result.status).toBe(0);
    expect(result.signal).toBeNull();
    expect(result.stdout).toBe("write-failure-observed\n");
    expect(result.stderr).toBe("");
  }, 10_000);

  test("keeps exact-argv echo and normal process exit intact", () => {
    const result = runConsumer(
      String.raw`
        process.stdin.on("data", chunk => process.stdout.write(chunk));
        process.stdin.on("end", () => process.exit(0));
      `,
      String.raw`
        const bytes = new TextEncoder().encode("original-request\n");
        const reader = transport.readable[Symbol.asyncIterator]();
        await transport.write(bytes);
        let echoed = "";
        while (!echoed.includes("\n")) {
          const chunk = await reader.next();
          assert.equal(chunk.done, false);
          echoed += new TextDecoder().decode(chunk.value);
        }
        assert.equal(echoed, "original-request\n");
        assert.deepEqual(await transport.close(), { code: 0, signal: null });
        process.stdout.write("normal-exit-observed\n");
      `,
    );
    expect(result.error).toBeUndefined();
    expect(result.status).toBe(0);
    expect(result.signal).toBeNull();
    expect(result.stdout).toBe("normal-exit-observed\n");
    expect(result.stderr).toBe("");
  }, 10_000);
});
