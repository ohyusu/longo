import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { waitFor } from "@testing-library/react";
import {
  DEFAULT_CLIENT_CAPABILITIES,
  type AppByteTransport,
  type InitializeResult,
  type RunInputPlacement,
  type SessionInputItem,
  type SessionInputMutationResult,
  type SessionTranscriptResult,
  type TransportExit,
} from "@ohyusu/longo-app-client/client";
import { createEmptyPromptDraft, promptDraftToProductState, type ComposerIntent } from "@ohyusu/longo-app-client/prompt";
import { createAppRuntime } from "./runtime-fixtures/create-legacy-runtime";
import { createDefaultProductState, productSubmissionSessionId, withProductSubmissionIdentity } from "@/product/state/product-state";
import { AppWebSocketTransport } from "@/transport/app-websocket-transport";

const SESSION = "session-input-fixture";
const RUN = "run-input-fixture";
const INPUT = "input-guidance";
const PREVIEW = "Keep the exact public contract";
const WHEN = "2026-10-28T00:00:00Z";
type Runtime = Awaited<ReturnType<typeof createAppRuntime>>;
type Intent = "steer" | "queue";
type WireRequest = {
  readonly id: string;
  readonly method: string;
  readonly params: Readonly<Record<string, unknown>>;
};

beforeEach(() => {
  vi.stubEnv("DEV", false);
  window.sessionStorage.clear();
});

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllEnvs();
  window.sessionStorage.clear();
});

for (const intent of ["steer", "queue"] as const) {
  test(`${intent}: an unanswered request is not an accepted pending input`, async () => {
    await withRunningRuntime(async (runtime, transport) => {
      const pending = submit(runtime, { type: intent, draft: draft(INPUT) });
      await bounded(transport.heldRequest.promise);
      expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]);
      transport.rejectTerminal();
      expect((await bounded(pending)).outcome).not.toBe("accepted");
    });
  });

  test(`${intent}: definite pre-admission terminal rejection retains no invented input`, async () => {
    await withRunningRuntime(async (runtime, transport) => {
      const pending = submit(runtime, { type: intent, draft: draft(INPUT) });
      await bounded(transport.heldRequest.promise);
      // AppServerRuntime.requireActiveRun rejects before prompt preparation or Run control.
      // The client still has the older active observation; this input ID was never admitted.
      transport.rejectTerminal();
      expect((await bounded(pending)).outcome).not.toBe("accepted");
      expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]);
      expect(transport.controlRequests()).toHaveLength(1);
    });
  });

  test(`${intent}: connection loss does not turn unanswered admission into retention`, async () => {
    await withRunningRuntime(async (runtime, transport) => {
      const pending = submit(runtime, { type: intent, draft: draft(INPUT) });
      await bounded(transport.heldRequest.promise);
      await bounded(transport.close());
      expect((await bounded(pending)).outcome).not.toBe("accepted");
      expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]);
      expect(transport.controlRequests()).toHaveLength(1);
    });
  });

  test(`${intent}: accepted current input remains visible from the authoritative inbox`, async () => {
    await withRunningRuntime(async (runtime, transport) => {
      const pending = submit(runtime, { type: intent, draft: draft(INPUT) });
      await bounded(transport.heldRequest.promise);
      transport.items = [inputItem(placement(intent))];
      transport.accept(placement(intent));
      expect((await bounded(pending)).outcome).toBe("accepted");
      await waitFor(() => expect(runtime.projection.getSnapshot().pendingInputs).toEqual([
        expect.objectContaining({
          id: INPUT, sessionId: SESSION, runId: RUN, status: "pending",
          placement: intent === "queue" ? "follow-up" : "steering", preview: PREVIEW,
        }),
      ]), { timeout: 2_000 });
      expect(transport.controlRequests()).toHaveLength(1);
    });
  });

  test(`${intent}: historical acceptance cannot resurrect an already consumed input`, async () => {
    await withRunningRuntime(async (runtime, transport) => {
      const pending = submit(runtime, { type: intent, draft: draft(INPUT) });
      await bounded(transport.heldRequest.promise);
      // Same-ID replay can return accepted=true after the input leaves the current inbox.
      transport.items = [];
      transport.accept(placement(intent));
      expect((await bounded(pending)).outcome).toBe("accepted");
      expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]);
      expect(transport.controlRequests()).toHaveLength(1);
    });
  });

  test(`${intent}: consumption observed before the receipt stays consumed`, async () => {
    await withRunningRuntime(async (runtime, transport) => {
      const pending = submit(runtime, { type: intent, draft: draft(INPUT) });
      await bounded(transport.heldRequest.promise);
      transport.inputEvent("run/input-queued", placement(intent));
      await waitFor(() => expect(runtime.projection.getSnapshot().pendingInputs).toHaveLength(1),
        { timeout: 2_000 });
      transport.inputEvent("run/input-consumed", placement(intent));
      await waitFor(() => expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]),
        { timeout: 2_000 });
      transport.accept(placement(intent));
      expect((await bounded(pending)).outcome).toBe("accepted");
      expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]);
      expect(runtime.projection.getSnapshot().committedRows).toEqual(expect.arrayContaining([
        expect.objectContaining({ id: `prompt:${INPUT}`, kind: "user-prompt", text: PREVIEW }),
      ]));
    });
  });
}

