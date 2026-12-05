import { describe, expect, test } from "bun:test";
import { parseRunLimits, sameRunLimits } from "../src/run-limits.js";

const limits = {
  maxProviderTurns: "3", maxToolCalls: "7", maxInputTokens: "9223372036854775807",
  maxOutputTokens: "12345", maxOutputCharacters: "999999", maxDuration: "PT1M31S",
  maxCost: "1.2300", maxInputMessages: "333", maxInputCharacters: "8765432",
  usageEvidencePolicy: "BEST_EFFORT",
};

describe("original Run limits evidence", () => {
  test("retains exact decimal strings and never manufactures old invocation facts", () => {
    expect(parseRunLimits(undefined)).toBeUndefined();
    const parsed = parseRunLimits(limits);
    expect(parsed).toEqual(limits);
    expect(parsed?.maxInputTokens).toBe("9223372036854775807");
    expect(parsed?.maxCost).toBe("1.2300");
    expect(Object.isFrozen(parsed)).toBe(true);
    expect(sameRunLimits(parsed, parseRunLimits(Object.fromEntries(Object.entries(limits).reverse())))).toBe(true);
  });

  test.each([
    { ...limits, maxInputTokens: 9223372036854775807 },
    { ...limits, maxInputTokens: "9223372036854775808" },
    { ...limits, maxProviderTurns: "03" },
    { ...limits, maxToolCalls: "-1" },
    { ...limits, maxOutputCharacters: "0" },
    { ...limits, maxDuration: "PT0S" },
    { ...limits, maxDuration: "PT169H" },
    { ...limits, maxCost: "1e2" },
    { ...limits, usageEvidencePolicy: "ESTIMATE" },
    { ...limits, inferredLimit: "32" },
    { ...limits, maxInputMessages: undefined },
  ])("rejects corrupt or extended snapshot %#", (value) => {
    expect(() => parseRunLimits(value)).toThrow();
  });

  test.each([
    { ...limits, maxCost: "9".repeat(56) },
    { ...limits, maxCost: "1" + "0".repeat(55) + ".0" },
    { ...limits, maxCost: "9".repeat(38) + ".1" },
    { ...limits, maxDuration: "PT01H" },
    { ...limits, maxDuration: "PT1H60M" },
    { ...limits, maxDuration: "PT01S" },
    { ...limits, maxDuration: "PT0H1M" },
    { ...limits, maxDuration: "PT0.100S" },
    { ...limits, maxDuration: "PT167H59M60S" },
    { ...limits, maxDuration: "PT168H0.000000001S" },
  ])("rejects values no valid Java invocation can publish %#", (value) => {
    expect(() => parseRunLimits(value)).toThrow();
  });

  test.each([
    { ...limits, maxCost: "9".repeat(38) + "0".repeat(18) },
    { ...limits, maxCost: "0.000000000000000001" },
    { ...limits, maxCost: "0.000000000000000000" },
    { ...limits, maxCost: "9".repeat(20) + "." + "9".repeat(18) },
    { ...limits, maxDuration: "PT0.000000001S" },
    { ...limits, maxDuration: "PT168H" },
    { ...limits, maxDuration: "PT167H59M59.999999999S" },
    { ...limits, maxDuration: "PT1H1M0.1S" },
  ])("preserves exact legal Java boundaries %#", (value) => {
    expect(parseRunLimits(value)).toEqual(value);
  });

  test("refuses a partial limit set and distinguishes altered terminal limits", () => {
    const { maxCost: _cost, ...partial } = limits;
    expect(() => parseRunLimits(partial)).toThrow("closed contract");
    expect(sameRunLimits(parseRunLimits(limits), parseRunLimits({ ...limits, maxProviderTurns: "4" }))).toBe(false);
  });
});
