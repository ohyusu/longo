import type { PlatformBridge } from "@ohyusu/longo-app-client/platform";
import { supported, unsupported } from "@ohyusu/longo-app-client/platform";
import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, test, vi } from "vitest";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { SettingsDialog } from "@/product/settings/settings-dialog";
import { DEFAULT_PRODUCT_PREFERENCES } from "@/product/state/product-state";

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

describe("SettingsDialog approval grant management", () => {
  test("preserves saved configuration when Java refuses an idle restart", async () => {
    const bridge = platform();
    const save = vi.fn(bridge.saveProductConfiguration);
    const restart = vi.fn(async () => unsupported<void>("desktop.productRestartBusy"));
    render(<SettingsDialog platform={{ ...bridge, saveProductConfiguration: save, restartProduct: restart }}
      open onOpenChange={vi.fn()} preferences={DEFAULT_PRODUCT_PREFERENCES} onPreferencesChange={vi.fn()}
      runtimeProfile={runtimeProfile} sessionId="" listApprovalGrants={vi.fn(async () => [])}
      revokeApprovalGrant={vi.fn(async () => false)} />);
    await screen.findByLabelText(/替换 API 密钥/u);
    await userEvent.click(screen.getByRole("button", { name: "保存并重连" }));
    await waitFor(() => expect(restart).toHaveBeenCalledOnce());
    expect(save).toHaveBeenCalledOnce();
    expect(await screen.findByText(/配置已安全保存。当前任务继续使用原配置/u)).toBeTruthy();
  });

  test.each(["check", "catalog", "save", "remove", "probe"] as const)("does not continue a closed settings %s operation after reopening", async (stage) => {
    const bridge = platform();
    let release!: () => void;
    const pending = new Promise<void>((resolve) => { release = resolve; });
    const checkProductConfiguration = vi.fn(async (input: Parameters<PlatformBridge["checkProductConfiguration"]>[0]) => {
      if (stage === "check" || stage === "probe") await pending;
      return bridge.checkProductConfiguration(input);
    });
    const saveProductConfiguration = vi.fn(async (input: Parameters<PlatformBridge["saveProductConfiguration"]>[0]) => {
      if (stage === "save") await pending;
      return bridge.saveProductConfiguration(input);
    });
    const listProductProviderModels = vi.fn(async (input: Parameters<PlatformBridge["listProductProviderModels"]>[0]) => {
      if (stage === "catalog" && input.forceRefresh) await pending;
      return bridge.listProductProviderModels(input);
    });
    const getProductConfiguration = vi.fn(bridge.getProductConfiguration);
    const removeProductCredential = vi.fn(async () => { await pending; return supported(undefined); });
    const restartProduct = vi.fn(bridge.restartProduct);
    const props = {
      platform: { ...bridge, checkProductConfiguration, listProductProviderModels,
        getProductConfiguration, saveProductConfiguration, removeProductCredential, restartProduct },
      onOpenChange: vi.fn(), preferences: DEFAULT_PRODUCT_PREFERENCES, onPreferencesChange: vi.fn(),
      runtimeProfile, sessionId: "", listApprovalGrants: vi.fn(async () => []),
      revokeApprovalGrant: vi.fn(async () => false),
    };
    const view = render(<SettingsDialog {...props} open />);
    await screen.findByLabelText(/替换 API 密钥/u);
    if (stage === "remove") {
      await userEvent.click(screen.getByRole("button", { name: "移除密钥" }));
      const confirmation = screen.getByRole("dialog", { name: "移除当前模型服务的密钥？" });
      await userEvent.click(within(confirmation).getByRole("button", { name: "移除密钥" }));
      await waitFor(() => expect(removeProductCredential).toHaveBeenCalledOnce());
    } else if (stage === "probe") {
      await userEvent.click(screen.getByRole("button", { name: "检查连接" }));
    } else {
      await userEvent.click(screen.getByRole("button", { name: "保存并重连" }));
    }
    if (stage === "catalog") {
      await waitFor(() => expect(listProductProviderModels.mock.calls.some(([input]) => input.forceRefresh)).toBe(true));
    } else if (stage !== "remove") {
      await waitFor(() => expect(stage === "check" || stage === "probe" ? checkProductConfiguration : saveProductConfiguration)
        .toHaveBeenCalledOnce());
    }
    const readsBeforeReopen = getProductConfiguration.mock.calls.length;
    view.rerender(<SettingsDialog {...props} open={false} />);
    view.rerender(<SettingsDialog {...props} open />);
    const writeDispatched = stage === "save" || stage === "remove";
    await waitFor(() => expect((screen.getByRole("button", { name: "保存并重连" }) as HTMLButtonElement).disabled)
      .toBe(writeDispatched));
    if (writeDispatched) expect(getProductConfiguration).toHaveBeenCalledTimes(readsBeforeReopen);
    await act(async () => { release(); await pending; });
    await waitFor(() => expect((screen.getByRole("button", { name: "保存并重连" }) as HTMLButtonElement).disabled).toBe(false));
    expect(saveProductConfiguration).toHaveBeenCalledTimes(stage === "save" ? 1 : 0);
    expect(restartProduct).not.toHaveBeenCalled();
    await waitFor(() => expect(getProductConfiguration).toHaveBeenCalledTimes(readsBeforeReopen + 1));
    if (stage === "probe") expect(screen.getByText("尚未检查")).toBeTruthy();
  });

  test("dismisses credential removal confirmation when settings close", async () => {
    const props = {
      platform: platform(), onOpenChange: vi.fn(), preferences: DEFAULT_PRODUCT_PREFERENCES,
      onPreferencesChange: vi.fn(), runtimeProfile, sessionId: "", listApprovalGrants: vi.fn(async () => []),
      revokeApprovalGrant: vi.fn(async () => false),
    };
    const view = render(<SettingsDialog {...props} open />);
    await userEvent.click(await screen.findByRole("button", { name: "移除密钥" }));
    expect(screen.getByRole("dialog", { name: "移除当前模型服务的密钥？" })).toBeTruthy();
    view.rerender(<SettingsDialog {...props} open={false} />);
    await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
  });

  test.each([false, true])("preserves deferred restart when activity changes from %s during validation", async (initiallyBlocked) => {
    const bridge = platform();
    let release!: () => void;
    const pending = new Promise<void>((resolve) => { release = resolve; });
    const checkProductConfiguration = vi.fn(async (input: Parameters<PlatformBridge["checkProductConfiguration"]>[0]) => {
      await pending;
      return bridge.checkProductConfiguration(input);
    });
    const saveProductConfiguration = vi.fn(bridge.saveProductConfiguration);
    const restartProduct = vi.fn(bridge.restartProduct);
    const props = {
      platform: { ...bridge, checkProductConfiguration, saveProductConfiguration, restartProduct },
      onOpenChange: vi.fn(), preferences: DEFAULT_PRODUCT_PREFERENCES, onPreferencesChange: vi.fn(),
      runtimeProfile, sessionId: "", listApprovalGrants: vi.fn(async () => []),
      revokeApprovalGrant: vi.fn(async () => false),
    };
    const view = render(<SettingsDialog {...props} open configurationRestartBlocked={initiallyBlocked} />);
    await screen.findByLabelText(/替换 API 密钥/u);
    await userEvent.click(screen.getByRole("button", { name: initiallyBlocked ? "保存，重启后生效" : "保存并重连" }));
    await waitFor(() => expect(checkProductConfiguration).toHaveBeenCalledOnce());
    view.rerender(<SettingsDialog {...props} open configurationRestartBlocked={!initiallyBlocked} />);
    await act(async () => { release(); await pending; });
    await waitFor(() => expect(saveProductConfiguration).toHaveBeenCalledOnce());
    await waitFor(() => expect((screen.getByRole("button", { name: initiallyBlocked ? "保存并重连" : "保存，重启后生效" }) as HTMLButtonElement).disabled).toBe(false));
    expect(restartProduct).not.toHaveBeenCalled();
  });

  test("distinguishes the immutable current task profile from defaults for new tasks", async () => {
    const bridge = platform();
    render(
      <SettingsDialog
        platform={{
          ...bridge,
          getProductConfiguration: async () => supported({
            provider: "deepseek",
            model: "deepseek-v4-pro",
            reasoningEffort: "max",
            credentialConfigured: true,
          }),
        }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={{
          ...runtimeProfile,
          model: "deepseek-v4-pro",
          reasoningEffort: "max",
        }}
        activeSessionProfile={{
          provider: "deepseek",
          model: "deepseek-v4-flash",
          reasoningEffort: "high",
        }}
        sessionId="session_existing"
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    const current = document.querySelector("[data-current-task-profile]");
    expect(current?.textContent).toContain("当前任务");
    expect(current?.textContent).toContain("DeepSeek · DeepSeek V4 Flash · 高");
    expect(current?.textContent).toContain("输入区切换的模型将在该任务下一次运行生效");
    expect(screen.getByText("新任务默认模型")).toBeTruthy();
    const defaultModel = await screen.findByRole("radio", { name: /DeepSeek V4 Pro/u }) as HTMLInputElement;
    expect(defaultModel.checked).toBe(true);
  });

  test("lets Desktop users disable privacy-preserving background notifications", async () => {
    const onPreferencesChange = vi.fn();
    render(
      <SettingsDialog
        platform={platform()}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={onPreferencesChange}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "外观" }));
    // Appearance is split into a module loaded by this interaction.
    await act(async () => { await vi.dynamicImportSettled(); });
    const toggle = await screen.findByRole("checkbox", { name: /后台状态提醒/u });
    expect((toggle as HTMLInputElement).checked).toBe(true);
    await userEvent.click(toggle);
    expect(onPreferencesChange).toHaveBeenCalledWith({
      ...DEFAULT_PRODUCT_PREFERENCES,
      notifyWhenUnfocused: false,
    });
    expect(screen.getByText(/通知不会显示命令、文件名或任务内容/u)).toBeTruthy();
  });

  test("states the exact credential owner for Desktop and Browser hosts", async () => {
    const desktop = platform();
    const common = {
      open: true,
      onOpenChange: vi.fn(),
      preferences: DEFAULT_PRODUCT_PREFERENCES,
      onPreferencesChange: vi.fn(),
      runtimeProfile,
      sessionId: "",
      listApprovalGrants: vi.fn(async () => []),
      revokeApprovalGrant: vi.fn(async () => false),
    } as const;
    const view = render(<SettingsDialog platform={desktop} {...common} />);
    expect(screen.getByText("正式安装包使用系统凭据库，本地目录构建使用用户私有文件。", { exact: false }))
      .toBeTruthy();

    view.unmount();
    render(<SettingsDialog platform={{ ...desktop, host: "browser" }} {...common} />);
    expect(screen.getByText("浏览器不会读取或保存 API 密钥。", { exact: false }))
      .toBeTruthy();
    expect(screen.queryByText("正式安装包使用系统凭据库，本地目录构建使用用户私有文件。", { exact: false }))
      .toBeNull();
  });

  test("opens the existing Desktop update surface directly for a native menu intent", async () => {
    render(
      <SettingsDialog
        platform={platform()}
        open
        initialSection="updates"
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    expect(await screen.findByRole("heading", { name: "应用更新" })).toBeTruthy();
    expect(screen.getByRole("button", { name: "检查更新" })).toBeTruthy();
    expect(screen.getByRole("button", { name: "应用更新" }).getAttribute("aria-current"))
      .toBe("page");
    expect(screen.getByRole("button", { name: "模型与凭据" }).getAttribute("aria-current"))
      .toBeNull();
  });

  test("opens credential recovery on the exact Provider that failed", async () => {
    render(
      <SettingsDialog
        platform={platform()}
        open
        initialSection="model"
        initialProvider="openai"
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId="session_failed"
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    const openAi = await screen.findByRole("radio", { name: "OpenAI" }) as HTMLInputElement;
    expect(openAi.checked).toBe(true);
    expect((screen.getByRole("radio", { name: /^DeepSeek/u }) as HTMLInputElement).checked).toBe(false);
    expect(screen.getByRole("status").textContent).toContain("OpenAI");
  });

  test("switches an already-open Settings surface when a new section intent arrives", async () => {
    const props = {
      platform: platform(),
      open: true,
      onOpenChange: vi.fn(),
      preferences: DEFAULT_PRODUCT_PREFERENCES,
      onPreferencesChange: vi.fn(),
      runtimeProfile,
      sessionId: "",
      listApprovalGrants: vi.fn(async () => []),
      revokeApprovalGrant: vi.fn(async () => false),
    } as const;
    const view = render(<SettingsDialog {...props} initialSection="model" />);

    expect(screen.getByRole("button", { name: "模型与凭据" }).getAttribute("aria-current"))
      .toBe("page");

    view.rerender(<SettingsDialog {...props} initialSection="updates" />);

    expect(await screen.findByRole("heading", { name: "应用更新" })).toBeTruthy();
    expect(screen.getByRole("button", { name: "检查更新" })).toBeTruthy();
    expect(screen.getByRole("button", { name: "应用更新" }).getAttribute("aria-current"))
      .toBe("page");
  });

  test("uses product-owned appearance controls instead of browser-native form chrome", async () => {
    const onPreferencesChange = vi.fn();
    render(
      <SettingsDialog
        platform={platform()}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={onPreferencesChange}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "外观" }));
    const theme = await screen.findByRole("group", { name: "主题" });
    const language = await screen.findByRole("group", { name: "语言" });
    const transcript = await screen.findByRole("group", { name: "对话显示" });
    expect(within(theme).queryByRole("combobox")).toBeNull();
    expect(within(language).queryByRole("combobox")).toBeNull();
    expect(within(transcript).queryByRole("combobox")).toBeNull();
    expect(screen.getByText("只改变显示方式，不会删除或修改执行记录。", { exact: false })).toBeTruthy();

    await userEvent.click(within(theme).getByRole("radio", { name: "深色" }));
    expect(onPreferencesChange).toHaveBeenCalledWith({
      ...DEFAULT_PRODUCT_PREFERENCES,
      theme: "DARK",
    });
    await userEvent.click(within(language).getByRole("radio", { name: "English" }));
    expect(onPreferencesChange).toHaveBeenCalledWith({
      ...DEFAULT_PRODUCT_PREFERENCES,
      locale: "en-US",
    });
    await userEvent.click(within(transcript).getByRole("radio", { name: /摘要/u }));
    expect(onPreferencesChange).toHaveBeenCalledWith({
      ...DEFAULT_PRODUCT_PREFERENCES,
      transcriptMode: "SUMMARY",
    });

    const tasksWidth = screen.getByRole("slider", { name: /任务栏宽度/u });
    expect(tasksWidth.classList.contains("product-range")).toBe(true);
    expect(tasksWidth.getAttribute("min")).toBe("280");
    fireEvent.change(tasksWidth, { target: { value: "320" } });
    expect(onPreferencesChange).toHaveBeenCalledWith({
      ...DEFAULT_PRODUCT_PREFERENCES,
      sessionWidth: 320,
    });
  });

  test("preserves an unsaved secure configuration draft when the product language changes", async () => {
    const bridge = platform();
    const configuredBridge = {
      ...bridge,
      getProductConfiguration: vi.fn(async () => supported({
        provider: "deepseek" as const,
        model: "deepseek-v4-pro" as const,
        reasoningEffort: "max" as const,
        credentialConfigured: true,
      })),
    };
    const props = {
      platform: configuredBridge,
      open: true,
      onOpenChange: vi.fn(),
      onPreferencesChange: vi.fn(),
      runtimeProfile,
      sessionId: "",
      listApprovalGrants: vi.fn(async () => []),
      revokeApprovalGrant: vi.fn(async () => false),
    } as const;
    const view = render(
      <ProductI18nProvider locale="zh-CN">
        <SettingsDialog {...props} preferences={DEFAULT_PRODUCT_PREFERENCES} />
      </ProductI18nProvider>,
    );

    await waitFor(() => expect((screen.getByRole("radio", { name: /DeepSeek V4 Pro/u }) as HTMLInputElement).checked)
      .toBe(true));
    await userEvent.click(screen.getByRole("radio", { name: /DeepSeek V4 Flash/u }));
    await userEvent.click(screen.getByRole("radio", { name: "高" }));
    await userEvent.type(screen.getByLabelText(/替换 API 密钥/u), "sk-unsaved-local-draft");

    view.rerender(
      <ProductI18nProvider locale="en-US">
        <SettingsDialog
          {...props}
          preferences={{ ...DEFAULT_PRODUCT_PREFERENCES, locale: "en-US" }}
        />
      </ProductI18nProvider>,
    );

    await waitFor(() => expect(configuredBridge.getProductConfiguration).toHaveBeenCalledTimes(2));
    expect((screen.getByLabelText(/Replace API key/u) as HTMLInputElement).value)
      .toBe("sk-unsaved-local-draft");
    expect((screen.getByRole("radio", { name: /DeepSeek V4 Flash/u }) as HTMLInputElement).checked)
      .toBe(true);
    expect((screen.getByRole("radio", { name: "High" }) as HTMLInputElement).checked).toBe(true);
  });

  test("keeps a new credential available for retry when secure configuration saving fails", async () => {
    const bridge = platform();
    const saveProductConfiguration = vi.fn(async () => {
      throw new Error("secure store is temporarily unavailable");
    });
    render(
      <SettingsDialog
        platform={{
          ...bridge,
          getProductConfiguration: async () => supported(null),
          listProductProviderConnections: async () => supported([]),
          saveProductConfiguration,
        }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    const key = await screen.findByLabelText(/新 API 密钥/u) as HTMLInputElement;
    await userEvent.type(key, "sk-retry-without-retyping");
    await userEvent.click(screen.getByRole("button", { name: "保存并重连" }));

    await waitFor(() => expect(saveProductConfiguration).toHaveBeenCalledOnce());
    expect(await screen.findByText("安全配置未完成，请重试。")).toBeTruthy();
    expect(key.value).toBe("sk-retry-without-retyping");
    expect((screen.getByRole("button", { name: "保存并重连" }) as HTMLButtonElement).disabled)
      .toBe(false);
  });

  test("keeps an unread grant list unknown and retries only the original query", async () => {
    const listApprovalGrants = vi.fn()
      .mockRejectedValueOnce(new Error("Grant list unavailable"))
      .mockResolvedValueOnce([]);
    const revokeApprovalGrant = vi.fn(async () => true);
    render(<SettingsDialog platform={platform()} open onOpenChange={vi.fn()}
      preferences={DEFAULT_PRODUCT_PREFERENCES} onPreferencesChange={vi.fn()}
      runtimeProfile={runtimeProfile} sessionId="session_settings"
      listApprovalGrants={listApprovalGrants} revokeApprovalGrant={revokeApprovalGrant} />);

    await userEvent.click(screen.getByRole("button", { name: "复用授权" }));
    expect(await screen.findByText("当前授权未能读取；不会把未知状态显示为空授权。")).toBeTruthy();
    expect(screen.queryByText("没有生效的复用授权")).toBeNull();
    expect(screen.queryByText("正在核对授权…")).toBeNull();
    await userEvent.click(screen.getByRole("button", { name: "重新读取授权" }));
    expect(await screen.findByText("没有生效的复用授权")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "重新读取授权" })).toBeNull();
    expect(listApprovalGrants).toHaveBeenCalledTimes(2);
    expect(listApprovalGrants).toHaveBeenNthCalledWith(2, "session_settings");
    expect(revokeApprovalGrant).not.toHaveBeenCalled();
  });

  test.each([true, false])("keeps a confirmed revoke=%s separate from a failed follow-up read", async (revoked) => {
    let rejectRefresh: ((cause: Error) => void) | undefined;
    const listApprovalGrants = vi.fn()
      .mockResolvedValueOnce([settingsGrant()])
      .mockImplementationOnce(() => new Promise((_, reject) => { rejectRefresh = reject; }))
      .mockResolvedValueOnce([]);
    const revokeApprovalGrant = vi.fn(async () => revoked);
    render(<SettingsDialog platform={platform()} open onOpenChange={vi.fn()}
      preferences={DEFAULT_PRODUCT_PREFERENCES} onPreferencesChange={vi.fn()}
      runtimeProfile={runtimeProfile} sessionId="session_settings"
      listApprovalGrants={listApprovalGrants} revokeApprovalGrant={revokeApprovalGrant} />);
    try {
      await userEvent.click(screen.getByRole("button", { name: "复用授权" }));
      await userEvent.click(await screen.findByRole("button", { name: "撤销" }));
      await waitFor(() => expect(rejectRefresh).toBeDefined());
      expect((screen.getByRole("button", { name: "撤销中" }) as HTMLButtonElement).disabled).toBe(true);
      expect(screen.queryByRole("button", { name: "重新读取授权" })).toBeNull();
      await act(async () => rejectRefresh!(new Error("Grant refresh unavailable")));

      expect(await screen.findByText("撤销请求已处理，但当前授权列表未能读取。请重新读取以核对剩余授权。")).toBeTruthy();
      expect(screen.queryByText("没有生效的复用授权")).toBeNull();
      expect(screen.queryByText(/未能确认撤销结果/u)).toBeNull();
      expect(screen.queryByText(settingsGrant().scopeId)).toBeNull();
      await userEvent.click(screen.getByRole("button", { name: "重新读取授权" }));
      expect(await screen.findByText("没有生效的复用授权")).toBeTruthy();
      expect(listApprovalGrants).toHaveBeenCalledTimes(3);
      expect(revokeApprovalGrant).toHaveBeenCalledExactlyOnceWith("session_settings", settingsGrant().scopeId);
    } finally {
      await act(async () => rejectRefresh?.(new Error("Fixture settled")));
    }
  });

  test("queries current grants after an unconfirmed revoke without replaying that command", async () => {
    const listApprovalGrants = vi.fn(async () => [settingsGrant()]);
    const revokeApprovalGrant = vi.fn(async () => { throw new Error("Revoke receipt unavailable"); });
    render(<SettingsDialog platform={platform()} open onOpenChange={vi.fn()}
      preferences={DEFAULT_PRODUCT_PREFERENCES} onPreferencesChange={vi.fn()}
      runtimeProfile={runtimeProfile} sessionId="session_settings"
      listApprovalGrants={listApprovalGrants} revokeApprovalGrant={revokeApprovalGrant} />);

    await userEvent.click(screen.getByRole("button", { name: "复用授权" }));
    await userEvent.click(await screen.findByRole("button", { name: "撤销" }));
    expect(await screen.findByText("未能确认撤销结果。请重新读取当前授权，再决定是否需要撤销。")).toBeTruthy();
    expect(screen.queryByText("没有生效的复用授权")).toBeNull();
    expect(screen.queryByText(/撤销请求已处理/u)).toBeNull();
    expect(screen.queryByText(settingsGrant().scopeId)).toBeNull();
    expect(listApprovalGrants).toHaveBeenCalledOnce();
    await userEvent.click(screen.getByRole("button", { name: "重新读取授权" }));
    expect(await screen.findByText(settingsGrant().scopeId)).toBeTruthy();
    expect((screen.getByRole("button", { name: "撤销" }) as HTMLButtonElement).disabled).toBe(false);
    expect(listApprovalGrants).toHaveBeenCalledTimes(2);
    expect(revokeApprovalGrant).toHaveBeenCalledExactlyOnceWith("session_settings", settingsGrant().scopeId);
  });

  test("shows only Java-active grants and refreshes after revocation", async () => {
    const listApprovalGrants = vi.fn()
      .mockResolvedValueOnce([{
        scopeId: `grant_${"a".repeat(32)}`,
        kind: "EXACT_CALL" as const,
        label: "run_command · exact arguments",
        actor: "local-user",
        grantedAt: "2026-08-16T10:00:00Z",
        lifetime: "PROJECT" as const,
      }])
      .mockResolvedValueOnce([]);
    const revokeApprovalGrant = vi.fn(async () => true);

    render(
      <SettingsDialog
        platform={platform()}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId="session_settings"
        listApprovalGrants={listApprovalGrants}
        revokeApprovalGrant={revokeApprovalGrant}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "复用授权" }));
    const grantsSection = screen.getByRole("button", { name: "复用授权" });
    expect(grantsSection.getAttribute("aria-current")).toBe("page");
    expect(await screen.findByText("允许精确调用")).toBeTruthy();
    expect(screen.queryByText("run_command · exact arguments")).toBeNull();
    expect(screen.getByText(/当前项目 · 精确调用 · 当前用户/u)).toBeTruthy();
    await userEvent.click(screen.getByRole("button", { name: /撤销/u }));
    await waitFor(() => expect(revokeApprovalGrant).toHaveBeenCalledWith(
      "session_settings",
      `grant_${"a".repeat(32)}`,
    ));
    expect(await screen.findByText("没有生效的复用授权")).toBeTruthy();
    expect(screen.getByText(/后续匹配调用会重新请求批准/u)).toBeTruthy();
    expect(grantsSection.getAttribute("aria-current")).toBe("page");
    expect(screen.getByRole("button", { name: "外观" }).getAttribute("aria-current")).toBeNull();
  });

  test("shows the Java-authoritative connected profile when Desktop configuration editing is unavailable", async () => {
    render(
      <SettingsDialog
        platform={platform({ configurationUnavailable: true })}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    expect(await screen.findByText("当前连接可继续使用，但无法在这里修改模型或凭据。")).toBeTruthy();
    const model = screen.getByRole("radio", { name: /DeepSeek V4 Flash/u }) as HTMLInputElement;
    const effort = screen.getByRole("radio", { name: "高" }) as HTMLInputElement;
    expect(model.checked).toBe(true);
    expect(effort.checked).toBe(true);
    expect(model.disabled).toBe(true);
    expect(document.querySelector("[data-configuration-status]")?.getAttribute(
      "data-configuration-status",
    )).toBe("neutral");
  });

  test("explains Browser Host read-only model settings before disabled controls", async () => {
    const bridge = platform();
    render(
      <SettingsDialog
        platform={{
          ...bridge,
          host: "browser",
          getProductConfiguration: async () => ({
            supported: false,
            reason: "browserCredentials",
          }),
        }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    const explanation = await screen.findByText(
      "请在桌面版中管理系统凭据；浏览器入口会使用相同的安全模型配置。",
    );
    const defaults = screen.getByText("新任务默认模型");
    expect(explanation.compareDocumentPosition(defaults) & Node.DOCUMENT_POSITION_FOLLOWING)
      .toBeTruthy();
    expect((screen.getByRole("radio", { name: /DeepSeek V4 Flash/u }) as HTMLInputElement).disabled)
      .toBe(true);
    expect(screen.getByText(/密钥由本机管理，不会回传到浏览器/u)).toBeTruthy();
    expect(screen.queryByLabelText(/API 密钥/u)).toBeNull();
    expect(screen.queryByRole("button", { name: "保存并重连" })).toBeNull();
  });

  test("checks the current Java-owned model only when the user asks and spends no inference tokens", async () => {
    const checkProviderStatus = vi.fn(async () => ({
      provider: "deepseek",
      model: "deepseek-v4-flash",
      status: "READY" as const,
      checkedAt: "2026-08-24T04:10:00Z",
    }));
    render(
      <SettingsDialog
        platform={{
          ...platform(),
          checkProductConfiguration: async () => unsupported("desktop.productLauncherMissing"),
        }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
        checkProviderStatus={checkProviderStatus}
      />,
    );

    expect(checkProviderStatus).not.toHaveBeenCalled();
    expect(screen.getByText("核对凭据和服务可达性，不生成回复，也不消耗 token。")).toBeTruthy();
    expect(document.querySelector("[data-provider-connection-status]")?.getAttribute(
      "data-provider-connection-status",
    )).toBe("IDLE");

    await userEvent.click(screen.getByRole("button", { name: "检查连接" }));
    await waitFor(() => expect(checkProviderStatus).toHaveBeenCalledOnce());
    expect(await screen.findByText("连接可用")).toBeTruthy();
    expect(screen.getByText("API 密钥有效，当前模型可用；可以开始新任务。")).toBeTruthy();
    expect(screen.getByText("刚刚由本机服务检查")).toBeTruthy();
    expect(document.querySelector("[data-provider-connection-status]")?.getAttribute(
      "data-provider-connection-status",
    )).toBe("READY");
  });

  test("reuses a configured Zhipu credential and validates the selected draft", async () => {
    const checkProductConfiguration = vi.fn(async () => supported({
      provider: "zhipu" as const,
      model: "glm-5.2" as const,
      status: "READY" as const,
      checkedAt: "2026-08-28T08:00:00Z",
    }));
    const basePlatform = platform();
    const listProductProviderModels = vi.fn(basePlatform.listProductProviderModels);
    render(
      <SettingsDialog
        platform={{
          ...basePlatform,
          listProductProviderConnections: async () => supported([
            { provider: "deepseek", credentialConfigured: true, credentialSource: "system" },
            { provider: "zhipu", credentialConfigured: true, credentialSource: "system" },
          ]),
          listProductProviderModels,
          checkProductConfiguration,
        }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    await userEvent.click(await screen.findByRole("radio", { name: /智谱 GLM/u }));
    expect(await screen.findByLabelText(/替换 API 密钥/u)).toBeTruthy();
    await waitFor(() => expect(listProductProviderModels).toHaveBeenCalled());
    const catalogReadsBeforeCheck = listProductProviderModels.mock.calls.length;
    const check = screen.getByRole("button", { name: "检查连接" }) as HTMLButtonElement;
    await waitFor(() => expect(check.disabled).toBe(false));
    await userEvent.click(check);
    await waitFor(() => expect(checkProductConfiguration).toHaveBeenCalledWith({
      provider: "zhipu",
      model: "glm-5.2",
      reasoningEffort: "",
      apiKey: "",
    }));
    expect(listProductProviderModels).toHaveBeenCalledTimes(catalogReadsBeforeCheck);
    expect(await screen.findByText("草稿连接可用，尚未生效")).toBeTruthy();
    expect(screen.getByText(/API 密钥有效，模型服务可达/u)).toBeTruthy();
    expect(screen.queryByText(/API 密钥和模型已通过检查/u)).toBeNull();
    expect(screen.getByText("待保存的连接")).toBeTruthy();
  });

  test("does not probe or reconnect while an active Run still owns the connection", async () => {
    const checkProviderStatus = vi.fn(async () => ({
      provider: "deepseek",
      model: "deepseek-v4-flash",
      status: "READY" as const,
      checkedAt: "2026-08-24T04:10:00Z",
    }));
    render(
      <SettingsDialog
        platform={platform()}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        configurationRestartBlocked
        sessionId="session-running"
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
        checkProviderStatus={checkProviderStatus}
      />,
    );

    const check = screen.getByRole("button", { name: "检查连接" }) as HTMLButtonElement;
    await waitFor(() => expect(check.disabled).toBe(true));
    expect(screen.getByText("当前任务使用现有连接；完成或停止后可以重新检查。")).toBeTruthy();
    expect(checkProviderStatus).not.toHaveBeenCalled();
  });

  test("turns an authoritative credential rejection into an actionable product state", async () => {
    render(
      <SettingsDialog
        platform={{
          ...platform(),
          checkProductConfiguration: async () => unsupported("desktop.productLauncherMissing"),
        }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
        checkProviderStatus={async () => ({
          provider: "deepseek",
          model: "deepseek-v4-flash",
          status: "UNAUTHENTICATED",
          checkedAt: "2026-08-24T04:10:00Z",
        })}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "检查连接" }));
    expect(await screen.findByText("API 密钥不可用")).toBeTruthy();
    expect(screen.getByText("请录入新的 API 密钥并保存重连。")).toBeTruthy();
    expect(document.querySelector("[data-provider-connection-status]")?.getAttribute(
      "data-provider-connection-status",
    )).toBe("UNAUTHENTICATED");
  });

  test("states that a rejected replacement key was not saved and keeps it available for correction", async () => {
    const bridge = platform();
    const saveProductConfiguration = vi.fn(bridge.saveProductConfiguration);
    render(
      <SettingsDialog
        platform={{
          ...bridge,
          checkProductConfiguration: async (input) => supported({
            provider: input.provider,
            model: input.model,
            status: "UNAUTHENTICATED",
            checkedAt: "2026-08-29T02:20:00Z",
          }),
          saveProductConfiguration,
        }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    const key = await screen.findByLabelText("替换 API 密钥（可选）") as HTMLInputElement;
    await userEvent.type(key, "sk-rejected-replacement");
    await userEvent.click(screen.getByRole("button", { name: "保存并重连" }));

    expect(await screen.findByText(/新密钥未通过服务验证，因此没有保存/u)).toBeTruthy();
    expect(key.value).toBe("sk-rejected-replacement");
    expect(saveProductConfiguration).not.toHaveBeenCalled();
  });

  test("does not mutate saved settings when the provider is temporarily unreachable", async () => {
    const bridge = platform();
    const saveProductConfiguration = vi.fn(bridge.saveProductConfiguration);
    render(
      <SettingsDialog
        platform={{
          ...bridge,
          checkProductConfiguration: async (input) => supported({
            provider: input.provider,
            model: input.model,
            status: "UNREACHABLE",
            checkedAt: "2026-08-30T04:10:00Z",
          }),
          saveProductConfiguration,
        }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    await userEvent.click(await screen.findByRole("radio", { name: "OpenAI" }));
    await userEvent.type(screen.getByLabelText("新 API 密钥"), "sk-offline-fixture");
    await userEvent.click(screen.getByRole("button", { name: "保存并重连" }));

    expect(await screen.findByText(/配置和密钥均未更改/u)).toBeTruthy();
    expect(saveProductConfiguration).not.toHaveBeenCalled();
  });

  test("distinguishes OpenAI permission restrictions from an invalid key and still saves", async () => {
    const bridge = platform();
    const saveProductConfiguration = vi.fn(bridge.saveProductConfiguration);
    const restartProduct = vi.fn(bridge.restartProduct);
    render(
      <SettingsDialog
        platform={{
          ...bridge,
          checkProductConfiguration: async (input) => supported({
            provider: input.provider,
            model: input.model,
            status: "PERMISSION_DENIED",
            checkedAt: "2026-08-30T04:15:00Z",
          }),
          saveProductConfiguration,
          restartProduct,
        }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    await userEvent.click(await screen.findByRole("radio", { name: "OpenAI" }));
    await userEvent.type(screen.getByLabelText("新 API 密钥"), "sk-restricted-fixture");
    await userEvent.click(screen.getByRole("button", { name: "保存并重连" }));

    await waitFor(() => expect(saveProductConfiguration).toHaveBeenCalledOnce());
    expect(await screen.findByText(/配置已保存，正在重连/u)).toBeTruthy();
    expect(screen.getByText(/模型服务返回了 403。当前权限/u)).toBeTruthy();
    expect(restartProduct).toHaveBeenCalledOnce();
  });

  test("saves a generic OpenAI-compatible Responses connection without a baked-in gateway", async () => {
    const bridge = platform();
    const saveProductConfiguration = vi.fn(bridge.saveProductConfiguration);
    render(
      <SettingsDialog
        platform={{ ...bridge, saveProductConfiguration }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    await userEvent.click(await screen.findByRole("radio", { name: "OpenAI 兼容" }));
    await userEvent.type(screen.getByLabelText("Base URL"), "https://gateway.example/v1");
    await userEvent.type(screen.getByLabelText("新 API 密钥"), "sk-compatible-fixture");
    const model = screen.getByLabelText(/模型 ID/u);
    await userEvent.clear(model);
    await userEvent.type(model, "gpt-5.6-sol");
    await userEvent.click(screen.getByRole("button", { name: "保存并重连" }));

    await waitFor(() => expect(saveProductConfiguration).toHaveBeenCalledWith({
      provider: "openai-compatible",
      model: "gpt-5.6-sol",
      reasoningEffort: "",
      baseUrl: "https://gateway.example/v1",
      apiKey: "sk-compatible-fixture",
    }));
    expect(JSON.stringify(saveProductConfiguration.mock.calls)).not.toContain("hairfree");
  });

  test("discards a completed connection check after its draft changes", async () => {
    let resolveCheck: ((value: Awaited<ReturnType<PlatformBridge["checkProductConfiguration"]>>) => void) | undefined;
    const pendingCheck = new Promise<Awaited<ReturnType<PlatformBridge["checkProductConfiguration"]>>>((resolve) => {
      resolveCheck = resolve;
    });
    const bridge = platform();
    render(
      <SettingsDialog
        platform={{ ...bridge, checkProductConfiguration: () => pendingCheck }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "检查连接" }));
    await userEvent.type(screen.getByLabelText("替换 API 密钥（可选）"), "changed-after-check-started");
    resolveCheck?.(supported({
      provider: "deepseek",
      model: "deepseek-v4-flash",
      status: "READY",
      checkedAt: "2026-08-30T04:20:00Z",
    }));

    expect(await screen.findByText("尚未检查")).toBeTruthy();
    expect(screen.queryByText("连接可用")).toBeNull();
  });

  test("explains both models, preserves empty credentials, and opens the official key page", async () => {
    const bridge = platform();
    const saveProductConfiguration = vi.fn(bridge.saveProductConfiguration);
    const restartProduct = vi.fn(bridge.restartProduct);
    const openExternalUrl = vi.fn(bridge.openExternalUrl);
    render(
      <SettingsDialog
        platform={{ ...bridge, saveProductConfiguration, restartProduct, openExternalUrl }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    const pro = await screen.findByRole("radio", { name: /DeepSeek V4 Pro/u });
    await waitFor(() => expect(document.querySelector("[data-configuration-status]")?.getAttribute(
      "data-configuration-status",
    )).toBe("success"));
    expect(screen.getAllByText(/上下文 · 自动输入缓存/u)).toHaveLength(2);
    expect(screen.getByText(/最高输入 US\$1\.32 · 缓存命中 US\$0\.044 · 输出 US\$3\.96/u)).toBeTruthy();
    expect(screen.getByText(/最高输入 US\$0\.44 · 缓存命中 US\$0\.014 · 输出 US\$1\.32/u)).toBeTruthy();
    expect(screen.queryByText(/适合复杂架构|适合日常编码|响应更快/u)).toBeNull();
    await userEvent.click(pro);
    await userEvent.click(screen.getByRole("radio", { name: "最高" }));
    await userEvent.click(screen.getByRole("button", { name: "保存并重连" }));
    await waitFor(() => expect(saveProductConfiguration).toHaveBeenCalledWith({
      provider: "deepseek",
      model: "deepseek-v4-pro",
      reasoningEffort: "max",
      apiKey: "",
    }));
    await waitFor(() => expect(restartProduct).toHaveBeenCalledOnce());

    await userEvent.click(screen.getByRole("button", { name: "获取 DeepSeek API 密钥" }));
    expect(openExternalUrl).toHaveBeenCalledWith("https://platform.deepseek.com/api_keys");
  });

  test("requires a credential only for first-time secure setup", async () => {
    const bridge = platform();
    const saveProductConfiguration = vi.fn(bridge.saveProductConfiguration);
    render(
      <SettingsDialog
        platform={{
          ...bridge,
          getProductConfiguration: async () => supported(null),
          listProductProviderConnections: async () => supported([]),
          saveProductConfiguration,
        }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    const key = await screen.findByLabelText("新 API 密钥") as HTMLInputElement;
    const save = screen.getByRole("button", { name: "保存并重连" }) as HTMLButtonElement;
    expect(screen.getByText("DeepSeek API 密钥")).toBeTruthy();
    expect(screen.getByText(/每个模型服务只需配置一次；同一密钥适用于该服务下的所有模型/u)).toBeTruthy();
    expect(screen.getAllByLabelText(/DeepSeek V4 (Pro|Flash)/u)).toHaveLength(2);
    expect(screen.getAllByLabelText(/API 密钥/u)).toHaveLength(1);
    expect(screen.getByText("这台设备上尚未保存 DeepSeek 密钥。")).toBeTruthy();
    expect(screen.queryByText("应用尚未准备好，请稍后重试。")).toBeNull();
    expect(key.required).toBe(true);
    expect(key.getAttribute("aria-required")).toBe("true");
    expect(save.disabled).toBe(true);

    await userEvent.type(key, "sk-new-safe-key");
    expect(save.disabled).toBe(false);
    await userEvent.click(save);
    await waitFor(() => expect(saveProductConfiguration).toHaveBeenCalledWith({
      provider: "deepseek",
      model: "deepseek-v4-flash",
      reasoningEffort: "high",
      apiKey: "sk-new-safe-key",
    }));
  });

  test("starts a cold first-run setup on the cost-conscious Flash model", async () => {
    const bridge = platform();
    render(
      <SettingsDialog
        platform={{
          ...bridge,
          getProductConfiguration: async () => supported(null),
          listProductProviderConnections: async () => supported([]),
        }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={{ ...runtimeProfile, available: false, modelProfiles: [] }}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    const flash = await screen.findByRole("radio", { name: /DeepSeek Flash/u }) as HTMLInputElement;
    const pro = screen.getByRole("radio", { name: /DeepSeek V4 Pro/u }) as HTMLInputElement;
    expect(flash.checked).toBe(true);
    expect(pro.checked).toBe(false);
  });

  test("keeps the cost-conscious Flash default after switching providers", async () => {
    const bridge = platform();
    render(
      <SettingsDialog
        platform={{
          ...bridge,
          getProductConfiguration: async () => supported(null),
          listProductProviderConnections: async () => supported([]),
        }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={{ ...runtimeProfile, available: false, modelProfiles: [] }}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    await userEvent.click(await screen.findByRole("radio", { name: "OpenAI" }));
    await userEvent.click(screen.getByRole("radio", { name: "DeepSeek" }));
    expect((screen.getByRole("radio", { name: /DeepSeek Flash/u }) as HTMLInputElement).checked)
      .toBe(true);
    expect((screen.getByRole("radio", { name: /DeepSeek V4 Pro/u }) as HTMLInputElement).checked)
      .toBe(false);
  });

  test("switches to OpenAI with a provider-specific credential and model", async () => {
    const bridge = platform();
    let configuration = await bridge.getProductConfiguration();
    const getProductConfiguration = vi.fn(async () => configuration);
    const saveProductConfiguration = vi.fn(async (input: Parameters<PlatformBridge["saveProductConfiguration"]>[0]) => {
      const saved = await bridge.saveProductConfiguration(input);
      if (saved.supported) configuration = supported(saved.value);
      return saved;
    });
    const openExternalUrl = vi.fn(bridge.openExternalUrl);
    render(
      <SettingsDialog
        platform={{ ...bridge, getProductConfiguration, saveProductConfiguration, openExternalUrl }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    await userEvent.click(await screen.findByRole("radio", { name: "OpenAI" }));
    expect(screen.getByRole("radio", { name: /GPT-5\.6 Terra/iu })).toBeTruthy();
    expect(screen.queryByText("推理强度")).toBeNull();
    await userEvent.type(screen.getByLabelText("新 API 密钥"), "  sk-openai-safe-key  ");
    await userEvent.click(screen.getByRole("radio", { name: /^GPT-5\.6 Sol/u }));
    await userEvent.click(screen.getByRole("button", { name: "保存并重连" }));

    await waitFor(() => expect(saveProductConfiguration).toHaveBeenCalledWith({
      provider: "openai",
      model: "gpt-5.6-sol",
      reasoningEffort: "",
      apiKey: "sk-openai-safe-key",
    }));
    await userEvent.click(screen.getByRole("button", { name: "获取 OpenAI API 密钥" }));
    expect(openExternalUrl).toHaveBeenCalledWith("https://platform.openai.com/api-keys");
  });

  test("shows account-discovered models and saves a valid custom model ID outside the suggested catalog", async () => {
    const bridge = platform();
    const listProductProviderModels = vi.fn(async (input: Parameters<PlatformBridge["listProductProviderModels"]>[0]) => supported({
      provider: input.provider,
      models: input.provider === "openai"
        ? ["gpt-5.6-terra", "gpt-5.7-terra"]
        : input.provider === "zhipu" ? ["glm-5.2"] : ["deepseek-v4-flash"],
      source: "live" as const,
      fetchedAt: "2026-08-28T08:00:00Z",
      stale: false,
      warning: "" as const,
    }));
    const saveProductConfiguration = vi.fn(bridge.saveProductConfiguration);
    render(
      <SettingsDialog
        platform={{ ...bridge, listProductProviderModels, saveProductConfiguration }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    await userEvent.click(await screen.findByRole("radio", { name: "OpenAI" }));
    expect(await screen.findByRole("radio", { name: /GPT-5\.7 Terra/u })).toBeTruthy();
    expect(screen.getByText("已按当前 API 密钥同步")).toBeTruthy();

    const modelId = screen.getByLabelText("模型 ID（支持目录外模型）");
    await userEvent.clear(modelId);
    await userEvent.type(modelId, "gpt-5.8-private");
    await userEvent.type(screen.getByLabelText("新 API 密钥"), "sk-openai-safe-key");
    expect(screen.queryByText("已按当前 API 密钥同步")).toBeNull();
    await userEvent.click(screen.getByRole("button", { name: "保存并重连" }));

    await waitFor(() => expect(saveProductConfiguration).toHaveBeenCalledWith({
      provider: "openai",
      model: "gpt-5.8-private",
      reasoningEffort: "",
      apiKey: "sk-openai-safe-key",
    }));
  });

  test("switches to Zhipu with a provider-specific credential and GLM model", async () => {
    const bridge = platform();
    let configuration = await bridge.getProductConfiguration();
    const getProductConfiguration = vi.fn(async () => configuration);
    const saveProductConfiguration = vi.fn(async (input: Parameters<PlatformBridge["saveProductConfiguration"]>[0]) => {
      const saved = await bridge.saveProductConfiguration(input);
      if (saved.supported) configuration = supported(saved.value);
      return saved;
    });
    const openExternalUrl = vi.fn(bridge.openExternalUrl);
    render(
      <SettingsDialog
        platform={{ ...bridge, getProductConfiguration, saveProductConfiguration, openExternalUrl }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    await userEvent.click(await screen.findByRole("radio", { name: "智谱 GLM" }));
    expect(screen.getByRole("radio", { name: /GLM-5\.2/iu })).toBeTruthy();
    expect(screen.queryByText("推理强度")).toBeNull();
    await userEvent.type(screen.getByLabelText("新 API 密钥"), "zhipu-safe-key");
    await userEvent.click(screen.getByRole("radio", { name: /GLM-4\.7 Flash/iu }));
    await userEvent.click(screen.getByRole("button", { name: "保存并重连" }));

    await waitFor(() => expect(saveProductConfiguration).toHaveBeenCalledWith({
      provider: "zhipu",
      model: "glm-4.7-flash",
      reasoningEffort: "",
      apiKey: "zhipu-safe-key",
    }));
    await userEvent.click(screen.getByRole("button", { name: "获取智谱 API 密钥" }));
    expect(openExternalUrl).toHaveBeenCalledWith("https://open.bigmodel.cn/usercenter/apikeys");
  });

  test("saves new defaults without interrupting active Java-owned work", async () => {
    const bridge = platform();
    const saveProductConfiguration = vi.fn(bridge.saveProductConfiguration);
    const restartProduct = vi.fn(bridge.restartProduct);
    render(
      <SettingsDialog
        platform={{ ...bridge, saveProductConfiguration, restartProduct }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        configurationRestartBlocked
        sessionId="session_running"
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    expect(await screen.findByText(/当前任务不会被配置切换中断/u)).toBeTruthy();
    const save = screen.getByRole("button", { name: "保存，重启后生效" }) as HTMLButtonElement;
    expect(save.disabled).toBe(false);
    await userEvent.click(save);
    await waitFor(() => expect(saveProductConfiguration).toHaveBeenCalledWith({
      provider: "deepseek",
      model: "deepseek-v4-flash",
      reasoningEffort: "high",
      apiKey: "",
    }));
    expect(restartProduct).not.toHaveBeenCalled();
    expect(await screen.findByText(/配置已安全保存。当前任务继续使用原配置/u)).toBeTruthy();
  });

  test("makes an existing secure credential explicit without returning its value", async () => {
    render(
      <SettingsDialog
        platform={platform()}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    expect(await screen.findByText(/DeepSeek 密钥已安全保存/u)).toBeTruthy();
    const key = screen.getByLabelText("替换 API 密钥（可选）") as HTMLInputElement;
    expect(key.value).toBe("");
    expect(key.required).toBe(false);
    expect(key.placeholder).toBe("留空以保留现有密钥");
    expect(screen.getByLabelText("此模型服务的密钥已保存")).toBeTruthy();
    expect(screen.queryByLabelText("已连接")).toBeNull();
  });

  test("uses an accessible product confirmation before removing a stored credential", async () => {
    const bridge = platform();
    const removeProductCredential = vi.fn(bridge.removeProductCredential);
    render(
      <SettingsDialog
        platform={{ ...bridge, removeProductCredential }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    await screen.findByText("DeepSeek 密钥已安全保存；其值不会回传或显示在界面中。");
    await userEvent.click(screen.getByRole("button", { name: "移除密钥" }));
    expect(removeProductCredential).not.toHaveBeenCalled();
    const confirmation = screen.getByRole("dialog", { name: "移除当前模型服务的密钥？" });
    expect(confirmation).toBeTruthy();
    await userEvent.click(within(confirmation).getByRole("button", { name: "移除密钥" }));
    await waitFor(() => expect(removeProductCredential).toHaveBeenCalledWith("deepseek"));
  });

  test("checks the signed Desktop feed only after an explicit user action", async () => {
    const bridge = platform();
    const checkUpdate = vi.fn(async () => supported({ available: false, version: "0.1.0-alpha.1" }));
    render(
      <SettingsDialog
        platform={{ ...bridge, getAppVersion: async () => supported("0.1.0-alpha.1"), checkUpdate }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "应用更新" }));
    expect(await screen.findByText("0.1.0-alpha.1")).toBeTruthy();
    expect(checkUpdate).not.toHaveBeenCalled();
    await userEvent.click(screen.getByRole("button", { name: "检查更新" }));
    expect(await screen.findByText("已是最新版本 · 0.1.0-alpha.1")).toBeTruthy();
    expect(checkUpdate).toHaveBeenCalledOnce();
  });

  test("does not restart for an update while Java-owned work needs settlement", async () => {
    const bridge = platform();
    const restartToUpdate = vi.fn(bridge.restartToUpdate);
    render(
      <SettingsDialog
        platform={{
          ...bridge,
          checkUpdate: async () => supported({ available: true, version: "0.1.0-alpha.2" }),
          restartToUpdate,
        }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        configurationRestartBlocked
        sessionId="session_waiting"
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "应用更新" }));
    await userEvent.click(screen.getByRole("button", { name: "检查更新" }));
    const install = await screen.findByRole("button", { name: "下载并重新启动" }) as HTMLButtonElement;
    expect(install.disabled).toBe(true);
    expect(screen.getByText(/当前任务正在运行或等待你的处理/u)).toBeTruthy();
    expect(restartToUpdate).not.toHaveBeenCalled();
  });

  test("requires confirmation before downloading and restarting to update", async () => {
    const bridge = platform();
    const restartToUpdate = vi.fn(bridge.restartToUpdate);
    render(
      <SettingsDialog
        platform={{
          ...bridge,
          checkUpdate: async () => supported({ available: true, version: "0.1.0-alpha.2" }),
          restartToUpdate,
        }}
        open
        onOpenChange={vi.fn()}
        preferences={DEFAULT_PRODUCT_PREFERENCES}
        onPreferencesChange={vi.fn()}
        runtimeProfile={runtimeProfile}
        sessionId=""
        listApprovalGrants={vi.fn(async () => [])}
        revokeApprovalGrant={vi.fn(async () => false)}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "应用更新" }));
    await userEvent.click(screen.getByRole("button", { name: "检查更新" }));
    await userEvent.click(await screen.findByRole("button", { name: "下载并重新启动" }));
    expect(restartToUpdate).not.toHaveBeenCalled();
    const confirmation = screen.getByRole("dialog", { name: "下载更新并重新启动？" });
    await userEvent.click(within(confirmation).getByRole("button", { name: "下载并重新启动" }));
    await waitFor(() => expect(restartToUpdate).toHaveBeenCalledOnce());
  });
});

function settingsGrant() {
  return {
    scopeId: `grant_${"a".repeat(32)}`, kind: "EXACT_CALL" as const,
    label: "run_command · exact arguments", actor: "local-user",
    grantedAt: "2026-11-18T00:00:00Z", lifetime: "PROJECT" as const,
  };
}

function platform(options: { readonly configurationUnavailable?: boolean } = {}): PlatformBridge {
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
    getProductConfiguration: async () => options.configurationUnavailable
      ? { supported: false, reason: "desktop.productLauncherMissing" }
      : supported({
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
