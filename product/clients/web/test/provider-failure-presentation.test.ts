import { describe, expect, it } from "vitest";
import { providerFailureKind, providerFailureNoticeAction } from "@/projection/provider-failure-presentation";

describe("provider failure presentation", () => {
  it.each(["DEEPSEEK", "OPENAI"])("distinguishes %s credentials, permissions and capacity", (provider) => {
    expect(providerFailureKind(`${provider}_HTTP_401`)).toBe("credentials");
    expect(providerFailureKind(`${provider}_HTTP_403`)).toBe("permission");
    expect(providerFailureKind(`${provider}_HTTP_429`)).toBe("rateLimited");
    expect(providerFailureNoticeAction(`${provider}_HTTP_401`)).toEqual(provider === "DEEPSEEK"
      ? { action: "configure-provider", actionProvider: "deepseek" }
      : { action: "configure-provider" });
    expect(providerFailureNoticeAction(`${provider}_HTTP_403`)).toEqual(provider === "DEEPSEEK"
      ? { action: "configure-provider", actionProvider: "deepseek" }
      : { action: "configure-provider" });
    expect(providerFailureNoticeAction(`${provider}_HTTP_429`)).toEqual({});
  });
  it.each(["tool.HTTP_401", "HTTP_401", "SPRING_AI_CALL_OUTCOME_UNKNOWN", "401 unauthorized", "OPENAI_HTTP_500"])(
    "does not infer a credential problem from %s", (code) => {
      expect(providerFailureKind(code)).toBeUndefined();
      expect(providerFailureNoticeAction(code)).toEqual({});
    },
  );

  it("keeps OpenAI-compatible distinct from the official OpenAI Provider", () => {
    expect(providerFailureNoticeAction("OPENAI_HTTP_401", "openai-compatible")).toEqual({
      action: "configure-provider",
      actionProvider: "openai-compatible",
    });
  });
});
