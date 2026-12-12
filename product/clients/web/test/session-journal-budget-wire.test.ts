import { readFileSync } from "node:fs";
import { URL as NodeURL } from "node:url";
import { expect, test, vi } from "vitest";
import { LongoAppClient, LongoSessionClient, type AppByteTransport, type OriginalSessionCommand, type SessionCommandResult } from "@ohyusu/longo-app-client/client";
import { SessionControlStore, type SessionCommandCard } from "@/product/session/session-control-store";
import { admission, found, intentStorage, readCut, sessionAuthority, submitOriginal, turnObservation, turnTarget } from "./runtime-fixtures/session-authority";
import { initialization } from "./runtime-fixtures/session-initialization";

const journalKey = "compileflow.original-session-intents.v1.parent";
const workBytes = 3_145_728;
const nextText = "one more original instruction";
const next = { ...submitOriginal("00000000-0000-4000-8000-000000000000"), params: {
  ...submitOriginal("00000000-0000-4000-8000-000000000000").params,
  request: { input: { content: [{ type: "text", text: nextText }] } },
} };

function filledJournal(additional: readonly SessionCommandCard[], targetBytes: number): SessionCommandCard[] {
  const cards = Array.from({ length: 16 }, (_, index) => ({ original: submitOriginal(`earlier-${index}`) }));
  return fillCards(cards, additional, targetBytes);
}

function fillCards(cards: SessionCommandCard[], additional: readonly SessionCommandCard[], targetBytes: number): SessionCommandCard[] {
  let remaining = targetBytes - new TextEncoder().encode(JSON.stringify([...cards, ...additional])).length;
  for (const [index, card] of cards.entries()) {
    const part = Math.ceil(remaining / (cards.length - index));
    if (card.original.method !== "session/submit") throw new Error("Expected a saved submission");
    const input = card.original.params.request.input as { content: { text: string }[] };
    input.content[0]!.text += "x".repeat(part);
    expect(new TextEncoder().encode(input.content[0]!.text).length).toBeLessThanOrEqual(262_144);
    remaining -= part;
  }
  expect(new TextEncoder().encode(JSON.stringify([...cards, ...additional])).length).toBe(targetBytes);
  for (const card of cards) expect(new TextEncoder().encode(JSON.stringify(card.original)).length).toBeLessThan(1_048_576);
  return cards;
}

test("an accepted wire receipt fits the retained-work budget without counting its transient result twice", async () => {
  const storage = intentStorage();
  storage.setItem(journalKey, JSON.stringify(filledJournal([{ original: next, accepted: admission(next) }], workBytes - 256)));
  const wire = new JournalWire();
  const connection = new LongoAppClient(wire, { clientVersion: "session-journal-budget" });
  await connection.initialize();
  const client = new LongoSessionClient(connection);
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  try {
    await store.select({ scope: turnTarget.scope, sessionId: turnTarget.sessionId });
    store.editInstruction(nextText);
    await store.submit(nextText);
    expect(wire.offers).toHaveLength(1);
    const original = wire.offers[0]!;
    const retained = store.getSnapshot().commands.at(-1)!;
    expect(new TextEncoder().encode(JSON.stringify([...store.getSnapshot().commands.slice(0, -1).map(card => ({ original: card.original })),
      { original, accepted: admission(original) }])).length).toBeLessThan(workBytes);
    expect(retained.accepted).toEqual(admission(original));
    expect(store.getSnapshot().instructionDraft).toBe("");
    const reopened = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
    expect(reopened.getSnapshot().commands.at(-1)?.accepted).toEqual(admission(original));
    await reopened.recoverCommands();
    expect(wire.offers).toHaveLength(1);
    expect(reopened.getSnapshot().commands.at(-1)?.lookup?.status).toBe("FOUND");
  } finally { await connection.close(); }
});

