import { describe, expect, test } from "bun:test";
import type { AppEvent, JsonValue } from "@ohyusu/longo-app-client";
import {
  attachWorkspaceDiff,
  parseTerminalDeliveryEvidence,
  unavailableWorkspaceDiff,
} from "@ohyusu/longo-app-client/delivery-evidence";

describe("Runtime delivery evidence", () => {
  test("cross-checks a completed outcome against the immutable changed-path page", () => {
    const seed = parseTerminalDeliveryEvidence(terminalEvent());
    expect(seed).toBeDefined();

    const evidence = attachWorkspaceDiff(seed!, {
      runId: "run-1",
      cursor: 0, snapshotId: "diff-test",
      entries: [diffEntry("src/Main.java", "a".repeat(64)),
        diffEntry("src/Old.java", "absent")],
      nextCursor: -1,
      totalEntries: 2,
      truncated: false,
    });

    expect(evidence.status).toBe("COMPLETED");
    expect(evidence.verification).toMatchObject({
      admitted: true,
      relation: "CURRENT",
      scopeComplete: true,
      evidenceComplete: true,
      attempts: [{
        toolCallId: "tool-check-1",
        command: "./mvnw -q test",
        outcome: "PASSED",
        exitCode: 0,
        durationMillis: 4_820,
      }],
    });
    expect(evidence.diffState).toBe("COMPLETE");
    expect(evidence.changeEntries.at(-1)).toMatchObject({
      path: "src/Old.java",
      digest: "absent",
    });
    expect(evidence.artifacts[0]?.uri).toBe(
      "artifact://0123456789abcdef0123456789abcdef",
    );
    expect(evidence.artifacts[0]?.toolCallId).toBe("command-1");
    expect(evidence.usage).toEqual({
      inputTokens: "1200",
      outputTokens: "340",
      cost: "0",
      inputTokensReported: true,
      outputTokensReported: true,
      costReported: false,
      complete: false,
    });
  });

  test("makes a bounded or failed path query explicit without losing product status", () => {
    const seed = parseTerminalDeliveryEvidence(terminalEvent())!;
    const partial = attachWorkspaceDiff(seed, {
      runId: "run-1",
      cursor: 0, snapshotId: "diff-test",
      entries: [diffEntry("src/Main.java", "a".repeat(64))],
      nextCursor: 1,
      totalEntries: 2,
      truncated: false,
    });
    expect(partial.diffState).toBe("PARTIAL");
    expect(partial.diffDiagnostic).toContain("1 of 2");

    const unavailable = unavailableWorkspaceDiff(seed, "socket\u0000closed");
    expect(unavailable.status).toBe("COMPLETED");
    expect(unavailable.diffState).toBe("UNAVAILABLE");
    expect(unavailable.diffDiagnostic).toBe("socket closed");
  });

  test("rejects a path page that disagrees with terminal facts or ordering", () => {
    const seed = parseTerminalDeliveryEvidence(terminalEvent())!;
    expect(() => attachWorkspaceDiff(seed, {
      runId: "run-1",
      cursor: 0, snapshotId: "diff-test",
      entries: [diffEntry("src/Main.java", "a".repeat(64))],
      nextCursor: -1,
      totalEntries: 1,
      truncated: false,
    })).toThrow("disagrees");
    expect(() => attachWorkspaceDiff(seed, {
      runId: "run-1",
      cursor: 0, snapshotId: "diff-test",
      entries: [diffEntry("z", "a".repeat(64)),
        diffEntry("a", "b".repeat(64))],
      nextCursor: -1,
      totalEntries: 2,
      truncated: false,
    })).toThrow("unique and sorted");
  });

  test("rejects product completion without internally consistent proof", () => {
    const base = terminalEvent();
    const invalid: AppEvent = {
      ...base,
      data: {
      ...base.data,
      verification: {
        ...(base.data.verification as Readonly<Record<string, string | boolean>>),
        admitted: false,
      },
      },
    };
    expect(() => parseTerminalDeliveryEvidence(invalid)).toThrow(
      "admission is internally inconsistent",
    );
  });

  test("rejects rounded, oversized, or internally inconsistent usage evidence", () => {
    const base = terminalEvent();
    expect(() => parseTerminalDeliveryEvidence({
      ...base,
      data: {
        ...base.data,
        usage: {
          ...(base.data.usage as Readonly<Record<string, string | boolean>>),
          inputTokens: "9223372036854775808",
        },
      },
    })).toThrow("Java long string");
    expect(() => parseTerminalDeliveryEvidence({
      ...base,
      data: {
        ...base.data,
        usage: {
          ...(base.data.usage as Readonly<Record<string, string | boolean>>),
          complete: true,
        },
      },
    })).toThrow("completeness is internally inconsistent");
  });

  test("preserves signed verification exits without weakening known or passed constraints", () => {
    const base = terminalEvent();
    const verification = base.data.verification as Readonly<Record<string, JsonValue>>;
    const parse = (exitCode: JsonValue, outcome: "FAILED" | "UNKNOWN" | "PASSED" = "FAILED", known = true) =>
      parseTerminalDeliveryEvidence({
        ...base,
        data: { ...base.data, status: "PARTIAL", verification: {
          ...verification, relation: "NONE", admitted: false,
          attempts: [{ ...verificationAttempt(), outcome, exitCodeKnown: known, exitCode }],
        } },
      })!.verification.attempts[0]!;
    for (const exitCode of [-2_147_483_648, -1_073_741_819, -1, 0, 2_147_483_647]) {
      expect(parse(exitCode).exitCode).toBe(exitCode);
    }
    expect(parse(0, "UNKNOWN", false)).not.toHaveProperty("exitCode");
    expect(() => parse(-1, "UNKNOWN", false)).toThrow("zero placeholder");
    expect(() => parse(-1_073_741_819, "PASSED")).toThrow("successful exit code");
    expect(() => parse(0, "PASSED", false)).toThrow("successful exit code");
    for (const exitCode of [-2_147_483_649, 2_147_483_648, 0.5, "0"]) {
      expect(() => parse(exitCode)).toThrow("exit code");
    }
  });

  test("preserves a process exit independently of settlement and verification", () => {
    const base = terminalEvent();
    const parse = (occurrence: Readonly<Record<string, JsonValue>>) => parseTerminalDeliveryEvidence({
      ...base, data: { ...base.data, execution: {
        workspaceAuthority: "WORKSPACE_WRITE", complete: true,
        commandOccurrences: [{ mechanism: "HOST_PROCESS", ...occurrence }],
      } },
    })!.execution.commandOccurrences[0];
    expect(parse({})).toEqual({ mechanism: "HOST_PROCESS" });
    expect(parse({ toolCallId: "probe", exitCode: 1, settlement: { stage: "SETTLED" } })).toMatchObject({
      toolCallId: "probe", exitCode: 1, settlementStage: "SETTLED",
    });
    expect(parse({ exitCode: 0, settlement: { stage: "UNKNOWN_AFTER_DISPATCH" } })).toMatchObject({
      exitCode: 0, settlementStage: "UNKNOWN_AFTER_DISPATCH",
    });
    expect(parse({ settlement: { stage: "DISPATCH_OUTCOME_UNKNOWN" } })).not.toHaveProperty("exitCode");
    expect(parse({ exitCode: -1_073_741_819 })).toMatchObject({ exitCode: -1_073_741_819 });
    expect(() => parse({ exitCode: -1 })).toThrow("exitCode");
    expect(() => parse({ exitCode: "0" })).toThrow("exitCode");
    expect(() => parse({ exitCode: 2_147_483_648 })).toThrow("exitCode");
  });

  test("rejects command output without its exact producing Tool call", () => {
    const base = terminalEvent();
    const [artifact] = base.data.artifacts as readonly Readonly<Record<string, JsonValue>>[];
    const { toolCallId: _toolCallId, ...unboundArtifact } = artifact!;

    expect(() => parseTerminalDeliveryEvidence({
      ...base,
      data: {
        ...base.data,
        artifacts: [unboundArtifact],
      },
    })).toThrow("toolCallId must be bounded text");
  });

  test("accepts an answered final while keeping it distinct from code delivery", () => {
    const answered: AppEvent = {
      ...noChangeTerminalEvent(),
      data: {
        ...noChangeTerminalEvent().data,
        status: "ANSWERED",
        reasonCode: "code.answered",
        explanation: "Final response completed without a workspace change",
      },
    };

    expect(parseTerminalDeliveryEvidence(answered)).toMatchObject({
      status: "ANSWERED",
      changeCount: 0,
      verification: {
        required: false,
        relation: "NONE",
        admitted: false,
      },
    });
    expect(() => parseTerminalDeliveryEvidence({
      ...answered,
      data: { ...answered.data, changeCount: 1 },
    })).toThrow("non-delivery no-change proof");
  });

  test("accepts a user-cancelled run as a failed terminal event", () => {
    const base = noChangeTerminalEvent();
    const cancelled: AppEvent = {
      ...base,
      type: "run/failed",
      data: {
        ...base.data,
        status: "CANCELLED",
        reasonCode: "code.runtime-cancelled",
        explanation: "The operator cancelled the Runtime before completion",
        runtimeTermination: "CANCELLED",
        execution: {
          ...(base.data.execution as Readonly<Record<string, JsonValue>>),
          workspaceAuthority: "WORKSPACE_WRITE",
        },
      },
    };

    expect(parseTerminalDeliveryEvidence(cancelled)).toMatchObject({
      status: "CANCELLED",
      runtimeTermination: "CANCELLED",
      changeCount: 0,
    });
  });
});

