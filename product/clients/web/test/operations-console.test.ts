import { readFileSync } from "node:fs";
import { URL as NodeURL } from "node:url";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

const resources = new NodeURL("../../../../services/longo-service/src/main/resources/operations/", import.meta.url);
const html = readFileSync(new NodeURL("operations.html", resources), "utf8");
const script = readFileSync(new NodeURL("operations.js", resources), "utf8");
const runId = "11111111-1111-4111-8111-111111111111";
const effectId = "22222222-2222-4222-8222-222222222222";
const reviewRevision = "9007199254740993";
type Mode = "two-disconnects" | "unresolved" | "cancelled" | "inspection-denied";
type DenialBody = "json" | "html" | "empty" | "null" | "unknown-code";

function start(mode: Mode) {
  history.replaceState(null, "", "/agent-operations/");
  const parsed = new DOMParser().parseFromString(html, "text/html");
  document.head.innerHTML = parsed.head.innerHTML;
  document.body.innerHTML = parsed.body.innerHTML;
  const reconciliations: { route: string; body: string }[] = [];
  const requests: RequestInit[] = [];
  let authorized = true, authenticationExpired = false, proofAvailable = true;
  let denialBody: DenialBody = "json";
  const state = { runId, status: "WAITING", control: "ACTIVE", hasUnsettledWork: true,
    createdAt: "2026-11-18T00:00:00Z", updatedAt: "2026-11-18T00:01:00Z" };
  const fetcher = vi.fn(async (request: URL | string, init: RequestInit = {}) => {
    requests.push(init);
    if (!authorized) {
      const status = authenticationExpired ? 401 : 403;
      if (denialBody !== "json") {
        const body = { html: "<html><body>Enterprise sign-in required</body></html>", empty: "",
          null: "null", "unknown-code": JSON.stringify({ code: "GATEWAY_ACCESS_EXPIRED" }) }[denialBody];
        return new Response(body, { status });
      }
      return { ok: false, status,
        json: async () => ({ code: authenticationExpired ? "AUTHENTICATION_REQUIRED" : "ACCESS_DENIED",
          reconciliationOutcome: "NOT_ATTEMPTED", nextAction: "CORRECT_REQUEST_OR_AUTHORITY" }) } as Response;
    }
    const route = new URL(String(request)).pathname;
    let body: unknown;
    let status = 200;
    if (route.endsWith("/reconcile")) {
      reconciliations.push({ route, body: String(init.body) });
      if (mode === "two-disconnects" && reconciliations.length <= 2) throw new TypeError("response lost");
      body = mode === "unresolved" || !proofAvailable
        ? { run: state, proofKind: "UNVERIFIABLE", resultSubmitted: false }
        : { run: { ...state, status: mode === "cancelled" ? "CANCELLED" : "SUCCEEDED" },
            proofKind: "OPERATION_RESULT", toolOutcome: "SUCCEEDED", resultSubmitted: true };
    } else if (route.endsWith("/inspection")) {
      if (mode === "inspection-denied") {
        status = 403; body = { code: "ACCESS_DENIED", reconciliationOutcome: "NOT_ATTEMPTED" };
      } else body = { runId, input: "<img src=x onerror=alert(1)>", bindingDigest: "original-binding" };
    } else if (route.endsWith("/work")) body = { items: [{ kind: "EFFECT", effectId,
        effectRef: btoa(effectId).replaceAll("=", ""), status: "UNKNOWN", reviewRequired: true, reviewRevision }] };
    else if (route.endsWith("/timeline")) body = { items: [], snapshotSequence: "1" };
    else body = state;
    return { ok: status >= 200 && status < 300, status, json: async () => body } as Response;
  });
  vi.stubGlobal("fetch", fetcher);
  window.eval(script);
  return { reconciliations, requests,
    setAccess: (allowed: boolean, expired = false, body: DenialBody = "json") => {
      authorized = allowed; authenticationExpired = expired; denialBody = body;
    },
    setProof: (available: boolean) => { proofAvailable = available; } };
}

function expectSameReconciliations(fixture: ReturnType<typeof start>, attempts: number) {
  const [original] = fixture.reconciliations;
  expect(original).toBeDefined();
  expect(fixture.reconciliations).toEqual(Array(attempts).fill(original));
}