for (const intent of ["steer", "queue"] as const) {
  test(`input observation: ${intent} late pending snapshot cannot undo consumption`, async () => {
    await withRunningRuntime(async (runtime, transport) => {
      transport.inputEvent("run/input-queued", placement(intent));
      await waitFor(() => expect(runtime.projection.getSnapshot().pendingInputs).toHaveLength(1),
        { timeout: 2_000 });
      transport.holdInputRead = true;
      transport.items = [inputItem(placement(intent))];
      const pending = submit(runtime, { type: intent, draft: draft(INPUT) });
      await bounded(transport.heldRequest.promise);
      transport.accept(placement(intent));
      await bounded(transport.heldInputRead.promise);
      transport.inputEvent("run/input-consumed", placement(intent));
      await waitFor(() => expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]),
        { timeout: 2_000 });
      transport.releaseInputRead();
      expect((await bounded(pending)).outcome).toBe("accepted");
      expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]);
    });
  });

  test(`input observation: ${intent} late empty snapshot cannot erase a queued input`, async () => {
    await withRunningRuntime(async (runtime, transport) => {
      transport.holdInputRead = true;
      const pending = submit(runtime, { type: intent, draft: draft(INPUT) });
      await bounded(transport.heldRequest.promise);
      transport.accept(placement(intent));
      await bounded(transport.heldInputRead.promise);
      transport.inputEvent("run/input-queued", placement(intent));
      await waitFor(() => expect(runtime.projection.getSnapshot().pendingInputs).toHaveLength(1),
        { timeout: 2_000 });
      transport.releaseInputRead();
      expect((await bounded(pending)).outcome).toBe("accepted");
      expect(runtime.projection.getSnapshot().pendingInputs).toEqual([
        expect.objectContaining({ id: INPUT, status: "pending", preview: PREVIEW }),
      ]);
    });
  });

  test(`input observation: ${intent} empty queued consumed ABA rejects an older snapshot`, async () => {
    await withRunningRuntime(async (runtime, transport) => {
      transport.holdInputRead = true;
      transport.items = [inputItem(placement(intent))];
      const pending = submit(runtime, { type: intent, draft: draft(INPUT) });
      await bounded(transport.heldRequest.promise);
      transport.accept(placement(intent));
      await bounded(transport.heldInputRead.promise);
      // No prompt row can serve as a consumption tombstone: neither event carries preview text.
      transport.inputEvent("run/input-queued", placement(intent), "");
      await waitFor(() => expect(runtime.projection.getSnapshot().pendingInputs).toHaveLength(1),
        { timeout: 2_000 });
      transport.inputEvent("run/input-consumed", placement(intent), "");
      await waitFor(() => expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]),
        { timeout: 2_000 });
      expect(runtime.projection.getSnapshot().committedRows.some((row) => row.id === `prompt:${INPUT}`)).toBe(false);
      transport.releaseInputRead();
      expect((await bounded(pending)).outcome).toBe("accepted");
      expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]);
    });
  });
}

test("input observation: unrelated assistant activity preserves the fresh inbox", async () => {
  await withRunningRuntime(async (runtime, transport) => {
    transport.holdInputRead = true;
    transport.items = [inputItem("STEERING")];
    const pending = submit(runtime, { type: "steer", draft: draft(INPUT) });
    await bounded(transport.heldRequest.promise);
    transport.accept("STEERING");
    await bounded(transport.heldInputRead.promise);
    transport.assistantStarted();
    await waitFor(() => expect(runtime.projection.getSnapshot().modelActivity?.runId).toBe(RUN),
      { timeout: 2_000 });
    transport.releaseInputRead();
    expect((await bounded(pending)).outcome).toBe("accepted");
    expect(runtime.projection.getSnapshot().pendingInputs).toEqual([
      expect.objectContaining({ id: INPUT, status: "pending" }),
    ]);
  });
});

test("input observation: navigation cannot redirect the old Session inbox into a new draft", async () => {
  await withRunningRuntime(async (runtime, transport) => {
    transport.holdInputRead = true;
    transport.items = [inputItem("STEERING")];
    const pending = submit(runtime, { type: "steer", draft: draft(INPUT) });
    await bounded(transport.heldRequest.promise);
    transport.accept("STEERING");
    await bounded(transport.heldInputRead.promise);
    runtime.actions.newSession();
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe("");
    transport.releaseInputRead();
    expect((await bounded(pending)).outcome).toBe("accepted");
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe("");
    expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]);
  });
});

test("input observation: a closed read preserves known acceptance without adopting its snapshot", async () => {
  await withRunningRuntime(async (runtime, transport) => {
    transport.holdInputRead = true;
    transport.items = [inputItem("STEERING")];
    const pending = submit(runtime, { type: "steer", draft: draft(INPUT) });
    await bounded(transport.heldRequest.promise);
    transport.accept("STEERING");
    await bounded(transport.heldInputRead.promise);
    await bounded(transport.close());
    expect((await bounded(pending)).outcome).toBe("accepted");
    expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]);
    expect(transport.controlRequests()).toHaveLength(1);
  });
});

test("a replayed steer receipt does not replace retained FOLLOW_UP placement", async () => {
  await withRunningRuntime(async (runtime, transport) => {
    const pending = submit(runtime, { type: "steer", draft: draft(INPUT) });
    await bounded(transport.heldRequest.promise);
    transport.items = [inputItem("FOLLOW_UP")];
    transport.accept("FOLLOW_UP");
    expect((await bounded(pending)).outcome).toBe("accepted");
    await waitFor(() => expect(runtime.projection.getSnapshot().pendingInputs).toEqual([
      expect.objectContaining({ id: INPUT, placement: "follow-up", status: "pending" }),
    ]), { timeout: 2_000 });
  });
});

test("inbox read failure preserves accepted admission without inventing pending state", async () => {
  await withRunningRuntime(async (runtime, transport) => {
    const pending = submit(runtime, { type: "steer", draft: draft(INPUT) });
    await bounded(transport.heldRequest.promise);
    transport.failInputRead = true;
    transport.accept("STEERING");
    expect((await bounded(pending)).outcome).toBe("accepted");
    expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]);
    expect(transport.controlRequests()).toHaveLength(1);
  });
});

