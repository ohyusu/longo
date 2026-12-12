import type {
  AppEvent,
  SessionRunEvidence,
  SessionSummary,
  SessionTranscriptItem,
} from "@ohyusu/longo-app-client/client";
import { Sha256Accumulator } from "@ohyusu/longo-app-client/client";
import {
  createEmptyProjectionSnapshot,
  ProjectionStore,
} from "@ohyusu/longo-app-client/projection";
import { parseTerminalDeliveryEvidence } from "@ohyusu/longo-app-client/delivery-evidence";
import { describe, expect, test } from "vitest";
import { AppProjectionController } from "@/projection/app-projection-controller";

describe("Java-authoritative Web projection", () => {
  test("keeps task-directory refreshes separate from navigation", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);

    controller.sessions([session("session_1"), session("session_2")]);
    expect(store.getSnapshot().selectedSessionId).toBe("");

    controller.selectSession("session_2");
    controller.sessions([session("session_1")]);

    expect(store.getSnapshot().selectedSessionId).toBe("session_2");
    expect(store.getSnapshot().sessions.map((item) => item.id)).toEqual([
      "session_1",
    ]);
  });

  test("keeps archived task-search hydration out of the active collection", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    store.applyAuthoritative((current) => ({
      ...current,
      productHost: {
        ...current.productHost,
        available: true,
        workspaceName: "longo",
        workspacePath: "/work/longo",
      },
    }));
    const controller = new AppProjectionController(store);
    controller.sessions([
      { ...session("active-session"), title: "Active task" },
    ]);
    controller.sessions(
      [{ ...session("archived-session"), title: "Archived task" }],
      true,
    );

    const page = controller.projectTaskSearch(
      {
        matches: [
          {
            workspacePath: "/work/longo",
            projectName: "longo",
            session: {
              ...session("archived-session"),
              title: "Archived task from search",
            },
          },
        ],
        totalMatches: 1,
        truncated: false,
      },
      true,
    );

    expect(page.matches[0]?.current).toBe(true);
    expect(store.getSnapshot().sessions.map((item) => item.id)).toEqual([
      "active-session",
    ]);
    expect(store.getSnapshot().archivedSessions).toEqual([
      expect.objectContaining({
        id: "archived-session",
        title: "Archived task from search",
      }),
    ]);
  });

  test("keeps client diagnostics out of the authoritative conversation", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const diagnostics: Array<{ title: string; detail: string }> = [];
    const controller = new AppProjectionController(store, (diagnostic) => {
      diagnostics.push({ title: diagnostic.title, detail: diagnostic.detail });
    });

    controller.diagnostic("本地连接异常", "protocol detail");

    expect(store.getSnapshot().committedRows).toEqual([]);
    expect(diagnostics).toEqual([
      { title: "本地连接异常", detail: "protocol detail" },
    ]);
  });

  test("projects raw client failures behind localized product copy by default", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const diagnostics: Array<{
      readonly titleCopy?: { readonly key: string };
      readonly detail: string;
      readonly detailCopy?: { readonly key: string };
    }> = [];
    const controller = new AppProjectionController(store, (diagnostic) => {
      diagnostics.push(diagnostic);
    });

    controller.diagnosticCopy(
      "notification.productStateRestore",
      undefined,
      "The runtime could not complete the request",
    );

    expect(diagnostics).toEqual([
      {
        title: "",
        titleCopy: { key: "notification.productStateRestore" },
        detail: "The runtime could not complete the request",
        detailCopy: { key: "notification.operationIncomplete" },
      },
    ]);
    expect(store.getSnapshot().committedRows).toEqual([]);
  });

  test("commits a submitted prompt under the authoritative task input identity", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.queueUserPrompt("修复任务提交后的重连重复问题");

    controller.accept(
      event("run/started", {
        state: "RUNNING",
        messageId: "msg_authoritative_task_input",
      }),
    );

    expect(store.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({
        id: "prompt:msg_authoritative_task_input",
        kind: "user-prompt",
        runId: "run_1",
        text: "修复任务提交后的重连重复问题",
      }),
    );
    expect(store.getSnapshot().sessions[0]).toMatchObject({
      taskOutcome: "unavailable",
      workThreadState: "working",
    });
    expect(store.getSnapshot().verification.status).toBe("idle");
  });

  test("projects the model profile admitted for the run instead of the mutable host default", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    store.applyAuthoritative((current) => ({
      ...current,
      productHost: {
        ...current.productHost,
        available: true,
        workspaceName: "longo",
        model: "deepseek-v4-flash",
        reasoningEffort: "max",
      },
    }));
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.queueUserPrompt("实现象棋游戏");

    controller.accept(
      event("run/started", {
        state: "RUNNING",
        messageId: "msg_pro",
        provider: "deepseek",
        model: "deepseek-v4-pro",
        reasoningEffort: "high",
        maxOutputTokens: "65536",
      }),
    );

    expect(store.getSnapshot().sessions[0]).toMatchObject({
      provider: "deepseek",
      model: "deepseek-v4-pro",
      reasoningEffort: "high",
    });
  });

  test("projects the Java-admitted collaboration posture instead of inferring it from UI state", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);

    controller.accept(event("run/started", {
      state: "RUNNING",
      collaborationMode: "PLAN",
      approvalPolicy: "FULL_ACCESS",
    }));

    expect(store.getSnapshot().effectiveMode).toBe("plan");
  });

  test("projects opaque Provider reasoning progress without exposing reasoning text", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.accept(
      event("run/started", { state: "RUNNING" }),
    );

    controller.accept({
      ...event("assistant/start", {}),
      occurredAt: "2026-08-15T08:03:10Z",
    });
    expect(store.getSnapshot().modelActivity).toEqual({
      runId: "run_1",
      phase: "waiting",
      startedAt: "2026-08-15T08:03:10Z",
      lastProgressAt: "2026-08-15T08:03:10Z",
    });

    controller.accept({
      ...event("provider/progress", {
        providerCode: "deepseek.reasoning.progress",
        characters: "4096",
      }),
      occurredAt: "2026-08-15T08:03:20Z",
    });
    expect(store.getSnapshot().modelActivity).toEqual({
      runId: "run_1",
      phase: "reasoning",
      startedAt: "2026-08-15T08:03:10Z",
      lastProgressAt: "2026-08-15T08:03:20Z",
      progressCharacters: 4096,
    });
    expect(JSON.stringify(store.getSnapshot())).not.toContain("reasoning text");

    controller.accept({
      ...event("provider/progress", {
        providerCode: "deepseek.reasoning.progress",
        characters: "4096",
      }),
      occurredAt: "2026-08-15T08:09:20Z",
    });
    expect(store.getSnapshot().modelActivity?.lastProgressAt).toBe(
      "2026-08-15T08:03:20Z",
    );

    controller.accept(event("assistant/end", {}));
    expect(store.getSnapshot().modelActivity).toBeUndefined();

    controller.accept({
      ...event("provider/progress", {
        providerCode: "deepseek.reasoning.progress",
        characters: "8192",
      }),
      occurredAt: "2026-08-15T08:09:30Z",
    });
    expect(store.getSnapshot().modelActivity).toBeUndefined();
  });

  test("projects Provider retry ownership without exposing Provider diagnostics", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.accept(event("run/started", { state: "RUNNING" }));
    controller.accept({
      ...event("assistant/start", {}),
      occurredAt: "2026-08-15T08:03:10Z",
    });

    controller.accept({
      ...event("provider/retry", {
        providerCode: "product.provider-retry-v1",
        phase: "BACKOFF",
        failureCode: "DEEPSEEK_HTTP_429",
        failedAttempt: "1",
        nextAttempt: "2",
        maxAttempts: "3",
        delayMillis: "500",
      }),
      occurredAt: "2026-08-15T08:03:11Z",
    });
    expect(store.getSnapshot().modelActivity).toEqual({
      runId: "run_1",
      phase: "retrying",
      startedAt: "2026-08-15T08:03:10Z",
      lastProgressAt: "2026-08-15T08:03:11Z",
      retryPhase: "backoff",
      retryAttempt: 2,
      retryMaxAttempts: 3,
      retryDelayMillis: 500,
      retryReason: "rate-limit",
    });
    expect(store.getSnapshot().usage).toMatchObject({
      runId: "run_1",
      providerRetryAttempts: 0,
      providerRetryScheduledAttempts: 1,
      providerRetryBackoffMillis: "500",
      providerRetryFailureCodes: [],
    });

    controller.accept({
      ...event("provider/retry", {
        providerCode: "product.provider-retry-v1",
        phase: "ATTEMPT",
        failureCode: "DEEPSEEK_HTTP_429",
        failedAttempt: "1",
        nextAttempt: "2",
        maxAttempts: "3",
        delayMillis: "0",
      }),
      occurredAt: "2026-08-15T08:03:12Z",
    });
    expect(store.getSnapshot().modelActivity).toMatchObject({
      phase: "retrying",
      retryPhase: "attempt",
      retryAttempt: 2,
      retryMaxAttempts: 3,
      lastProgressAt: "2026-08-15T08:03:12Z",
    });
    expect(store.getSnapshot().usage).toMatchObject({
      providerRetryAttempts: 0,
      providerRetryScheduledAttempts: 1,
      providerRetryBackoffMillis: "500",
    });
    expect(JSON.stringify(store.getSnapshot())).not.toContain("DEEPSEEK_HTTP_429");
    expect(store.getSnapshot().modelActivity?.retryDelayMillis).toBeUndefined();
  });

  test("ends the model phase when an authoritative Tool proposal arrives", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.accept(
      event("run/started", { state: "RUNNING" }),
    );
    controller.accept(event("assistant/start", {}));
    controller.accept(
      event("provider/progress", {
        providerCode: "deepseek.reasoning.progress",
        characters: "8192",
      }),
    );

    controller.accept(toolEvent("tool/proposed", "call_patch", "apply_patch"));

    expect(store.getSnapshot().modelActivity).toBeUndefined();
    expect(store.getSnapshot().committedRows).toEqual(
      expect.arrayContaining([
        expect.objectContaining({
          id: "tool:[\"run_1\",\"call_patch\"]",
          kind: "work-group",
          status: "active",
        }),
      ]),
    );
  });

  test("accumulates provider-neutral cache, reasoning, and native timing evidence", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.accept(
      event("run/started", { state: "RUNNING" }),
    );

    controller.accept(
      event("provider/call", {
        call: "1",
        outcome: "SETTLED",
        terminationKind: "COMPLETED",
        failureCode: "",
        emittedEvent: "true",
        providerResponseObserved: "true",
        cancellationRequested: "false",
        normalized: "true",
        inputTokens: "100",
        cacheReadInputTokens: "75",
        cacheWriteInputTokens: "0",
        outputTokens: "20",
        reasoningOutputTokens: "12",
        inputTokensReported: "true",
        cacheReadInputTokensReported: "true",
        cacheWriteInputTokensReported: "false",
        outputTokensReported: "true",
        reasoningOutputTokensReported: "true",
        estimatedCost: "0.0025",
        estimatedCostCurrency: "USD",
        estimatedCostComplete: "true",
        pricingCatalogRevision: "catalog-v1",
        pricingSource: "https://example.com/pricing",
        pricingRateBand: "peak",
        pricingRatedAt: "2026-09-07T01:00:00Z",
        contextWindowTokens: "1000000",
        contextWindowMode: "SHARED",
        promptCacheMode: "AUTOMATIC_PREFIX",
        firstEventMillis: "125",
        completionMillis: "900",
        requestShape: "INITIAL",
        requestShapeChangeReasons: "",
        providerCode: "product.provider-call-v1",
      }),
    );

    expect(store.getSnapshot().usage).toMatchObject({
      runId: "run_1",
      inputTokens: "100",
      cacheReadInputTokens: "75",
      outputTokens: "20",
      reasoningOutputTokens: "12",
      inputTokensReported: true,
      cacheReadInputTokensReported: true,
      reasoningOutputTokensReported: true,
      latestCallSettled: true,
      latestInputTokens: "100",
      latestCacheReadInputTokens: "75",
      latestOutputTokens: "20",
      providerCalls: 1,
      unsettledProviderCalls: 0,
      requestTransitions: 0,
      appendOnlyRequestTransitions: 0,
      requestShapeChanges: 0,
      requestShapeChangeReasons: [],
      firstEventP95Millis: 125,
      completionP95Millis: 900,
      estimatedCost: "0.0025",
      estimatedCostCurrency: "USD",
      estimatedCostComplete: true,
      pricingCatalogRevision: "catalog-v1",
      pricingSource: "https://example.com/pricing",
      pricingRateBand: "peak",
      pricingRatedAt: "2026-09-07T01:00:00Z",
      contextWindowTokens: "1000000",
      contextWindowMode: "SHARED",
      promptCacheMode: "AUTOMATIC_PREFIX",
    });

    for (const [call, requestShape, reasons] of [
      ["2", "APPEND_ONLY", ""],
      ["3", "CHANGED", "tools"],
    ] as const) {
      controller.accept(
        event("provider/call", {
          call,
          outcome: "SETTLED",
          terminationKind: "COMPLETED",
          failureCode: "",
          emittedEvent: "true",
          providerResponseObserved: "true",
          cancellationRequested: "false",
          normalized: "true",
          inputTokens: "10",
          cacheReadInputTokens: "5",
          cacheWriteInputTokens: "0",
          outputTokens: "2",
          reasoningOutputTokens: "1",
          inputTokensReported: "true",
          cacheReadInputTokensReported: "true",
          cacheWriteInputTokensReported: "false",
          outputTokensReported: "true",
          reasoningOutputTokensReported: "true",
          estimatedCost: "0.0005",
          estimatedCostCurrency: "USD",
          estimatedCostComplete: "true",
          pricingCatalogRevision: "catalog-v1",
          pricingSource: "https://example.com/pricing",
          pricingRateBand: call === "3" ? "off_peak" : "peak",
          pricingRatedAt: call === "3" ? "2026-09-07T04:00:00Z" : "2026-09-07T01:30:00Z",
          contextWindowTokens: "1000000",
          contextWindowMode: "SHARED",
          promptCacheMode: "AUTOMATIC_PREFIX",
          firstEventMillis: "100",
          completionMillis: "800",
          requestShape,
          requestShapeChangeReasons: reasons,
        }),
      );
    }

    expect(store.getSnapshot().usage).toMatchObject({
      providerCalls: 3,
      requestTransitions: 2,
      appendOnlyRequestTransitions: 1,
      requestShapeChanges: 1,
      requestShapeChangeReasons: ["tools"],
      latestCallSettled: true,
      latestInputTokens: "10",
      estimatedCost: "0.0035",
      estimatedCostComplete: true,
      pricingRateBand: "mixed",
      pricingRatedAt: "2026-09-07T04:00:00Z",
      latestCacheReadInputTokens: "5",
      latestOutputTokens: "2",
    });
  });

  test("rejects duplicate or internally inconsistent Provider usage before it corrupts totals", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.accept(
      event("run/started", { state: "RUNNING" }),
    );
    const first = {
      call: "1",
      outcome: "SETTLED",
      terminationKind: "COMPLETED",
      failureCode: "",
      emittedEvent: "true",
      providerResponseObserved: "true",
      cancellationRequested: "false",
      normalized: "true",
      inputTokens: "100",
      cacheReadInputTokens: "75",
      cacheWriteInputTokens: "0",
      outputTokens: "20",
      reasoningOutputTokens: "12",
      inputTokensReported: "true",
      cacheReadInputTokensReported: "true",
      cacheWriteInputTokensReported: "false",
      outputTokensReported: "true",
      reasoningOutputTokensReported: "true",
      estimatedCost: "0.0025",
      estimatedCostCurrency: "USD",
      estimatedCostComplete: "true",
      pricingCatalogRevision: "catalog-v1",
      pricingSource: "https://example.com/pricing",
      pricingRateBand: "peak",
      pricingRatedAt: "2026-09-07T01:00:00Z",
      contextWindowTokens: "1000000",
      contextWindowMode: "SHARED",
      promptCacheMode: "AUTOMATIC_PREFIX",
      firstEventMillis: "125",
      completionMillis: "900",
      requestShape: "INITIAL",
      requestShapeChangeReasons: "",
    };
    controller.accept(event("provider/call", first));

    expect(() => controller.accept(event("provider/call", first))).toThrow(
      "Expected Provider call 2, received 1",
    );
    expect(() =>
      controller.accept(
        event("provider/call", {
          ...first,
          call: "2",
          inputTokens: "10",
          cacheReadInputTokens: "11",
          requestShape: "APPEND_ONLY",
        }),
      ),
    ).toThrow("Provider cache token buckets exceed total input tokens");
    expect(store.getSnapshot().usage).toMatchObject({
      providerCalls: 1,
      inputTokens: "100",
      cacheReadInputTokens: "75",
      estimatedCost: "0.0025",
    });
  });

  test("does not let a lagging committed summary move active work into an old inbox lane", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.accept(
      event("run/started", {
        state: "RUNNING",
        messageId: "msg_live",
      }),
    );

    controller.sessions([
      {
        ...session("session_1", "INCOMPLETE", "NORMAL"),
        taskOutcome: "CHANGES_READY",
      },
    ]);

    expect(store.getSnapshot().sessions[0]).toMatchObject({
      phase: "running",
      taskOutcome: "unavailable",
      workThreadState: "working",
    });
  });

  test("does not invent a prompt row after an already-committed task is rehydrated", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.queueUserPrompt("this local optimistic copy must be reconciled");

    controller.clearQueuedUserPrompt();
    controller.accept(
      event("run/started", {
        state: "RUNNING",
        messageId: "msg_later_task",
      }),
    );

    expect(store.getSnapshot().committedRows).toEqual([]);
  });

  test("keeps every provider-turn message and de-duplicates the terminal final copy", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);

    controller.accept({
      ...event("assistant/delta", { text: "I found the cause." }),
      turnId: "turn_1",
    });
    controller.accept({
      ...event("assistant/end", {}),
      turnId: "turn_1",
    });
    controller.accept({
      ...event("assistant/delta", { text: "The fix is complete." }),
      turnId: "turn_2",
    });
    controller.accept({
      ...event("assistant/end", {}),
      turnId: "turn_2",
    });
    controller.accept(
      event("assistant/final-chunk", {
        index: 0,
        text: "The fix is complete.",
      }),
    );
    controller.accept(
      event("assistant/final", {
        characters: 20,
        chunks: 1,
        sha256: "a".repeat(64),
      }),
    );

    expect(
      store
        .getSnapshot()
        .committedRows.filter((row) => row.kind === "assistant"),
    ).toEqual([
      expect.objectContaining({
        markdown: "I found the cause.",
        streaming: false,
      }),
      expect.objectContaining({
        markdown: "The fix is complete.",
        streaming: false,
      }),
    ]);
  });

  test("retracts a rejected finalization candidate before showing the accepted final answer", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);

    controller.accept({
      ...event("assistant/delta", { text: "No command was run." }),
      turnId: "turn_rejected_final",
    });
    controller.accept({ ...event("assistant/end", {}), turnId: "turn_rejected_final" });
    expect(store.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({ markdown: "No command was run." }),
    );

    controller.accept({
      ...event("assistant/retracted", { reasonCode: "code.final-answer-fact-consistency" }),
      turnId: "turn_rejected_final",
    });
    expect(store.getSnapshot().committedRows).not.toContainEqual(
      expect.objectContaining({ markdown: "No command was run." }),
    );

    controller.accept(event("assistant/start", { modelId: "gpt-5.6-sol" }));
    expect(store.getSnapshot().modelActivity?.phase).toBe("finalizing");

    controller.accept(event("assistant/final-chunk", { index: 0, text: "The focused test passed: 14/14." }));
    controller.accept(event("assistant/final", { characters: 31, chunks: 1, sha256: "a".repeat(64) }));
    expect(store.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({ phase: "final", markdown: "The focused test passed: 14/14." }),
    );
  });

  test("preserves provider progress text as commentary when the turn becomes a Tool intent", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);

    controller.accept({
      ...event("assistant/delta", {
        text: "I will inspect the current game loop, then update the smallest rule boundary.",
      }),
      turnId: "turn_tool",
    });
    expect(store.getSnapshot().liveAssistant?.markdown).toContain(
      "inspect the current game loop",
    );

    controller.accept({
      ...event("assistant/tool-call-delta", {
        callId: "call_write",
        index: "0",
        toolName: "write_file",
        argumentsDelta: "{}",
        complete: "true",
      }),
      turnId: "turn_tool",
    });
    controller.accept({ ...event("assistant/end", {}), turnId: "turn_tool" });

    expect(store.getSnapshot().liveAssistant).toBeUndefined();
    expect(store.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({
        kind: "assistant",
        runId: "run_1",
        phase: "commentary",
        markdown: "I will inspect the current game loop, then update the smallest rule boundary.",
      }),
    );
  });

  test("lets a non-success terminal disposition remove only a contradictory final conclusion", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);

    controller.accept({
      ...event("assistant/delta", {
        text: "I found the relevant state transition and am validating the change.",
      }),
      turnId: "turn_progress",
    });
    controller.accept({ ...event("assistant/end", {}), turnId: "turn_progress" });
    controller.accept(
      event("assistant/final-chunk", {
        index: 0,
        text: "Everything is complete.",
      }),
    );
    controller.accept(
      event("assistant/final", {
        characters: 23,
        chunks: 1,
        sha256: "a".repeat(64),
      }),
    );
    expect(store.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({
        kind: "assistant",
        markdown: "Everything is complete.",
      }),
    );

    controller.accept(event("run/completed", { status: "PARTIAL" }));
    const assistantRows = store.getSnapshot().committedRows.filter(
      (row) => row.kind === "assistant" && row.runId === "run_1",
    );
    expect(assistantRows).toEqual([
      expect.objectContaining({
        phase: "commentary",
        markdown: "I found the relevant state transition and am validating the change.",
      }),
    ]);
  });

  test("clears an unfinished assistant draft when the authoritative final arrives", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);

    controller.accept({
      ...event("assistant/delta", { text: "stale partial response" }),
      turnId: "turn_stale",
    });
    expect(store.getSnapshot().liveAssistant?.streaming).toBe(true);

    controller.accept(
      event("assistant/final-chunk", {
        index: 0,
        text: "Final answer.",
      }),
    );
    controller.accept(
      event("assistant/final", {
        characters: 13,
        chunks: 1,
        sha256: "a".repeat(64),
      }),
    );

    expect(store.getSnapshot().liveAssistant).toBeUndefined();
    expect(store.getSnapshot().committedRows).toEqual(
      expect.arrayContaining([
        expect.objectContaining({
          markdown: "Final answer.",
          streaming: false,
        }),
      ]),
    );
  });

  test("keeps a settled Run monotonic when late live events arrive", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.accept(
      event("run/started", { state: "RUNNING" }),
    );
    controller.accept({
      ...event("assistant/delta", { text: "partial" }),
      turnId: "turn_late",
    });
    controller.accept(event("run/completed", { status: "ANSWERED" }));
    const settled = store.getSnapshot();

    controller.accept({
      ...event("assistant/delta", { text: " must not reappear" }),
      turnId: "turn_late",
    });
    controller.accept(
      event("provider/progress", {
        providerCode: "deepseek.reasoning.progress",
        characters: "8192",
      }),
    );
    controller.accept(toolEvent("tool/proposed", "call_late", "apply_patch"));

    expect(store.getSnapshot()).toBe(settled);
    expect(store.getSnapshot().liveAssistant).toBeUndefined();
    expect(store.getSnapshot().modelActivity).toBeUndefined();
    expect(store.getSnapshot().committedRows).not.toContainEqual(
      expect.objectContaining({ id: "tool:[\"run_1\",\"call_late\"]" }),
    );
  });

  test("settles transient work before publishing a terminal Run", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.accept(
      event("run/started", { state: "RUNNING" }),
    );
    controller.accept(toolEvent("tool/started", "call_running", "run_command"));

    expect(store.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({
        id: "tool:[\"run_1\",\"call_running\"]",
        status: "active",
        operations: [expect.objectContaining({ status: "active" })],
      }),
    );

    controller.accept(
      event("run/failed", {
        status: "CANCELLED",
        runtimeReasonCode: "run.cancelled",
      }),
    );

    expect(store.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({
        id: "tool:[\"run_1\",\"call_running\"]",
        status: "complete",
        operations: [expect.objectContaining({ status: "unknown" })],
      }),
    );
    expect(store.getSnapshot().committedRows).not.toContainEqual(
      expect.objectContaining({ status: "active" }),
    );
  });

  test("treats rejected terminal evidence as a terminal client state", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.accept(
      event("run/started", { state: "RUNNING" }),
    );
    controller.accept({
      ...event("assistant/delta", { text: "unfinished" }),
      turnId: "turn_rejected",
    });
    const rejected = event("run/failed", { status: "FAILED" });

    controller.terminalEvidenceRejected(rejected, "invalid terminal facts");
    controller.accept(
      toolEvent("tool/started", "call_too_late", "run_command"),
    );

    expect(store.getSnapshot().phase).toBe("failed");
    expect(store.getSnapshot().liveAssistant).toBeUndefined();
    expect(store.getSnapshot().modelActivity).toBeUndefined();
    expect(store.getSnapshot().committedRows).not.toContainEqual(
      expect.objectContaining({ id: "tool:[\"run_1\",\"call_too_late\"]" }),
    );
    expect(store.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({
        id: `terminal-evidence-rejected:${rejected.runId}`,
        detail: "invalid terminal facts",
        detailCopy: { key: "timeline.notice.terminalEvidenceRejectedDetail" },
      }),
    );
  });

  test("shows the authoritative final answer when provider deltas were unavailable", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);

    controller.accept(
      event("assistant/final-chunk", {
        index: 0,
        text: "Recovered final answer.",
      }),
    );
    controller.accept(
      event("assistant/final", {
        characters: 23,
        chunks: 1,
        sha256: "b".repeat(64),
      }),
    );

    expect(store.getSnapshot().committedRows.at(-1)).toMatchObject({
      kind: "assistant",
      markdown: "Recovered final answer.",
      streaming: false,
    });
  });

  test("restores committed transcript rows and preserves sanitization evidence", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.selectSession("session_1");

    const items: readonly SessionTranscriptItem[] = [
      {
        sequence: 1,
        runId: "run_1",
        messageId: "msg_user",
        role: "USER",
        content: "修复恢复逻辑",
        contentTruncated: false,
        unsafeCharactersReplaced: false,
        promptReferences: [{ type: "file", label: "src/Main.java" }],
        promptAttachments: [
          {
            kind: "report",
            label: "failure.log",
            mediaType: "text/plain",
            bytes: 42,
          },
        ],
        structuredInputTruncated: true,
        toolCalls: [],
        toolCallsTruncated: false,
        inResponseTo: "",
        toolName: "",
        toolOutcome: "",
        toolErrorCode: "",
        createdAt: "2026-08-15T08:00:00Z",
      },
      {
        sequence: 2,
        runId: "run_1",
        messageId: "msg_assistant",
        role: "ASSISTANT",
        content: "已完成。",
        contentTruncated: true,
        unsafeCharactersReplaced: false,
        promptReferences: [],
        promptAttachments: [],
        structuredInputTruncated: false,
        toolCalls: [],
        toolCallsTruncated: false,
        inResponseTo: "",
        toolName: "",
        toolOutcome: "",
        toolErrorCode: "",
        createdAt: "2026-08-15T08:01:00Z",
      },
    ];
    controller.sessionTranscript("session_1", items, false);

    const snapshot = store.getSnapshot();
    expect(snapshot.selectedSessionId).toBe("session_1");
    expect(snapshot.committedRows.map((row) => row.kind)).toEqual([
      "user-prompt",
      "assistant",
      "notice",
    ]);
    expect(snapshot.committedRows[0]).toMatchObject({
      kind: "user-prompt",
      references: [{ type: "file", label: "src/Main.java" }],
      attachments: [
        {
          kind: "report",
          label: "failure.log",
          mediaType: "text/plain",
          bytes: 42,
        },
      ],
      structuredInputTruncated: true,
    });
    expect(snapshot.committedRows[1]).toMatchObject({
      kind: "assistant",
      markdown: "已完成。",
      streaming: false,
      sessionVersion: 2,
    });
    expect(snapshot.committedRows[2]).toMatchObject({
      kind: "notice",
      title: "",
      titleCopy: { key: "timeline.notice.safeProjectionTitle" },
      detailCopy: { key: "timeline.notice.messageTruncated" },
    });
  });

  test("restores assistant progress before its Tool evidence instead of dropping it", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.selectSession("session_1");
    const base = {
      runId: "run_history",
      contentTruncated: false,
      unsafeCharactersReplaced: false,
      promptReferences: [],
      promptAttachments: [],
      structuredInputTruncated: false,
      toolCallsTruncated: false,
      toolName: "",
      toolOutcome: "",
      toolErrorCode: "",
    } as const;
    const items: readonly SessionTranscriptItem[] = [
      {
        ...base,
        sequence: 1,
        messageId: "progress_with_tool",
        role: "ASSISTANT",
        content: "我先读取游戏状态入口，再核对移动规则。",
        toolCalls: [{
          toolCallId: "call_read",
          toolName: "read_file",
          argumentsJson: '{"path":"src/game.ts","startLine":1,"maxLines":120}',
          argumentsTruncated: false,
        }],
        inResponseTo: "",
        createdAt: "2026-08-15T08:00:00Z",
      },
      {
        ...base,
        sequence: 2,
        messageId: "tool_result",
        role: "TOOL",
        content: "",
        toolCalls: [],
        inResponseTo: "call_read",
        toolName: "read_file",
        toolOutcome: "SUCCEEDED",
        createdAt: "2026-08-15T08:00:01Z",
      },
    ];

    controller.sessionTranscript("session_1", items, false);

    expect(store.getSnapshot().committedRows).toEqual([
      expect.objectContaining({
        kind: "assistant",
        phase: "commentary",
        markdown: "我先读取游戏状态入口，再核对移动规则。",
      }),
      expect.objectContaining({
        kind: "work-group",
        operations: [expect.objectContaining({
          id: "call_read",
          kind: "read",
          primaryPath: "src/game.ts",
          status: "success",
        })],
      }),
    ]);
  });

  test("merges live and committed input and answer once without losing the next Turn", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.selectSession("session_1");
    controller.queueUserPrompt("first");
    controller.accept(event("run/started", { messageId: "m1", state: "RUNNING" }));
    controller.accept({ ...event("assistant/final-chunk", { text: "result" }), sequence: 2 });
    controller.accept({ ...event("assistant/final", {}), sequence: 3 });
    const terminal = { ...event("run/completed", noChangeCheckTerminalData("PASSED")), sequence: 4 };
    controller.accept(terminal, parseTerminalDeliveryEvidence(terminal));
    controller.queueUserPrompt("next");
    controller.accept({
      ...event("run/started", { messageId: "m2", state: "RUNNING" }),
      eventId: "run-2-start", runId: "run_2", sequence: 5,
    });
    const base = {
      runId: "run_1", contentTruncated: false, unsafeCharactersReplaced: false,
      promptReferences: [], promptAttachments: [], structuredInputTruncated: false,
      toolCallsTruncated: false, toolCalls: [], inResponseTo: "", toolName: "",
      toolOutcome: "", toolErrorCode: "", createdAt: terminal.occurredAt,
    } as const;
    controller.sessionTranscript("session_1", [
      { ...base, role: "USER", sequence: 1, messageId: "m1", content: "first" },
      { ...base, role: "ASSISTANT", sequence: 2, messageId: "a1", content: "result" },
    ], false, true);
    const conversation = store.getSnapshot().committedRows
      .filter((row) => row.kind === "user-prompt" || row.kind === "assistant");
    expect(conversation.map((row) => row.id)).toEqual(["transcript:m1", "transcript:a1", "prompt:m2"]);
    expect(controller.activeRunId()).toBe("run_2");
  });

  test("prepends an older transcript page without replacing newer live product state", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.selectSession("session_1");
    const base = {
      runId: "run_history",
      content: "",
      contentTruncated: false,
      unsafeCharactersReplaced: false,
      promptReferences: [],
      promptAttachments: [],
      structuredInputTruncated: false,
      toolCallsTruncated: false,
      toolName: "",
      toolOutcome: "",
      toolErrorCode: "",
    } as const;
    const newest: readonly SessionTranscriptItem[] = [
      {
        ...base,
        sequence: 3,
        messageId: "tool_intent",
        role: "ASSISTANT",
        toolCalls: [
          {
            toolCallId: "call_read",
            toolName: "read_file",
            argumentsJson:
              '{"path":"src/History.java","startLine":10,"maxLines":20}',
            argumentsTruncated: false,
          },
        ],
        inResponseTo: "",
        createdAt: "2026-08-15T08:02:00Z",
      },
      {
        ...base,
        sequence: 4,
        messageId: "tool_result",
        role: "TOOL",
        toolCalls: [],
        inResponseTo: "call_read",
        toolName: "read_file",
        toolOutcome: "SUCCEEDED",
        createdAt: "2026-08-15T08:03:00Z",
      },
    ];
    controller.sessionTranscript("session_1", newest, false);
    const explorationId = store.getSnapshot().committedRows[0]?.id;
    store.applyAuthoritative((current) => ({
      ...current,
      committedRows: [
        ...current.committedRows,
        {
          id: "live-notice",
          kind: "notice" as const,
          sessionId: "session_1",
          runId: "run_live",
          occurredAt: "2026-08-15T08:04:00Z",
          tone: "neutral" as const,
          title: "live",
          detail: "newer than the transcript snapshot",
        },
      ],
      verification: { ...current.verification, status: "passed" as const },
    }));
    const older: SessionTranscriptItem = {
      ...base,
      sequence: 0,
      messageId: "older_user",
      role: "USER",
      content: "Earlier task context",
      toolCalls: [],
      inResponseTo: "",
      createdAt: "2026-08-15T08:00:00Z",
    };
    const olderExploration: readonly SessionTranscriptItem[] = [
      {
        ...base,
        sequence: 1,
        messageId: "older_tool_intent",
        role: "ASSISTANT",
        toolCalls: [
          {
            toolCallId: "call_search",
            toolName: "search_files",
            argumentsJson: '{"query":"History","path":"src"}',
            argumentsTruncated: false,
          },
        ],
        inResponseTo: "",
        createdAt: "2026-08-15T08:00:30Z",
      },
      {
        ...base,
        sequence: 2,
        messageId: "older_tool_result",
        role: "TOOL",
        toolCalls: [],
        inResponseTo: "call_search",
        toolName: "search_files",
        toolOutcome: "SUCCEEDED",
        createdAt: "2026-08-15T08:01:00Z",
      },
    ];

    controller.sessionTranscript(
      "session_1",
      [older, ...olderExploration, ...newest],
      false,
      true,
    );

    const snapshot = store.getSnapshot();
    expect(snapshot.committedRows.map((row) => row.id)).toEqual([
      "transcript:older_user",
      explorationId,
      "live-notice",
    ]);
    expect(snapshot.committedRows[1]).toMatchObject({
      kind: "work-group",
      operations: [{ id: "call_search" }, { id: "call_read" }],
    });
    expect(snapshot.verification.status).toBe("passed");
  });

  test("rebuilds settled and unresolved Tool operations from Java Session facts", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.selectSession("session_1");

    const base = {
      content: "",
      contentTruncated: false,
      unsafeCharactersReplaced: false,
      promptReferences: [],
      promptAttachments: [],
      structuredInputTruncated: false,
      toolCallsTruncated: false,
      toolName: "",
      toolOutcome: "",
      toolErrorCode: "",
    } as const;
    controller.sessionTranscript(
      "session_1",
      [
        {
          ...base,
          sequence: 1,
          runId: "run_tool_history",
          messageId: "intent_reads",
          role: "ASSISTANT",
          toolCalls: [
            {
              toolCallId: "call_read",
              toolName: "read_file",
              argumentsJson:
                '{"path":"src/OrderService.java","startLine":120,"maxLines":69}',
              argumentsTruncated: false,
            },
            {
              toolCallId: "call_search",
              toolName: "search_files",
              argumentsJson: '{"query":"createOrder","path":"src"}',
              argumentsTruncated: false,
            },
          ],
          inResponseTo: "",
          createdAt: "2026-08-15T08:00:00Z",
        },
        {
          ...base,
          sequence: 2,
          runId: "run_tool_history",
          messageId: "result_read",
          role: "TOOL",
          toolCalls: [],
          inResponseTo: "call_read",
          toolName: "read_file",
          toolOutcome: "SUCCEEDED",
          createdAt: "2026-08-15T08:00:01Z",
        },
        {
          ...base,
          sequence: 3,
          runId: "run_tool_history",
          messageId: "result_search",
          role: "TOOL",
          toolCalls: [],
          inResponseTo: "call_search",
          toolName: "search_files",
          toolOutcome: "UNKNOWN",
          createdAt: "2026-08-15T08:00:02Z",
        },
        {
          ...base,
          sequence: 4,
          runId: "run_tool_history",
          messageId: "intent_command",
          role: "ASSISTANT",
          toolCalls: [
            {
              toolCallId: "call_command",
              toolName: "run_command",
              argumentsJson: '{"argv":["./mvnw","test"]}',
              argumentsTruncated: false,
            },
          ],
          inResponseTo: "",
          createdAt: "2026-08-15T08:00:03Z",
        },
        {
          ...base,
          sequence: 5,
          runId: "run_tool_history",
          messageId: "result_command",
          role: "TOOL",
          toolCalls: [],
          inResponseTo: "call_command",
          toolName: "run_command",
          toolOutcome: "KNOWN_FAILURE",
          toolErrorCode: "COMMAND_EXIT_NON_ZERO",
          createdAt: "2026-08-15T08:00:04Z",
        },
        {
          ...base,
          sequence: 6,
          runId: "run_tool_history",
          messageId: "intent_unresolved",
          role: "ASSISTANT",
          toolCalls: [
            {
              toolCallId: "call_patch",
              toolName: "apply_patch",
              argumentsJson: "",
              argumentsTruncated: true,
            },
          ],
          inResponseTo: "",
          createdAt: "2026-08-15T08:00:05Z",
        },
      ],
      false,
    );

    const rows = store.getSnapshot().committedRows;
    expect(rows).toHaveLength(1);
    expect(rows[0]).toMatchObject({
      kind: "work-group",
      label: "",
      operations: [
        expect.objectContaining({
          id: "call_read",
          primaryPath: "src/OrderService.java",
          summaryCopy: {
            key: "timeline.fact.lines",
            variables: { start: 120, end: 188 },
          },
          status: "success",
        }),
        expect.objectContaining({
          id: "call_search",
          primaryPath: "createOrder",
          status: "unknown",
        }),
        expect.objectContaining({
          id: "call_command",
          primaryPath: "./mvnw test",
          status: "failure",
        }),
        expect.objectContaining({ id: "call_patch", status: "unknown" }),
      ],
    });
  });

  test("restores Java Product terminal and verification evidence after restart", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.selectSession("session_1");
    controller.sessionTranscript(
      "session_1",
      [
        {
          sequence: 1,
          runId: "run_restored",
          messageId: "msg_tool_proposal",
          role: "ASSISTANT",
          content: "",
          contentTruncated: false,
          unsafeCharactersReplaced: false,
          promptReferences: [],
          promptAttachments: [],
          structuredInputTruncated: false,
          toolCalls: [
            {
              toolCallId: "call_restored",
              toolName: "run_command",
              argumentsJson: '{"argv":["./mvnw","test"]}',
              argumentsTruncated: false,
            },
          ],
          toolCallsTruncated: false,
          inResponseTo: "",
          toolName: "",
          toolOutcome: "",
          toolErrorCode: "",
          createdAt: "2026-08-15T08:00:00Z",
        },
        {
          sequence: 2,
          runId: "run_restored",
          messageId: "msg_tool_result",
          role: "TOOL",
          content: "",
          contentTruncated: false,
          unsafeCharactersReplaced: false,
          promptReferences: [],
          promptAttachments: [],
          structuredInputTruncated: false,
          toolCalls: [],
          toolCallsTruncated: false,
          inResponseTo: "call_restored",
          toolName: "run_command",
          toolOutcome: "SUCCEEDED",
          toolErrorCode: "",
          createdAt: "2026-08-15T08:00:30Z",
        },
      ],
      false,
    );
    const items: readonly SessionRunEvidence[] = [
      {
        sessionVersion: 4,
        runId: "run_restored",
        occurredAt: "2026-08-15T08:01:00Z",
        terminalType: "COMPLETED",
        data: {
          status: "COMPLETED",
          reasonCode: "code.completed",
          explanation: "恢复出的变更已通过完整验证",
          runtimeTermination: "COMPLETED",
          eventProjectionComplete: true,
          changeCount: 1,
          changeEvidenceTruncated: false,
          verification: {
            required: true,
            relation: "CURRENT",
            kind: "MAVEN",
            commandDigest: "a".repeat(64),
            workspaceDigest: "b".repeat(64),
            currentWorkspaceDigest: "b".repeat(64),
            scopeComplete: true,
            evidenceComplete: true,
            admitted: true,
            attempts: [],
          },
          execution: {
            workspaceAuthority: "WORKSPACE_WRITE",
            commandOccurrences: [
              {
                mechanism: "HOST_PROCESS",
                boundary: "UNCONFINED",
              },
            ],
            complete: true,
          },
          usage: usageEvidence(),
          artifacts: [],
          approvalReceipts: [
            {
              sessionId: "session_1",
              runId: "run_restored",
              turnId: "turn_restored",
              toolCallId: "call_restored",
              approvalId: "approval_restored",
              toolName: "run_command",
              argumentsSha256: "c".repeat(64),
              effectKind: "WRITE",
              policy: "product.exact-effect-approval",
              requestExpiresAt: "2026-08-15T08:02:00Z",
              outcome: "APPROVED",
              actor: "local-user",
              reason: "历史中已核对精确命令",
              decidedAt: "2026-08-15T08:00:15Z",
              scope: "ONCE",
              automatic: false,
              grantScopeId: "",
              grantKind: "",
            },
          ],
        },
      },
    ];

    controller.sessionRunEvidence("session_1", items, true);

    expect(store.getSnapshot().committedRows[0]).toMatchObject({
      id: "run-evidence-bound:session_1",
      kind: "notice",
    });

    controller.sessionRunEvidence("session_1", items, false);

    expect(store.getSnapshot().phase).toBe("completed");
    expect(store.getSnapshot().verification).toMatchObject({
      status: "passed",
      relation: "CURRENT",
      kind: "MAVEN",
      evidenceComplete: true,
    });
    expect(store.getSnapshot().usage).toMatchObject({
      runId: "run_restored",
      inputTokens: "1200",
      outputTokens: "340",
    });
    expect(store.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({
        id: "approval:approval_restored",
        kind: "approval",
        status: "approved",
        executionStatus: "succeeded",
        scope: "ONCE",
        scopeCopy: { key: "timeline.scope.once" },
        resolution: expect.objectContaining({
          actor: "local-user",
          reason: "历史中已核对精确命令",
        }),
      }),
    );
    expect(
      store
        .getSnapshot()
        .committedRows.find(
          (row) => row.kind === "verification" && row.runId === "run_restored",
        ),
    ).toMatchObject({
      kind: "verification",
      status: "passed",
      label: "",
    });
    expect(store.getSnapshot().committedRows.at(-1)).toMatchObject({
      kind: "change",
      files: 1,
      additions: 0,
      deletions: 0,
      status: "applied",
    });
    expect(
      store
        .getSnapshot()
        .committedRows.some((row) => row.id === "run-evidence-bound:session_1"),
    ).toBe(false);
    expect(
      store.getSnapshot().committedRows.map((row) => row.occurredAt),
    ).toEqual(
      [...store.getSnapshot().committedRows]
        .map((row) => row.occurredAt)
        .sort((left, right) => Date.parse(left) - Date.parse(right)),
    );
  });

  test("preserves exact question options including surrounding spaces", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.queueUserPrompt("Choose the exact option");
    controller.accept(event("run/started", { state: "RUNNING", messageId: "msg_question" }));
    const options = [" Keep javac ", "Use Maven"];
    controller.accept({
      ...event("question/requested", {
        interactionId: "question_exact",
        question: "Which command should run?",
        options,
        allowFreeText: false,
        expiresAt: "2026-08-15T09:03:00Z",
      }),
      toolCallId: "call_question_exact",
    });

    expect(store.getSnapshot().pendingQuestions).toHaveLength(1);
    expect(store.getSnapshot().pendingQuestions[0]?.options).toEqual(options);
  });

  test("adds older run evidence without overwriting a live run or its pending question", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.queueUserPrompt("继续当前任务");
    controller.accept(
      event("run/started", {
        state: "RUNNING",
        messageId: "msg_live",
      }),
    );
    const activeRunId = controller.activeRunId();
    controller.accept({
      ...event("question/requested", {
        interactionId: "question_live",
        question: "Which verification posture should remain active?",
        options: ["Keep javac", "Use Maven"],
        allowFreeText: false,
        expiresAt: "2026-08-15T09:03:00Z",
      }),
      toolCallId: "call_question_live",
    });

    controller.sessionRunEvidence(
      "session_1",
      [
        {
          sessionVersion: 2,
          runId: "run_historical",
          occurredAt: "2026-08-15T07:00:00Z",
          terminalType: "FAILED",
          data: {
            status: "FAILED",
            reasonCode: "code.runtime-incomplete",
            explanation: "更早的任务没有完成",
            runtimeTermination: "FAILED",
            eventProjectionComplete: true,
            changeCount: 0,
            changeEvidenceTruncated: false,
            verification: {
              required: false,
              relation: "NONE",
              kind: "NONE",
              commandDigest: "",
              workspaceDigest: "",
              currentWorkspaceDigest: "",
              scopeComplete: false,
              evidenceComplete: false,
              admitted: false,
              attempts: [],
            },
            execution: {
              workspaceAuthority: "WORKSPACE_WRITE",
              commandOccurrences: [
                {
                  mechanism: "HOST_PROCESS",
                  boundary: "UNCONFINED",
                },
              ],
              complete: true,
            },
            usage: usageEvidence(),
            artifacts: [],
            approvalReceipts: [],
          },
        },
      ],
      false,
      true,
    );

    expect(controller.activeRunId()).toBe(activeRunId);
    expect(store.getSnapshot()).toMatchObject({
      phase: "waiting-for-question",
      sessions: [
        {
          id: "session_1",
          phase: "waiting-for-question",
          workThreadState: "needs-you",
        },
      ],
      pendingQuestions: [{ interactionId: "question_live", status: "pending" }],
      verification: { status: "idle" },
    });
    expect(store.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({
        id: "run-failed:run_historical",
        kind: "notice",
      }),
    );
    expect(store.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({
        id: "prompt:msg_live",
        kind: "user-prompt",
      }),
    );
  });

  test("does not let restored run evidence downgrade a delivered Product disposition", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([
      {
        ...session("session_1"),
        taskOutcome: "DELIVERED",
      },
    ]);
    controller.selectSession("session_1");

    controller.sessionRunEvidence(
      "session_1",
      [
        {
          sessionVersion: 2,
          runId: "run_delivered",
          occurredAt: "2026-08-15T08:00:00Z",
          terminalType: "COMPLETED",
          data: {
            status: "COMPLETED",
            reasonCode: "code.completed",
            explanation: "The exact changes and checks completed.",
            runtimeTermination: "COMPLETED",
            eventProjectionComplete: true,
            changeCount: 1,
            changeEvidenceTruncated: false,
            verification: {
              required: true,
              relation: "CURRENT",
              kind: "JAVAC",
              commandDigest: "a".repeat(64),
              workspaceDigest: "b".repeat(64),
              currentWorkspaceDigest: "b".repeat(64),
              scopeComplete: true,
              evidenceComplete: true,
              admitted: true,
              attempts: [],
            },
            execution: {
              workspaceAuthority: "WORKSPACE_WRITE",
              commandOccurrences: [
                {
                  mechanism: "HOST_PROCESS",
                  boundary: "UNCONFINED",
                },
              ],
              complete: true,
            },
            usage: usageEvidence(),
            artifacts: [],
            approvalReceipts: [],
          },
        },
      ],
      false,
    );

    expect(store.getSnapshot().sessions[0]).toMatchObject({
      taskOutcome: "delivered",
      workThreadState: "done",
    });
    expect(store.getSnapshot().verification).toMatchObject({
      status: "passed",
      relation: "CURRENT",
      kind: "JAVAC",
    });
  });

  test("renders changed-path evidence without fabricating a browser diff", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.selectSession("session_1");

    controller.workspaceDiff(
      "run_1",
      "session_1",
      "2026-08-15T08:02:00Z",
      [
        unavailableDiff("src/OrderService.java", "a".repeat(64)),
        unavailableDiff("src/Removed.java", "absent"),
      ],
      new Map(),
      2,
      false,
    );

    expect(store.getSnapshot().changes).toEqual([
      expect.objectContaining({
        path: "src/OrderService.java",
        digest: "a".repeat(64),
        lineCountsKnown: false,
        patchAvailable: false,
        patchUnavailableReasonCode: "code.diff-unavailable",
        patchUnavailableReasonCopy: { key: "review.diff.reason.unavailable" },
        deleted: false,
      }),
      expect.objectContaining({
        path: "src/Removed.java",
        digest: "absent",
        patchAvailable: false,
        deleted: true,
      }),
    ]);
    expect(store.getSnapshot().committedRows.at(-1)).toMatchObject({
      kind: "change",
      files: 2,
      additions: 0,
      deletions: 0,
      lineCountsKnown: false,
      status: "applied",
    });
  });

  test("removes a live change receipt when Java reports the workspace returned to baseline", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.selectSession("session_1");

    controller.workspaceDiff(
      "run_1",
      "session_1",
      "2026-08-15T08:02:00Z",
      [unavailableDiff("src/OrderService.java", "a".repeat(64))],
      new Map(),
      1,
      false,
    );
    controller.workspaceDiff(
      "run_1",
      "session_1",
      "2026-08-15T08:03:00Z",
      [],
      new Map(),
      0,
      false,
    );

    expect(store.getSnapshot().changes).toEqual([]);
    expect(store.getSnapshot().committedRows.some(
      (row) => row.id === "changes:run_1",
    )).toBe(false);
  });

  test("projects every Java-owned Diff reason through a stable localized copy key", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.selectSession("session_1");
    const cases = [
      [
        "code.diff-opening-content-unavailable",
        "review.diff.reason.openingContentUnavailable",
      ],
      [
        "code.diff-current-content-unavailable",
        "review.diff.reason.currentContentUnavailable",
      ],
      [
        "code.diff-line-budget-exceeded",
        "review.diff.reason.lineBudgetExceeded",
      ],
      [
        "code.diff-artifact-retention-failed",
        "review.diff.reason.artifactRetentionFailed",
      ],
    ] as const;

    controller.workspaceDiff(
      "run_1",
      "session_1",
      "2026-08-15T08:02:00Z",
      cases.map(([reasonCode], index) => ({
        ...unavailableDiff(`src/Case${index}.java`, `${index + 1}`.repeat(64)),
        unavailableReasonCode: reasonCode,
      })),
      new Map(),
      cases.length,
      false,
    );

    expect(
      store
        .getSnapshot()
        .changes.map((change) => [
          change.patchUnavailableReasonCode,
          change.patchUnavailableReasonCopy?.key,
        ]),
    ).toEqual(cases);
  });

  test("keeps Java-owned Diff content as a lazy immutable resource", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.selectSession("session_1");
    controller.workspaceDiff(
      "run_1",
      "session_1",
      "2026-08-15T08:02:00Z",
      [
        {
          path: "src/OrderService.java",
          baselineDigest: "b".repeat(64),
          digest: "a".repeat(64),
          additions: 4,
          deletions: 2,
          patchUri: `artifact://${"c".repeat(32)}`,
          patchDigest: "d".repeat(64),
          patchBytes: 256,
          patchAvailable: true,
          unavailableReasonCode: "",
          unavailableReason: "",
        },
      ],
      new Map(),
      1,
      false,
    );

    expect(store.getSnapshot().changes[0]).toMatchObject({
      patch: "",
      patchAvailable: true,
      patchArtifact: {
        uri: `artifact://${"c".repeat(32)}`,
        label: "src/OrderService.java",
        mediaType: "text/x-diff",
        bytes: 256,
        digest: "d".repeat(64),
        stream: "diff",
      },
      patchUnavailableReason: "",
      patchUnavailableReasonCode: "",
    });
  });

  test("drops stale Diff hydration after the selected Session changes", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1"), session("session_2")]);
    controller.selectSession("session_2");

    controller.workspaceDiff(
      "run_stale",
      "session_1",
      "2026-08-15T08:02:00Z",
      [unavailableDiff("src/Stale.java", "a".repeat(64))],
      new Map(),
      1,
      false,
    );

    expect(store.getSnapshot().selectedSessionId).toBe("session_2");
    expect(store.getSnapshot().changes).toEqual([]);
    expect(store.getSnapshot().committedRows).toEqual([]);
  });

  test.each([
    ["DEEPSEEK_HTTP_401", "credentials", "deepseek"],
    ["OPENAI_HTTP_401", "credentials", "openai-compatible"],
    ["DEEPSEEK_HTTP_403", "permission", "deepseek"],
    ["OPENAI_HTTP_403", "permission", "openai"],
  ])("turns authoritative %s into an actionable %s failure row", (reasonCode, failureKind, provider) => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([
      session("session_1", "INCOMPLETE", "RECOVERY_REQUIRED"),
    ]);
    controller.sessionTranscript("session_1", [], false);

    const terminal = event("run/failed", {
      status: "FAILED",
      reasonCode: "code.runtime-incomplete",
      explanation: "The Runtime stopped without an observed workspace change",
      runtimeReasonCode: reasonCode,
      runtimeReason: "DeepSeek request failed with HTTP 401 after dispatch",
      provider,
      runtimeTermination: "MODEL_FAILURE",
      eventProjectionComplete: true,
      changeCount: 0,
      changeEvidenceTruncated: false,
      verification: {
        required: false,
        relation: "NONE",
        kind: "NONE",
        commandDigest: "",
        workspaceDigest: "",
        currentWorkspaceDigest: "a".repeat(64),
        scopeComplete: true,
        admitted: false,
        attempts: [],
        evidenceComplete: true,
      },
      execution: {
        workspaceAuthority: "WORKSPACE_WRITE",
        commandOccurrences: [
          {
            mechanism: "HOST_PROCESS",
            boundary: "UNCONFINED",
          },
        ],
        complete: true,
      },
      artifacts: [],
      approvalReceipts: [],
    });
    controller.accept(terminal, parseTerminalDeliveryEvidence(terminal));

    expect(
      store.getSnapshot().committedRows.find((row) => row.kind === "notice"),
    ).toMatchObject({
      kind: "notice",
      title: "",
      titleCopy: { key: `runtime.failure.${failureKind}` },
      detail: expect.stringContaining(reasonCode),
      detailCopy: { key: `runtime.failure.${failureKind}.detail` },
      action: "configure-provider",
      actionProvider: provider,
    });
    expect(store.getSnapshot().committedRows).not.toContainEqual(
      expect.objectContaining({ kind: "verification" }),
    );
    expect(store.getSnapshot().committedRows.at(-1)?.kind).toBe("recovery");
    expect(store.getSnapshot().verification.status).toBe("idle");
    expect(store.getSnapshot().sessions[0]?.phase).toBe("failed");

    controller.sessions([
      session("session_1", "INCOMPLETE", "RECOVERY_REQUIRED"),
    ]);

    expect(store.getSnapshot().sessions[0]?.phase).toBe("failed");
  });

  test("presents an operator cancellation as cancellation rather than a generic failure", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([
      session("session_1", "INCOMPLETE", "RECOVERY_REQUIRED"),
    ]);

    controller.accept(
      event("run/failed", {
        status: "CANCELLED",
        runtimeReasonCode: "run.cancelled",
      }),
    );

    expect(store.getSnapshot().phase).toBe("cancelled");
    expect(store.getSnapshot().committedRows).toEqual(
      expect.arrayContaining([
        expect.objectContaining({
          kind: "notice",
          titleCopy: { key: "runtime.failure.cancelled" },
          detailCopy: { key: "runtime.failure.cancelled.detail" },
        }),
      ]),
    );
  });

  test("restores specific terminal phases from Session summaries", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);

    controller.sessions([
      {
        ...session("cancelled", "INCOMPLETE", "RECOVERY_REQUIRED"),
        taskOutcome: "CANCELLED",
      },
      {
        ...session("unknown", "INCOMPLETE", "RECOVERY_REQUIRED"),
        taskOutcome: "UNKNOWN",
      },
      {
        ...session("failed", "INCOMPLETE", "RECOVERY_REQUIRED"),
        taskOutcome: "FAILED",
      },
      {
        ...session("answered", "INCOMPLETE", "NORMAL"),
        taskOutcome: "ANSWERED",
      },
    ]);

    expect(
      store.getSnapshot().sessions.map((item) => [item.id, item.phase]),
    ).toEqual([
      ["cancelled", "cancelled"],
      ["unknown", "unknown"],
      ["failed", "failed"],
      ["answered", "answered"],
    ]);
  });

  test("distinguishes deterministic output exhaustion from a generic failure", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([
      session("session_1", "INCOMPLETE", "RECOVERY_REQUIRED"),
    ]);
    controller.sessionTranscript("session_1", [], false);

    controller.accept(
      event("run/failed", {
        status: "FAILED",
        runtimeReasonCode: "DEEPSEEK_OUTPUT_LIMIT_EXHAUSTED",
        runtimeReason:
          "DeepSeek exhausted the output limit before producing visible content",
      }),
    );

    expect(
      store.getSnapshot().committedRows.find((row) => row.kind === "notice"),
    ).toMatchObject({
      kind: "notice",
      titleCopy: { key: "runtime.failure.outputLimit" },
      detailCopy: { key: "runtime.failure.outputLimit.detail" },
    });
  });

  test.each([
    ["DEEPSEEK_STREAM_IDLE_TIMEOUT", "runtime.failure.streamIdle"],
    ["budget.input-tokens", "runtime.failure.contextLimit"],
    ["budget.provider-turns", "runtime.failure.workLimit"],
    ["budget.cost", "runtime.failure.costLimit"],
    ["budget.usage-unreported", "runtime.failure.usageUnknown"],
    ["model.timeout-outcome-unknown", "runtime.failure.modelOutcomeUnknown"],
    ["model.invalid-response", "runtime.failure.modelFailed"],
    ["tool.outcome-unknown", "runtime.failure.toolOutcomeUnknown"],
    ["tool.execution-interrupted", "runtime.failure.toolFailed"],
    ["approval.expired", "runtime.failure.approvalExpired"],
  ])(
    "maps runtime reason %s to product copy %s",
    (runtimeReasonCode, titleKey) => {
      const store = new ProjectionStore(createEmptyProjectionSnapshot());
      const controller = new AppProjectionController(store);
      controller.sessions([
        session("session_1", "INCOMPLETE", "RECOVERY_REQUIRED"),
      ]);

      controller.accept(
        event("run/failed", {
          status: "FAILED",
          runtimeReasonCode,
          runtimeReason: `technical detail for ${runtimeReasonCode}`,
        }),
      );

      expect(store.getSnapshot().committedRows).toContainEqual(
        expect.objectContaining({
          kind: "notice",
          titleCopy: { key: titleKey },
          detailCopy: { key: `${titleKey}.detail` },
        }),
      );
    },
  );

  test.each([
    [
      "code.command-timeout-outcome-unknown",
      "TOOL_OUTCOME_UNKNOWN",
      "runtime.failure.commandTimeoutUnknown",
    ],
    [
      "TOOL_CANCELLED_OUTCOME_UNKNOWN",
      "TOOL_OUTCOME_UNKNOWN",
      "runtime.failure.cancelledOutcomeUnknown",
    ],
    [
      "code.operation-outcome-unknown",
      "TOOL_OUTCOME_UNKNOWN",
      "runtime.failure.toolOutcomeUnknown",
    ],
    ["code.command-start-failed", "TOOL_FAILURE", "runtime.failure.toolFailed"],
  ])(
    "maps runtime reason %s with Java termination %s to product copy %s",
    (runtimeReasonCode, runtimeTermination, titleKey) => {
      const store = new ProjectionStore(createEmptyProjectionSnapshot());
      const controller = new AppProjectionController(store);
      controller.sessions([
        session("session_1", "INCOMPLETE", "RECOVERY_REQUIRED"),
      ]);

      controller.accept(
        event("run/failed", {
          status: "FAILED",
          runtimeTermination,
          runtimeReasonCode,
          runtimeReason: `technical detail for ${runtimeReasonCode}`,
        }),
      );

      expect(store.getSnapshot().committedRows).toContainEqual(
        expect.objectContaining({
          kind: "notice",
          titleCopy: { key: titleKey },
          detailCopy: { key: `${titleKey}.detail` },
        }),
      );
    },
  );

  test("renders only the Java-authoritative recovery action for an incomplete Session", () => {
    const requiredStore = new ProjectionStore(createEmptyProjectionSnapshot());
    const requiredController = new AppProjectionController(requiredStore);
    requiredController.sessions([
      session("session_required", "INCOMPLETE", "RECOVERY_REQUIRED"),
    ]);
    requiredController.selectSession("session_required");
    requiredController.sessionTranscript("session_required", [], false);

    expect(requiredStore.getSnapshot().committedRows.at(-1)).toMatchObject({
      kind: "recovery",
      status: "available",
      prepareAvailable: true,
      title: "",
      titleCopy: { key: "timeline.recovery.requiredTitle" },
    });

    const preparedStore = new ProjectionStore(createEmptyProjectionSnapshot());
    const preparedController = new AppProjectionController(preparedStore);
    preparedController.sessions([
      session("session_prepared", "INCOMPLETE", "RECOVERY"),
    ]);
    preparedController.selectSession("session_prepared");
    preparedController.sessionTranscript("session_prepared", [], false);

    expect(preparedStore.getSnapshot().committedRows.at(-1)).toMatchObject({
      kind: "recovery",
      status: "available",
      prepareAvailable: false,
      title: "",
      titleCopy: { key: "timeline.recovery.preparedTitle" },
    });
  });

  test("removes a prepared recovery action as soon as its Run starts", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1", "INCOMPLETE", "RECOVERY")]);
    controller.selectSession("session_1");
    controller.sessionTranscript("session_1", [], false);
    expect(
      store.getSnapshot().committedRows.some((row) => row.kind === "recovery"),
    ).toBe(true);

    controller.accept(
      event("run/started", { state: "RUNNING" }),
    );

    expect(store.getSnapshot().phase).toBe("running");
    expect(
      store.getSnapshot().committedRows.some((row) => row.kind === "recovery"),
    ).toBe(false);
  });

  test("adds the recovery action when live Session continuation changes after terminal", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_live", "INCOMPLETE", "NORMAL")]);
    controller.selectSession("session_live");
    controller.sessionTranscript("session_live", [], false);

    controller.sessions([
      session("session_live", "INCOMPLETE", "RECOVERY_REQUIRED"),
    ]);

    expect(store.getSnapshot().committedRows.at(-1)).toMatchObject({
      kind: "recovery",
      sessionId: "session_live",
      prepareAvailable: true,
    });

    controller.sessions([session("session_live", "COMPLETED", "NORMAL")]);
    expect(
      store.getSnapshot().committedRows.some((row) => row.kind === "recovery"),
    ).toBe(false);
  });

  test("distinguishes an ended Runtime from a completed delivery", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);

    controller.accept(
      event("run/failed", {
        status: "PARTIAL",
        runtimeReasonCode: "run.completed",
        runtimeReason: "Agent produced a final response",
      }),
    );

    expect(store.getSnapshot().committedRows.at(-1)).toMatchObject({
      kind: "notice",
      title: "",
      titleCopy: { key: "runtime.failure.incompleteDelivery" },
    });
  });

  test("offers only digest-verified approval scopes published by Java", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    const argumentsJson = JSON.stringify({
      files: [
        { path: "src/main/java/example/Calculator.java", operation: "update" },
        {
          path: "src/test/java/example/CalculatorTest.java",
          operation: "update",
        },
      ],
    });
    const digest = new Sha256Accumulator();
    digest.update(argumentsJson);
    controller.accept(toolEvent("tool/started", "call_1", "apply_patch"));
    controller.accept({
      ...event("approval/requested", {
        approvalId: "approval_1",
        policy: "workspace-write",
        expiresAt: "2026-08-15T08:10:00Z",
        representable: true,
        call: {
          callId: "call_1",
          toolName: "apply_patch",
          argumentsJson,
          argumentsSha256: digest.digestHex(),
        },
        tool: {
          name: "apply_patch",
          description: "Apply one workspace patch",
          effect: { kind: "WORKSPACE_WRITE" },
        },
        sessionGrant: {
          scopeId: `grant_${"a".repeat(32)}`,
          kind: "TOOL",
          label: "apply_patch in this Runtime Session",
          lifetime: "RUNTIME_SESSION",
        },
        projectGrant: {
          scopeId: `grant_${"b".repeat(32)}`,
          kind: "TOOL",
          label: "apply_patch in this canonical workspace",
          lifetime: "PROJECT",
        },
      }),
      toolCallId: "call_1",
    });
    controller.accept(toolEvent("tool/started", "call_1", "apply_patch"));

    expect(store.getSnapshot().pendingApprovals[0]).toMatchObject({
      approvalId: "approval_1",
      titleCopy: { key: "approval.request.applyPatch" },
      command: argumentsJson,
      argumentsSha256: expect.stringMatching(/^[a-f0-9]{64}$/u),
      summary: "apply_patch · 2 files",
      targets: [
        "src/main/java/example/Calculator.java",
        "src/test/java/example/CalculatorTest.java",
      ],
      cautions: [],
      presentation: expect.objectContaining({
        kind: "apply-patch",
        affectedFiles: 2,
        testFiles: 1,
      }),
      sessionGrant: { lifetime: "RUNTIME_SESSION", kind: "TOOL" },
      projectGrant: { lifetime: "PROJECT", kind: "TOOL" },
    });
    expect(
      store.getSnapshot().committedRows.some((row) => row.id === "tool:[\"run_1\",\"call_1\"]"),
    ).toBe(false);

    controller.accept(
      event("run/failed", {
        status: "CANCELLED",
        runtimeReasonCode: "run.cancelled",
      }),
    );
    expect(store.getSnapshot().pendingApprovals).toEqual([]);
    expect(store.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({
        id: "approval:approval_1",
        status: "cancelled",
        executionStatus: "not-run",
      }),
    );
  });

  test("keeps one governed operation identity from approval through Tool settlement", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    const argumentsJson = JSON.stringify({ command: "mvn -q test", cwd: "." });
    const digest = new Sha256Accumulator();
    digest.update(argumentsJson);
    const argumentsSha256 = digest.digestHex();

    controller.accept({
      ...event("approval/requested", {
        approvalId: "approval_run",
        policy: "local-command",
        expiresAt: "2026-08-15T08:10:00Z",
        representable: true,
        call: {
          callId: "call_run",
          toolName: "run_command",
          argumentsJson,
          argumentsSha256,
        },
        tool: {
          name: "run_command",
          description: "Run one local command",
          effect: { kind: "LOCAL_COMMAND" },
        },
      }),
      toolCallId: "call_run",
    });
    expect(store.getSnapshot().sessions).toContainEqual(
      expect.objectContaining({
        id: "session_1",
        phase: "waiting-for-approval",
        workThreadState: "needs-you",
      }),
    );
    controller.accept(
      approvalResolvedEvent({
        approvalId: "approval_run",
        toolCallId: "call_run",
        toolName: "run_command",
        argumentsSha256,
      }),
    );
    expect(store.getSnapshot().sessions).toContainEqual(
      expect.objectContaining({
        id: "session_1",
        phase: "running",
        workThreadState: "working",
      }),
    );
    controller.accept(toolEvent("tool/started", "call_run", "run_command"));
    controller.accept(toolEvent("tool/progress", "call_run", "run_command", "", {
      progressKind: "command.output",
      phase: "running",
      elapsedMillis: "500",
      stdoutBytes: "7",
      stderrBytes: "0",
      stdoutTail: "compile",
      stderrTail: "",
      stdoutTruncated: "false",
      stderrTruncated: "false",
    }));

    expect(store.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({
        id: "approval:approval_run",
        kind: "approval",
        status: "approved",
        executionStatus: "running",
        scope: "ONCE",
        scopeCopy: { key: "timeline.scope.once" },
        titleCopy: { key: "approval.resolved.approved.runCommand" },
        resolution: expect.objectContaining({
          actor: "local-user",
          reason: "已核对精确调用",
        }),
        progress: expect.objectContaining({
          phase: "running",
          stdoutTail: "compile",
        }),
      }),
    );
    expect(
      store
        .getSnapshot()
        .committedRows.some((row) => row.id === "tool:[\"run_1\",\"call_run\"]"),
    ).toBe(false);

    controller.accept(
      toolEvent("tool/finished", "call_run", "run_command", "SUCCEEDED"),
    );
    expect(store.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({
        id: "approval:approval_run",
        executionStatus: "succeeded",
        progress: expect.objectContaining({
          elapsedMillis: 500,
          stdoutTail: "compile",
        }),
      }),
    );
    expect(
      store
        .getSnapshot()
        .committedRows.filter(
          (row) =>
            row.id === "approval:approval_run" || row.id === "tool:[\"run_1\",\"call_run\"]",
        ),
    ).toHaveLength(1);
  });

  test("keeps a denied governed operation as one denial when Tool settlement arrives later", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    const argumentsJson = JSON.stringify({ command: "node test-ludo.js", cwd: "." });
    const digest = new Sha256Accumulator();
    digest.update(argumentsJson);
    const argumentsSha256 = digest.digestHex();

    controller.accept({
      ...event("approval/requested", {
        approvalId: "approval_denied",
        policy: "local-command",
        expiresAt: "2026-08-15T08:10:00Z",
        representable: true,
        call: {
          callId: "call_denied",
          toolName: "run_command",
          argumentsJson,
          argumentsSha256,
        },
        tool: {
          name: "run_command",
          description: "Run one local command",
          effect: { kind: "LOCAL_COMMAND" },
        },
      }),
      toolCallId: "call_denied",
    });
    controller.accept(approvalResolvedEvent({
      approvalId: "approval_denied",
      toolCallId: "call_denied",
      toolName: "run_command",
      argumentsSha256,
      outcome: "REJECTED",
    }));
    controller.accept(
      toolEvent("tool/finished", "call_denied", "run_command", "FAILED", {
        errorCode: "approval.rejected",
      }),
    );

    expect(store.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({
        id: "approval:approval_denied",
        status: "denied",
        executionStatus: "not-run",
      }),
    );
    expect(store.getSnapshot().committedRows.some(
      (row) => row.id === "tool:[\"run_1\",\"call_denied\"]",
    )).toBe(false);
  });

  test("reconciles an auto-approved operation even when Tool settlement arrives first", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    const argumentsJson = JSON.stringify({
      path: "ludo.js",
      expectedSha256: "absent",
      content: "ok",
    });
    const digest = new Sha256Accumulator();
    digest.update(argumentsJson);

    controller.accept(
      toolEvent("tool/finished", "call_auto", "write_file", "SUCCEEDED"),
    );
    controller.accept({
      ...event("approval/auto-approved", {
        approvalId: "approval_auto",
        policy: "workspace-write",
        expiresAt: "2026-08-15T08:10:00Z",
        representable: true,
        autoApproved: true,
        autoApprovedBy: "PROJECT",
        call: {
          callId: "call_auto",
          toolName: "write_file",
          argumentsJson,
          argumentsSha256: digest.digestHex(),
        },
        tool: {
          name: "write_file",
          description: "Write one file",
          effect: { kind: "WORKSPACE_WRITE" },
        },
      }),
      toolCallId: "call_auto",
    });

    expect(store.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({
        id: "approval:approval_auto",
        executionStatus: "succeeded",
      }),
    );
    expect(
      store
        .getSnapshot()
        .committedRows.some((row) => row.id === "tool:[\"run_1\",\"call_auto\"]"),
    ).toBe(false);
  });

  test("projects one exact question identity without duplicating a generic Tool row", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.accept(toolEvent("tool/started", "call_question", "ask_user"));
    controller.accept({
      ...event("question/requested", {
        interactionId: "question_exact",
        question: "Keep the current retry limit?",
        options: ["Keep it", "Raise it to 5"],
        allowFreeText: false,
        expiresAt: "2026-08-15T09:03:00Z",
      }),
      toolCallId: "call_question",
    });

    expect(store.getSnapshot()).toMatchObject({
      phase: "waiting-for-question",
      sessions: [
        {
          id: "session_1",
          phase: "waiting-for-question",
          workThreadState: "needs-you",
        },
      ],
      pendingQuestions: [
        { interactionId: "question_exact", status: "pending" },
      ],
    });
    expect(
      store
        .getSnapshot()
        .committedRows.some((row) => row.id === "tool:[\"run_1\",\"call_question\"]"),
    ).toBe(false);

    controller.accept({
      ...event("question/answered", {
        interactionId: "question_exact",
        answer: "Keep it",
        answeredAt: "2026-08-15T08:04:00Z",
      }),
      toolCallId: "call_question",
    });
    expect(store.getSnapshot()).toMatchObject({
      phase: "running",
      sessions: [
        { id: "session_1", phase: "running", workThreadState: "working" },
      ],
      pendingQuestions: [],
    });
    expect(store.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({
        id: "question:question_exact",
        kind: "question",
        status: "answered",
        answer: "Keep it",
      }),
    );

    controller.accept(
      toolEvent("tool/finished", "call_question", "ask_user", "SUCCEEDED"),
    );
    expect(
      store
        .getSnapshot()
        .committedRows.filter(
          (row) =>
            row.id === "question:question_exact" ||
            row.id === "tool:[\"run_1\",\"call_question\"]",
        ),
    ).toHaveLength(1);
  });

  test("folds adjacent read/search/list calls into one stable exploration row", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);

    controller.accept(toolEvent("tool/started", "call_read", "read_file"));
    controller.accept(
      toolEvent("tool/finished", "call_read", "read_file", "SUCCEEDED"),
    );
    controller.accept(
      toolEvent("tool/started", "call_batch_read", "read_files"),
    );
    controller.accept(
      toolEvent("tool/finished", "call_batch_read", "read_files", "SUCCEEDED"),
    );
    controller.accept(toolEvent("tool/started", "call_search", "search_files"));

    let groups = store
      .getSnapshot()
      .committedRows.filter((row) => row.kind === "work-group");
    expect(groups).toHaveLength(1);
    expect(groups[0]).toMatchObject({
      label: "",
      labelCopy: { key: "timeline.exploring" },
      status: "active",
      operations: [
        { id: "call_read", kind: "read", status: "success" },
        {
          id: "call_batch_read",
          kind: "read",
          labelCopy: { key: "timeline.tool.readFiles" },
          status: "success",
        },
        { id: "call_search", kind: "search", status: "active" },
      ],
    });

    controller.accept(
      toolEvent("tool/finished", "call_search", "search_files", "SUCCEEDED"),
    );
    groups = store
      .getSnapshot()
      .committedRows.filter((row) => row.kind === "work-group");
    expect(groups).toHaveLength(1);
    expect(groups[0]).toMatchObject({
      label: "",
      labelCopy: { key: "timeline.exploring" },
      status: "complete",
    });

    controller.accept(toolEvent("tool/started", "call_patch", "apply_patch"));
    controller.accept(toolEvent("tool/started", "call_list", "list_files"));
    groups = store
      .getSnapshot()
      .committedRows.filter((row) => row.kind === "work-group");
    expect(groups).toHaveLength(3);
    expect(groups.at(-1)).toMatchObject({
      label: "",
      labelCopy: { key: "timeline.exploring" },
      operations: [{ id: "call_list", kind: "list" }],
    });
  });

  test("projects exact Tool outcomes instead of a generic evidence-review label", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);

    controller.accept(
      toolEvent("tool/finished", "call_failed", "apply_patch", "FAILED"),
    );
    controller.accept(
      toolEvent("tool/finished", "call_unknown", "run_command", "UNKNOWN"),
    );

    const groups = store
      .getSnapshot()
      .committedRows.filter((row) => row.kind === "work-group");
    expect(groups).toHaveLength(2);
    expect(groups[0]).toMatchObject({
      operations: [
        { status: "failure", summaryCopy: { key: "timeline.status.failure" } },
      ],
    });
    expect(groups[1]).toMatchObject({
      operations: [
        { status: "unknown", summaryCopy: { key: "timeline.status.unknown" } },
      ],
    });
  });

  test("settles an uncertain command immediately instead of leaving the task and row running", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.accept(event("run/started", { state: "RUNNING" }));
    controller.accept(
      toolEvent("tool/started", "call_timeout", "run_command"),
    );

    controller.accept({
      ...event("operation/unknown", {
        toolName: "run_command",
        errorCode: "code.command-timeout-outcome-unknown",
      }),
      eventId: "event:operation/unknown:call_timeout",
      toolCallId: "call_timeout",
    });

    const snapshot = store.getSnapshot();
    expect(snapshot.phase).toBe("unknown");
    expect(snapshot.sessions[0]).toMatchObject({
      phase: "unknown",
      workThreadState: "needs-you",
    });
    expect(
      snapshot.committedRows.find((row) => row.id === "tool:[\"run_1\",\"call_timeout\"]"),
    ).toMatchObject({
      kind: "work-group",
      status: "complete",
      operations: [
        {
          id: "call_timeout",
          status: "unknown",
          summaryCopy: { key: "timeline.status.unknown" },
        },
      ],
    });
    expect(
      snapshot.committedRows.find((row) => row.id === "unknown:run_1"),
    ).toMatchObject({
      kind: "unknown",
      titleCopy: { key: "runtime.failure.commandTimeoutUnknown" },
      explanationCopy: { key: "runtime.failure.commandTimeoutUnknown.detail" },
      diagnosticCode: "code.command-timeout-outcome-unknown",
    });
  });

  test("settles active Tool copy when only the terminal Run frame survives", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.accept(event("run/started", { state: "RUNNING" }));
    controller.accept(
      toolEvent("tool/started", "call_timeout", "run_command"),
    );

    controller.accept(event("run/failed", {
      status: "UNKNOWN",
      runtimeTermination: "TOOL_OUTCOME_UNKNOWN",
      runtimeReasonCode: "code.command-timeout-outcome-unknown",
    }));

    expect(
      store.getSnapshot().committedRows.find((row) => row.id === "tool:[\"run_1\",\"call_timeout\"]"),
    ).toMatchObject({
      kind: "work-group",
      status: "complete",
      operations: [
        {
          id: "call_timeout",
          status: "unknown",
          summaryCopy: { key: "timeline.status.unknown" },
        },
      ],
    });
  });

  test("projects bounded command progress onto the active Tool occurrence only", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);

    controller.accept(toolEvent("tool/started", "call_command", "run_command"));
    expect(() => controller.accept(toolEvent("tool/progress", "call_command", "run_command", "", {
      progressKind: "command.output",
      phase: "running",
      elapsedMillis: "not-a-number",
      stdoutBytes: "12",
      stderrBytes: "4",
      stdoutTail: "unsafe",
      stderrTail: "",
      stdoutTruncated: "false",
      stderrTruncated: "false",
    }))).not.toThrow();
    controller.accept(toolEvent("tool/progress", "call_command", "run_command", "", {
      progressKind: "command.output",
      phase: "running",
      elapsedMillis: "1250",
      stdoutBytes: "12",
      stderrBytes: "4",
      stdoutTail: "tests running\n",
      stderrTail: "warn",
      stdoutTruncated: "false",
      stderrTruncated: "true",
    }));

    expect(store.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({
        id: "tool:[\"run_1\",\"call_command\"]",
        operations: [expect.objectContaining({
          id: "call_command",
          status: "active",
          progress: {
            phase: "running",
            elapsedMillis: 1250,
            stdoutBytes: 12,
            stderrBytes: 4,
            stdoutTail: "tests running\n",
            stderrTail: "warn",
            stdoutTruncated: false,
            stderrTruncated: true,
          },
        })],
      }),
    );

    controller.accept(toolEvent("tool/finished", "call_command", "run_command", "SUCCEEDED"));
    controller.accept(toolEvent("tool/progress", "call_command", "run_command", "", {
      progressKind: "command.output",
      phase: "running",
      elapsedMillis: "2000",
      stdoutBytes: "99",
      stderrBytes: "0",
      stdoutTail: "late",
      stderrTail: "",
      stdoutTruncated: "false",
      stderrTruncated: "false",
    }));
    const completed = store.getSnapshot().committedRows.find(
      (row) => row.id === "tool:[\"run_1\",\"call_command\"]" && row.kind === "work-group",
    );
    expect(completed).toMatchObject({
      status: "complete",
      operations: [{
        status: "success",
        progress: {
          elapsedMillis: 1250,
          stdoutTail: "tests running\n",
          stderrTail: "warn",
        },
      }],
    });
  });

  test("scopes streamed Tool inputs to a model Turn and reveals IDs only within that occurrence", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    for (const [turnId, callId, path] of [["turn-a", "call-a", "a.txt"], ["turn-b", "call-b", "b.txt"]] as const) {
      controller.accept({ ...event("assistant/tool-call-delta", {
        index: "0", callId: "", toolName: "read_file", argumentsDelta: '{"path":"', complete: "false",
      }), turnId });
      controller.accept({ ...event("assistant/tool-call-delta", {
        index: "0", callId, toolName: "read_file", argumentsDelta: `${path}"}`, complete: "true",
      }), turnId });
      controller.accept({ ...toolEvent("tool/started", callId!, "read_file"), turnId });
      controller.accept({ ...toolEvent("tool/finished", callId!, "read_file", "SUCCEEDED"), turnId });
    }
    const operations = store.getSnapshot().committedRows.flatMap((row) => row.kind === "work-group" ? row.operations : []);
    expect(operations.map((operation) => [operation.id, operation.primaryPath])).toEqual([["call-a", "a.txt"], ["call-b", "b.txt"]]);
  });

  test("restarts response-local placeholders when a physical attempt reuses the Turn", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.accept(event("assistant/start", {}));
    controller.accept(event("assistant/tool-call-delta", { index: "0", callId: "", toolName: "read_file", argumentsDelta: "abandoned", complete: "false" }));
    controller.accept(event("assistant/retracted", {}));
    controller.accept(event("assistant/start", {}));
    controller.accept(event("assistant/tool-call-delta", { index: "0", callId: "retry-call", toolName: "read_file", argumentsDelta: '{"path":"retry.txt"}', complete: "true" }));
    controller.accept(toolEvent("tool/started", "retry-call", "read_file"));
    const operations = store.getSnapshot().committedRows.flatMap((row) => row.kind === "work-group" ? row.operations : []);
    expect(operations).toContainEqual(expect.objectContaining({ id: "retry-call", primaryPath: "retry.txt" }));
  });

  test("projects existing Tool input deltas into user-visible command and file targets", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);

    controller.accept(
      event("assistant/tool-call-delta", {
        index: "0",
        callId: "call_command",
        toolName: "run_command",
        argumentsDelta: '{"argv":["./mvnw","-q","test"],"cwd":"product"}',
        complete: "true",
      }),
    );
    controller.accept(toolEvent("tool/started", "call_command", "run_command"));
    controller.accept(
      toolEvent("tool/finished", "call_command", "run_command", "SUCCEEDED"),
    );

    controller.accept(
      event("assistant/tool-call-delta", {
        index: "1",
        callId: "call_read",
        toolName: "read_file",
        argumentsDelta:
          '{"path":"src/OrderService.java","startLine":120,"maxLines":69}',
        complete: "true",
      }),
    );
    controller.accept(toolEvent("tool/started", "call_read", "read_file"));

    const rows = store
      .getSnapshot()
      .committedRows.filter((row) => row.kind === "work-group");
    expect(rows[0]).toMatchObject({
      operations: [
        {
          id: "call_command",
          labelCopy: { key: "timeline.tool.runTests" },
          primaryPath: "./mvnw -q test",
          smallFacts: ["product"],
          status: "success",
        },
      ],
    });
    expect(rows[1]).toMatchObject({
      operations: [
        {
          id: "call_read",
          primaryPath: "src/OrderService.java",
          summaryCopy: {
            key: "timeline.fact.lines",
            variables: { start: 120, end: 188 },
          },
        },
      ],
    });
  });

  test("does not recover Tool input from lifecycle-event attributes", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);

    controller.accept(
      toolEvent("tool/proposed", "call_read", "read_file", undefined, {
        argumentsJson:
          '{"path":"src/CheckoutService.java","startLine":41,"maxLines":20}',
      }),
    );
    controller.accept(toolEvent("tool/started", "call_read", "read_file"));
    controller.accept(
      toolEvent("tool/finished", "call_read", "read_file", "SUCCEEDED"),
    );

    const group = store
      .getSnapshot()
      .committedRows.find((row) => row.kind === "work-group");
    expect(group).toMatchObject({
      operations: [
        {
          id: "call_read",
          primaryPath: "",
          summaryCopy: { key: "timeline.operation.success" },
          status: "success",
        },
      ],
    });
    expect(JSON.stringify(store.getSnapshot())).not.toContain(
      "CheckoutService.java",
    );
  });

  test("projects write_file as one reviewable file change", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);

    controller.accept(
      event("assistant/tool-call-delta", {
        index: "0",
        callId: "call_write",
        toolName: "write_file",
        argumentsDelta: JSON.stringify({
          path: "game/app.js",
          expectedSha256: "absent",
          content: "const game = true;\n",
        }),
        complete: "true",
      }),
    );
    controller.accept(toolEvent("tool/proposed", "call_write", "write_file"));
    controller.accept(toolEvent("tool/started", "call_write", "write_file"));
    controller.accept(
      toolEvent("tool/finished", "call_write", "write_file", "SUCCEEDED"),
    );

    const group = store
      .getSnapshot()
      .committedRows.find((row) => row.kind === "work-group");
    expect(group).toMatchObject({
      operations: [
        {
          id: "call_write",
          labelCopy: { key: "timeline.tool.writeFile" },
          primaryPath: "game/app.js",
          summaryCopy: {
            key: "approval.summary.fileCount",
            variables: { count: 1 },
          },
          status: "success",
        },
      ],
    });
  });

  test("projects validated Java delivery evidence into Verify and Output", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    const terminal = event("run/completed", {
      status: "COMPLETED",
      reasonCode: "code.completed",
      explanation:
        "The current change is bound to complete validation evidence",
      runtimeTermination: "COMPLETED",
      eventProjectionComplete: true,
      changeCount: 1,
      changeEvidenceTruncated: false,
      verification: {
        required: true,
        relation: "CURRENT",
        kind: "MAVEN",
        commandDigest: "a".repeat(64),
        workspaceDigest: "b".repeat(64),
        currentWorkspaceDigest: "b".repeat(64),
        scopeComplete: true,
        evidenceComplete: true,
        admitted: true,
        attempts: [
          {
            toolCallId: "check-1",
            command: "./mvnw -q test",
            commandTruncated: false,
            outcome: "PASSED",
            exitCodeKnown: true,
            exitCode: 0,
            durationMillis: 4_820,
            kind: "MAVEN",
            commandDigest: "a".repeat(64),
            reasonCode: "RECOGNIZED_VALIDATION_COMMAND",
            explanation: "Maven test lifecycle completed",
            artifactUris: [`artifact://${"c".repeat(32)}`],
          },
        ],
      },
      execution: {
        workspaceAuthority: "WORKSPACE_WRITE",
        commandOccurrences: [
          {
            mechanism: "HOST_PROCESS",
            boundary: "UNCONFINED",
          },
        ],
        complete: true,
      },
      artifacts: [
        {
          uri: `artifact://${"c".repeat(32)}`,
          stream: "stdout",
          toolCallId: "check-1",
          digest: "d".repeat(64),
          sizeBytes: 128,
          truncated: false,
        },
      ],
      approvalReceipts: [],
    });
    const delivery = parseTerminalDeliveryEvidence(terminal);
    expect(delivery).toBeDefined();
    controller.accept(terminal, delivery);

    const snapshot = store.getSnapshot();
    expect(snapshot.verification).toMatchObject({
      status: "passed",
      required: true,
      relation: "CURRENT",
      kind: "MAVEN",
      scopeComplete: true,
      evidenceComplete: true,
      attempts: [
        {
          toolCallId: "check-1",
          command: "./mvnw -q test",
          outcome: "passed",
          exitCode: 0,
          durationMillis: 4_820,
          artifacts: [{ uri: `artifact://${"c".repeat(32)}` }],
        },
      ],
    });
    expect(snapshot.usage).toEqual({
      runId: "run_1",
      inputTokens: "1200",
      cacheReadInputTokens: "0",
      cacheWriteInputTokens: "0",
      outputTokens: "340",
      reasoningOutputTokens: "0",
      cost: "0",
      estimatedCost: "0",
      estimatedCostCurrency: "",
      estimatedCostComplete: false,
      pricingCatalogRevision: "",
      pricingSource: "",
      pricingRateBand: "",
      pricingRatedAt: "",
      contextWindowTokens: "0",
      contextWindowMode: "UNKNOWN",
      promptCacheMode: "UNKNOWN",
      inputTokensReported: true,
      cacheReadInputTokensReported: false,
      cacheWriteInputTokensReported: false,
      outputTokensReported: true,
      reasoningOutputTokensReported: false,
      latestCallSettled: false,
      latestCallTerminationKind: "UNOBSERVED",
      latestCallFailureCode: "",
      latestCallEmittedEvent: false,
      latestCallProviderResponseObserved: false,
      latestCallCancellationRequested: false,
      latestInputTokens: "0",
      latestCacheReadInputTokens: "0",
      latestCacheWriteInputTokens: "0",
      latestOutputTokens: "0",
      latestReasoningOutputTokens: "0",
      latestInputTokensReported: false,
      latestCacheReadInputTokensReported: false,
      latestCacheWriteInputTokensReported: false,
      latestOutputTokensReported: false,
      latestReasoningOutputTokensReported: false,
      costReported: false,
      complete: false,
      providerCalls: 0,
      unsettledProviderCalls: 0,
      providerRetryAttempts: 0,
      providerRetryScheduledAttempts: 0,
      providerRetryBackoffMillis: "0",
      providerRetryFailureCodes: [],
      requestTransitions: 0,
      appendOnlyRequestTransitions: 0,
      requestShapeChanges: 0,
      requestShapeChangeReasons: [],
      providerCallEvidenceLimit: 0,
      providerCallEvidenceOmitted: 0,
      providerCallEvidenceComplete: true,
      providerCallEvidence: [],
      auxiliaryProviderUsage: [],
    });
    expect(snapshot.verification.artifacts).toEqual([
      expect.objectContaining({
        uri: `artifact://${"c".repeat(32)}`,
        stream: "stdout",
        toolCallId: "check-1",
        digest: "d".repeat(64),
      }),
    ]);
    expect(snapshot.runArtifacts).toEqual({
      runId: "run_1",
      artifacts: [expect.objectContaining({
        uri: `artifact://${"c".repeat(32)}`,
        stream: "stdout",
        toolCallId: "check-1",
        digest: "d".repeat(64),
      })],
    });
    expect(snapshot.committedRows.at(-1)).toMatchObject({
      kind: "verification",
      status: "passed",
      label: "",
    });
    expect(snapshot.sessions[0]).toMatchObject({
      taskOutcome: "changes-ready",
      workThreadState: "ready-for-review",
    });

    const terminalData = terminal.data as Record<string, unknown>;
    const terminalVerification = terminalData.verification as Record<
      string,
      unknown
    >;
    const terminalAttempts = terminalVerification.attempts as Array<
      Record<string, unknown>
    >;
    const failedTerminal = {
      ...terminal,
      eventId: "event:run/completed:failed-verification",
      data: {
        ...terminal.data,
        verification: {
          ...terminalVerification,
          attempts: [
            {
              ...terminalAttempts[0],
              outcome: "FAILED",
              exitCode: 1,
            },
          ],
        },
      },
    } as AppEvent;
    const failedStore = new ProjectionStore(createEmptyProjectionSnapshot());
    const failedController = new AppProjectionController(failedStore);
    failedController.sessions([session("session_1")]);
    const failedDelivery = parseTerminalDeliveryEvidence(failedTerminal);
    failedController.accept(failedTerminal, failedDelivery);
    expect(failedStore.getSnapshot().sessions[0]).toMatchObject({
      taskOutcome: "changes-verification-failed",
      workThreadState: "needs-you",
    });
  });

  test("retains failed command artifacts without misclassifying them as verification evidence", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.accept(toolEvent("tool/started", "command-failed", "run_command"));
    controller.accept(toolEvent("tool/finished", "command-failed", "run_command", "FAILED"));
    const seed = noChangeCheckTerminalData("PASSED");
    const terminal = event("run/failed", {
      ...seed,
      status: "FAILED",
      reasonCode: "code.runtime-failed",
      explanation: "The command failed before the task could complete",
      runtimeTermination: "FAILED",
      verification: {
        ...seed.verification,
        attempts: [],
      },
      execution: {
        ...seed.execution,
        commandOccurrences: [{
          mechanism: "HOST_PROCESS",
          boundary: "UNCONFINED",
        }],
      },
      artifacts: [{
        uri: `artifact://${"f".repeat(32)}`,
        stream: "stdout",
        toolCallId: "command-failed",
        digest: "e".repeat(64),
        sizeBytes: 512,
        truncated: false,
      }],
    });

    controller.accept(terminal, parseTerminalDeliveryEvidence(terminal));

    expect(store.getSnapshot().verification).toMatchObject({
      status: "idle",
      artifacts: [],
    });
    expect(store.getSnapshot().runArtifacts).toEqual({
      runId: "run_1",
      artifacts: [expect.objectContaining({
        uri: `artifact://${"f".repeat(32)}`,
        stream: "stdout",
        toolCallId: "command-failed",
        bytes: 512,
      })],
    });
    expect(store.getSnapshot().committedRows.find((row) => row.id === "tool:[\"run_1\",\"command-failed\"]"))
      .toMatchObject({
        kind: "work-group",
        operations: [{
          id: "command-failed",
          artifactRefs: [expect.objectContaining({
            uri: `artifact://${"f".repeat(32)}`,
            toolCallId: "command-failed",
          })],
        }],
      });

    controller.sessionRunEvidence("session_1", [{
      sessionVersion: 2,
      runId: "run_older",
      occurredAt: "2026-08-14T08:00:00Z",
      terminalType: "FAILED",
      data: {
        ...terminal.data,
        artifacts: [{
          uri: `artifact://${"1".repeat(32)}`,
          stream: "stderr",
          toolCallId: "command-older",
          digest: "2".repeat(64),
          sizeBytes: 32,
          truncated: false,
        }],
      },
    }], false, true);
    expect(store.getSnapshot().runArtifacts.runId).toBe("run_1");
    expect(store.getSnapshot().runArtifacts.artifacts[0]?.uri)
      .toBe(`artifact://${"f".repeat(32)}`);

    controller.accept({
      ...event("run/started", { messageId: "message_2" }),
      eventId: "event:run/started:run_2",
      runId: "run_2",
    });
    expect(store.getSnapshot().runArtifacts).toEqual({
      runId: "run_2",
      artifacts: [],
    });
    expect(store.getSnapshot().committedRows.find((row) => row.id === "tool:[\"run_1\",\"command-failed\"]"))
      .toMatchObject({
        kind: "work-group",
        operations: [{
          id: "command-failed",
          artifactRefs: [expect.objectContaining({
            uri: `artifact://${"f".repeat(32)}`,
          })],
        }],
      });
  });

  test("restores exact historical command artifacts and keeps them after a later Run starts", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.selectSession("session_1");
    const base = {
      content: "",
      contentTruncated: false,
      unsafeCharactersReplaced: false,
      promptReferences: [],
      promptAttachments: [],
      structuredInputTruncated: false,
      toolCallsTruncated: false,
      toolName: "",
      toolOutcome: "",
      toolErrorCode: "",
    } as const;
    controller.sessionTranscript("session_1", [{
      ...base,
      sequence: 1,
      runId: "run_historical",
      messageId: "historical-command-intent",
      role: "ASSISTANT",
      toolCalls: [{
        toolCallId: "historical-command",
        toolName: "run_command",
        argumentsJson: '{"argv":["bun","test"]}',
        argumentsTruncated: false,
      }],
      inResponseTo: "",
      createdAt: "2026-08-14T08:00:00Z",
    }, {
      ...base,
      sequence: 2,
      runId: "run_historical",
      messageId: "historical-command-result",
      role: "TOOL",
      toolCalls: [],
      inResponseTo: "historical-command",
      toolName: "run_command",
      toolOutcome: "FAILED",
      createdAt: "2026-08-14T08:00:01Z",
    }], false);
    const seed = noChangeCheckTerminalData("PASSED");
    controller.sessionRunEvidence("session_1", [{
      sessionVersion: 2,
      runId: "run_historical",
      occurredAt: "2026-08-14T08:00:02Z",
      terminalType: "FAILED",
      data: {
        ...seed,
        status: "FAILED",
        reasonCode: "code.runtime-failed",
        explanation: "The command failed before the task could complete",
        runtimeTermination: "FAILED",
        verification: { ...seed.verification, attempts: [] },
        usage: usageEvidence(),
        artifacts: [{
          uri: `artifact://${"1".repeat(32)}`,
          stream: "stderr",
          toolCallId: "historical-command",
          digest: "2".repeat(64),
          sizeBytes: 32,
          truncated: false,
        }],
      },
    }], false);

    expect(store.getSnapshot().committedRows.find((row) =>
      row.kind === "work-group" && row.runId === "run_historical"))
      .toMatchObject({
        operations: [{
          id: "historical-command",
          artifactRefs: [expect.objectContaining({
            uri: `artifact://${"1".repeat(32)}`,
            toolCallId: "historical-command",
          })],
        }],
      });

    controller.accept({
      ...event("run/started", { messageId: "message_next" }),
      eventId: "event:run/started:run_next",
      runId: "run_next",
    });
    expect(store.getSnapshot().committedRows.find((row) =>
      row.kind === "work-group" && row.runId === "run_historical"))
      .toMatchObject({
        operations: [{
          id: "historical-command",
          artifactRefs: [expect.objectContaining({
            uri: `artifact://${"1".repeat(32)}`,
          })],
        }],
      });
  });

  test("restores Product Provider usage details from terminal run evidence", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    const terminal = event("run/completed", {
      status: "ANSWERED",
      reasonCode: "code.answered",
      explanation: "The task was answered without workspace changes",
      runtimeTermination: "COMPLETED",
      eventProjectionComplete: true,
      changeCount: 0,
      changeEvidenceTruncated: false,
      verification: {
        required: false,
        relation: "NONE",
        kind: "NONE",
        commandDigest: "",
        workspaceDigest: "",
        currentWorkspaceDigest: "",
        scopeComplete: true,
        evidenceComplete: true,
        admitted: false,
        attempts: [],
      },
      execution: {
        workspaceAuthority: "WORKSPACE_WRITE",
        commandOccurrences: [
          {
            mechanism: "HOST_PROCESS",
            boundary: "UNCONFINED",
          },
        ],
        complete: true,
      },
      usage: {
        ...usageEvidence(),
        inputTokens: "7200",
        outputTokens: "900",
        cacheReadInputTokens: "5000",
        cacheWriteInputTokens: "0",
        reasoningOutputTokens: "300",
        estimatedCost: "0.00355308",
        estimatedCostCurrency: "USD",
        estimatedCostComplete: true,
        estimatedPricingCatalogRevision: "deepseek-official-usd-2026-04-24",
        estimatedPricingSource:
          "https://api-docs.deepseek.com/quick_start/pricing/",
        cacheReadInputTokensReported: true,
        cacheWriteInputTokensReported: false,
        reasoningOutputTokensReported: true,
        latestCallSettled: true,
        latestInputTokens: "3200",
        latestCacheReadInputTokens: "2600",
        latestCacheWriteInputTokens: "0",
        latestOutputTokens: "410",
        latestReasoningOutputTokens: "180",
        latestInputTokensReported: true,
        latestCacheReadInputTokensReported: true,
        latestCacheWriteInputTokensReported: false,
        latestOutputTokensReported: true,
        latestReasoningOutputTokensReported: true,
        providerCalls: 3,
        settledProviderCalls: 3,
        unsettledProviderCalls: 0,
        providerNormalizationFailures: 0,
        providerRetryAttempts: 1,
        providerRetryScheduledAttempts: 1,
        providerRetryBackoffMillis: "500",
        providerRetryFailureCodes: ["DEEPSEEK_HTTP_429"],
        contextWindowTokens: "1000000",
        contextWindowMode: "SHARED",
        promptCacheMode: "AUTOMATIC_PREFIX",
        requestTransitions: 2,
        appendOnlyRequestTransitions: 2,
        requestShapeChanges: 0,
        requestShapeChangeReasons: [],
        providerCallEvidenceLimit: 128,
        providerCallEvidenceOmitted: 3,
        providerCallEvidenceComplete: false,
        providerCallEvidence: [],
        firstEventP95Millis: 710,
        completionP95Millis: 2_450,
      },
      artifacts: [],
      approvalReceipts: [],
    });

    controller.accept(terminal, parseTerminalDeliveryEvidence(terminal));

    expect(store.getSnapshot().usage).toMatchObject({
      cacheReadInputTokens: "5000",
      reasoningOutputTokens: "300",
      cacheReadInputTokensReported: true,
      reasoningOutputTokensReported: true,
      estimatedCost: "0.00355308",
      estimatedCostCurrency: "USD",
      estimatedCostComplete: true,
      pricingCatalogRevision: "deepseek-official-usd-2026-04-24",
      pricingSource: "https://api-docs.deepseek.com/quick_start/pricing/",
      providerCalls: 3,
      unsettledProviderCalls: 0,
      providerRetryAttempts: 1,
      providerRetryScheduledAttempts: 1,
      providerRetryBackoffMillis: "500",
      providerRetryFailureCodes: ["DEEPSEEK_HTTP_429"],
      firstEventP95Millis: 710,
      completionP95Millis: 2_450,
    });
    expect(store.getSnapshot().verification.status).toBe("idle");
  });

  test.each([
    ["PASSED", "passed"],
    ["FAILED", "failed"],
    ["NOT_ACCEPTED", "unverified"],
    ["UNKNOWN", "partial"],
  ] as const)("retains a no-change %s check as %s", (outcome, expectedStatus) => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    const terminal = event("run/completed", noChangeCheckTerminalData(outcome));

    controller.accept(terminal, parseTerminalDeliveryEvidence(terminal));

    expect(store.getSnapshot().verification).toMatchObject({
      status: expectedStatus,
      required: false,
      relation: "NONE",
      attempts: [expect.objectContaining({
        toolCallId: "check-no-change",
        outcome: outcome === "PASSED"
          ? "passed"
          : outcome === "FAILED"
            ? "failed"
            : outcome === "UNKNOWN"
              ? "unknown"
              : "not-accepted",
      })],
    });
    expect(store.getSnapshot().committedRows).toContainEqual(expect.objectContaining({
      kind: "verification",
      status: expectedStatus,
      deliveryRequired: false,
    }));
  });

  test("retains settled checks when the task later fails, including cold restoration", () => {
    const data = {
      ...noChangeCheckTerminalData("FAILED"),
      status: "FAILED",
      reasonCode: "code.runtime-incomplete",
      explanation: "The model stopped after the check failed",
      runtimeTermination: "MODEL_FAILURE",
      usage: usageEvidence(),
    };
    const liveStore = new ProjectionStore(createEmptyProjectionSnapshot());
    const liveController = new AppProjectionController(liveStore);
    liveController.sessions([session("session_1")]);
    const terminal = event("run/failed", data);

    liveController.accept(terminal, parseTerminalDeliveryEvidence(terminal));

    expect(liveStore.getSnapshot().verification).toMatchObject({
      status: "failed",
      required: false,
      attempts: [expect.objectContaining({
        toolCallId: "check-no-change",
        outcome: "failed",
      })],
    });
    expect(liveStore.getSnapshot().committedRows).toContainEqual(expect.objectContaining({
      kind: "verification",
      runId: "run_1",
      status: "failed",
    }));

    const restoredStore = new ProjectionStore(createEmptyProjectionSnapshot());
    const restoredController = new AppProjectionController(restoredStore);
    restoredController.sessions([session("session_1", "INCOMPLETE")]);
    restoredController.selectSession("session_1");
    restoredController.sessionRunEvidence("session_1", [{
      sessionVersion: 2,
      runId: "run_1",
      occurredAt: "2026-08-15T08:03:00Z",
      terminalType: "FAILED",
      data,
    }], false);

    expect(restoredStore.getSnapshot().verification).toMatchObject({
      status: "failed",
      required: false,
      attempts: [expect.objectContaining({
        toolCallId: "check-no-change",
        outcome: "failed",
      })],
    });
  });

  test("restores an unknown Provider operation from a partial delivery", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1", "INCOMPLETE")]);
    controller.selectSession("session_1");

    controller.sessionRunEvidence("session_1", [{
      sessionVersion: 7,
      runId: "run_partial_unknown",
      occurredAt: "2026-08-15T08:03:00Z",
      terminalType: "FAILED",
      data: partialProviderUnknownTerminalData(),
    }], false);

    expect(store.getSnapshot().sessions[0]).toMatchObject({
      taskOutcome: "incomplete",
      workThreadState: "needs-you",
    });
    expect(store.getSnapshot().usage).toMatchObject({
      runId: "run_partial_unknown",
      latestCallTerminationKind: "MODEL_OUTCOME_UNKNOWN",
      unsettledProviderCalls: 1,
    });
    expect(
      store.getSnapshot().committedRows.find((row) => row.kind === "unknown"),
    ).toMatchObject({
      id: "unknown:run_partial_unknown",
      reasonCode: "code.operation-outcome-unknown",
      diagnosticCode: "OPENAI_INVALID_RESPONSE",
    });
  });

  test("keeps a retracted final draft visible when a partial delivery ends with an unknown Provider call", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1", "INCOMPLETE")]);
    controller.accept(event("assistant/delta", { text: "The verified files are ready." }));
    controller.accept(event("assistant/end", {}));
    controller.accept({
      ...event("assistant/retracted", { reasonCode: "code.verification-before-final" }),
      turnId: "turn_1",
    });
    const terminal = event("run/failed", partialProviderUnknownTerminalData());

    controller.accept(terminal, parseTerminalDeliveryEvidence(terminal));

    expect(store.getSnapshot().committedRows).toEqual(expect.arrayContaining([
      expect.objectContaining({
        id: "assistant:unverified-draft:run_1",
        phase: "commentary",
        markdown: "The verified files are ready.",
      }),
      expect.objectContaining({
        id: "unknown:run_1",
        reasonCode: "code.operation-outcome-unknown",
      }),
    ]));
  });

  test("does not mislabel complete but unadmitted verification evidence as failed", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    const terminal = event("run/completed", {
      status: "PARTIAL",
      reasonCode: "code.verification-required",
      explanation:
        "The workspace changed but no admitted verification covers it",
      runtimeTermination: "COMPLETED",
      eventProjectionComplete: true,
      changeCount: 1,
      changeEvidenceTruncated: false,
      verification: {
        required: true,
        relation: "NONE",
        kind: "NONE",
        commandDigest: "",
        workspaceDigest: "",
        currentWorkspaceDigest: "b".repeat(64),
        scopeComplete: true,
        evidenceComplete: true,
        admitted: false,
        attempts: [],
      },
      execution: {
        workspaceAuthority: "WORKSPACE_WRITE",
        commandOccurrences: [
          {
            mechanism: "HOST_PROCESS",
            boundary: "UNCONFINED",
          },
        ],
        complete: true,
      },
      artifacts: [],
      approvalReceipts: [],
    });
    const delivery = parseTerminalDeliveryEvidence(terminal);
    expect(delivery).toBeDefined();
    controller.accept(terminal, delivery);

    expect(store.getSnapshot().verification).toMatchObject({
      status: "unverified",
      required: true,
      relation: "NONE",
      kind: "NONE",
      evidenceComplete: true,
    });
    expect(
      store
        .getSnapshot()
        .committedRows.find((row) => row.kind === "verification"),
    ).toMatchObject({
      kind: "verification",
      status: "unverified",
      reasonCode: "code.verification-required",
    });
    expect(
      store
        .getSnapshot()
        .committedRows.some((row) => row.id === "run-failed:run_1"),
    ).toBe(false);
  });

  test("ties interrupted workspace facts to the accepted terminal run, including cold hydration", () => {
    const original = noChangeCheckTerminalData("PASSED");
    const common = {
      ...original,
      status: "UNKNOWN", reasonCode: "code.operation-outcome-unknown", runtimeTermination: "MODEL_OUTCOME_UNKNOWN",
      explanation: "Unrelated host wording", runtimeReason: "arbitrary provider text",
      verification: { ...original.verification, relation: "NONE", required: false, admitted: false, attempts: [] },
      execution: { workspaceAuthority: "WORKSPACE_WRITE", commandOccurrences: [], complete: true },
    };
    const workspace = "runtime.failure.workspace.unchanged";
    const truncated = "runtime.failure.workspace.incomplete";
    const noCommands = "runtime.failure.command.none";
    const incompleteCommands = "runtime.failure.command.incomplete";
    const cases: ReadonlyArray<[AppEvent["data"], string[]]> = [
      [common, [workspace, noCommands]],
      [{ ...common, changeEvidenceTruncated: true, verification: { ...common.verification, evidenceComplete: false } }, [truncated, noCommands]],
      [{ ...common, execution: { ...common.execution, complete: false }, verification: { ...common.verification, evidenceComplete: false } }, [workspace, incompleteCommands]],
      [{ ...common, runtimeTermination: "TOOL_OUTCOME_UNKNOWN" }, []],
      [{ ...common, verification: { ...common.verification, relation: "UNKNOWN" } }, []],
      [{ ...common, verification: { ...common.verification, evidenceComplete: false } }, []],
      [{ ...common, changeCount: 1 }, []],
      [{ ...common, eventProjectionComplete: false }, []],
      [{ ...common, execution: { ...common.execution, commandOccurrences: [{ mechanism: "HOST_PROCESS" }] } }, []],
      [{ ...common, execution: { ...common.execution, commandOccurrences: [{ mechanism: "HOST_PROCESS", settlement: { stage: "UNKNOWN_AFTER_DISPATCH" } }] } }, []],
      [{ ...common, execution: { ...common.execution, commandOccurrences: [{ mechanism: "HOST_PROCESS", settlement: { stage: "SETTLED" } }] } }, [workspace]],
    ];
    for (const [data, expected] of cases) {
      const terminal = event("run/failed", data);
      for (const cold of [false, true]) {
        const store = new ProjectionStore(createEmptyProjectionSnapshot());
        const controller = new AppProjectionController(store);
        controller.sessions([session(terminal.sessionId)]);
        if (cold) {
          controller.selectSession(terminal.sessionId);
          controller.sessionRunEvidence(terminal.sessionId, [{ sessionVersion: 2, runId: terminal.runId,
            occurredAt: terminal.occurredAt, terminalType: "FAILED", data: terminal.data }], false);
        } else {
          controller.accept(terminal, parseTerminalDeliveryEvidence(terminal));
        }
        const row = store.getSnapshot().committedRows.find((row) => row.kind === "unknown");
        expect(row?.deliveryFactCopies?.map((fact) => fact.key) ?? []).toEqual(expected);
        expect(row?.authoritativeExplanation).toBe(common.explanation);
      }
    }
  });

  test("preserves the exact provider diagnostic behind a localized UNKNOWN outcome", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([
      session("session_1", "INCOMPLETE", "RECOVERY_REQUIRED"),
    ]);
    controller.accept(event("assistant/delta", { text: "Implemented the requested game." }));
    controller.accept(event("assistant/end", {}));
    controller.accept({
      ...event("assistant/retracted", {
        reasonCode: "code.verification-before-final",
      }),
      turnId: "turn_1",
    });
    controller.accept(
      event("operation/unknown", {
        errorCode: "DEEPSEEK_INVALID_STREAM_RESPONSE",
      }),
    );
    const terminal = event("run/failed", {
      status: "UNKNOWN",
      reasonCode: "code.operation-outcome-unknown",
      explanation:
        "At least one external operation or recovery outcome is unresolved",
      runtimeTermination: "MODEL_OUTCOME_UNKNOWN",
      runtimeReasonCode: "DEEPSEEK_INVALID_STREAM_RESPONSE",
      runtimeReason: "DeepSeek stream ended before a valid terminal response",
      eventProjectionComplete: true,
      changeCount: 0,
      changeEvidenceTruncated: false,
      verification: {
        required: false,
        relation: "NONE",
        kind: "NONE",
        commandDigest: "",
        workspaceDigest: "",
        currentWorkspaceDigest: "b".repeat(64),
        scopeComplete: true,
        evidenceComplete: true,
        admitted: false,
        attempts: [],
      },
      execution: {
        workspaceAuthority: "WORKSPACE_WRITE",
        commandOccurrences: [
          {
            mechanism: "HOST_PROCESS",
            boundary: "UNCONFINED",
          },
        ],
        complete: true,
      },
      artifacts: [],
      approvalReceipts: [],
    });
    const delivery = parseTerminalDeliveryEvidence(terminal);
    expect(delivery).toBeDefined();
    controller.accept(terminal, delivery);

    expect(
      store.getSnapshot().committedRows.find((row) => row.kind === "unknown"),
    ).toMatchObject({
      reasonCode: "code.operation-outcome-unknown",
      titleCopy: { key: "runtime.failure.modelOutcomeUnknown" },
      explanationCopy: { key: "runtime.failure.modelOutcomeUnknown.detail" },
      diagnosticCode: "DEEPSEEK_INVALID_STREAM_RESPONSE",
      diagnostic: "DeepSeek stream ended before a valid terminal response",
      reconcileAvailable: false,
    });
    expect(
      store
        .getSnapshot()
        .committedRows.filter((row) => row.kind === "recovery"),
    ).toEqual([
      expect.objectContaining({
        id: "recovery-required:session_1",
        prepareAvailable: true,
      }),
    ]);
    expect(store.getSnapshot().committedRows).toEqual(expect.arrayContaining([
      expect.objectContaining({
        id: "assistant:unverified-draft:run_1",
        phase: "commentary",
        markdown: "Implemented the requested game.",
      }),
    ]));
  });

  test("moves an exact accepted input into the conversation only after Session consumption", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);

    controller.accept(
      event("run/input-queued", {
        messageId: "msg_follow_up_1",
        placement: "FOLLOW_UP",
        preview: "完成后再运行完整验证",
        truncated: "false",
      }),
    );

    expect(store.getSnapshot().pendingInputs).toEqual([
      expect.objectContaining({
        id: "msg_follow_up_1",
        placement: "follow-up",
        preview: "完成后再运行完整验证",
      }),
    ]);
    expect(store.getSnapshot().committedRows).toEqual([]);

    controller.accept({
      ...event("run/input-consumed", {
        messageId: "msg_follow_up_1",
        placement: "FOLLOW_UP",
        preview: "完成后再运行完整验证",
        truncated: "false",
      }),
      eventId: "event:run/input-consumed:msg_follow_up_1",
      sequence: 2,
    });

    expect(store.getSnapshot().pendingInputs).toEqual([]);
    expect(store.getSnapshot().committedRows).toEqual([
      expect.objectContaining({
        id: "prompt:msg_follow_up_1",
        kind: "user-prompt",
        text: "完成后再运行完整验证",
      }),
    ]);
  });

  test("restores paused and not-applied inputs from the Harness snapshot", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1")]);
    controller.selectSession("session_1");

    controller.sessionInputs("session_1", [
      {
        inputId: "msg_paused",
        targetRunId: "run_stopped",
        placement: "FOLLOW_UP",
        status: "PAUSED",
        revision: 4,
        preview: "Run the broader verification",
        previewTruncated: false,
        unsafeCharactersReplaced: false,
        createdAt: "2026-08-17T00:00:00Z",
        updatedAt: "2026-08-17T00:01:00Z",
      },
      {
        inputId: "msg_not_applied",
        targetRunId: "run_stopped",
        placement: "STEERING",
        status: "NOT_APPLIED",
        revision: 2,
        preview: "Do not change the public API",
        previewTruncated: false,
        unsafeCharactersReplaced: false,
        createdAt: "2026-08-17T00:00:30Z",
        updatedAt: "2026-08-17T00:01:00Z",
      },
    ]);

    controller.sessionTranscript("session_1", [], false);
    controller.sessionRunEvidence("session_1", [{
      sessionVersion: 1,
      runId: "run_stopped",
      occurredAt: "2026-08-17T00:00:45Z",
      terminalType: "FAILED",
      data: {
        ...noChangeCheckTerminalData("PASSED"),
        status: "CANCELLED",
        reasonCode: "run.cancelled",
        runtimeTermination: "CANCELLED",
        usage: usageEvidence(),
      },
    }], false);

    expect(store.getSnapshot().pendingInputs).toEqual([
      expect.objectContaining({
        id: "msg_paused",
        status: "paused",
        revision: 4,
      }),
      expect.objectContaining({
        id: "msg_not_applied",
        status: "not-applied",
        revision: 2,
      }),
    ]);
  });

  test("rejects an accepted input receipt addressed to another Session", () => {
    const store = new ProjectionStore(createEmptyProjectionSnapshot());
    const controller = new AppProjectionController(store);
    controller.sessions([session("session_1"), session("session_2")]);
    controller.selectSession("session_1");

    controller.acceptedSessionInput(
      "session_2",
      "run_2",
      "input_2",
      "follow-up",
      "continue task two",
    );

    expect(store.getSnapshot().pendingInputs).toEqual([]);
  });
});