test("reopening a near-limit accepted journal can look up its original receipt without retaining lookup evidence", async () => {
  const saved = { original: next, accepted: admission(next) };
  const storage = intentStorage();
  storage.setItem(journalKey, JSON.stringify([...filledJournal([saved], workBytes - 256), saved]));
  const before = storage.getItem(journalKey);
  const wire = new JournalWire([next]);
  const connection = new LongoAppClient(wire, { clientVersion: "session-journal-budget" });
  await connection.initialize();
  const reopened = new SessionControlStore(new LongoSessionClient(connection), sessionAuthority, "parent", storage, () => {});
  try {
    await reopened.lookup(reopened.getSnapshot().commands.at(-1)!.original);
    expect(reopened.getSnapshot().commands.at(-1)?.accepted).toEqual(saved.accepted);
    expect(reopened.getSnapshot().commands.at(-1)?.lookup?.status).toBe("FOUND");
    expect(reopened.getSnapshot().diagnostic).toBeUndefined();
    expect(storage.getItem(journalKey)).toBe(before);
    expect(wire.offers).toHaveLength(0);
  } finally { await connection.close(); }
});

test("observing a terminal submission preserves all recent originals whose durable history fits its existing limit", async () => {
  const historyBytes = 262_144;
  const history = Array.from({ length: 31 }, (_, index) => {
    const original = submitOriginal(`retired-${index}`);
    return { original, accepted: admission(original), retired: true };
  });
  const storage = intentStorage();
  storage.setItem(journalKey, JSON.stringify(fillCards(history,
    [{ original: next, accepted: admission(next), retired: true }], historyBytes - 256)));
  const wire = new JournalWire(); wire.turnState = "TERMINAL";
  const connection = new LongoAppClient(wire, { clientVersion: "session-journal-budget" });
  await connection.initialize();
  const client = new LongoSessionClient(connection);
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  try {
    await store.select({ scope: turnTarget.scope, sessionId: turnTarget.sessionId });
    await store.submit(nextText);
    const original = store.getSnapshot().commands.at(-1)!.original;
    await store.lookup(original);
    expect(store.getSnapshot().commands.at(-1)?.retired).toBe(true);
    expect(wire.offers).toHaveLength(1);
    const reopened = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
    expect(reopened.getSnapshot().commands).toHaveLength(32);
    expect(reopened.getSnapshot().commands[0]?.original.params.commandKey).toBe("retired-0");
    expect(new TextEncoder().encode(storage.getItem(journalKey)!).length).toBeLessThan(historyBytes);
  } finally { await connection.close(); }
});

test("the original retained-work budget still blocks a new command before any wire offer", async () => {
  const storage = intentStorage();
  storage.setItem(journalKey, JSON.stringify(filledJournal([{ original: next }], workBytes + 1)));
  const before = storage.getItem(journalKey);
  const wire = new JournalWire();
  const connection = new LongoAppClient(wire, { clientVersion: "session-journal-budget" });
  await connection.initialize();
  const store = new SessionControlStore(new LongoSessionClient(connection), sessionAuthority, "parent", storage, () => {});
  try {
    await store.select({ scope: turnTarget.scope, sessionId: turnTarget.sessionId });
    store.editInstruction(nextText);
    await store.submit(nextText);
    expect(wire.offers).toHaveLength(0);
    expect(storage.getItem(journalKey)).toBe(before);
    expect(store.getSnapshot().instructionDraft).toBe(nextText);
    expect(store.getSnapshot().diagnostic).toContain("Retained work size exceeded");
    await store.select(turnTarget);
    await store.cancel();
    expect(wire.offers).toHaveLength(1);
    expect(wire.offers[0]?.method).toBe("turn/cancel");
    expect(store.getSnapshot().commands.at(-1)?.accepted).toEqual(admission(wire.offers[0]!));
  } finally { await connection.close(); }
});

const retainedSubmit = { ...next, params: { ...next.params, request: { input: { content: [{ type: "text", text: nextText.repeat(200) }] } } } };
const retainedCreate: OriginalSessionCommand = { method: "session/create", params: { parentScope: "parent", commandKey: "retained-create",
  intentVersion: "cfa.command-intent/1", retryOriginal: false, request: sessionAuthority.defaultCreateRequest } };

