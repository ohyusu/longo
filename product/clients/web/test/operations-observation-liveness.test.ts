import { readFileSync } from "node:fs";
import { URL as NodeURL } from "node:url";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

const resources = new NodeURL("../../../../services/longo-service/src/main/resources/operations/", import.meta.url);
const html = readFileSync(new NodeURL("operations.html", resources), "utf8");
const script = readFileSync(new NodeURL("operations.js", resources), "utf8");
const originalRun = "11111111-1111-4111-8111-111111111111";
const nextRun = "33333333-3333-4333-8333-333333333333";
const effects = ["22222222-2222-4222-8222-222222222222", "44444444-4444-4444-8444-444444444444"];
type HeldRead = { matches: (route: string, body: Record<string, unknown>) => boolean; entered: () => void; response: Promise<Response> };

function page(lane: "work" | "timeline", cursor: string | null) {
  const index = cursor === null ? 0 : Number(cursor.split("-").at(-1));
  return { items: lane === "work"
    ? [{ kind: "WAIT", elementId: "work-page-" + index, status: "WAITING" }]
    : [{ sequence: String(index + 1), code: "timeline-page-" + index, recordedAt: "2026-11-18T00:01:00Z" }],
    snapshotSequence: "4", ...(index < 3 ? { nextCursor: lane + "-" + (index + 1) } : {}) };
}

function start(paged = false) {
  history.replaceState(null, "", "/agent-operations/");
  const parsed = new DOMParser().parseFromString(html, "text/html");
  document.head.innerHTML = parsed.head.innerHTML;
  document.body.innerHTML = parsed.body.innerHTML;
  let held: HeldRead | undefined;
  const response = (body: unknown, status = 200) => ({
    ok: status >= 200 && status < 300, status, json: async () => body,
  }) as Response;
  vi.stubGlobal("fetch", vi.fn(async (request: URL | string, init: RequestInit = {}) => {
    const route = new URL(String(request)).pathname;
    const body = JSON.parse(String(init.body || "{}")) as Record<string, unknown>;
    if (held?.matches(route, body)) {
      const pending = held; held = undefined; pending.entered(); return pending.response;
    }
    const runId = route.split("/runs/")[1]!.split("/")[0]!;
    if (paged && route.endsWith("/work")) return response(page("work", body.cursor as string ?? null));
    if (paged && route.endsWith("/timeline")) return response(page("timeline", body.cursor as string ?? null));
    if (route.endsWith("/work")) return response({ items: effects.map(effectId => ({
      kind: "EFFECT", effectId, effectRef: btoa(effectId).replaceAll("=", ""), status: "UNKNOWN",
      reviewRequired: true, reviewRevision: "9007199254740993",
    })), nextCursor: "next-work" });
    if (route.endsWith("/timeline")) return response({ items: [], snapshotSequence: "1", nextCursor: "next-timeline" });
    if (route.endsWith("/inspection")) return response({ runId, input: "current authorized input" });
    return response({ runId, status: "WAITING", control: "ACTIVE", hasUnsettledWork: true, updatedAt: "2026-11-18T00:01:00Z" });
  }));
  window.eval(script);
  return {
    hold(matches: HeldRead["matches"]) {
      let resolve!: (value: Response) => void;
      let entered!: () => void;
      const pendingResponse = new Promise<Response>(done => { resolve = done; });
      const admission = new Promise<void>(done => { entered = done; });
      held = { matches, entered, response: pendingResponse };
      return {
        entered: admission,
        async allow(body: unknown) {
          resolve(response(body));
          await new Promise<void>(done => setTimeout(done, 0));
        },
        async deny() {
          resolve(response({ code: "ACCESS_DENIED", reconciliationOutcome: "NOT_ATTEMPTED" }, 403));
          // Let the original fetch/json/catch chain settle before checking the newer view.
          await new Promise<void>(done => setTimeout(done, 0));
        },
      };
    },
  };
}

async function lookup(runId: string) {
  fireEvent.change(screen.getByLabelText("运行编号"), { target: { value: runId } });
  fireEvent.submit(document.getElementById("lookup")!);
  await waitFor(() => expect(document.getElementById("notice")!.textContent).toContain("已读取当前状态"));
  expect(document.getElementById("summary")!.textContent).toContain(runId);
}

afterEach(() => {
  vi.unstubAllGlobals(); vi.restoreAllMocks();
  document.head.innerHTML = ""; document.body.innerHTML = "";
  history.replaceState(null, "", "/");
});