async function selectEffect() {
  fireEvent.change(screen.getByLabelText("运行编号"), { target: { value: runId } });
  fireEvent.submit(document.getElementById("lookup")!);
  await waitFor(() => expect(screen.getByRole("button", { name: "核验凭证" })).not.toBeNull());
  fireEvent.click(screen.getByRole("button", { name: "核验凭证" }));
  fireEvent.change(screen.getByLabelText("处理理由"), { target: { value: "核对原活动发布凭证" } });
  fireEvent.change(screen.getByLabelText("关联工单编号（可选）"), { target: { value: "INC-42" } });
}

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
  document.head.innerHTML = ""; document.body.innerHTML = "";
  history.replaceState(null, "", "/");
});

describe("the packaged enterprise operations page", () => {
  it("retains an unconfirmed original request while the operator inspects another run", async () => {
    const fixture = start("two-disconnects");
    await selectEffect();
    fireEvent.submit(document.getElementById("reconcile")!);
    await waitFor(() => expect(screen.getByRole("button", { name: "重试同一核验请求" })).not.toBeNull());
    fireEvent.change(screen.getByLabelText("运行编号"), { target: { value: "33333333-3333-4333-8333-333333333333" } });
    fireEvent.submit(document.getElementById("lookup")!);
    await waitFor(() => expect(screen.getByRole("button", { name: "核验凭证" })).not.toBeNull());
    fireEvent.click(screen.getByRole("button", { name: "核验凭证" }));
    expect(document.getElementById("reconcile-result")!.textContent).toContain("原运行 " + runId);
    expect((screen.getByRole("button", { name: "查询凭证并核验" }) as HTMLButtonElement).disabled).toBe(true);
    fireEvent.click(screen.getByRole("button", { name: "重试同一核验请求" }));
    await waitFor(() => expect(document.getElementById("reconcile-result")!.textContent).toContain("原业务结果已提交结清"));
    expectSameReconciliations(fixture, 3);
    expect(document.getElementById("reconcile-result")!.textContent).toContain("原运行 " + runId);
    expect(document.getElementById("reconcile-result")!.textContent).toContain("原操作：" + effectId);
    await waitFor(() => expect(document.getElementById("notice")!.textContent).toContain("已读取当前状态"));
  });

  it("clears disclosed content after authority loss while preserving an unconfirmed command for later recovery", async () => {
    const fixture = start("two-disconnects");
    await selectEffect();
    fireEvent.click(screen.getByRole("button", { name: "查看原调用" }));
    await waitFor(() => expect(document.getElementById("inspection")!.hidden).toBe(false));
    fireEvent.submit(document.getElementById("reconcile")!);
    await waitFor(() => expect(screen.getByRole("button", { name: "重试同一核验请求" })).not.toBeNull());
    fixture.setAccess(false);
    fireEvent.click(screen.getByRole("button", { name: "刷新状态" }));
    await waitFor(() => expect(document.getElementById("notice")!.textContent).toContain("当前身份没有这项权限"));
    expect(document.getElementById("inspection")!.textContent).toBe("");
    expect(document.getElementById("summary-section")!.hidden).toBe(true);
    expect(document.getElementById("work-section")!.hidden).toBe(true);
    expect(document.getElementById("work")!.textContent).toBe("");
    fixture.setAccess(true);
    fireEvent.click(screen.getByRole("button", { name: "重试同一核验请求" }));
    await waitFor(() => expect(document.getElementById("reconcile-result")!.textContent).toContain("原业务结果已提交结清"));
    expectSameReconciliations(fixture, 3);
    await waitFor(() => expect(document.getElementById("notice")!.textContent).toContain("已读取当前状态"));
  });



  it.each([
    { status: 401, format: "html" }, { status: 401, format: "empty" },
    { status: 403, format: "html" }, { status: 403, format: "empty" },
    { status: 401, format: "null" }, { status: 403, format: "unknown-code" },
  ] as const)("clears disclosed content on gateway $status/$format without discarding the original unknown command",
    async ({ status, format }) => {
      const fixture = start("two-disconnects");
      await selectEffect();
      fireEvent.click(screen.getByRole("button", { name: "查看原调用" }));
      await waitFor(() => expect(document.getElementById("inspection")!.hidden).toBe(false));
      fireEvent.submit(document.getElementById("reconcile")!);
      await waitFor(() => expect(screen.getByRole("button", { name: "重试同一核验请求" })).not.toBeNull());
      fixture.setAccess(false, status === 401, format);
      fireEvent.click(screen.getByRole("button", { name: "刷新状态" }));
      await waitFor(() => expect(document.getElementById("notice")!.textContent)
        .toContain(status === 401 ? "登录已失效" : "当前身份没有这项权限"));
      for (const id of ["summary-section", "work-section", "timeline-section", "reconcile-section", "inspection"]) {
        expect(document.getElementById(id)!.hidden).toBe(true);
      }
      for (const id of ["summary", "work", "timeline", "inspection", "selection"]) {
        expect(document.getElementById(id)!.textContent).toBe("");
      }
      expect(document.getElementById("resolution-section")!.hidden).toBe(false);
      expect(document.getElementById("reconcile-result")!.textContent).toContain("原运行 " + runId);
      fixture.setAccess(true);
      fireEvent.click(screen.getByRole("button", { name: "重试同一核验请求" }));
      await waitFor(() => expect(document.getElementById("reconcile-result")!.textContent).toContain("原业务结果已提交结清"));
      expectSameReconciliations(fixture, 3);
      await waitFor(() => expect(document.getElementById("notice")!.textContent).toContain("已读取当前状态"));
    });

  it.each([401, 403])("does not infer NOT_ATTEMPTED from a gateway %s without an original command receipt", async status => {
    const fixture = start("cancelled");
    await selectEffect();
    fixture.setAccess(false, status === 401, "empty");
    fireEvent.submit(document.getElementById("reconcile")!);
    await waitFor(() => expect(document.getElementById("notice")!.textContent)
      .toContain(status === 401 ? "登录已失效" : "当前身份没有这项权限"));
    expect(document.getElementById("summary-section")!.hidden).toBe(true);
    expect(document.getElementById("resolution-section")!.hidden).toBe(false);
    expect(document.getElementById("reconcile-result")!.textContent).toContain("本次结果尚未确认");
    expect(fixture.reconciliations).toHaveLength(0);
    fixture.setAccess(true);
    fireEvent.click(screen.getByRole("button", { name: "重试同一核验请求" }));
    await waitFor(() => expect(document.getElementById("reconcile-result")!.textContent).toContain("原业务结果已提交结清"));
    expect(fixture.reconciliations).toHaveLength(1);
    expect(JSON.parse(fixture.reconciliations[0]!.body)).toEqual({
      expectedReviewRevision: reviewRevision, reason: "核对原活动发布凭证", auditContextId: "INC-42",
    });
    await waitFor(() => expect(document.getElementById("notice")!.textContent).toContain("已读取当前状态"));
  });

  it("shows authentication failure when the first reconciliation was never attempted", async () => {
    const fixture = start("two-disconnects");
    await selectEffect();
    fixture.setAccess(false, true);
    fireEvent.submit(document.getElementById("reconcile")!);
    await waitFor(() => expect(document.getElementById("notice")!.textContent).toContain("登录已失效"));
    expect(document.getElementById("summary-section")!.hidden).toBe(true);
    expect(document.getElementById("resolution-section")!.hidden).toBe(true);
    expect(fixture.reconciliations).toHaveLength(0);
  });

  it("preserves the original uncertainty when a later retry is rejected before entry", async () => {
    const fixture = start("two-disconnects");
    await selectEffect();
    fireEvent.submit(document.getElementById("reconcile")!);
    await waitFor(() => expect(screen.getByRole("button", { name: "重试同一核验请求" })).not.toBeNull());
    fixture.setAccess(false, true);
    fireEvent.click(screen.getByRole("button", { name: "重试同一核验请求" }));
    await waitFor(() => expect(document.getElementById("reconcile-result")!.textContent).toContain("登录已失效"));
    expect(document.getElementById("resolution-section")!.hidden).toBe(false);
    expect(document.getElementById("summary-section")!.hidden).toBe(true);
    fixture.setAccess(true);
    fireEvent.click(screen.getByRole("button", { name: "重试同一核验请求" }));
    await waitFor(() => expect(document.getElementById("reconcile-result")!.textContent).toContain("原业务结果已提交结清"));
    expectSameReconciliations(fixture, 3);
    await waitFor(() => expect(document.getElementById("notice")!.textContent).toContain("已读取当前状态"));
  });

  it("does not erase a lost acknowledgement when the proof source is temporarily unavailable on retry", async () => {
    const fixture = start("two-disconnects");
    await selectEffect();
    fireEvent.submit(document.getElementById("reconcile")!);
    await waitFor(() => expect(screen.getByRole("button", { name: "重试同一核验请求" })).not.toBeNull());
    fixture.setProof(false);
    fireEvent.click(screen.getByRole("button", { name: "重试同一核验请求" }));
    await waitFor(() => expect(document.getElementById("reconcile-result")!.textContent).toContain("此前核验是否提交仍未确认"));
    await waitFor(() => expect(document.getElementById("notice")!.textContent).toContain("已读取当前状态"));
    expect((screen.getByRole("button", { name: "查询凭证并核验" }) as HTMLButtonElement).disabled).toBe(true);
    fixture.setProof(true);
    fireEvent.click(screen.getByRole("button", { name: "重试同一核验请求" }));
    await waitFor(() => expect(document.getElementById("reconcile-result")!.textContent).toContain("原业务结果已提交结清"));
    expectSameReconciliations(fixture, 4);
    await waitFor(() => expect(document.getElementById("notice")!.textContent).toContain("已读取当前状态"));
  });

  it("retries the exact original command after response loss without losing a 64-bit review revision", async () => {
    const fixture = start("two-disconnects");
    await selectEffect();
    fireEvent.submit(document.getElementById("reconcile")!);
    await waitFor(() => expect(screen.getByRole("button", { name: "重试同一核验请求" })).not.toBeNull());
    expect((screen.getByLabelText("处理理由") as HTMLTextAreaElement).disabled).toBe(true);
    expect((screen.getByLabelText("关联工单编号（可选）") as HTMLInputElement).disabled).toBe(true);
    fireEvent.click(screen.getByRole("button", { name: "重试同一核验请求" }));
    await waitFor(() => expect(document.getElementById("reconcile-result")!.textContent).toContain("原业务结果已提交结清"));
    expectSameReconciliations(fixture, 3);
    expect(JSON.parse(fixture.reconciliations[0]!.body)).toEqual({
      expectedReviewRevision: reviewRevision, reason: "核对原活动发布凭证", auditContextId: "INC-42",
    });
    expect(fixture.requests.every(request => request.credentials === "same-origin" && request.cache === "no-store")).toBe(true);
    expect(fixture.requests.some(request => new Headers(request.headers).has("Authorization"))).toBe(false);
    await waitFor(() => expect(document.getElementById("notice")!.textContent).toContain("已读取当前状态"));
  });

  it("keeps unverifiable proof unresolved and does not display denied original payloads", async () => {
    start("unresolved");
    await selectEffect();
    fireEvent.submit(document.getElementById("reconcile")!);
    await waitFor(() => expect(document.getElementById("reconcile-result")!.textContent).toContain("当前凭证不足以结清"));
    expect(document.getElementById("reconcile-result")!.textContent).not.toContain("已提交结清");
    await waitFor(() => expect(document.getElementById("notice")!.textContent).toContain("已读取当前状态"));
    start("inspection-denied");
    await selectEffect();
    fireEvent.click(screen.getByRole("button", { name: "查看原调用" }));
    await waitFor(() => expect(document.getElementById("notice")!.textContent).toContain("当前身份没有这项权限"));
    expect(document.getElementById("inspection")!.hidden).toBe(true);
    expect(document.getElementById("inspection")!.textContent).toBe("");
  });

  it("renders original input as text and preserves cancellation after successful fact settlement", async () => {
    start("cancelled");
    await selectEffect();
    fireEvent.click(screen.getByRole("button", { name: "查看原调用" }));
    await waitFor(() => expect(document.getElementById("inspection")!.hidden).toBe(false));
    expect(document.getElementById("inspection")!.textContent).toContain("<img src=x onerror=alert(1)>");
    expect(document.getElementById("inspection")!.querySelector("img")).toBeNull();
    fireEvent.submit(document.getElementById("reconcile")!);
    await waitFor(() => expect(document.getElementById("reconcile-result")!.textContent).toContain("原运行 " + runId + "：已取消"));
    expect(document.getElementById("reconcile-result")!.textContent).toContain("业务处理结果以原业务凭证为准");
    expect(document.getElementById("reconcile-result")!.textContent).not.toContain("发布成功");
    await waitFor(() => expect(document.getElementById("notice")!.textContent).toContain("已读取当前状态"));
  });
});