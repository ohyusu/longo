import assert from "node:assert/strict";
import { test } from "node:test";
import { requestIdleHostShutdown } from "../main/idle-host-shutdown.js";

const host = { port: 41329, epoch: "current-java-host", capability: "one-time-startup-canary" };

test("requests idle shutdown using the owned authenticated session and exact epoch", async () => {
  const result = await requestIdleHostShutdown(host, async (url, options) => {
    assert.equal(url, "http://127.0.0.1:41329/_shutdown-if-idle");
    assert.equal(options.method, "POST");
    assert.equal(options.credentials, "include");
    assert.equal(options.redirect, "error");
    assert.deepEqual(options.headers, { Origin: "http://127.0.0.1:41329" });
    assert.ok(options.signal);
    return new Response(null, { status: 204, headers: { "X-CompileFlow-Instance": host.epoch } });
  });
  assert.equal(result.supported, true);
});

for (const [status, epoch, reason] of [
  [409, host.epoch, "desktop.productRestartBusy"],
  [204, "old-host", "desktop.productRestartUnavailable"],
  [401, host.epoch, "desktop.productRestartUnavailable"],
  [503, host.epoch, "desktop.productRestartUnavailable"],
] as const) {
  test(`does not authorize process termination on ${status}/${epoch}`, async () => {
    assert.deepEqual(await requestIdleHostShutdown(host, async () => new Response(null, {
      status, headers: { "X-CompileFlow-Instance": epoch },
    })), { supported: false, reason });
  });
}

test("a lost response does not authorize a forced restart", async () => {
  assert.deepEqual(await requestIdleHostShutdown(host, async () => { throw new Error("connection lost"); }),
    { supported: false, reason: "desktop.productRestartUnavailable" });
});

test("authenticates before shutdown when the Renderer never completed bootstrap", async () => {
  const calls: string[] = [];
  const result = await requestIdleHostShutdown(host, async (url, options) => {
    calls.push(url);
    if (url.endsWith("/_bootstrap")) {
      assert.equal(options.body, host.capability);
      assert.deepEqual(options.headers, { Origin: "http://127.0.0.1:41329", "Content-Type": "text/plain" });
    } else assert.equal(options.body, undefined);
    return new Response(null, { status: calls.length === 1 ? 401 : 204,
      headers: { "X-CompileFlow-Instance": host.epoch } });
  });
  assert.equal(result.supported, true);
  assert.deepEqual(calls.map((url) => new URL(url).pathname),
    ["/_shutdown-if-idle", "/_bootstrap", "/_shutdown-if-idle"]);
});

test("never sends a capability to a different authority epoch", async () => {
  let calls = 0;
  const result = await requestIdleHostShutdown(host, async () => {
    calls++;
    return new Response(null, { status: 401, headers: { "X-CompileFlow-Instance": "stale" } });
  });
  assert.equal(result.supported, false);
  assert.equal(calls, 1);
});
