import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { newlyObservedReleaseGates } from "../scripts/smoke-release-gates.js";

describe("Source Desktop Provider release gates", () => {
  test("does not lose the later gate when stdout coalesces both receipts", () => {
    const output = [
      "[desktop-smoke] daily-task-sent\n",
      "[desktop-smoke] daily-patch-approved\n",
      "[desktop-smoke] daily-steering-consumed\n",
    ].join("");
    assert.deepEqual(newlyObservedReleaseGates(output, new Set()), [
      "initial-response",
      "candidate-response",
    ]);
    assert.deepEqual(
      newlyObservedReleaseGates(output, new Set(["initial-response"])),
      ["candidate-response"],
    );
  });

  test("observes a gate before retaining only the bounded output suffix", () => {
    const appendedOutput = [
      "partial-prefix",
      "[desktop-smoke] daily-steering-consumed\n",
      "x".repeat(8_192),
    ].join("");
    assert.deepEqual(newlyObservedReleaseGates(appendedOutput, new Set()), ["candidate-response"]);
    assert.equal(
      newlyObservedReleaseGates(appendedOutput.slice(-4_096), new Set()).length,
      0,
      "the regression fixture must place the receipt outside the retained suffix",
    );
  });
});
