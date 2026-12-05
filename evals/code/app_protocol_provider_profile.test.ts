import { describe, expect, test } from "bun:test";
import { providerReasoningEnvironment } from "./app_protocol_provider_profile.js";

describe("HarnessBench Product Provider profile", () => {
  test("keeps DeepSeek reasoning on the DeepSeek boundary", () => {
    expect(providerReasoningEnvironment("deepseek", "high")).toEqual({
      LONGO_DEEPSEEK_REASONING_EFFORT: "high",
    });
  });

  test("maps compatible OpenAI reasoning without publishing a DeepSeek override", () => {
    expect(providerReasoningEnvironment("openai-compatible", "high")).toEqual({
      LONGO_OPENAI_REASONING_EFFORT: "high",
    });
  });

  test("rejects unsupported Provider and effort combinations", () => {
    expect(() => providerReasoningEnvironment("deepseek", "xhigh")).toThrow();
    expect(() => providerReasoningEnvironment("anthropic", "high")).toThrow();
  });
});
