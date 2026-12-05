import { withRunAdmissionProjection } from "@/app/bootstrap/run-admission-projection";
import { createWorkbenchFixture } from "@/projection/fixtures/workbench-fixture";
import { SessionProjectionCoordinator } from "@/projection/session-projection-coordinator";
import { ProjectionStore } from "@ohyusu/longo-app-client/projection";
import { describe, expect, test, vi } from "vitest";

function fixture(targetExists = false) {
  const view = new ProjectionStore(createWorkbenchFixture());
  const projections = new SessionProjectionCoordinator(view, vi.fn(), (commit) => commit());
  type Receipt = { readonly outcome: "STARTED" | "ALREADY_COMMITTED" };
  let resolve!: (receipt: Receipt) => void;
  let reject!: (cause: Error) => void;
  const promise = new Promise<Receipt>((accept, fail) => {
    resolve = accept;
    reject = fail;
  });
  const response = { promise, resolve, reject };
  const onAlreadyCommitted = vi.fn();
  if (targetExists) projections.controllerForSession("session-submitted");
  projections.newTask();
  const pending = withRunAdmissionProjection({
    projections,
    sessionId: "session-submitted",
    prompt: "Input for the submitted task",
    fromDisplayedDraft: true,
    start: () => response.promise,
    onAlreadyCommitted,
  });
  return { view, projections, response, onAlreadyCommitted, pending };
}

for (const targetExists of [false, true]) describe(`Run admission presentation (existing target: ${targetExists})`, () => {
  test("a rejected submission clears only its own prompt after task navigation", async () => {
    const { projections, response, pending } = fixture(targetExists);
    const submitted = projections.controllerForSession("session-submitted");
    projections.selectSession("session-current");
    const current = projections.controllerForSession("session-current");
    current.queueUserPrompt("Keep the current task input");
    const rejected = expect(pending).rejects.toThrow("admission rejected");
    response.reject(new Error("admission rejected"));
    await rejected;

    expect(submitted.hasQueuedUserPrompt()).toBe(false);
    expect(current.hasQueuedUserPrompt()).toBe(true);
  });

  test("an already-committed response does not navigate away from a newer draft", async () => {
    const { view, projections, response, pending, onAlreadyCommitted } = fixture(targetExists);
    projections.newTask();
    projections.selected.queueUserPrompt("Keep the new draft input");
    response.resolve({ outcome: "ALREADY_COMMITTED" });
    await pending;

    expect(onAlreadyCommitted).not.toHaveBeenCalled();
    expect(view.getSnapshot().selectedSessionId).toBe("");
    expect(projections.selected.hasQueuedUserPrompt()).toBe(true);
    expect(projections.controllerForSession("session-submitted").hasQueuedUserPrompt()).toBe(false);
  });

  test("an already-committed response refreshes the task when the user stayed on it", async () => {
    const { response, pending, onAlreadyCommitted } = fixture(targetExists);
    response.resolve({ outcome: "ALREADY_COMMITTED" });
    await pending;
    expect(onAlreadyCommitted).toHaveBeenCalledOnce();
  });

  test("a start acknowledgement keeps input until the authoritative start event", async () => {
    const { projections, response, pending } = fixture(targetExists);
    const submitted = projections.controllerForSession("session-submitted");
    response.resolve({ outcome: "STARTED" });
    await pending;
    expect(submitted.hasQueuedUserPrompt()).toBe(true);
    expect(submitted.activeRunId()).toBe("");
  });
});
