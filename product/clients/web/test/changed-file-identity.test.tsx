import type { ChangeFileView } from "@ohyusu/longo-app-client/projection";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import { ChangedFileList } from "@/product/review/changed-file-list";
import { WorkspaceFilesView } from "@/product/review/workspace-files-view";

test.each(["summary", "workspace"] as const)("file rows retain path identity across equal digests and reorder (%s)", async (view) => {
  const errors = vi.spyOn(console, "error").mockImplementation(() => undefined);
  try {
    const changes: ChangeFileView[] = ["A.java", "B.java"].map((path) => ({
      path, runId: "run-1", additions: 0, deletions: 1, patch: "", patchDigest: "",
      baselineDigest: "a".repeat(64), digest: "absent", deleted: true,
    }));
    const selected = vi.fn();
    const tree = (items: readonly ChangeFileView[]) => view === "summary"
      ? <ChangedFileList changes={items} selectedPath="" onSelect={selected} variant="summary" />
      : <WorkspaceFilesView changes={items} onOpenChange={selected} onAddReference={vi.fn()}
          search={async () => ({ references: [], coverage: "COMPLETE", totalMatches: 0, truncated: false, truncationReasons: [] })}
          preview={vi.fn()} />;
    const mounted = render(tree(changes));
    const a = screen.getByRole("button", { name: "A.java" });
    const b = screen.getByRole("button", { name: "B.java" });
    mounted.rerender(tree([changes[1]!, changes[0]!]));
    expect(screen.getByRole("button", { name: "A.java" })).toBe(a);
    expect(screen.getByRole("button", { name: "B.java" })).toBe(b);
    await userEvent.click(a);
    await userEvent.click(b);
    expect(selected.mock.calls).toEqual([["A.java"], ["B.java"]]);
    expect(errors.mock.calls.some((args) => String(args[0]).includes("same key"))).toBe(false);
  } finally { errors.mockRestore(); }
});
