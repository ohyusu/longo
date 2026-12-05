import { readFile } from "node:fs/promises";
import { expect, test, type Page } from "@playwright/test";

type Configuration = {
  provider: string;
  model: string;
  reasoningEffort: string;
  baseUrl: string;
  credentialConfigured: boolean;
};
type SetupState = {
  saves: Array<Record<string, unknown>>;
  directories: Array<Record<string, unknown>>;
  releaseDirectory?: () => void;
  directoryReleases: Array<() => void>;
  resolvedDirectories: number;
  longoOnboarding: Record<string, unknown>;
};
const assets = new URL("../../../desktop/onboarding/", import.meta.url);
const customConfiguration: Configuration = {
  provider: "openai-compatible", model: "qwen3-coder",
  reasoningEffort: "", baseUrl: "https://gateway.example.test/v1",
  credentialConfigured: false,
};
const fixtureKey = "synthetic-onboarding-test-key";

test.use({ locale: "en-US" });
test.setTimeout(15_000);

async function openSetup(page: Page, configuration: Configuration | null,
  directory: "ready" | "deferred" | "unavailable" | "absent" = "ready"): Promise<void> {
  await page.route("**/*", async (route) => {
    const url = new URL(route.request().url());
    const type = ({ "/index.html": "text/html", "/index.js": "text/javascript",
      "/i18n.js": "text/javascript", "/index.css": "text/css" } as Record<string, string>)[url.pathname];
    if (url.origin !== "https://onboarding.test" || type === undefined) {
      await route.abort();
      return;
    }
    await route.fulfill({ contentType: type, body: await readFile(new URL(url.pathname.slice(1), assets)) });
  });
  await page.addInitScript(({ configuration, directory }) => {
    const state = window as unknown as SetupState;
    state.saves = [];
    state.directories = [];
    state.directoryReleases = [];
    state.resolvedDirectories = 0;
    state.longoOnboarding = {
      load: async () => ({ supported: true, value: configuration }),
      save: async (input: Record<string, unknown>) => {
        state.saves.push(input);
        return { supported: false, reason: "desktop.providerUnavailable" };
      },
      listModels: async (input: Record<string, unknown>) => {
        state.directories.push(input);
        const request = state.directories.length;
        if (directory === "deferred") await new Promise<void>((resolve) => {
          state.releaseDirectory = resolve;
          state.directoryReleases.push(resolve);
        });
        state.resolvedDirectories++;
        if (directory === "unavailable") return { supported: false, reason: "desktop.productModelCatalogFailed" };
        return { supported: true, value: {
          provider: input.provider, models: request === 1 ? ["qwen3-coder", "gateway/model-b"] : ["gateway/second-request-model"],
          source: "live", fetchedAt: "2026-11-16T00:00:00Z", stale: false, warning: "",
        } };
      },
      continueOffline: async () => ({ supported: false, reason: "desktop.providerOfflineContinuationUnavailable" }),
      openProviderSite: async () => ({ supported: true, value: undefined }),
      cancel: async () => ({ supported: true, value: undefined }),
    };
    if (directory === "absent") delete state.longoOnboarding.listModels;
  }, { configuration, directory });
  await page.goto("https://onboarding.test/index.html");
  await expect(page.locator("#save")).toBeEnabled();
}

async function showModelSettings(page: Page): Promise<void> {
  if (!await page.locator(".advanced-settings").evaluate((element) => (element as HTMLDetailsElement).open)) {
    await page.locator(".advanced-settings > summary").click();
  }
}

async function submitted(page: Page): Promise<Record<string, unknown>> {
  await page.locator("#api-key").fill(fixtureKey);
  await page.locator("#save").click();
  await expect.poll(() => page.evaluate(() => (window as unknown as SetupState).saves.length)).toBe(1);
  return page.evaluate(() => (window as unknown as SetupState).saves[0]!);
}

test("preserves a configured custom compatible model when replacing its credential", async ({ page }) => {
  await openSetup(page, customConfiguration);
  expect(await submitted(page)).toEqual({
    provider: "openai-compatible", model: "qwen3-coder", reasoningEffort: "",
    baseUrl: customConfiguration.baseUrl, apiKey: fixtureKey,
  });
});