function event(type: string, data: AppEvent["data"]): AppEvent {
  const terminal = type === "run/completed" || type === "run/failed";
  return {
    schemaVersion: 1,
    eventId: `event:${type}`,
    sessionId: "session_1",
    runId: "run_1",
    turnId:
      type === "assistant/delta" || type === "assistant/end" ? "turn_1" : "",
    toolCallId: "",
    sequence: 1,
    occurredAt: "2026-08-15T08:03:00Z",
    type,
    authoritative: true,
    data: terminal
      ? {
          usage: usageEvidence(),
          ...data,
        }
      : data,
  };
}

function usageEvidence() {
  return {
    inputTokens: "1200",
    outputTokens: "340",
    cost: "0",
    inputTokensReported: true,
    outputTokensReported: true,
    costReported: false,
    complete: false,
  } as const;
}

function noChangeCheckTerminalData(
  outcome: "PASSED" | "FAILED" | "UNKNOWN" | "NOT_ACCEPTED",
) {
  return {
    status: "ANSWERED",
    reasonCode: "code.answered",
    explanation: "The task completed without workspace changes",
    runtimeTermination: "COMPLETED",
    eventProjectionComplete: true,
    changeCount: 0,
    changeEvidenceTruncated: false,
    verification: {
      required: false,
      relation: "NONE",
      kind: "NONE",
      commandDigest: "",
      workspaceDigest: "",
      currentWorkspaceDigest: "c".repeat(64),
      scopeComplete: true,
      evidenceComplete: true,
      admitted: false,
      attempts: [{
        toolCallId: "check-no-change",
        command: "mvn test",
        commandTruncated: false,
        outcome,
        exitCodeKnown: outcome !== "UNKNOWN",
        exitCode: outcome === "FAILED" ? 1 : 0,
        durationMillis: 250,
        kind: "MAVEN",
        commandDigest: "a".repeat(64),
        reasonCode: outcome === "NOT_ACCEPTED"
          ? "VALIDATION_PARTIAL_TEST_SELECTION"
          : outcome === "PASSED"
            ? "VERIFICATION_ACCEPTED"
            : "RECOGNIZED_VALIDATION_COMMAND",
        explanation: "Maven test lifecycle result",
        artifactUris: [],
      }],
    },
    execution: {
      workspaceAuthority: "WORKSPACE_WRITE",
      commandOccurrences: [],
      complete: true,
    },
    artifacts: [],
    approvalReceipts: [],
  };
}