for (const mutation of ["replace", "discard", "promote"] as const) {
  for (const outcome of ["APPLIED", "REVISION_CONFLICT"] as const) {
    test(`input mutation: ${mutation}/${outcome} receipt survives a failed current inbox read`, async () => {
      await withRunningRuntime(async (runtime, transport) => {
        transport.items = [inputItem("FOLLOW_UP")];
        expect(await bounded(runtime.actions.refreshSessionInputs(SESSION))).toBe(true);
        const retained = runtime.projection.getSnapshot().pendingInputs;
        transport.mutationOutcome = outcome;
        transport.failInputRead = true;
        const result = await bounded(mutation === "replace"
          ? runtime.actions.replaceSessionInput(SESSION, INPUT, 1, draft("replacement-input"))
          : mutation === "discard"
            ? runtime.actions.discardSessionInput(SESSION, INPUT, 1)
            : runtime.actions.promoteSessionInput(SESSION, INPUT, 1));
        const expected: SessionInputItem = {
          ...inputItem(mutation === "promote" && outcome === "APPLIED" ? "STEERING" : "FOLLOW_UP"),
          status: mutation === "discard" && outcome === "APPLIED" ? "DISCARDED" : "PENDING",
          revision: outcome === "APPLIED" ? 2 : 3,
        };
        expect(result).toEqual({ sessionId: SESSION, inputId: INPUT, outcome, current: [expected] });
        expect(runtime.projection.getSnapshot().pendingInputs).toBe(retained);
        expect(runtime.notices.getSnapshot()).toEqual(expect.arrayContaining([
          expect.objectContaining({ titleCopy: { key: "inputDock.refreshFailed" } }),
        ]));
        expect(await bounded(runtime.actions.refreshSessionInputs(SESSION))).toBe(false);

        transport.failInputRead = false;
        expect(await bounded(runtime.actions.refreshSessionInputs(SESSION))).toBe(true);
        expect(transport.requests.filter((request) =>
          ["session/input/replace", "session/input/discard", "session/input/promote"].includes(request.method)))
          .toEqual([expect.objectContaining({ method: `session/input/${mutation}`,
            params: expect.objectContaining({ sessionId: SESSION, inputId: INPUT, expectedRevision: 1 }) })]);
        expect(runtime.projection.getSnapshot().pendingInputs).toEqual(
          mutation === "discard" && outcome === "APPLIED" ? [] : [
            expect.objectContaining({ id: INPUT, revision: expected.revision,
              placement: expected.placement === "STEERING" ? "steering" : "follow-up" }),
          ]);
      });
    });
  }
}

test("input observation: a late failed explicit query cannot notify another Session", async () => {
  await withRunningRuntime(async (runtime, transport) => {
    transport.holdInputRead = true;
    const reading = runtime.actions.refreshSessionInputs(SESSION);
    await bounded(transport.heldInputRead.promise);
    runtime.actions.newSession();
    const notices = runtime.notices.getSnapshot();
    transport.releaseInputRead(true);
    expect(await bounded(reading)).toBe(false);
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe("");
    expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]);
    expect(runtime.notices.getSnapshot()).toBe(notices);
    expect(transport.requests.some((request) =>
      ["session/input/replace", "session/input/discard", "session/input/promote"].includes(request.method))).toBe(false);
  });
});

test.each(["new-task", "settled", "next-run"] as const)("a late cancellation error preserves the %s view", async next => {
  await withRunningRuntime(async (runtime, transport) => {
    const cancelling = runtime.actions.cancelRun();
    expect((await bounded(transport.heldRequest.promise)).method).toBe("run/cancel");
    if (next === "new-task") runtime.actions.newSession();
    else {
      transport.finishRun();
      await bounded(transport.heldSessionOpen.promise);
      transport.releaseSessionOpen();
      await bounded(runtime.actions.loadProductState(SESSION));
      await waitFor(() => expect(runtime.projection.getSnapshot().phase).not.toBe("running"));
      if (next === "next-run") {
        expect((await bounded(submit(runtime, { type: "send", draft: draft("input-after-cancel") }))).outcome).toBe("accepted");
      }
    }
    const snapshot = runtime.projection.getSnapshot();
    const notices = runtime.notices.getSnapshot();
    transport.rejectTerminal();
    expect(await bounded(cancelling)).toBe(false);
    expect(runtime.projection.getSnapshot()).toBe(snapshot);
    expect(runtime.notices.getSnapshot()).toBe(notices);
  }, true);
});

test("a cancellation error for the current Run remains visible", async () => {
  await withRunningRuntime(async (runtime, transport) => {
    const notices = runtime.notices.getSnapshot();
    const cancelling = runtime.actions.cancelRun();
    await bounded(transport.heldRequest.promise);
    transport.rejectTerminal();
    expect(await bounded(cancelling)).toBe(false);
    expect(runtime.notices.getSnapshot()).not.toBe(notices);
  });
});

test("stop-and-send does not publish the replacement input before cancellation", async () => {
  await withRunningRuntime(async (runtime, transport) => {
    const pending = submit(runtime, { type: "interrupt-and-send", draft: draft(INPUT) });
    const held = await bounded(transport.heldRequest.promise);
    expect(held.method).toBe("run/cancel");
    expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]);
    transport.rejectCancellation();
    expect((await bounded(pending)).outcome).not.toBe("accepted");
  });
});

test("rejected stop-and-send cannot retain an input that was never submitted", async () => {
  await withRunningRuntime(async (runtime, transport) => {
    const pending = submit(runtime, { type: "interrupt-and-send", draft: draft(INPUT) });
    await bounded(transport.heldRequest.promise);
    transport.rejectCancellation();
    expect((await bounded(pending)).outcome).not.toBe("accepted");
    expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]);
    expect(transport.requests.filter((request) => request.method === "run/start")).toHaveLength(1);
    expect(transport.requests.some((request) => ["run/steer", "run/followUp"].includes(request.method))).toBe(false);
  });
});