test.each([retainedSubmit, retainedCreate])("a full old journal recovers $method only after its exact accepted retry and fresh retirement proof", async original => {
  const storage = intentStorage();
  storage.setItem(journalKey, JSON.stringify([...filledJournal([{ original }], workBytes - 64), { original }]));
  const wire = new JournalWire([original]); wire.turnState = "TERMINAL";
  const connection = new LongoAppClient(wire, { clientVersion: "session-journal-retirement" });
  await connection.initialize();
  const client = new LongoSessionClient(connection);
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  const card = () => store.getSnapshot().commands.find(card => card.original.params.commandKey === original.params.commandKey)!;
  try {
    await store.lookup(card().original);
    expect(card().lookup?.status).toBe("FOUND");
    expect(card().accepted).toBeUndefined(); expect(card().retired).not.toBe(true);
    expect(wire.requests.filter(request => ["turn/read", "session/snapshot"].includes(request.method))).toHaveLength(0);
    const writes = vi.spyOn(storage, "setItem");
    await store.retry(card().original);
    expect(wire.offers).toEqual([original]);
    expect(wire.requests.find(request => request.method === original.method)?.params.retryOriginal).toBe(true);
    expect(card().accepted).toEqual(admission(original)); expect(card().retired).toBe(true);
    expect(writes).toHaveBeenCalledTimes(1);
    const saved = JSON.parse(writes.mock.calls[0]![1]) as SessionCommandCard[];
    expect(saved.find(card => card.original.params.commandKey === original.params.commandKey)).toMatchObject({ accepted: admission(original), retired: true });
    const reopened = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
    expect(reopened.getSnapshot().commands.find(card => card.original.params.commandKey === original.params.commandKey)?.retired).toBe(true);
    if (original.method === "session/submit") {
      await reopened.select({ scope: turnTarget.scope, sessionId: turnTarget.sessionId });
      await reopened.submit("later input");
      expect(wire.offers).toHaveLength(2);
      expect(wire.offers[1]!.params.commandKey).not.toBe(original.params.commandKey);
      expect(reopened.getSnapshot().commands.at(-1)?.accepted).toEqual(admission(wire.offers[1]!));
    }
  } finally { await connection.close(); }
});

test.each(["RUNNING", "unreadable", "wrong target", "projection failure"] as const)("capacity recovery cannot retire a submission with %s", async failure => {
  const storage = intentStorage();
  storage.setItem(journalKey, JSON.stringify([...filledJournal([{ original: retainedSubmit }], workBytes - 64), { original: retainedSubmit }]));
  const before = storage.getItem(journalKey);
  const wire = new JournalWire([retainedSubmit]); wire.turnState = failure === "RUNNING" ? "RUNNING" : "TERMINAL";
  if (failure === "unreadable" || failure === "wrong target") wire.readFailure = failure;
  if (failure === "projection failure") wire.offerResult = original => ({ ...admission(original), projectionFailure: "projection unavailable" });
  const connection = new LongoAppClient(wire, { clientVersion: "session-journal-retirement" });
  await connection.initialize();
  const store = new SessionControlStore(new LongoSessionClient(connection), sessionAuthority, "parent", storage, () => {});
  try {
    await store.retry(store.getSnapshot().commands.at(-1)!.original);
    expect(wire.requests.filter(request => request.method === "turn/read")).toHaveLength(failure === "projection failure" ? 0 : 1);
    expect(store.getSnapshot().commands.at(-1)?.accepted).toBeUndefined();
    expect(store.getSnapshot().commands.at(-1)?.retired).not.toBe(true);
    expect(storage.getItem(journalKey)).toBe(before);
    expect(wire.offers).toEqual([retainedSubmit]);
  } finally { await connection.close(); }
});

test.each(["unreadable", "wrong target", "projection failure"] as const)("capacity recovery cannot retire creation with %s", async failure => {
  const storage = intentStorage();
  storage.setItem(journalKey, JSON.stringify([...filledJournal([{ original: retainedCreate }], workBytes - 64), { original: retainedCreate }]));
  const before = storage.getItem(journalKey);
  const wire = new JournalWire([retainedCreate]);
  if (failure === "unreadable" || failure === "wrong target") wire.readFailure = failure;
  if (failure === "projection failure") wire.offerResult = original => ({ ...admission(original), projectionFailure: "projection unavailable" });
  const connection = new LongoAppClient(wire, { clientVersion: "session-journal-retirement" });
  await connection.initialize();
  const store = new SessionControlStore(new LongoSessionClient(connection), sessionAuthority, "parent", storage, () => {});
  try {
    await store.retry(store.getSnapshot().commands.at(-1)!.original);
    expect(wire.requests.filter(request => request.method === "session/snapshot")).toHaveLength(failure === "projection failure" ? 0 : 1);
    expect(store.getSnapshot().commands.at(-1)?.accepted).toBeUndefined();
    expect(store.getSnapshot().commands.at(-1)?.retired).not.toBe(true);
    expect(storage.getItem(journalKey)).toBe(before);
  } finally { await connection.close(); }
});

