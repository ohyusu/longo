import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { exactWindowsTreeKillArguments } from "../main/host-process-tree.js";

describe("Desktop-owned Java Host process tree", () => {
  test("targets only one authenticated Windows Host PID without a shell", () => {
    assert.deepEqual(exactWindowsTreeKillArguments(41329), ["/PID", "41329", "/T", "/F"]);
    for (const invalid of [0, -1, 1.5, Number.NaN, Number.MAX_VALUE]) {
      assert.throws(() => exactWindowsTreeKillArguments(invalid));
    }
  });
});
