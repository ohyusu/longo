import { afterEach, expect, test, vi } from "vitest";
import { act, cleanup, fireEvent, render, screen } from "@testing-library/react";
import { SessionControlStore } from "@/product/session/session-control-store";
import { SessionWorkbench } from "@/product/session/session-workbench";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { intentStorage, readCut, sessionAuthority, sessionClient, turnObservation, turnTarget } from "./runtime-fixtures/session-authority";
import type { SessionDocument } from "@ohyusu/longo-app-client/client";
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });
const message = { outputId: "message-1", kind: "MESSAGE", contentRef: `sha256:${"a".repeat(64)}`, byteLength: "100", mediaType: "application/json" };
const artifact = { ...message, outputId: "artifact-1", kind: "ARTIFACT", contentRef: `sha256:${"b".repeat(64)}` };
function resultClient() {
  const original = turnObservation(turnTarget, "TERMINAL", 2);
  const value = original.turn as SessionDocument;
  const observation = { ...original, turn: { ...value, progress: { state: "TERMINAL", termination: { reason: "FAILED", code: "CHECK_FAILED", at: readCut.observedAt } },
    verification: { state: "FAILED" }, delivery: { state: "UNKNOWN" } } };
  const requests: unknown[] = [];
  const outputs = vi.fn(async (request: { originalTurn: SessionDocument; previousPage: SessionDocument }) => {
    requests.push(request);
    return { declaration: { apiVersion: "1", readCut, collectionRef: "outputs-1", items: request.previousPage.nextPageRef === "next" ? [artifact] : [message],
      ...(request.previousPage.nextPageRef === "next" ? {} : { nextPageRef: "next" }) } };
  });
  const content = vi.fn(async (request: { kind: string }) => ({ declaration: request.kind === "MESSAGE"
    ? { schema: "compileflow-agent.message-payload/v1", content: [{ type: "text", text: "The checks failed. <script>bad()</script>" }] }
    : { schema: "compileflow-agent.output-artifact/v1", artifactId: "report.txt", mediaType: "text/plain", byteLength: "42", contentDigest: `sha256:${"c".repeat(64)}`,
      locator: { type: "reference", mediaType: "text/plain", uri: "https://external.invalid/private/report.txt" } } }));
  return { ...sessionClient({ turn: async () => ({ declaration: observation }), outputs, content }), content, outputs, requests, observation };
}

test("complete fixed-cut outputs expose the answer, artifact and distinct failure/verification/delivery states", async () => {
  const fixture = resultClient(); const store = new SessionControlStore(fixture.client, sessionAuthority, "parent", intentStorage(), () => {});
  await store.select(turnTarget);
  expect(store.getSnapshot().outputs).toHaveLength(2);
  expect(fixture.outputs).toHaveBeenCalledTimes(2);
  expect(fixture.requests.every(request => (request as { originalTurn: unknown }).originalTurn === fixture.observation)).toBe(true);
  vi.spyOn(store, "observe").mockReturnValue(() => {});
  render(<ProductI18nProvider locale="en-US"><SessionWorkbench store={store} /></ProductI18nProvider>);
  expect(screen.getByText("The checks failed. <script>bad()</script>")).toBeTruthy();
  expect(screen.getByText("report.txt")).toBeTruthy();
  expect(screen.getByText(/Execution ended: FAILED/)).toBeTruthy();
  expect(screen.getByText("Verification: FAILED")).toBeTruthy();
  expect(screen.getByText("Delivery: UNKNOWN")).toBeTruthy();
  expect(document.querySelector("script")).toBeNull();
  expect(document.querySelector('a[href="https://external.invalid/private/report.txt"]')).toBeNull();
  expect(fixture.methods.offer).not.toHaveBeenCalled();
});

test("content denial preserves the original output reference and shows unavailability without fabricating an answer", async () => {
  const fixture = resultClient(); fixture.content.mockRejectedValue(new Error("FORBIDDEN"));
  const store = new SessionControlStore(fixture.client, sessionAuthority, "parent", intentStorage(), () => {});
  await store.select(turnTarget);
  expect(store.getSnapshot().outputs).toHaveLength(2);
  expect(store.getSnapshot().outputs[0]?.reference).toEqual(message);
  expect(store.getSnapshot().outputs[0]?.content).toBeUndefined();
  expect(store.getSnapshot().outputs[0]?.unavailable).toContain("FORBIDDEN");
  expect(fixture.methods.offer).not.toHaveBeenCalled();
});

test("disconnect and read-only reconnect rebuild results without a new execution or stale content", async () => {
  const fixture = resultClient(); const snapshot = fixture.methods.snapshot;
  const store = new SessionControlStore(fixture.client, sessionAuthority, "parent", intentStorage(), () => {});
  await store.select(turnTarget); expect(store.getSnapshot().outputs).toHaveLength(2);
  snapshot.mockRejectedValueOnce(new Error("connection lost"));
  await store.refresh(); expect(store.getSnapshot().outputs).toEqual([]);
  expect(store.getSnapshot().diagnostic).toContain("connection lost");
  await store.refresh(); expect(store.getSnapshot().outputs).toHaveLength(2);
  expect(store.getSnapshot().diagnostic).toBeUndefined();
  expect(fixture.methods.offer).not.toHaveBeenCalled();
});

