import {
  INITIAL_ARTIFACT_DECODE_STATE,
  type ArtifactDecodeState,
  type ProjectedArtifactPage,
} from "@ohyusu/longo-app-client/artifact-viewer";
import type { ArtifactRef, ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import { ReviewPanel } from "@/product/review/review-panel";
import { createUnknownDiagnosticFixture, createWorkbenchFixture } from "@/projection/fixtures/workbench-fixture";
import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { StrictMode } from "react";
import { describe, expect, test, vi } from "vitest";

// The diff renderer is unrelated to artifact navigation; the ReviewPanel,
// artifact hook/cache, buttons and tab surfaces remain their real owners.
vi.mock("@/foundation/diff/diff-view", () => ({
  DiffView: () => <div>Diff renderer fixture</div>,
}));

type ReviewProps = Parameters<typeof ReviewPanel>[0];
type Entry = "output" | "evidence" | "verification" | "outcome";

function projectionFor(entry: Entry, bytes = 10): ProjectionSnapshot {
  const base = entry === "outcome" ? createUnknownDiagnosticFixture() : createWorkbenchFixture();
  const artifact: ArtifactRef = {
    uri: `artifact://${"f".repeat(32)}`,
    label: "Focus boundary output",
    labelCopy: { key: "artifact.fullCommandOutput" },
    mediaType: "text/plain; charset=utf-8",
    bytes,
    digest: "e".repeat(64),
    stream: "stdout",
    toolCallId: "tool-check-1",
    truncated: false,
  };
  return {
    ...base,
    sessions: base.sessions.map((session) => session.id === base.selectedSessionId
      ? { ...session, taskOutcome: "unavailable" as const } : session),
    committedRows: entry === "outcome"
      ? base.committedRows.map((row) => row.kind === "unknown" ? { ...row, evidence: [artifact] } : row)
      : [],
    runArtifacts: { ...base.runArtifacts, artifacts: [artifact] },
    verification: {
      ...base.verification,
      artifacts: [artifact],
      attempts: base.verification.attempts.map((attempt) => ({ ...attempt, artifacts: [artifact] })),
    },
  };
}

function page(offset = 0, endOfArtifact = true): ProjectedArtifactPage {
  return {
    page: {
      fetchedOffset: offset,
      fetchedEndOffset: offset + 10,
      displayStartOffset: offset,
      displayEndOffset: offset + 10,
      pendingUtf8Bytes: 0,
      format: "UTF8",
      content: offset === 0 ? "FIRST PAGE" : "FINAL PAGE",
      endOfArtifact,
    },
    state: INITIAL_ARTIFACT_DECODE_STATE,
  };
}

function propsFor(entry: Entry, read: ReviewProps["onReadArtifactPage"], bytes = 10): ReviewProps {
  return {
    projection: projectionFor(entry, bytes),
    presentation: entry === "evidence" || entry === "outcome" ? "sheet" : "panel",
    tab: entry === "outcome" ? "evidence" : entry,
    onTabChange: vi.fn(),
    onCreateComment: vi.fn(),
    onReadArtifactPage: read,
    onAddReference: vi.fn(),
    onSearchReferences: vi.fn(async () => ({
      references: [], coverage: "COMPLETE" as const, totalMatches: 0,
      truncated: false, truncationReasons: [],
    })),
    onPreviewReference: vi.fn(async () => { throw new Error("Preview is not used"); }),
  };
}

function frame(props: ReviewProps) {
  return (
    <StrictMode>
      <button type="button">Outside before</button>
      <ReviewPanel {...props} />
      <button type="button">Outside after</button>
    </StrictMode>
  );
}

async function entryButton(entry: Entry) {
  if (entry === "outcome") {
    const outcome = document.querySelector<HTMLElement>("[data-outcome-evidence]");
    if (outcome === null) throw new Error("Outcome evidence card is missing");
    return within(outcome).getByRole("button", { name: /完整命令输出/u });
  }
  return screen.findByRole("button", {
    name: entry === "verification" ? "查看输出" : /完整命令输出/u,
  });
}

describe("ReviewPanel local artifact focus boundary", () => {
  test.each(["output", "evidence", "verification", "outcome"] as const)(
    "hands keyboard focus into %s preview and restores its actual trigger on Escape",
    async (entry) => {
      const user = userEvent.setup();
      const read = vi.fn(async (_artifact: ArtifactRef, offset: number, _state: ArtifactDecodeState) => page(offset));
      render(frame(propsFor(entry, read)));
      const trigger = await entryButton(entry);
      act(() => trigger.focus());
      await user.keyboard("{Enter}");

      const viewer = await screen.findByRole("region", { name: "运行详情" });
      const close = within(viewer).getByRole("button", { name: "关闭详情" });
      expect(document.activeElement).toBe(close);
      // jsdom does not implement native inert focus navigation. This assertion
      // proves the exact DOM boundary; the browser test covers real Tab behavior.
      expect(trigger.closest("[inert]")).not.toBeNull();
      expect(viewer.closest("[inert]")).toBeNull();
      expect(screen.getByRole("button", { name: "Outside after" }).closest("[inert]")).toBeNull();
      expect(viewer.getAttribute("aria-modal")).toBeNull();

      await user.keyboard("{Escape}");
      await waitFor(() => expect(screen.queryByRole("region", { name: "运行详情" })).toBeNull());
      expect(document.activeElement).toBe(trigger);
      expect(trigger.closest("[inert]")).toBeNull();
      expect(read).toHaveBeenCalledTimes(1);
    },
  );

  test("returns to the invoking button after explicit close while a page is still pending", async () => {
    const user = userEvent.setup();
    let finish!: (value: ProjectedArtifactPage) => void;
    const read = vi.fn(() => new Promise<ProjectedArtifactPage>((resolve) => { finish = resolve; }));
    render(frame(propsFor("output", read)));
    const trigger = await entryButton("output");
    const outside = screen.getByRole("button", { name: "Outside after" });
    act(() => outside.focus());
    // Activation need not first focus its button. The callback must retain the
    // invoking element, not whichever unrelated control was previously focused.
    fireEvent.click(trigger);
    const viewer = await screen.findByRole("region", { name: "运行详情" });
    await user.click(within(viewer).getByRole("button", { name: "关闭详情" }));
    expect(document.activeElement).toBe(trigger);
    act(() => outside.focus());
    await act(async () => { finish(page()); });
    expect(screen.queryByRole("region", { name: "运行详情" })).toBeNull();
    expect(document.activeElement).toBe(outside);
    expect(read).toHaveBeenCalledTimes(1);
  });

  test("keeps another Workbench surface focused when a requested page arrives", async () => {
    const user = userEvent.setup();
    let finish!: (value: ProjectedArtifactPage) => void;
    const read = vi.fn<ReviewProps["onReadArtifactPage"]>()
      .mockResolvedValueOnce(page(0, false))
      .mockImplementationOnce(() => new Promise<ProjectedArtifactPage>((resolve) => { finish = resolve; }));
    render(frame(propsFor("output", read, 20)));
    await user.click(await entryButton("output"));
    await screen.findByText("FIRST PAGE");
    await user.click(screen.getByRole("button", { name: "下一页" }));
    const outside = screen.getByRole("button", { name: "Outside after" });
    act(() => outside.focus());
    await act(async () => { finish(page(10)); });
    expect(await screen.findByText("FINAL PAGE")).toBeTruthy();
    expect(document.activeElement).toBe(outside);
    await user.keyboard("{Escape}");
    expect(screen.getByRole("region", { name: "运行详情" })).toBeTruthy();
    expect(read.mock.calls.map(([, offset]) => offset)).toEqual([0, 10]);
  });

  test("retires a Session-local preview without restoring a previous Session trigger", async () => {
    const user = userEvent.setup();
    const read = vi.fn(async () => page());
    const props = propsFor("output", read);
    const view = render(frame(props));
    const trigger = await entryButton("output");
    await user.click(trigger);
    await screen.findByText("FIRST PAGE");
    const outside = screen.getByRole("button", { name: "Outside after" });
    act(() => outside.focus());
    const restore = vi.spyOn(trigger, "focus");
    view.rerender(frame({
      ...props,
      projection: {
        ...props.projection,
        selectedSessionId: "session-previous",
        committedRows: [],
        runArtifacts: { runId: "", artifacts: [] },
        verification: { ...props.projection.verification, artifacts: [], attempts: [] },
      },
    }));
    await waitFor(() => expect(screen.queryByRole("region", { name: "运行详情" })).toBeNull());
    expect(document.activeElement).toBe(outside);
    expect(restore).not.toHaveBeenCalled();
    restore.mockRestore();
  });

  test("retires only the workspace background if presentation changes with a preview open", async () => {
    const user = userEvent.setup();
    const read = vi.fn(async () => page());
    const props = propsFor("output", read);
    const view = render(frame(props));
    await user.click(await entryButton("output"));
    await screen.findByText("FIRST PAGE");
    view.rerender(frame({ ...props, presentation: "workspace" }));
    const viewer = await screen.findByRole("region", { name: "运行详情" });
    const surface = viewer.closest("[data-review-surface]");
    if (surface === null) throw new Error("Review surface is missing");
    const background = Array.from(surface.children).filter((child) => child !== viewer);
    expect(background).toHaveLength(2);
    expect(background.every((child) => child.hasAttribute("inert"))).toBe(true);
    expect(viewer.closest("[inert]")).toBeNull();
    const outside = screen.getByRole("button", { name: "Outside after" });
    act(() => outside.focus());
    expect(document.activeElement).toBe(outside);
  });
});
