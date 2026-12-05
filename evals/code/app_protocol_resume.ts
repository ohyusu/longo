import type { LongoAppClient } from "../../product/clients/typescript/src/client.js";

/** Read a stable transcript until the exact accepted input and Run are found. */
export async function probeTranscript(
  client: Pick<LongoAppClient, "readSessionTranscript">,
  sessionId: string,
  inputId: string,
  runId: string,
  maxItems: number,
): Promise<{ found: boolean; inputRestored: boolean; runRestored: boolean; items: number }> {
  let snapshotVersion = -1;
  let beforeSequence = 0;
  let inputRestored = false;
  let runRestored = false;
  let items = 0;
  let bytes = 0;
  const deadline = Date.now() + 30_000;
  for (let pageIndex = 0; pageIndex < 256; pageIndex++) {
    const remaining = deadline - Date.now();
    if (remaining <= 0) throw new Error("Session recovery evidence inspection deadline exceeded; presence is unknown");
    let timer: ReturnType<typeof setTimeout> | undefined;
    const page = await Promise.race([
      client.readSessionTranscript({ sessionId, snapshotVersion, beforeSequence, maxItems }),
      new Promise<never>((_, reject) => {
        timer = setTimeout(() => reject(new Error("Session recovery evidence inspection deadline exceeded; presence is unknown")), remaining);
      }),
    ]).finally(() => clearTimeout(timer));
    if (snapshotVersion !== -1 && page.snapshotVersion !== snapshotVersion) {
      throw new Error("Session recovery transcript snapshot changed during pagination");
    }
    snapshotVersion = page.snapshotVersion;
    items += page.items.length;
    bytes += new TextEncoder().encode(JSON.stringify(page)).length;
    if (bytes > 16 * 1024 * 1024) throw new Error("Session recovery evidence inspection byte budget exceeded; presence is unknown");
    inputRestored ||= page.items.some((item) => item.messageId === inputId && item.role === "USER");
    runRestored ||= page.items.some((item) => item.runId === runId);
    if (!page.found || (inputRestored && runRestored) || !page.hasMore) {
      return { found: page.found, inputRestored, runRestored, items };
    }
    if (page.items.length === 0 || page.nextBeforeSequence <= 0
      || (beforeSequence > 0 && page.nextBeforeSequence >= beforeSequence)) {
      throw new Error("Session recovery transcript cursor made no progress");
    }
    beforeSequence = page.nextBeforeSequence;
  }
  throw new Error("Session recovery evidence inspection page budget exceeded; presence is unknown");
}
