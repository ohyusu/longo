import { createAppRuntime } from "./runtime-fixtures/create-legacy-runtime";
import { resolvePlatformBridge } from "@/platform/platform-bridge";
import { Workbench } from "@/product/shell/workbench";
import { ProjectionProvider } from "@/projection/react/projection-context";
import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { createElement } from "react";
import { afterEach, beforeEach, expect, test, vi } from "vitest";

// Exercise the real Workbench -> TimelineView boundary. This small mechanical
// timeline exposes its public pagination props without relying on jsdom layout
// measurements; these tests do not claim real-browser scrolling coverage.
vi.mock("@/foundation/timeline/agent-timeline", () => ({
  AgentTimeline: (props: {
    readonly sessionKey: string;
    readonly onLoadEarlier?: () => void;
    readonly loadingEarlier?: boolean;
  }) => createElement("div", {
    "data-testid": "history-boundary",
    "data-session": props.sessionKey,
    "data-has-more": String(props.onLoadEarlier !== undefined),
    "data-loading": String(props.loadingEarlier === true),
  }, createElement("button", {
    type: "button",
    disabled: props.onLoadEarlier === undefined || props.loadingEarlier === true,
    onClick: props.onLoadEarlier,
  }, "Request earlier history")),
}));
vi.mock("@/product/composer/composer-panel", () => ({
  ComposerPanel: () => createElement("div", { "data-testid": "composer" }),
}));
vi.mock("@/product/review/review-panel", () => ({
  ReviewPanel: () => createElement("div"),
}));
vi.mock("@/product/shell/run-usage-summary", () => ({
  RunUsageSummary: () => createElement("div"),
}));

interface PageResult { readonly hasMore: boolean }
interface PendingRead {
  readonly sessionId: string;
  readonly promise: Promise<PageResult>;
  readonly resolve: (value: PageResult) => void;
  readonly reject: (reason: Error) => void;
}
const pending = new Set<PendingRead>();

function pageRead(sessionId: string): PendingRead {
  let accept!: (value: PageResult) => void;
  let reject!: (reason: Error) => void;
  const promise = new Promise<PageResult>((resolve, fail) => { accept = resolve; reject = fail; });
  const read: PendingRead = {
    sessionId, promise,
    resolve(value) { pending.delete(read); accept(value); },
    reject(reason) { pending.delete(read); reject(reason); },
  };
  pending.add(read);
  return read;
}

beforeEach(() => {
  window.history.replaceState(null, "", "/?fixture=changes-ready");
  window.sessionStorage.clear();
  vi.stubGlobal("matchMedia", vi.fn(() => ({
    matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn(),
  })));
  vi.stubGlobal("ResizeObserver", class {
    observe() {}
    unobserve() {}
    disconnect() {}
  });
});

afterEach(async () => {
  cleanup();
  await act(async () => {
    for (const read of [...pending]) read.resolve({ hasMore: false });
  });
  vi.unstubAllGlobals();
  window.history.replaceState(null, "", "/");
});

const boundary = () => screen.getByTestId("history-boundary");
const request = () => fireEvent.click(screen.getByRole("button", { name: "Request earlier history" }));

async function setup() {
  const runtime = await createAppRuntime({ host: "browser" });
  const sessionA = runtime.projection.getSnapshot().selectedSessionId;
  const sessionB = runtime.projection.getSnapshot().sessions.find((session) => session.id !== sessionA)!.id;
  const reads: PendingRead[] = [];
  const loadEarlierSessionHistory = vi.fn(() => {
    const read = pageRead(runtime.projection.getSnapshot().selectedSessionId);
    reads.push(read);
    return read.promise;
  });
  const actions = { ...runtime.actions, loadEarlierSessionHistory };
  render(createElement(ProjectionProvider, {
    store: runtime.projection,
    children: createElement(Workbench, { platform: resolvePlatformBridge(), actions, notices: runtime.notices }),
  }));
  const ready = async (sessionId: string) => {
    await waitFor(() => {
      expect(boundary().dataset.session).toBe(sessionId);
      expect(document.querySelector("main")?.getAttribute("data-product-state-ready")).toBe("true");
    }, { timeout: 2_000 });
  };
  const navigate = async (sessionId: string) => {
    await act(async () => { expect(await actions.selectSession(sessionId)).toBe(true); });
    await ready(sessionId);
  };
  await ready(sessionA);
  expect(boundary().dataset.hasMore).toBe("true");
  return { sessionA, sessionB, reads, loadEarlierSessionHistory, navigate };
}

