import { useSyncExternalStore } from "react";
import { createRoot } from "react-dom/client";
import { sessionObject, type OriginalSessionCommand, type SessionPauseCauseRef, type SessionPauseState, type TurnTargetParams } from "@ohyusu/longo-app-client/client";
import { SessionControlStore } from "@/product/session/session-control-store";
import { SessionPauseControls } from "@/product/session/session-pause-controls";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { admission, intentStorage, sessionAuthority, sessionClient, turnTarget } from "../runtime-fixtures/session-authority";

// Browser-only bounded authority fixture. It never starts a Provider or a resource Workspace.
const mode = new URLSearchParams(location.search).get("mode") ?? "supported";
const baseline = sessionClient();
let creationReads = 0, pauseReads = 0, stateVersion = 1;
const offers: OriginalSessionCommand[] = [];
function cause(id: string): SessionPauseCauseRef {
  return { turnRef: { sessionRef: { scope: turnTarget.scope, sessionId: turnTarget.sessionId }, turnId: turnTarget.turnId },
    pauseCommandRef: { scope: turnTarget.scope, commandId: id } };
}
function observation(gate: SessionPauseState["gate"], activeCauses: readonly SessionPauseCauseRef[]): SessionPauseState {
  return { apiVersion: "1", readCut: { scope: turnTarget.scope, revision: "4", viewRef: "fixture-view", observedAt: "2026-11-18T01:00:00Z" },
    turnRef: cause("unused").turnRef, gate, activeCauses, systemBlocked: false,
    source: { kind: "CF_RUN", causeRevision: "2", observedAt: "2026-11-18T01:00:00Z",
      stateRef: "sha256:" + (stateVersion++).toString(16).padStart(64, "0"), executionRef: { kind: "CF_DURABLE", runId: "fixture-run" } } };
}
let current = observation("OPEN", []);
let held: { readonly promise: Promise<{ declaration: SessionPauseState }>; readonly resolve: (value: { declaration: SessionPauseState }) => void } | undefined;
let acceptedPauseCause: SessionPauseCauseRef | undefined;
const { client } = sessionClient({
  creationReceipt: async (target: TurnTargetParams) => {
    creationReads += 1;
    if (mode === "unknown") throw new Error("Fixture original creation receipt unavailable");
    const result = await baseline.client.creationReceipt(target);
    if (mode === "unsupported") {
      const d = sessionObject(result.declaration), command = sessionObject(d.commandView), receipt = sessionObject(command.receipt);
      return { declaration: { ...d, commandView: { receipt: { ...receipt, effectiveProfile: {
        value: { capabilities: [], execution: { actions: [] }, limits: { session: { maxSessionPauseCauses: "0" } } },
        digest: "sha256:" + "e".repeat(64),
      } } } } };
    }
    return result;
  },
  pauseState: async () => {
    pauseReads += 1;
    return held === undefined ? { declaration: current } : held.promise;
  },
  offer: async (original: OriginalSessionCommand) => {
    offers.push(original);
    const accepted = admission(original);
    if (original.method === "turn/pause") {
      let resolve!: (value: { declaration: SessionPauseState }) => void;
      const promise = new Promise<{ declaration: SessionPauseState }>(done => { resolve = done; });
      held = { promise, resolve };
      acceptedPauseCause = sessionObject(sessionObject(accepted.declaration.receipt).result).causeRef as unknown as SessionPauseCauseRef;
    } else if (original.method === "turn/resume") {
      const originalCause = original.params.request.causeRef;
      const remaining = current.activeCauses.filter(value => JSON.stringify(value) !== JSON.stringify(originalCause));
      current = observation(remaining.length > 0 ? "PAUSED" : "OPEN", remaining);
    }
    return accepted;
  },
});
let store = new SessionControlStore(client, sessionAuthority, "parent", intentStorage(), () => {});
const root = createRoot(document.getElementById("root")!);
function Surface({ activeStore }: { readonly activeStore: SessionControlStore }) {
  const state = useSyncExternalStore(activeStore.subscribe, activeStore.getSnapshot);
  return <main>
    <h1>Session 暂停与继续 · 浏览器验收</h1>
    <p className="fixture-notice">受控 fixture：真实组件与状态仓库，authority 为内存测试数据；没有连接真实后端、Provider 或资源 Workspace。</p>
    <SessionPauseControls store={activeStore} state={state} />
    <aside aria-label="测试驱动状态">
      <p>测试驱动状态</p>
      <p>原能力读取：<output data-testid="support">{state.pauseSupport}</output></p>
      <p>最近命令确认：<output data-testid="ack">{state.commands.at(-1)?.accepted?.disposition ?? "尚无命令"}</output></p>
    </aside>
  </main>;
}
function mount(): void {
  root.render(<ProductI18nProvider locale="zh-CN"><Surface activeStore={store} /></ProductI18nProvider>);
}
Object.assign(window, { __pauseFixture: {
  ready: false,
  capture: () => ({ support: store.getSnapshot().pauseSupport, gate: store.getSnapshot().pauseState?.gate,
    activeCauses: store.getSnapshot().pauseState?.activeCauses, journalCount: store.getSnapshot().commands.length,
    accepted: store.getSnapshot().commands.at(-1)?.accepted?.disposition, creationReads, pauseReads, offers: structuredClone(offers) }),
  requested: () => {
    if (held === undefined || acceptedPauseCause === undefined) throw new Error("Pause acknowledgement has not arrived");
    current = observation("PAUSE_REQUESTED", [acceptedPauseCause, cause("second-original-pause")]);
    const waiting = held; held = undefined; waiting.resolve({ declaration: current });
  },
  paused: async () => {
    current = observation("PAUSED", current.activeCauses);
    await store.refreshPauseState();
  },
  reopenWithoutJournal: async () => {
    store = new SessionControlStore(client, sessionAuthority, "parent", intentStorage(), () => {});
    mount();
    await store.select(turnTarget); await store.refreshPauseState();
  },
} });
mount();
await store.select(turnTarget);
await store.refreshPauseState();
Object.assign((window as unknown as { __pauseFixture: object }).__pauseFixture, { ready: true });
