import { beforeEach, describe, expect, test } from "vitest";
import { createEmptyPromptDraft } from "@ohyusu/longo-app-client/prompt";
import {
  acknowledgeDraftRecovery,
  recoverDraft,
  stageDraftRecovery,
} from "@/product/state/draft-recovery-buffer";

describe("draft recovery buffer", () => {
  beforeEach(() => window.sessionStorage.clear());

  test("recovers the structured draft only at its exact Java revision", () => {
    const draft = {
      ...createEmptyPromptDraft(),
      parts: [{ type: "text" as const, text: "finish the recovery path" }],
    };
    const token = stageDraftRecovery(window.sessionStorage, "session-1", 7, draft);

    expect(token).toBeTypeOf("string");
    expect(recoverDraft(window.sessionStorage, "session-1", 7)?.draft).toEqual(draft);
    expect(recoverDraft(window.sessionStorage, "session-1", 8)).toBeUndefined();
  });

  test("clears an acknowledged draft", () => {
    const token = stageDraftRecovery(
      window.sessionStorage,
      "session-1",
      2,
      { ...createEmptyPromptDraft(), parts: [{ type: "text", text: "saved" }] },
    );
    expect(token).toBeDefined();

    acknowledgeDraftRecovery(window.sessionStorage, "session-1", token!, 3);

    expect(recoverDraft(window.sessionStorage, "session-1", 3)).toBeUndefined();
  });

  test("rebases a newer edit when an older in-flight save settles", () => {
    const first = stageDraftRecovery(
      window.sessionStorage,
      "session-1",
      4,
      { ...createEmptyPromptDraft(), parts: [{ type: "text", text: "first" }] },
    );
    const secondDraft = {
      ...createEmptyPromptDraft(),
      parts: [{ type: "text" as const, text: "first, then more" }],
    };
    const second = stageDraftRecovery(window.sessionStorage, "session-1", 4, secondDraft);

    acknowledgeDraftRecovery(window.sessionStorage, "session-1", first!, 5);

    const recovered = recoverDraft(window.sessionStorage, "session-1", 5);
    expect(recovered?.token).toBe(second);
    expect(recovered?.draft).toEqual(secondDraft);
  });

  test("fails open for malformed or cross-session state", () => {
    window.sessionStorage.setItem(
      "compileflow.product.draft-recovery.v1:session-1",
      JSON.stringify({ schemaVersion: 1, sessionId: "session-1" }),
    );
    expect(recoverDraft(window.sessionStorage, "session-1", 0)).toBeUndefined();

    stageDraftRecovery(
      window.sessionStorage,
      "session-1",
      0,
      { ...createEmptyPromptDraft(), parts: [{ type: "text", text: "private" }] },
    );
    expect(recoverDraft(window.sessionStorage, "session-2", 0)).toBeUndefined();
    expect(recoverDraft(window.sessionStorage, "session-1", 0)?.draft.parts).toEqual([
      { type: "text", text: "private" },
    ]);
  });
});
