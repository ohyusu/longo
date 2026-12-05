export type HarnessReasoningEffort =
  | "none"
  | "low"
  | "medium"
  | "high"
  | "xhigh"
  | "max";

/**
 * Maps the model-neutral HarnessBench profile onto the selected Product
 * Provider's environment contract. Keeping this mapping at the adapter edge
 * prevents a compatible OpenAI run from being misconfigured as DeepSeek.
 */
export function providerReasoningEnvironment(
  provider: string,
  effort: HarnessReasoningEffort,
): Readonly<Record<string, string>> {
  if (provider === "deepseek") {
    if (effort === "none" || effort === "medium" || effort === "xhigh") {
      throw new Error(`DeepSeek does not support HarnessBench reasoning effort ${effort}`);
    }
    return Object.freeze({ LONGO_DEEPSEEK_REASONING_EFFORT: effort });
  }
  if (provider === "openai" || provider === "openai-compatible") {
    return Object.freeze({ LONGO_OPENAI_REASONING_EFFORT: effort });
  }
  throw new Error(`HarnessBench reasoning profiles are unsupported for provider ${provider}`);
}
