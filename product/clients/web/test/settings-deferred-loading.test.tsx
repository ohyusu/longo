import type { PlatformBridge } from "@ohyusu/longo-app-client/platform";
import { supported } from "@ohyusu/longo-app-client/platform";
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import type { ComponentType, ReactNode } from "react";
import { afterEach, expect, test, vi } from "vitest";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { productMessagesZh } from "@/product/i18n/product-messages-zh";
import { settingsSurfaceMessagesZh } from "@/product/i18n/settings-surface-messages-zh";
import { SettingsDialog } from "@/product/settings/settings-dialog";
import SettingsAppearanceSection from "@/product/settings/settings-appearance-section";
import { SettingsAccessSection } from "@/product/settings/settings-access-section";
import { SettingsUpdateSection } from "@/product/settings/settings-update-section";
import { DEFAULT_PRODUCT_PREFERENCES } from "@/product/state/product-state";

const faults = vi.hoisted(() => ({
  identities: new Map<unknown, string>(),
  unavailable: new Set<string>(),
  attempts: new Map<string, number>(),
}));

// Reject the real module loader's promise without replacing SettingsDialog,
// its business bodies, or the shared loader. Browser network/cache recovery
// is outside this test's scope.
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
afterEach(() => cleanup());

test("recovers the three settings modules without losing drafts or replaying grant and update actions", async () => {
  for (const [component, name] of [
    [SettingsAppearanceSection, "appearance"],
    [SettingsAccessSection, "access"],
    [SettingsUpdateSection, "updates"],
  ] as const) {
    faults.identities.set(component, name);
    faults.unavailable.add(name);
  }
  const host = platform();
  const saveProductConfiguration = vi.fn(host.saveProductConfiguration);
  const removeProductCredential = vi.fn(host.removeProductCredential);
  const checkProductConfiguration = vi.fn(host.checkProductConfiguration);
  const restartProduct = vi.fn(host.restartProduct);
  const restartToUpdate = vi.fn(host.restartToUpdate);
  const checkUpdate = vi.fn(async () => supported({ available: true, version: "0.1.1" }));
  const bridge: PlatformBridge = {
    ...host, saveProductConfiguration, removeProductCredential, checkProductConfiguration,
    restartProduct, restartToUpdate, checkUpdate,
  };
  const listApprovalGrants = vi.fn(async (_sessionId: string) => [{
    scopeId: `grant_${"a".repeat(32)}`, kind: "EXACT_CALL" as const,
    label: "run_command · exact arguments", actor: "local-user",
    grantedAt: "2026-11-18T00:00:00Z", lifetime: "PROJECT" as const,
  }]).mockRejectedValueOnce(new Error("Grant query unavailable"));
  const revokeApprovalGrant = vi.fn(async () => false);
  const onPreferencesChange = vi.fn();
  const props = {
    platform: bridge, open: true, onOpenChange: vi.fn(),
    preferences: DEFAULT_PRODUCT_PREFERENCES, onPreferencesChange,
    runtimeProfile, sessionId: "session-one", listApprovalGrants, revokeApprovalGrant,
  };
  const surface = (blocked: boolean) => (
    <ProductI18nProvider locale="zh-CN">
      <SettingsDialog {...props} configurationRestartBlocked={blocked} />
    </ProductI18nProvider>
  );
  const view = render(surface(true));
  const keyInput = await screen.findByLabelText(/替换 API 密钥/u) as HTMLInputElement;
  fireEvent.change(keyInput, { target: { value: "test-unsaved-key" } });
  await waitFor(() => expect(listApprovalGrants).toHaveBeenCalledTimes(1));
  expect(faults.attempts.size).toBe(0);

  await userEvent.click(screen.getByRole("button", { name: settingsSurfaceMessagesZh["settings.appearance"] }));
  const appearanceRetry = await screen.findByRole("button", {
    name: retryLabel(settingsSurfaceMessagesZh["settings.appearance"]),
  });
  expect(screen.getByRole("navigation", { name: productMessagesZh["settings.sections"] })).toBeTruthy();
  expect(document.body.contains(keyInput)).toBe(true);
  expect(keyInput.value).toBe("test-unsaved-key");
  expect(onPreferencesChange).not.toHaveBeenCalled();
  faults.unavailable.delete("appearance");
  await userEvent.click(appearanceRetry);
  const theme = DEFAULT_PRODUCT_PREFERENCES.theme === "DARK" ? "LIGHT" : "DARK";
  const themeChoice = await screen.findByRole("radio", {
    name: settingsSurfaceMessagesZh[theme === "DARK" ? "settings.dark" : "settings.light"],
  });
  expect(onPreferencesChange).not.toHaveBeenCalled();
  await userEvent.click(themeChoice);
  expect(onPreferencesChange).toHaveBeenCalledOnce();
  expect(onPreferencesChange).toHaveBeenLastCalledWith({ ...DEFAULT_PRODUCT_PREFERENCES, theme });
  await userEvent.click(screen.getByRole("button", { name: productMessagesZh["settings.provider"] }));
  expect(screen.getByLabelText(/替换 API 密钥/u)).toBe(keyInput);
  expect(keyInput.value).toBe("test-unsaved-key");

  await userEvent.click(screen.getByRole("button", { name: productMessagesZh["settings.grants"] }));
  const accessRetry = await screen.findByRole("button", { name: retryLabel(productMessagesZh["settings.grants"]) });
  expect(listApprovalGrants).toHaveBeenCalledTimes(1);
  expect(revokeApprovalGrant).not.toHaveBeenCalled();
  faults.unavailable.delete("access");
  await userEvent.click(accessRetry);
  const queryRetry = await screen.findByRole("button", { name: settingsSurfaceMessagesZh["settings.grantsRetry"] });
  // The module retry above must not dispatch the business onRetry prop.
  expect(listApprovalGrants).toHaveBeenCalledTimes(1);
  expect(revokeApprovalGrant).not.toHaveBeenCalled();
  await userEvent.click(queryRetry);
  await screen.findByRole("button", { name: productMessagesZh["settings.revoke"] });
  expect(listApprovalGrants).toHaveBeenCalledTimes(2);
  expect(listApprovalGrants).toHaveBeenLastCalledWith("session-one");
  expect(revokeApprovalGrant).not.toHaveBeenCalled();

  await userEvent.click(screen.getByRole("button", { name: settingsSurfaceMessagesZh["settings.updates"] }));
  const updateRetry = await screen.findByRole("button", { name: retryLabel(settingsSurfaceMessagesZh["settings.updates"]) });
  expect(checkUpdate).not.toHaveBeenCalled();
  expect(restartToUpdate).not.toHaveBeenCalled();
  faults.unavailable.delete("updates");
  await userEvent.click(updateRetry);
  const check = await screen.findByRole("button", { name: productMessagesZh["settings.updateCheck"] });
  expect(checkUpdate).not.toHaveBeenCalled();
  expect(restartToUpdate).not.toHaveBeenCalled();
  const updateBody = screen.getByRole("region", { name: settingsSurfaceMessagesZh["settings.updates"] });
  await userEvent.click(check);
  const install = await screen.findByRole("button", { name: settingsSurfaceMessagesZh["settings.updateInstall"] }) as HTMLButtonElement;
  expect(install.disabled).toBe(true);
  expect(checkUpdate).toHaveBeenCalledOnce();
  expect(restartToUpdate).not.toHaveBeenCalled();
  view.rerender(surface(false));
  expect(screen.getByRole("region", { name: settingsSurfaceMessagesZh["settings.updates"] })).toBe(updateBody);
  expect(install.disabled).toBe(false);
  await userEvent.click(install);
  expect(restartToUpdate).not.toHaveBeenCalled();
  const confirmation = screen.getByRole("dialog", { name: settingsSurfaceMessagesZh["settings.updateConfirmTitle"] });
  await userEvent.click(within(confirmation).getByRole("button", { name: settingsSurfaceMessagesZh["settings.updateInstall"] }));
  await waitFor(() => expect(restartToUpdate).toHaveBeenCalledOnce());

  expect([...faults.attempts.entries()]).toEqual([["appearance", 2], ["access", 2], ["updates", 2]]);
  expect(listApprovalGrants).toHaveBeenCalledTimes(2);
  expect(revokeApprovalGrant).not.toHaveBeenCalled();
  expect(onPreferencesChange).toHaveBeenCalledOnce();
  expect(saveProductConfiguration).not.toHaveBeenCalled();
  expect(removeProductCredential).not.toHaveBeenCalled();
  expect(checkProductConfiguration).not.toHaveBeenCalled();
  expect(restartProduct).not.toHaveBeenCalled();
});