test("accepts an explicit compatible model without substituting a GPT default", async ({ page }) => {
  await openSetup(page, null);
  await page.locator('input[name="provider"][value="openai-compatible"]').check();
  await page.locator("#base-url").fill(customConfiguration.baseUrl);
  await showModelSettings(page);
  const model = page.getByLabel("Model ID", { exact: true });
  await expect(model).toBeVisible();
  await expect(model).toHaveValue("");
  await page.locator("#api-key").fill(fixtureKey);
  await page.locator("#save").click();
  expect(await page.evaluate(() => (window as unknown as SetupState).saves)).toEqual([]);
  await model.fill("gateway/qwen3-coder");
  expect(await submitted(page)).toEqual({
    provider: "openai-compatible", model: "gateway/qwen3-coder", reasoningEffort: "",
    baseUrl: customConfiguration.baseUrl, apiKey: fixtureKey,
  });
});

test("keeps the recommended first-run profile and explicit recommendation selection", async ({ page }) => {
  await openSetup(page, null);
  expect(await submitted(page)).toEqual({
    provider: "deepseek", model: "deepseek-flash", reasoningEffort: "auto", apiKey: fixtureKey,
  });
});

test("preserves an official provider custom model until the user selects a recommendation", async ({ page }) => {
  await openSetup(page, { ...customConfiguration, provider: "openai", model: "gpt-custom", baseUrl: "" });
  await showModelSettings(page);
  await expect(page.getByLabel("Model ID", { exact: true })).toHaveValue("gpt-custom");
  await page.locator('input[name="model"][value="gpt-5.6-sol"]').check();
  expect(await submitted(page)).toEqual({
    provider: "openai", model: "gpt-5.6-sol", reasoningEffort: "", apiKey: fixtureKey,
  });
});

test("discovers compatible model suggestions through the existing bridge without overwriting input", async ({ page }) => {
  await openSetup(page, customConfiguration);
  await showModelSettings(page);
  await page.locator("#api-key").fill(fixtureKey);
  const model = page.getByLabel("Model ID", { exact: true });
  await model.fill("my-explicit-model");
  await page.getByRole("button", { name: "Load models", exact: true }).click();
  await expect(page.locator("#provider-models option")).toHaveCount(2);
  await expect(model).toHaveValue("my-explicit-model");
  expect(await page.evaluate(() => (window as unknown as SetupState).directories)).toEqual([{
    provider: "openai-compatible", apiKey: fixtureKey, forceRefresh: true,
    baseUrl: customConfiguration.baseUrl,
  }]);
});

test("ignores a late model directory after the endpoint changes", async ({ page }) => {
  await openSetup(page, customConfiguration, "deferred");
  await showModelSettings(page);
  await page.locator("#api-key").fill(fixtureKey);
  await page.getByRole("button", { name: "Load models", exact: true }).click();
  await expect.poll(() => page.evaluate(() => (window as unknown as SetupState).directories.length)).toBe(1);
  await page.locator("#base-url").fill("https://other.example.test/v1");
  await page.getByLabel("Model ID", { exact: true }).fill("other/model");
  await page.evaluate(() => (window as unknown as SetupState).releaseDirectory?.());
  await expect(page.getByRole("button", { name: "Load models", exact: true })).toBeEnabled();
  await expect(page.locator("#provider-models option")).toHaveCount(0);
  await expect(page.getByLabel("Model ID", { exact: true })).toHaveValue("other/model");
});

test("ignores a late model directory after the provider changes", async ({ page }) => {
  await openSetup(page, customConfiguration, "deferred");
  await showModelSettings(page);
  await page.locator("#api-key").fill(fixtureKey);
  await page.getByRole("button", { name: "Load models", exact: true }).click();
  await expect.poll(() => page.evaluate(() => (window as unknown as SetupState).directories.length)).toBe(1);
  await page.locator('input[name="provider"][value="openai"]').check();
  await page.evaluate(() => (window as unknown as SetupState).releaseDirectory?.());
  await expect(page.locator("#provider-models option")).toHaveCount(0);
  await expect(page.locator("#load-models")).toBeHidden();
  expect(await submitted(page)).toEqual({
    provider: "openai", model: "gpt-5.6-terra", reasoningEffort: "", apiKey: fixtureKey,
  });
});

