import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import { useWorkbenchInteractions } from "@/product/shell/use-workbench-interactions";
import {
  createWorkbenchFixture, createRunningWorkbenchFixture, createQuestionWorkbenchFixture, createInterruptedChangesFixture,
} from "@/projection/fixtures/workbench-fixture";
import { act, renderHook } from "@testing-library/react";
import { describe, expect, test, vi } from "vitest";

type Interactions = ReturnType<typeof useWorkbenchInteractions>;
const scenarios = [
  { name: "approval", fixture: createWorkbenchFixture,
    invoke: (view: Interactions, id: string) => view.approve(`approval-${id}`, "ONCE", "allow"),
    pending: (view: Interactions) => view.approvalDecision },
  { name: "denial", fixture: createWorkbenchFixture,
    invoke: (view: Interactions, id: string) => view.deny(`approval-${id}`, "deny"),
    pending: (view: Interactions) => view.approvalDecision },
  { name: "question", fixture: createQuestionWorkbenchFixture,
    invoke: (view: Interactions, id: string) => view.answerQuestion(`question-${id}`, "answer"),
    pending: (view: Interactions) => view.submittingQuestionId },
  { name: "recovery", fixture: createInterruptedChangesFixture,
    invoke: (view: Interactions, id: string) => view.reconcile(`recovery-${id}`),
    pending: (view: Interactions) => view.reconcilingRowId },
  { name: "stop", fixture: createRunningWorkbenchFixture,
    invoke: (view: Interactions) => view.cancelRun(),
    pending: (view: Interactions) => view.cancelPending },
];

function owned(snapshot: ProjectionSnapshot, id: string): ProjectionSnapshot {
  return {
    ...snapshot, selectedSessionId: `task-${id}`,
    usage: { ...snapshot.usage, runId: `run-${id}` },
    pendingApprovals: snapshot.pendingApprovals.map((row) => ({ ...row, approvalId: `approval-${id}` })),
    pendingQuestions: snapshot.pendingQuestions.map((row) => ({ ...row, interactionId: `question-${id}` })),
  };
}

function deferred() {
  let resolve!: (value: boolean) => void;
  let reject!: (reason: Error) => void;
  const promise = new Promise<boolean>((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
}

function actions(call: () => Promise<boolean>) {
  return { approve: call, deny: call, answerQuestion: call, reconcile: call, cancelRun: call };
}

describe.each(scenarios)("$name UI receipt ownership", (scenario) => {
  test.each(["accepted", "refused", "transport-error"])("late %s cannot settle another task's request", async (outcome) => {
    const first = deferred();
    const second = deferred();
    const call = vi.fn().mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise);
    const callbacks = actions(call);
    const { result, rerender } = renderHook((projection) => useWorkbenchInteractions(projection, callbacks, callbacks.reconcile),
      { initialProps: owned(scenario.fixture(), "a") });
    act(() => { void scenario.invoke(result.current, "a"); });
    expect(scenario.pending(result.current)).toBeTruthy();
    rerender(owned(scenario.fixture(), "b"));
    expect(scenario.pending(result.current)).toBeFalsy();
    act(() => { void scenario.invoke(result.current, "b"); });
    expect(call).toHaveBeenCalledTimes(2);
    await act(async () => {
      if (outcome === "transport-error") first.reject(new Error("late transport failure"));
      else first.resolve(outcome === "accepted");
    });
    expect(scenario.pending(result.current)).toBeTruthy();
    await act(async () => { second.resolve(false); });
    expect(scenario.pending(result.current)).toBeFalsy();
  });

  test("deduplicates synchronous activation and waits for Java settlement after acknowledgement", async () => {
    const request = deferred();
    const call = vi.fn(() => request.promise);
    const callbacks = actions(call);
    const snapshot = owned(scenario.fixture(), "a");
    const { result, rerender } = renderHook((projection) => useWorkbenchInteractions(projection, callbacks, callbacks.reconcile),
      { initialProps: snapshot });
    act(() => {
      void scenario.invoke(result.current, "a");
      void scenario.invoke(result.current, "a");
    });
    expect(call).toHaveBeenCalledTimes(1);
    await act(async () => { request.resolve(true); });
    expect(scenario.pending(result.current)).toBeTruthy();
    rerender({ ...snapshot, phase: "answered", pendingApprovals: [], pendingQuestions: [], committedRows: [] });
    expect(scenario.pending(result.current)).toBeFalsy();
  });
});

test("a new Run in the same task does not inherit an old stop request", async () => {
  const request = deferred();
  const callbacks = actions(vi.fn(() => request.promise));
  const initial = owned(createRunningWorkbenchFixture(), "a");
  const { result, rerender } = renderHook((projection) => useWorkbenchInteractions(projection, callbacks, callbacks.reconcile),
    { initialProps: initial });
  act(() => { void result.current.cancelRun(); });
  expect(result.current.cancelPending).toBe(true);
  rerender({ ...initial, usage: { ...initial.usage, runId: "run-next" } });
  expect(result.current.cancelPending).toBe(false);
  await act(async () => { request.resolve(false); });
  expect(result.current.cancelPending).toBe(false);
});