function partialProviderUnknownTerminalData() {
  return {
    status: "PARTIAL",
    reasonCode: "code.runtime-incomplete-with-changes",
    explanation: "Known workspace changes were preserved after the Provider outcome became unknown",
    runtimeTermination: "MODEL_OUTCOME_UNKNOWN",
    eventProjectionComplete: true,
    changeCount: 1,
    changeEvidenceTruncated: false,
    verification: {
      required: true,
      relation: "CURRENT",
      kind: "COMMAND",
      commandDigest: "a".repeat(64),
      workspaceDigest: "b".repeat(64),
      currentWorkspaceDigest: "b".repeat(64),
      scopeComplete: true,
      evidenceComplete: true,
      admitted: true,
      attempts: [],
    },
    execution: {
      workspaceAuthority: "WORKSPACE_WRITE",
      commandOccurrences: [],
      complete: true,
    },
    usage: {
      inputTokens: "489408",
      cacheReadInputTokens: "379904",
      cacheWriteInputTokens: "0",
      outputTokens: "5726",
      reasoningOutputTokens: "1124",
      cost: "0",
      inputTokensReported: false,
      cacheReadInputTokensReported: true,
      cacheWriteInputTokensReported: false,
      outputTokensReported: false,
      reasoningOutputTokensReported: true,
      costReported: false,
      complete: false,
      latestCallSettled: false,
      latestInputTokens: "0",
      latestCacheReadInputTokens: "0",
      latestCacheWriteInputTokens: "0",
      latestOutputTokens: "0",
      latestReasoningOutputTokens: "0",
      latestInputTokensReported: false,
      latestCacheReadInputTokensReported: false,
      latestCacheWriteInputTokensReported: false,
      latestOutputTokensReported: false,
      latestReasoningOutputTokensReported: false,
      latestCallTerminationKind: "MODEL_OUTCOME_UNKNOWN",
      latestCallFailureCode: "OPENAI_INVALID_RESPONSE",
      latestCallEmittedEvent: false,
      latestCallProviderResponseObserved: false,
      latestCallCancellationRequested: false,
      providerCalls: 6,
      settledProviderCalls: 5,
      unsettledProviderCalls: 1,
      providerNormalizationFailures: 1,
      providerRetryAttempts: 0,
      providerRetryScheduledAttempts: 0,
      providerRetryBackoffMillis: "0",
      providerRetryFailureCodes: [],
      contextWindowTokens: "0",
      contextWindowMode: "UNKNOWN",
      promptCacheMode: "KEYED_PREFIX",
      requestTransitions: 5,
      appendOnlyRequestTransitions: 0,
      requestShapeChanges: 5,
      requestShapeChangeReasons: ["history_rewrite"],
      providerCallEvidenceLimit: 128,
      providerCallEvidenceOmitted: 6,
      providerCallEvidenceComplete: false,
      providerCallEvidence: [],
    },
    artifacts: [],
    approvalReceipts: [],
  } as const;
}

