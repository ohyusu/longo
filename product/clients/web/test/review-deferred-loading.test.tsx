import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import { act, cleanup, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import type { ComponentType, ReactNode } from "react";
import { afterEach, expect, test, vi } from "vitest";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { productMessagesZh } from "@/product/i18n/product-messages-zh";
import { ReviewPanel } from "@/product/review/review-panel";
import { TaskCompletionCard } from "@/product/review/task-completion-card";
import { UsageEvidenceCard } from "@/product/review/usage-evidence-card";
import { AuxiliaryProviderUsage } from "@/product/review/auxiliary-provider-usage";
import { ProviderRetryUsage } from "@/product/review/provider-retry-usage";
import { ProviderCallUsage } from "@/product/review/provider-call-usage";
import { createDeliveryReadyFixture, createEmptyWorkbenchFixture } from "@/projection/fixtures/workbench-fixture";
import { emptyUsage } from "@/projection/projection-defaults";

const faults = vi.hoisted(() => ({
  identities: new Map<unknown, string>(),
  unavailable: new Set<string>(),
  attempts: new Map<string, number>(),
}));

// Reject only the module loader's promise. All five owners, their fallbacks,
// the shared loader state machine, and the loaded business bodies remain real.
// This does not simulate a browser's network or module cache.
vi.mock("@/foundation/ui/deferred-component", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@/foundation/ui/deferred-component")>();
  return {
    ...actual,
    createDeferredComponent<Props extends object>(
      load: () => Promise<ComponentType<Props>>,
      fallback: {
        readonly pending: (props: Props) => ReactNode;
        readonly failed: (props: Props, retry: () => void) => ReactNode;
      },
    ) {
      return actual.createDeferredComponent(async () => {
        const component = await load();
        const name = faults.identities.get(component);
        if (name !== undefined) {
          faults.attempts.set(name, (faults.attempts.get(name) ?? 0) + 1);
          if (faults.unavailable.has(name)) throw new Error("Module unavailable");
        }
        return component;
      }, fallback);
    },
  };
});

vi.mock("@/foundation/diff/diff-view", () => ({ DiffView: () => null }));
afterEach(() => cleanup());

