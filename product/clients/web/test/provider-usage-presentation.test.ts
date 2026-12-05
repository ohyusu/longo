import { describe, expect, it } from "vitest";
import {
  providerContextUsedTokens,
  providerContextUsagePercent,
  providerUsageAttentionTone,
} from "@/product/review/provider-usage-presentation";
import { createDeliveryReadyFixture } from "@/projection/fixtures/workbench-fixture";

describe("provider usage presentation", () => {
  it("keeps ordinary usage visually quiet", () => {
    const usage = createDeliveryReadyFixture().usage;

    expect(providerContextUsedTokens(usage)).toBe(3_164n);
    expect(providerContextUsagePercent(usage)).toBe(0.3);
    expect(providerUsageAttentionTone(usage)).toBe("neutral");
  });

  it("escalates shared context pressure consistently", () => {
    const usage = createDeliveryReadyFixture().usage;

    expect(providerUsageAttentionTone({ ...usage, latestInputTokens: "850000" })).toBe("warning");
    expect(providerUsageAttentionTone({ ...usage, latestInputTokens: "950000" })).toBe("critical");
    expect(providerContextUsagePercent({ ...usage, latestInputTokens: "1001000" })).toBe(100.1);
  });

  it("uses input plus output for a shared window and input alone for an independent window", () => {
    const usage = createDeliveryReadyFixture().usage;
    const nearLimit = { ...usage, contextWindowTokens: "100", latestInputTokens: "80", latestOutputTokens: "10" };

    expect(providerContextUsedTokens(nearLimit)).toBe(90n);
    expect(providerContextUsagePercent(nearLimit)).toBe(90);
    expect(providerContextUsedTokens({ ...nearLimit, contextWindowMode: "INDEPENDENT" })).toBe(80n);
    expect(providerContextUsagePercent({ ...nearLimit, contextWindowMode: "INDEPENDENT" })).toBe(80);
  });

  it("does not understate a shared window when output usage is missing", () => {
    const usage = createDeliveryReadyFixture().usage;
    const incomplete = { ...usage, latestOutputTokensReported: false };

    expect(providerContextUsedTokens(incomplete)).toBeUndefined();
    expect(providerContextUsagePercent(incomplete)).toBeUndefined();
  });

  it("warns about unsettled calls without inventing context usage", () => {
    const usage = createDeliveryReadyFixture().usage;
    const unknownContext = {
      ...usage,
      contextWindowTokens: "0",
      contextWindowMode: "UNKNOWN" as const,
      latestInputTokensReported: false,
      unsettledProviderCalls: 1,
    };

    expect(providerContextUsagePercent(unknownContext)).toBeUndefined();
    expect(providerUsageAttentionTone(unknownContext)).toBe("warning");
  });
});