function toolEvent(
  type: "tool/proposed" | "tool/started" | "tool/progress" | "tool/finished",
  toolCallId: string,
  toolName: string,
  outcome = "",
  facts: Readonly<Record<string, unknown>> = {},
): AppEvent {
  return {
    ...event(
      type,
      outcome.length === 0
        ? { toolName, ...facts }
        : { toolName, outcome, ...facts },
    ),
    eventId: `event:${type}:${toolCallId}`,
    toolCallId,
  };
}

function approvalResolvedEvent({
  approvalId,
  toolCallId,
  toolName,
  argumentsSha256,
  scope = "ONCE",
  outcome = "APPROVED",
}: {
  readonly approvalId: string;
  readonly toolCallId: string;
  readonly toolName: string;
  readonly argumentsSha256: string;
  readonly scope?: "ONCE" | "SESSION" | "PROJECT";
  readonly outcome?: "APPROVED" | "REJECTED";
}): AppEvent {
  const reusable = scope !== "ONCE";
  return {
    ...event("approval/resolved", {
      sessionId: "session_1",
      runId: "run_1",
      turnId: "turn_approval",
      toolCallId,
      approvalId,
      toolName,
      argumentsSha256,
      effectKind: "WRITE",
      policy: "local-command",
      requestExpiresAt: "2026-08-15T08:10:00Z",
      outcome,
      actor: "local-user",
      reason: "已核对精确调用",
      decidedAt: "2026-08-15T08:04:00Z",
      scope,
      automatic: false,
      grantScopeId: reusable ? `grant_${"a".repeat(32)}` : "",
      grantKind: reusable ? "EXACT_CALL" : "",
    }),
    turnId: "turn_approval",
    toolCallId,
  };
}

function session(
  sessionId: string,
  completion: SessionSummary["completion"] = "COMPLETED",
  continuation: SessionSummary["continuation"] = "NORMAL",
): SessionSummary {
  return {
    sessionId,
    title: "恢复 Session",
    updatedAt: "2026-08-15T08:00:00Z",
    messageCount: 2,
    provider: "deepseek",
    model: "deepseek-v4-pro",
    reasoningEffort: "max",
    maxOutputTokens: 8_192,
    completion,
    continuation,
    forkedFromSessionId: "",
    forkedFromVersion: 0,
    taskOutcome: completion === "COMPLETED" ? "CHANGES_READY" : "INCOMPLETE",
    executionEnvironment: "LOCAL",
  };
}

function unavailableDiff(path: string, digest: string) {
  return {
    path,
    baselineDigest: "b".repeat(64),
    digest,
    additions: -1,
    deletions: -1,
    patchUri: "",
    patchDigest: "",
    patchBytes: 0,
    patchAvailable: false,
    unavailableReasonCode: "code.diff-unavailable",
    unavailableReason: "fixture patch unavailable",
  } as const;
}