test("a changed immutable receipt and an ordinary storage failure never trigger capacity retirement", async () => {
  for (const failure of ["receipt", "storage"] as const) {
    const accepted = admission(retainedSubmit);
    const storage = intentStorage(); storage.setItem(journalKey, JSON.stringify([{ original: retainedSubmit, accepted }]));
    const before = storage.getItem(journalKey);
    const wire = new JournalWire([retainedSubmit]); wire.turnState = "TERMINAL";
    if (failure === "receipt") wire.offerResult = original => ({ ...admission(original), declaration: {
      ...accepted.declaration, receipt: { ...(accepted.declaration.receipt as object), commandRef: { scope: "scope", commandId: "changed-command" } },
    } });
    else {
      wire.offerResult = original => ({ ...admission(original), projectionFailure: "new projection failure" });
      vi.spyOn(storage, "setItem").mockImplementation(() => { throw new Error("storage unavailable"); });
    }
    const connection = new LongoAppClient(wire, { clientVersion: "session-journal-retirement" });
    await connection.initialize();
    const store = new SessionControlStore(new LongoSessionClient(connection), sessionAuthority, "parent", storage, () => {});
    try {
      await store.retry(store.getSnapshot().commands[0]!.original);
      expect(wire.requests.filter(request => request.method === "turn/read")).toHaveLength(0);
      expect(store.getSnapshot().commands[0]?.accepted).toEqual(accepted);
      expect(store.getSnapshot().commands[0]?.retired).not.toBe(true);
      expect(storage.getItem(journalKey)).toBe(before);
      expect(store.getSnapshot().diagnostic).toContain(failure === "receipt" ? "immutable command receipt changed" : "storage unavailable");
    } finally { await connection.close(); }
  }
});

test("terminal capacity recovery preserves a newer persisted projection failure instead of retiring it", async () => {
  const original = retainedSubmit;
  const work = [...filledJournal([{ original }], workBytes - 64), { original }];
  const storage = intentStorage(); storage.setItem(journalKey, JSON.stringify(work));
  const wire = new JournalWire([original]); wire.turnState = "TERMINAL";
  const failed = { ...admission(original), projectionFailure: "newer projection failure" };
  let latest = "";
  wire.onRetirementRead = () => {
    // Another renderer completed and pruned one earlier original, then retained this newer acknowledgement.
    latest = JSON.stringify([...work.slice(1, -1), { original, accepted: failed }]);
    storage.setItem(journalKey, latest);
  };
  const connection = new LongoAppClient(wire, { clientVersion: "session-journal-retirement" });
  await connection.initialize();
  const client = new LongoSessionClient(connection), store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  try {
    await store.retry(store.getSnapshot().commands.at(-1)!.original);
    expect(wire.requests.filter(request => request.method === "turn/read")).toHaveLength(1);
    const reopened = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
    expect(reopened.getSnapshot().commands.at(-1)?.accepted).toEqual(failed);
    expect(reopened.getSnapshot().commands.at(-1)?.retired).not.toBe(true);
    expect(storage.getItem(journalKey)).toBe(latest);
  } finally { await connection.close(); }
});

test("a delayed failed capacity proof cannot overwrite a newer successful original retry", async () => {
  const original = retainedSubmit;
  const storage = intentStorage();
  storage.setItem(journalKey, JSON.stringify([...filledJournal([{ original }], workBytes - 64), { original }]));
  const wire = new JournalWire([original]); wire.turnState = "TERMINAL"; wire.holdNextRetirementRead = true;
  const connection = new LongoAppClient(wire, { clientVersion: "session-journal-retirement" });
  await connection.initialize();
  const store = new SessionControlStore(new LongoSessionClient(connection), sessionAuthority, "parent", storage, () => {});
  const card = () => store.getSnapshot().commands.find(card => card.original.params.commandKey === original.params.commandKey)!;
  try {
    const earlier = store.retry(card().original);
    await vi.waitFor(() => { expect(wire.retirementReadHeld).toBe(true); expect(store.getSnapshot().busy).toBe(false); });
    await store.retry(card().original);
    expect(card().accepted).toEqual(admission(original)); expect(card().retired).toBe(true);
    const settledSelection = store.getSnapshot().selection;
    const saved = storage.getItem(journalKey);
    wire.failHeldRetirementRead(); await earlier;
    expect(card().accepted).toEqual(admission(original)); expect(card().retired).toBe(true);
    expect(card().diagnostic).toBeUndefined(); expect(store.getSnapshot().diagnostic).toBeUndefined();
    expect(store.getSnapshot().selection).toEqual(settledSelection);
    expect(storage.getItem(journalKey)).toBe(saved);
    expect(wire.offers).toEqual([original, original]);
  } finally { await connection.close(); }
});

