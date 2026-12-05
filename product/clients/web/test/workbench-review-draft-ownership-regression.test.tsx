import { createAppRuntime } from "./runtime-fixtures/create-legacy-runtime";
import { resolvePlatformBridge } from "@/platform/platform-bridge";
import type { ComposerPanel } from "@/product/composer/composer-panel";
import type { ReviewPanel } from "@/product/review/review-panel";
import { Workbench } from "@/product/shell/workbench";
import { createDefaultProductState, type WorkbenchProductState } from "@/product/state/product-state";
import { ProjectionProvider } from "@/projection/react/projection-context";
import { createEmptyPromptDraft, type PromptDraft, type PromptReference, type ReviewCommentRef } from "@ohyusu/longo-app-client/prompt";
import type { SessionInputMutationResult } from "@ohyusu/longo-app-client/client";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import type { ComponentProps } from "react";
import { afterEach, beforeEach, expect, test, vi } from "vitest";

// Keep the real Workbench, header, input dock, state, review helpers and callbacks.
// These presentation probes expose the same props as the editor and review views.
vi.mock("@/foundation/timeline/agent-timeline", () => ({ AgentTimeline: () => <div /> }));
vi.mock("@/product/shell/run-usage-summary", () => ({ RunUsageSummary: () => <div /> }));
vi.mock("@/product/composer/composer-panel", () => ({
  ComposerPanel: (props: ComponentProps<typeof ComposerPanel>) => (
    <div data-testid="composer" data-editing-input={props.editingInput?.id}>
      <output data-testid="visible-draft">{JSON.stringify(props.draft)}</output>
      {props.editingInput !== undefined && <>
        <button onClick={() => props.onDraftChange({
          ...props.draft,
          parts: [
            { type: "text", text: "Retained request with my latest edit" },
            ...props.draft.parts.filter((part) => part.type === "reference"),
          ],
        })}>Type latest edit</button>
        <button onClick={() => void props.onSaveInputEdit?.(props.draft)}>Save retained input</button>
      </>}
    </div>
  ),
}));
vi.mock("@/product/review/review-panel", () => ({
  ReviewPanel: (props: ComponentProps<typeof ReviewPanel>) => (
    <section
      data-testid="review"
      data-presentation={props.presentation}
      data-pending-feedback={props.pendingReviewFeedbackCount}
    >
      {props.onOpenReview !== undefined && (
        <button onClick={() => props.onOpenReview?.("src/Order.java")}>Open diff review</button>
      )}
      <button onClick={() => props.onCreateComment?.(newComment)}>Add review comment</button>
      <button onClick={() => props.onAddReference(newReference)}>Add file reference</button>
    </section>
  ),
}));

const oldComment: ReviewCommentRef = {
  id: "retained-comment", type: "review-comment", label: "Retained review feedback",
  runId: "run-original", patchDigest: "a".repeat(64), file: "src/Order.java",
  side: "new", line: 7, text: "Keep the retained requirement",
};
const newComment: ReviewCommentRef = {
  id: "new-comment", type: "review-comment", label: "New review feedback",
  runId: "run-original", patchDigest: "a".repeat(64), file: "src/Order.java",
  side: "new", line: 11, text: "Also preserve the retry boundary",
};
const newReference: PromptReference = {
  id: "new-reference", type: "file", label: "Review evidence", path: "src/ReviewEvidence.java",
};
const ordinaryDraft: PromptDraft = {
  ...createEmptyPromptDraft(),
  parts: [
    { type: "text", text: "Independent ordinary draft" },
    { type: "reference", reference: { id: "ordinary-file", type: "file", label: "Ordinary", path: "src/Ordinary.java" } },
  ],
  attachments: [{
    id: "ordinary-attachment", kind: "report", label: "Ordinary evidence",
    mediaType: "text/plain", bytes: 3, artifactUri: "artifact:ordinary", preview: "old",
  }],
  metadata: { owner: "ordinary-draft" },
};
const retainedDraft: PromptDraft = {
  ...createEmptyPromptDraft(),
  parts: [
    { type: "text", text: "Retained original request" },
    { type: "reference", reference: { id: "retained-file", type: "file", label: "Retained", path: "src/Retained.java" } },
    { type: "reference", reference: oldComment },
  ],
  attachments: [{
    id: "retained-attachment", kind: "report", label: "Retained evidence",
    mediaType: "text/plain", bytes: 4, artifactUri: "artifact:retained", preview: "keep",
  }],
  metadata: { owner: "retained-input" },
};

beforeEach(() => {
  window.history.replaceState(null, "", "/?fixture=changes-ready");
  window.sessionStorage.clear();
  vi.stubGlobal("matchMedia", vi.fn((query: string) => ({
    matches: query === "(max-width: 1399px)", media: query,
    addEventListener: vi.fn(), removeEventListener: vi.fn(),
  })));
  vi.stubGlobal("ResizeObserver", class {
    observe() {}
    unobserve() {}
    disconnect() {}
  });
});
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  window.history.replaceState(null, "", "/");
});

function visibleDraft(): PromptDraft {
  return JSON.parse(screen.getByTestId("visible-draft").textContent!) as PromptDraft;
}

