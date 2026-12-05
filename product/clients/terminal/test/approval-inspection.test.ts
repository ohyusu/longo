import { createHash } from "node:crypto";
import { describe, expect, test } from "bun:test";
import { inspectApprovalArguments } from "../src/approval-inspection.js";

describe("exact-call approval inspection", () => {
  test("retains every verified argument character beyond the old display bound", () => {
    const argumentsJson = JSON.stringify({
      path: "src/Large.java",
      content: "x".repeat(24_000),
    });
    const inspected = inspectApprovalArguments(argumentsJson, sha256(argumentsJson));

    expect(inspected.displayText).toBe(argumentsJson);
    expect(inspected.displayText.endsWith("…")).toBeFalse();
    expect(inspected.rawCharacters).toBe(argumentsJson.length);
    expect(inspected.totalBytes).toBe(new TextEncoder().encode(argumentsJson).length);
    expect(inspected.escapedCharacters).toBe(0);
  });

  test("uses reversible escapes for terminal control and format scalars", () => {
    const argumentsJson = `{"path":"src/Unsafe\u202EName.java","lines":"one\\ntwo"}`;
    const inspected = inspectApprovalArguments(argumentsJson, sha256(argumentsJson));

    expect(inspected.displayText).toContain("src/Unsafe\\u{202E}Name.java");
    expect(inspected.displayText).not.toContain("\u202E");
    expect(inspected.displayText).toContain("one\\ntwo");
    expect(inspected.escapedCharacters).toBe(1);
  });

  test("rejects digest drift before exposing an approval", () => {
    const argumentsJson = '{"path":"src/Main.java"}';
    expect(() => inspectApprovalArguments(argumentsJson, "0".repeat(64)))
      .toThrow("disagree with their SHA-256");
    expect(() => inspectApprovalArguments(argumentsJson, "not-a-digest"))
      .toThrow("no valid SHA-256");
  });

  test("rejects non-object JSON and ambiguous Unicode", () => {
    const array = '["not","a","call"]';
    expect(() => inspectApprovalArguments(array, sha256(array)))
      .toThrow("one complete JSON object");
    const malformed = '{"path":';
    expect(() => inspectApprovalArguments(malformed, sha256(malformed)))
      .toThrow("one complete JSON object");
    const loneSurrogate = '{"value":"\uD800"}';
    expect(() => inspectApprovalArguments(loneSurrogate, sha256(loneSurrogate)))
      .toThrow("unpaired Unicode surrogate");
  });

  test("can inspect a digest-verified freeform patch when explicitly enabled", () => {
    const patch = "*** Begin Patch\n"
      + "*** Update File: src/Main.java\n"
      + "@@\n"
      + "-old\n"
      + "+new\n"
      + "*** Add File: src/test/MainTest.java\n"
      + "+test\n"
      + "*** End Patch\n";
    const inspected = inspectApprovalArguments(patch, sha256(patch), true);

    expect(inspected.displayText).toBe(patch);
    expect(inspected.sha256).toBe(sha256(patch));
    expect(inspected.totalBytes).toBe(new TextEncoder().encode(patch).length);
    expect(() => inspectApprovalArguments(patch, sha256(patch))).toThrow(
      "one complete JSON object",
    );
  });

  test("does not project unsafe freeform paths as affected files", () => {
    const patch = "*** Begin Patch\n"
      + "*** Update File: /etc/hosts\n"
      + "@@\n"
      + "-old\n"
      + "+new\n"
      + "*** End Patch\n";
    const inspected = inspectApprovalArguments(patch, sha256(patch), true);

    expect(inspected.displayText).toBe(patch);
  });
});

function sha256(value: string): string {
  return createHash("sha256").update(value, "utf8").digest("hex");
}
