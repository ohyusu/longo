import { describe, expect, test } from "bun:test";
import { isSessionNavigationId } from "../src/platform.js";

describe("Desktop task navigation hint", () => {
  test("admits only one bounded display-safe Session identity", () => {
    for (const accepted of ["session-1", "session:review_2.3", "A"]) {
      expect(isSessionNavigationId(accepted)).toBe(true);
    }
    for (const rejected of ["", " session", "session/other", "任务", "a".repeat(161), null, 7]) {
      expect(isSessionNavigationId(rejected)).toBe(false);
    }
  });
});
