import { describe, expect, test, vi } from "vitest";
import type { LongoAppClient } from "@ohyusu/longo-app-client/client";
import { createEmptyPromptDraft, promptDraftToProductState } from "@ohyusu/longo-app-client/prompt";
import { persistProductState, sameProductDraft } from "@/app/bootstrap/product-state-persistence";
import { createDefaultProductState } from "@/product/state/product-state";

const source = { ...createDefaultProductState(""), revision: 4,
  draft: { ...createEmptyPromptDraft(), parts: [{ type: "text" as const, text: "Submitted task" }],
    metadata: { input: "submitted", session: "task-1" } } };
const cleared = { ...source, draft: createEmptyPromptDraft() };
const retained = { ...source, draft: promptDraftToProductState(source.draft) };
type StateClient = Pick<LongoAppClient, "readProductState" | "updateProductState">;

describe("Java-owned conditional Product State cleanup", () => {
  test("ignores JSON object key order but preserves exact submission identity", () => {
    expect(sameProductDraft(source.draft, { ...source.draft,
      metadata: { session: "task-1", input: "submitted" } })).toBe(true);
    expect(sameProductDraft(source.draft, { ...source.draft,
      metadata: { ...source.draft.metadata, input: "new-input" } })).toBe(false);
  });

  test("clears the original slot while preserving subsequently changed preferences", async () => {
    const current = { ...retained, revision: 8, preferences: { ...retained.preferences, theme: "DARK" as const } };
    const client = {
      readProductState: vi.fn(async () => current),
      updateProductState: vi.fn<StateClient["updateProductState"]>(async (input) => ({
        applied: true, state: { ...current, revision: 9, draft: input.draft },
      })),
    };
    const result = await persistProductState(client, cleared, source.draft);
    expect(client.updateProductState).toHaveBeenCalledWith({ expectedRevision: 8, sessionId: "",
      preferences: current.preferences, draft: promptDraftToProductState(cleared.draft) });
    expect(result).toMatchObject({ revision: 9, preferences: { theme: "DARK" }, draft: { parts: [] } });
  });

  test("does not clear a newer draft that was saved before the receipt", async () => {
    const newer = { ...source.draft, parts: [{ type: "text" as const, text: "A different task" }] };
    const client = {
      readProductState: vi.fn(async () => ({ ...retained, revision: 8, draft: promptDraftToProductState(newer) })),
      updateProductState: vi.fn<StateClient["updateProductState"]>(),
    };
    const result = await persistProductState(client, cleared, source.draft);
    expect(client.updateProductState).not.toHaveBeenCalled();
    expect(result.draft.parts).toEqual(newer.parts);
  });

  test("rechecks draft ownership on a CAS conflict instead of overwriting the winner", async () => {
    const newer = { ...source.draft, metadata: { ...source.draft.metadata, input: "new-input" } };
    const client = {
      readProductState: vi.fn(async () => retained),
      updateProductState: vi.fn<StateClient["updateProductState"]>(async () => ({
        applied: false, state: { ...retained, revision: 5, draft: promptDraftToProductState(newer) },
      })),
    };
    const result = await persistProductState(client, cleared, source.draft);
    expect(client.updateProductState).toHaveBeenCalledTimes(1);
    expect(result.draft.metadata.input).toBe("new-input");
  });

  test("ordinary ordered saves retain bounded conflict retries without an extra read", async () => {
    const client = {
      readProductState: vi.fn<StateClient["readProductState"]>(),
      updateProductState: vi.fn<StateClient["updateProductState"]>(async () => ({
        applied: false, state: { ...retained, revision: 5 },
      })),
    };
    await expect(persistProductState(client, source)).rejects.toThrow("revision conflict");
    expect(client.readProductState).not.toHaveBeenCalled();
    expect(client.updateProductState).toHaveBeenCalledTimes(3);
  });
  test("returns the actual acknowledgement draft instead of synthesizing the requested value", async () => {
    const actual = { ...retained, revision: 5, draft: promptDraftToProductState(createEmptyPromptDraft()) };
    const client = {
      readProductState: vi.fn<StateClient["readProductState"]>(),
      updateProductState: vi.fn<StateClient["updateProductState"]>(async () => ({ applied: true, state: actual })),
    };
    const result = await persistProductState(client, source);
    expect(result.draft.parts).toEqual([]);
    expect(sameProductDraft(result.draft, source.draft)).toBe(false);
  });

});