test("incomplete output collection fails closed instead of displaying a partial result as complete", async () => {
  const fixture = resultClient(); fixture.outputs.mockResolvedValue({ declaration: { apiVersion: "1", readCut, collectionRef: "outputs-1", items: [message] } });
  const store = new SessionControlStore(fixture.client, sessionAuthority, "parent", intentStorage(), () => {});
  await store.select(turnTarget);
  expect(store.getSnapshot().outputs).toEqual([]); expect(store.getSnapshot().diagnostic).toContain("incomplete");
  expect(fixture.methods.offer).not.toHaveBeenCalled();
});

test("saved full task reference can reopen existing work in a fresh browser store without any command", async () => {
  const fixture = resultClient(); const store = new SessionControlStore(fixture.client, sessionAuthority, "parent", intentStorage(), () => {});
  await store.select(turnTarget); vi.spyOn(store, "observe").mockReturnValue(() => {});
  const view = render(<ProductI18nProvider locale="en-US"><SessionWorkbench store={store} /></ProductI18nProvider>);
  const download = screen.getByRole("link", { name: "Save reference file" });
  expect(download.getAttribute("download")).toBe("longo-session.json");
  const saved = JSON.parse(decodeURIComponent(download.getAttribute("href")!.split(",")[1]!));
  expect(saved).toEqual({ version: 1, ref: turnTarget, deliveryIntents: [] });
  view.unmount();
  const fresh = new SessionControlStore(fixture.client, sessionAuthority, "parent", intentStorage(), () => {});
  vi.spyOn(fresh, "observe").mockReturnValue(() => {});
  render(<ProductI18nProvider locale="en-US"><SessionWorkbench store={fresh} /></ProductI18nProvider>);
  fireEvent.click(screen.getByText("Open an existing task reference"));
  fireEvent.change(screen.getByLabelText("Paste saved task reference (JSON)"), { target: { value: JSON.stringify(saved) } });
  fireEvent.click(screen.getByRole("button", { name: "Import and open original task" }));
  await vi.waitFor(() => expect(fresh.getSnapshot().outputs).toHaveLength(2));
  expect(fresh.getSnapshot().selection).toEqual(turnTarget);
  expect(fixture.methods.offer).not.toHaveBeenCalled();
});

test("copying the original reference includes scope and Turn and never offers work", async () => {
  const fixture = resultClient(); const store = new SessionControlStore(fixture.client, sessionAuthority, "parent", intentStorage(), () => {});
  await store.select(turnTarget); vi.spyOn(store, "observe").mockReturnValue(() => {});
  const writeText = vi.fn().mockResolvedValue(undefined); vi.stubGlobal("navigator", { clipboard: { writeText } });
  render(<ProductI18nProvider locale="en-US"><SessionWorkbench store={store} /></ProductI18nProvider>);
  fireEvent.click(screen.getByRole("button", { name: "Copy task reference" }));
  expect(await screen.findByText("Task reference copied.")).toBeTruthy();
  expect(writeText).toHaveBeenCalledExactlyOnceWith(JSON.stringify({ version: 1, ref: turnTarget, deliveryIntents: [] }));
  expect(fixture.methods.offer).not.toHaveBeenCalled();
});

test("copy and download include delivery originals committed in another page after rendering", async () => {
  const fixture = resultClient();
  const storage = intentStorage();
  const store = new SessionControlStore(fixture.client, sessionAuthority, "parent", storage, () => {});
  await store.select(turnTarget);
  vi.spyOn(store, "observe").mockReturnValue(() => {});
  const writeText = vi.fn().mockResolvedValue(undefined);
  vi.stubGlobal("navigator", { clipboard: { writeText } });
  render(<ProductI18nProvider locale="en-US"><SessionWorkbench store={store} /></ProductI18nProvider>);
  const link = screen.getByRole("link", { name: "Save reference file" }) as HTMLAnchorElement;
  const original = { scope: turnTarget.scope, sessionId: turnTarget.sessionId, reviewRef: `sha256:${"a".repeat(64)}`,
    operationId: "11111111-1111-4111-8111-111111111111", expectedHeadOid: "a".repeat(40),
    expectedTreeOid: "b".repeat(40), previewDigest: "c".repeat(64), message: "Reviewed changes" };
  const key = "compileflow.original-session-deliveries.v1.parent";
  const other = { ...original, sessionId: "another-session", operationId: "22222222-2222-4222-8222-222222222222" };
  storage.setItem(key, JSON.stringify([original, other]));
  fireEvent.click(screen.getByRole("button", { name: "Copy task reference" }));
  expect(JSON.parse(writeText.mock.calls[0]![0])).toEqual({ version: 1, ref: turnTarget, deliveryIntents: [original] });
  const second = { ...original, reviewRef: `sha256:${"d".repeat(64)}`, operationId: "33333333-3333-4333-8333-333333333333" };
  storage.setItem(key, JSON.stringify([original, other, second]));
  // Stop the actual download after React has handled the link activation.
  document.addEventListener("click", event => event.preventDefault(), { once: true });
  fireEvent.click(link);
  expect(JSON.parse(decodeURIComponent(link.href.split(",")[1]!))).toEqual({
    version: 1, ref: turnTarget, deliveryIntents: [original, second],
  });
  expect(fixture.methods.offer).not.toHaveBeenCalled();
});

