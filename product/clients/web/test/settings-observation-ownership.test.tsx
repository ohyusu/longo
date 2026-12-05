import type {
  PlatformBridge,
  ProductConfigurationView,
} from "@ohyusu/longo-app-client/platform";
import { supported, unsupported } from "@ohyusu/longo-app-client/platform";
import { act, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { StrictMode } from "react";
import { beforeAll, describe, expect, test, vi } from "vitest";
import { loadProductI18n, ProductI18nProvider } from "@/product/i18n/product-i18n";
import { SettingsDialog } from "@/product/settings/settings-dialog";
import { DEFAULT_PRODUCT_PREFERENCES } from "@/product/state/product-state";

beforeAll(async () => { await loadProductI18n("en-US"); });

const oldConfiguration: ProductConfigurationView = {
  provider: "deepseek",
  model: "deepseek-v4-pro",
  reasoningEffort: "max",
  credentialConfigured: true,
};
const runtimeProfile = {
  available: true, workspaceName: "fixture", workspacePath: "/fixture", repository: true,
  repositoryRoot: "/fixture", branch: "main", dirtyKnown: true, dirty: false,
  provider: "deepseek", model: "deepseek-v4-pro", reasoningEffort: "max",
  defaultModelProfileId: "old-running-profile", modelProfiles: [],
} as const;
const enteredKey = "sk-observation-fixture-only";

describe("Settings configuration observation ownership", () => {
  test.each([false, true])("retires a locale read issued before saving (StrictMode=%s)", async (strict) => {
    const fixture = controlledPlatform();
    const view = mountSettings(fixture.bridge, { strict });
    await editDraft();
    const before = fixture.read.mock.calls.length;
    fixture.holdReads();
    view.changeLanguage("en-US");
    await waitFor(() => expect(fixture.read).toHaveBeenCalledTimes(before + 1));
    fixture.resumeReads();
    await userEvent.click(saveButton());
    await waitFor(() => expect(fixture.save).toHaveBeenCalledOnce());
    await waitFor(() => expect(saveButton().disabled).toBe(false));
    await fixture.releaseHeld();
    expectDraft("High");
    expect(configurationFeedback().textContent).toContain("The configuration was saved securely.");
    expect(fixture.read).toHaveBeenCalledTimes(before + 2);
    expect(fixture.restart).not.toHaveBeenCalled();
  });

  test("defers a locale read requested while a write is pending and observes after settle", async () => {
    const gate = deferred<void>();
    const fixture = controlledPlatform({ writeGate: gate });
    const view = mountSettings(fixture.bridge);
    await editDraft();
    const before = fixture.read.mock.calls.length;
    await userEvent.click(saveButton());
    await waitFor(() => expect(fixture.save).toHaveBeenCalledOnce());
    fixture.holdReads();
    view.changeLanguage("en-US");
    await screen.findByRole("radio", { name: "High" });
    await act(async () => { await Promise.resolve(); });
    const readsDuringWrite = fixture.read.mock.calls.length - before;
    fixture.resumeReads();
    await act(async () => { gate.resolve(); });
    await waitFor(() => expect(saveButton().disabled).toBe(false));
    await fixture.releaseHeld();
    expect(readsDuringWrite).toBe(0);
    expect(fixture.read).toHaveBeenCalledTimes(before + 1);
    expectDraft("High");
    expect(configurationFeedback().textContent).toContain("The configuration was saved securely.");
  });

  test("does not publish an earlier read while a write remains pending", async () => {
    const gate = deferred<void>();
    const fixture = controlledPlatform({ writeGate: gate });
    const view = mountSettings(fixture.bridge);
    await editDraft();
    const before = fixture.read.mock.calls.length;
    fixture.holdReads();
    view.changeLanguage("en-US");
    await waitFor(() => expect(fixture.read).toHaveBeenCalledTimes(before + 1));
    await userEvent.click(saveButton());
    await waitFor(() => expect(fixture.save).toHaveBeenCalledOnce());
    try {
      await fixture.releaseHeld();
      expect(saveButton().disabled).toBe(true);
      expect(configurationFeedback().getAttribute("data-configuration-status")).toBe("progress");
      expect(configurationFeedback().textContent).toContain("Saving securely while the current task keeps running");
    } finally {
      fixture.resumeReads();
      await act(async () => { gate.resolve(); });
    }
  });

  test.each(["reject", "unknown"] as const)(
    "keeps %s feedback and the retry draft across a pending-write language change and refresh",
    async (outcome) => {
      const gate = deferred<void>();
      const fixture = controlledPlatform({ writeGate: gate, outcome });
      const view = mountSettings(fixture.bridge);
      await editDraft();
      const before = fixture.read.mock.calls.length;
      await userEvent.click(saveButton());
      await waitFor(() => expect(fixture.save).toHaveBeenCalledOnce());
      fixture.holdReads();
      view.changeLanguage("en-US");
      await screen.findByRole("radio", { name: "High" });
      fixture.resumeReads();
      await act(async () => { gate.resolve(); });
      await waitFor(() => expect(saveButton().disabled).toBe(false));
      await fixture.releaseHeld();
      expect(fixture.read).toHaveBeenCalledTimes(before + 1);
      expectDraft("High");
      expect((screen.getByLabelText(/Replace API key/u) as HTMLInputElement).value).toBe(enteredKey);
      expect(configurationFeedback().getAttribute("data-configuration-status")).toBe("error");
      expect(configurationFeedback().textContent).toContain(outcome === "reject"
        ? "Secure configuration did not complete. Try again."
        : "The current model configuration could not be confirmed.");
      expect(fixture.restart).not.toHaveBeenCalled();
    },
  );

  test("does not restore a removed credential from an older configuration or connection list", async () => {
    const fixture = controlledPlatform();
    const view = mountSettings(fixture.bridge);
    await screen.findByLabelText(/替换 API 密钥/u);
    const before = fixture.read.mock.calls.length;
    fixture.holdReads();
    view.changeLanguage("en-US");
    await waitFor(() => expect(fixture.read).toHaveBeenCalledTimes(before + 1));
    fixture.resumeReads();
    await userEvent.click(screen.getByRole("button", { name: "Remove key" }));
    const confirmation = screen.getByRole("dialog", { name: /Remove.*key/u });
    await userEvent.click(within(confirmation).getByRole("button", { name: "Remove key" }));
    await waitFor(() => expect(fixture.remove).toHaveBeenCalledOnce());
    await screen.findByLabelText(/New API key/u);
    await fixture.releaseHeld();
    expect(screen.queryByLabelText(/Replace API key/u)).toBeNull();
    expect(screen.getByLabelText(/New API key/u)).toBeTruthy();
    expect(saveButton().disabled).toBe(true);
    expect(configurationFeedback().textContent).toContain("removed");
  });

  test("keeps saved defaults while a settle observation waits despite an older active runtime profile", async () => {
    const fixture = controlledPlatform();
    mountSettings(fixture.bridge);
    await editDraft();
    fixture.holdReads();
    await userEvent.click(saveButton());
    await waitFor(() => expect(fixture.save).toHaveBeenCalledOnce());
    await waitFor(() => expect(saveButton().disabled).toBe(false));
    expectDraft("高");
    expect((screen.getByLabelText(/替换 API 密钥/u) as HTMLInputElement).value).toBe("");
    fixture.resumeReads();
    await fixture.releaseHeld();
    expectDraft("高");
    expect(fixture.restart).not.toHaveBeenCalled();
  });

  test("keeps an unmounted view's held observations outside a newly mounted Settings instance", async () => {
    const retired = controlledPlatform();
    const oldView = mountSettings(retired.bridge);
    await editDraft();
    const before = retired.read.mock.calls.length;
    retired.holdReads();
    oldView.changeLanguage("en-US");
    await waitFor(() => expect(retired.read).toHaveBeenCalledTimes(before + 1));
    oldView.unmount();
    const current = controlledPlatform({ initial: {
      ...oldConfiguration, model: "deepseek-v4-flash", reasoningEffort: "high",
    } });
    mountSettings(current.bridge, { locale: "en-US" });
    await waitFor(() => expectDraft("High"));
    await retired.releaseHeld();
    expectDraft("High");
    expect((screen.getByLabelText(/Replace API key/u) as HTMLInputElement).value).toBe("");
    expect(current.save).not.toHaveBeenCalled();
  });
});

function deferred<T>() {
  let resolve!: (value: T | PromiseLike<T>) => void;
  const promise = new Promise<T>((settle) => { resolve = settle; });
  return { promise, resolve };
}

function controlledPlatform(options: {
  readonly writeGate?: ReturnType<typeof deferred<void>>;
  readonly outcome?: "reject" | "unknown";
  readonly initial?: ProductConfigurationView;
} = {}) {
  let persisted = options.initial ?? oldConfiguration;
  let hold = false;
  const held: Array<() => void> = [];
  // Each invocation captures its actual data now; only delivery is delayed.
  // This models show stdout observed before child-close/IPC completion.
  const observation = <T,>(value: T): Promise<T> => {
    if (!hold) return Promise.resolve(value);
    const result = deferred<T>();
    held.push(() => { result.resolve(value); });
    return result.promise;
  };
  const read = vi.fn(() => observation(supported({ ...persisted })));
  const connections = vi.fn(() => observation(supported([{
    provider: "deepseek" as const, credentialConfigured: persisted.credentialConfigured,
    credentialSource: persisted.credentialConfigured ? "system" as const : "none" as const,
  }])));
  const save = vi.fn(async (input: Parameters<PlatformBridge["saveProductConfiguration"]>[0]) => {
    if (options.writeGate !== undefined) await options.writeGate.promise;
    if (options.outcome === "reject") throw new Error("fixture secure write failed");
    persisted = {
      provider: input.provider, model: input.model, reasoningEffort: input.reasoningEffort,
      credentialConfigured: true,
    };
    // A committed effect with an unknown acknowledgement must not become UI success.
    if (options.outcome === "unknown") return unsupported<ProductConfigurationView>("desktop.productConfigSaveUnknown");
    return supported({ ...persisted });
  });
  const remove = vi.fn(async () => {
    persisted = { ...persisted, credentialConfigured: false };
    return supported(undefined);
  });
  const restart = vi.fn(async () => supported(undefined));
  const bridge: PlatformBridge = {
    host: "desktop",
    selectWorkspace: async () => supported(null),
    listRecentWorkspaces: async () => supported([]),
    openWorkspace: async (path) => supported(path),
    revealWorkspace: async () => supported(undefined),
    revealFile: async () => supported(undefined),
    openInExternalEditor: async () => supported(undefined),
    openExternalUrl: async () => supported(undefined),
    showNotification: async () => supported(undefined),
    setWindowTitle: async () => supported(undefined),
    setProductLocale: async () => supported(undefined),
    onMenuCommand: () => () => undefined,
    onNotificationActivated: () => () => undefined,
    onWorkspaceTransition: () => () => undefined,
    setBadge: async () => supported(undefined),
    getPlatform: async () => supported("darwin"),
    getAppVersion: async () => supported("fixture"),
    checkUpdate: async () => supported({ available: false, version: "fixture" }),
    restartProduct: restart,
    restartToUpdate: async () => supported(undefined),
    getProductConfiguration: read,
    listProductProviderConnections: connections,
    listProductProviderModels: async (input) => supported({
      provider: input.provider, models: ["deepseek-v4-pro", "deepseek-v4-flash"],
      source: "builtin", fetchedAt: "", stale: false, warning: "",
    }),
    checkProductConfiguration: async (input) => supported({
      provider: input.provider, model: input.model, status: "READY", checkedAt: "2026-11-19T00:00:00Z",
    }),
    saveProductConfiguration: save,
    removeProductCredential: remove,
  };
  return {
    bridge, read, connections, save, remove, restart,
    holdReads() { hold = true; },
    resumeReads() { hold = false; },
    async releaseHeld() {
      await act(async () => {
        for (const publish of held.splice(0)) publish();
        await Promise.resolve();
      });
    },
  };
}

function mountSettings(bridge: PlatformBridge, options: { readonly strict?: boolean; readonly locale?: "zh-CN" | "en-US" } = {}) {
  const props = {
    platform: bridge, open: true, onOpenChange: vi.fn(), onPreferencesChange: vi.fn(),
    runtimeProfile, configurationRestartBlocked: true, sessionId: "running-session",
    listApprovalGrants: vi.fn(async () => []), revokeApprovalGrant: vi.fn(async () => false),
  } as const;
  const tree = (locale: "zh-CN" | "en-US") => {
    const settings = <ProductI18nProvider locale={locale}>
      <SettingsDialog {...props} preferences={{ ...DEFAULT_PRODUCT_PREFERENCES, locale }} />
    </ProductI18nProvider>;
    return options.strict ? <StrictMode>{settings}</StrictMode> : settings;
  };
  const view = render(tree(options.locale ?? "zh-CN"));
  return { unmount: view.unmount, changeLanguage(locale: "zh-CN" | "en-US") { view.rerender(tree(locale)); } };
}

async function editDraft() {
  await waitFor(() => expect((screen.getByRole("radio", { name: /DeepSeek V4 Pro/u }) as HTMLInputElement).checked).toBe(true));
  await userEvent.click(screen.getByRole("radio", { name: /DeepSeek V4 Flash/u }));
  await userEvent.click(screen.getByRole("radio", { name: "高" }));
  await userEvent.type(screen.getByLabelText(/替换 API 密钥/u), enteredKey);
}

function saveButton() {
  return screen.getByRole("button", { name: /^Save|^保存/u }) as HTMLButtonElement;
}

function expectDraft(effort: "高" | "High") {
  expect((screen.getByRole("radio", { name: /DeepSeek V4 Flash/u }) as HTMLInputElement).checked).toBe(true);
  expect((screen.getByRole("radio", { name: effort }) as HTMLInputElement).checked).toBe(true);
}

function configurationFeedback() {
  const feedback = screen.getAllByRole("status").find((node) => node.hasAttribute("data-configuration-status"));
  if (feedback === undefined) throw new Error("Configuration status is missing");
  return feedback;
}
