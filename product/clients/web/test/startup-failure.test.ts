import { describe, expect, test } from "vitest";
import {
  AppProtocolViolation,
  AppRemoteError,
} from "@ohyusu/longo-app-client/client";
import { startupFailurePresentation } from "@/app/bootstrap/startup-failure";
import {
  renderStartupFailureSurface,
  startupFailureI18n,
} from "@/app/bootstrap/startup-failure-surface";
import {
  shouldPreserveReattachedRun,
  shouldRetryAfterResync,
} from "@/app/bootstrap/runtime-bootstrap-helpers";
import { createProductI18n } from "@/product/i18n/product-i18n";

describe("startup failure presentation", () => {
  test("waits for the requested locale when bootstrap fails before its chunk settles", async () => {
    let resolveLocale: ((i18n: ReturnType<typeof createProductI18n>) => void) | undefined;
    const pending = startupFailureI18n(new Promise((resolve) => {
      resolveLocale = resolve;
    }));
    let settled = false;
    void pending.then(() => { settled = true; });

    await Promise.resolve();
    expect(settled).toBe(false);
    resolveLocale?.(createProductI18n("en-US"));

    await expect(pending).resolves.toMatchObject({ locale: "en-US" });
  });

  test("falls back only when the requested startup locale itself cannot load", async () => {
    await expect(startupFailureI18n(Promise.reject(new Error("locale unavailable"))))
      .resolves.toMatchObject({ locale: "zh-CN" });
  });

  test("retries once when an intentional resync close follows its snapshot", () => {
    expect(shouldRetryAfterResync(true, { status: "closed", detail: "closed" }, 0)).toBe(true);
    expect(shouldRetryAfterResync(false, {
      status: "resyncing", epoch: "E".repeat(22), sequence: 7, reason: "cursor_expired",
    }, 0)).toBe(true);
    expect(shouldRetryAfterResync(true, { status: "closed", detail: "closed" }, 1)).toBe(false);
    expect(shouldRetryAfterResync(false, { status: "closed", detail: "closed" }, 0)).toBe(false);
  });

  test("preserves reattached presentation only for the owning Session", () => {
    const running = new Set(["task-running"]);
    expect(shouldPreserveReattachedRun(running, "task-running")).toBe(true);
    expect(shouldPreserveReattachedRun(running, "task-settled")).toBe(false);
    expect(shouldPreserveReattachedRun(running, "")).toBe(false);
  });

  test("keeps unknown protocol diagnostics out of the primary product message", () => {
    const chinese = startupFailurePresentation(
      new Error("session/transcript returned an unsafe or malformed item"),
      createProductI18n("zh-CN"),
    );
    expect(chinese.message).toBe("本地记录未能通过安全校验，因此没有展示未核对的内容。请切换项目，或完全退出后重新打开应用。");
    expect(chinese.message).not.toContain("session/transcript");
    expect(chinese.technicalEvidence).toBe("session/transcript returned an unsafe or malformed item");
  });

  test("classifies malformed host data as a safe local-record failure", () => {
    const view = startupFailurePresentation(
      new AppProtocolViolation(
        "client.result-invalid",
        "initialize returned an invalid result",
      ),
      createProductI18n("zh-CN"),
    );
    expect(view.message).toBe("本地记录未能通过安全校验，因此没有展示未核对的内容。请切换项目，或完全退出后重新打开应用。");
    expect(view.message).not.toContain("client.result-invalid");
    expect(view.technicalEvidence).toContain("client.result-invalid");
  });

  test("reserves component mismatch guidance for explicit version failures", () => {
    const local = startupFailurePresentation(
      new AppProtocolViolation(
        "client.version-mismatch",
        "Runtime returned a different protocol version",
      ),
      createProductI18n("zh-CN"),
    );
    const remote = startupFailurePresentation(
      new AppRemoteError(
        "request_fixture",
        -32_000,
        "protocol.version-mismatch",
        "Unsupported protocol version",
      ),
      createProductI18n("zh-CN"),
    );
    expect(local.message).toBe("应用组件版本不一致。请完全退出后重新打开应用。");
    expect(remote.message).toBe(local.message);
  });

  test("preserves specific localized bootstrap guidance for known reason keys", () => {
    const english = startupFailurePresentation(
      new Error("startup.protocolMismatch"),
      createProductI18n("en-US"),
    );
    expect(english.message).toBe("App component versions do not match. Quit the app completely and reopen it.");
    expect(english.technicalEvidence).toBe("startup.protocolMismatch");
  });

  test("explains a Java Host failure without leaking its diagnostic into primary copy", () => {
    const chinese = startupFailurePresentation(
      new Error("startup.javaHostUnavailable", {
        cause: new Error("java_app_protocol_unavailable"),
      }),
      createProductI18n("zh-CN"),
    );
    expect(chinese.message).toBe("本机服务未能启动或已意外停止。请重新启动；如果仍然失败，可复制诊断信息用于反馈。");
    expect(chinese.message).not.toContain("java_app_protocol_unavailable");
    expect(chinese.technicalEvidence).toBe(
      "startup.javaHostUnavailable: java_app_protocol_unavailable",
    );
  });

  test("retains a bounded App Protocol reason code for actionable diagnosis", () => {
    const failure = Object.assign(
      new Error("The runtime could not complete the request"),
      { reasonCode: "session.project-list-failed" },
    );
    const view = startupFailurePresentation(failure, createProductI18n("zh-CN"));
    expect(view.technicalEvidence).toBe(
      "session.project-list-failed: The runtime could not complete the request",
    );
    expect(view.message).not.toContain("session.project-list-failed");
  });

  test("bounds and neutralizes display controls in technical evidence", () => {
    const view = startupFailurePresentation(
      new Error(`unsafe\u001b${"x".repeat(3_000)}`),
      createProductI18n("en-US"),
    );
    expect(view.technicalEvidence).not.toContain("\u001b");
    expect([...view.technicalEvidence].length).toBeLessThanOrEqual(2_048);
  });

  test("keeps diagnostics out of the DOM while offering restart and explicit copy actions", async () => {
    const root = document.createElement("div");
    let restarts = 0;
    let copied = "";
    renderStartupFailureSurface(
      root,
      startupFailurePresentation(new Error("startup.javaHostUnavailable"), createProductI18n("zh-CN")),
      createProductI18n("zh-CN"),
      {
        restart: async () => { restarts += 1; return true; },
        copyDiagnostic: async (evidence) => { copied = evidence; return true; },
      },
    );
    expect(root.querySelector("details")).toBeNull();
    expect(root.textContent).not.toContain("startup.javaHostUnavailable");
    expect(root.textContent).toContain("任务记录仍保存在本机");
    const button = [...root.querySelectorAll("button")].find(
      (candidate) => candidate.textContent === "重新启动",
    );
    expect(button?.textContent).toBe("重新启动");
    button?.click();
    await Promise.resolve();
    expect(restarts).toBe(1);
    expect(button?.disabled).toBe(true);
    const copyButton = [...root.querySelectorAll("button")].find(
      (candidate) => candidate.textContent === "复制诊断信息",
    );
    copyButton?.click();
    await Promise.resolve();
    expect(copied).toBe("startup.javaHostUnavailable");
  });

  test("does not imply that an expired Browser bootstrap can be replayed", () => {
    const root = document.createElement("div");
    renderStartupFailureSurface(
      root,
      startupFailurePresentation(new Error("startup.bootstrapRejected"), createProductI18n("zh-CN")),
      createProductI18n("zh-CN"),
    );
    expect(root.querySelector("button")).toBeNull();
    expect(root.textContent).toContain("停止当前命令并重新运行 longo code --web");
    expect(root.textContent).not.toContain("从当前进程重新打开链接");
  });

  test("gives a complete recovery path when a Browser session is missing", () => {
    const view = startupFailurePresentation(
      new Error("startup.browserSessionMissing"),
      createProductI18n("en-US"),
    );
    expect(view.message).toContain("stop the current command");
    expect(view.message).toContain("rerun longo code --web");
    expect(view.message).toContain("newly generated one-time link");
  });
});
