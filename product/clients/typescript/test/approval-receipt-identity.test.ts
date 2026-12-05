import { createHash } from "node:crypto";
import { describe, expect, test } from "bun:test";
import type { AppEvent, JsonValue } from "../../protocol/generated/app-protocol.js";
import { parseApprovalEvidence, parseApprovalReceipt } from "../src/approval-evidence.js";

function receipt(sessionId: string): Record<string, JsonValue> {
  return {
    sessionId,
    runId: "run-receipt",
    turnId: "turn-receipt",
    toolCallId: "call-receipt",
    approvalId: "approval-receipt",
    toolName: "run_command",
    argumentsSha256: "e".repeat(64),
    effectKind: "WRITE",
    policy: "product.exact-effect-approval",
    requestExpiresAt: "2026-08-16T09:01:00Z",
    outcome: "APPROVED",
    actor: "local-user",
    reason: "Reviewed exact command",
    decidedAt: "2026-08-16T09:00:00Z",
    scope: "ONCE",
    automatic: false,
    grantScopeId: "",
    grantKind: "",
  };
}

describe("approval receipt causal session identity", () => {
  const identities = [
    ["internal newline", "task\nid"],
    ["internal tab", "task\tid"],
    ["internal control", "task\u0001id"],
    ["first isolated surrogate", "task-\uD800"],
    ["second isolated surrogate", "task-\uD801"],
    ["isolated low surrogate", "task-\uDC00"],
    ["replacement character", "task-\uFFFD"],
    ["scalar Unicode", "task-\u{1F680}"],
    ["maximum length", "s".repeat(160)],
    ["ephemeral session", ""],
  ] as const;

  for (const [name, sessionId] of identities) {
    test(`retains the exact ${name} identity in live and cold receipts`, () => {
      const wireReceipt = JSON.parse(JSON.stringify(receipt(sessionId))) as JsonValue;
      expect(parseApprovalReceipt(wireReceipt, {
        sessionId,
        runId: "run-receipt",
        turnId: "turn-receipt",
        toolCallId: "call-receipt",
      }).sessionId).toBe(sessionId);
      expect(parseApprovalReceipt(wireReceipt).sessionId).toBe(sessionId);
    });
  }

  test("still rejects a receipt belonging to a different exact session", () => {
    expect(() => parseApprovalReceipt(receipt("task-\uD800"), {
      sessionId: "task-\uD801",
      runId: "run-receipt",
      turnId: "turn-receipt",
      toolCallId: "call-receipt",
    })).toThrow("causal event envelope");
  });

  test("still bounds and type checks the causal session identity", () => {
    for (const sessionId of ["s".repeat(161), null, 7]) {
      // Invalid inputs arrive from untrusted JSON rather than a valid typed DTO.
      const wire = JSON.parse(JSON.stringify({ ...receipt("task"), sessionId }));
      expect(() => parseApprovalReceipt(wire)).toThrow();
    }
  });

  test("still rejects unsafe actor and reason display text", () => {
    expect(() => parseApprovalReceipt({ ...receipt("task"), actor: "line\nbreak" })).toThrow();
    expect(() => parseApprovalReceipt({ ...receipt("task"), reason: "unsafe\u202Ereason" })).toThrow();
  });

  test("rejects impossible calendar dates in approval receipt timestamps", () => {
    for (const field of ["requestExpiresAt", "decidedAt"]) {
      expect(() => parseApprovalReceipt({
        ...receipt("task"), [field]: "2026-02-30T09:00:00Z",
      })).toThrow("inconsistent decision facts");
    }
  });

  test("still requires the closed receipt shape", () => {
    expect(() => parseApprovalReceipt({ ...receipt("task"), extra: "unrecognized" })).toThrow("closed shape");
  });
});

describe("approval receipt causal tool-call identity", () => {
  const argumentsJson = '{"argv":["echo","approved"]}';
  const argumentsSha256 = createHash("sha256").update(argumentsJson, "utf8").digest("hex");
  const identities = [
    ["internal newline", "provider\ncall"],
    ["internal tab", "provider\tcall"],
    ["internal control", "provider\u0085call"],
    ["format character", "provider\u202Ecall"],
    ["first isolated surrogate", "provider-\uD800"],
    ["second isolated surrogate", "provider-\uD801"],
    ["isolated low surrogate", "provider-\uDC00"],
    ["non-breaking boundary spaces", "\u00A0provider-call\u00A0"],
    ["scalar Unicode", "provider-\u{1F680}"],
    ["maximum length", "c".repeat(160)],
  ] as const;

  function requested(toolCallId: string): AppEvent {
    return {
      schemaVersion: 1, eventId: "approval-requested", sessionId: "session-call",
      runId: "run-receipt", turnId: "turn-receipt", toolCallId, sequence: 1,
      occurredAt: "2026-08-16T09:00:00Z", type: "approval/requested", authoritative: false,
      data: {
        approvalId: "approval-receipt", representable: true,
        policy: "product.exact-effect-approval", expiresAt: "2026-08-16T09:01:00Z",
        call: { callId: toolCallId, toolName: "run_command", argumentsJson, argumentsSha256 },
        tool: { name: "run_command", description: "Run an exact command", effect: { kind: "WRITE", timeout: "PT1M" } },
      },
    };
  }

  for (const [name, toolCallId] of identities) {
    test(`retains ${name} from the approval request through live and cold receipts`, () => {
      const event = JSON.parse(JSON.stringify(requested(toolCallId))) as AppEvent;
      expect(parseApprovalEvidence(event)?.approvalId).toBe("approval-receipt");
      const retained = JSON.parse(JSON.stringify({ ...receipt("session-call"), toolCallId, argumentsSha256 }));
      expect(parseApprovalReceipt(retained, event).toolCallId).toBe(toolCallId);
      expect(parseApprovalReceipt(retained).toolCallId).toBe(toolCallId);
    });
  }

  test("still rejects a receipt for a different exact provider call", () => {
    expect(() => parseApprovalReceipt({
      ...receipt("session-call"), toolCallId: "provider-\uD800",
    }, requested("provider-\uD801"))).toThrow("causal event envelope");
  });

  test("rejects missing, oversized, or noncanonical tool-call identities without rewriting them", () => {
    for (const toolCallId of ["", "c".repeat(161), " call", "call ", "\tcall", "call\n", null, 7]) {
      const wire = JSON.parse(JSON.stringify({ ...receipt("session-call"), toolCallId }));
      expect(() => parseApprovalReceipt(wire)).toThrow();
    }
  });
});
