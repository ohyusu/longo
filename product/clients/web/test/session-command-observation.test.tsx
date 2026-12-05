import { afterEach, expect, test, vi } from "vitest";
import { act, cleanup, render, screen } from "@testing-library/react";
import { SessionControlStore } from "@/product/session/session-control-store";
import { SessionWorkbench } from "@/product/session/session-workbench";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { intentStorage, readCut, sessionAuthority, sessionClient, submitOriginal } from "./runtime-fixtures/session-authority";

afterEach(() => { cleanup(); vi.useRealTimers(); });
const browserObservedAt = "2026-11-17T12:00:00.000Z";
const journalKey = "compileflow.original-session-intents.v1.parent";
function fixture() {
  const storage = intentStorage(); storage.setItem(journalKey, JSON.stringify([submitOriginal()]));
  const command = vi.fn(async () => ({ declaration: { apiVersion: "1", scope: "scope", status: "ABSENT_AT_READ", readCut } }));
  const { client, methods } = sessionClient({ command });
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  vi.spyOn(store, "observe").mockReturnValue(() => {});
  return { store, command, methods };
}
function renderStore(store: SessionControlStore) {
  return render(<ProductI18nProvider locale="en-US"><SessionWorkbench store={store} /></ProductI18nProvider>);
}
function browserClock() {
  vi.useFakeTimers({ toFake: ["Date"] }); vi.setSystemTime(new Date(browserObservedAt));
}

test("a failed initial lookup has a browser diagnostic time and no invented server observation", async () => {
  browserClock(); const f = fixture(); f.command.mockRejectedValueOnce(new Error("lookup unavailable"));
  await f.store.lookup(f.store.getSnapshot().commands[0]!.original);
  renderStore(f.store);
  expect(screen.getByRole("status").textContent).toBe("Browser lookup diagnostic at: " + browserObservedAt + " · lookup unavailable");
  expect(document.querySelector("time")?.getAttribute("datetime")).toBe(browserObservedAt);
  expect(screen.queryByText(/Server observation:/)).toBeNull();
  expect(f.store.getSnapshot().commands[0]?.lookup).toBeUndefined();
  expect(f.methods.offer).not.toHaveBeenCalled();
});

test("a failed later lookup keeps the old server cut time distinct from the browser failure and clears it only on a successful lookup", async () => {
  browserClock(); const f = fixture(); const original = f.store.getSnapshot().commands[0]!.original;
  await f.store.lookup(original);
  f.command.mockRejectedValueOnce(new Error("permission changed")); await f.store.recoverCommands();
  renderStore(f.store);
  expect(screen.getByText(/Latest lookup: ABSENT_AT_READ/).textContent).toBe("Latest lookup: ABSENT_AT_READ · Server observation: " + readCut.observedAt);
  expect(screen.getByRole("status").textContent).toBe("Browser lookup diagnostic at: " + browserObservedAt + " · permission changed");
  expect([...document.querySelectorAll("time")].map(time => time.getAttribute("datetime"))).toEqual([browserObservedAt, readCut.observedAt]);
  expect(f.store.getSnapshot().commands[0]?.lookup?.readCut).toEqual(readCut);
  await act(async () => { await f.store.recoverCommands(); });
  expect(screen.queryByRole("status")).toBeNull();
  expect(f.store.getSnapshot().commands[0]?.diagnosticObservation).toBeUndefined();
  expect(document.querySelector("time")?.getAttribute("datetime")).toBe(readCut.observedAt);
  expect(f.methods.offer).not.toHaveBeenCalled();
});

test("an offer failure does not inherit the source and time of an earlier lookup diagnostic", async () => {
  browserClock(); const f = fixture(); const original = f.store.getSnapshot().commands[0]!.original;
  f.command.mockRejectedValueOnce(new Error("lookup unavailable")); await f.store.recoverCommands();
  expect(f.store.getSnapshot().commands[0]?.diagnosticObservation?.source).toBe("BROWSER_LOOKUP");
  f.methods.offer.mockRejectedValueOnce(new Error("offer unavailable")); await f.store.retry(original);
  expect(f.store.getSnapshot().commands[0]?.diagnostic).toContain("Acceptance was not confirmed");
  expect(f.store.getSnapshot().commands[0]?.diagnosticObservation).toBeUndefined();
});
