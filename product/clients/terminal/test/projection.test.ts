import { createHash } from "node:crypto";
import { describe, expect, test } from "bun:test";
import type { AppEvent, JsonValue, SessionSummary, SessionTranscriptResult } from "@ohyusu/longo-app-client";
import { TerminalViewProjection } from "../src/projection.js";

describe("TerminalViewProjection", () => {
  test("keeps streamed text provisional and admits only integrity-checked authoritative final text", () => {
    const projection = new TerminalViewProjection();
    projection.initialized("runtime-1", event(1, "initialized", {}, { authoritative: true, runId: "" }));
    projection.running("run-1", "Do the work");
    projection.accept(event(1, "assistant/delta", { text: "unverified" }));
    expect(projection.snapshot().streamingAssistant).toBe("unverified");
    expect(projection.snapshot().authoritativeFinal).toBe("");

    const terminalEvent = event(2, "run/completed", {
      reasonCode: "code.completed",
    }, { authoritative: true });
    projection.accept(terminalEvent);
    projection.admitAuthoritativeTerminal({
      event: terminalEvent,
      finalText: "verified",
      usage: {
        inputTokens: "12",
        outputTokens: "3",
        cost: "0.0042",
        inputTokensReported: true,
        outputTokensReported: true,
        costReported: true,
        complete: true,
      },
    });
    expect(projection.snapshot().phase).toBe("ready");
    expect(projection.snapshot().authoritativeFinal).toBe("verified");
    expect(projection.snapshot().terminalReason).toBe("code.completed");
    expect(projection.snapshot().usage?.cost).toBe("0.0042");
  });

  test("separates a committed assistant boundary from Coding task success", () => {
    const committed = initializedProjection();
    committed.running("run-partial", "Inspect without changing files");
    const partial = event(1, "run/failed", {
      reasonCode: "code.change-required",
    }, { authoritative: true, runId: "run-partial" });
    const canonical: SessionTranscriptResult = {
      sessionId: partial.sessionId,
      found: true,
      snapshotVersion: 1,
      beforeSequence: 2,
      items: [{
        sequence: 1,
        runId: "run-partial",
        messageId: "message-partial",
        role: "ASSISTANT",
        content: "Inspection complete",
        contentTruncated: false,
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
        createdAt: "2026-08-09T10:00:00Z",
      }],
      hasMore: false,
      nextBeforeSequence: 0,
    };
    committed.accept(partial);
    committed.admitAuthoritativeTerminal({ event: partial, finalText: "Inspection complete" }, undefined, canonical);
    expect(committed.snapshot().sessionCompletion).toBe("COMPLETED");

    const interrupted = initializedProjection();
    interrupted.running("run-interrupted", "Start the task");
    const failed = event(1, "run/failed", {
      reasonCode: "model.unavailable",
    }, { authoritative: true, runId: "run-interrupted" });
    interrupted.accept(failed);
    interrupted.admitAuthoritativeTerminal({ event: failed, finalText: "" }, undefined, {
      ...canonical,
      items: [{
        ...canonical.items[0]!,
        runId: "run-interrupted",
        messageId: "message-interrupted",
        role: "USER",
        content: "Start the task",
      }],
    });
    expect(interrupted.snapshot().sessionCompletion).toBe("INCOMPLETE");
  });

  test("exposes only complete exact-call approvals and waits for Runtime resolution", () => {
    const projection = initializedProjection();
    projection.running("run-1", "Approve the work");
    projection.accept(event(1, "approval/requested", approvalData()));
    const pending = projection.snapshot().approval;
    expect(pending?.approvalId).toBe("approval-opaque");
    expect(pending?.argumentsJson).toBe('{"path":"src/Main.java"}');
    expect(pending?.digestVerified).toBeTrue();
    expect(pending?.argumentsBytes).toBe(24);
    expect(pending?.sessionGrant).toEqual({
      scopeId: `grant_${"b".repeat(32)}`,
      kind: "EXACT_CALL",
      label: "This exact write_file call in this Runtime Session",
      lifetime: "RUNTIME_SESSION",
    });
    expect(pending?.projectGrant).toEqual({
      scopeId: `grant_${"c".repeat(32)}`,
      kind: "EXACT_CALL",
      label: "This exact write_file call in this canonical workspace",
      lifetime: "PROJECT",
    });

    projection.approvalSubmitted("APPROVED");
    expect(projection.snapshot().approval?.submittedOutcome).toBe("APPROVED");
    projection.accept(event(2, "approval/resolved", { approvalId: "approval-opaque" }, { authoritative: true }));
    expect(projection.snapshot().approval).toBeUndefined();
  });

  test("refuses an approval whose arguments are not fully representable", () => {
    const projection = initializedProjection();
    projection.running("run-1", "Reject an incomplete approval");
    projection.accept(event(1, "approval/requested", {
      ...approvalData(),
      representable: false,
    }));
    expect(projection.snapshot().approval).toBeUndefined();
    expect(() => projection.approvalSubmitted("APPROVED")).toThrow("No exact approval");
  });

  test("fails closed on a non-contiguous projection sequence", () => {
    const projection = initializedProjection();
    projection.accept(event(1, "tool/started", {}));
    expect(() => projection.accept(event(3, "tool/completed", {})))
      .toThrow("expected sequence 2 in run-1");
  });

  test("bounds activity history independently of Runtime evidence", () => {
    const projection = initializedProjection();
    projection.running("run-1", "Generate bounded activity");
    for (let sequence = 1; sequence <= 4_200; sequence++) {
      projection.accept(event(sequence, "runtime/event", { runtimeCode: `code.${sequence}` }));
    }
    expect(projection.snapshot().activities).toHaveLength(4_096);
    expect(projection.snapshot().activities[0]?.detail).toContain("code.105");
  });

  test("tracks runtime and each run as independent protocol sequence scopes", () => {
    const projection = initializedProjection();
    projection.accept(event(1, "run/started", { state: "RUNNING" }));
    projection.accept(event(2, "run/completed", {
      reasonCode: "code.completed",
    }, { authoritative: true }));

    projection.running("run-2", "Continue in the same process");
    projection.accept(event(1, "run/started", { state: "RUNNING" }, {
      runId: "run-2",
    }));
    expect(projection.snapshot().sequence).toBe(1);
    expect(projection.snapshot().runId).toBe("run-2");
  });

  test("shows accepted control intents without claiming Runtime consumption", () => {
    const projection = new TerminalViewProjection();
    projection.initialized(
      "runtime-1",
      event(1, "initialized", {}, { authoritative: true, runId: "" }),
      { steer: true, followUp: true },
    );
    projection.running("run-1", "Exercise live controls");
    projection.controlSubmitted("STEERING", "Do not change the public API", "accepted");
    projection.controlSubmitted("FOLLOW_UP", "Run integration tests", "queued");

    const activities = projection.snapshot().activities;
    expect(projection.snapshot().steerAvailable).toBeTrue();
    expect(projection.snapshot().followUpAvailable).toBeTrue();
    expect(activities.at(-2)?.title).toBe("STEERING ACCEPTED");
    expect(activities.at(-2)?.authoritative).toBeFalse();
    expect(activities.at(-2)?.detail).toContain("does not prove Runtime consumption");
    expect(activities.at(-1)?.title).toBe("FOLLOW-UP QUEUED");
  });

  test("archives verified turns before starting the next isolated task", () => {
    const projection = initializedProjection();
    projection.running("run-1", "First task");
    const terminal = event(1, "run/completed", {
      reasonCode: "code.completed",
    }, { authoritative: true });
    projection.accept(terminal);
    projection.admitAuthoritativeTerminal({ event: terminal, finalText: "First verified answer" });

    projection.running("run-2", "Second task");

    expect(projection.snapshot().phase).toBe("running");
    expect(projection.snapshot().conversation).toEqual([{
      id: "user-run-1",
      role: "user",
      content: "First task",
      verified: false,
      restored: false,
      sanitized: false,
      truncated: false,
    }, {
      id: "assistant-run-1",
      role: "assistant",
      content: "First verified answer",
      verified: true,
      restored: false,
      sanitized: false,
      truncated: false,
    }, {
      id: "user-run-2",
      role: "user",
      content: "Second task",
      verified: false,
      restored: false,
      sanitized: false,
      truncated: false,
    }]);
    expect(projection.snapshot().authoritativeFinal).toBe("");
    expect(projection.snapshot().terminalType).toBe("");
  });

  test("preserves lineage depth and search ancestry for prototype-named Session IDs", () => {
    const projection = initializedProjection();
    const identities = ["__proto__", "constructor", "toString"];
    const sessions = identities.map<SessionSummary>((sessionId, index) => ({
      sessionId,
      title: `Branch ${index}`,
      updatedAt: "2026-08-09T10:00:00Z",
      messageCount: 2,
      provider: "deepseek",
      model: "deepseek-v4-pro",
      reasoningEffort: "high",
      maxOutputTokens: 65_536,
      completion: "COMPLETED",
      continuation: "NORMAL",
      forkedFromSessionId: index === 0 ? "" : identities[index - 1]!,
      forkedFromVersion: index === 0 ? 0 : 2,
      taskOutcome: "CHANGES_READY",
      executionEnvironment: "LOCAL",
    }));

    projection.openSessionLineage({
      found: true,
      selectedSessionId: "toString",
      rootSessionId: "__proto__",
      totalSessions: sessions.length,
      truncated: false,
      sessions,
    });

    const picker = projection.snapshot().sessionPicker!;
    expect(identities.map((id) => picker.depthBySessionId[id])).toEqual([0, 1, 2]);
    expect(picker.selectedIndex).toBe(2);
    projection.searchSessions("toString");
    expect(projection.snapshot().sessionPicker?.filtered.map((session) => session.sessionId))
      .toEqual(identities);
  });

  test("marks restored committed transcript separately from authoritative finals", () => {
    const projection = initializedProjection();
    projection.restoredSession("session-restored", 7, [{
      sequence: 2,
      runId: "run-restored",
      messageId: "committed-user",
      role: "USER",
      content: "Committed prompt",
      contentTruncated: false,
      unsafeCharactersReplaced: true,
      promptReferences: [],
      promptAttachments: [],
      structuredInputTruncated: false,
      toolCalls: [],
      toolCallsTruncated: false,
      inResponseTo: "",
      toolName: "",
      toolOutcome: "",
      toolErrorCode: "",
      createdAt: "2026-08-09T10:00:00Z",
    }, {
      sequence: 7,
      runId: "run-restored",
      messageId: "committed-assistant",
      role: "ASSISTANT",
      content: "Committed answer",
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
      createdAt: "2026-08-09T10:00:07Z",
    }], true);

    expect(projection.snapshot().authoritativeFinal).toBe("");
    expect(projection.snapshot().conversation).toEqual([{
      id: "committed-2-committed-user",
      role: "user",
      content: "Committed prompt",
      verified: false,
      restored: true,
      sanitized: true,
      truncated: false,
      sourceSequence: 2,
    }, {
      id: "committed-7-committed-assistant",
      role: "assistant",
      content: "Committed answer",
      verified: false,
      restored: true,
      sanitized: false,
      truncated: true,
      sourceSequence: 7,
    }]);
    expect(projection.snapshot().conversationTruncated).toBeTrue();
    expect(projection.snapshot().diagnostic).toContain("snapshot 7");
  });

  test.each(["", "Inspecting the files before continuing"])(
    "restores Tool facts and preserves accompanying assistant text: %s", (assistantText) => {
    const projection = initializedProjection();
    projection.restoredSession("session-tools", 3, [{
      sequence: 1,
      runId: "run-tools",
      messageId: "assistant-tools",
      role: "ASSISTANT",
      content: assistantText,
      contentTruncated: false,
      unsafeCharactersReplaced: false,
      promptReferences: [],
      promptAttachments: [],
      structuredInputTruncated: false,
      toolCalls: [{ toolCallId: "call-read", toolName: "read_file", argumentsJson: "", argumentsTruncated: false }, {
        toolCallId: "call-run",
        toolName: "run_command",
        argumentsJson: "",
        argumentsTruncated: false,
      }],
      toolCallsTruncated: false,
      inResponseTo: "",
      toolName: "",
      toolOutcome: "",
      toolErrorCode: "",
      createdAt: "2026-08-09T10:00:00Z",
    }, {
      sequence: 2,
      runId: "run-tools",
      messageId: "tool-read",
      role: "TOOL",
      content: "",
      contentTruncated: false,
      unsafeCharactersReplaced: false,
      promptReferences: [],
      promptAttachments: [],
      structuredInputTruncated: false,
      toolCalls: [],
      toolCallsTruncated: false,
      inResponseTo: "call-read",
      toolName: "read_file",
      toolOutcome: "SUCCEEDED",
      toolErrorCode: "",
      createdAt: "2026-08-09T10:00:01Z",
    }, {
      sequence: 3,
      runId: "run-tools",
      messageId: "committed-user",
      role: "USER",
      content: "Continue",
      contentTruncated: false,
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
      createdAt: "2026-08-09T10:00:02Z",
    }], false);

    expect(projection.snapshot().conversation.map((item) => item.content))
      .toEqual(assistantText.length > 0 ? [assistantText, "Continue"] : ["Continue"]);
    if (assistantText.length > 0) {
      expect(projection.snapshot().conversation[0]?.sourceSequence).toBeUndefined();
      expect(projection.snapshot().conversation[0]?.restored).toBeTrue();
    }
    expect(projection.snapshot().activities.map((activity) => activity.title))
      .toEqual(["read_file · SUCCEEDED", "run_command · UNKNOWN"]);
    expect(projection.snapshot().activities[0]?.authoritative).toBeTrue();
    expect(projection.snapshot().activities[1]?.detail)
      .toContain("tool.settlement-missing");
    expect(projection.snapshot().sessionCompletion).toBe("INCOMPLETE");
  });
});

