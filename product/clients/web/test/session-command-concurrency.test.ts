import { expect, test, vi } from "vitest";
import type { OriginalSessionCommand, TurnTargetParams } from "@ohyusu/longo-app-client/client";
import { SessionControlStore, type SessionIntentStorage } from "@/product/session/session-control-store";
import { admission, intentStorage, sessionAuthority, sessionClient, submitOriginal, turnObservation, turnTarget } from "./runtime-fixtures/session-authority";

const journal = "compileflow.original-session-intents.v1.parent";

function gatedJournal() {
  let release!: () => void;
  let tail = new Promise<void>(ok => { release = ok; });
  let locked = false;
  const storage: SessionIntentStorage = {
    ...intentStorage(),
    withLock<T>(key: string, update: () => T) {
      expect(key).toBe(journal);
      const result = tail.then(() => {
        locked = true;
        try { return update(); } finally { locked = false; }
      });
      tail = result.then(() => {}, () => {});
      return result;
    },
  };
  const offer = vi.fn(async (original: OriginalSessionCommand) => {
    expect(locked).toBe(false);
    return admission(original);
  });
  const { client } = sessionClient({ offer });
  const page = () => new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  return { storage, release, offer, page };
}

test("identical unresolved submissions are checked again after the competing renderer retains its original", async () => {
  const f = gatedJournal();
  f.offer.mockRejectedValue(new Error("lost ACK"));
  const a = f.page(), b = f.page();
  await Promise.all([a.select(turnTarget), b.select(turnTarget)]);
  const pending = [a.submit("same instruction"), b.submit("same instruction")];
  expect(f.offer).not.toHaveBeenCalled();
  f.release(); await Promise.all(pending);
  expect(f.offer).toHaveBeenCalledTimes(1);
  expect(b.getSnapshot().diagnostic).toContain("already retained");
  expect(f.page().getSnapshot().commands.map(card => card.original)).toEqual([f.offer.mock.calls[0]![0]]);
});

test("competitors share the final available work slot in a legacy journal", async () => {
  const f = gatedJournal();
  f.storage.setItem(journal, JSON.stringify(Array.from({ length: 127 }, (_, n) => submitOriginal("earlier-" + n))));
  const a = f.page(), b = f.page();
  await Promise.all([a.select(turnTarget), b.select(turnTarget)]);
  const pending = [a.submit("first"), b.submit("second")];
  f.release(); await Promise.all(pending);
  expect(f.offer).toHaveBeenCalledTimes(1);
  expect(b.getSnapshot().diagnostic).toContain("capacity");
  const recovered = f.page().getSnapshot().commands;
  expect(recovered).toHaveLength(128);
  expect(recovered.at(-1)?.accepted?.disposition).toBe("ACCEPTED");
});

test("a quota failure releases the journal for its next writer without offering the failed command", async () => {
  const f = gatedJournal();
  const a = f.page(), b = f.page();
  await Promise.all([a.select(turnTarget), b.select(turnTarget)]);
  vi.spyOn(f.storage, "setItem").mockImplementationOnce(() => { throw new DOMException("quota full", "QuotaExceededError"); });
  const pending = [a.submit("fails locally"), b.submit("retained by next writer")];
  f.release(); await Promise.all(pending);
  expect(a.getSnapshot().diagnostic).toContain("quota full");
  expect(f.offer).toHaveBeenCalledTimes(1);
  const recovered = f.page().getSnapshot().commands;
  expect(recovered).toHaveLength(1);
  expect(recovered[0]?.original).toEqual(f.offer.mock.calls[0]![0]);
  expect(recovered[0]?.accepted?.disposition).toBe("ACCEPTED");
});

test("a queued control remains with its original Turn after switching tasks while the lock is held", async () => {
  const f = gatedJournal(), page = f.page();
  await page.select(turnTarget);
  const pending = page.cancel();
  const next = { scope: "new-scope", sessionId: "new-session" };
  await page.select(next);
  f.release(); await pending;
  expect(f.offer.mock.calls[0]?.[0]).toMatchObject({ method: "turn/cancel", params: turnTarget });
  expect(f.page().getSnapshot().commands[0]?.accepted?.disposition).toBe("ACCEPTED");
  expect(page.getSnapshot().selection).toEqual(next);
});

test("a failed local retirement write leaves the observed terminal Turn and its original receipt readable", async () => {
  const storage = intentStorage(), original = submitOriginal();
  storage.setItem(journal, JSON.stringify([{ original, accepted: admission(original) }]));
  vi.spyOn(storage, "setItem").mockImplementation(() => { throw new DOMException("quota full", "QuotaExceededError"); });
  const { client } = sessionClient({ turn: async (target: TurnTargetParams) => ({ declaration: turnObservation(target, "TERMINAL") }) });
  const page = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  await page.openCommand(page.getSnapshot().commands[0]!.original);
  expect(page.getSnapshot().turn?.turn).toMatchObject({ progress: { state: "TERMINAL" } });
  expect(page.getSnapshot().diagnostic).toContain("quota full");
  expect(page.getSnapshot().commands[0]?.accepted).toEqual(admission(original));
  expect(page.getSnapshot().commands[0]?.retired).not.toBe(true);
});
