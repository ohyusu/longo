import { createHash } from "node:crypto";
import { describe, expect, test } from "bun:test";
import type { AppEvent } from "../../protocol/generated/app-protocol.js";
import { parseApprovalEvidence } from "../src/approval-evidence.js";

function requested(argumentsJson: string): AppEvent {
  const argumentsSha256 = createHash("sha256").update(argumentsJson, "utf8").digest("hex");
  return {
    schemaVersion: 1, eventId: "approval-display", sessionId: "session-display",
    runId: "run-display", turnId: "turn-display", toolCallId: "call-display", sequence: 1,
    occurredAt: "2026-08-16T09:00:00Z", type: "approval/requested", authoritative: false,
    data: {
      approvalId: "approval-display", representable: true,
      policy: "product.exact-effect-approval", expiresAt: "2026-08-16T09:01:00Z",
      call: { callId: "call-display", toolName: "run_command", argumentsJson, argumentsSha256 },
      tool: { name: "run_command", description: "Run an exact command", effect: { kind: "WRITE", timeout: "PT1M" } },
    },
  };
}

describe("approval command presentation boundary", () => {
  for (const scalar of ["\u202E", "\u2066", "\u2028"]) {
    test(`does not reintroduce U+${scalar.codePointAt(0)!.toString(16)} into the command summary`, () => {
      const raw = JSON.stringify({ argv: ["printf", `safe${scalar}hidden`] });
      const evidence = parseApprovalEvidence(requested(raw))!;
      expect(evidence.presentation.kind).toBe("generic");
      expect(evidence.summary).not.toMatch(/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u);
      expect(evidence.argumentsJson).toContain(`\\u{${scalar.codePointAt(0)!.toString(16).toUpperCase()}}`);
      expect(evidence.argumentsSha256).toBe(createHash("sha256").update(raw, "utf8").digest("hex"));
      expect(evidence.digestVerified).toBe(true);
    });
  }

  test("does not discard malformed arguments or invent a safe working directory", () => {
    for (const value of [
      { argv: ["printf", 7, "actual"] },
      { argv: ["printf", "actual"], cwd: "unsafe\u202Eworkspace" },
      { argv: ["printf", "actual"], cwd: 7 },
    ]) {
      const evidence = parseApprovalEvidence(requested(JSON.stringify(value)))!;
      expect(evidence.presentation.kind).toBe("generic");
      expect(evidence.targets).toEqual([]);
      expect(evidence.digestVerified).toBe(true);
    }
  });

  test("retains the exact ordinary command and optional working directory presentation", () => {
    for (const cwd of [undefined, "src"]) {
      const evidence = parseApprovalEvidence(requested(JSON.stringify({
        argv: ["printf", "ordinary value"], ...(cwd === undefined ? {} : { cwd }),
      })))!;
      expect(evidence.presentation.kind).toBe("run-command");
      expect(evidence.summary).toBe('$ printf "ordinary value"');
      expect(evidence.targets).toEqual([`cwd: ${cwd ?? "."}`]);
    }
  });
});
