import { ComposerPanel } from "@/product/composer/composer-panel";
import { CommandRegistry } from "@/foundation/commands/command-registry";
import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import type { PromptAttachment, PromptDraft } from "@ohyusu/longo-app-client/prompt";
import { useLayoutEffect, useState } from "react";
import userEvent from "@testing-library/user-event";
import { describe, expect, test, vi } from "vitest";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { unavailableModelProfile } from "@/product/model/model-profile-presentation";

describe("ComposerPanel recovery admission", () => {
  test("rejects an oversized file before any buffer allocation and preserves the draft", async () => {
    const onDraftChange = vi.fn();
    const onStageTextAttachment = vi.fn(async () => undefined);
    render(<ComposerPanel phase="idle" continuation="NORMAL" registry={new CommandRegistry()}
      draft={{ version: 1, parts: [{ type: "text", text: "Retain my unsent work" }], attachments: [], metadata: {} }}
      draftIdentity="bounded-file" onIntent={vi.fn(async () => false)} onCancel={vi.fn()}
      onRequestReference={vi.fn()} onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
      registerReferenceInserter={vi.fn()} onStageLargePaste={vi.fn(async () => undefined)}
      onStageTextAttachment={onStageTextAttachment} maxTextAttachmentBytes={8}
      onDeleteAttachment={vi.fn(async () => undefined)} onDraftChange={onDraftChange} />);
    const oversized = new File(["small fixture"], "huge.log", { type: "text/plain" });
    Object.defineProperty(oversized, "size", { value: 500_000_000 });
    const read = vi.fn(() => { throw new Error("Must reject before read"); });
    Object.defineProperty(oversized, "arrayBuffer", { value: read });
    fireEvent.change(document.querySelector("input[data-attachment-input]")!, { target: { files: [oversized] } });
    await waitFor(() => expect(screen.getByText(/有 1 个附件无法读取/u)).toBeTruthy());
    expect(read).not.toHaveBeenCalled();
    expect(onStageTextAttachment).not.toHaveBeenCalled();
    expect(onDraftChange).not.toHaveBeenCalled();
    await waitFor(() => expect(document.querySelector("[data-composer-input]")?.textContent).toContain("Retain my unsent work"));
  });

  test.each(["", "Old input"])("publishes the current send command with the committed button (previous: %s)", async (previous) => {
    const registry = new CommandRegistry();
    const onIntent = vi.fn(async () => false);
    let observedEnabled: boolean | undefined;
    function CommitProbe({ ready }: { ready: boolean }) {
      useLayoutEffect(() => {
        if (!ready) return;
        const button = document.querySelector('button[data-composer-action="send"]') as HTMLButtonElement;
        observedEnabled = !button.disabled;
        void registry.execute("composer.send");
      }, [ready]);
      return null;
    }
    function Harness() {
      const [draft, setDraft] = useState<PromptDraft>({ version: 1,
        parts: previous === "" ? [] : [{ type: "text", text: previous }], attachments: [], metadata: {} });
      return <>
        <ComposerPanel phase="idle" continuation="NORMAL" registry={registry} draft={draft}
          draftIdentity="commit-test" onIntent={onIntent} onCancel={vi.fn()} onRequestReference={vi.fn()}
          onSearchReferences={vi.fn(async () => emptyReferenceSearch)} registerReferenceInserter={vi.fn()}
          onStageLargePaste={vi.fn(async () => undefined)} onStageTextAttachment={vi.fn(async () => undefined)}
          onDeleteAttachment={vi.fn(async () => undefined)} onDraftChange={setDraft} />
        <CommitProbe ready={draft.parts.some((part) => part.type === "text" && part.text === "Submit current input")} />
        <button onClick={() => setDraft({ ...draft, parts: [{ type: "text", text: "Submit current input" }] })}>Type prompt</button>
      </>;
    }
    render(<Harness />);
    fireEvent.click(screen.getByRole("button", { name: "Type prompt" }));
    expect(observedEnabled).toBe(true);
    await waitFor(() => expect(onIntent).toHaveBeenCalledOnce());
    expect(onIntent).toHaveBeenCalledWith(expect.objectContaining({
      type: "send", draft: expect.objectContaining({ parts: [{ type: "text", text: "Submit current input" }] }),
    }));
  });

  test("shows Java-advertised Default and Plan modes as a separate control from permissions", async () => {
    const onCollaborationModeChange = vi.fn();
    render(
      <ComposerPanel
        phase="idle"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{ version: 1, parts: [], attachments: [], metadata: {} }}
        draftIdentity="no-agent-mode"
        onIntent={vi.fn(async () => true)}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(async () => undefined)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={vi.fn()}
        onApprovalPolicyChange={vi.fn()}
        onCollaborationModeChange={onCollaborationModeChange}
      />,
    );

    const mode = screen.getByRole("combobox", { name: "选择工作方式" });
    expect(mode.textContent).toContain("执行");
    await userEvent.click(mode);
    await userEvent.click(await screen.findByRole("option", { name: /规划/u }));
    expect(onCollaborationModeChange).toHaveBeenCalledWith("plan");
    expect(screen.getByRole("combobox", { name: "选择任务权限" })).toBeTruthy();
  });

  test("does not invent Plan mode when the Java Host omits that capability", () => {
    render(
      <ComposerPanel
        phase="idle"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{ version: 1, parts: [], attachments: [], metadata: {} }}
        draftIdentity="no-plan-capability"
        onIntent={vi.fn(async () => true)}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(async () => undefined)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={vi.fn()}
        onApprovalPolicyChange={vi.fn()}
      />,
    );

    expect(screen.queryByRole("combobox", { name: "选择工作方式" })).toBeNull();
  });

  test("chooses Local or Worktree only before a task starts", async () => {
    const onExecutionEnvironmentChange = vi.fn();
    function StatefulComposer() {
      const [environment, setEnvironment] = useState<"local" | "worktree">("local");
      return (
        <ComposerPanel
          phase="idle"
          continuation="NORMAL"
          registry={new CommandRegistry()}
          draft={{ version: 1, parts: [], attachments: [], metadata: {} }}
          draftIdentity="new-task-environment"
          onIntent={vi.fn(async () => true)}
          onCancel={vi.fn()}
          onRequestReference={vi.fn()}
          onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
          registerReferenceInserter={vi.fn()}
          onStageLargePaste={vi.fn(async () => undefined)}
          onStageTextAttachment={vi.fn(async () => undefined)}
          onDeleteAttachment={vi.fn(async () => undefined)}
          onDraftChange={vi.fn()}
          executionEnvironment={environment}
          onExecutionEnvironmentChange={(next) => {
            onExecutionEnvironmentChange(next);
            setEnvironment(next);
          }}
        />
      );
    }
    render(<StatefulComposer />);

    const picker = screen.getByRole("combobox", { name: "选择任务执行环境" });
    expect(picker.textContent).toContain("本地");
    await userEvent.click(picker);
    await userEvent.click(await screen.findByRole("option", { name: /隔离工作区/u }));

    expect(onExecutionEnvironmentChange).toHaveBeenCalledWith("worktree");
    expect(screen.getByRole("combobox", { name: "选择任务执行环境" }).textContent)
      .toContain("隔离工作区");
  });

  test("changes the model for later runs without replacing the existing task", async () => {
    const onModelProfileChange = vi.fn();
    render(
      <ComposerPanel
        phase="idle"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{ version: 1, parts: [], attachments: [], metadata: {} }}
        draftIdentity="existing-task-model"
        onIntent={vi.fn(async () => true)}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(async () => undefined)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={vi.fn()}
        model="deepseek-v4-flash"
        reasoningEffort="high"
        modelProfiles={[
          modelProfile("profile-pro", "deepseek-v4-pro", "1.32", "0.044", "3.96"),
          modelProfile("profile-flash", "deepseek-v4-flash", "0.44", "0.014", "1.32"),
        ]}
        selectedModelProfileId="profile-flash"
        onModelProfileChange={onModelProfileChange}
        existingSessionModelProfile
      />,
    );

    const profile = screen.getByRole("button", {
      name: "此任务后续运行使用 DeepSeek V4 Flash · 高；已开始的运行保持不变",
    });
    profile.focus();
    await userEvent.keyboard("{Enter}");
    await userEvent.click(await screen.findByRole("menuitem", { name: /模型：DeepSeek V4 Flash/u }));
    await userEvent.click(await screen.findByRole("menuitemradio", { name: /DeepSeek V4 Pro/u }));
    expect(onModelProfileChange).toHaveBeenCalledWith("profile-pro");
  });

  test("keeps a historical profile visible and offers current catalog alternatives", async () => {
    const onModelProfileChange = vi.fn();
    const historical = unavailableModelProfile("deepseek", "deepseek-v4-pro", "high");
    const current = modelProfile("profile-flash", "deepseek-v4-flash", "0.44", "0.014", "1.32");
    render(
      <ComposerPanel
        phase="idle"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{ version: 1, parts: [], attachments: [], metadata: {} }}
        draftIdentity="historical-model-unavailable"
        onIntent={vi.fn(async () => true)}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(async () => undefined)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={vi.fn()}
        modelProfiles={[current]}
        selectedModelProfileId=""
        selectedModelProfileOverride={historical}
        selectedModelProfileAvailable={false}
        onModelProfileChange={onModelProfileChange}
        existingSessionModelProfile
      />,
    );

    const picker = screen.getByRole("button", {
      name: "此任务记录为使用 DeepSeek V4 Pro · 高，但当前目录不可用",
    });
    await userEvent.click(picker);
    expect(await screen.findByText("保留的是任务当时的模型记录；当前目录未发布这个配置。请选择其他可用模型，继续运行不会篡改已完成的历史。"))
      .toBeTruthy();
    await userEvent.click(await screen.findByRole("menuitem", { name: /模型：DeepSeek V4 Pro/u }));
    await userEvent.click(await screen.findByRole("menuitemradio", { name: /DeepSeek V4 Flash/u }));
    expect(onModelProfileChange).toHaveBeenCalledWith("profile-flash");
  });

  test("selects only a Java-published profile for a new task", async () => {
    const onModelProfileChange = vi.fn();
    const profiles = [
      modelProfile("profile-pro", "deepseek-v4-pro", "1.32", "0.044", "3.96"),
      modelProfile("profile-pro-max", "deepseek-v4-pro", "1.32", "0.044", "3.96", "max"),
      modelProfile("profile-flash", "deepseek-v4-flash", "0.44", "0.014", "1.32"),
      modelProfile("profile-flash-max", "deepseek-v4-flash", "0.44", "0.014", "1.32", "max"),
    ];
    function StatefulComposer() {
      const [selected, setSelected] = useState("profile-pro");
      return (
        <ComposerPanel
          phase="idle"
          continuation="NORMAL"
          registry={new CommandRegistry()}
          draft={{ version: 1, parts: [], attachments: [], metadata: {} }}
          draftIdentity="new-task-model"
          onIntent={vi.fn(async () => true)}
          onCancel={vi.fn()}
          onRequestReference={vi.fn()}
          onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
          registerReferenceInserter={vi.fn()}
          onStageLargePaste={vi.fn(async () => undefined)}
          onStageTextAttachment={vi.fn(async () => undefined)}
          onDeleteAttachment={vi.fn(async () => undefined)}
          onDraftChange={vi.fn()}
          modelProfiles={profiles}
          selectedModelProfileId={selected}
          onModelProfileChange={(profileId) => {
            onModelProfileChange(profileId);
            setSelected(profileId);
          }}
        />
      );
    }
    render(<StatefulComposer />);

    const picker = screen.getByRole("button", { name: "选择新任务模型" });
    expect(picker.textContent).toContain("DeepSeek V4 Pro · 高");
    picker.focus();
    await userEvent.keyboard("{Enter}");
    expect(await screen.findByRole("menuitem", { name: /模型：DeepSeek V4 Pro/u })).toBeTruthy();
    expect(screen.getByRole("menuitem", { name: /推理强度：高/u })).toBeTruthy();
    expect(screen.queryByText(/自动输入缓存/u)).toBeNull();
    expect(screen.queryByText(/最高输入 US\$1\.32 · 缓存命中 US\$0\.044 · 输出 US\$3\.96/u)).toBeNull();
    await userEvent.click(screen.getByRole("menuitem", { name: /模型：DeepSeek V4 Pro/u }));
    await userEvent.click(await screen.findByRole("menuitemradio", { name: /DeepSeek V4 Flash/u }));
    expect(onModelProfileChange).toHaveBeenCalledWith("profile-flash");
    expect(screen.getByRole("button", { name: "选择新任务模型" }).textContent)
      .toContain("DeepSeek V4 Flash · 高");

    await waitFor(() => expect(screen.queryByRole("menu")).toBeNull());
    await userEvent.click(screen.getByRole("button", { name: "选择新任务模型" }));
    await userEvent.click(await screen.findByRole("menuitem", { name: /推理强度：高/u }));
    await userEvent.click(await screen.findByRole("menuitemradio", { name: "最高" }));
    expect(onModelProfileChange).toHaveBeenCalledWith("profile-flash-max");
    expect(screen.getByRole("button", { name: "选择新任务模型" }).textContent)
      .toContain("DeepSeek V4 Flash · 最高");
  });

  test("keeps a single compatible model visible and explains unavailable reasoning", async () => {
    const onlyProfile = {
      ...modelProfile("compatible-only", "vendor-chat", "0", "0", "0", ""),
      provider: "openai-compatible",
      pricing: { ...modelProfile("fixture", "vendor-chat", "0", "0", "0").pricing, available: false },
    };
    render(
      <ComposerPanel
        phase="idle"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{ version: 1, parts: [], attachments: [], metadata: {} }}
        draftIdentity="single-compatible-model"
        onIntent={vi.fn(async () => true)}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(async () => undefined)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={vi.fn()}
        modelProfiles={[onlyProfile]}
        selectedModelProfileId="compatible-only"
        onModelProfileChange={vi.fn()}
      />,
    );

    const picker = screen.getByRole("button", { name: "选择新任务模型" });
    expect(picker.textContent).toContain("vendor-chat");
    picker.focus();
    await userEvent.keyboard("{Enter}");
    await userEvent.click(await screen.findByRole("menuitem", { name: /模型：vendor-chat/u }));
    expect(await screen.findByText("OpenAI 兼容")).toBeTruthy();
    await userEvent.keyboard("{Escape}");
    expect(screen.getByText("不可调")).toBeTruthy();
  });

  test("selects complete access only for an idle build run", async () => {
    const onApprovalPolicyChange = vi.fn();
    const baseProps = {
      continuation: "NORMAL" as const,
      registry: new CommandRegistry(),
      draft: { version: 1 as const, parts: [], attachments: [], metadata: {} },
      draftIdentity: "permission-policy",
      onIntent: vi.fn(async () => true),
      onCancel: vi.fn(),
      onRequestReference: vi.fn(),
      onSearchReferences: vi.fn(async () => emptyReferenceSearch),
      registerReferenceInserter: vi.fn(),
      onStageLargePaste: vi.fn(async () => undefined),
      onStageTextAttachment: vi.fn(async () => undefined),
      onDeleteAttachment: vi.fn(async () => undefined),
      onDraftChange: vi.fn(),
      approvalPolicy: "request-approval" as const,
      onApprovalPolicyChange,
    };
    const view = render(<ComposerPanel phase="idle" {...baseProps} />);

    await userEvent.click(screen.getByRole("combobox", { name: "选择任务权限" }));
    await userEvent.click(await screen.findByRole("option", { name: /帮我批准/u }));
    expect(onApprovalPolicyChange).toHaveBeenCalledWith("auto-review");

    await userEvent.click(screen.getByRole("combobox", { name: "选择任务权限" }));
    await userEvent.click(await screen.findByRole("option", { name: /完全访问/u }));
    expect(onApprovalPolicyChange).toHaveBeenCalledWith("full-access");

    view.rerender(<ComposerPanel phase="running" {...baseProps} approvalPolicy="full-access" />);
    expect(screen.getByRole("combobox", { name: "选择任务权限" })).not.toBeNull();
  });

  test("keeps both running guidance choices visible before the draft is actionable", () => {
    render(
      <ComposerPanel
        phase="running"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{ version: 1, parts: [], attachments: [], metadata: {} }}
        draftIdentity="running-empty"
        onIntent={vi.fn(async () => true)}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(async () => undefined)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={vi.fn()}
      />,
    );

    expect(screen.getByRole("button", { name: "停止" })).toBeTruthy();
    expect((screen.getByRole("button", { name: "排队" }) as HTMLButtonElement).disabled).toBe(true);
    expect((screen.getByRole("button", { name: "下一步采用" }) as HTMLButtonElement).disabled).toBe(true);
  });

  test("locks the Composer stop action while cancellation awaits its Host receipt", () => {
    render(
      <ComposerPanel
        phase="running"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{ version: 1, parts: [], attachments: [], metadata: {} }}
        draftIdentity="running-cancelling"
        onIntent={vi.fn(async () => true)}
        onCancel={vi.fn()}
        cancelPending
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(async () => undefined)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={vi.fn()}
      />,
    );

    const stop = screen.getByRole("button", { name: "正在停止" });
    expect((stop as HTMLButtonElement).disabled).toBe(true);
  });

  test("reveals distinct queue and steering actions once a running draft is actionable", () => {
    render(
      <ComposerPanel
        phase="running"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{
          version: 1,
          parts: [{ type: "text", text: "先核对失败原因" }],
          attachments: [],
          metadata: {},
        }}
        draftIdentity="running-actionable"
        onIntent={vi.fn(async () => true)}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(async () => undefined)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={vi.fn()}
      />,
    );

    expect(screen.getByRole("button", { name: "停止并发送" }).getAttribute("title"))
      .toBe("保留这条输入，停止当前运行，并立即从安全边界继续");
    expect(screen.getByRole("button", { name: "排队" }).getAttribute("title"))
      .toBe("保留这条输入，并在当前回答完成后自动进入下一轮");
    expect(screen.getByRole("button", { name: "下一步采用" }).getAttribute("title"))
      .toBe("不打断当前操作，在下一个安全步骤采用");
  });

  test("turns a drafted stop into one explicit interrupt-and-send intent", async () => {
    const onIntent = vi.fn(async () => true);
    render(
      <ComposerPanel
        phase="running"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{
          version: 1,
          parts: [{ type: "text", text: "改成纯 HTML，不要继续生成 Java 代码" }],
          attachments: [],
          metadata: {},
        }}
        draftIdentity="interrupt-and-send"
        onIntent={onIntent}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(async () => undefined)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={vi.fn()}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "停止并发送" }));
    await waitFor(() => expect(onIntent).toHaveBeenCalledTimes(1));
    expect(onIntent).toHaveBeenCalledWith(expect.objectContaining({
      type: "interrupt-and-send",
    }));
  });

  test("lets an active recovery Run fully own the composer surface", () => {
    render(
      <ComposerPanel
        phase="running"
        continuation="RECOVERY"
        registry={new CommandRegistry()}
        draft={{ version: 1, parts: [], attachments: [], metadata: {} }}
        draftIdentity="active-recovery"
        onIntent={vi.fn(async () => true)}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(async () => undefined)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={vi.fn()}
      />,
    );

    expect(screen.queryByText("上次运行未完成，可以继续")).toBeNull();
    expect(screen.queryByRole("button", { name: "继续任务" })).toBeNull();
    expect(screen.getByRole("button", { name: "停止" })).toBeTruthy();
    expect(screen.getByRole("button", { name: "下一步采用" })).toBeTruthy();
  });

  test("queues follow-up instead of implying that Composer steering resolves a pending approval", async () => {
    const onIntent = vi.fn(async () => true);
    render(
      <ComposerPanel
        phase="waiting-for-approval"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{
          version: 1,
          parts: [{ type: "text", text: "After the decision, use the safer cleanup" }],
          attachments: [],
          metadata: {},
        }}
        draftIdentity="approval-follow-up"
        onIntent={onIntent}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(async () => undefined)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={vi.fn()}
      />,
    );

    expect(screen.queryByText("助手已暂停，等待你的决定")).toBeNull();
    expect(screen.queryByRole("button", { name: "下一步采用" })).toBeNull();
    expect(screen.getAllByRole("button", { name: "排队" })).toHaveLength(1);
    expect(screen.getByRole("button", { name: "停止并发送" })).toBeTruthy();
    expect(screen.getByText("等你确认")).toBeTruthy();
    await userEvent.click(screen.getByRole("button", { name: "排队" }));
    await waitFor(() => expect(onIntent).toHaveBeenCalledWith(expect.objectContaining({
      type: "queue",
    })));
  });

  test("edits an authoritative queued input without submitting it as new work", async () => {
    const onIntent = vi.fn(async () => true);
    const onSaveInputEdit = vi.fn(async () => true);
    render(
      <ProductI18nProvider locale="en-US">
        <ComposerPanel
          phase="running"
          continuation="NORMAL"
          registry={new CommandRegistry()}
          draft={{
            version: 1,
            parts: [{ type: "text", text: "Run targeted verification" }],
            attachments: [],
            metadata: {},
          }}
          draftIdentity="input:queued:7"
          editingInput={{
            id: "queued",
            placement: "follow-up",
            structurePreserved: true,
          }}
          onIntent={onIntent}
          onCancel={vi.fn()}
          onRequestReference={vi.fn()}
          onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
          registerReferenceInserter={vi.fn()}
          onStageLargePaste={vi.fn(async () => undefined)}
          onStageTextAttachment={vi.fn(async () => undefined)}
          onDeleteAttachment={vi.fn(async () => undefined)}
          onDraftChange={vi.fn()}
          onSaveInputEdit={onSaveInputEdit}
          onCancelInputEdit={vi.fn()}
        />
      </ProductI18nProvider>,
    );

    expect(screen.getByText("Editing retained input")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Steer" })).toBeNull();
    await userEvent.click(screen.getByRole("button", { name: "Save changes" }));
    await waitFor(() => expect(onSaveInputEdit).toHaveBeenCalled());
    expect(onIntent).not.toHaveBeenCalled();
  });

  test("blocks ordinary submission until Java has prepared a Recovery Session", async () => {
    const onIntent = vi.fn(async () => true);
    render(
      <ComposerPanel
        phase="idle"
        continuation="RECOVERY_REQUIRED"
        registry={new CommandRegistry()}
        draft={{
          version: 1,
          parts: [{ type: "text", text: "continue" }],
          attachments: [],
          metadata: {},
        }}
        draftIdentity="recovery-required"
        onIntent={onIntent}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(async () => undefined)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={vi.fn()}
      />,
    );

    expect(screen.queryByRole("button", { name: "继续任务" })).toBeNull();
    expect(screen.getByText("已暂停")).toBeTruthy();
    expect(onIntent).not.toHaveBeenCalled();
  });

  test("exposes a prepared one-shot recovery as Recover", async () => {
    const onIntent = vi.fn(async () => true);
    render(
      <ComposerPanel
        phase="idle"
        continuation="RECOVERY"
        registry={new CommandRegistry()}
        draft={{
          version: 1,
          parts: [],
          attachments: [],
          metadata: {},
        }}
        draftIdentity="recovery-prepared"
        onIntent={onIntent}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(async () => undefined)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={vi.fn()}
      />,
    );

    const button = await screen.findByRole("button", { name: "继续任务" });
    expect((button as HTMLButtonElement).disabled).toBe(false);
    expect(screen.getByText("上次运行未完成，可以继续")).toBeTruthy();
    expect(screen.queryByText(/The previous run was interrupted/)).toBeNull();

    await userEvent.click(button);
    await waitFor(() => expect(onIntent).toHaveBeenCalledWith({
      type: "recover",
      draft: {
        version: 1,
        parts: [],
        attachments: [],
        metadata: {},
      },
    }));
  });

  test("keeps the submitted draft intact and non-editable until the Host receipt arrives", async () => {
    let acknowledge: ((accepted: boolean) => void) | undefined;
    const onIntent = vi.fn(() => new Promise<boolean>((resolve) => {
      acknowledge = resolve;
    }));
    const onDraftChange = vi.fn();
    render(
      <ComposerPanel
        phase="idle"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{
          version: 1,
          parts: [{ type: "text", text: "ship the verified change" }],
          attachments: [],
          metadata: {},
        }}
        draftIdentity="receipt-boundary"
        onIntent={onIntent}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(async () => undefined)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={onDraftChange}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "发送" }));
    expect(screen.getByText("ship the verified change")).toBeTruthy();
    expect(screen.getByRole("button", { name: "正在确认…" })).toBeTruthy();
    expect(screen.getByText("正在确认…", { selector: "[data-composer-mode]" })).toBeTruthy();
    expect(screen.getByRole("region", { name: "任务输入" }).getAttribute("data-composer-submitting"))
      .toBe("send");
    expect((await screen.findByRole("textbox", { name: "任务输入" })).getAttribute("contenteditable"))
      .toBe("false");
    expect(onDraftChange).not.toHaveBeenCalledWith({
      version: 1,
      parts: [],
      attachments: [],
      metadata: {},
    });

    await act(async () => acknowledge?.(true));
    await waitFor(() => expect(onDraftChange).toHaveBeenCalledWith({
      version: 1,
      parts: [],
      attachments: [],
      metadata: {},
    }));
  });

  test("releases a failed first admission so the exact draft can be sent again", async () => {
    const onIntent = vi.fn()
      .mockResolvedValueOnce(false)
      .mockResolvedValueOnce(true);
    const onDraftChange = vi.fn();
    render(
      <ComposerPanel
        phase="idle"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{
          version: 1,
          parts: [{ type: "text", text: "keep this exact first task" }],
          attachments: [],
          metadata: { source: "new-task" },
        }}
        draftIdentity="failed-first-admission"
        onIntent={onIntent}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(async () => undefined)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={onDraftChange}
      />,
    );

    const send = screen.getByRole("button", { name: "发送" });
    await userEvent.click(send);
    expect(onIntent).toHaveBeenCalledTimes(1);
    expect(screen.getByText("keep this exact first task")).toBeTruthy();
    expect((send as HTMLButtonElement).disabled).toBe(false);
    expect(onDraftChange).not.toHaveBeenCalled();

    await userEvent.click(send);
    expect(onIntent).toHaveBeenCalledTimes(2);
    expect(onIntent).toHaveBeenLastCalledWith({
      type: "send",
      draft: {
        version: 1,
        parts: [{ type: "text", text: "keep this exact first task" }],
        attachments: [],
        metadata: { source: "new-task" },
      },
    });
    expect(onDraftChange).toHaveBeenCalledWith({
      version: 1,
      parts: [],
      attachments: [],
      metadata: { source: "new-task" },
    });
  });

  test.each([false, true])("late admission neither clears the next editor nor unlocks its pending submission (%s)", async (accepted) => {
    const first = deferred<boolean>();
    const second = deferred<boolean>();
    const onIntent = vi.fn().mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise);
    const onDraftChange = vi.fn();
    const props = {
      phase: "idle" as const, continuation: "NORMAL" as const,
      registry: new CommandRegistry(), onIntent, onDraftChange,
      onCancel: vi.fn(), onRequestReference: vi.fn(), registerReferenceInserter: vi.fn(),
      onSearchReferences: vi.fn(async () => emptyReferenceSearch),
      onStageLargePaste: vi.fn(async () => undefined),
      onStageTextAttachment: vi.fn(async () => undefined), onDeleteAttachment: vi.fn(async () => undefined),
    };
    const draft = (text: string): PromptDraft => ({ version: 1, parts: [{ type: "text", text }], attachments: [], metadata: {} });
    const view = render(<ComposerPanel {...props} draftIdentity="task-a" draft={draft("First task")} />);
    await userEvent.click(screen.getByRole("button", { name: "发送" }));
    view.rerender(<ComposerPanel {...props} draftIdentity="task-b" draft={draft("Second task")} />);
    expect((await screen.findByRole("textbox", { name: "任务输入" })).getAttribute("contenteditable")).toBe("true");
    await userEvent.click(screen.getByRole("button", { name: "发送" }));
    expect(onIntent).toHaveBeenCalledTimes(2);
    await act(async () => { first.resolve(accepted); });
    expect(screen.getByText("Second task")).toBeTruthy();
    expect(screen.getByRole("button", { name: "正在确认…" })).toBeTruthy();
    expect(onDraftChange).not.toHaveBeenCalled();
    await act(async () => { second.resolve(true); });
    await waitFor(() => expect(onDraftChange).toHaveBeenCalledWith({ version: 1, parts: [], attachments: [], metadata: {} }));
  });

  test.each([
    ["file", "switch"], ["file", "return"], ["file", "unmount"],
    ["paste", "switch"], ["paste", "return"], ["paste", "unmount"],
  ] as const)("late %s attachment cannot cross %s or unlock a newer preparation", async (source, navigation) => {
    const first = deferred<PromptAttachment | undefined>();
    const second = deferred<PromptAttachment | undefined>();
    const stage = vi.fn().mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise);
    const remove = vi.fn(async () => undefined);
    const change = vi.fn();
    const artifact = (id: string): PromptAttachment => ({
      id: `product-artifact:${id.repeat(32)}`, kind: "report", label: "note.txt", mediaType: "text/plain",
      bytes: 4, artifactUri: `product-artifact://${id.repeat(32)}`, preview: "note",
    });
    const props = {
      phase: "idle" as const, continuation: "NORMAL" as const, registry: new CommandRegistry(),
      onIntent: vi.fn(async () => true), onCancel: vi.fn(), onRequestReference: vi.fn(),
      onSearchReferences: vi.fn(async () => emptyReferenceSearch), registerReferenceInserter: vi.fn(),
      onStageLargePaste: source === "paste" ? stage : vi.fn(async () => undefined), onStageTextAttachment: stage,
      onDeleteAttachment: remove, onDraftChange: change,
    };
    const draft = (value: string): PromptDraft => ({
      version: 1, parts: [{ type: "text", text: value }], attachments: [artifact("c")], metadata: {},
    });
    const view = render(<ComposerPanel {...props} draftIdentity="task-a" draft={draft("A")} />);
    // jsdom has no ClipboardEvent; retain the browser's instanceof contract.
    class TestClipboardEvent extends Event {
      clipboardData = { files: [], getData: () => "note".repeat(5_000) };
    }
    if (source === "paste") vi.stubGlobal("ClipboardEvent", TestClipboardEvent);
    const upload = async () => {
      if (source === "file") {
        fireEvent.change(document.querySelector("input[data-attachment-input]")!, {
          target: { files: [new File(["note"], "note.txt", { type: "text/plain" })] },
        });
      } else {
        const editor = await screen.findByRole("textbox", { name: "任务输入" });
        fireEvent(editor, new TestClipboardEvent("paste", { bubbles: true, cancelable: true }));
      }
    };
    try {
      await upload();
      await waitFor(() => expect(stage).toHaveBeenCalledTimes(1));
      if (navigation === "unmount") {
        view.unmount();
        await act(async () => first.resolve(artifact("a")));
        expect(change).not.toHaveBeenCalled();
        expect(remove).toHaveBeenCalledExactlyOnceWith(artifact("a"));
        return;
      }
      view.rerender(<ComposerPanel {...props} draftIdentity="task-b" draft={draft("B")} />);
      const identity = navigation === "return" ? "task-a" : "task-b";
      if (navigation === "return") {
        view.rerender(<ComposerPanel {...props} draftIdentity={identity} draft={draft("A reopened")} />);
      }
      expect((screen.getByRole("button", { name: "发送" }) as HTMLButtonElement).disabled).toBe(false);
      await upload();
      await waitFor(() => expect(stage).toHaveBeenCalledTimes(2));
      await act(async () => first.resolve(artifact("a")));
      expect(change).not.toHaveBeenCalled();
      expect(remove).toHaveBeenCalledExactlyOnceWith(artifact("a"));
      expect((screen.getByRole("button", { name: "发送" }) as HTMLButtonElement).disabled).toBe(true);
      await act(async () => second.resolve(artifact("b")));
      expect(change).toHaveBeenLastCalledWith({
        ...draft(navigation === "return" ? "A reopened" : "B"), attachments: [artifact("c"), artifact("b")],
      });
      expect(remove).toHaveBeenCalledTimes(1);
      expect((screen.getByRole("button", { name: "发送" }) as HTMLButtonElement).disabled).toBe(false);
    } finally {
      if (source === "paste") vi.unstubAllGlobals();
    }
  });

  test("merges concurrently staged attachments without losing the earlier Host receipt", async () => {
    const firstFile = deferred<PromptAttachment | undefined>();
    const secondFile = deferred<PromptAttachment | undefined>();
    const onDraftChange = vi.fn();
    const first: PromptAttachment = {
      id: `product-artifact:${"a".repeat(32)}`,
      kind: "report",
      label: "verification.log",
      mediaType: "text/plain",
      bytes: 6,
      artifactUri: `product-artifact://${"a".repeat(32)}`,
      preview: "report",
    };
    const second: PromptAttachment = {
      id: `product-artifact:${"b".repeat(32)}`,
      kind: "report",
      label: "compiler.log",
      mediaType: "text/plain",
      bytes: 5,
      artifactUri: `product-artifact://${"b".repeat(32)}`,
      preview: "clean",
    };
    const stageTextAttachment = vi.fn()
      .mockReturnValueOnce(firstFile.promise)
      .mockReturnValueOnce(secondFile.promise);

    function StatefulComposer() {
      const [draft, setDraft] = useState<PromptDraft>({
        version: 1,
        parts: [],
        attachments: [],
        metadata: {},
      });
      return (
        <ComposerPanel
          phase="idle"
          continuation="NORMAL"
          registry={new CommandRegistry()}
          draft={draft}
          draftIdentity="concurrent-attachments"
          onIntent={vi.fn(async () => true)}
          onCancel={vi.fn()}
          onRequestReference={vi.fn()}
          onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
          registerReferenceInserter={vi.fn()}
          onStageLargePaste={vi.fn(async () => undefined)}
          onStageTextAttachment={stageTextAttachment}
          onDeleteAttachment={vi.fn(async () => undefined)}
          onDraftChange={(next) => {
            onDraftChange(next);
            setDraft(next);
          }}
        />
      );
    }

    render(<StatefulComposer />);
    const chooser = document.querySelector<HTMLInputElement>("input[data-attachment-input]");
    expect(chooser).not.toBeNull();
    fireEvent.change(chooser!, {
      target: { files: [new File(["report"], "verification.log", { type: "text/plain" })] },
    });
    fireEvent.change(chooser!, {
      target: { files: [new File(["clean"], "compiler.log", { type: "text/plain" })] },
    });

    await waitFor(() => expect(stageTextAttachment).toHaveBeenCalledTimes(2));
    await act(async () => firstFile.resolve(first));
    await waitFor(() => expect(onDraftChange).toHaveBeenLastCalledWith(
      expect.objectContaining({ attachments: [first] }),
    ));
    await act(async () => secondFile.resolve(second));
    await waitFor(() => expect(onDraftChange).toHaveBeenLastCalledWith(
      expect.objectContaining({ attachments: [first, second] }),
    ));
  });

  test("stages one selected attachment batch with four workers and preserves file order", async () => {
    const releases = Array.from({ length: 6 }, () => deferred<PromptAttachment | undefined>());
    const attachments = releases.map((_, index): PromptAttachment => ({
      id: `product-artifact:${String(index + 1).repeat(32)}`,
      kind: "report",
      label: `evidence-${String(index)}.log`,
      mediaType: "text/plain",
      bytes: 1,
      artifactUri: `product-artifact://${String(index + 1).repeat(32)}`,
      preview: String(index),
    }));
    const stageTextAttachment = vi.fn(({ label }: { readonly label: string }) => {
      const index = Number(label.match(/evidence-(\d+)/u)?.[1]);
      return releases[index]!.promise;
    });
    const onDraftChange = vi.fn();
    render(
      <ComposerPanel
        phase="idle"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{ version: 1, parts: [], attachments: [], metadata: {} }}
        draftIdentity="bounded-attachment-batch"
        onIntent={vi.fn(async () => true)}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={stageTextAttachment}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={onDraftChange}
      />,
    );

    const chooser = document.querySelector<HTMLInputElement>("input[data-attachment-input]");
    fireEvent.change(chooser!, {
      target: {
        files: attachments.map((attachment) =>
          new File([attachment.preview], attachment.label, { type: "text/plain" })),
      },
    });
    await waitFor(() => expect(stageTextAttachment).toHaveBeenCalledTimes(4));

    await act(async () => releases[2]!.resolve(attachments[2]));
    await waitFor(() => expect(stageTextAttachment).toHaveBeenCalledTimes(5));
    await act(async () => releases[0]!.resolve(attachments[0]));
    await waitFor(() => expect(stageTextAttachment).toHaveBeenCalledTimes(6));
    await act(async () => {
      releases[1]!.resolve(attachments[1]);
      releases[3]!.resolve(attachments[3]);
      releases[4]!.resolve(attachments[4]);
      releases[5]!.resolve(attachments[5]);
    });
    await waitFor(() => expect(onDraftChange).toHaveBeenLastCalledWith(
      expect.objectContaining({ attachments }),
    ));
  });

  test.each(["reading", "staging"] as const)("navigation stops queued files while %s without discarding saved attachments", async (phase) => {
    const reads = Array.from({ length: 6 }, () => deferred<ArrayBuffer>());
    const receipts = Array.from({ length: 6 }, () => deferred<PromptAttachment | undefined>());
    const artifacts = receipts.map((_, index): PromptAttachment => ({
      id: `product-artifact:${String(index).repeat(32)}`, kind: "report", label: `${index}.txt`,
      mediaType: "text/plain", bytes: 4, artifactUri: `product-artifact://${String(index).repeat(32)}`, preview: "note",
    }));
    const files = artifacts.map((artifact, index) => {
      const file = new File(["note"], artifact.label, { type: "text/plain" });
      vi.spyOn(file, "arrayBuffer").mockReturnValue(reads[index]!.promise);
      return file;
    });
    const stage = vi.fn(({ label }: { label: string }) => receipts[Number(label.split(".")[0])]!.promise);
    const remove = vi.fn(async () => undefined);
    const change = vi.fn();
    const props = {
      phase: "idle" as const, continuation: "NORMAL" as const, registry: new CommandRegistry(),
      onIntent: vi.fn(async () => true), onCancel: vi.fn(), onRequestReference: vi.fn(),
      onSearchReferences: vi.fn(async () => emptyReferenceSearch), registerReferenceInserter: vi.fn(),
      onStageLargePaste: vi.fn(async () => undefined), onStageTextAttachment: stage,
      onDeleteAttachment: remove, onDraftChange: change,
      draft: { version: 1 as const, parts: [], attachments: [], metadata: {} },
    };
    const view = render(<ComposerPanel {...props} draftIdentity="first" />);
    fireEvent.change(document.querySelector("input[data-attachment-input]")!, { target: { files } });
    const finishReads = async () => act(async () => {
      for (const read of reads) read.resolve(new ArrayBuffer(4));
    });
    if (phase === "staging") {
      await finishReads();
      await waitFor(() => expect(stage).toHaveBeenCalledTimes(4));
    }
    view.rerender(<ComposerPanel {...props} draftIdentity="second" />);
    if (phase === "reading") await finishReads();
    await act(async () => receipts.forEach((receipt, index) => receipt.resolve(artifacts[index])));
    expect(stage).toHaveBeenCalledTimes(phase === "staging" ? 4 : 0);
    expect(remove).toHaveBeenCalledTimes(phase === "staging" ? 4 : 0);
    if (phase === "staging") {
      for (const artifact of artifacts.slice(0, 4)) expect(remove).toHaveBeenCalledWith(artifact);
    }
    expect(files[4]!.arrayBuffer).not.toHaveBeenCalled();
    expect(files[5]!.arrayBuffer).not.toHaveBeenCalled();
    expect(change).not.toHaveBeenCalled();
  });

  test("keeps readable files when one attachment in the batch cannot be prepared", async () => {
    const accepted: PromptAttachment = {
      id: `product-artifact:${"e".repeat(32)}`,
      kind: "report",
      label: "accepted.log",
      mediaType: "text/plain",
      bytes: 8,
      artifactUri: `product-artifact://${"e".repeat(32)}`,
      preview: "accepted",
    };
    const onDraftChange = vi.fn();
    render(
      <ComposerPanel
        phase="idle"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{ version: 1, parts: [], attachments: [], metadata: {} }}
        draftIdentity="partial-attachment-batch"
        onIntent={vi.fn(async () => true)}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(async () => accepted)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={onDraftChange}
      />,
    );

    const unreadable = new File(["unreadable"], "unreadable.log", { type: "text/plain" });
    Object.defineProperty(unreadable, "arrayBuffer", {
      value: async () => Promise.reject(new Error("fixture read failure")),
    });
    const chooser = document.querySelector<HTMLInputElement>("input[data-attachment-input]");
    fireEvent.change(chooser!, {
      target: {
        files: [
          unreadable,
          new File(["accepted"], "accepted.log", { type: "text/plain" }),
        ],
      },
    });

    await waitFor(() => expect(onDraftChange).toHaveBeenLastCalledWith(
      expect.objectContaining({ attachments: [accepted] }),
    ));
    expect(screen.getByRole("alert").textContent)
      .toBe("有 1 个附件无法读取，其他附件已保留。");
  });

  test("does not stage files beyond the remaining attachment capacity and explains the omission", async () => {
    const existing = Array.from({ length: 31 }, (_, index): PromptAttachment => ({
      id: `product-artifact:${index.toString(16).padStart(32, "0")}`,
      kind: "report",
      label: `existing-${String(index)}.log`,
      mediaType: "text/plain",
      bytes: 1,
      artifactUri: `product-artifact://${index.toString(16).padStart(32, "0")}`,
      preview: "x",
    }));
    const accepted: PromptAttachment = {
      id: `product-artifact:${"f".repeat(32)}`,
      kind: "report",
      label: "first.log",
      mediaType: "text/plain",
      bytes: 1,
      artifactUri: `product-artifact://${"f".repeat(32)}`,
      preview: "1",
    };
    const stageTextAttachment = vi.fn(async () => accepted);
    render(
      <ComposerPanel
        phase="idle"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{ version: 1, parts: [], attachments: existing, metadata: {} }}
        draftIdentity="attachment-capacity"
        onIntent={vi.fn(async () => true)}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={stageTextAttachment}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={vi.fn()}
      />,
    );

    const chooser = document.querySelector<HTMLInputElement>("input[data-attachment-input]");
    fireEvent.change(chooser!, {
      target: {
        files: [
          new File(["1"], "first.log", { type: "text/plain" }),
          new File(["2"], "second.log", { type: "text/plain" }),
          new File(["3"], "third.log", { type: "text/plain" }),
        ],
      },
    });

    await waitFor(() => expect(stageTextAttachment).toHaveBeenCalledTimes(1));
    expect(screen.getByRole("status").textContent)
      .toBe("最多保留 32 个附件，另有 2 个未添加。");
  });

  test("routes dropped and clipboard files through the same Host-backed attachment seam", async () => {
    const onStageTextAttachment = vi.fn(async ({ label, mediaType, bytes }) => ({
      id: `product-artifact:${label === "drop.log" ? "c".repeat(32) : "d".repeat(32)}`,
      kind: "report" as const,
      label,
      mediaType,
      bytes: bytes.byteLength,
      artifactUri: `product-artifact://${label === "drop.log" ? "c".repeat(32) : "d".repeat(32)}`,
      preview: new TextDecoder().decode(bytes),
    }));
    const onDraftChange = vi.fn();
    render(
      <ComposerPanel
        phase="idle"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{ version: 1, parts: [], attachments: [], metadata: {} }}
        draftIdentity="drop-and-paste"
        onIntent={vi.fn(async () => true)}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={onStageTextAttachment}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={onDraftChange}
      />,
    );

    const composer = document.querySelector<HTMLElement>("section[aria-label='任务输入']");
    expect(composer).not.toBeNull();
    const dropped = new File(["drop evidence"], "drop.log", { type: "text/plain" });
    fireEvent.dragEnter(composer!, { dataTransfer: { types: ["Files"], files: [dropped] } });
    expect(screen.getByRole("status").textContent).toContain("松开以添加文本或报告");
    fireEvent.drop(composer!, { dataTransfer: { types: ["Files"], files: [dropped] } });
    await waitFor(() => expect(onStageTextAttachment).toHaveBeenCalledWith(expect.objectContaining({
      label: "drop.log",
      mediaType: "text/plain",
    })));
    expect(screen.queryByText("松开以添加文本或报告")).toBeNull();

    const pasted = new File(["paste evidence"], "paste.txt", { type: "text/plain" });
    fireEvent.paste(screen.getByRole("textbox", { name: "任务输入" }), {
      clipboardData: { files: [pasted] },
    });
    await waitFor(() => expect(onStageTextAttachment).toHaveBeenCalledWith(expect.objectContaining({
      label: "paste.txt",
      mediaType: "text/plain",
    })));
    expect(onStageTextAttachment).toHaveBeenCalledTimes(2);
    expect(onDraftChange).toHaveBeenCalledTimes(2);
  });

  test("dismisses the file drop target when attachment preparation makes the Composer busy", async () => {
    const staged = deferred<PromptAttachment | undefined>();
    render(
      <ComposerPanel
        phase="idle"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{ version: 1, parts: [], attachments: [], metadata: {} }}
        draftIdentity="drop-disabled-during-stage"
        onIntent={vi.fn(async () => true)}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(() => staged.promise)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={vi.fn()}
      />,
    );

    const composer = document.querySelector<HTMLElement>("section[aria-label='任务输入']");
    const chooser = document.querySelector<HTMLInputElement>("input[data-attachment-input]");
    const file = new File(["evidence"], "evidence.log", { type: "text/plain" });
    fireEvent.dragEnter(composer!, { dataTransfer: { types: ["Files"], files: [file] } });
    expect(screen.getByText("松开以添加文本或报告")).toBeTruthy();

    fireEvent.change(chooser!, { target: { files: [file] } });
    await waitFor(() => expect(screen.queryByText("松开以添加文本或报告")).toBeNull());
    await act(async () => staged.resolve(undefined));
  });

  test("keeps an inspected task draftable while routing the primary action back to the running task", async () => {
    const onIntent = vi.fn(async () => true);
    const onOpen = vi.fn();
    render(
      <ComposerPanel
        phase="idle"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{
          version: 1,
          parts: [{ type: "text", text: "准备下一步检查" }],
          attachments: [],
          metadata: {},
        }}
        draftIdentity="background-task"
        backgroundTask={{ title: "修复订单重试语义", phase: "running", onOpen }}
        onIntent={onIntent}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(async () => undefined)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={vi.fn()}
      />,
    );

    expect(screen.getByText("“修复订单重试语义”仍在运行；你可以先为当前任务准备输入。"))
      .toBeTruthy();
    expect(screen.queryByRole("button", { name: "发送" })).toBeNull();
    await userEvent.click(screen.getByRole("button", { name: "打开该任务" }));
    expect(onOpen).toHaveBeenCalledOnce();
    expect(onIntent).not.toHaveBeenCalled();
  });

  test("keeps the background task visible while allowing a Java-admitted parallel task", async () => {
    const onIntent = vi.fn(async () => true);
    const onOpen = vi.fn();
    render(
      <ComposerPanel
        phase="idle"
        continuation="NORMAL"
        registry={new CommandRegistry()}
        draft={{
          version: 1,
          parts: [{ type: "text", text: "并行检查另一个修复" }],
          attachments: [],
          metadata: {},
        }}
        draftIdentity="parallel-background-task"
        backgroundTask={{ title: "修复订单重试语义", phase: "running", onOpen }}
        backgroundTaskBlocksSubmission={false}
        onIntent={onIntent}
        onCancel={vi.fn()}
        onRequestReference={vi.fn()}
        onSearchReferences={vi.fn(async () => emptyReferenceSearch)}
        registerReferenceInserter={vi.fn()}
        onStageLargePaste={vi.fn(async () => undefined)}
        onStageTextAttachment={vi.fn(async () => undefined)}
        onDeleteAttachment={vi.fn(async () => undefined)}
        onDraftChange={vi.fn()}
      />,
    );

    expect(screen.getByText("“修复订单重试语义”仍在运行；当前任务可并行处理。"))
      .toBeTruthy();
    expect(screen.getByRole("button", { name: "打开该任务" })).toBeTruthy();
    await userEvent.click(screen.getByRole("button", { name: "发送" }));
    await waitFor(() => expect(onIntent).toHaveBeenCalledWith(expect.objectContaining({ type: "send" })));
    expect(onOpen).not.toHaveBeenCalled();
  });
});

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((accept, decline) => {
    resolve = accept;
    reject = decline;
  });
  return { promise, resolve, reject };
}

function modelProfile(
  profileId: string,
  model: string,
  input: string,
  cacheRead: string,
  output: string,
  reasoningEffort = "high",
) {
  return {
    profileId,
    provider: "deepseek",
    model,
    reasoningEffort,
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

const emptyReferenceSearch = {
  references: [],
  coverage: "COMPLETE" as const,
  totalMatches: 0,
  truncated: false,
  truncationReasons: [],
};