test("an older creation snapshot cannot retire a newer acknowledgement whose own snapshot failed", async () => {
  const original = retainedCreate;
  const work = [...filledJournal([{ original }], workBytes - 64), { original }];
  const storage = intentStorage(); storage.setItem(journalKey, JSON.stringify(work));
  const wire = new JournalWire([original]); wire.holdNextRetirementRead = true;
  const connection = new LongoAppClient(wire, { clientVersion: "session-journal-retirement" });
  await connection.initialize();
  const store = new SessionControlStore(new LongoSessionClient(connection), sessionAuthority, "parent", storage, () => {});
  const card = () => store.getSnapshot().commands.find(card => card.original.params.commandKey === original.params.commandKey)!;
  try {
    const earlier = store.retry(card().original);
    await vi.waitFor(() => { expect(wire.retirementReadHeld).toBe(true); expect(store.getSnapshot().busy).toBe(false); });
    // Another renderer settled and pruned an earlier original, making room for a newer acceptance.
    storage.setItem(journalKey, JSON.stringify(work.slice(1)));
    wire.readFailure = "unreadable";
    await store.retry(card().original);
    expect(card().accepted).toEqual(admission(original)); expect(card().retired).not.toBe(true);
    expect(card().diagnostic).toContain("projection could not be confirmed");
    const saved = storage.getItem(journalKey), diagnostic = card().diagnostic;
    wire.completeHeldRetirementRead(); await earlier;
    expect(card().retired).not.toBe(true); expect(card().diagnostic).toBe(diagnostic);
    expect(storage.getItem(journalKey)).toBe(saved);
  } finally { await connection.close(); }
});

test("terminal recovery at both journal limits only prunes confirmed history and preserves every control original", async () => {
  const original = retainedSubmit;
  const work = [...filledJournal([{ original }], workBytes - 64), { original }];
  const profile = JSON.parse(readFileSync(new NodeURL("../../../../longo-api/src/test/resources/profile-contract/maximum-pg-trusted-write.json", import.meta.url), "utf8"));
  const controls = Array.from({ length: 128 }, (_, index) => {
    const control: OriginalSessionCommand = { method: "turn/cancel", params: { scope: "scope", sessionId: "s".repeat(250), turnId: (`turn-${index}-`).padEnd(250, "t"),
      commandKey: (`control-${index}-`).padEnd(250, "x"), intentVersion: "cfa.command-intent/1", retryOriginal: false } };
    const accepted = admission(control);
    return { original: control, accepted: { ...accepted, declaration: { ...accepted.declaration,
      receipt: { ...(accepted.declaration.receipt as object), effectiveProfile: profile },
    } } };
  });
  const prior = submitOriginal("previous-terminal");
  const history = fillCards([{ original: prior, accepted: admission(prior), retired: true }], [...work, ...controls], 4_194_304 - 64);
  expect(new TextEncoder().encode(JSON.stringify(history)).length).toBeLessThan(262_144);
  const storage = intentStorage(); storage.setItem(journalKey, JSON.stringify([...work, ...controls, ...history]));
  const wire = new JournalWire([original]); wire.turnState = "TERMINAL";
  const connection = new LongoAppClient(wire, { clientVersion: "session-journal-retirement" });
  await connection.initialize();
  const client = new LongoSessionClient(connection), store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  try {
    await store.retry(store.getSnapshot().commands.find(card => card.original.params.commandKey === original.params.commandKey)!.original);
    const reopened = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
    expect(reopened.getSnapshot().commands.find(card => card.original.params.commandKey === original.params.commandKey)).toMatchObject({ accepted: admission(original), retired: true });
    expect(reopened.getSnapshot().commands.filter(card => card.original.method === "turn/cancel")).toEqual(controls);
    expect(reopened.getSnapshot().commands.some(card => card.original.params.commandKey === prior.params.commandKey)).toBe(false);
    expect(new TextEncoder().encode(storage.getItem(journalKey)!).length).toBeLessThanOrEqual(4_194_304);
    expect(wire.offers).toEqual([original]);
  } finally { await connection.close(); }
});

