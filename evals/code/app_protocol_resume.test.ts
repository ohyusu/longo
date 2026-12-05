import { expect, test } from "bun:test";
import { probeTranscript } from "./app_protocol_resume.js";
import type { LongoAppClient } from "../../product/clients/typescript/src/client.js";

test("resume follows a frozen transcript to the older accepted input", async () => {
  const requested: unknown[] = [];
  const client = { readSessionTranscript: async (params: any) => {
    requested.push(params);
    return params.beforeSequence === 0
      ? { sessionId: "s", found: true, snapshotVersion: 12, beforeSequence: 0,
        items: [{ messageId: "later", role: "ASSISTANT", runId: "r" }], hasMore: true, nextBeforeSequence: 8 }
      : { sessionId: "s", found: true, snapshotVersion: 12, beforeSequence: 8,
        items: [{ messageId: "input", role: "USER", runId: "r" }], hasMore: false, nextBeforeSequence: 0 };
  } } as Pick<LongoAppClient, "readSessionTranscript">;
  expect(await probeTranscript(client, "s", "input", "r", 50)).toEqual({ found: true, inputRestored: true, runRestored: true, items: 2 });
  expect(requested).toEqual([
    { sessionId: "s", snapshotVersion: -1, beforeSequence: 0, maxItems: 50 },
    { sessionId: "s", snapshotVersion: 12, beforeSequence: 8, maxItems: 50 },
  ]);
});

for (const fault of ["changed", "stalled", "missing"] as const) {
  test(`resume distinguishes ${fault} evidence`, async () => {
    let reads = 0;
    const client = { readSessionTranscript: async (params: any) => ({
      sessionId: "s", found: true, snapshotVersion: ++reads === 1 || fault !== "changed" ? 12 : 13,
      beforeSequence: params.beforeSequence,
      items: [{ messageId: "later", role: "ASSISTANT", runId: "r" }],
      hasMore: fault !== "missing", nextBeforeSequence: 8,
    }) } as Pick<LongoAppClient, "readSessionTranscript">;
    const outcome = probeTranscript(client, "s", "input", "r", 50);
    if (fault === "missing") expect(await outcome).toMatchObject({ found: true, inputRestored: false });
    else await expect(outcome).rejects.toThrow(fault === "changed" ? "snapshot changed" : "no progress");
  });
}
