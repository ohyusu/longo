import { act, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, test, vi } from "vitest";
import { ReferencePickerDialog } from "@/product/composer/reference-picker-dialog";

describe("ReferencePickerDialog", () => {
  test("keeps the last useful results visible while a refined query loads", async () => {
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
    const search = vi.fn(async (query: string) => query === "Order"
      ? {
          references: [first],
          coverage: "COMPLETE" as const,
          totalMatches: 1,
          truncated: false,
          truncationReasons: [],
        }
      : pending);
    render(
      <ReferencePickerDialog
        open
        onOpenChange={vi.fn()}
        search={search}
        preview={vi.fn()}
        onSelect={vi.fn()}
      />,
    );

    const input = screen.getByPlaceholderText("OrderService.java、src/main 或 java-review");
    await userEvent.type(input, "Order");
    expect(await screen.findByText(first.path)).toBeTruthy();
    await userEvent.type(input, "S");
    await waitFor(() => expect(search).toHaveBeenLastCalledWith("OrderS"));

    expect(screen.getByText(first.path)).toBeTruthy();
    expect(screen.getByRole("listbox").getAttribute("aria-busy")).toBe("true");

    release({
      references: [second],
      coverage: "COMPLETE",
      totalMatches: 1,
      truncated: false,
      truncationReasons: [],
    });
    expect(await screen.findByText(second.path)).toBeTruthy();
    expect(screen.queryByText(first.path)).toBeNull();
  });

  test("clearing the query invalidates an already running search", async () => {
    const result = {
      references: [{ id: `workspace-ref:${"a".repeat(64)}`, type: "file" as const,
        label: "Old.java", path: "src/Old.java" }],
      coverage: "COMPLETE" as const, totalMatches: 1, truncated: false, truncationReasons: [],
    };
    let release!: (value: typeof result) => void;
    const search = vi.fn(() => new Promise<typeof result>((resolve) => { release = resolve; }));
    render(<ReferencePickerDialog open onOpenChange={vi.fn()} search={search} preview={vi.fn()} onSelect={vi.fn()} />);
    const input = screen.getByPlaceholderText("OrderService.java、src/main 或 java-review");
    await userEvent.type(input, "Old");
    await waitFor(() => expect(search).toHaveBeenCalledWith("Old"));
    await userEvent.clear(input);
    await act(async () => release(result));
    expect(screen.queryByText("src/Old.java")).toBeNull();
    expect(screen.queryByRole("option")).toBeNull();
  });

  test("queries Java-owned candidates and returns the exact issued reference", async () => {
    const reference = {
      id: `workspace-ref:${"a".repeat(64)}`,
      type: "file" as const,
      label: "OrderService.java",
      path: "src/main/java/example/OrderService.java",
    };
    const search = vi.fn(async () => ({
      references: [reference],
      coverage: "COMPLETE" as const,
      totalMatches: 1,
      truncated: false,
      truncationReasons: [],
    }));
    const preview = vi.fn(async () => ({
      referenceId: reference.id,
      path: reference.path,
      sha256: "b".repeat(64),
      totalBytes: 28,
      startLine: 1,
      endLine: 1,
      totalLines: 1,
      truncated: false,
      content: "final class OrderService {}",
    }));
    const select = vi.fn();
    render(
      <ReferencePickerDialog
        open
        onOpenChange={vi.fn()}
        search={search}
        preview={preview}
        onSelect={select}
      />,
    );

    await userEvent.type(
      screen.getByPlaceholderText("OrderService.java、src/main 或 java-review"),
      "OrderService",
    );
    await waitFor(() => expect(search).toHaveBeenLastCalledWith("OrderService"));
    expect(await screen.findByText(reference.path)).toBeTruthy();

    await userEvent.click(screen.getByText("OrderService.java"));
    expect(await screen.findByText("final class OrderService {}"))
      .toBeTruthy();
    expect(preview).toHaveBeenCalledWith(reference);
    await userEvent.click(screen.getByRole("button", { name: /加入上下文/u }));
    expect(select).toHaveBeenCalledWith(reference);
  });

  test("keeps preview diagnostics behind an explicit disclosure", async () => {
    const reference = {
      id: `workspace-ref:${"c".repeat(64)}`,
      type: "file" as const,
      label: "Unsafe.java",
      path: "src/main/java/example/Unsafe.java",
    };
    render(
      <ReferencePickerDialog
        open
        onOpenChange={vi.fn()}
        search={async () => ({
          references: [reference],
          coverage: "COMPLETE",
          totalMatches: 1,
          truncated: false,
          truncationReasons: [],
        })}
        preview={async () => {
          throw new Error("protocol.workspace-preview-digest-mismatch");
        }}
        onSelect={vi.fn()}
      />,
    );

    await userEvent.type(
      screen.getByPlaceholderText("OrderService.java、src/main 或 java-review"),
      "Unsafe",
    );
    await userEvent.click(await screen.findByText("Unsafe.java"));

    expect(await screen.findByText("暂时无法预览这个文件。请重新选择；若仍失败，可复制诊断信息用于排查。"))
      .toBeTruthy();
    expect(screen.getByRole("button", { name: "复制诊断信息" })).toBeTruthy();
    expect(screen.queryByText(/protocol\.workspace-preview-digest-mismatch/u)).toBeNull();
  });

  test("translates partial coverage while retaining internal bounds as technical evidence", async () => {
    render(
      <ReferencePickerDialog
        open
        onOpenChange={vi.fn()}
        search={async () => ({
          references: [],
          coverage: "PARTIAL",
          totalMatches: 0,
          truncated: true,
          truncationReasons: ["BOUNDED_WORKSPACE_VIEW", "SKILL_RESULT_LIMIT"],
        })}
        preview={vi.fn()}
        onSelect={vi.fn()}
      />,
    );

    await userEvent.type(
      screen.getByPlaceholderText("OrderService.java、src/main 或 java-review"),
      "missing",
    );

    expect(await screen.findByText("只搜索了当前可安全读取的项目范围，结果可能不完整。可以输入更具体的文件名或路径。"))
      .toBeTruthy();
    expect(screen.getByRole("button", { name: "复制诊断信息" })).toBeTruthy();
    expect(screen.queryByText(/BOUNDED_WORKSPACE_VIEW/u)).toBeNull();
  });
});
