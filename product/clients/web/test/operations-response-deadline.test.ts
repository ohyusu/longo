import { readFileSync } from "node:fs";
import { URL as NodeURL } from "node:url";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

const resources = new NodeURL("../../../../services/longo-service/src/main/resources/operations/", import.meta.url);
const html = readFileSync(new NodeURL("operations.html", resources), "utf8");
const script = readFileSync(new NodeURL("operations.js", resources), "utf8");
const runId = "11111111-1111-4111-8111-111111111111";
const effectId = "22222222-2222-4222-8222-222222222222";
const releases: Array<() => void> = [];

function start() {
  history.replaceState(null, "", "/agent-operations/");
  const parsed = new DOMParser().parseFromString(html, "text/html");
  document.head.innerHTML = parsed.head.innerHTML;
  document.body.innerHTML = parsed.body.innerHTML;
  const requests: Array<{ route: string; body: string }> = [];
  const state = { runId, status: "WAITING", control: "ACTIVE", hasUnsettledWork: true,
    updatedAt: "2026-11-19T00:00:00Z" };
  const known = { run: state, proofKind: "OPERATION_RESULT", resultSubmitted: true, toolOutcome: "SUCCEEDED" };
  let hold: { suffix: string; phase: "headers" | "body"; status: number; entered: () => void } | undefined;
  let signal: AbortSignal | undefined;
  let aborted = 0;
  const response = (data: unknown, status = 200): Response =>
    ({ ok: status >= 200 && status < 300, status, json: async () => data }) as Response;
  const stalled = <T,>(result: T, requestSignal: AbortSignal | undefined): Promise<T> =>
    new Promise<T>((resolve, reject) => {
      const abort = () => { ++aborted; reject(requestSignal?.reason ?? new DOMException("Aborted", "AbortError")); };
      releases.push(() => { requestSignal?.removeEventListener("abort", abort); resolve(result); });
      requestSignal?.addEventListener("abort", abort, { once: true });
      if (requestSignal?.aborted) abort();
    });
  vi.stubGlobal("fetch", vi.fn(async (request: URL | string, init: RequestInit = {}) => {
    const route = new URL(String(request)).pathname;
    if (route.endsWith("/reconcile")) requests.push({ route, body: String(init.body) });
    if (hold && route.endsWith(hold.suffix)) {
      const pending = hold; hold = undefined;
      signal = init.signal ?? undefined;
      pending.entered();
      const body = pending.status === 200 ? known : { code: "ACCESS_DENIED", reconciliationOutcome: "UNKNOWN" };
      if (pending.phase === "headers") return stalled(response(body, pending.status), signal);
      return { ok: pending.status === 200, status: pending.status, json: () => stalled(body, signal) } as Response;
    }
    if (route.endsWith("/reconcile")) return response(known);
    if (route.endsWith("/work")) return response({ items: [{
      kind: "EFFECT", effectId, effectRef: btoa(effectId).replaceAll("=", ""), status: "UNKNOWN",
      reviewRequired: true, reviewRevision: "9007199254740993",
    }] });
    if (route.endsWith("/timeline")) return response({ items: [], snapshotSequence: "1" });
    if (route.endsWith("/inspection")) return response({ runId, input: "authorized original input" });
    return response(state);
  }));
  window.eval(script);
  return {
    requests,
    get aborted() { return aborted; },
    hold(suffix: string, phase: "headers" | "body", status = 200) {
      let entered!: () => void;
      const admission = new Promise<void>(done => { entered = done; });
      hold = { suffix, phase, status, entered };
      return admission;
    },
  };
}

async function selectEffect() {
  fireEvent.change(screen.getByLabelText("运行编号"), { target: { value: runId } });
  fireEvent.submit(document.getElementById("lookup")!);
  await waitFor(() => expect(document.getElementById("notice")!.textContent).toContain("已读取当前状态"));
  fireEvent.click(screen.getByRole("button", { name: "核验凭证" }));
  fireEvent.change(screen.getByLabelText("处理理由"), { target: { value: "核对原发布凭证" } });
  fireEvent.change(screen.getByLabelText("关联工单编号（可选）"), { target: { value: "INC-19" } });
}

afterEach(async () => {
  for (const release of releases.splice(0)) release();
  if (vi.isFakeTimers()) {
    await vi.runAllTimersAsync();
    vi.useRealTimers();
  }
  vi.unstubAllGlobals(); vi.restoreAllMocks();
  document.head.innerHTML = ""; document.body.innerHTML = "";
  history.replaceState(null, "", "/");
});