for (const observation of ["queued", "consumed"] as const) {
  test(`terminal aggregate: a late snapshot cannot overwrite a newer ${observation} input`, async () => {
    await withRunningRuntime(async (runtime, transport) => {
      transport.items = observation === "consumed" ? [inputItem("FOLLOW_UP")] : [];
      transport.finishRun();
      await bounded(transport.heldSessionOpen.promise);
      expect((await bounded(submit(runtime, { type: "send", draft: draft("input-next-run") }))).outcome).toBe("accepted");
      transport.inputEvent("run/input-queued", "FOLLOW_UP");
      await waitFor(() => expect(runtime.projection.getSnapshot().pendingInputs).toHaveLength(1));
      if (observation === "consumed") {
        transport.inputEvent("run/input-consumed", "FOLLOW_UP");
        await waitFor(() => expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]));
      }
      transport.releaseSessionOpen();
      // The second response passes through the same serialized client reader after the old aggregate.
      await bounded(runtime.actions.loadProductState(SESSION));
      expect(runtime.projection.getSnapshot().pendingInputs).toEqual(observation === "consumed" ? [] : [
        expect.objectContaining({ id: INPUT, status: "pending", preview: PREVIEW }),
      ]);
    }, true);
  });
}

test("terminal aggregate: an unchanged inbox adopts the authoritative pending input", async () => {
  await withRunningRuntime(async (runtime, transport) => {
    transport.items = [inputItem("FOLLOW_UP")];
    transport.finishRun();
    await bounded(transport.heldSessionOpen.promise);
    transport.releaseSessionOpen();
    await bounded(runtime.actions.loadProductState(SESSION));
    expect(runtime.projection.getSnapshot().pendingInputs).toEqual([
      expect.objectContaining({ id: INPUT, status: "pending", placement: "follow-up" }),
    ]);
  }, true);
});

test.each(["missing", "canceled"] as const)("the displayed task keeps its Changes after %s navigation", async (outcome) => {
  await withRunningRuntime(async (runtime, transport) => {
    if (outcome === "missing") {
      expect(await runtime.actions.selectSession("unavailable-task")).toBe(false);
    } else {
      const opening = runtime.actions.selectSession(SESSION);
      await bounded(transport.heldSessionOpen.promise);
      runtime.actions.cancelPendingSessionSelection!();
      transport.releaseSessionOpen();
      expect(await bounded(opening)).toBe(false);
    }
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe(SESSION);
    expect(await bounded(runtime.actions.ensureSessionDiff!())).toBe(true);
    expect(transport.requests.filter(request => request.method === "workspace/diff")).toHaveLength(1);
    expect(runtime.projection.getSnapshot().changes.map(change => change.path)).toEqual(["README.md"]);
  }, true);
});

test("a delayed diff cannot populate the new task after leaving the visible task", async () => {
  await withRunningRuntime(async (runtime, transport) => {
    const requested = deferred<void>();
    const release = deferred<void>();
    const write = transport.write.bind(transport);
    vi.spyOn(transport, "write").mockImplementation(async bytes => {
      if ((JSON.parse(new TextDecoder().decode(bytes)) as WireRequest).method === "workspace/diff") {
        requested.resolve();
        await release.promise;
      }
      return write(bytes);
    });
    const diff = runtime.actions.ensureSessionDiff!();
    try {
      await bounded(requested.promise);
      runtime.actions.newSession();
    } finally {
      release.resolve();
    }
    expect(await bounded(diff)).toBe(false);
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe("");
    expect(runtime.projection.getSnapshot().changes).toEqual([]);
  });
});

test("navigation reopens a Host-observed running task before its first directory summary", async () => {
  await withRunningRuntime(async (runtime, transport) => {
    runtime.actions.newSession();
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe("");
    const opening = runtime.actions.selectSession(SESSION);
    await bounded(transport.heldSessionOpen.promise);
    transport.releaseSessionOpen();
    expect(await bounded(opening)).toBe(true);
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe(SESSION);
    expect(transport.requests.filter(request => request.method === "session/list")).toHaveLength(1);
  }, true);
});

test("navigation aggregate: a failed secondary read preserves known pending input", async () => {
  await withRunningRuntime(async (runtime, transport) => {
    transport.inputEvent("run/input-queued", "FOLLOW_UP");
    await waitFor(() => expect(runtime.projection.getSnapshot().pendingInputs).toHaveLength(1));
    const selecting = runtime.actions.selectSession(SESSION);
    await bounded(transport.heldSessionOpen.promise);
    transport.rejectSessionOpen();
    expect(await bounded(selecting)).toBe(true);
    expect(transport.requests.filter((request) => request.method === "session/transcript")).toHaveLength(1);
    expect(runtime.projection.getSnapshot().pendingInputs).toEqual([
      expect.objectContaining({ id: INPUT, status: "pending", preview: PREVIEW }),
    ]);
  }, true);
});

test("navigation aggregate: a late snapshot preserves an input queued while opening", async () => {
  await withRunningRuntime(async (runtime, transport) => {
    const selecting = runtime.actions.selectSession(SESSION);
    await bounded(transport.heldSessionOpen.promise);
    transport.inputEvent("run/input-queued", "FOLLOW_UP");
    await waitFor(() => expect(runtime.projection.getSnapshot().pendingInputs).toHaveLength(1));
    transport.releaseSessionOpen();
    expect(await bounded(selecting)).toBe(true);
    expect(runtime.projection.getSnapshot().pendingInputs).toEqual([
      expect.objectContaining({ id: INPUT, status: "pending", preview: PREVIEW }),
    ]);
  }, true);
});

test("navigation aggregate: a late snapshot cannot resurrect a consumed input", async () => {
  await withRunningRuntime(async (runtime, transport) => {
    transport.items = [inputItem("FOLLOW_UP")];
    transport.inputEvent("run/input-queued", "FOLLOW_UP", "");
    await waitFor(() => expect(runtime.projection.getSnapshot().pendingInputs).toHaveLength(1));
    const selecting = runtime.actions.selectSession(SESSION);
    await bounded(transport.heldSessionOpen.promise);
    transport.inputEvent("run/input-consumed", "FOLLOW_UP", "");
    await waitFor(() => expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]));
    transport.releaseSessionOpen();
    expect(await bounded(selecting)).toBe(true);
    expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]);
  }, true);
});

