import type { TerminalSnapshot } from "@ohyusu/longo-app-client/client";
import { act, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { loadProductI18n, ProductI18nProvider } from "@/product/i18n/product-i18n";
import type { TerminalPanelActions } from "@/product/terminal/terminal-panel";
import { TerminalPanel } from "@/product/terminal/terminal-panel";

const xterm = vi.hoisted(() => ({
  instances: [] as Array<{
    readonly writes: string[];
    readonly input: (data: string) => void;
    readonly write: ReturnType<typeof vi.fn>;
    readonly focus: ReturnType<typeof vi.fn>;
  }>,
}));

vi.mock("@xterm/addon-fit", () => ({
  FitAddon: class {
    fit() {}
  },
}));

vi.mock("@xterm/xterm", () => ({
  Terminal: class {
    readonly cols = 80;
    readonly rows = 24;
    readonly writes: string[] = [];
    readonly write = vi.fn((value: string) => this.writes.push(value));
    readonly writeln = vi.fn((value: string) => this.writes.push(`${value}\n`));
    readonly focus = vi.fn();

    constructor() {
      xterm.instances.push(this);
    }

    loadAddon() {}
    open() {}
    reset() { this.writes.length = 0; }
    dispose() {}
    input = (_data: string) => {};
    onData(handler: (data: string) => void) { this.input = handler; return { dispose() {} }; }
  },
}));

class TestResizeObserver {
  observe() {}
  disconnect() {}
  unobserve() {}
}

const terminal: TerminalSnapshot = {
  terminalId: "terminal-1",
  sessionId: "session-1",
  title: "zsh",
  status: "RUNNING",
  outputCursor: 8,
  exitCode: -1,
};

describe("TerminalPanel", () => {
  beforeEach(() => {
    xterm.instances.length = 0;
    vi.stubGlobal("ResizeObserver", TestResizeObserver);
  });

  afterEach(() => vi.unstubAllGlobals());

  test.each(["open-first", "close-first"])("retains a concurrently opened terminal when closing the old one (%s)", async (order) => {
    const actions = terminalActions();
    const old = { ...terminal, terminalId: "A", title: "old" };
    const next = { ...terminal, terminalId: "B", title: "new" };
    actions.listTerminals.mockResolvedValue({ terminals: [old] });
    const readTerminal = vi.fn(async (id: string) => ({ terminal: id === "A" ? old : next, output: "", nextCursor: 8, truncated: false }));
    let opened!: (value: Awaited<ReturnType<TerminalPanelActions["openTerminal"]>>) => void;
    let closed!: (value: Awaited<ReturnType<TerminalPanelActions["closeTerminal"]>>) => void;
    actions.openTerminal.mockImplementation(() => new Promise((resolve) => { opened = resolve; }));
    actions.closeTerminal.mockImplementation(() => new Promise((resolve) => { closed = resolve; }));
    render(<TerminalPanel sessionId="session-1" actions={{ ...actions, readTerminal }} onClose={vi.fn()} />);
    await screen.findByRole("tab", { name: "old" });
    await userEvent.click(screen.getByRole("button", { name: "新建终端" }));
    await userEvent.click(screen.getByRole("button", { name: "结束当前终端" }));
    const open = () => act(async () => opened({ terminal: next, output: "", nextCursor: 8, truncated: false }));
    const close = () => act(async () => closed({ terminalId: "A", closed: true }));
    if (order === "open-first") { await open(); await close(); } else { await close(); await open(); }
    expect(screen.getByRole("tab", { name: "new" }).getAttribute("aria-selected")).toBe("true");
    expect(screen.queryByRole("tab", { name: "old" })).toBeNull();
    expect(actions.closeTerminal).toHaveBeenCalledExactlyOnceWith("A");
  });

  test.each(["refused", "lost"])("stops queued Enter after a %s write", async (failure) => {
    const actions = terminalActions();
    actions.listTerminals.mockResolvedValue({ terminals: [terminal] });
    const writeTerminal = vi.fn(async (terminalId: string, data: string) => {
      if (data === "middle" && failure === "lost") throw new Error("lost");
      return { terminalId, accepted: data !== "middle" };
    });
    render(<TerminalPanel sessionId="session-1" actions={{ ...actions, writeTerminal }} onClose={vi.fn()} />);
    await screen.findByRole("tab", { name: "zsh" });
    await act(async () => {
      for (const text of ["first", "middle", "\r"]) xterm.instances[0]!.input(text);
    });
    expect(writeTerminal.mock.calls.map(([, value]) => value)).toEqual(["first", "middle"]);
    await userEvent.click(screen.getByRole("button", { name: /恢复输入/u }));
    await act(async () => xterm.instances[0]!.input("manual"));
    expect(writeTerminal.mock.calls.map(([, value]) => value)).toEqual(["first", "middle", "manual"]);
  });

  test("reselecting the current finished terminal preserves its rendered output", async () => {
    const actions = terminalActions();
    const finished: TerminalSnapshot = { ...terminal, status: "EXITED", exitCode: 0 };
    actions.listTerminals.mockResolvedValue({ terminals: [finished] });
    const readTerminal = vi.fn(async () => ({
      terminal: finished, output: "finished", nextCursor: 8, truncated: false,
    }));
    render(<TerminalPanel sessionId="session-1" actions={{ ...actions, readTerminal }} onClose={vi.fn()} />);
    await waitFor(() => expect(xterm.instances[0]?.writes).toContain("finished"));
    await userEvent.click(screen.getByRole("tab", { name: "zsh" }));
    expect(xterm.instances[0]?.writes).toContain("finished");
    expect(readTerminal).toHaveBeenCalledTimes(1);
  });

  test("preserves terminal output when locale changes before the terminal list returns", async () => {
    await loadProductI18n("en-US");
    const actions = terminalActions();
    const finished: TerminalSnapshot = { ...terminal, status: "EXITED", exitCode: 0 };
    let returnList!: (value: Awaited<ReturnType<TerminalPanelActions["listTerminals"]>>) => void;
    let returnRead!: (value: Awaited<ReturnType<TerminalPanelActions["readTerminal"]>>) => void;
    const pendingList = new Promise<Awaited<ReturnType<TerminalPanelActions["listTerminals"]>>>((resolve) => {
      returnList = resolve;
    });
    const pendingRead = new Promise<Awaited<ReturnType<TerminalPanelActions["readTerminal"]>>>((resolve) => {
      returnRead = resolve;
    });
    actions.listTerminals.mockResolvedValueOnce({ terminals: [finished] }).mockReturnValue(pendingList);
    const readTerminal = vi.fn((_id: string, cursor: number) => cursor === 0
      ? Promise.resolve({ terminal: finished, output: "finished", nextCursor: 8, truncated: false })
      : pendingRead);
    const stableActions = { ...actions, readTerminal };
    const onClose = vi.fn();
    const { rerender } = render(
      <ProductI18nProvider locale="zh-CN">
        <TerminalPanel sessionId="session-1" actions={stableActions} onClose={onClose} />
      </ProductI18nProvider>,
    );
    await waitFor(() => expect(xterm.instances.at(-1)?.writes).toContain("finished"));

    rerender(
      <ProductI18nProvider locale="en-US">
        <TerminalPanel sessionId="session-1" actions={stableActions} onClose={onClose} />
      </ProductI18nProvider>,
    );
    await act(async () => returnRead({
      terminal: finished, output: "", nextCursor: 8, truncated: false,
    }));
    await act(async () => returnList({ terminals: [finished] }));

    expect(screen.getByRole("button", { name: "New terminal" })).toBeTruthy();
    expect(screen.getByRole("tab", { name: "zsh" }).getAttribute("aria-selected")).toBe("true");
    expect(xterm.instances.at(-1)?.writes).toContain("finished");
  });

  test("keeps terminal creation explicit and scopes lifecycle calls to the task", async () => {
    const actions = terminalActions();
    render(<TerminalPanel sessionId="session-1" actions={actions} onClose={vi.fn()} />);

    expect(await screen.findByRole("button", { name: "打开任务终端" })).toBeTruthy();
    expect(actions.listTerminals).toHaveBeenCalledWith("session-1");
    expect(actions.openTerminal).not.toHaveBeenCalled();

    await userEvent.click(screen.getByRole("button", { name: "打开任务终端" }));
    await waitFor(() => expect(actions.openTerminal).toHaveBeenCalledWith("session-1", 80, 24));
    expect((await screen.findByRole("tab", { name: "zsh" })).getAttribute("aria-selected"))
      .toBe("true");
    expect(xterm.instances[0]?.writes).toContain("ready\r\n");
    expect(xterm.instances[0]?.focus).toHaveBeenCalled();

    await userEvent.click(screen.getByRole("button", { name: "结束当前终端" }));
    await waitFor(() => expect(actions.closeTerminal).toHaveBeenCalledWith("terminal-1"));
    expect(screen.getByRole("button", { name: "打开任务终端" })).toBeTruthy();
  });
});

function terminalActions(): TerminalPanelActions & {
  readonly listTerminals: ReturnType<typeof vi.fn>;
  readonly openTerminal: ReturnType<typeof vi.fn>;
  readonly closeTerminal: ReturnType<typeof vi.fn>;
} {
  return {
    listTerminals: vi.fn(async () => ({ terminals: [] })),
    openTerminal: vi.fn(async () => ({
      terminal,
      output: "ready\r\n",
      nextCursor: 8,
      truncated: false,
    })),
    readTerminal: vi.fn(async () => ({
      terminal,
      output: "",
      nextCursor: 8,
      truncated: false,
    })),
    writeTerminal: vi.fn(async (terminalId: string) => ({ terminalId, accepted: true })),
    resizeTerminal: vi.fn(async (terminalId: string, columns: number, rows: number) => ({
      terminalId,
      columns,
      rows,
      accepted: true,
    })),
    closeTerminal: vi.fn(async (terminalId: string) => ({ terminalId, closed: true })),
  };
}
