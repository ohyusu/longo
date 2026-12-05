import assert from "node:assert/strict";
import { describe, test } from "node:test";
import {
  RendererReadinessDeadline,
  type DeadlineScheduler,
} from "../main/renderer-readiness-deadline.js";

class ManualScheduler implements DeadlineScheduler {
  readonly callbacks: Array<() => void> = [];
  readonly cancelled = new Set<number>();

  schedule(callback: () => void): unknown {
    this.callbacks.push(callback);
    return this.callbacks.length - 1;
  }

  cancel(handle: unknown): void {
    this.cancelled.add(handle as number);
  }
}

describe("Renderer readiness deadline", () => {
  test("invalidates an old navigation when a replacement is armed", () => {
    const scheduler = new ManualScheduler();
    const deadline = new RendererReadinessDeadline(scheduler);
    const elapsed: number[] = [];

    const first = deadline.arm(20_000, (generation) => {
      if (deadline.isCurrent(generation)) elapsed.push(generation);
    });
    const second = deadline.arm(20_000, (generation) => {
      if (deadline.isCurrent(generation)) elapsed.push(generation);
    });

    scheduler.callbacks[0]?.();
    assert.deepEqual(elapsed, []);
    assert.equal(deadline.isCurrent(first), false);
    assert.equal(deadline.isCurrent(second), true);
    assert.deepEqual([...scheduler.cancelled], [0]);

    scheduler.callbacks[1]?.();
    assert.deepEqual(elapsed, [second]);
  });

  test("settles the current navigation before a queued callback can quit", () => {
    const scheduler = new ManualScheduler();
    const deadline = new RendererReadinessDeadline(scheduler);
    let timedOut = false;
    const generation = deadline.arm(20_000, (candidate) => {
      timedOut = deadline.isCurrent(candidate);
    });

    assert.equal(deadline.settle(generation), true);
    scheduler.callbacks[0]?.();

    assert.equal(timedOut, false);
    assert.equal(deadline.isCurrent(generation), false);
    assert.deepEqual([...scheduler.cancelled], [0]);
  });
});
