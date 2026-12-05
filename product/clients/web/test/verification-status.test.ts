import { terminalVerificationStatus } from "@/projection/verification-status";
import { describe, expect, test } from "vitest";

describe("terminal verification status", () => {
  test("does not call a no-change task passed when no check ran", () => {
    expect(terminalVerificationStatus({
      deliveryAvailable: true,
      required: false,
      admitted: false,
      evidenceComplete: true,
    })).toBe("idle");
  });

  test.each([
    ["PASSED", "passed"],
    ["FAILED", "failed"],
    ["NOT_ACCEPTED", "unverified"],
    ["UNKNOWN", "partial"],
  ] as const)("retains a no-change %s attempt as %s", (latestAttemptOutcome, expected) => {
    expect(terminalVerificationStatus({
      deliveryAvailable: true,
      required: false,
      admitted: false,
      evidenceComplete: true,
      latestAttemptOutcome,
    })).toBe(expected);
  });

  test("keeps Java admission authoritative when project files changed", () => {
    expect(terminalVerificationStatus({
      deliveryAvailable: true,
      required: true,
      admitted: false,
      evidenceComplete: true,
      latestAttemptOutcome: "PASSED",
    })).toBe("unverified");
    expect(terminalVerificationStatus({
      deliveryAvailable: true,
      required: true,
      admitted: true,
      evidenceComplete: true,
      latestAttemptOutcome: "PASSED",
    })).toBe("passed");
  });
});
