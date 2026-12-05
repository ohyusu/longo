import { act, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, test, vi } from "vitest";
import { WorkspaceFilesView } from "@/product/review/workspace-files-view";
import type { WorkspaceFilePreviewView } from "@/product/composer/reference-picker-dialog";

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((yes) => { resolve = yes; });
  return { promise, resolve };
}
function page(path: string): WorkspaceFilePreviewView {
  return { referenceId: `workspace-ref:${"a".repeat(64)}`, path, sha256: "b".repeat(64),
    totalBytes: 40, startLine: 42, endLine: 42, totalLines: 50, truncated: true, content: `content of ${path}` };
}
function props() {
  return {
    changes: [],
    search: vi.fn(async () => ({ references: [], coverage: "COMPLETE" as const, totalMatches: 0, truncated: false, truncationReasons: [] })),
    preview: vi.fn(async () => page("searched.java")),
    onOpenChange: vi.fn(), onAddReference: vi.fn(),
  };
}

describe("task-owned exact file preview", () => {
  test("opens directly without a fuzzy search and attaches only the server-returned reference", async () => {
    const options = props();
    const openFile = vi.fn(async () => page("src/real.java"));
    render(<WorkspaceFilesView {...options} openFile={openFile} fileTarget={{ path: "/task/src/real.java", startLine: 42 }} />);
    await screen.findByText("content of src/real.java");
    expect(openFile).toHaveBeenCalledExactlyOnceWith({ path: "/task/src/real.java", startLine: 42 });
    expect(options.search).not.toHaveBeenCalled();
    await userEvent.click(screen.getByRole("button", { name: "加入上下文" }));
    expect(options.onAddReference).toHaveBeenCalledWith({ type: "file", id: page("").referenceId, path: "src/real.java", label: "real.java" });
  });

  test("a late A preview cannot replace B or unlock its context action", async () => {
    const options = props();
    const a = deferred<WorkspaceFilePreviewView>();
    const b = deferred<WorkspaceFilePreviewView>();
    const openFile = vi.fn().mockReturnValueOnce(a.promise).mockReturnValueOnce(b.promise);
    const view = render(<WorkspaceFilesView {...options} openFile={openFile} fileTarget={{ path: "A.java", startLine: 42 }} />);
    view.rerender(<WorkspaceFilesView {...options} openFile={openFile} fileTarget={{ path: "B.java", startLine: 42 }} />);
    await act(async () => a.resolve(page("A.java")));
    expect(screen.queryByText("content of A.java")).toBeNull();
    expect(screen.queryByRole("button", { name: "加入上下文" })).toBeNull();
    await act(async () => b.resolve(page("B.java")));
    await screen.findByText("content of B.java");
  });

  test("query changes invalidate an in-flight searched file preview", async () => {
    const options = props();
    const pending = deferred<WorkspaceFilePreviewView>();
    const search = vi.fn(async () => ({ references: [{ type: "file" as const, id: page("").referenceId, path: "A.java", label: "A.java" }],
      coverage: "COMPLETE" as const, totalMatches: 1, truncated: false, truncationReasons: [] }));
    render(<WorkspaceFilesView {...options} search={search} preview={() => pending.promise} />);
    await userEvent.type(screen.getByRole("textbox"), "A");
    await userEvent.click(await screen.findByRole("option"));
    await userEvent.clear(screen.getByRole("textbox"));
    await act(async () => pending.resolve(page("A.java")));
    expect(screen.queryByText("content of A.java")).toBeNull();
    expect(screen.queryByRole("button", { name: "加入上下文" })).toBeNull();
  });

  test("failed links retain their target and can be retried", async () => {
    const options = props();
    const openFile = vi.fn().mockRejectedValueOnce(new Error("denied")).mockResolvedValueOnce(page("A.java"));
    render(<WorkspaceFilesView {...options} openFile={openFile} fileTarget={{ path: "A.java", startLine: 42 }} />);
    await userEvent.click(await screen.findByRole("button", { name: "重试预览" }));
    await screen.findByText("content of A.java");
    expect(openFile).toHaveBeenCalledTimes(2);
  });

  test("remounting another task prevents an old response from appearing", async () => {
    const options = props();
    const pending = deferred<WorkspaceFilePreviewView>();
    const openFile = vi.fn().mockReturnValueOnce(pending.promise).mockResolvedValueOnce(page("B.java"));
    const view = render(<WorkspaceFilesView key="task-a" {...options} openFile={openFile} fileTarget={{ path: "same.java", startLine: 42 }} />);
    view.rerender(<WorkspaceFilesView key="task-b" {...options} openFile={openFile} fileTarget={{ path: "same.java", startLine: 42 }} />);
    await screen.findByText("content of B.java");
    await act(async () => pending.resolve(page("A.java")));
    await waitFor(() => expect(screen.queryByText("content of A.java")).toBeNull());
  });

  test("an outdated line reference explains the missing line and can open the file from its start", async () => {
    const options = props();
    const openFile = vi.fn().mockResolvedValueOnce({ ...page("A.java"), startLine: 4, endLine: 3, totalLines: 3, content: "" })
      .mockResolvedValueOnce({ ...page("A.java"), startLine: 1, endLine: 3, totalLines: 3 });
    render(<WorkspaceFilesView {...options} openFile={openFile} fileTarget={{ path: "A.java", startLine: 42 }} />);
    await screen.findByText("这个文件目前共 3 行，引用的第 42 行已不存在。");
    await userEvent.click(screen.getByRole("button", { name: "从头查看" }));
    await screen.findByText("content of A.java");
    expect(openFile).toHaveBeenLastCalledWith({ path: "A.java", startLine: 1 });
  });
});