describe("operations response observation deadline", () => {
  it.each(["headers", "body"] as const)(
    "releases the page after stalled %s while retaining exactly the original reconciliation",
    async phase => {
      const fixture = start();
      await selectEffect();
      vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });
      const entered = fixture.hold("/reconcile", phase);
      fireEvent.submit(document.getElementById("reconcile")!);
      await entered;
      await vi.advanceTimersByTimeAsync(30_000);
      const retry = document.getElementById("retry") as HTMLButtonElement;
      expect(retry.hidden).toBe(false);
      expect(retry.disabled).toBe(false);
      expect(document.getElementById("notice")!.textContent).toContain("等待响应超时");
      expect(document.getElementById("reconcile-result")!.textContent).toContain("本次结果尚未确认");
      expect(fixture.aborted).toBe(1);
      expect(fixture.requests).toHaveLength(1);
      expect(vi.getTimerCount()).toBe(0);
      // Another full observation interval never retries a command on the operator's behalf.
      await vi.advanceTimersByTimeAsync(30_000);
      expect(fixture.requests).toHaveLength(1);
      fireEvent.click(retry);
      await vi.advanceTimersByTimeAsync(0);
      expect(fixture.requests).toHaveLength(2);
      expect(fixture.requests[1]).toEqual(fixture.requests[0]);
      expect(document.getElementById("reconcile-result")!.textContent).toContain("原业务结果已提交结清");
      expect(vi.getTimerCount()).toBe(0);
    },
  );

  it.each([401, 403])("clears disclosed content after a stalled %s body without inferring non-admission", async status => {
    const fixture = start();
    await selectEffect();
    fireEvent.click(screen.getByRole("button", { name: "查看原调用" }));
    await waitFor(() => expect(document.getElementById("inspection")!.hidden).toBe(false));
    vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });
    const entered = fixture.hold("/reconcile", "body", status);
    fireEvent.submit(document.getElementById("reconcile")!);
    await entered;
    await vi.advanceTimersByTimeAsync(30_000);
    expect(document.getElementById("inspection")!.textContent).toBe("");
    expect(document.getElementById("summary-section")!.hidden).toBe(true);
    expect(document.getElementById("resolution-section")!.hidden).toBe(false);
    expect(document.getElementById("reconcile-result")!.textContent).toContain("本次结果尚未确认");
    expect(document.getElementById("notice")!.textContent)
      .toContain(status === 401 ? "登录已失效" : "当前身份没有这项权限");
    expect((document.getElementById("retry") as HTMLButtonElement).disabled).toBe(false);
    expect(fixture.aborted).toBe(1);
    expect(fixture.requests).toHaveLength(1);
    expect(vi.getTimerCount()).toBe(0);
  });

  it("does not let a timed-out old inspection clear a newer authorized observation", async () => {
    const fixture = start();
    await selectEffect();
    vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });
    const entered = fixture.hold("/inspection", "headers");
    fireEvent.click(screen.getByRole("button", { name: "查看原调用" }));
    await entered;
    fireEvent.click(screen.getByRole("button", { name: "查看原调用" }));
    await vi.advanceTimersByTimeAsync(0);
    const visible = document.getElementById("inspection")!.textContent;
    const notice = document.getElementById("notice")!.textContent;
    expect(visible).toContain("authorized original input");
    await vi.advanceTimersByTimeAsync(30_000);
    expect(fixture.aborted).toBe(1);
    expect(document.getElementById("inspection")!.textContent).toBe(visible);
    expect(document.getElementById("inspection")!.hidden).toBe(false);
    expect(document.getElementById("notice")!.textContent).toBe(notice);
    expect(vi.getTimerCount()).toBe(0);
  });

  it("retires the observation timer after an immediate successful reconciliation and refresh", async () => {
    const fixture = start();
    await selectEffect();
    vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });
    fireEvent.submit(document.getElementById("reconcile")!);
    await vi.advanceTimersByTimeAsync(0);
    expect(document.getElementById("reconcile-result")!.textContent).toContain("原业务结果已提交结清");
    expect(fixture.requests).toHaveLength(1);
    expect(fixture.aborted).toBe(0);
    expect(vi.getTimerCount()).toBe(0);
  });
});
