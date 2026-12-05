import type { PendingRunInputView } from "@ohyusu/longo-app-client/projection";
import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, test, vi } from "vitest";
import { PendingInputDock } from "@/product/composer/pending-input-dock";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";

describe("PendingInputDock", () => {
  test("shows only authority-confirmed pending inputs with placement and truncation facts", async () => {
    const inputs: readonly PendingRunInputView[] = [{
      id: "msg_steer_1",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-17T00:00:00Z",
      placement: "steering",
      status: "pending",
      preview: "先不要改公开 API",
      truncated: false,
      unsafeCharactersReplaced: false,
    }, {
      id: "msg_follow_up_1",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-17T00:00:01Z",
      placement: "follow-up",
      status: "pending",
      preview: "完成后检查同类问题",
      truncated: true,
      unsafeCharactersReplaced: false,
    }];

    const view = render(
      <ProductI18nProvider locale="zh-CN">
        <PendingInputDock inputs={inputs} allowPromote />
      </ProductI18nProvider>,
    );

    expect(screen.getByRole("region", { name: "待处理输入" })).toBeTruthy();
    expect(screen.getByRole("status").textContent).toBe("2 条待处理输入");
    expect(screen.getByText("本轮引导")).toBeTruthy();
    expect(screen.getByText("后续任务")).toBeTruthy();
    expect(screen.getByText("先不要改公开 API")).toBeTruthy();
    expect(screen.getByText(/完整内容已安全保留/u)).toBeTruthy();
    expect(screen.getAllByRole("button", { name: "编辑待处理输入" }))
      .toHaveLength(2);
    expect(screen.getByRole("button", { name: "改为下一步采用" })).toBeTruthy();
    expect(screen.getAllByRole("button", { name: "丢弃" })).toHaveLength(2);

    view.rerender(
      <ProductI18nProvider locale="en-US">
        <PendingInputDock inputs={inputs.slice(0, 1)} />
      </ProductI18nProvider>,
    );
    expect(await screen.findByRole("region", { name: "Pending inputs" })).toBeTruthy();
    expect(screen.getByRole("status").textContent)
      .toBe("1 retained input");
  });

  test("renders nothing without an authoritative pending input", () => {
    const { container } = render(<PendingInputDock inputs={[]} />);
    expect(container.textContent).toBe("");
  });

  test("distinguishes a retained follow-up from an unapplied steer", () => {
    const base: PendingRunInputView = {
      id: "msg_paused",
      sessionId: "session_1",
      runId: "run_stopped",
      occurredAt: "2026-08-17T00:00:00Z",
      placement: "follow-up",
      status: "paused",
      revision: 3,
      preview: "Run the broad verification",
      truncated: false,
      unsafeCharactersReplaced: false,
    };
    render(
      <ProductI18nProvider locale="en-US">
        <PendingInputDock inputs={[base, {
          ...base,
          id: "msg_not_applied",
          placement: "steering",
          status: "not-applied",
          preview: "Keep the public API stable",
        }]} />
      </ProductI18nProvider>,
    );

    expect(screen.getByText("Run stopped; follow-up retained")).toBeTruthy();
    expect(screen.getAllByText("Not applied to the stopped run")).toHaveLength(2);
  });

  test("routes editable actions by exact retained identity and confirms discard", async () => {
    const input: PendingRunInputView = {
      id: "msg_actionable",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-17T00:00:00Z",
      placement: "follow-up",
      status: "pending",
      revision: 7,
      preview: "Run targeted verification",
      truncated: false,
      unsafeCharactersReplaced: false,
    };
    const onEdit = vi.fn(async () => {});
    const onPromote = vi.fn(async () => {});
    const onDiscard = vi.fn(async () => {});
    render(
      <ProductI18nProvider locale="en-US">
        <PendingInputDock
          inputs={[input]}
          allowPromote
          onEdit={onEdit}
          onPromote={onPromote}
          onDiscard={onDiscard}
        />
      </ProductI18nProvider>,
    );

    await userEvent.click(screen.getByRole("button", { name: "Edit retained input" }));
    await waitFor(() => expect(onEdit).toHaveBeenCalledWith(input));
    await userEvent.click(screen.getByRole("button", { name: "Apply next" }));
    await waitFor(() => expect(onPromote).toHaveBeenCalledWith(input));
    await userEvent.click(screen.getByRole("button", { name: "Discard" }));
    expect(screen.getByRole("dialog")).toBeTruthy();
    await userEvent.click(within(screen.getByRole("dialog"))
      .getByRole("button", { name: "Discard" }));
    await waitFor(() => expect(onDiscard).toHaveBeenCalledWith(input));
  });

  test("refresh only reads and shares the pending-operation guard", async () => {
    const input: PendingRunInputView = {
      id: "input-original", sessionId: "session-original", runId: "run-original",
      occurredAt: "2026-11-18T00:00:00Z", placement: "follow-up", status: "pending",
      revision: 7, preview: "Original retained input", truncated: false, unsafeCharactersReplaced: false,
    };
    let finishMutation!: () => void;
    let finishRead!: () => void;
    const mutation = new Promise<void>((resolve) => { finishMutation = resolve; });
    const reading = new Promise<void>((resolve) => { finishRead = resolve; });
    const onPromote = vi.fn(() => mutation);
    const onRefresh = vi.fn(() => reading);
    const onDiscard = vi.fn(async () => {});
    render(<ProductI18nProvider locale="en-US">
      <PendingInputDock inputs={[input]} allowPromote
        onPromote={onPromote} onDiscard={onDiscard} onRefresh={onRefresh} />
    </ProductI18nProvider>);
    const promote = () => screen.getByRole("button", { name: "Apply next" }) as HTMLButtonElement;
    const refresh = () => screen.getByRole("button", { name: "Refresh inputs" }) as HTMLButtonElement;
    try {
      act(() => { fireEvent.click(promote()); fireEvent.click(promote()); fireEvent.click(refresh()); });
      expect(onPromote).toHaveBeenCalledExactlyOnceWith(input);
      expect(onRefresh).not.toHaveBeenCalled();
      expect(refresh().disabled).toBe(true);
      await act(async () => finishMutation());
      expect(refresh().disabled).toBe(false);
      act(() => { fireEvent.click(refresh()); fireEvent.click(refresh()); fireEvent.click(promote()); });
      expect(onRefresh).toHaveBeenCalledTimes(1);
      expect(onPromote).toHaveBeenCalledTimes(1);
      expect(onDiscard).not.toHaveBeenCalled();
      expect(promote().disabled).toBe(true);
      await act(async () => finishRead());
      expect(promote().disabled).toBe(false);
    } finally {
      await act(async () => { finishMutation(); finishRead(); });
    }
  });

  test("does not offer steering when the authoritative run cannot accept it", () => {
    const input: PendingRunInputView = {
      id: "msg_waiting_for_approval",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-17T00:00:00Z",
      placement: "follow-up",
      status: "pending",
      preview: "完成批准后再运行广泛验证",
      truncated: false,
      unsafeCharactersReplaced: false,
    };

    render(
      <ProductI18nProvider locale="zh-CN">
        <PendingInputDock inputs={[input]} allowPromote={false} />
      </ProductI18nProvider>,
    );

    expect(screen.getByText("后续任务")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "改为下一步采用" })).toBeNull();
  });
});