test("an unreadable delivery journal blocks copying and downloading until it can be read again", async () => {
  const fixture = resultClient();
  const storage = intentStorage();
  const key = "compileflow.original-session-deliveries.v1.parent";
  const store = new SessionControlStore(fixture.client, sessionAuthority, "parent", storage, () => {});
  await store.select(turnTarget);
  vi.spyOn(store, "observe").mockReturnValue(() => {});
  const writeText = vi.fn().mockResolvedValue(undefined);
  vi.stubGlobal("navigator", { clipboard: { writeText } });
  render(<ProductI18nProvider locale="en-US"><SessionWorkbench store={store} /></ProductI18nProvider>);
  const link = screen.getByRole("link", { name: "Save reference file" });
  storage.setItem(key, "{");
  fireEvent.click(screen.getByRole("button", { name: "Copy task reference" }));
  expect(writeText).not.toHaveBeenCalled();
  expect(fireEvent.click(link)).toBe(false);
  expect(store.getSnapshot().diagnostic).toBeTruthy();
  storage.setItem(key, "[]");
  fireEvent.click(screen.getByRole("button", { name: "Copy task reference" }));
  expect(await screen.findByText("Task reference copied.")).toBeTruthy();
  expect(writeText).toHaveBeenCalledOnce();
});

test("a copied reference confirmation disappears when the selected task reference changes", async () => {
  const fixture = resultClient(); const store = new SessionControlStore(fixture.client, sessionAuthority, "parent", intentStorage(), () => {});
  await store.select(turnTarget); vi.spyOn(store, "observe").mockReturnValue(() => {});
  const writeText = vi.fn().mockResolvedValue(undefined); vi.stubGlobal("navigator", { clipboard: { writeText } });
  render(<ProductI18nProvider locale="en-US"><SessionWorkbench store={store} /></ProductI18nProvider>);
  fireEvent.click(screen.getByRole("button", { name: "Copy task reference" }));
  expect(await screen.findByText("Task reference copied.")).toBeTruthy();
  await act(async () => { await store.select({ ...turnTarget, turnId: "another-turn" }); });
  expect(screen.queryByText("Task reference copied.")).toBeNull();
  expect(fixture.methods.offer).not.toHaveBeenCalled();
});

test("a late clipboard completion cannot confirm that a newly selected task reference was copied", async () => {
  const fixture = resultClient(); const store = new SessionControlStore(fixture.client, sessionAuthority, "parent", intentStorage(), () => {});
  await store.select(turnTarget); vi.spyOn(store, "observe").mockReturnValue(() => {});
  let copied!: () => void;
  const writeText = vi.fn(() => new Promise<void>(resolve => { copied = resolve; }));
  vi.stubGlobal("navigator", { clipboard: { writeText } });
  render(<ProductI18nProvider locale="en-US"><SessionWorkbench store={store} /></ProductI18nProvider>);
  fireEvent.click(screen.getByRole("button", { name: "Copy task reference" }));
  await act(async () => { await store.select({ ...turnTarget, turnId: "newer-turn" }); });
  await act(async () => { copied(); });
  expect(screen.queryByText("Task reference copied.")).toBeNull();
  expect(writeText).toHaveBeenCalledExactlyOnceWith(JSON.stringify({ version: 1, ref: turnTarget, deliveryIntents: [] }));
  expect(fixture.methods.offer).not.toHaveBeenCalled();
});

test("a restored accepted creation still displays its unresolved projection failure", async () => {
  const { admission } = await import("./runtime-fixtures/session-authority");
  const original = { method: "session/create", params: { parentScope: "parent", commandKey: "create-unprojected", intentVersion: "cfa.command-intent/1",
    retryOriginal: false, request: sessionAuthority.defaultCreateRequest } } as const;
  const storage = intentStorage(); storage.setItem("compileflow.original-session-intents.v1.parent", JSON.stringify([{ original,
    accepted: { ...admission(original), projectionFailure: "projection-write-failed" } }]));
  const fixture = resultClient(); const store = new SessionControlStore(fixture.client, sessionAuthority, "parent", storage, () => {});
  vi.spyOn(store, "observe").mockReturnValue(() => {});
  render(<ProductI18nProvider locale="en-US"><SessionWorkbench store={store} /></ProductI18nProvider>);
  expect(screen.getByText("Accepted command retained; the local projection needs repair.")).toBeTruthy();
  expect(store.getSnapshot().commands[0]?.retired).not.toBe(true);
});
