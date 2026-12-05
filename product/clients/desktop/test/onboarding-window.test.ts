import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { onboardingWindowBounds } from "../main/onboarding-window.js";

describe("Desktop onboarding window", () => {
  test("uses the calm target size on a large display", () => {
    assert.deepEqual(onboardingWindowBounds({ x: 0, y: 25, width: 1920, height: 1040 }), {
      x: 620,
      y: 145,
      width: 680,
      height: 800,
      minWidth: 560,
      minHeight: 600,
    });
  });

  test("fits the complete setup window inside a common 1366 by 768 work area", () => {
    assert.deepEqual(onboardingWindowBounds({ x: 0, y: 0, width: 1366, height: 728 }), {
      x: 343,
      y: 16,
      width: 680,
      height: 696,
      minWidth: 560,
      minHeight: 600,
    });
  });

  test("centers within a secondary display's absolute work area", () => {
    assert.deepEqual(onboardingWindowBounds({ x: -1024, y: 40, width: 1024, height: 700 }), {
      x: -852,
      y: 56,
      width: 680,
      height: 668,
      minWidth: 560,
      minHeight: 600,
    });
  });

  test("never asks Electron for a minimum larger than an unusually small work area", () => {
    assert.deepEqual(onboardingWindowBounds({ x: 4, y: 8, width: 520, height: 580 }), {
      x: 4,
      y: 8,
      width: 520,
      height: 580,
      minWidth: 520,
      minHeight: 580,
    });
  });

  test("rejects invalid display facts instead of creating an off-screen window", () => {
    assert.throws(() => onboardingWindowBounds({ x: 0, y: 0, width: 0, height: 800 }));
    assert.throws(() => onboardingWindowBounds({ x: Number.NaN, y: 0, width: 1024, height: 768 }));
  });
});
