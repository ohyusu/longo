import { createAppRuntime } from "./runtime-fixtures/create-legacy-runtime";
import { resolvePlatformBridge } from "@/platform/platform-bridge";
import type { ComposerPanel } from "@/product/composer/composer-panel";
import type { ReviewPanel } from "@/product/review/review-panel";
import { Workbench } from "@/product/shell/workbench";
import type { ComposerAdmissionOptions, ComposerAdmissionResult } from "@/product/shell/workbench-actions";
import { CommandRegistry, type CommandDefinition } from "@/foundation/commands/command-registry";
import {
  createDefaultProductState,
  productDraftExecutionEnvironment,
  productDraftModelProfileId,
  productSubmissionId,
  withProductDraftExecutionEnvironment,
  withProductDraftModelProfileId,
  withProductSubmissionIdentity,
  type WorkbenchProductState,
} from "@/product/state/product-state";
import { createEmptyPromptDraft, type ComposerIntent } from "@ohyusu/longo-app-client/prompt";
import { ProjectionProvider } from "@/projection/react/projection-context";
import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { useLayoutEffect, type ComponentProps } from "react";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";

vi.mock("@/product/composer/composer-panel", () => ({
  ComposerPanel: (props: ComponentProps<typeof ComposerPanel>) => (
    <div
      data-testid="composer"
      data-identity={props.draftIdentity}
      data-environment={props.executionEnvironment}
      data-model-profile={props.selectedModelProfileId}
      data-background-task={props.backgroundTask?.title}
      data-background-blocks={String(props.backgroundTaskBlocksSubmission ?? true)}
    >
      <button onClick={() => props.onDraftChange({
        version: 1, parts: [{ type: "text", text: "Keep this goal" }], attachments: [], metadata: props.draft.metadata,
      })}>Edit draft</button>
      <button onClick={() => props.onModelProfileChange?.("profile-pro")}>Choose Pro</button>
      <button onClick={() => props.onExecutionEnvironmentChange?.("worktree")}>Choose Worktree</button>
      <button onClick={() => props.onExecutionEnvironmentChange?.("local")}>Choose Local</button>
      <button onClick={() => { void props.onIntent({ type: "send", draft: props.draft }); }}>Submit draft</button>
      <button disabled={props.cancelPending} onClick={props.onCancel}>Stop current task</button>
      <output>{JSON.stringify(props.draft.parts)}</output>
    </div>
  ),
}));

vi.mock("@/product/review/review-panel", () => ({
  ReviewPanel: (props: ComponentProps<typeof ReviewPanel>) => {
    const selected = props.projection.sessions.find(
      (session) => session.id === props.projection.selectedSessionId,
    );
    return <div
      data-testid="review-panel"
      data-presentation={props.presentation}
      data-can-deliver={String(props.onPrepareDelivery !== undefined)}
      data-selected-phase={selected?.phase}
      data-selected-outcome={selected?.taskOutcome}
      data-pending-feedback={String(props.pendingReviewFeedbackCount)}
    />;
  },
}));

vi.mock("@/product/shell/run-usage-summary", () => ({
  RunUsageSummary: () => <div data-testid="run-usage-summary" />,
}));