test("old history exhaustion cannot disable pagination in the selected Session", async () => {
  const app = await setup();
  request();
  expect(app.reads[0]?.sessionId).toBe(app.sessionA);
  await app.navigate(app.sessionB);
  await act(async () => { app.reads[0]!.resolve({ hasMore: false }); });
  expect(boundary().dataset.hasMore).toBe("true");
  request();
  expect(app.reads[1]?.sessionId).toBe(app.sessionB);
}, 10_000);

test("old history completion cannot clear the new Session's in-flight read", async () => {
  const app = await setup();
  request();
  await app.navigate(app.sessionB);
  request();
  expect(app.loadEarlierSessionHistory).toHaveBeenCalledTimes(2);
  expect(boundary().dataset.loading).toBe("true");
  await act(async () => { app.reads[0]!.resolve({ hasMore: true }); });
  expect(boundary().dataset.loading).toBe("true");
  request();
  expect(app.loadEarlierSessionHistory).toHaveBeenCalledTimes(2);
  await act(async () => { app.reads[1]!.resolve({ hasMore: false }); });
  expect(boundary().dataset.loading).toBe("false");
  expect(boundary().dataset.hasMore).toBe("false");
}, 10_000);

test("old history failure cannot reopen exhausted pagination in another Session", async () => {
  const app = await setup();
  request();
  await app.navigate(app.sessionB);
  request();
  await act(async () => { app.reads[1]!.resolve({ hasMore: false }); });
  expect(boundary().dataset.hasMore).toBe("false");
  await act(async () => { app.reads[0]!.reject(new Error("old page failed")); });
  expect(boundary().dataset.hasMore).toBe("false");
  expect(boundary().dataset.loading).toBe("false");
}, 10_000);

test("returning to the same Session does not revive an earlier navigation's read", async () => {
  const app = await setup();
  request();
  await app.navigate(app.sessionB);
  await app.navigate(app.sessionA);
  await act(async () => { app.reads[0]!.resolve({ hasMore: false }); });
  expect(boundary().dataset.hasMore).toBe("true");
  request();
  expect(app.loadEarlierSessionHistory).toHaveBeenCalledTimes(2);
  expect(app.reads[1]?.sessionId).toBe(app.sessionA);
}, 10_000);

test("the selected Session's exhausted page still settles and disables pagination", async () => {
  const app = await setup();
  request();
  expect(boundary().dataset.loading).toBe("true");
  await act(async () => { app.reads[0]!.resolve({ hasMore: false }); });
  expect(boundary().dataset.loading).toBe("false");
  expect(boundary().dataset.hasMore).toBe("false");
  request();
  expect(app.loadEarlierSessionHistory).toHaveBeenCalledTimes(1);
}, 10_000);

test("the selected Session's failed page releases loading and allows another explicit read", async () => {
  const app = await setup();
  request();
  await act(async () => { app.reads[0]!.reject(new Error("current page failed")); });
  expect(boundary().dataset.loading).toBe("false");
  expect(boundary().dataset.hasMore).toBe("true");
  request();
  expect(app.loadEarlierSessionHistory).toHaveBeenCalledTimes(2);
  await act(async () => { app.reads[1]!.resolve({ hasMore: true }); });
  expect(boundary().dataset.loading).toBe("false");
  expect(boundary().dataset.hasMore).toBe("true");
}, 10_000);