test("navigation aggregate: empty queued consumed ABA is a newer input observation", async () => {
  await withRunningRuntime(async (runtime, transport) => {
    transport.items = [inputItem("FOLLOW_UP")];
    const selecting = runtime.actions.selectSession(SESSION);
    await bounded(transport.heldSessionOpen.promise);
    transport.inputEvent("run/input-queued", "FOLLOW_UP", "");
    await waitFor(() => expect(runtime.projection.getSnapshot().pendingInputs).toHaveLength(1));
    transport.inputEvent("run/input-consumed", "FOLLOW_UP", "");
    await waitFor(() => expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]));
    transport.releaseSessionOpen();
    expect(await bounded(selecting)).toBe(true);
    expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]);
  }, true);
});

test("navigation aggregate: an unchanged inbox adopts the successful current read", async () => {
  await withRunningRuntime(async (runtime, transport) => {
    transport.items = [inputItem("FOLLOW_UP")];
    const selecting = runtime.actions.selectSession(SESSION);
    await bounded(transport.heldSessionOpen.promise);
    transport.releaseSessionOpen();
    expect(await bounded(selecting)).toBe(true);
    expect(runtime.projection.getSnapshot().pendingInputs).toEqual([
      expect.objectContaining({ id: INPUT, status: "pending", placement: "follow-up" }),
    ]);
  }, true);
});

for (const newerInput of [false, true]) {
  test(`navigation aggregate: prefetch ${newerInput ? "cannot hide a later queued input" : "is shared while the input observation is unchanged"}`, async () => {
    await withRunningRuntime(async (runtime, transport) => {
      runtime.actions.newSession();
      transport.items = newerInput ? [] : [inputItem("FOLLOW_UP")];
      const opensBefore = transport.requests.filter((request) => request.method === "session/open").length;
      if (runtime.actions.prefetchSession === undefined) {
        throw new Error("Fixture runtime must support Session prefetch");
      }
      runtime.actions.prefetchSession(SESSION);
      await waitFor(() => expect(transport.requests.filter((request) =>
        request.method === "session/open")).toHaveLength(opensBefore + 1));
      if (newerInput) {
        transport.inputEvent("run/input-queued", "FOLLOW_UP");
        // This read completes after the earlier event in the same protocol reader.
        await bounded(runtime.actions.loadProductState(SESSION));
        transport.items = [inputItem("FOLLOW_UP")];
      }
      const selecting = runtime.actions.selectSession(SESSION);
      await bounded(runtime.actions.loadProductState(SESSION));
      const opensAfter = transport.requests.filter((request) => request.method === "session/open").length;
      transport.releaseSessionOpen();
      if (opensAfter > opensBefore + 1) transport.releaseSessionOpen();
      expect(await bounded(selecting)).toBe(true);
      expect(opensAfter).toBe(opensBefore + (newerInput ? 2 : 1));
      expect(runtime.projection.getSnapshot().pendingInputs).toEqual([
        expect.objectContaining({ id: INPUT, status: "pending", placement: "follow-up" }),
      ]);
    }, true, true);
  });
}

for (const lateOutcome of ["success", "failure"] as const) {
  test(`history observation: late ${lateOutcome} cannot replace a newer page or reopen exhaustion`, async () => {
    await withRunningRuntime(async (runtime, transport) => {
      await openHistory(runtime, transport);
      const first = runtime.actions.loadEarlierSessionHistory!();
      await waitFor(() => expect(transport.historyReads).toHaveLength(1));
      // The real Workbench can retry a failed draft read while history is pending.
      // That reload resets its presentation gate without changing the Session window.
      const replacement = runtime.actions.loadEarlierSessionHistory!();
      await waitFor(() => expect(transport.historyReads).toHaveLength(2));
      expect(transport.historyReads.map((request) => request.params.beforeSequence)).toEqual([3, 3]);
      transport.releaseHistoryRead(1);
      expect(await bounded(replacement)).toEqual({ hasMore: true });
      expect(historyRows(runtime)).toEqual(["History 2", "History 3"]);

      const next = runtime.actions.loadEarlierSessionHistory!();
      await waitFor(() => expect(transport.historyReads).toHaveLength(3));
      expect(transport.historyReads[2]!.params.beforeSequence).toBe(2);
      transport.releaseHistoryRead(2);
      expect(await bounded(next)).toEqual({ hasMore: false });
      expect(historyRows(runtime)).toEqual(["History 1", "History 2", "History 3"]);
      const retained = runtime.projection.getSnapshot();
      const notices = runtime.notices.getSnapshot();

      transport.releaseHistoryRead(0, lateOutcome === "failure");
      expect(await bounded(first)).toEqual({ hasMore: false });
      expect(runtime.projection.getSnapshot()).toBe(retained);
      expect(runtime.notices.getSnapshot()).toBe(notices);
      expect(await runtime.actions.loadEarlierSessionHistory!()).toEqual({ hasMore: false });
      expect(transport.historyReads).toHaveLength(3);
    }, true);
  });
}

test("history observation: a current failure retains its cursor and allows explicit retry", async () => {
  await withRunningRuntime(async (runtime, transport) => {
    await openHistory(runtime, transport);
    const first = runtime.actions.loadEarlierSessionHistory!();
    await waitFor(() => expect(transport.historyReads).toHaveLength(1));
    transport.releaseHistoryRead(0, true);
    expect(await bounded(first)).toEqual({ hasMore: true });
    expect(historyRows(runtime)).toEqual(["History 3"]);
    expect(runtime.notices.getSnapshot()).toEqual(expect.arrayContaining([
      expect.objectContaining({ titleCopy: { key: "notification.historyLoadFailed" } }),
    ]));
    const retry = runtime.actions.loadEarlierSessionHistory!();
    await waitFor(() => expect(transport.historyReads).toHaveLength(2));
    expect(transport.historyReads.map((request) => request.params.beforeSequence)).toEqual([3, 3]);
    transport.releaseHistoryRead(1);
    expect(await bounded(retry)).toEqual({ hasMore: true });
    expect(historyRows(runtime)).toEqual(["History 2", "History 3"]);
  }, true);
});

