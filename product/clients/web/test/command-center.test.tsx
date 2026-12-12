import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, test, vi } from "vitest";
import { CommandRegistry } from "@/foundation/commands/command-registry";
import { CommandCenter } from "@/product/command/command-center";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { createWorkbenchFixture } from "@/projection/fixtures/workbench-fixture";

describe("CommandCenter", () => {
  test.each([{ isComposing: true }, { keyCode: 229 }])("does not navigate or execute commands during IME composition (%j)", async (composition) => {
    const registry = new CommandRegistry();
    const first = vi.fn();
    const second = vi.fn();
    registry.register({ id: "session.new", label: "First command", enabled: () => true, execute: first });
    registry.register({ id: "review.open", label: "Second command", enabled: () => true, execute: second });
    const close = vi.fn();
    render(<ProductI18nProvider locale="zh-CN">
      <CommandCenter registry={registry} open onOpenChange={close} recentTasks={[]}
        searchTasks={async () => ({ matches: [], totalMatches: 0, truncated: false })}
        searchReferences={async () => ({ references: [], coverage: "COMPLETE",
          totalMatches: 0, truncated: false, truncationReasons: [] })}
        canOpenOtherProjects onOpenTask={vi.fn()} onSelectReference={vi.fn()} />
    </ProductI18nProvider>);
    const input = screen.getByRole("combobox");
    const originalSelection = input.getAttribute("aria-activedescendant");
    fireEvent.keyDown(input, { key: "ArrowDown", ...composition });
    expect(input.getAttribute("aria-activedescendant")).toBe(originalSelection);
    fireEvent.keyDown(input, { key: "Enter", ...composition });
    await Promise.resolve();
    expect(close).not.toHaveBeenCalled();
    expect(first).not.toHaveBeenCalled();
    expect(second).not.toHaveBeenCalled();
    fireEvent.keyDown(input, { key: "Enter" });
    await waitFor(() => expect(first).toHaveBeenCalledOnce());
    expect(second).not.toHaveBeenCalled();
  });


  test("reports a failed file-only search instead of an authoritative empty result", async () => {
    const searchTasks = vi.fn(async () => ({ matches: [], totalMatches: 0, truncated: false }));
    const searchReferences = vi.fn(async () => {
      throw new Error("workspace search unavailable");
    });
    render(
      <ProductI18nProvider locale="zh-CN">
        <CommandCenter
          registry={new CommandRegistry()}
          open
          onOpenChange={vi.fn()}
          recentTasks={[]}
          searchTasks={searchTasks}
          searchReferences={searchReferences}
          canOpenOtherProjects
          onOpenTask={vi.fn()}
          onSelectReference={vi.fn()}
        />
      </ProductI18nProvider>,
    );

    await userEvent.type(screen.getByRole("combobox"), "@Absent");
    expect(await screen.findByText("暂时无法完成搜索")).toBeTruthy();
    expect(screen.queryByText("没有匹配的任务、文件或操作")).toBeNull();
    expect(searchTasks).not.toHaveBeenCalled();
    expect(searchReferences).toHaveBeenLastCalledWith("Absent");
  });
  test("clears retained results when a refined search fails", async () => {
    const previous = {
      id: `workspace-ref:${"3".repeat(64)}`, type: "file" as const,
      label: "OrderService.java", path: "src/OrderService.java",
    };
    const searchReferences = vi.fn(async (query: string) => {
      if (query !== "Order") throw new Error("refined workspace search unavailable");
      return {
        references: [previous], coverage: "COMPLETE" as const,
        totalMatches: 1, truncated: false, truncationReasons: [],
      };
    });
    const onSelectReference = vi.fn();
    render(
      <ProductI18nProvider locale="zh-CN">
        <CommandCenter registry={new CommandRegistry()} open onOpenChange={vi.fn()}
          recentTasks={[]} canOpenOtherProjects onOpenTask={vi.fn()}
          searchTasks={vi.fn(async () => ({ matches: [], totalMatches: 0, truncated: false }))}
          searchReferences={searchReferences} onSelectReference={onSelectReference} />
      </ProductI18nProvider>,
    );
    const input = screen.getByRole("combobox");
    await userEvent.type(input, "@Order");
    expect(await screen.findByRole("option", { name: previous.label })).toBeTruthy();
    await userEvent.type(input, "Missing");
    await waitFor(() => expect(searchReferences).toHaveBeenLastCalledWith("OrderMissing"));
    await waitFor(() => expect(screen.getByRole("listbox").getAttribute("aria-busy")).toBe("false"));
    expect(screen.queryByRole("option", { name: previous.label })).toBeNull();
    expect(screen.getByText("暂时无法完成搜索")).toBeTruthy();
    await userEvent.keyboard("{Enter}");
    expect(onSelectReference).not.toHaveBeenCalled();
  });

  test("disables previous file candidates while a refined search is pending", async () => {
    const first = {
      id: `workspace-ref:${"1".repeat(64)}`,
      type: "file" as const,
      label: "OrderService.java",
      path: "src/OrderService.java",
    };
    const second = {
      id: `workspace-ref:${"2".repeat(64)}`,
      type: "file" as const,
      label: "OrderServiceTest.java",
      path: "src/OrderServiceTest.java",
    };
    let release!: (value: {
      references: readonly [typeof second];
      coverage: "COMPLETE";
      totalMatches: number;
      truncated: boolean;
      truncationReasons: readonly string[];
    }) => void;
    const pending = new Promise<Parameters<typeof release>[0]>((resolve) => {
      release = resolve;
    });
    const searchReferences = vi.fn(async (query: string) => query === "Order"
      ? {
          references: [first],
          coverage: "COMPLETE" as const,
          totalMatches: 1,
          truncated: false,
          truncationReasons: [],
        }
      : pending);
    render(
      <ProductI18nProvider locale="zh-CN">
        <CommandCenter
          registry={new CommandRegistry()}
          open
          onOpenChange={vi.fn()}
          recentTasks={[]}
          searchTasks={vi.fn(async () => ({ matches: [], totalMatches: 0, truncated: false }))}
          searchReferences={searchReferences}
          canOpenOtherProjects
          onOpenTask={vi.fn()}
          onSelectReference={vi.fn()}
        />
      </ProductI18nProvider>,
    );

    const input = screen.getByRole("combobox");
    await userEvent.type(input, "@Order");
    expect(await screen.findByRole("option", { name: first.label })).toBeTruthy();
    await userEvent.type(input, "S");
    await waitFor(() => expect(searchReferences).toHaveBeenLastCalledWith("OrderS"));

    expect(screen.queryByRole("option", { name: first.label })).toBeNull();
    await userEvent.keyboard("{Enter}");
    expect(screen.getByRole("combobox")).toBeTruthy();
    expect(screen.getByRole("listbox").getAttribute("aria-busy")).toBe("true");

    release({
      references: [second],
      coverage: "COMPLETE",
      totalMatches: 1,
      truncated: false,
      truncationReasons: [],
    });
    expect(await screen.findByRole("option", { name: second.label })).toBeTruthy();
    expect(screen.queryByRole("option", { name: first.label })).toBeNull();
  });

  test("disambiguates tasks from different projects with the same basename", () => {
    const fixture = createWorkbenchFixture();
    const sameNamedTasks = [
      {
        workspacePath: "/work/alice/coding-agent-sandbox",
        projectName: "coding-agent-sandbox",
        current: true,
        session: fixture.sessions[0]!,
      },
      {
        workspacePath: "/work/bob/coding-agent-sandbox",
        projectName: "coding-agent-sandbox",
        current: false,
        session: fixture.sessions[1]!,
      },
    ];
    render(
      <ProductI18nProvider locale="zh-CN">
        <CommandCenter
          registry={new CommandRegistry()}
          open
          onOpenChange={vi.fn()}
          recentTasks={sameNamedTasks}
          searchTasks={vi.fn(async () => ({ matches: [], totalMatches: 0, truncated: false }))}
          searchReferences={vi.fn(async () => ({
            references: [],
            coverage: "COMPLETE" as const,
            totalMatches: 0,
            truncated: false,
            truncationReasons: [],
          }))}
          canOpenOtherProjects
          onOpenTask={vi.fn()}
          onSelectReference={vi.fn()}
        />
      </ProductI18nProvider>,
    );

    expect(screen.getByText(/coding-agent-sandbox \(…\/alice\)/u)).toBeTruthy();
    expect(screen.getByText(/coding-agent-sandbox \(…\/bob\)/u)).toBeTruthy();
  });

  test("groups actions and tasks, then routes @ search through Java-issued workspace references", async () => {
    const fixture = createWorkbenchFixture();
    const registry = new CommandRegistry();
    const runSettings = vi.fn();
    registry.register({
      id: "app.settings",
      label: "打开设置",
      enabled: () => true,
      execute: runSettings,
    });
    const task = {
      workspacePath: fixture.productHost.workspacePath,
      projectName: fixture.productHost.workspaceName,
      current: true,
      session: fixture.sessions[0]!,
    };
    const reference = {
      id: `workspace-ref:${"a".repeat(64)}`,
      type: "file" as const,
      label: "OrderService.java",
      path: "src/main/java/OrderService.java",
    };
    const onSelectReference = vi.fn();
    render(
      <ProductI18nProvider locale="zh-CN">
        <CommandCenter
          registry={registry}
          open
          onOpenChange={vi.fn()}
          recentTasks={[task]}
          searchTasks={vi.fn(async () => ({ matches: [task], totalMatches: 1, truncated: false }))}
          searchReferences={vi.fn(async () => ({
            references: [reference],
            coverage: "COMPLETE" as const,
            totalMatches: 1,
            truncated: false,
            truncationReasons: [],
          }))}
          canOpenOtherProjects
          onOpenTask={vi.fn()}
          onSelectReference={onSelectReference}
        />
      </ProductI18nProvider>,
    );

    expect(screen.getByText("操作", { exact: true })).toBeTruthy();
    expect(screen.getByText("最近任务", { exact: true })).toBeTruthy();
    expect(screen.getByRole("option", { name: "打开设置" })).toBeTruthy();
    expect(screen.getByRole("option", { name: fixture.sessions[0]!.title })).toBeTruthy();

    const search = screen.getByRole("combobox", { name: "搜索任务、文件或操作…" });
    await userEvent.clear(search);
    await userEvent.type(search, "@OrderService");
    await waitFor(() => expect(screen.getByRole("option", { name: "OrderService.java" })).toBeTruthy());
    expect(screen.queryByRole("option", { name: "打开设置" })).toBeNull();
    await userEvent.click(screen.getByRole("option", { name: "OrderService.java" }));
    expect(onSelectReference).toHaveBeenCalledWith(reference);
    expect(runSettings).not.toHaveBeenCalled();
  });

  test("keeps useful results when one authoritative search source is unavailable", async () => {
    const reference = {
      id: `workspace-ref:${"b".repeat(64)}`,
      type: "file" as const,
      label: "RetryPolicy.java",
      path: "src/main/java/RetryPolicy.java",
    };
    render(
      <ProductI18nProvider locale="zh-CN">
        <CommandCenter
          registry={new CommandRegistry()}
          open
          onOpenChange={vi.fn()}
          recentTasks={[]}
          searchTasks={vi.fn(async () => Promise.reject(new Error("task search unavailable")))}
          searchReferences={vi.fn(async () => ({
            references: [reference],
            coverage: "COMPLETE" as const,
            totalMatches: 1,
            truncated: false,
            truncationReasons: [],
          }))}
          canOpenOtherProjects
          onOpenTask={vi.fn()}
          onSelectReference={vi.fn()}
        />
      </ProductI18nProvider>,
    );

    await userEvent.type(screen.getByRole("combobox"), "RetryPolicy");
    await waitFor(() => expect(screen.getByRole("option", { name: "RetryPolicy.java" })).toBeTruthy());
    expect(screen.queryByText("暂时无法完成搜索")).toBeNull();
  });
});
