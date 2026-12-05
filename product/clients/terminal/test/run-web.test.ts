import { describe, expect, test } from "bun:test";
import { isExpectedWebExit } from "../src/run-web.js";

describe("Web Host lifecycle", () => {
  test("treats user and supervisor shutdown as an expected foreground exit", () => {
    for (const code of [0, 129, 130, 143]) {
      expect(isExpectedWebExit({ code, signal: null })).toBeTrue();
    }
    for (const signal of ["SIGINT", "SIGTERM", "SIGHUP"] as const) {
      expect(isExpectedWebExit({ code: null, signal })).toBeTrue();
    }
    expect(isExpectedWebExit({ code: 1, signal: null })).toBeFalse();
    expect(isExpectedWebExit({ code: null, signal: "SIGKILL" })).toBeFalse();
  });
});
