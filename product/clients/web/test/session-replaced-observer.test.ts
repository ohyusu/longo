import { expect, test, vi } from "vitest";
import type { OriginalSessionCommand, SessionCommandResult, TurnTargetParams } from "@ohyusu/longo-app-client/client";
import { SessionControlStore } from "@/product/session/session-control-store";
import { admission, intentStorage, sessionAuthority, sessionClient, submitOriginal, turnObservation } from "./runtime-fixtures/session-authority";

test("a replaced renderer observing its lost acknowledgement cannot erase the active renderer's command on reload", async () => {
  const storage = intentStorage();
  const oldOriginal = submitOriginal("prior-command");
  storage.setItem("compileflow.original-session-intents.v1.parent", JSON.stringify([oldOriginal]));
  const replaced = sessionClient({ command: vi.fn().mockRejectedValue(new Error("transport closed")) });
  const oldPage = new SessionControlStore(replaced.client, sessionAuthority, "parent", storage, () => {});
  const active = sessionClient();
  const currentPage = new SessionControlStore(active.client, sessionAuthority, "parent", storage, () => {});
  await currentPage.retry(currentPage.getSnapshot().commands[0]!.original);
  await currentPage.select({ scope: "scope", sessionId: "new-task" });
  await currentPage.submit("keep this new command");
  expect(currentPage.getSnapshot().commands[1]?.accepted?.disposition).toBe("ACCEPTED");
  const newKey = currentPage.getSnapshot().commands[1]!.original.params.commandKey;

  const write = vi.spyOn(storage, "setItem");
  await oldPage.recoverCommands();
  expect(oldPage.getSnapshot().commands[0]?.diagnostic).toContain("transport closed");
  expect(replaced.methods.offer).not.toHaveBeenCalled();
  expect(write).not.toHaveBeenCalled();
  const reloaded = new SessionControlStore(active.client, sessionAuthority, "parent", storage, () => {});
  expect(reloaded.getSnapshot().commands.map(card => card.original.params.commandKey)).toEqual(["prior-command", newKey]);
  expect(reloaded.getSnapshot().commands.map(card => card.accepted?.disposition)).toEqual(["ACCEPTED", "ACCEPTED"]);
});

test("an outdated renderer cannot replace newer commands or offer new bytes after its journal diverges", async () => {
  const storage = intentStorage();
  const replaced = sessionClient(), active = sessionClient();
  const oldPage = new SessionControlStore(replaced.client, sessionAuthority, "parent", storage, () => {});
  await oldPage.select({ scope: "scope", sessionId: "old-task" });
  const currentPage = new SessionControlStore(active.client, sessionAuthority, "parent", storage, () => {});
  await currentPage.select({ scope: "scope", sessionId: "new-task" });
  await currentPage.submit("accepted by the current owner");
  const write = vi.spyOn(storage, "setItem");

  await oldPage.submit("stale workbench input");
  expect(write).not.toHaveBeenCalled();
  expect(replaced.methods.offer).not.toHaveBeenCalled();
  expect(oldPage.getSnapshot().diagnostic).toContain("Reopen");
  const reloaded = new SessionControlStore(active.client, sessionAuthority, "parent", storage, () => {});
  expect(reloaded.getSnapshot().commands).toHaveLength(1);
  expect(reloaded.getSnapshot().commands[0]?.original).toEqual(currentPage.getSnapshot().commands[0]?.original);
  expect(reloaded.getSnapshot().commands[0]?.accepted?.disposition).toBe("ACCEPTED");
});

test.each([false, true])("late admission preserves both commands and prior retirement (already retired: %s)", async retired => {
  const storage = intentStorage();
  let accept!: (value: SessionCommandResult) => void;
  const pending = new Promise<SessionCommandResult>(resolve => { accept = resolve; });
  const oldOffer = vi.fn(async (_original: OriginalSessionCommand) => pending);
  const replaced = sessionClient({ offer: oldOffer });
  const active = sessionClient({ turn: async (target: TurnTargetParams) => ({ declaration: turnObservation(target, "TERMINAL") }) });
  const oldPage = new SessionControlStore(replaced.client, sessionAuthority, "parent", storage, () => {});
  await oldPage.select({ scope: "scope", sessionId: "old-task" });
  const first = oldPage.submit("still awaiting admission");
  await vi.waitFor(() => expect(oldOffer).toHaveBeenCalledTimes(1));
  const original = oldOffer.mock.calls[0]![0];
  const currentPage = new SessionControlStore(active.client, sessionAuthority, "parent", storage, () => {});
  if (retired) {
    await currentPage.retry(currentPage.getSnapshot().commands[0]!.original);
    await currentPage.refresh();
    expect(currentPage.getSnapshot().commands[0]?.retired).toBe(true);
  }
  await currentPage.select({ scope: "scope", sessionId: "new-task" });
  await currentPage.submit("accepted by the current owner");
  const second = currentPage.getSnapshot().commands[1]!;

  accept(admission(original)); await first;
  const reloaded = new SessionControlStore(active.client, sessionAuthority, "parent", storage, () => {});
  expect(reloaded.getSnapshot().commands.map(card => card.original)).toEqual([original, second.original]);
  expect(reloaded.getSnapshot().commands.map(card => card.accepted)).toEqual([admission(original), second.accepted]);
  expect(oldOffer).toHaveBeenCalledTimes(1);
  expect(Boolean(reloaded.getSnapshot().commands[0]?.retired)).toBe(retired);
  expect(active.methods.offer).toHaveBeenCalledTimes(retired ? 2 : 1);
});

test("the first cancel in an older tab reads a changed journal under lock without losing other work", async () => {
  const storage = intentStorage();
  const client = sessionClient();
  const earlier = new SessionControlStore(client.client, sessionAuthority, "parent", storage, () => {});
  await earlier.select({ scope: "scope", sessionId: "session", turnId: "turn" });
  const other = submitOriginal("new-work");
  storage.setItem("compileflow.original-session-intents.v1.parent", JSON.stringify([{ original: other }]));
  await earlier.cancel();
  expect(client.methods.offer).toHaveBeenCalledOnce();
  expect(earlier.getSnapshot().commands.map(card => card.original.method)).toEqual(["session/submit", "turn/cancel"]);
});