test("terminal recovery can prune its newly retired original when only the total journal limit is full", async () => {
  const original = retainedSubmit;
  const profile = JSON.parse(readFileSync(new NodeURL("../../../../integrations/compileflow/longo-durable/src/test/resources/managed-summary-profile/pg-session-reviewed-v7.json", import.meta.url), "utf8"));
  const controls = Array.from({ length: 128 }, (_, index) => {
    const control: OriginalSessionCommand = { method: "turn/cancel", params: { scope: "scope", sessionId: "s".repeat(250), turnId: (`turn-${index}-`).padEnd(250, "t"),
      commandKey: (`control-${index}-`).padEnd(250, "x"), intentVersion: "cfa.command-intent/1", retryOriginal: false } };
    const accepted = admission(control);
    return { original: control, accepted: { ...accepted, declaration: { ...accepted.declaration,
      receipt: { ...(accepted.declaration.receipt as object), effectiveProfile: profile },
    } } };
  });
  const controlsBytes = new TextEncoder().encode(JSON.stringify(controls)).length;
  const work = [...filledJournal([{ original }], 4_194_304 - 64 - controlsBytes + 1), { original }];
  expect(new TextEncoder().encode(JSON.stringify([...work.slice(0, -1), { original, accepted: admission(original) }])).length).toBeLessThan(workBytes);
  const storage = intentStorage(); storage.setItem(journalKey, JSON.stringify([...work, ...controls]));
  expect(new TextEncoder().encode(storage.getItem(journalKey)!).length).toBe(4_194_304 - 64);
  const wire = new JournalWire([original]); wire.turnState = "TERMINAL";
  const connection = new LongoAppClient(wire, { clientVersion: "session-journal-retirement" });
  await connection.initialize();
  const client = new LongoSessionClient(connection), store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  try {
    await store.retry(store.getSnapshot().commands.find(card => card.original.params.commandKey === original.params.commandKey)!.original);
    expect(wire.requests.filter(request => request.method === "turn/read")).toHaveLength(1);
    const reopened = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
    expect(reopened.getSnapshot().commands).toEqual([...work.slice(0, -1), ...controls]);
    expect(store.getSnapshot().selection).toEqual({ ...turnTarget, turnId: "turn-" + original.params.commandKey });
    expect(new TextEncoder().encode(storage.getItem(journalKey)!).length).toBeLessThanOrEqual(4_194_304);
    expect(wire.offers).toEqual([original]);
  } finally { await connection.close(); }
});