async function openHistory(runtime: Runtime, transport: InputTransport): Promise<void> {
  transport.historyEnabled = true;
  const selecting = runtime.actions.selectSession(SESSION);
  await bounded(transport.heldSessionOpen.promise);
  transport.releaseSessionOpen();
  expect(await bounded(selecting)).toBe(true);
  expect(historyRows(runtime)).toEqual(["History 3"]);
}

function historyRows(runtime: Runtime): readonly string[] {
  return runtime.projection.getSnapshot().committedRows.flatMap((row) =>
    row.kind === "user-prompt" && row.id.startsWith("transcript:history-") ? [row.text] : []);
}

function historyPage(beforeSequence: number): SessionTranscriptResult {
  const sequence = beforeSequence - 1;
  return {
    sessionId: SESSION, found: true, snapshotVersion: 3, beforeSequence,
    items: [{
      sequence, runId: "history-run", messageId: `history-${sequence}`,
      role: "USER", content: `History ${sequence}`, contentTruncated: false,
      unsafeCharactersReplaced: false, promptReferences: [], promptAttachments: [],
      structuredInputTruncated: false, toolCalls: [], toolCallsTruncated: false,
      inResponseTo: "", toolName: "", toolOutcome: "", toolErrorCode: "", createdAt: WHEN,
    }],
    hasMore: sequence > 1, nextBeforeSequence: sequence > 1 ? sequence : 0,
  };
}

function submit(runtime: Runtime, intent: ComposerIntent) {
  return runtime.actions.submitComposerIntent(intent, {
    sourceState: { ...createDefaultProductState(runtime.projection.getSnapshot().selectedSessionId), draft: intent.draft },
    sessionId: productSubmissionSessionId(intent.draft), modelProfileId: "",
    retain: (state, expectedDraft) => runtime.actions.saveProductState(state, expectedDraft),
  });
}

async function withRunningRuntime(
  body: (runtime: Runtime, transport: InputTransport) => Promise<void>,
  terminalRefresh = false,
  catalogVisible = false,
): Promise<void> {
  const transport = new InputTransport(terminalRefresh, catalogVisible);
  vi.spyOn(AppWebSocketTransport, "connect").mockImplementation(async ({ onState }) => {
    onState?.({ status: "ready", epoch: "E".repeat(22), sequence: 0 });
    return transport as unknown as AppWebSocketTransport;
  });
  try {
    const runtime = await bounded(createAppRuntime({ host: "browser" }));
    expect((await bounded(submit(runtime, { type: "send", draft: draft("input-start") }))).outcome).toBe("accepted");
    await waitFor(() => expect(runtime.projection.getSnapshot().phase).toBe("running"), { timeout: 2_000 });
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe(SESSION);
    expect(runtime.projection.getSnapshot().pendingInputs).toEqual([]);
    await body(runtime, transport);
  } finally {
    await bounded(transport.close());
    await bounded(transport.readerExited.promise);
  }
}

class InputTransport implements AppByteTransport {
  readonly readable = this.readFrames();
  readonly readerExited = deferred<void>();
  readonly heldRequest = deferred<WireRequest>();
  readonly heldInputRead = deferred<WireRequest>();
  readonly heldSessionOpen = deferred<WireRequest>();
  readonly requests: WireRequest[] = [];
  items: readonly SessionInputItem[] = [];
  failInputRead = false;
  mutationOutcome: SessionInputMutationResult["outcome"] = "APPLIED";
  holdInputRead = false;
  historyEnabled = false;
  readonly historyReads: WireRequest[] = [];
  private heldInputSnapshot: { request: WireRequest; items: readonly SessionInputItem[] } | undefined;
  private held: WireRequest | undefined;
  private closed = false;
  private sequence = 0;
  private runStarts = 0;
  private currentRunId = RUN;
  private readonly heldSessionSnapshots: { request: WireRequest; items: readonly SessionInputItem[] }[] = [];
  private readonly frames: Uint8Array[] = [];
  private wake: (() => void) | undefined;
  private readonly states = new Map<string, unknown>();

  constructor(private readonly terminalRefresh = false, private readonly catalogVisible = false) {}