function retryLabel(label: string) {
  return productMessagesZh["deferredFeature.retryLabel"].replace("{feature}", label);
}

const runtimeProfile = {
  available: true,
  workspaceName: "longo",
  workspacePath: "/workspace",
  repository: true,
  repositoryRoot: "/workspace",
  branch: "main",
  dirtyKnown: true,
  dirty: false,
  provider: "deepseek",
  model: "deepseek-v4-flash",
  reasoningEffort: "high",
  defaultModelProfileId: "profile-flash",
  modelProfiles: [
    modelProfile("profile-flash", "deepseek-v4-flash", "0.44", "0.014", "1.32"),
    modelProfile("profile-pro", "deepseek-v4-pro", "1.32", "0.044", "3.96"),
  ],
} as const;

function platform(): PlatformBridge {
  return {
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
    getAppVersion: async () => supported("0.1.0"),
    checkUpdate: async () => supported({ available: false, version: "0.1.0" }),
    restartProduct: async () => supported(undefined),
    restartToUpdate: async () => supported(undefined),
    getProductConfiguration: async () => supported({
      provider: "deepseek",
      model: "deepseek-v4-flash",
      reasoningEffort: "high",
      credentialConfigured: true,
    }),
    listProductProviderConnections: async () => supported([{
      provider: "deepseek",
      credentialConfigured: true,
      credentialSource: "system",
    }]),
    listProductProviderModels: async (input) => supported({
      provider: input.provider,
      models: input.provider === "openai" ? ["gpt-5.6-terra", "gpt-5.6-sol", "gpt-5.6-luna"]
        : input.provider === "zhipu" ? ["glm-5.2", "glm-4.7-flash"]
          : ["deepseek-v4-pro", "deepseek-v4-flash"],
      source: "builtin",
      fetchedAt: "",
      stale: false,
      warning: "",
    }),
    checkProductConfiguration: async (input) => supported({
      provider: input.provider,
      model: input.model,
      status: "READY",
      checkedAt: "2026-08-30T04:00:00Z",
    }),
    saveProductConfiguration: async (input) => supported({
      provider: input.provider,
      model: input.model,
      reasoningEffort: input.reasoningEffort,
      credentialConfigured: true,
    }),
    removeProductCredential: async () => supported(undefined),
  };
}

function modelProfile(profileId: string, model: string, input: string, cacheRead: string, output: string) {
  return {
    profileId,
    provider: "deepseek",
    model,
    reasoningEffort: "high",
    maxOutputTokens: 131_072,
    capabilities: {
      contextWindowTokens: 1_000_000,
      contextWindowMode: "SHARED" as const,
      promptCacheMode: "AUTOMATIC_PREFIX" as const,
      inputModalities: ["TEXT"] as const,
    },
    pricing: {
      available: true,
      currency: "USD",
      inputPerMillion: input,
      cacheReadPerMillion: cacheRead,
      cacheWritePerMillion: input,
      outputPerMillion: output,
      catalogRevision: "deepseek-official-usd-2026-08-17-peak-offpeak",
      source: "https://api-docs.deepseek.com/quick_start/pricing/",
      rateMode: "SCHEDULED_MAXIMUM" as const,
    },
  };
}