function initializedProjection(): TerminalViewProjection {
  const projection = new TerminalViewProjection();
  projection.initialized("runtime-1", event(1, "initialized", {}, { authoritative: true, runId: "" }));
  return projection;
}

function approvalData(): Readonly<Record<string, JsonValue>> {
  return {
    approvalId: "approval-opaque",
    policy: "human-exact-call",
    expiresAt: "2026-08-09T12:00:00Z",
    representable: true,
    call: {
      callId: "call-1",
      toolName: "write_file",
      argumentsJson: '{"path":"src/Main.java"}',
      argumentsSha256: createHash("sha256")
        .update('{"path":"src/Main.java"}', "utf8")
        .digest("hex"),
    },
    tool: {
      name: "write_file",
      description: "Writes an exact file",
      effect: {
        kind: "FILESYSTEM",
        risk: "HIGH",
        idempotency: "CONDITIONAL",
        recovery: "RECONCILE",
      },
    },
    sessionGrant: {
      scopeId: `grant_${"b".repeat(32)}`,
      kind: "EXACT_CALL",
      label: "This exact write_file call in this Runtime Session",
      lifetime: "RUNTIME_SESSION",
    },
    projectGrant: {
      scopeId: `grant_${"c".repeat(32)}`,
      kind: "EXACT_CALL",
      label: "This exact write_file call in this canonical workspace",
      lifetime: "PROJECT",
    },
  };
}

function event(
  sequence: number,
  type: string,
  data: Readonly<Record<string, JsonValue>>,
  overrides: { readonly authoritative?: boolean; readonly runId?: string } = {},
): AppEvent {
  return {
    schemaVersion: 1,
    eventId: `event-${sequence}`,
    sessionId: overrides.runId === "" ? "" : "session-1",
    runId: overrides.runId ?? "run-1",
    turnId: "",
    toolCallId: "",
    sequence,
    occurredAt: "2026-08-09T10:00:00Z",
    type,
    authoritative: overrides.authoritative ?? false,
    data,
  };
}
