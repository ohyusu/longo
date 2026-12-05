import assert from "node:assert/strict";
import { spawn, type ChildProcessWithoutNullStreams } from "node:child_process";
import { EventEmitter } from "node:events";
import { PassThrough } from "node:stream";
import { describe, test } from "node:test";
import {
  JavaHostDiagnostics,
  parseStartupFrame,
  waitForStartupFrame,
} from "../main/startup-frame.js";

function startupChild() {
  return Object.assign(new EventEmitter(), {
    stdin: new PassThrough(),
    stdout: new PassThrough(),
    stderr: new PassThrough(),
  }) as unknown as ChildProcessWithoutNullStreams & {
    stdout: PassThrough;
    stderr: PassThrough;
  };
}

describe("Java Host startup frame", () => {
  test("accepts one exact loopback bootstrap frame", () => {
    const token = "A".repeat(43);
    const appProtocolSha256 = "c".repeat(64);
    assert.deepEqual(parseStartupFrame(JSON.stringify({
      protocolVersion: 1,
      appProtocolSha256,
      pid: 12345,
      port: 41329,
      epoch: "B".repeat(22),
      capability: token,
    })), {
      protocolVersion: 1,
      appProtocolSha256,
      pid: 12345,
      port: 41329,
      epoch: "B".repeat(22),
      capability: token,
    });
  });

  test("rejects remote, mismatched, or malformed startup data", () => {
    const token = "A".repeat(43);
    assert.throws(() => parseStartupFrame(JSON.stringify({
      protocolVersion: 1,
      appProtocolSha256: "c".repeat(64),
      pid: 1,
      port: 0,
      epoch: "B".repeat(22),
      capability: token,
    })), /invalid shape/u);
    assert.throws(() => parseStartupFrame(JSON.stringify({
      protocolVersion: 1,
      appProtocolSha256: "c".repeat(64),
      pid: 1,
      port: 41329,
      epoch: "B".repeat(22),
      capability: token,
      extra: true,
    })), /invalid shape/u);
  });

  test("rejects malformed JSON without exposing startup protocol contents", async () => {
    const child = startupChild();
    const pending = waitForStartupFrame(child);
    try {
      child.stdout.end("synthetic-bootstrap-secret-is-not-json\n");
      await assert.rejects(pending, (cause: unknown) => {
        assert.ok(cause instanceof Error);
        assert.equal(cause.message, "Java Host startup frame is not valid JSON");
        assert.equal(cause.cause, undefined);
        return true;
      });
    } finally {
      child.stdout.destroy();
      child.stderr.end();
    }
  });

  test("rejects an oversized unfinished frame before newline or EOF", async () => {
    const child = startupChild();
    let state = "pending";
    let failure: unknown;
    const settled = waitForStartupFrame(child).then(
      () => { state = "resolved"; },
      (cause: unknown) => { state = "rejected"; failure = cause; },
    );
    try {
      child.stdout.write("x".repeat(4_096));
      await new Promise<void>((resolve) => setImmediate(resolve));
      assert.equal(state, "pending");
      child.stdout.write("x");
      await new Promise<void>((resolve) => setImmediate(resolve));
      assert.equal(state, "rejected");
      assert.ok(failure instanceof Error);
      assert.match(failure.message, /oversized/u);
      assert.equal(child.stdout.listenerCount("data"), 0);
      assert.equal(child.listenerCount("exit"), 0);
    } finally {
      // EOF also settles the old implementation, so a failed regression does not leave its timer alive.
      child.stdout.end();
      child.stderr.end();
      await settled;
    }
  });

  test("accepts chunked boundary-sized frames with CR, LF, CRLF, or final EOF", async () => {
    const expected = {
      protocolVersion: 1,
      appProtocolSha256: "c".repeat(64),
      pid: 12345,
      port: 41329,
      epoch: "B".repeat(22),
      capability: "A".repeat(43),
    };
    const frame = JSON.stringify(expected).padStart(4_096, " ");
    for (const ending of ["\r", "\n", "\r\n", ""]) {
      const child = startupChild();
      const pending = waitForStartupFrame(child);
      try {
        child.stdout.write(frame.slice(0, 7));
        child.stdout.write(frame.slice(7, -1));
        child.stdout.write(frame.slice(-1));
        if (ending.length === 0) {
          child.stdout.end();
        } else {
          child.stdout.write(ending[0]!);
          child.stdout.end(ending.slice(1) + "later stdout is not another startup frame");
        }
        assert.deepEqual(await pending, expected);
        assert.equal(child.stdout.listenerCount("data"), 0);
        assert.equal(child.listenerCount("exit"), 0);
      } finally {
        child.stdout.destroy();
        child.stderr.end();
      }
    }
  });

  test("retains a bounded display-safe UTF-8 diagnostic tail", () => {
    const diagnostics = new JavaHostDiagnostics();
    const bytes = Buffer.from(`old${"x".repeat(20_000)}\u0000最后`, "utf8");
    diagnostics.append(bytes.subarray(0, bytes.length - 2));
    diagnostics.append(bytes.subarray(bytes.length - 2));
    diagnostics.finish();

    const rendered = diagnostics.render();
    assert.ok(rendered.length <= 16_384);
    assert.match(rendered, /最后$/u);
    assert.doesNotMatch(rendered, /\u0000/u);
  });

  test("fails promptly when the Host executable cannot be spawned", async () => {
    const child = spawn("/longo-test/no-such-java-host", [], {
      stdio: ["pipe", "pipe", "pipe"],
    });
    await assert.rejects(waitForStartupFrame(child), /failed to start/u);
  });
});
