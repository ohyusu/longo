import { describe, expect, test } from "vitest";
import { productModelLabel } from "@/product/model/model-profile-presentation";

describe("productModelLabel", () => {
  test.each([
    ["deepseek:deepseek-flash", "DeepSeek Flash"],
    ["deepseek:deepseek-v4-flash", "DeepSeek V4 Flash"],
    ["deepseek:deepseek-v4.1-flash", "DeepSeek V4.1 Flash"],
    ["openai-compatible:deepseek-flash", "DeepSeek Flash"],
    ["openai:gpt-5.6-sol", "GPT-5.6 Sol"],
    ["anthropic:claude-sonnet-4-6", "claude-sonnet-4-6"],
    ["glm-5.2-flash", "GLM-5.2 Flash"],
  ])("turns runtime model identity %s into a user-facing label", (model, expected) => {
    expect(productModelLabel(model)).toBe(expected);
  });

  test("preserves a custom model name while removing only a known provider qualifier", () => {
    expect(productModelLabel("openai-compatible:my-private-model")).toBe("my-private-model");
    expect(productModelLabel("vendor:model-with-colon")).toBe("vendor:model-with-colon");
  });
});