describe("New-task execution environment", () => {
  test.each(["edit", "restore-read", "restore-save"])("late retained-input %s cannot replace another Session's composer", async (operation) => {
    window.history.replaceState(null, "", "/?fixture=changes-ready");
    const runtime = await createAppRuntime({ host: "browser" });
    const sessionId = runtime.projection.getSnapshot().selectedSessionId;
    runtime.projection.applyAuthoritative((current) => ({ ...current, pendingInputs: [{
      id: "input-A", sessionId, runId: "run-1", occurredAt: "2026-10-22T00:00:00Z",
      placement: "follow-up", status: "paused", revision: 1, preview: "A retained input",
      truncated: false, unsafeCharactersReplaced: false,
    }] }));
    let release!: () => void;
    const retained = { draft: { ...createEmptyPromptDraft(), parts: [{ type: "text" as const, text: "Only A input" }] }, structurePreserved: true };
    const discardSessionInput = vi.fn(runtime.actions.discardSessionInput);
    const actions = { ...runtime.actions, discardSessionInput,
      readSessionInputDraft: vi.fn(async () => {
        if (operation !== "restore-save") await new Promise<void>((resolve) => { release = resolve; });
        return retained;
      }),
      loadProductState: async (id: string) => ({ ...createDefaultProductState(id),
        draft: { ...createEmptyPromptDraft(), parts: [{ type: "text" as const, text: id === sessionId ? "A draft" : "B draft" }] },
      }),
      saveProductState: vi.fn(async (state: WorkbenchProductState) => {
        if (operation === "restore-save") await new Promise<void>((resolve) => { release = resolve; });
        return state;
      }),
    };
    render(<ProjectionProvider store={runtime.projection}><Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} /></ProjectionProvider>);
    await waitFor(() => expect(screen.getByTestId("composer").textContent).toContain("A draft"));
    fireEvent.click(await screen.findByRole("button", { name: operation === "edit" ? /编辑待处理输入|Edit retained input/u : /恢复到输入框|Restore to composer/u }));
    await waitFor(() => expect(release).toBeDefined());
    await act(async () => { runtime.projection.applyAuthoritative((current) => ({ ...current, selectedSessionId: "session-B", pendingInputs: [] })); });
    await waitFor(() => expect(screen.getByTestId("composer").textContent).toContain("B draft"));
    await act(async () => release());
    expect(screen.getByTestId("composer").textContent).toContain("B draft");
    expect(screen.getByTestId("composer").textContent).not.toContain("Only A input");
    expect(discardSessionInput).not.toHaveBeenCalled();
    expect(document.querySelector("main")?.getAttribute("data-product-state-ready")).toBe("true");
  });

  test.each([false, true])("discards restored input only after the draft is adopted (edited while saving: %s)", async (edited) => {
    window.history.replaceState(null, "", "/?fixture=changes-ready");
    const runtime = await createAppRuntime({ host: "browser" });
    const sessionId = runtime.projection.getSnapshot().selectedSessionId;
    runtime.projection.applyAuthoritative((current) => ({ ...current, pendingInputs: [{
      id: "input-A", sessionId, runId: "run-1", occurredAt: "2026-10-22T00:00:00Z",
      placement: "follow-up", status: "paused", revision: 1, preview: "A retained input",
      truncated: false, unsafeCharactersReplaced: false,
    }] }));
    let release!: () => void;
    let delayed = false;
    const discardSessionInput = vi.fn(runtime.actions.discardSessionInput);
    const actions = {
      ...runtime.actions, discardSessionInput,
      readSessionInputDraft: async () => ({
        draft: { ...createEmptyPromptDraft(), parts: [{ type: "text" as const, text: "Retained original" }] },
        structurePreserved: true,
      }),
      loadProductState: async (id: string) => ({ ...createDefaultProductState(id),
        draft: { ...createEmptyPromptDraft(), parts: [{ type: "text" as const, text: "Initial draft" }] },
      }),
      saveProductState: async (state: WorkbenchProductState) => {
        if (!delayed && JSON.stringify(state.draft.parts).includes("Retained original")) {
          delayed = true;
          await new Promise<void>((resolve) => { release = resolve; });
        }
        return state;
      },
    };
    render(<ProjectionProvider store={runtime.projection}><Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} /></ProjectionProvider>);
    await waitFor(() => expect(screen.getByTestId("composer").textContent).toContain("Initial draft"));
    fireEvent.click(await screen.findByRole("button", { name: /恢复到输入框|Restore to composer/u }));
    await waitFor(() => expect(release).toBeDefined());
    if (edited) fireEvent.click(screen.getByRole("button", { name: "Edit draft" }));
    await act(async () => release());
    if (edited) {
      expect(screen.getByTestId("composer").textContent).toContain("Keep this goal");
      expect(discardSessionInput).not.toHaveBeenCalled();
      expect(runtime.projection.getSnapshot().pendingInputs.some((input) => input.id === "input-A")).toBe(true);
    } else {
      await waitFor(() => expect(discardSessionInput).toHaveBeenCalledTimes(1));
      expect(screen.getByTestId("composer").textContent).toContain("Retained original");
    }
  });

  test("recovering a retained input waits for the saved composer draft to be readable", async () => {
    window.history.replaceState(null, "", "/?fixture=changes-ready");
    const runtime = await createAppRuntime({ host: "browser" });
    const sessionId = runtime.projection.getSnapshot().selectedSessionId;
    const input = {
      id: "paused-input", sessionId, runId: "run-1", occurredAt: "2026-10-22T00:00:00Z",
      placement: "follow-up" as const, status: "paused" as const, revision: 3, preview: "Earlier follow-up",
      truncated: false, unsafeCharactersReplaced: false,
    };
    runtime.projection.applyAuthoritative(current => ({ ...current, pendingInputs: [input] }));
    const draft = (text: string) => ({ ...createEmptyPromptDraft(), parts: [{ type: "text" as const, text }] });
    let durable: WorkbenchProductState = { ...createDefaultProductState(sessionId), revision: 7, draft: draft("Unsent original draft") };
    const readSessionInputDraft = vi.fn(async () => ({ draft: draft(input.preview), structurePreserved: true }));
    const discardSessionInput = vi.fn(async () => ({ outcome: "APPLIED" as const, sessionId, inputId: input.id, current: [] }));
    const saveProductState = vi.fn(async (state: WorkbenchProductState) => (durable = { ...state, revision: durable.revision + 1 }));
    const actions = { ...runtime.actions, readSessionInputDraft, discardSessionInput, saveProductState,
      loadProductState: vi.fn(async () => durable).mockRejectedValueOnce(new Error("Read interrupted")),
    };
    render(<ProjectionProvider store={runtime.projection}>
      <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
    </ProjectionProvider>);
    const retry = await screen.findByRole("button", { name: /重试恢复草稿|Retry draft recovery/u });
    const restore = await screen.findByRole<HTMLButtonElement>("button", { name: /恢复到输入框|Restore to composer/u });
    const edit = screen.getByRole<HTMLButtonElement>("button", { name: /编辑待处理输入|Edit retained input/u });
    expect.soft(edit.disabled).toBe(true);
    expect.soft(restore.disabled).toBe(true);
    expect(screen.getByRole<HTMLButtonElement>("button", { name: /重新读取|Refresh inputs/u }).disabled).toBe(false);
    await act(async () => { fireEvent.click(restore); });
    expect.soft(readSessionInputDraft).not.toHaveBeenCalled();
    expect.soft(saveProductState).not.toHaveBeenCalled();
    expect.soft(discardSessionInput).not.toHaveBeenCalled();
    expect.soft(durable.draft.parts).toEqual(draft("Unsent original draft").parts);
    fireEvent.click(retry);
    await waitFor(() => expect(restore.disabled).toBe(false));
    expect(edit.disabled).toBe(false);
    fireEvent.click(restore);
    await waitFor(() => expect(discardSessionInput).toHaveBeenCalledExactlyOnceWith(sessionId, input.id, input.revision));
    expect(readSessionInputDraft).toHaveBeenCalledExactlyOnceWith(sessionId, input.id);
    expect(durable.draft.parts).toEqual([...draft("Unsent original draft").parts,
      { type: "text", text: "\n\n" }, ...draft(input.preview).parts]);
  });

  test("retained-input interaction state follows its selected Session", async () => {
    window.history.replaceState(null, "", "/?fixture=changes-ready");
    const runtime = await createAppRuntime({ host: "browser" });
    const firstId = runtime.projection.getSnapshot().selectedSessionId;
    const nextId = runtime.projection.getSnapshot().sessions.find((session) => session.id !== firstId)!.id;
    const input = (sessionId: string) => ({
      id: `input-${sessionId}`, sessionId, runId: `run-${sessionId}`,
      occurredAt: "2026-11-18T00:00:00Z", placement: "follow-up" as const,
      status: "paused" as const, revision: 1, preview: `Retained ${sessionId}`,
      truncated: false, unsafeCharactersReplaced: false,
    });
    runtime.projection.applyAuthoritative((current) => ({ ...current, pendingInputs: [input(firstId)] }));
    const releaseReads = new Map<string, () => void>();
    const readSessionInputDraft = vi.fn((sessionId: string) => new Promise<{
      draft: ReturnType<typeof createEmptyPromptDraft>; structurePreserved: boolean;
    }>((resolve) => {
      releaseReads.set(sessionId, () => resolve({
        draft: { ...createEmptyPromptDraft(), parts: [{ type: "text", text: `Only ${sessionId} input` }] },
        structurePreserved: true,
      }));
    }));
    render(
      <ProjectionProvider store={runtime.projection}>
        <Workbench platform={resolvePlatformBridge()} notices={runtime.notices} actions={{
          ...runtime.actions, readSessionInputDraft,
          loadProductState: async (sessionId) => ({ ...createDefaultProductState(sessionId),
            draft: { ...createEmptyPromptDraft(), parts: [{ type: "text", text: `${sessionId} draft` }] },
          }),
        }} />
      </ProjectionProvider>,
    );
    await waitFor(() => expect(screen.getByTestId("composer").textContent).toContain(`${firstId} draft`));
    const edit = () => screen.getByRole("button", { name: /编辑待处理输入|Edit retained input/u }) as HTMLButtonElement;
    fireEvent.click(await screen.findByRole("button", { name: /编辑待处理输入|Edit retained input/u }));
    await waitFor(() => expect(releaseReads.has(firstId)).toBe(true));

    // SessionProjectionCoordinator publishes a hydrated target snapshot in one
    // replacement; both Sessions can have retained inputs without an empty frame.
    await act(async () => {
      runtime.projection.applyAuthoritative((current) => ({
        ...current, selectedSessionId: nextId, phase: "idle", pendingInputs: [input(nextId)],
      }));
    });
    await waitFor(() => expect(screen.getByTestId("composer").textContent).toContain(`${nextId} draft`));
    expect(edit().disabled).toBe(false);
    fireEvent.click(edit());
    await waitFor(() => expect(readSessionInputDraft).toHaveBeenCalledWith(nextId, input(nextId).id));
    expect(edit().disabled).toBe(true);

    await act(async () => { releaseReads.get(firstId)!(); });
    expect(edit().disabled).toBe(true);
    expect(screen.getByTestId("composer").textContent).not.toContain(`Only ${firstId} input`);
    await act(async () => { releaseReads.get(nextId)!(); });
    expect(edit().disabled).toBe(false);
    expect(screen.getByTestId("composer").textContent).toContain(`Only ${nextId} input`);
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe(nextId);
  });

  test("binds task commands to the selected task in the same visual commit", async () => {
    window.history.replaceState(null, "", "/?fixture=changes-ready");
    const runtime = await createAppRuntime({ host: "browser" });
    const archiveSession = vi.fn(async () => true);
    let registry: CommandRegistry | undefined;
    const original = CommandRegistry.prototype.register;
    const registration = vi.spyOn(CommandRegistry.prototype, "register").mockImplementation(function (
      this: CommandRegistry, command: CommandDefinition,
    ) { registry = this; return original.call(this, command); });
    function Probe({ ready }: { ready: boolean }) {
      useLayoutEffect(() => { if (ready) void registry?.execute("session.archive"); }, [ready]);
      return null;
    }
    const actions = { ...runtime.actions, archiveSession };
    const platform = resolvePlatformBridge();
    const tree = (ready: boolean) => <ProjectionProvider store={runtime.projection}>
      <Workbench platform={platform} actions={actions} notices={runtime.notices} />
      <Probe ready={ready} />
    </ProjectionProvider>;
    try {
      const view = render(tree(false));
      const selectedId = runtime.projection.getSnapshot().selectedSessionId;
      await waitFor(() => {
        // Loading the selected draft updates navigation callbacks before the first activity frame.
        expect(screen.getByTestId("composer").dataset.identity?.startsWith(`${selectedId}:`)).toBe(true);
        expect(registry?.isEnabled("session.archive")).toBe(true);
      });
      const initialRegistrationCount = registration.mock.calls.length;
      act(() => {
        runtime.projection.applyAuthoritative((current) => ({
          ...current,
          modelActivity: {
            runId: "command-registry-run",
            phase: "reasoning",
            startedAt: "2026-09-11T08:00:00Z",
            lastProgressAt: "2026-09-11T08:00:01Z",
            progressCharacters: 1,
          },
        }));
      });
      expect(registration.mock.calls).toHaveLength(initialRegistrationCount);
      const snapshot = runtime.projection.getSnapshot();
      const target = snapshot.sessions.find((session) => session.id !== snapshot.selectedSessionId)!;
      expect(target).toBeDefined();
      act(() => {
        runtime.projection.applyAuthoritative((current) => ({ ...current, selectedSessionId: target.id }));
        view.rerender(tree(true));
      });
      await waitFor(() => expect(archiveSession).toHaveBeenCalledOnce());
      expect(archiveSession).toHaveBeenCalledWith(target.id, true);
    } finally { registration.mockRestore(); }
  });

  beforeEach(() => {
    window.history.replaceState(null, "", "/?fixture=empty");
    window.sessionStorage.clear();
    vi.stubGlobal("matchMedia", vi.fn(() => ({
      matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn(),
    })));
    vi.stubGlobal("ResizeObserver", class {
      observe() {}
      unobserve() {}
      disconnect() {}
    });
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState(null, "", "/");
  });

  test.each([false, true])("persists the environment without replacing the editor and creates lazily (save available: %s)", async (saveAvailable) => {
    const runtime = await createAppRuntime({ host: "browser" });
    const loadProductState = vi.fn(runtime.actions.loadProductState);
    const saveProductState = vi.fn(async (state: WorkbenchProductState) => saveAvailable ? state : undefined);
    const newSession = vi.fn(runtime.actions.newSession);
    const createManagedWorktree = vi.fn(async () => { throw new Error("Must remain lazy until send"); });
    const actions = { ...runtime.actions, loadProductState, saveProductState, newSession, createManagedWorktree };
    render(
      <ProjectionProvider store={runtime.projection}>
        <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
      </ProjectionProvider>,
    );
    await waitFor(() => expect(screen.getByTestId("composer").getAttribute("data-identity")).toMatch(/^new:/u));
    fireEvent.click(screen.getByText("Edit draft"));
    await waitFor(() => expect(saveProductState).toHaveBeenCalledTimes(1));
    saveProductState.mockClear();
    const identity = screen.getByTestId("composer").getAttribute("data-identity");
    await act(async () => { fireEvent.click(screen.getByText("Choose Worktree")); });

    expect(screen.getByTestId("composer").getAttribute("data-environment")).toBe("worktree");
    expect(screen.getByTestId("composer").getAttribute("data-identity")).toBe(identity);
    expect(screen.getByTestId("composer").textContent).toContain("Keep this goal");
    expect(newSession).not.toHaveBeenCalled();
    expect(loadProductState).toHaveBeenCalledTimes(1);
    expect(createManagedWorktree).not.toHaveBeenCalled();

    await act(async () => { fireEvent.click(screen.getByText("Choose Local")); });
    await waitFor(() => expect(saveProductState).toHaveBeenCalled());
    expect(screen.getByTestId("composer").getAttribute("data-environment"))
      .toBe(saveAvailable ? "local" : "worktree");
    expect(screen.getByTestId("composer").getAttribute("data-identity")).toBe(identity);
    expect(screen.getByTestId("composer").textContent).toContain("Keep this goal");
  });

  test.each([
    ["new task", "empty"],
    ["existing task", "changes-ready"],
  ])("restores the next-Run model for a %s and submits that exact profile", async (_label, fixture) => {
    window.history.replaceState(null, "", `/?fixture=${fixture}`);
    const runtime = await createAppRuntime({ host: "browser" });
    const sessionId = runtime.projection.getSnapshot().selectedSessionId;
    let persisted = createDefaultProductState(sessionId);
    const submitComposerIntent = fixtureSubmission(runtime);
    const actions = {
      ...runtime.actions,
      submitComposerIntent,
      loadProductState: vi.fn(async () => persisted),
      saveProductState: vi.fn(async (state: WorkbenchProductState) => {
        persisted = { ...state, revision: persisted.revision + 1 };
        return persisted;
      }),
    };
    const tree = () => <ProjectionProvider store={runtime.projection}>
      <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
    </ProjectionProvider>;

    const first = render(tree());
    await waitFor(() => expect(screen.getByTestId("composer").dataset.modelProfile).toBe("profile-flash"));
    fireEvent.click(screen.getByText("Choose Pro"));
    await waitFor(() => expect(screen.getByTestId("composer").dataset.modelProfile).toBe("profile-pro"));
    await waitFor(() => expect(productDraftModelProfileId(persisted.draft)).toBe("profile-pro"));
    first.unmount();

    render(tree());
    await waitFor(() => expect(screen.getByTestId("composer").dataset.modelProfile).toBe("profile-pro"));
    fireEvent.click(screen.getByText("Edit draft"));
    fireEvent.click(screen.getByText("Submit draft"));
    await waitFor(() => expect(submitComposerIntent).toHaveBeenCalled());
    expect(submitComposerIntent.mock.calls.at(-1)?.[1].modelProfileId).toBe("profile-pro");
    await waitFor(() => expect(screen.getByTestId("composer").dataset.modelProfile)
      .toBe(fixture === "changes-ready" ? "profile-pro" : "profile-flash"));
  });

  test("restores a rejected managed-worktree reservation without creating a second checkout", async () => {
    const runtime = await createAppRuntime({ host: "browser" });
    let persisted = createDefaultProductState("");
    const createManagedWorktree = vi.fn(async (sessionId: string) => ({
      sessionId,
      workspacePath: `/fixture/worktrees/${sessionId}`,
      repositoryRoot: "/fixture/repository",
      baseBranch: "main",
      baseCommit: "a".repeat(40),
      sourceDirty: false,
    }));
    const submitComposerIntent = fixtureSubmission(runtime, "unconfirmed");
    const actions = {
      ...runtime.actions,
      createManagedWorktree,
      submitComposerIntent,
      loadProductState: vi.fn(async () => persisted),
      saveProductState: vi.fn(async (state: WorkbenchProductState) => {
        persisted = { ...state, revision: persisted.revision + 1 };
        return persisted;
      }),
    };
    const tree = () => <ProjectionProvider store={runtime.projection}>
      <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
    </ProjectionProvider>;

    const first = render(tree());
    await waitFor(() => expect(screen.getByTestId("composer").dataset.environment).toBe("local"));
    fireEvent.click(screen.getByText("Choose Worktree"));
    fireEvent.click(screen.getByText(/开始实施|Build a change/u));
    expect(screen.getByTestId("composer").dataset.environment).toBe("worktree");
    fireEvent.click(screen.getByText("Edit draft"));
    fireEvent.click(screen.getByText("Submit draft"));
    await waitFor(() => expect(createManagedWorktree).toHaveBeenCalledOnce());
    await waitFor(() => expect(productDraftExecutionEnvironment(persisted.draft)).toMatchObject({
      kind: "worktree",
      sessionId: createManagedWorktree.mock.calls[0]![0],
    }));
    first.unmount();

    render(tree());
    await waitFor(() => expect(screen.getByTestId("composer").dataset.environment).toBe("worktree"));
    fireEvent.click(screen.getByText("Submit draft"));
    await waitFor(() => expect(submitComposerIntent).toHaveBeenCalledTimes(2));
    expect(createManagedWorktree).toHaveBeenCalledOnce();
  });

  test.each([
    ["original intent", false, "none"],
    ["latest intent", true, "none"],
    ["shared deletion failure", true, "delete"],
    ["shared persistence failure", true, "save"],
  ] as const)("worktree cleanup follows the latest task intent (%s)", async (_scenario, superseded, failure) => {
    window.history.replaceState(null, "", "/?fixture=changes-ready");
    const runtime = await createAppRuntime({ host: "browser" });
    const [first, latest] = runtime.projection.getSnapshot().sessions;
    expect(first).toBeDefined();
    expect(latest).toBeDefined();
    runtime.actions.newSession();
    const reserved = {
      ...createDefaultProductState(""),
      draft: withProductDraftExecutionEnvironment(createEmptyPromptDraft(), {
        kind: "worktree",
        sessionId: "session_pending_navigation",
      }),
    };
    let releaseDeletion!: () => void;
    const deleteSession = vi.fn(() => new Promise<boolean>((resolve) => {
      releaseDeletion = () => resolve(failure !== "delete");
    }));
    const selectSession = vi.fn(runtime.actions.selectSession);
    const saveProductState = vi.fn(async (state: WorkbenchProductState) => failure === "save" ? undefined : state);
    render(
      <ProjectionProvider store={runtime.projection}>
        <Workbench platform={resolvePlatformBridge()} notices={runtime.notices} actions={{
          ...runtime.actions, deleteSession, selectSession, saveProductState,
          loadProductState: async (sessionId) => sessionId === "" ? reserved : createDefaultProductState(sessionId),
        }} />
      </ProjectionProvider>,
    );
    await waitFor(() => expect(screen.getByTestId("composer").dataset.environment).toBe("worktree"));
    const taskButton = (sessionId: string) => document.querySelector(
      `[data-session-id="${sessionId}"] > button`,
    ) as HTMLButtonElement;
    await waitFor(() => expect(taskButton(first!.id)).not.toBeNull());
    fireEvent.click(taskButton(first!.id));
    await waitFor(() => expect(deleteSession).toHaveBeenCalledWith("session_pending_navigation"));
    expect(selectSession).not.toHaveBeenCalled();

    if (superseded) {
      // The newest row waits for the same cleanup instead of starting another
      // deletion or silently requiring a third click after cleanup finishes.
      expect(taskButton(latest!.id).disabled).toBe(false);
      await act(async () => { fireEvent.click(taskButton(latest!.id)); });
      expect(taskButton(latest!.id).disabled).toBe(true);
      expect(selectSession).not.toHaveBeenCalled();
    }
    await act(async () => { releaseDeletion(); });
    expect(deleteSession).toHaveBeenCalledOnce();
    expect(saveProductState).toHaveBeenCalledTimes(failure === "delete" ? 0 : 1);
    if (failure !== "none") {
      expect(selectSession).not.toHaveBeenCalled();
      expect(runtime.projection.getSnapshot().selectedSessionId).toBe("");
      expect(new URLSearchParams(window.location.search).get("session")).toBeNull();
      expect(taskButton(latest!.id).disabled).toBe(false);
    } else {
      const selected = superseded ? latest!.id : first!.id;
      expect(selectSession).toHaveBeenCalledExactlyOnceWith(selected);
      expect(runtime.projection.getSnapshot().selectedSessionId).toBe(selected);
      expect(new URLSearchParams(window.location.search).get("session")).toBe(selected);
    }
  });

  test("task navigation never joins or discards an in-flight worktree creation", async () => {
    window.history.replaceState(null, "", "/?fixture=changes-ready");
    const runtime = await createAppRuntime({ host: "browser" });
    const target = runtime.projection.getSnapshot().sessions[0]!;
    runtime.actions.newSession();
    const draft = {
      ...createEmptyPromptDraft(),
      parts: [{ type: "text" as const, text: "Create an isolated task" }],
    };
    const reserved = {
      ...createDefaultProductState(""),
      draft: withProductDraftExecutionEnvironment(draft, { kind: "worktree" }),
    };
    let rejectCreation!: () => void;
    const createManagedWorktree = vi.fn(() => new Promise<never>((_resolve, reject) => {
      rejectCreation = () => reject(new Error("Creation was not accepted"));
    }));
    const deleteSession = vi.fn(async () => true);
    const selectSession = vi.fn(runtime.actions.selectSession);
    const saveProductState = vi.fn(async (state: WorkbenchProductState) => state);
    render(
      <ProjectionProvider store={runtime.projection}>
        <Workbench platform={resolvePlatformBridge()} notices={runtime.notices} actions={{
          ...runtime.actions, createManagedWorktree, deleteSession, selectSession, saveProductState,
          loadProductState: async () => reserved,
        }} />
      </ProjectionProvider>,
    );
    await waitFor(() => expect(screen.getByTestId("composer").dataset.environment).toBe("worktree"));
    const taskButton = () => document.querySelector(
      `[data-session-id="${target.id}"] > button`,
    ) as HTMLButtonElement;
    await waitFor(() => expect(taskButton()).not.toBeNull());
    fireEvent.click(screen.getByText("Submit draft"));
    await waitFor(() => expect(createManagedWorktree).toHaveBeenCalledOnce());
    await act(async () => { fireEvent.click(taskButton()); });
    expect(taskButton().disabled).toBe(false);
    expect(selectSession).not.toHaveBeenCalled();
    expect(deleteSession).not.toHaveBeenCalled();
    expect(saveProductState).not.toHaveBeenCalled();
    await act(async () => { rejectCreation(); });
    expect(selectSession).not.toHaveBeenCalled();
    expect(deleteSession).not.toHaveBeenCalled();
    expect(saveProductState).not.toHaveBeenCalled();
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe("");
  });

  test("does not get stuck on a deleted worktree when the follow-up draft write fails", async () => {
    const runtime = await createAppRuntime({ host: "browser" });
    const reserved = {
      ...createDefaultProductState(""),
      draft: withProductDraftExecutionEnvironment(createEmptyPromptDraft(), {
        kind: "worktree",
        sessionId: "session_deleted_worktree",
      }),
    };
    const deleteSession = vi.fn(async () => true);
    const saveProductState = vi.fn(async () => undefined);
    const actions = {
      ...runtime.actions,
      createManagedWorktree: vi.fn(async () => { throw new Error("must not recreate before submit"); }),
      deleteSession,
      loadProductState: vi.fn(async () => reserved),
      saveProductState,
    };

    render(
      <ProjectionProvider store={runtime.projection}>
        <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
      </ProjectionProvider>,
    );
    await waitFor(() => expect(screen.getByTestId("composer").dataset.environment).toBe("worktree"));
    fireEvent.click(screen.getByText("Choose Local"));

    await waitFor(() => expect(deleteSession).toHaveBeenCalledWith("session_deleted_worktree"));
    await waitFor(() => expect(screen.getByTestId("composer").dataset.environment).toBe("local"));
    expect(saveProductState).toHaveBeenCalled();
  });

  test("keeps a restored worktree fail-closed but lets the user choose Local when creation is unavailable", async () => {
    const runtime = await createAppRuntime({ host: "browser" });
    const reserved = {
      ...createDefaultProductState(""),
      draft: withProductDraftExecutionEnvironment(createEmptyPromptDraft(), { kind: "worktree" }),
    };
    let persisted = reserved;
    const submitComposerIntent = fixtureSubmission(runtime);
    const { createManagedWorktree: _unsupported, ...supportedActions } = runtime.actions;
    const actions = {
      ...supportedActions,
      submitComposerIntent,
      loadProductState: vi.fn(async () => persisted),
      saveProductState: vi.fn(async (state: WorkbenchProductState) => {
        persisted = { ...state, revision: state.revision + 1 };
        return persisted;
      }),
    };

    render(
      <ProjectionProvider store={runtime.projection}>
        <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
      </ProjectionProvider>,
    );
    await waitFor(() => expect(screen.getByTestId("composer").dataset.environment).toBe("worktree"));

    fireEvent.click(screen.getByText("Submit draft"));
    await screen.findByText("Isolated workspace is unavailable");
    expect(submitComposerIntent).not.toHaveBeenCalled();
    expect(screen.getByTestId("composer").dataset.environment).toBe("worktree");

    fireEvent.click(screen.getByText("Choose Local"));
    await waitFor(() => expect(screen.getByTestId("composer").dataset.environment).toBe("local"));
    await waitFor(() => expect(productDraftExecutionEnvironment(persisted.draft)).toEqual({ kind: "local" }));
  });

  test.each(["unavailable", "rejected"])(
    "retries a transient Product State save without another user edit (%s)",
    async (failure) => {
      const runtime = await createAppRuntime({ host: "browser" });
      let persisted = createDefaultProductState("");
      const saveProductState = vi.fn(async (state: WorkbenchProductState) => {
        if (saveProductState.mock.calls.length === 1) {
          if (failure === "rejected") throw new Error("temporary Product State transport failure");
          return undefined;
        }
        persisted = { ...state, revision: state.revision + 1 };
        return persisted;
      });
      const actions = {
        ...runtime.actions,
        loadProductState: vi.fn(async () => persisted),
        saveProductState,
      };

      render(
        <ProjectionProvider store={runtime.projection}>
          <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
        </ProjectionProvider>,
      );
      await waitFor(() => expect(screen.getByTestId("composer").dataset.identity).toMatch(/^new:/u));
      fireEvent.click(screen.getByText("Edit draft"));

      await waitFor(() => expect(saveProductState).toHaveBeenCalledTimes(2), { timeout: 3_000 });
      expect(persisted.draft.parts).toEqual([{ type: "text", text: "Keep this goal" }]);
    },
  );

  test("never reuses an admission identity retained for a different model profile", async () => {
    window.history.replaceState(null, "", "/?fixture=changes-ready");
    const runtime = await createAppRuntime({ host: "browser" });
    const sessionId = runtime.projection.getSnapshot().selectedSessionId;
    const selected = withProductDraftModelProfileId({
      ...createEmptyPromptDraft(),
      parts: [{ type: "text" as const, text: "Keep this exact task input" }],
    }, "profile-pro");
    const inconsistentRecovery = withProductSubmissionIdentity(
      selected,
      "msg_bound_to_flash",
      sessionId,
      "profile-flash",
    );
    const submitComposerIntent = fixtureSubmission(runtime, "unconfirmed");
    const actions = {
      ...runtime.actions,
      submitComposerIntent,
      loadProductState: vi.fn(async () => ({
        ...createDefaultProductState(sessionId),
        draft: inconsistentRecovery,
      })),
      saveProductState: vi.fn(async (state: WorkbenchProductState) => state),
    };

    render(
      <ProjectionProvider store={runtime.projection}>
        <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
      </ProjectionProvider>,
    );
    await waitFor(() => expect(screen.getByTestId("composer").dataset.modelProfile).toBe("profile-pro"));
    fireEvent.click(screen.getByText("Submit draft"));
    await waitFor(() => expect(submitComposerIntent).toHaveBeenCalledOnce());
    const [, options] = submitComposerIntent.mock.calls[0]!;

    expect(options.modelProfileId).toBe("profile-pro");
    const result = await submitComposerIntent.mock.results[0]!.value;
    expect(productSubmissionId(result.state.draft)).not.toBe("msg_bound_to_flash");
    expect(productSubmissionId(result.state.draft)).not.toBe("");
  });

  test("keeps task evidence visible without inventing an empty draft when Product State loading fails", async () => {
    const runtime = await createAppRuntime({ host: "browser" });
    let available = false;
    const actions = {
      ...runtime.actions,
      loadProductState: vi.fn(async () => {
        if (!available) throw new Error("temporary product-state transport failure");
        return { ...createDefaultProductState(""), draft: {
          version: 1 as const, parts: [{ type: "text" as const, text: "Retained draft" }], attachments: [], metadata: {},
        } };
      }),
      saveProductState: vi.fn(runtime.actions.saveProductState),
    };
    render(
      <ProjectionProvider store={runtime.projection}>
        <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
      </ProjectionProvider>,
    );

    await waitFor(() => expect(screen.getByRole("button", { name: "Retry draft recovery" })).toBeTruthy());
    expect(document.querySelector("main")?.getAttribute("data-product-state-ready")).toBe("true");
    expect(screen.queryByTestId("composer")).toBeNull();
    expect(actions.saveProductState).not.toHaveBeenCalled();
    available = true;
    fireEvent.click(screen.getByRole("button", { name: "Retry draft recovery" }));
    expect((screen.getByRole("button", { name: "Restoring draft…" }) as HTMLButtonElement).disabled).toBe(true);
    await waitFor(() => expect(screen.getByTestId("composer").textContent).toContain("Retained draft"));
    expect(actions.loadProductState).toHaveBeenCalledTimes(2);
  });

  test("admits an isolated task beside a background Run and keeps selected-task review independent", async () => {
    window.history.replaceState(null, "", "/?fixture=delivery-ready");
    const runtime = await createAppRuntime({ host: "browser" });
    const selected = runtime.projection.getSnapshot().sessions.find(
      (session) => session.id === runtime.projection.getSnapshot().selectedSessionId,
    )!;
    act(() => {
      runtime.projection.applyAuthoritative((current) => ({
        ...current,
        sessions: [
          selected,
          {
            ...selected,
            id: "parallel-background",
            title: "并行修复缓存失效",
            executionEnvironment: "worktree" as const,
            branch: "longo/task-parallel",
            phase: "running" as const,
            taskOutcome: "unavailable" as const,
            workThreadState: "working" as const,
          },
          ...current.sessions.filter((session) => session.id !== selected.id),
        ],
      }));
    });
    const actions = {
      ...runtime.actions,
      maxActiveRuns: 8,
      gitDelivery: {
        preview: vi.fn(async () => true),
        commit: vi.fn(async () => true),
        reconcile: vi.fn(async () => true),
        previewPush: vi.fn(async () => true),
        push: vi.fn(async () => true),
        reconcilePush: vi.fn(async () => true),
        previewPullRequest: vi.fn(async () => true),
        createPullRequest: vi.fn(async () => true),
        reconcilePullRequest: vi.fn(async () => true),
      },
    };
    render(
      <ProjectionProvider store={runtime.projection}>
        <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
      </ProjectionProvider>,
    );

    await waitFor(() => expect(screen.getByTestId("composer").dataset.backgroundTask)
      .toBe("并行修复缓存失效"));
    expect(screen.getByTestId("composer").dataset.backgroundBlocks).toBe("false");
    await waitFor(() => expect(document.querySelector("main")?.getAttribute("data-product-state-ready"))
      .toBe("true"));
    fireEvent.click(screen.getByRole("button", { name: /Review changes|审查变更/u }));
    const review = await screen.findByTestId("review-panel");
    expect(screen.getAllByRole("button").map((button) => button.getAttribute("aria-label") || button.textContent))
      .toContain("Commit changes");
    expect(review.dataset).toMatchObject({
      canDeliver: "false",
      selectedPhase: "completed",
      selectedOutcome: "changes-ready",
      pendingFeedback: "0",
      presentation: "workspace",
    });
  });

  test("does not send native badge IPC for provider-progress projection frames", async () => {
    window.history.replaceState(null, "", "/?fixture=running");
    vi.stubGlobal("requestIdleCallback", vi.fn(() => 1));
    vi.stubGlobal("cancelIdleCallback", vi.fn());
    const runtime = await createAppRuntime({ host: "browser" });
    const setBadge = vi.fn(async () => ({ supported: true as const, value: undefined }));
    const platform = {
      ...resolvePlatformBridge(),
      host: "desktop" as const,
      setBadge,
    };
    const view = render(
      <ProjectionProvider store={runtime.projection}>
        <Workbench platform={platform} actions={runtime.actions} notices={runtime.notices} />
      </ProjectionProvider>,
    );
    await waitFor(() => expect(setBadge).toHaveBeenCalledOnce());

    for (let index = 0; index < 8; index++) {
      await act(async () => {
        runtime.projection.applyAuthoritative((current) => ({
          ...current,
          modelActivity: {
            runId: "native-attention-run",
            phase: "reasoning",
            startedAt: "2026-09-11T08:00:00Z",
            lastProgressAt: `2026-09-11T08:00:${String(index + 1).padStart(2, "0")}Z`,
            progressCharacters: index + 1,
          },
        }));
      });
    }
    expect(setBadge).toHaveBeenCalledOnce();

    await act(async () => {
      runtime.projection.applyAuthoritative((current) => ({
        ...current,
        sessions: current.sessions.map((session, index) => index === 0
          ? { ...session, phase: "failed" as const }
          : session),
      }));
    });
    await waitFor(() => expect(setBadge).toHaveBeenCalledTimes(2));
    view.unmount();
  });

  test("stopping one task cannot block another task or clear its pending stop on a late failure", async () => {
    const runtime = await createAppRuntime({ host: "browser" });
    let failFirst!: (reason: Error) => void;
    let settleSecond!: (accepted: boolean) => void;
    const cancelRun = vi.fn()
      .mockImplementationOnce(() => new Promise<boolean>((_resolve, reject) => { failFirst = reject; }))
      .mockImplementationOnce(() => new Promise<boolean>((resolve) => { settleSecond = resolve; }));
    runtime.projection.applyAuthoritative((current) => ({ ...current, selectedSessionId: "task-a", phase: "running" }));
    render(
      <ProjectionProvider store={runtime.projection}>
        <Workbench platform={resolvePlatformBridge()} notices={runtime.notices} actions={{
          ...runtime.actions, cancelRun,
          loadProductState: async (sessionId) => createDefaultProductState(sessionId),
        }} />
      </ProjectionProvider>,
    );
    const stop = await screen.findByRole("button", { name: "Stop current task" }) as HTMLButtonElement;
    fireEvent.click(stop);
    expect(stop.disabled).toBe(true);
    await act(async () => {
      runtime.projection.applyAuthoritative((current) => ({ ...current, selectedSessionId: "task-b", phase: "running" }));
    });
    expect(stop.disabled).toBe(false);
    fireEvent.click(stop);
    expect(cancelRun).toHaveBeenCalledTimes(2);
    expect(stop.disabled).toBe(true);
    await act(async () => { failFirst(new Error("Task A transport closed")); });
    expect(stop.disabled).toBe(true);
    await act(async () => { settleSecond(false); });
    expect(stop.disabled).toBe(false);
  });

  test.each([false, true])("late admission does not replace another task's draft (accepted: %s)", async (accepted) => {
    const runtime = await createAppRuntime({ host: "browser" });
    let settleAdmission!: (accepted: boolean) => void;
    const submitComposerIntent = vi.fn(async (intent: ComposerIntent, options: ComposerAdmissionOptions) => {
      const result = await runtime.actions.submitComposerIntent(intent, options);
      return new Promise<ComposerAdmissionResult>((resolve) => {
        settleAdmission = (accepted) => resolve({ ...result, outcome: accepted ? "accepted" : "unconfirmed" });
      });
    });
    const actions = {
      ...runtime.actions,
      submitComposerIntent,
      loadProductState: async (sessionId: string) => ({
        ...createDefaultProductState(sessionId),
        draft: { version: 1 as const, parts: [{ type: "text" as const, text: sessionId ? "Other task goal" : "" }], attachments: [], metadata: {} },
      }),
      saveProductState: vi.fn(async (state: WorkbenchProductState, _expectedDraft?: WorkbenchProductState["draft"]) => state),
    };
    render(
      <ProjectionProvider store={runtime.projection}>
        <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
      </ProjectionProvider>,
    );
    await waitFor(() => expect(screen.getByTestId("composer").getAttribute("data-identity")).toMatch(/^new:/u));
    fireEvent.click(screen.getByText("Edit draft"));
    fireEvent.click(screen.getByText("Submit draft"));
    await waitFor(() => expect(settleAdmission).toBeDefined());
    expect(submitComposerIntent).toHaveBeenCalledTimes(1);
    await act(async () => {
      runtime.projection.applyAuthoritative((current) => ({ ...current, selectedSessionId: "other-task" }));
    });
    await waitFor(() => expect(screen.getByTestId("composer").textContent).toContain("Other task goal"));
    const identity = screen.getByTestId("composer").getAttribute("data-identity");
    await act(async () => { settleAdmission(accepted); });
    expect(screen.getByTestId("composer").getAttribute("data-identity")).toBe(identity);
    expect(screen.getByTestId("composer").textContent).toContain("Other task goal");
    expect(screen.getByTestId("composer").textContent).not.toContain("Keep this goal");
    if (accepted) {
      expect(actions.saveProductState.mock.calls[1]?.[1])
        .toEqual(actions.saveProductState.mock.calls[0]?.[0].draft);
      // First admission navigates from the workspace draft to a Java Session.
      // Its source slot must still be cleared, even though that editor is gone.
      expect(actions.saveProductState.mock.calls.some(([state]) =>
        state.sessionId === "" && state.draft.parts.length === 0)).toBe(true);
    } else {
      expect(actions.saveProductState).toHaveBeenCalledTimes(1);
      expect(productSubmissionId(actions.saveProductState.mock.calls[0]![0].draft)).not.toBe("");
    }
  });

  test.each([false, true])("late clear persistence cannot restore or overwrite another task (saved: %s)", async (saved) => {
    const runtime = await createAppRuntime({ host: "browser" });
    let settleClear!: () => void;
    const saveProductState = vi.fn()
      .mockImplementationOnce(async (state: WorkbenchProductState) => state)
      .mockImplementationOnce((state: WorkbenchProductState) => new Promise<WorkbenchProductState | undefined>((resolve) => {
        settleClear = () => resolve(saved ? state : undefined);
      }));
    const actions = {
      ...runtime.actions,
      submitComposerIntent: fixtureSubmission(runtime), saveProductState,
      loadProductState: async (sessionId: string) => ({
        ...createDefaultProductState(sessionId),
        draft: { version: 1 as const, parts: [{ type: "text" as const, text: sessionId ? "Other task goal" : "" }], attachments: [], metadata: {} },
      }),
    };
    render(
      <ProjectionProvider store={runtime.projection}>
        <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
      </ProjectionProvider>,
    );
    await waitFor(() => expect(screen.getByTestId("composer").getAttribute("data-identity")).toMatch(/^new:/u));
    fireEvent.click(screen.getByText("Edit draft"));
    await act(async () => { fireEvent.click(screen.getByText("Submit draft")); });
    expect(saveProductState).toHaveBeenCalledTimes(2);
    await act(async () => {
      runtime.projection.applyAuthoritative((current) => ({ ...current, selectedSessionId: "other-task" }));
    });
    await waitFor(() => expect(screen.getByTestId("composer").textContent).toContain("Other task goal"));
    await act(async () => { settleClear(); });
    expect(screen.getByTestId("composer").textContent).toContain("Other task goal");
  });
  test("submission acknowledgement waits for its retained identity before dispatch", async () => {
    const runtime = await createAppRuntime({ host: "browser" });
    let release!: () => void;
    const dispatch = vi.fn();
    const submitComposerIntent = fixtureSubmission(runtime, "unconfirmed", dispatch);
    const saveProductState = vi.fn((state: WorkbenchProductState) => new Promise<WorkbenchProductState>((resolve) => {
      release = () => resolve({ ...state, revision: state.revision + 1 });
    }));
    render(<ProjectionProvider store={runtime.projection}>
      <Workbench platform={resolvePlatformBridge()} notices={runtime.notices} actions={{
        ...runtime.actions, submitComposerIntent, saveProductState,
        loadProductState: async () => createDefaultProductState(""),
      }} />
    </ProjectionProvider>);
    await waitFor(() => expect(screen.getByTestId("composer").dataset.identity).toMatch(/^new:/u));
    fireEvent.click(screen.getByText("Edit draft"));
    fireEvent.click(screen.getByText("Submit draft"));
    await waitFor(() => expect(release).toBeDefined());
    expect(dispatch).not.toHaveBeenCalled();
    await act(async () => { release(); });
    await waitFor(() => expect(dispatch).toHaveBeenCalledTimes(1));
  });

  test.each(["unavailable", "rejected"])("submission acknowledgement does not dispatch when identity persistence is %s", async (failure) => {
    const runtime = await createAppRuntime({ host: "browser" });
    const dispatch = vi.fn();
    const saveProductState = vi.fn(async (_state: WorkbenchProductState) => {
      if (failure === "rejected") throw new Error("identity persistence unavailable");
      return undefined;
    });
    render(<ProjectionProvider store={runtime.projection}>
      <Workbench platform={resolvePlatformBridge()} notices={runtime.notices} actions={{
        ...runtime.actions, submitComposerIntent: fixtureSubmission(runtime, "unconfirmed", dispatch), saveProductState,
        loadProductState: async () => createDefaultProductState(""),
      }} />
    </ProjectionProvider>);
    await waitFor(() => expect(screen.getByTestId("composer").dataset.identity).toMatch(/^new:/u));
    fireEvent.click(screen.getByText("Edit draft"));
    await act(async () => { fireEvent.click(screen.getByText("Submit draft")); });
    expect(saveProductState).toHaveBeenCalled();
    expect(dispatch).not.toHaveBeenCalled();
    expect(screen.getByTestId("composer").textContent).toContain("Keep this goal");
  });

  test("submission acknowledgement retains the original input and Session identity after an uncertain receipt", async () => {
    const runtime = await createAppRuntime({ host: "browser" });
    let persisted = createDefaultProductState("");
    const requests: WorkbenchProductState[] = [];
    const submitComposerIntent = fixtureSubmission(runtime, "unconfirmed", (state) => requests.push(state));
    const actions = {
      ...runtime.actions, submitComposerIntent,
      loadProductState: async () => persisted,
      saveProductState: vi.fn(async (state: WorkbenchProductState) => {
        persisted = { ...state, revision: persisted.revision + 1 };
        return persisted;
      }),
    };
    const tree = () => <ProjectionProvider store={runtime.projection}>
      <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
    </ProjectionProvider>;
    const first = render(tree());
    await waitFor(() => expect(screen.getByTestId("composer").dataset.identity).toMatch(/^new:/u));
    fireEvent.click(screen.getByText("Edit draft"));
    await act(async () => { fireEvent.click(screen.getByText("Submit draft")); });
    await waitFor(() => expect(requests).toHaveLength(1));
    const original = requests[0]!.draft;
    expect(productSubmissionId(original)).not.toBe("");
    first.unmount();
    render(tree());
    await waitFor(() => expect(screen.getByTestId("composer").textContent).toContain("Keep this goal"));
    await act(async () => { fireEvent.click(screen.getByText("Submit draft")); });
    await waitFor(() => expect(requests).toHaveLength(2));
    expect(requests[1]!.draft).toEqual(original);
    expect(persisted.draft).toEqual(original);
  });

});

function fixtureSubmission(
  runtime: Awaited<ReturnType<typeof createAppRuntime>>,
  outcome: ComposerAdmissionResult["outcome"] = "accepted",
  dispatched: (state: WorkbenchProductState) => void = () => undefined,
) {
  return vi.fn(async (intent: ComposerIntent, options: ComposerAdmissionOptions): Promise<ComposerAdmissionResult> => {
    const result = await runtime.actions.submitComposerIntent(intent, options);
    if (result.outcome !== "accepted") return result;
    dispatched(result.state);
    return { ...result, outcome };
  });
}
