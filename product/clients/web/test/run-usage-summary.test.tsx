import { render, screen } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { RunUsageSummary } from "@/product/shell/run-usage-summary";
import { emptyUsage } from "@/projection/projection-defaults";

// Inspect the title contract without asking jsdom to parse the context ring's
// Chromium color-mix/conic-gradient styling. Browser tests own that rendering.
vi.mock("@/foundation/ui/tooltip", () => ({
  Tooltip: ({ label }: { readonly label: string }) => <span role="tooltip">{label}</span>,
}));

test.each([true, false])("does not claim a cache hit rate with incomplete input (cache complete: %s)", async (cacheReported) => {
  render(<ProductI18nProvider locale="en-US"><RunUsageSummary usage={{
    ...emptyUsage(), runId: "partial", providerCalls: 2, unsettledProviderCalls: 1,
    inputTokens: "100", inputTokensReported: false,
    cacheReadInputTokens: "75", cacheReadInputTokensReported: cacheReported,
  }} onOpen={vi.fn()} /></ProductI18nProvider>);
  const tooltip = await screen.findByRole("tooltip");
  expect(tooltip.textContent).not.toContain("75%");
  expect(tooltip.textContent).toContain("At least 75 cached input tokens; hit rate unavailable");
});

test("still presents the cache ratio when both counts are fully reported", async () => {
  render(<ProductI18nProvider locale="en-US"><RunUsageSummary usage={{
    ...emptyUsage(), runId: "complete", providerCalls: 1,
    inputTokens: "100", inputTokensReported: true, outputTokensReported: true,
    cacheReadInputTokens: "75", cacheReadInputTokensReported: true,
  }} onOpen={vi.fn()} /></ProductI18nProvider>);
  expect((await screen.findByRole("tooltip")).textContent).toContain("75%");
});

test.each([
  { inputReported: true, outputReported: false },
  { inputReported: false, outputReported: true },
])("preserves independently reported input/output totals: $inputReported/$outputReported", async ({ inputReported, outputReported }) => {
  render(<ProductI18nProvider locale="en-US"><RunUsageSummary usage={{
    ...emptyUsage(), runId: "mixed", providerCalls: 2,
    inputTokens: "100", inputTokensReported: inputReported,
    outputTokens: "20", outputTokensReported: outputReported,
  }} onOpen={vi.fn()} /></ProductI18nProvider>);
  const tooltip = (await screen.findByRole("tooltip")).textContent ?? "";
  expect(tooltip).toContain(inputReported ? "100 tokens input" : "At least 100");
  expect(tooltip).toContain(outputReported ? "20 tokens output" : "At least 20");
  expect(tooltip).not.toContain(inputReported ? "At least 100" : "At least 20");
});

test.each(["en-US", "zh-CN"] as const)("missing zero usage is not presented as a measured zero: %s", async (locale) => {
  render(<ProductI18nProvider locale={locale}><RunUsageSummary usage={{
    ...emptyUsage(), runId: "pending", providerCalls: 1,
  }} onOpen={vi.fn()} /></ProductI18nProvider>);
  const tooltip = (await screen.findByRole("tooltip")).textContent ?? "";
  expect(tooltip).not.toContain("0 tokens");
  expect(tooltip).not.toContain("至少");
  expect(tooltip).not.toContain("At least");
});

test("keeps independently reported cost visible when token usage is unavailable", async () => {
  render(<ProductI18nProvider locale="en-US"><RunUsageSummary usage={{
    ...emptyUsage(), runId: "cost-only", cost: "USD 0.0042", costReported: true,
  }} onOpen={vi.fn()} /></ProductI18nProvider>);
  const tooltip = (await screen.findByRole("tooltip")).textContent ?? "";
  expect(tooltip).toContain("USD 0.0042");
  expect(tooltip).toContain("Not reported input");
  expect(tooltip).not.toContain("0 tokens");
});

test("uses the complete shared context and keeps automatic retries distinct from model requests", async () => {
  render(<ProductI18nProvider locale="en-US"><RunUsageSummary usage={{
    ...emptyUsage(), runId: "retried", providerCalls: 2,
    inputTokens: "170", outputTokens: "30", inputTokensReported: true, outputTokensReported: true,
    latestInputTokens: "80", latestOutputTokens: "10",
    latestInputTokensReported: true, latestOutputTokensReported: true,
    contextWindowTokens: "100", contextWindowMode: "SHARED",
    providerRetryAttempts: 1, providerRetryScheduledAttempts: 1,
    providerRetryBackoffMillis: "500", providerRetryFailureCodes: ["DEEPSEEK_HTTP_429"],
  }} onOpen={vi.fn()} /></ProductI18nProvider>);

  const tooltip = (await screen.findByRole("tooltip")).textContent ?? "";
  expect(tooltip).toContain("current context 90 / 100 (90%)");
  expect(tooltip).toContain("2 model requests excluding automatic retries");
  expect(tooltip).toContain("1/1 automatic retries started · 500 ms planned wait");
});