test("recovers the five real review module owners without replaying actions or rebuilding usage details", async () => {
  const modules = [
    [TaskCompletionCard, "completion"],
    [UsageEvidenceCard, "usage"],
    [ProviderRetryUsage, "retry"],
    [ProviderCallUsage, "calls"],
    [AuxiliaryProviderUsage, "auxiliary"],
  ] as const;
  for (const [component, name] of modules) {
    faults.identities.set(component, name);
    faults.unavailable.add(name);
  }
  const actions = {
    onCreateComment: vi.fn(),
    onAddReference: vi.fn(),
    onReadArtifactPage: vi.fn(),
    onTabChange: vi.fn(),
    onPrepareDelivery: vi.fn(),
    onRevertChanges: vi.fn(),
    onRequestChecks: vi.fn(),
    onReconcile: vi.fn(),
    onSearchReferences: vi.fn(async () => ({
      references: [], coverage: "COMPLETE" as const,
      totalMatches: 0, truncated: false, truncationReasons: [],
    })),
    onPreviewReference: vi.fn(async () => { throw new Error("Unused preview"); }),
  };
  const surface = (projection: ProjectionSnapshot) => (
    <ProductI18nProvider locale="zh-CN">
      <ReviewPanel {...actions} projection={projection} presentation="sheet" tab="evidence" />
    </ProductI18nProvider>
  );
  const view = render(surface({
    ...createEmptyWorkbenchFixture(), sessions: [], selectedSessionId: "", usage: emptyUsage(),
  }));
  await act(async () => { await Promise.resolve(); });
  expect(faults.attempts.size).toBe(0);
  expect(screen.queryByRole("button", { name: /^重新加载：/u })).toBeNull();

  const ready = createDeliveryReadyFixture();
  const fixture = {
    ...ready,
    usage: {
      ...ready.usage, providerRetryAttempts: 1, providerRetryScheduledAttempts: 2,
      providerRetryBackoffMillis: "500", providerRetryFailureCodes: ["DEEPSEEK_HTTP_429"],
    },
  };
  view.rerender(surface(fixture));
  const completionRetry = await screen.findByRole("button", { name: retryLabel("review.completion.label") });
  await screen.findByRole("button", { name: retryLabel("review.usage.title") });
  expect(screen.getByRole("tablist", { name: productMessagesZh["review.sections"] })).toBeTruthy();
  expect(actions.onPrepareDelivery).not.toHaveBeenCalled();
  expect(actions.onRevertChanges).not.toHaveBeenCalled();
  expect(actions.onRequestChecks).not.toHaveBeenCalled();
  expect(actions.onReconcile).not.toHaveBeenCalled();

  faults.unavailable.delete("completion");
  await userEvent.click(completionRetry);
  const result = await screen.findByRole("region", { name: productMessagesZh["review.completion.label"] });
  expect(actions.onPrepareDelivery).not.toHaveBeenCalled();
  await userEvent.click(within(result).getByRole("button", { name: productMessagesZh["delivery.action"] }));
  expect(actions.onPrepareDelivery).toHaveBeenCalledOnce();
  expect(faults.attempts.get("usage")).toBe(1);

  faults.unavailable.delete("usage");
  await userEvent.click(screen.getByRole("button", { name: retryLabel("review.usage.title") }));
  const usage = await screen.findByRole("region", { name: productMessagesZh["review.usage.title"] });
  expect(within(usage).getByText("14,356 tokens")).toBeTruthy();
  expect(faults.attempts.has("retry")).toBe(false);
  expect(faults.attempts.has("calls")).toBe(false);
  expect(faults.attempts.has("auxiliary")).toBe(false);
  const details = usage.querySelector("details")!;
  await userEvent.click(within(usage).getByText(productMessagesZh["review.usage.details"]));
  const detailModules = [
    ["retry", "review.usage.retries", "[data-provider-retry-usage]"],
    ["calls", "review.usage.callBreakdown", "[data-provider-call-evidence]"],
    ["auxiliary", "review.usage.auxiliaryTitle", "[data-auxiliary-provider-usage]"],
  ] as const;
  for (const [, feature] of detailModules) {
    await within(usage).findByRole("button", { name: retryLabel(feature) });
  }
  view.rerender(surface({
    ...fixture, usage: { ...fixture.usage, inputTokens: "13000", providerRetryAttempts: 2 },
  }));
  expect(screen.getByRole("region", { name: productMessagesZh["review.usage.title"] })).toBe(usage);
  expect(usage.querySelector("details")).toBe(details);
  expect(details.open).toBe(true);
  expect(within(usage).getByText("14,876 tokens")).toBeTruthy();
  for (const [name] of detailModules) expect(faults.attempts.get(name)).toBe(1);

  for (const [index, [name, feature, selector]] of detailModules.entries()) {
    faults.unavailable.delete(name);
    await userEvent.click(within(usage).getByRole("button", { name: retryLabel(feature) }));
    await waitFor(() => expect(usage.querySelector(selector)).not.toBeNull());
    expect(usage.querySelector("details")).toBe(details);
    expect(details.open).toBe(true);
    expect(within(usage).getByText("14,876 tokens")).toBeTruthy();
    for (const [otherIndex, [otherName]] of detailModules.entries()) {
      expect(faults.attempts.get(otherName)).toBe(otherIndex <= index ? 2 : 1);
    }
  }
  expect(within(usage).getByText("已发起 2/2 次")).toBeTruthy();
  for (const [, name] of modules) expect(faults.attempts.get(name)).toBe(2);
  expect(actions.onPrepareDelivery).toHaveBeenCalledOnce();
  expect(actions.onRevertChanges).not.toHaveBeenCalled();
  expect(actions.onRequestChecks).not.toHaveBeenCalled();
  expect(actions.onReconcile).not.toHaveBeenCalled();
});

function retryLabel(feature:
  | "review.completion.label" | "review.usage.title" | "review.usage.retries"
  | "review.usage.callBreakdown" | "review.usage.auxiliaryTitle",
): string {
  return `重新加载：${productMessagesZh[feature]}`;
}