test("ignores a late model directory after the credential changes", async ({ page }) => {
  await openSetup(page, customConfiguration, "deferred");
  await page.locator("#api-key").fill(fixtureKey);
  await page.getByRole("button", { name: "Load models", exact: true }).click();
  await expect.poll(() => page.evaluate(() => (window as unknown as SetupState).directories.length)).toBe(1);
  await page.locator("#api-key").fill("replacement-synthetic-key");
  await page.evaluate(() => (window as unknown as SetupState).releaseDirectory?.());
  await expect.poll(() => page.evaluate(() => (window as unknown as SetupState).resolvedDirectories)).toBe(1);
  await expect(page.locator("#provider-models option")).toHaveCount(0);
  await expect(page.getByLabel("Model ID", { exact: true })).toHaveValue("qwen3-coder");
  await page.locator("#save").click();
  await expect.poll(() => page.evaluate(() => (window as unknown as SetupState).saves.length)).toBe(1);
  expect(await page.evaluate(() => (window as unknown as SetupState).saves[0])).toEqual({
    provider: "openai-compatible", model: "qwen3-coder", reasoningEffort: "",
    baseUrl: customConfiguration.baseUrl, apiKey: "replacement-synthetic-key",
  });
});

test("keeps the newer directory when an older request returns after the endpoint changes back", async ({ page }) => {
  await openSetup(page, customConfiguration, "deferred");
  await page.locator("#api-key").fill(fixtureKey);
  await page.getByRole("button", { name: "Load models", exact: true }).click();
  await expect.poll(() => page.evaluate(() => (window as unknown as SetupState).directories.length)).toBe(1);
  await page.locator("#base-url").fill("https://other.example.test/v1");
  await page.locator("#base-url").fill(customConfiguration.baseUrl);
  await page.getByRole("button", { name: "Load models", exact: true }).click();
  await expect.poll(() => page.evaluate(() => (window as unknown as SetupState).directories.length)).toBe(2);
  await page.evaluate(() => (window as unknown as SetupState).directoryReleases[1]?.());
  await expect(page.locator("#provider-models option")).toHaveAttribute("value", "gateway/second-request-model");
  await page.evaluate(() => (window as unknown as SetupState).directoryReleases[0]?.());
  await expect.poll(() => page.evaluate(() => (window as unknown as SetupState).resolvedDirectories)).toBe(2);
  await expect(page.locator("#provider-models option")).toHaveCount(1);
  await expect(page.locator("#provider-models option")).toHaveAttribute("value", "gateway/second-request-model");
  await expect(page.getByLabel("Model ID", { exact: true })).toHaveValue("qwen3-coder");
});

test("retains explicit model entry after a model-directory failure", async ({ page }) => {
  await openSetup(page, customConfiguration, "unavailable");
  await showModelSettings(page);
  await page.locator("#api-key").fill(fixtureKey);
  await page.getByRole("button", { name: "Load models", exact: true }).click();
  await expect(page.locator("#model-directory-status")).toContainText("enter a model ID");
  expect(await submitted(page)).toEqual({
    provider: "openai-compatible", model: "qwen3-coder", reasoningEffort: "",
    baseUrl: customConfiguration.baseUrl, apiKey: fixtureKey,
  });
});

test("does not require model-directory support to save an explicit model", async ({ page }) => {
  await openSetup(page, customConfiguration, "absent");
  await expect(page.locator("#load-models")).toBeHidden();
  expect(await submitted(page)).toEqual({
    provider: "openai-compatible", model: "qwen3-coder", reasoningEffort: "",
    baseUrl: customConfiguration.baseUrl, apiKey: fixtureKey,
  });
});
