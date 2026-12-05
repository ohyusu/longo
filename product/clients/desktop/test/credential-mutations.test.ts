import assert from "node:assert/strict";
import { describe, test } from "node:test";
import {
  createCredentialMutationQueue,
  publishCredentialAndConfiguration,
} from "../main/credential-mutations.js";

describe("Desktop credential publication ordering", () => {
  test("publishes configuration only after the replacement credential is stored", async () => {
    let releaseWrite!: () => void;
    const blocked = new Promise<void>((resolve) => { releaseWrite = resolve; });
    let enteredWrite!: () => void;
    const started = new Promise<void>((resolve) => { enteredWrite = resolve; });
    const events: string[] = [];
    const publishing = publishCredentialAndConfiguration({
      replacement: "new-key",
      write: async (value) => {
        events.push(value);
        enteredWrite();
        await blocked;
        events.push("credential-stored");
      },
      commit: async () => { events.push("configuration"); return "saved"; },
    });
    await started;
    assert.deepEqual(events, ["new-key"]);
    releaseWrite();
    assert.equal(await publishing, "saved");
    assert.deepEqual(events, ["new-key", "credential-stored", "configuration"]);
  });

  test("does not dispatch configuration when credential storage fails", async () => {
    const failure = new Error("secure store unavailable");
    let dispatched = 0;
    await assert.rejects(publishCredentialAndConfiguration({
      replacement: "new-key",
      write: async () => { throw failure; },
      commit: async () => { dispatched += 1; return "saved"; },
    }), (cause) => cause === failure);
    assert.equal(dispatched, 0);
  });

  test("retains the replacement when the configuration acknowledgement is lost", async () => {
    let stored = "old-key";
    const failure = new Error("configuration acknowledgement timed out");
    await assert.rejects(publishCredentialAndConfiguration({
      replacement: "new-key",
      write: async (value) => { stored = value; },
      commit: async () => { throw failure; },
    }), (cause) => cause === failure);
    assert.equal(stored, "new-key");
  });

  test("retains the replacement when the configuration owner reports unknown", async () => {
    let stored = "old-key";
    const outcome = await publishCredentialAndConfiguration({
      replacement: "new-key",
      write: async (value) => { stored = value; },
      commit: async () => "unknown" as const,
    });
    assert.equal(outcome, "unknown");
    assert.equal(stored, "new-key");
  });

  test("publishes configuration without rewriting an unchanged credential", async () => {
    let writes = 0;
    let commits = 0;
    assert.equal(await publishCredentialAndConfiguration({
      write: async () => { writes += 1; },
      commit: async () => { commits += 1; return "saved"; },
    }), "saved");
    assert.equal(writes, 0);
    assert.equal(commits, 1);
  });

  test("serializes mutations and admits the next one after a failed publication", async () => {
    const mutate = createCredentialMutationQueue();
    let releaseFirst!: () => void;
    const blocked = new Promise<void>((resolve) => { releaseFirst = resolve; });
    let enteredFirst!: () => void;
    const started = new Promise<void>((resolve) => { enteredFirst = resolve; });
    const events: string[] = [];
    const failure = new Error("first publication is unconfirmed");
    const first = mutate(() => publishCredentialAndConfiguration({
      replacement: "first-key",
      write: async (value) => { events.push(value); },
      commit: async () => {
        enteredFirst();
        await blocked;
        throw failure;
      },
    }));
    const rejected = assert.rejects(first, (cause) => cause === failure);
    await started;
    const second = mutate(() => publishCredentialAndConfiguration({
      replacement: "second-key",
      write: async (value) => { events.push(value); },
      commit: async () => { events.push("second-configuration"); return "saved"; },
    }));
    assert.deepEqual(events, ["first-key"]);
    releaseFirst();
    await rejected;
    assert.equal(await second, "saved");
    assert.deepEqual(events, ["first-key", "second-key", "second-configuration"]);
  });
});
