import assert from "node:assert/strict";
import { describe, test } from "node:test";
import {
  isActionableRendererLoadFailure,
  RENDERER_AUTO_RECOVERY_WINDOW_MS,
  RendererAutoRecoveryPolicy,
  rendererRecoveryPlan,
} from "../main/renderer-recovery.js";

describe("Renderer recovery policy", () => {
  test("offers a safe wait path while Chromium is merely unresponsive", () => {
    assert.deepEqual(rendererRecoveryPlan("unresponsive"), {
      severity: "warning",
      actions: ["wait", "reload", "quit"],
      defaultAction: "wait",
      cancelAction: "wait",
    });
  });

  test("offers reload or quit after a terminal renderer failure", () => {
    assert.deepEqual(rendererRecoveryPlan("terminated").actions, ["reload", "quit"]);
    assert.deepEqual(rendererRecoveryPlan("load").actions, ["reload", "quit"]);
  });

  test("ignores subframe and replacement-navigation cancellations", () => {
    assert.equal(isActionableRendererLoadFailure(-3, true), false);
    assert.equal(isActionableRendererLoadFailure(-105, false), false);
    assert.equal(isActionableRendererLoadFailure(-105, true), true);
  });

  test("automatically recovers common crashes with a bounded rolling budget", () => {
    const policy = new RendererAutoRecoveryPolicy();
    assert.equal(policy.admit("crashed", 1_000), true);
    assert.equal(policy.admit("oom", 2_000), true);
    assert.equal(policy.admit("abnormal-exit", 3_000), true);
    assert.equal(policy.admit("crashed", 4_000), false);
    assert.equal(policy.admit("crashed", 1_000 + RENDERER_AUTO_RECOVERY_WINDOW_MS), true);
  });

  test("does not automatically reload deliberate or integrity-sensitive exits", () => {
    const policy = new RendererAutoRecoveryPolicy();
    for (const reason of ["clean-exit", "killed", "launch-failed", "integrity-failure"]) {
      assert.equal(policy.admit(reason, 1_000), false);
    }
  });
});
