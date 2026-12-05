import { describe, expect, test } from "bun:test";
import { createHash } from "node:crypto";
import { inspectApprovalArguments } from "../src/approval-inspection.js";
import {
  containsUnsafeDisplayCharacters,
  isBoundedDisplayText,
} from "../src/protocol-value-validation.js";

const malformed = [
  "\uD800",
  "tail\uDBFF",
  "\uDC00",
  "\uDFFF",
  "before\uD800after",
  "\uD800\uD800",
  "\uDC00\uD800",
];

function sha256(value: string): string {
  return createHash("sha256").update(value, "utf8").digest("hex");
}

describe("exact Unicode at protocol and approval boundaries", () => {
  test("rejects every unpaired surrogate, including a final high surrogate", () => {
    for (const value of malformed) {
      expect(containsUnsafeDisplayCharacters(value)).toBe(true);
      expect(isBoundedDisplayText(value, 160, false)).toBe(false);
    }
  });

  test("does not inspect replacement bytes as the original freeform call", () => {
    for (const value of malformed) {
      const argumentsText = `freeform-${value}`;
      expect(() => inspectApprovalArguments(argumentsText, sha256(argumentsText), true))
        .toThrow("unpaired Unicode surrogate");
    }
  });

  test("retains valid supplementary characters and the actual replacement character", () => {
    for (const value of ["plain", "中文", "pair-\uD800\uDC00", "last-\uDBFF\uDFFF", "actual-\uFFFD"]) {
      expect(containsUnsafeDisplayCharacters(value)).toBe(false);
      expect(isBoundedDisplayText(value, 160, false)).toBe(true);
      const inspected = inspectApprovalArguments(value, sha256(value), true);
      expect(inspected.displayText).toBe(value);
      expect(inspected.totalBytes).toBe(new TextEncoder().encode(value).length);
      expect(inspected.sha256).toBe(sha256(value));
    }
  });

  test("keeps JSON escape bytes distinct from malformed raw string code units", () => {
    const escapedJson = '{"value":"\\ud800"}';
    const inspected = inspectApprovalArguments(escapedJson, sha256(escapedJson));
    expect(inspected.displayText).toBe(escapedJson);
    expect(inspected.sha256).toBe(sha256(escapedJson));
  });

  test("keeps display escaping separate from approval identity", () => {
    const text = "line\n\t\u001B";
    const inspected = inspectApprovalArguments(text, sha256(text), true);
    expect(inspected.displayText).toBe("line\n\t\\u{1B}");
    expect(inspected.escapedCharacters).toBe(1);
    expect(inspected.sha256).toBe(sha256(text));
    expect(containsUnsafeDisplayCharacters(text)).toBe(true);
  });
});
