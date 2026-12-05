import assert from "node:assert/strict";
import { describe, test } from "node:test";
import {
  hostRestartPolicy,
  planHostRestart,
} from "../main/host-restart-policy.js";

describe("Java Host restart policy", () => {
  test("backs off within a bounded crash window", () => {
    let failures: readonly number[] = [];
    const delays: number[] = [];
    for (let attempt = 0; attempt < hostRestartPolicy.maximumAutomaticRestarts; attempt += 1) {
      const decision = planHostRestart(failures, 1_000 + attempt);
      assert.equal(decision.kind, "retry");
      if (decision.kind !== "retry") throw new Error("expected retry");
      failures = decision.failureTimes;
      delays.push(decision.delayMs);
    }
    assert.deepEqual(delays, [250, 500, 1_000, 2_000, 4_000]);
    const halted = planHostRestart(failures, 2_000);
    assert.equal(halted.kind, "halt");
    if (halted.kind === "halt") assert.equal(halted.attempts, 5);
  });

  test("earns a fresh recovery budget after remaining stable for the window", () => {
    const decision = planHostRestart([0, 1, 2, 3, 4], hostRestartPolicy.windowMs + 4);
    assert.equal(decision.kind, "retry");
    if (decision.kind !== "retry") throw new Error("expected retry");
    assert.equal(decision.attempt, 1);
    assert.equal(decision.delayMs, 250);
    assert.deepEqual(decision.failureTimes, [hostRestartPolicy.windowMs + 4]);
  });

  test("drops invalid and future timestamps rather than poisoning recovery", () => {
    const decision = planHostRestart([Number.NaN, 1_001, -100], 1_000);
    assert.equal(decision.kind, "retry");
    if (decision.kind !== "retry") throw new Error("expected retry");
    assert.equal(decision.attempt, 2);
    assert.deepEqual(decision.failureTimes, [-100, 1_000]);
  });
});