async function openWorkbench(editing: boolean) {
  const runtime = await createAppRuntime({ host: "browser" });
  const sessionId = runtime.projection.getSnapshot().selectedSessionId;
  const original = {
    id: "input-original", sessionId, runId: "run-original",
    occurredAt: "2026-11-18T00:00:00Z", placement: "follow-up" as const,
    status: "pending" as const, revision: 7, preview: "Retained original request",
    truncated: false, unsafeCharactersReplaced: false,
  };
  runtime.projection.applyAuthoritative((current) => ({
    ...current, phase: "running", pendingInputs: [original],
  }));
  const saveProductState = vi.fn(async (state: WorkbenchProductState) => state);
  const replaceSessionInput = vi.fn(async (
    ownerSession: string, inputId: string, _revision: number, _draft: PromptDraft,
  ): Promise<SessionInputMutationResult> => ({
    sessionId: ownerSession, inputId, outcome: "APPLIED", current: [],
  }));
  const readSessionInputDraft = vi.fn(async () => ({
    draft: retainedDraft, structurePreserved: true,
  }));
  const actions = {
    ...runtime.actions, saveProductState, replaceSessionInput, readSessionInputDraft,
    loadProductState: async (id: string) => ({ ...createDefaultProductState(id), draft: ordinaryDraft }),
  };
  render(<ProjectionProvider store={runtime.projection}>
    <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
  </ProjectionProvider>);
  await waitFor(() => {
    expect(document.querySelector("main")?.getAttribute("data-product-state-ready")).toBe("true");
    expect(visibleDraft()).toEqual(ordinaryDraft);
  });
  const originalOrdinaryDraft = visibleDraft();
  if (editing) {
    fireEvent.click(await screen.findByRole("button", { name: /编辑待处理输入|Edit retained input/u }));
    await screen.findByRole("button", { name: "Save retained input" });
    expect(readSessionInputDraft).toHaveBeenCalledExactlyOnceWith(sessionId, original.id);
    fireEvent.click(screen.getByRole("button", { name: "Type latest edit" }));
    expect(visibleDraft().parts).toContainEqual({ type: "text", text: "Retained request with my latest edit" });
  }
  const beforeReview = visibleDraft();
  // Activate the real header entry, then the real sheet's onOpenReview callback.
  const reviewButton = document.querySelector<HTMLButtonElement>(
    "[data-workbench-header] button[data-review-panel-open]",
  );
  expect(reviewButton).not.toBeNull();
  fireEvent.click(reviewButton!);
  await waitFor(() => expect(screen.getByTestId("review").getAttribute("data-presentation")).toBe("sheet"));
  return { original, originalOrdinaryDraft, beforeReview, replaceSessionInput, saveProductState };
}

async function assertDraftOwner(
  fixture: Awaited<ReturnType<typeof openWorkbench>>,
  editing: boolean,
  added: PromptReference,
  afterReview: PromptDraft,
) {
  if (editing) {
    fireEvent.click(screen.getByRole("button", { name: "Save retained input" }));
    await waitFor(() => expect(fixture.replaceSessionInput).toHaveBeenCalledTimes(1));
    const [sessionId, inputId, revision, submitted] = fixture.replaceSessionInput.mock.calls[0]!;
    expect([sessionId, inputId, revision]).toEqual([
      fixture.original.sessionId, fixture.original.id, fixture.original.revision,
    ]);
    expect(submitted).toEqual(afterReview);
    await waitFor(() => expect(screen.queryByRole("button", { name: "Save retained input" })).toBeNull());
    expect.soft(visibleDraft()).toEqual(fixture.originalOrdinaryDraft);
    for (const [state] of fixture.saveProductState.mock.calls) {
      expect.soft(state.draft).toEqual(fixture.originalOrdinaryDraft);
    }
  } else {
    expect(fixture.replaceSessionInput).not.toHaveBeenCalled();
    await waitFor(() => expect(fixture.saveProductState.mock.calls.some(([state]) =>
      state.draft.parts.some((part) => part.type === "reference" && part.reference.id === added.id),
    )).toBe(true));
  }
  expect.soft(afterReview.parts).toEqual(expect.arrayContaining([...fixture.beforeReview.parts]));
  expect.soft(afterReview.parts).toContainEqual({ type: "reference", reference: added });
  expect.soft(afterReview.attachments).toEqual(fixture.beforeReview.attachments);
  expect.soft(afterReview.metadata.owner).toBe(fixture.beforeReview.metadata.owner);
}

test.each([true, false])("workspace comment preserves the visible draft owner (editing=%s)", async (editing) => {
  const fixture = await openWorkbench(editing);
  fireEvent.click(screen.getByRole("button", { name: "Open diff review" }));
  await waitFor(() => expect(screen.getByTestId("review").getAttribute("data-presentation")).toBe("workspace"));
  fireEvent.click(screen.getByRole("button", { name: "Add review comment" }));
  const afterReview = visibleDraft();
  const pending = screen.getByTestId("review").getAttribute("data-pending-feedback");
  await assertDraftOwner(fixture, editing, newComment, afterReview);
  expect(pending).toBe(editing ? "2" : "1");
}, 10_000);

test.each([true, false])("sheet reference preserves the visible draft owner (editing=%s)", async (editing) => {
  const fixture = await openWorkbench(editing);
  const pending = screen.getByTestId("review").getAttribute("data-pending-feedback");
  fireEvent.click(screen.getByRole("button", { name: "Add file reference" }));
  await waitFor(() => expect(screen.queryByTestId("review")).toBeNull());
  const afterReview = visibleDraft();
  await assertDraftOwner(fixture, editing, newReference, afterReview);
  expect(pending).toBe(editing ? "1" : "0");
}, 10_000);
