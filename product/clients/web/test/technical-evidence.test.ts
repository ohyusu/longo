import { AppProtocolViolation } from "@ohyusu/longo-app-client/client";
import { describe, expect, test } from "vitest";
import { technicalFailureEvidence } from "@/product/errors/technical-evidence";

describe("technicalFailureEvidence", () => {
  test("retains a bounded reason code while replacing unsafe controls", () => {
    const failure = new AppProtocolViolation(
      "client.result-invalid",
      `unsafe\u0000diagnostic${"x".repeat(3_000)}`,
    );

    const evidence = technicalFailureEvidence(failure);

    expect(evidence).toContain("client.result-invalid: unsafe�diagnostic");
    expect([...evidence]).toHaveLength(2_048);
    expect(evidence).not.toContain("\u0000");
  });

  test("does not invent evidence for non-errors", () => {
    expect(technicalFailureEvidence("protocol.failure")).toBe("");
  });
});
