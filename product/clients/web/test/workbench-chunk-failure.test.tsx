import type { ApprovalRow } from "@ohyusu/longo-app-client/projection";
import type { PromptDraft } from "@ohyusu/longo-app-client/prompt";
import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { Component, useState, type ReactNode } from "react";
import { expect, test, vi } from "vitest";
import { CommandRegistry } from "@/foundation/commands/command-registry";
import { MarkdownView } from "@/foundation/markdown/markdown-view";
import { AttentionDock } from "@/product/approval/attention-dock";
import { ComposerPanel } from "@/product/composer/composer-panel";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { reusableProductSubmissionId, withProductSubmissionIdentity } from "@/product/state/product-state";

const failures = vi.hoisted(() => ({ menu: 1, editor: 1, markdown: 1, markdownReads: 0 }));
// Reject each actual component's lazy load once; subsequent imports resolve to
// the real menu/editor so the test exercises business actions after recovery.
vi.mock("@/foundation/ui/action-menu", async (original) => {
  const actual = await original<typeof import("@/foundation/ui/action-menu")>();
  return { get ActionMenu() {
    if (failures.menu-- > 0) throw new Error("Menu chunk unavailable");
    return actual.ActionMenu;
  } };
});
vi.mock("@/foundation/composer/prompt-editor", async (original) => {
  const actual = await original<typeof import("@/foundation/composer/prompt-editor")>();
  return { get PromptEditor() {
    if (failures.editor-- > 0) throw new Error("Editor chunk unavailable");
    return actual.PromptEditor;
  } };
});
vi.mock("@/foundation/markdown/markdown-renderer", () => ({
  get default() {
    failures.markdownReads++;
    if (failures.markdown > 0) throw new Error("Markdown chunk unavailable");
    return ({ markdown }: { markdown: string }) => <article data-rendered-markdown>{markdown}</article>;
  },
}));

class CatchUnexpectedError extends Component<{ children: ReactNode }, { failed: boolean }> {
  override state = { failed: false };
  static getDerivedStateFromError() { return { failed: true }; }
  override render() {
    return this.state.failed ? <p role="alert">Component tree lost</p> : this.props.children;
  }
}

test("approval menu load failure preserves the current approval and retries without granting authority", async () => {
  const onApprove = vi.fn();
  const onDeny = vi.fn(async () => true);
  const surface = (approvalId: string) => <CatchUnexpectedError><ProductI18nProvider locale="zh-CN">
    <input aria-label="Unsent draft" defaultValue="Retain unsent work" />
    <AttentionDock approvals={[approval(approvalId)]} pendingDecision={undefined}
      onApprove={onApprove} onDeny={onDeny} />
  </ProductI18nProvider></CatchUnexpectedError>;
  const view = render(surface("a1"));
  await screen.findByRole("button", { name: "重新加载：查看可复用授权选项" });
  expect((screen.getByRole("textbox", { name: "Unsent draft" }) as HTMLInputElement).value).toBe("Retain unsent work");
  view.rerender(surface("a2"));
  await userEvent.click(screen.getByRole("button", { name: "重新加载：查看可复用授权选项" }));
  const trigger = await screen.findByRole("button", { name: "查看可复用授权选项" });
  expect(onApprove).not.toHaveBeenCalled();
  expect(onDeny).not.toHaveBeenCalled();
  await userEvent.click(trigger);
  await userEvent.click(await screen.findByRole("menuitem", { name: /本次运行记住此命令/u }));
  expect(onApprove).toHaveBeenCalledExactlyOnceWith("a2", "SESSION", "用户允许本次应用运行期间复用此授权");
});

test("editor load retry preserves the exact draft and retained request identity until explicit submission", async () => {
  const originalDraft = withProductSubmissionIdentity({
    version: 1, parts: [{ type: "text", text: "Retain the original request" }], attachments: [],
    metadata: { purpose: "recovery" },
  }, "input-retained", "session-retained", "profile-retained");
  const registry = new CommandRegistry();
  const onIntent = vi.fn(async (_intent: { draft: PromptDraft }) => false);
  let currentDraft = originalDraft;
  function Host() {
    const [draft, setDraft] = useState(originalDraft);
    currentDraft = draft;
    return <CatchUnexpectedError><ProductI18nProvider locale="zh-CN">
      <ComposerPanel phase="idle" continuation="NORMAL" registry={registry} draft={draft}
        draftIdentity="session-retained" onIntent={onIntent} onCancel={vi.fn()}
        onRequestReference={vi.fn()} registerReferenceInserter={vi.fn()}
        onSearchReferences={async () => ({ references: [], coverage: "COMPLETE",
          totalMatches: 0, truncated: false, truncationReasons: [] })}
        onStageLargePaste={async () => undefined} onStageTextAttachment={async () => undefined}
        onDeleteAttachment={async () => undefined} onDraftChange={setDraft} />
    </ProductI18nProvider></CatchUnexpectedError>;
  }
  render(<Host />);
  const retry = await screen.findByRole("button", { name: "重新加载：任务输入" });
  expect(screen.getByText("Retain the original request")).toBeTruthy();
  expect(currentDraft).toEqual(originalDraft);
  expect(onIntent).not.toHaveBeenCalled();
  await userEvent.click(retry);
  const editor = await screen.findByRole("textbox", { name: "任务输入" });
  expect(editor.textContent).toBe("Retain the original request");
  expect(reusableProductSubmissionId(currentDraft)).toBe("input-retained");
  expect(currentDraft.metadata).toEqual(originalDraft.metadata);
  expect(onIntent).not.toHaveBeenCalled();
  fireEvent.click(document.querySelector('button[data-composer-action="send"]')!);
  await waitFor(() => expect(onIntent).toHaveBeenCalledOnce());
  expect(onIntent.mock.calls[0]![0].draft).toEqual(originalDraft);
});

test("a failed Markdown module keeps source text readable and a later mount can load it", async () => {
  const text = "**Retain the complete answer**";
  const surface = (key: string) => <CatchUnexpectedError><MarkdownView key={key} markdown={text} /></CatchUnexpectedError>;
  const view = render(surface("initial"));
  await act(async () => { await vi.dynamicImportSettled(); });
  await waitFor(() => expect(failures.markdownReads).toBeGreaterThan(0));
  expect(screen.getByText(text)).toBeTruthy();
  expect(screen.queryByText("Component tree lost")).toBeNull();
  failures.markdown = 0;
  view.rerender(surface("retry"));
  await waitFor(() => expect(document.querySelector("[data-rendered-markdown]")?.textContent).toBe(text));
});

function approval(approvalId: string): ApprovalRow {
  return {
    id: "approval:" + approvalId, kind: "approval", sessionId: "session_1", runId: "run_1",
    occurredAt: "2026-08-16T10:00:00Z", approvalId, toolCallId: "call_" + approvalId,
    toolName: "run_command", title: "Run command", command: '{"argv":["mvn","test"]}',
    effect: "LOCAL_COMMAND", scope: "workspace", expiresAt: "2026-08-16T10:01:00Z",
    argumentsSha256: "a".repeat(64), summary: "$ mvn test", targets: ["cwd: ."], cautions: [],
    sessionGrant: { scopeId: "grant_" + "b".repeat(32), kind: "EXACT_CALL",
      label: "This exact call", lifetime: "RUNTIME_SESSION" },
    status: "pending", executionStatus: "waiting",
  };
}
