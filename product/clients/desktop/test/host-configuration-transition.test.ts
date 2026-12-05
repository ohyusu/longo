import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { supported, unsupported } from "@ohyusu/longo-app-client/platform";
import { runHostConfigurationTransition, stopHostOwner } from "../main/host-configuration-transition.js";

describe("Host configuration ownership transition", () => {
  test("removing an inactive provider invalidates its old credential before acknowledging success", async () => {
    const stored = new Map([["openai", "default-key"], ["deepseek", "inactive-key"]]);
    let runtime = new Map(stored);
    let accepting = true;
    const steps: string[] = [];
    const result = await runHostConfigurationTransition({
      stop: async () => {
        steps.push("stop");
        accepting = false;
        return supported(undefined);
      },
      change: async () => {
        assert.equal(accepting, false);
        steps.push("remove");
        stored.delete("deepseek");
        return supported(undefined);
      },
      restart: async () => {
        steps.push("restart");
        runtime = new Map(stored);
        accepting = true;
        return supported(undefined);
      },
    });
    assert.equal(result.supported, true);
    assert.deepEqual(steps, ["stop", "remove", "restart"]);
    assert.equal(runtime.get("openai"), "default-key");
    assert.equal(runtime.has("deepseek"), false);
    assert.equal(accepting, true);
  });

  test("an unconfirmed owner shutdown cannot authorize deletion or a replacement", async () => {
    let mutations = 0;
    let replacements = 0;
    await assert.rejects(runHostConfigurationTransition({
      stop: async () => { throw new Error("previous Host still alive"); },
      change: async () => { mutations++; return supported(undefined); },
      restart: async () => { replacements++; return supported(undefined); },
    }), /previous Host still alive/u);
    assert.equal(mutations, 0);
    assert.equal(replacements, 0);
  });

  test("an active run prevents deletion without cancelling that run", async () => {
    let mutations = 0;
    let restarts = 0;
    const result = await runHostConfigurationTransition({
      stop: async () => unsupported("desktop.productRestartBusy"),
      change: async () => { mutations++; return supported(undefined); },
      restart: async () => { restarts++; return supported(undefined); },
    });
    assert.deepEqual(result, unsupported("desktop.productRestartBusy"));
    assert.equal(mutations, 0);
    assert.equal(restarts, 0);
  });

  test("does not remove a credential while the old Host is still stopping", async () => {
    let releaseStop!: () => void;
    const stopped = new Promise<void>((resolve) => { releaseStop = resolve; });
    let entered!: () => void;
    const stopping = new Promise<void>((resolve) => { entered = resolve; });
    let removed = false;
    const result = runHostConfigurationTransition({
      stop: async () => { entered(); await stopped; return supported(undefined); },
      change: async () => { removed = true; return supported(undefined); },
      restart: async () => supported(undefined),
    });
    await stopping;
    assert.equal(removed, false);
    releaseStop();
    assert.equal((await result).supported, true);
    assert.equal(removed, true);
  });

  test("restarts the unchanged Host when credential storage rejects removal", async () => {
    let restarts = 0;
    const result = await runHostConfigurationTransition({
      stop: async () => supported(undefined),
      change: async () => unsupported("desktop.credentialAccessFailed"),
      restart: async () => { restarts++; return supported(undefined); },
    });
    assert.deepEqual(result, unsupported("desktop.credentialAccessFailed"));
    assert.equal(restarts, 1);
  });

  test("does not claim a completed transition when the replacement Host fails", async () => {
    const result = await runHostConfigurationTransition({
      stop: async () => supported(undefined),
      change: async () => supported(undefined),
      restart: async () => unsupported("desktop.productRestartUnavailable"),
    });
    assert.deepEqual(result, unsupported("desktop.productRestartUnavailable"));
  });
});
describe("Physical Host owner cleanup", () => {
  test("a failed physical stop retains the exact owner", async () => {
    const child = {};
    let owner: object | undefined = child;
    let releases = 0;
    await assert.rejects(stopHostOwner({
      owner: child,
      currentOwner: () => owner,
      stop: async () => { throw new Error("previous Host still alive"); },
      releaseOwner: () => { releases++; owner = undefined; },
    }), /previous Host still alive/u);
    assert.equal(owner, child);
    assert.equal(releases, 0);
  });

  test("a failed stop can be retried for the same retained owner", async () => {
    const child = {};
    let owner: object | undefined = child;
    let attempts = 0;
    const cleanup = () => stopHostOwner({
      owner: child,
      currentOwner: () => owner,
      stop: async () => {
        attempts++;
        if (attempts === 1) throw new Error("previous Host still alive");
      },
      releaseOwner: () => { owner = undefined; },
    });
    await assert.rejects(cleanup(), /previous Host still alive/u);
    assert.equal(owner, child);
    await cleanup();
    assert.equal(owner, undefined);
    assert.equal(attempts, 2);
  });

  test("the owner remains held until physical shutdown is confirmed", async () => {
    const child = {};
    let owner: object | undefined = child;
    let finishStop!: () => void;
    const stopping = new Promise<void>((resolve) => { finishStop = resolve; });
    let physicallyStopped = false;
    const cleanup = stopHostOwner({
      owner: child,
      currentOwner: () => owner,
      stop: async () => { await stopping; physicallyStopped = true; },
      releaseOwner: () => { assert.equal(physicallyStopped, true); owner = undefined; },
    });
    assert.equal(owner, child);
    finishStop();
    await cleanup;
    assert.equal(owner, undefined);
  });

  test("a late old-child completion never releases a replacement owner", async () => {
    const oldChild = {};
    const replacement = {};
    let owner: object | undefined = oldChild;
    let finishStop!: () => void;
    const stopping = new Promise<void>((resolve) => { finishStop = resolve; });
    let releases = 0;
    const cleanup = stopHostOwner({
      owner: oldChild,
      currentOwner: () => owner,
      stop: async () => stopping,
      releaseOwner: () => { releases++; owner = undefined; },
    });
    owner = replacement;
    finishStop();
    await cleanup;
    assert.equal(owner, replacement);
    assert.equal(releases, 0);
  });
});