interface Request { readonly id: string; readonly method: string; readonly params: Record<string, unknown>; }
class JournalWire implements AppByteTransport {
  readonly readable = this.read();
  readonly offers: OriginalSessionCommand[] = [];
  readonly requests: Request[] = [];
  private readonly frames: Uint8Array[] = [];
  private wake: (() => void) | undefined;
  private closed = false;
  turnState = "RUNNING";
  readFailure: "unreadable" | "wrong target" | undefined;
  offerResult: (original: OriginalSessionCommand) => SessionCommandResult = admission;
  onRetirementRead: (() => void) | undefined;
  holdNextRetirementRead = false;
  private heldRetirementRead: { readonly request: Request; readonly result: unknown } | undefined;
  get retirementReadHeld() { return this.heldRetirementRead !== undefined; }
  failHeldRetirementRead() {
    if (this.heldRetirementRead === undefined) throw new Error("No held retirement read");
    this.send({ jsonrpc: "2.0", id: this.heldRetirementRead.request.id, error: { code: -32603,
      message: "Earlier original observation unavailable", data: { reasonCode: "protocol.internal-error" } } });
    this.heldRetirementRead = undefined;
  }
  completeHeldRetirementRead() {
    if (this.heldRetirementRead === undefined) throw new Error("No held retirement read");
    this.send({ jsonrpc: "2.0", id: this.heldRetirementRead.request.id, result: this.heldRetirementRead.result });
    this.heldRetirementRead = undefined;
  }
  private readonly admitted: Map<string, OriginalSessionCommand>;
  constructor(originals: readonly OriginalSessionCommand[] = []) {
    this.admitted = new Map(originals.map(original => [original.params.commandKey, original]));
  }
  async write(bytes: Uint8Array): Promise<void> {
    const request = JSON.parse(new TextDecoder().decode(bytes)) as Request;
    this.requests.push(request);
    const target = { scope: String(request.params.scope), sessionId: String(request.params.sessionId) };
    if (["turn/read", "session/snapshot"].includes(request.method)) {
      this.onRetirementRead?.();
      if (this.readFailure === "unreadable") {
        this.send({ jsonrpc: "2.0", id: request.id, error: { code: -32603, message: "Original observation unavailable", data: { reasonCode: "protocol.internal-error" } } });
        return;
      }
      if (this.readFailure === "wrong target") target.sessionId = "other-session";
    }
    let result: unknown;
    switch (request.method) {
      case "initialize": {
        const initialized = initialization();
        this.send({ jsonrpc: "2.0", id: request.id, result: initialized.result });
        this.send({ jsonrpc: "2.0", method: "run/event", params: initialized.event });
        return;
      }
      case "session/snapshot":
        result = { declaration: { apiVersion: "1", sessionRef: target, readCut, lifecycle: "OPEN" } }; break;
      case "session/workspaceReadiness":
        result = { ...target, state: "READY", preparationFailure: [] }; break;
      case "session/creationReceipt":
        result = { declaration: { apiVersion: "1", scope: "parent", status: "ABSENT_AT_READ", readCut: { ...readCut, scope: "parent" } } }; break;
      case "session/create":
      case "session/submit":
      case "turn/cancel": {
        const original = { method: request.method, params: { ...request.params, retryOriginal: false } } as OriginalSessionCommand;
        this.offers.push(original); this.admitted.set(original.params.commandKey, original); result = this.offerResult(original); break;
      }
      case "session/creationCommand":
      case "session/command": {
        const original = this.admitted.get(String(request.params.commandKey));
        result = original === undefined ? { declaration: { apiVersion: "1", scope: target.scope, status: "ABSENT_AT_READ", readCut } } : found(original);
        break;
      }
      case "turn/read":
        result = { declaration: turnObservation({ ...target, turnId: String(request.params.turnId) }, this.turnState) }; break;
      case "turn/outputs":
        result = { declaration: { apiVersion: "1", readCut, collectionRef: "outputs-1", items: [] } }; break;
      case "turn/modelProgress":
        result = { declaration: { apiVersion: "1", turnRef: { sessionRef: target, turnId: String(request.params.turnId) } } }; break;
      default: throw new Error("Unexpected journal wire request " + request.method);
    }
    if (this.holdNextRetirementRead && ["turn/read", "session/snapshot"].includes(request.method)) {
      this.holdNextRetirementRead = false; this.heldRetirementRead = { request, result }; return;
    }
    this.send({ jsonrpc: "2.0", id: request.id, result });
  }
  async close() { this.closed = true; this.signal(); return { code: 0, signal: null }; }
  private send(frame: unknown) { this.frames.push(Uint8Array.from(new TextEncoder().encode(JSON.stringify(frame) + "\n"))); this.signal(); }
  private signal() { const wake = this.wake; this.wake = undefined; wake?.(); }
  private async *read(): AsyncGenerator<Uint8Array> {
    while (true) {
      const frame = this.frames.shift();
      if (frame !== undefined) yield frame;
      else if (this.closed) return;
      else await new Promise<void>(resolve => { this.wake = resolve; });
    }
  }
}
test("a locally unsendable message must not permanently consume the work journal", async () => {
  const wire = new JournalWire();
  const connection = new LongoAppClient(wire, { clientVersion: "session-journal-budget" });
  await connection.initialize();
  const client = new LongoSessionClient(connection);
  const selection = { scope: turnTarget.scope, sessionId: turnTarget.sessionId };
  window.localStorage.clear();
  const storage = window.localStorage;
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  try {
    await store.select(selection);
    const overhead = new TextEncoder().encode(JSON.stringify([{original: next}])).length - nextText.length;
    const pastedLog = "x".repeat(workBytes - overhead - 60);
    store.editInstruction(pastedLog);
    await store.submit(pastedLog);
    expect(wire.offers).toHaveLength(0);
    const reopened = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
    await reopened.select(selection);
    await reopened.recoverCommands();
    await reopened.submit("short");
    expect(wire.offers).toHaveLength(1);
  } finally { await connection.close(); window.localStorage.clear(); }
});
