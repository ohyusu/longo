import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { afterEach, expect, test, vi } from "vitest";
import { render, screen, cleanup, fireEvent } from "@testing-library/react";
import { LongoAppClient, LongoSessionClient, type AppByteTransport } from "@ohyusu/longo-app-client/client";
import { createAppRuntime } from "@/app/bootstrap/create-app-runtime";
import { AppWebSocketTransport } from "@/transport/app-websocket-transport";
import { SessionWorkbench } from "@/product/session/session-workbench";
import { initialization } from "./runtime-fixtures/session-initialization";

afterEach(() => { cleanup(); vi.restoreAllMocks(); vi.unstubAllEnvs(); vi.unstubAllGlobals(); window.sessionStorage.clear(); });
function connection() {
  vi.stubEnv("DEV", false); window.sessionStorage.clear();
  const entries = new Map<string, string>();
  vi.stubGlobal("localStorage", { getItem: (key: string) => entries.get(key) ?? null,
    setItem: (key: string, value: string) => entries.set(key, value), clear: () => entries.clear() });
  const transport: AppByteTransport = { readable: { async *[Symbol.asyncIterator]() { await new Promise<void>(() => {}); } },
    write: async () => {}, close: async () => ({ code: 0, signal: null }) };
  const connect = vi.spyOn(AppWebSocketTransport, "connect").mockImplementation(async ({ onState }) => {
    onState?.({ status: "ready", epoch: "E".repeat(22), sequence: 0 }); return transport as AppWebSocketTransport;
  });
  vi.spyOn(LongoAppClient.prototype, "initializeOrAttach").mockResolvedValue(initialization());
  return connect;
}
test("configured original authority selects the control workbench before any legacy Session or Run path", async () => {
  const connect = connection();
  vi.spyOn(LongoSessionClient.prototype, "authority").mockResolvedValue({ available: true, mode: "MANAGED",
    intentVersion: "cfa.command-intent/1", defaultCreateRequest: { releaseRef: `sha256:${"a".repeat(64)}` } });
  vi.spyOn(LongoSessionClient.prototype, "creationScope").mockResolvedValue({ declaration: { scope: "original-parent" } });
  const legacyList = vi.spyOn(LongoAppClient.prototype, "listSessions");
  const legacyOpen = vi.spyOn(LongoAppClient.prototype, "openSession");
  const legacyStart = vi.spyOn(LongoAppClient.prototype, "startRun");
  const runtime = await createAppRuntime({ host: "browser", initialSessionId: "bare-id-is-not-a-full-reference" });
  expect("sessions" in runtime).toBe(true); if (!("sessions" in runtime)) throw new Error("Original path missing");
  render(<ProductI18nProvider locale="en-US"><SessionWorkbench store={runtime.sessions} /></ProductI18nProvider>);
  expect(screen.getByText("Managed session")).toBeTruthy();
  expect(screen.getByText("Choose a task")).toBeTruthy();
  fireEvent.change(screen.getByLabelText("Next instruction"), { target: { value: "do not send before trusted READY" } });
  expect((screen.getByRole("button", { name: "Submit instruction" }) as HTMLButtonElement).disabled).toBe(true);
  expect(screen.getByText("New instructions are unavailable until workspace readiness can be confirmed by the authority.")).toBeTruthy();
  expect(screen.queryByRole("button", { name: "Approve this original operation" })).toBeNull();
  expect(connect).toHaveBeenCalledTimes(1);
  expect(legacyList).not.toHaveBeenCalled(); expect(legacyOpen).not.toHaveBeenCalled(); expect(legacyStart).not.toHaveBeenCalled();
});
test("authority discovery failure does not downgrade to the legacy execution chain", async () => {
  connection(); vi.spyOn(LongoSessionClient.prototype, "authority").mockRejectedValue(new Error("authority unavailable"));
  const legacyList = vi.spyOn(LongoAppClient.prototype, "listSessions"); const close = vi.spyOn(LongoAppClient.prototype, "close");
  await expect(createAppRuntime({ host: "browser" })).rejects.toThrow("authority unavailable");
  expect(legacyList).not.toHaveBeenCalled(); expect(close).toHaveBeenCalledTimes(1);
});