  async write(bytes: Uint8Array): Promise<void> {
    if (this.closed) throw new Error("Fixture transport is closed");
    const request = JSON.parse(new TextDecoder().decode(bytes)) as WireRequest;
    this.requests.push(request);
    if (request.method === "runtime/attach") {
      this.send({ jsonrpc: "2.0", id: request.id, error: { code: -32001,
        message: "Fresh fixture Host is not initialized", data: { reasonCode: "protocol.not-initialized" } } });
    } else if (request.method === "initialize") {
      this.reply(request, initializationResult(this.terminalRefresh));
      this.send({ jsonrpc: "2.0", method: "run/event", params: {
        schemaVersion: 1, eventId: "initialized-input-fixture", sessionId: "", runId: "",
        turnId: "", toolCallId: "", sequence: 1, occurredAt: WHEN,
        type: "initialized", authoritative: true, data: {},
      } });
    } else if (request.method === "product/state/read") {
      const sessionId = request.params.sessionId as string;
      const state = createDefaultProductState(sessionId);
      this.reply(request, this.states.get(sessionId) ?? { ...state, draft: promptDraftToProductState(state.draft) });
    } else if (request.method === "product/state/update") {
      const state = { sessionId: request.params.sessionId, revision: Number(request.params.expectedRevision) + 1,
        preferences: request.params.preferences, draft: request.params.draft };
      this.states.set(state.sessionId as string, state);
      this.reply(request, { applied: true, state });
    } else if (request.method === "session/list") {
      this.reply(request, {
        sessions: this.catalogVisible ? [{
          sessionId: SESSION, title: SESSION, updatedAt: WHEN, messageCount: 2,
          provider: "test", model: "test", reasoningEffort: "", maxOutputTokens: 1_024,
          completion: "COMPLETED", continuation: "NORMAL", forkedFromSessionId: "",
          forkedFromVersion: 0, taskOutcome: "ANSWERED", executionEnvironment: "LOCAL",
        }] : [],
        nextCursor: "",
        totalSessions: this.catalogVisible ? 1 : 0,
      });
    } else if (request.method === "task/brief/read") {
      this.reply(request, { sessionId: SESSION, revision: 0, objective: "", successCriteria: [], constraints: [], updatedAt: "" });
    } else if (request.method === "session/open") {
      this.heldSessionSnapshots.push({ request, items: [...this.items] });
      this.heldSessionOpen.resolve(request);
      if (this.catalogVisible && this.runStarts === 0) this.releaseSessionOpen();
    } else if (request.method === "session/transcript") {
      if (this.historyEnabled) this.historyReads.push(request);
      else this.reply(request, { sessionId: SESSION, found: true, snapshotVersion: 1, beforeSequence: 2,
        items: [], hasMore: false, nextBeforeSequence: 0 });
    } else if (request.method === "workspace/diff") {
      this.reply(request, { runId: RUN, snapshotId: "diff-fixture", cursor: 0, nextCursor: -1, totalEntries: 1, truncated: false, entries: [{
        path: "README.md", baselineDigest: "a".repeat(64), digest: "b".repeat(64), additions: 1, deletions: 0,
        patchUri: `artifact://${"c".repeat(32)}`, patchDigest: "d".repeat(64), patchBytes: 50, patchAvailable: true,
        unavailableReasonCode: "", unavailableReason: "",
      }] });
    } else if (request.method === "run/start") {
      this.currentRunId = ++this.runStarts === 1 ? RUN : `${RUN}-${this.runStarts}`;
      this.sequence = 0;
      this.reply(request, { runId: this.currentRunId, inputId: request.params.inputId, outcome: "STARTED" });
      this.runEvent("run/started", { messageId: request.params.inputId as string });
    } else if (["run/steer", "run/followUp", "run/cancel"].includes(request.method)) {
      if (this.held !== undefined) throw new Error("A fixture control is already awaiting a receipt");
      this.held = request;
      this.heldRequest.resolve(request);
    } else if (["session/input/replace", "session/input/discard", "session/input/promote"].includes(request.method)) {
      const applied = this.mutationOutcome === "APPLIED";
      const updated: SessionInputItem = {
        ...inputItem(request.method === "session/input/promote" && applied ? "STEERING" : "FOLLOW_UP"),
        status: request.method === "session/input/discard" && applied ? "DISCARDED" : "PENDING",
        revision: applied ? 2 : 3,
      };
      this.items = updated.status === "DISCARDED" ? [] : [updated];
      this.reply(request, { sessionId: SESSION, inputId: INPUT, outcome: this.mutationOutcome, current: [updated] });
    } else if (request.method === "session/input/list") {
      if (this.failInputRead) this.error(request, -32603, "protocol.internal-error", "Input observation unavailable");
      else if (this.holdInputRead) {
        this.heldInputSnapshot = { request, items: [...this.items] };
        this.heldInputRead.resolve(request);
      } else this.reply(request, { sessionId: SESSION, items: this.items });
    } else {
      throw new Error("Unexpected fixture request: " + request.method);
    }
  }

  accept(placement: RunInputPlacement): void {
    const request = this.takeHeld();
    this.reply(request, { accepted: true, reason: "Input was already accepted", inputId: request.params.inputId, placement });
  }

  rejectTerminal(): void {
    this.error(this.takeHeld(), -32002, "protocol.invalid-state", "Run is already terminal");
  }

  rejectCancellation(): void {
    this.reply(this.takeHeld(), { accepted: false, reason: "Cancellation was not accepted" });
  }

  inputEvent(type: "run/input-queued" | "run/input-consumed", placement: RunInputPlacement, preview = PREVIEW): void {
    this.runEvent(type, { messageId: INPUT, placement, preview, truncated: "false" });
  }

  releaseInputRead(fail = false): void {
    const held = this.heldInputSnapshot;
    if (held === undefined) throw new Error("No input read is pending");
    this.heldInputSnapshot = undefined;
    if (fail) this.error(held.request, -32603, "protocol.internal-error", "Input observation unavailable");
    else this.reply(held.request, { sessionId: SESSION, items: held.items });
  }

  finishRun(): void {
    this.runEvent("run/failed", { reasonCode: "fixture.failed", message: "The original Run stopped" });
  }

  rejectSessionOpen(): void {
    const held = this.heldSessionSnapshots.shift();
    if (held === undefined) throw new Error("No Session aggregate is pending");
    this.error(held.request, -32603, "protocol.internal-error", "Session aggregate unavailable");
  }

  releaseHistoryRead(index: number, fail = false): void {
    const request = this.historyReads[index];
    if (request === undefined) throw new Error("No history read is pending");
    if (fail) this.error(request, -32603, "protocol.internal-error", "History observation unavailable");
    else this.reply(request, historyPage(Number(request.params.beforeSequence)));
  }

  releaseSessionOpen(): void {
    const held = this.heldSessionSnapshots.shift();
    if (held === undefined) throw new Error("No Session aggregate is pending");
    const transcript: SessionTranscriptResult = this.historyEnabled ? historyPage(4) : {
      sessionId: SESSION, found: true, snapshotVersion: 1, beforeSequence: 2,
      items: [], hasMore: false, nextBeforeSequence: 0,
    };
    this.reply(held.request, {
      sessionId: SESSION,
      transcript,
      inputs: { sessionId: SESSION, items: held.items },
      brief: { sessionId: SESSION, revision: 0, objective: "", successCriteria: [], constraints: [], updatedAt: "" },
      criterionEvidence: { sessionId: SESSION, briefRevision: 0, runId: "", criteria: [] },
      evidence: { sessionId: SESSION, found: true, snapshotVersion: transcript.snapshotVersion,
        beforeVersion: transcript.snapshotVersion + 1, items: [], hasMore: false, nextBeforeVersion: 0 },
    });
  }