function noChangeTerminalEvent(): AppEvent {
  return {
    ...terminalEvent(),
    type: "run/completed",
    data: {
      status: "ANSWERED",
      reasonCode: "code.answered",
      explanation: "Final response completed without a workspace change",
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
        attempts: [],
      },
      execution: {
        workspaceAuthority: "WORKSPACE_WRITE",
        commandOccurrences: [],
        complete: true,
      },
      usage: usageEvidence(),
      artifacts: [],
      approvalReceipts: [],
    },
  };
}

function terminalEvent(): AppEvent {
  return {
    schemaVersion: 1,
    eventId: "event-terminal",
    sessionId: "session-1",
    runId: "run-1",
    turnId: "",
    toolCallId: "",
    sequence: 9,
    occurredAt: "2026-08-11T04:00:00Z",
    type: "run/completed",
    authoritative: true,
    data: {
      status: "COMPLETED",
      reasonCode: "code.completed",
      explanation: "Current changes have current verification",
      runtimeTermination: "COMPLETED",
      eventProjectionComplete: true,
      changeCount: 2,
      changeEvidenceTruncated: false,
      verification: {
        required: true,
        relation: "CURRENT",
        kind: "MAVEN",
        commandDigest: "b".repeat(64),
        workspaceDigest: "c".repeat(64),
        currentWorkspaceDigest: "c".repeat(64),
        scopeComplete: true,
        evidenceComplete: true,
        admitted: true,
        attempts: [verificationAttempt()],
      },
      execution: {
        workspaceAuthority: "WORKSPACE_WRITE",
        commandOccurrences: [{
          mechanism: "HOST_PROCESS",
          boundary: "UNCONFINED",
        }],
        complete: true,
      },
      usage: usageEvidence(),
      artifacts: [{
        uri: "artifact://0123456789abcdef0123456789abcdef",
        stream: "stdout",
        toolCallId: "command-1",
        digest: "d".repeat(64),
        sizeBytes: 42,
        truncated: false,
      }],
      approvalReceipts: [],
    },
  };
}

function verificationAttempt() {
  return {
    toolCallId: "tool-check-1",
    command: "./mvnw -q test",
    commandTruncated: false,
    outcome: "PASSED",
    exitCodeKnown: true,
    exitCode: 0,
    durationMillis: 4_820,
    kind: "MAVEN",
    commandDigest: "b".repeat(64),
    reasonCode: "VERIFICATION_PASSED",
    explanation: "The command completed successfully",
    artifactUris: ["artifact://0123456789abcdef0123456789abcdef"],
  } as const;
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

function diffEntry(path: string, digest: string) {
  return {
    path,
    baselineDigest: "f".repeat(64),
    digest,
    additions: -1,
    deletions: -1,
    patchUri: "",
    patchDigest: "",
    patchBytes: 0,
    patchAvailable: false,
    unavailableReasonCode: "diff.patch-unavailable",
    unavailableReason: "fixture patch unavailable",
  } as const;
}
