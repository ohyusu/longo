import { readFileSync } from "node:fs";
import { URL as NodeURL } from "node:url";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";

const resources = new NodeURL("../../../../services/longo-service/src/main/resources/operations/", import.meta.url);
const html = readFileSync(new NodeURL("operations.html", resources), "utf8");
const script = readFileSync(new NodeURL("operations.js", resources), "utf8");
const runId = "11111111-1111-4111-8111-111111111111";
const effects = ["22222222-2222-4222-8222-222222222222", "44444444-4444-4444-8444-444444444444"];

afterEach(() => {
  vi.unstubAllGlobals(); vi.restoreAllMocks();
  document.head.innerHTML = ""; document.body.innerHTML = "";
  history.replaceState(null, "", "/");
});

it("preserves the new inspection when an old gateway denial arrives after selecting A, B, then A again", async () => {
  history.replaceState(null, "", "/agent-operations/");
  const parsed = new DOMParser().parseFromString(html, "text/html");
  document.head.innerHTML = parsed.head.innerHTML;
  document.body.innerHTML = parsed.body.innerHTML;
  let completeOld!: (value: Response) => void;
  const oldResponse = new Promise<Response>(resolve => { completeOld = resolve; });
  let inspectionCalls = 0;
  const response = (body: unknown) => new Response(JSON.stringify(body), { status: 200 });
  vi.stubGlobal("fetch", vi.fn(async (request: URL | string) => {
    const route = new URL(String(request)).pathname;
    if (route.endsWith("/inspection")) {
      if (++inspectionCalls === 1) return oldResponse;
      return response({ runId, input: "new authorized inspection for A" });
    }
    if (route.endsWith("/work")) return response({ items: effects.map(effectId => ({
      kind: "EFFECT", effectId, effectRef: btoa(effectId).replaceAll("=", ""),
      status: "UNKNOWN", reviewRequired: true, reviewRevision: "9007199254740993",
    })) });
    if (route.endsWith("/timeline")) return response({ items: [], snapshotSequence: "1" });
    return response({ runId, status: "WAITING", control: "ACTIVE", hasUnsettledWork: true,
      updatedAt: "2026-11-18T00:01:00Z" });
  }));
  window.eval(script);
  fireEvent.change(screen.getByLabelText("运行编号"), { target: { value: runId } });
  fireEvent.submit(document.getElementById("lookup")!);
  await waitFor(() => expect(document.getElementById("notice")!.textContent).toContain("已读取当前状态"));
  const buttons = screen.getAllByRole("button", { name: "核验凭证" });
  fireEvent.click(buttons[0]!);
  fireEvent.click(screen.getByRole("button", { name: "查看原调用" }));
  await waitFor(() => expect(inspectionCalls).toBe(1));
  fireEvent.click(buttons[1]!);
  fireEvent.click(buttons[0]!);
  fireEvent.click(screen.getByRole("button", { name: "查看原调用" }));
  await waitFor(() => expect(document.getElementById("inspection")!.textContent)
    .toContain("new authorized inspection for A"));
  expect(inspectionCalls).toBe(2);
  const notice = document.getElementById("notice")!.textContent;
  completeOld(new Response("", { status: 403 }));
  // Observe the old native Response.json rejection and the complete async catch chain.
  await new Promise<void>(resolve => setTimeout(resolve, 0));
  for (const id of ["summary-section", "work-section", "reconcile-section", "inspection"]) {
    expect(document.getElementById(id)!.hidden).toBe(false);
  }
  expect(document.getElementById("summary")!.textContent).toContain(runId);
  expect(document.getElementById("selection")!.textContent).toContain(effects[0]);
  expect(document.getElementById("inspection")!.textContent).toContain("new authorized inspection for A");
  expect(document.getElementById("notice")!.textContent).toBe(notice);
});