  assistantStarted(): void {
    this.runEvent("assistant/start", {}, "turn-input-fixture");
  }

  controlRequests(): readonly WireRequest[] {
    return this.requests.filter((request) => ["run/steer", "run/followUp"].includes(request.method));
  }

  async close(): Promise<TransportExit> {
    if (!this.closed) {
      this.closed = true;
      this.signal();
    }
    return { code: 0, signal: null };
  }

  private takeHeld(): WireRequest {
    if (this.held === undefined) throw new Error("No input receipt is pending");
    const request = this.held;
    this.held = undefined;
    return request;
  }

  private reply(request: WireRequest, result: unknown): void {
    this.send({ jsonrpc: "2.0", id: request.id, result });
  }

  private error(request: WireRequest, code: number, reasonCode: string, message: string): void {
    this.send({ jsonrpc: "2.0", id: request.id, error: { code, message, data: { reasonCode } } });
  }

  private runEvent(type: string, data: Readonly<Record<string, string>>, turnId = ""): void {
    const sequence = ++this.sequence;
    this.send({ jsonrpc: "2.0", method: "run/event", params: {
      schemaVersion: 1, eventId: `input-fixture:${this.currentRunId}:${sequence}`, sessionId: SESSION, runId: this.currentRunId,
      turnId, toolCallId: "", sequence, occurredAt: WHEN, type, authoritative: true, data,
    } });
  }

  private send(frame: unknown): void {
    this.frames.push(Uint8Array.from(new TextEncoder().encode(JSON.stringify(frame) + "\n")));
    this.signal();
  }

  private signal(): void {
    const wake = this.wake;
    this.wake = undefined;
    wake?.();
  }

  private async *readFrames(): AsyncGenerator<Uint8Array> {
    try {
      while (true) {
        const frame = this.frames.shift();
        if (frame !== undefined) yield frame;
        else if (this.closed) return;
        else await new Promise<void>((resolve) => { this.wake = resolve; });
      }
    } finally {
      this.readerExited.resolve();
    }
  }
}

function draft(inputId: string) {
  return withProductSubmissionIdentity({
    ...createEmptyPromptDraft(), parts: [{ type: "text", text: PREVIEW }],
  }, inputId, SESSION, "");
}

function placement(intent: Intent): RunInputPlacement {
  return intent === "queue" ? "FOLLOW_UP" : "STEERING";
}

function inputItem(placement: RunInputPlacement): SessionInputItem {
  return {
    inputId: INPUT, targetRunId: RUN, placement, status: "PENDING", revision: 1,
    preview: PREVIEW, previewTruncated: false, unsafeCharactersReplaced: false,
    createdAt: WHEN, updatedAt: WHEN,
  };
}

function initializationResult(terminalRefresh = false): InitializeResult {
  return {
    protocolVersion: "2", runtimeVersion: "input-fixture", lifecycle: "multi-task-process",
    retainedRunIds: [], negotiated: { ...DEFAULT_CLIENT_CAPABILITIES },
    capabilities: {
      ...DEFAULT_CLIENT_CAPABILITIES,
      planRuns: false, projectCatalog: false, sessionList: true,
      sessionRename: false, sessionArchive: false, sessionDelete: false,
      sessionLineage: false, sessionFork: false, sessionModelProfileFork: false,
      sessionHistoricalFork: false, sessionRecovery: false, deliveryRecovery: false,
      sessionTranscript: true, sessionInputs: true, sessionRunEvidence: true,
      productState: true, taskBrief: terminalRefresh, gitDelivery: false,
      workspaceChangeRevert: false, productArtifacts: false, workspaceReferences: false,
      workspaceFilePreview: false, agentSkills: false, providerStatus: false,
      managedWorktrees: false, interactiveTerminals: false,
      steer: true, followUp: true, parallelRuns: false,
      maxFrameBytes: 1_048_576, maxArtifactPageBytes: 65_536, maxDiffEntries: 256,
      maxProjectListEntries: 32, maxProjectSessionEntries: 12, maxSessionListEntries: 100,
      maxSessionLineageEntries: 512, maxSessionTranscriptItems: 512, maxSessionRunEvidenceItems: 128,
      maxProductArtifactBytes: 16_777_216, maxProductArtifactChunkBytes: 262_144,
      maxProductArtifactPageBytes: 65_536, maxProductArtifactContextBytes: 2_097_152,
      maxWorkspaceReferenceResults: 100, maxWorkspacePreviewBytes: 262_144,
      maxWorkspacePreviewLines: 1_000, maxGitDeliveryFiles: 256, maxSkillResults: 100,
      maxActiveSkills: 8, maxSkillContextBytes: 2_097_152, maxActiveRuns: 1,
      maxProcessRuns: 256, maxTerminalSessions: 4, maxTerminalReadCharacters: 65_536,
      maxTerminalWriteCharacters: 65_536, maxTerminalRetainedCharacters: 1_048_576,
    },
    productHost: {
      available: false, workspaceName: "", workspacePath: "", repository: false,
      repositoryRoot: "", branch: "", dirtyKnown: false, dirty: false,
      provider: "", model: "", reasoningEffort: "", defaultModelProfileId: "", modelProfiles: [],
    },
  };
}

function deferred<T>(): { readonly promise: Promise<T>; readonly resolve: (value: T) => void } {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((accepted) => { resolve = accepted; });
  return { promise, resolve };
}

async function bounded<T>(promise: Promise<T>): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  try {
    return await Promise.race([
      promise,
      new Promise<never>((_, reject) => {
        timer = setTimeout(() => reject(new Error("Input receipt did not settle within 2 seconds")), 2_000);
      }),
    ]);
  } finally {
    if (timer !== undefined) clearTimeout(timer);
  }
}