describe("operations read observation ownership", () => {

  it("applies a repeated timeline cursor only once when its first response arrives late", async () => {
    const fixture = start(true);
    await lookup(originalRun);
    const pending = fixture.hold((route, body) => route.endsWith("/timeline") && body.cursor === "timeline-1");
    fireEvent.click(document.getElementById("more-timeline")!);
    await pending.entered;
    fireEvent.click(document.getElementById("more-timeline")!);
    await waitFor(() => expect(document.getElementById("timeline")!.textContent).toContain("timeline-page-1"));
    const displayed = document.getElementById("timeline")!.textContent;
    await pending.allow(page("timeline", "timeline-1"));
    expect(document.getElementById("timeline")!.textContent).toBe(displayed);
    expect(document.getElementById("timeline")!.children).toHaveLength(2);
  });

  it.each(["work", "timeline"] as const)("retains the next %s page and cursor when an older page response arrives", async lane => {
    const fixture = start(true);
    await lookup(originalRun);
    const pending = fixture.hold((route, body) => route.endsWith("/" + lane) && body.cursor === lane + "-1");
    fireEvent.click(document.getElementById("more-" + lane)!);
    await pending.entered;
    fireEvent.click(document.getElementById("more-" + lane)!);
    await waitFor(() => expect(document.getElementById(lane)!.textContent).toContain(lane + "-page-1"));
    fireEvent.click(document.getElementById("more-" + lane)!);
    await waitFor(() => expect(document.getElementById(lane)!.textContent).toContain(lane + "-page-2"));
    const displayed = document.getElementById(lane)!.textContent;
    await pending.allow(page(lane, lane + "-1"));
    expect(document.getElementById(lane)!.textContent).toBe(displayed);
    fireEvent.click(document.getElementById("more-" + lane)!);
    await waitFor(() => expect(document.getElementById(lane)!.textContent).toContain(lane + "-page-3"));
    expect(document.getElementById("more-" + lane)!.hidden).toBe(true);
  });

  it.each(["work", "timeline"] as const)("ignores an older %s page denial after a newer page is displayed", async lane => {
    const fixture = start(true);
    await lookup(originalRun);
    const pending = fixture.hold((route, body) => route.endsWith("/" + lane) && body.cursor === lane + "-1");
    fireEvent.click(document.getElementById("more-" + lane)!);
    await pending.entered;
    fireEvent.click(document.getElementById("more-" + lane)!);
    await waitFor(() => expect(document.getElementById(lane)!.textContent).toContain(lane + "-page-1"));
    fireEvent.click(document.getElementById("more-" + lane)!);
    await waitFor(() => expect(document.getElementById(lane)!.textContent).toContain(lane + "-page-2"));
    const displayed = document.getElementById(lane)!.textContent;
    const notice = document.getElementById("notice")!.textContent;
    await pending.deny();
    expect(document.getElementById(lane + "-section")!.hidden).toBe(false);
    expect(document.getElementById("summary-section")!.hidden).toBe(false);
    expect(document.getElementById(lane)!.textContent).toBe(displayed);
    expect(document.getElementById("notice")!.textContent).toBe(notice);
  });

  it("retires old pagination controls while refreshing the first observation", async () => {
    const fixture = start(true);
    await lookup(originalRun);
    const pending = fixture.hold(route => route.endsWith("/runs/" + originalRun));
    fireEvent.click(document.getElementById("refresh")!);
    await pending.entered;
    for (const lane of ["work", "timeline"]) expect(document.getElementById("more-" + lane)!.hidden).toBe(true);
    await pending.allow({ runId: originalRun, status: "WAITING", control: "ACTIVE",
      hasUnsettledWork: true, updatedAt: "2026-11-18T00:02:00Z" });
    await waitFor(() => expect(document.getElementById("notice")!.textContent).toContain("已读取当前状态"));
    for (const lane of ["work", "timeline"]) {
      expect(document.getElementById(lane)!.textContent).toContain(lane + "-page-0");
      expect(document.getElementById("more-" + lane)!.hidden).toBe(false);
    }
  });
  it.each(["work", "timeline"] as const)("ignores a late %s page rejection after switching runs", async lane => {
    const fixture = start();
    await lookup(originalRun);
    const pending = fixture.hold((route, body) => route.endsWith("/" + lane) && body.cursor !== undefined);
    fireEvent.click(document.getElementById("more-" + lane)!);
    await pending.entered;
    await lookup(nextRun);
    fireEvent.click(screen.getAllByRole("button", { name: "核验凭证" })[0]!);
    const selection = document.getElementById("selection")!.textContent;
    const notice = document.getElementById("notice")!.textContent;
    await pending.deny();
    expect(document.getElementById("summary-section")!.hidden).toBe(false);
    expect(document.getElementById("work-section")!.hidden).toBe(false);
    expect(document.getElementById("summary")!.textContent).toContain(nextRun);
    expect(document.getElementById("selection")!.textContent).toBe(selection);
    expect(document.getElementById("notice")!.textContent).toBe(notice);
  });

  it.each(["success", "denial"] as const)("ignores an older overlapping inspection %s for the same selected effect", async outcome => {
    const fixture = start();
    await lookup(originalRun);
    fireEvent.click(screen.getAllByRole("button", { name: "核验凭证" })[0]!);
    const pending = fixture.hold(route => route.endsWith("/inspection"));
    fireEvent.click(screen.getByRole("button", { name: "查看原调用" }));
    await pending.entered;
    fireEvent.click(screen.getByRole("button", { name: "查看原调用" }));
    await waitFor(() => expect(document.getElementById("inspection")!.textContent).toContain("current authorized input"));
    const displayed = document.getElementById("inspection")!.textContent;
    const notice = document.getElementById("notice")!.textContent;
    if (outcome === "success") await pending.allow({ runId: originalRun, input: "older input observation" });
    else await pending.deny();
    for (const id of ["summary-section", "reconcile-section", "inspection"]) expect(document.getElementById(id)!.hidden).toBe(false);
    expect(document.getElementById("inspection")!.textContent).toBe(displayed);
    expect(document.getElementById("notice")!.textContent).toBe(notice);
  });

  it("ignores a late inspection rejection after choosing another effect in the same run", async () => {
    const fixture = start();
    await lookup(originalRun);
    fireEvent.click(screen.getAllByRole("button", { name: "核验凭证" })[0]!);
    const pending = fixture.hold(route => route.endsWith("/inspection"));
    fireEvent.click(screen.getByRole("button", { name: "查看原调用" }));
    await pending.entered;
    fireEvent.click(screen.getAllByRole("button", { name: "核验凭证" })[1]!);
    await pending.deny();
    expect(document.getElementById("reconcile-section")!.hidden).toBe(false);
    expect(document.getElementById("selection")!.textContent).toContain(effects[1]);
    fireEvent.click(screen.getByRole("button", { name: "查看原调用" }));
    await waitFor(() => expect(document.getElementById("inspection")!.textContent).toContain("current authorized input"));
  });
});
