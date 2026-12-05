import {
  AppTransportClosed,
  AppRequestNotSent,
  MAX_APP_FRAME_BYTES,
  type AppByteTransport,
  type TransportExit,
} from "@ohyusu/longo-app-client/client";
import type { RendererBootstrap } from "@/app/bootstrap/authenticate-browser";

const UTF8 = new TextEncoder();
const UTF8_FATAL = new TextDecoder("utf-8", { fatal: true });
const TRANSPORT_VERSION = 1;
const TRANSPORT_VALIDATION_CLOSE_CODE = 4_007;
// Quoting a valid JSON frame escapes each quote/backslash at most once.
const MAX_ENVELOPE_BYTES = 2 * MAX_APP_FRAME_BYTES + 4_096;
const MAX_SOCKET_BUFFER_BYTES = 4 * 1_024 * 1_024;
const SOCKET_BUFFER_LOW_WATER_BYTES = 1 * 1_024 * 1_024;
const MAX_PENDING_OUTBOUND_BYTES = 4 * 1_024 * 1_024;
const MAX_PENDING_OUTBOUND_FRAMES = 4_096;
const MAX_PENDING_INBOUND_BYTES = 8 * 1_024 * 1_024;
const MAX_PENDING_INBOUND_FRAMES = 2_048;
const CURSOR_KEY = "compileflow.app-transport.cursor.v1";

export type AppTransportState =
  | { readonly status: "connecting" | "reconnecting"; readonly detail: string }
  | { readonly status: "ready"; readonly epoch: string; readonly sequence: number }
  | { readonly status: "resyncing"; readonly epoch: string; readonly sequence: number; readonly reason: string }
  | { readonly status: "closed"; readonly detail: string };

export interface AppWebSocketTransportOptions {
  readonly bootstrap: RendererBootstrap;
  readonly onState?: (state: AppTransportState) => void;
}

/**
 * Browser-compatible byte transport for the existing Longo App Client.
 * It unwraps WebSocket envelopes back into the exact JSONL stream expected by
 * that client, preserving Java as the only protocol and product authority.
 */
export class AppWebSocketTransport implements AppByteTransport {
  readonly readable: AsyncIterable<Uint8Array>;

  private readonly onState: (state: AppTransportState) => void;
  private readonly inbound = new AsyncByteQueue<InboundPayload>();
  private readonly url: string;
  private socket: WebSocket | undefined;
  private socketGeneration = 0;
  private authorityEpoch = "";
  private cursor: number | null = null;
  private persistedCursor: number | null = null;
  private cursorGeneration = 0;
  private ready = false;
  private reconnectAttempts = 0;
  private lastDisconnect = "";
  private replayTarget = 0;
  private readonly pendingOutbound = new Map<
    string,
    { payload: string; bytes: number; sentGeneration: number }
  >();
  private readonly ownedRequestIds = new Set<string>();
  private pendingOutboundBytes = 0;
  private closed = false;
  private fatalFailure: Error | undefined;
  private readyWaiters: Array<{ resolve: () => void; reject: (cause: unknown) => void }> = [];

  private constructor(options: AppWebSocketTransportOptions) {
    this.onState = options.onState ?? (() => undefined);
    this.url = websocketUrl();
    this.readable = this.readInbound();
    const stored = readStoredCursor();
    if (stored !== undefined) {
      this.authorityEpoch = stored.epoch;
      this.cursor = stored.cursor;
      this.persistedCursor = stored.cursor;
    }
  }

  static async connect(options: AppWebSocketTransportOptions): Promise<AppWebSocketTransport> {
    const transport = new AppWebSocketTransport(options);
    transport.open(false);
    try {
      await transport.waitUntilReady(5_000);
      return transport;
    } catch (cause) {
      await transport.close();
      throw cause;
    }
  }

  async write(bytes: Uint8Array): Promise<void> {
    const payload = decodeSingleJsonLine(bytes);
    const clientFrameId = appRequestId(payload);
    const envelope = JSON.stringify({ type: "app_frame", clientFrameId, payload });
    if (UTF8.encode(envelope).length > MAX_ENVELOPE_BYTES) {
      throw new AppRequestNotSent("WebSocket App Protocol envelope is too large");
    }
    const existing = this.pendingOutbound.get(clientFrameId);
    if (existing !== undefined && existing.payload !== payload) {
      throw new AppTransportClosed("App request identity was reused with different content");
    }
    if (existing === undefined) {
      const payloadBytes = UTF8.encode(payload).length;
      if (this.pendingOutbound.size >= MAX_PENDING_OUTBOUND_FRAMES
        || this.pendingOutboundBytes + payloadBytes > MAX_PENDING_OUTBOUND_BYTES) {
        throw new AppRequestNotSent("Pending App request queue exceeded its hard bound");
      }
      this.pendingOutbound.set(clientFrameId, {
        payload,
        bytes: payloadBytes,
        sentGeneration: 0,
      });
      this.pendingOutboundBytes += payloadBytes;
      this.ownedRequestIds.add(clientFrameId);
    }
    for (;;) {
      while (!this.closed && !this.ready) await this.waitUntilReady(15_000);
      if (this.closed) throw this.fatalFailure ?? new AppTransportClosed("WebSocket transport is closed");
      const pending = this.pendingOutbound.get(clientFrameId);
      // Reconnect replay may already have sent or acknowledged this exact request.
      if (pending === undefined || pending.sentGeneration === this.socketGeneration) return;
      const socket = this.socket;
      if (socket === undefined || socket.readyState !== WebSocket.OPEN) {
        throw new AppTransportClosed("WebSocket transport is not writable");
      }
      try {
        await waitForSocketBuffer(socket);
      } catch (cause) {
        if (!this.closed && (!this.ready || socket !== this.socket)) continue;
        throw this.fatalFailure ?? cause;
      }
      if (this.closed) throw this.fatalFailure ?? new AppTransportClosed("WebSocket transport is closed");
      if (!this.ready || socket !== this.socket) continue;
      // Every wait relinquishes send ownership to replay and acknowledgement handling.
      const current = this.pendingOutbound.get(clientFrameId);
      if (current === undefined || current.sentGeneration === this.socketGeneration) return;
      if (socket.readyState !== WebSocket.OPEN) {
        throw new AppTransportClosed("WebSocket transport is not writable");
      }
      socket.send(envelope);
      current.sentGeneration = this.socketGeneration;
      if (socket.bufferedAmount > MAX_SOCKET_BUFFER_BYTES) {
        this.fail(new AppTransportClosed("WebSocket output buffer exceeded its hard bound"));
        throw this.fatalFailure;
      }
      return;
    }
  }

  async close(): Promise<TransportExit> {
    if (!this.closed) {
      this.closed = true;
      this.ready = false;
      this.resolveReadyWaiters(new AppTransportClosed("WebSocket transport was closed"));
      this.inbound.finish();
      this.socket?.close(1_000, "client close");
      this.onState({ status: "closed", detail: "connection.closed" });
    }
    return { code: 0, signal: null };
  }

  private open(reconnecting: boolean): void {
    if (this.closed) return;
    this.ready = false;
    this.onState({
      status: reconnecting ? "reconnecting" : "connecting",
      detail: reconnecting
        ? `connection.reconnecting${this.lastDisconnect.length === 0 ? "" : `:${this.lastDisconnect}`}`
        : "connection.connecting",
    });
    const generation = ++this.socketGeneration;
    const socket = new WebSocket(this.url);
    this.socket = socket;
    const handshakeTimer = window.setTimeout(() => {
      if (!this.ready && this.socketGeneration === generation) {
        socket.close(4_003, "server_hello timeout");
      }
    }, 5_000);
    socket.addEventListener("open", () => {
      if (generation !== this.socketGeneration || this.closed) return;
      socket.send(JSON.stringify({
        type: "client_hello",
        protocolVersion: TRANSPORT_VERSION,
        epoch: this.authorityEpoch,
        cursor: this.cursor,
        capability: "",
      }));
    });
    socket.addEventListener("message", (event) => {
      if (generation !== this.socketGeneration || this.closed) return;
      try {
        this.acceptMessage(event.data);
      } catch (cause) {
        this.fail(cause instanceof Error
          ? cause
          : new AppTransportClosed("Invalid WebSocket transport message", { cause }));
      }
    });
    socket.addEventListener("close", (event) => {
      window.clearTimeout(handshakeTimer);
      if (generation !== this.socketGeneration || this.closed) return;
      this.ready = false;
      this.lastDisconnect = `WebSocket ${event.code}${event.reason.length === 0 ? "" : `：${event.reason}`}`;
      if (event.code === 1_000) {
        // An orderly Host close is EOF, not a reconnectable network loss.
        // finish() preserves queued bytes, including the shutdown response.
        void this.close();
        return;
      }
      if (event.code === 4_009 || event.code === 4_010) {
        this.fail(new AppTransportClosed(
          event.code === 4_009
            ? "Java Host requires an authoritative resync"
            : "Another local renderer owns the active connection",
        ));
        return;
      }
      this.scheduleReconnect();
    });
    socket.addEventListener("error", () => {
      // The close event owns bounded reconnect and preserves the cursor.
    });
  }

  private acceptMessage(raw: unknown): void {
    if (typeof raw !== "string" || UTF8.encode(raw).length > MAX_ENVELOPE_BYTES) {
      throw new AppTransportClosed("WebSocket transport emitted an invalid text envelope");
    }
    let envelope: unknown;
    try {
      envelope = JSON.parse(raw) as unknown;
    } catch {
      // Native parser errors can quote private App Protocol payloads in diagnostics.
      throw new AppTransportClosed("WebSocket transport envelope is not valid JSON");
    }
    if (!isRecord(envelope) || envelope.protocolVersion !== TRANSPORT_VERSION
      || typeof envelope.type !== "string" || typeof envelope.epoch !== "string") {
      throw new AppTransportClosed("WebSocket transport envelope failed validation");
    }
    if (envelope.type === "server_hello") {
      assertExactKeys(envelope, [
        "type", "protocolVersion", "epoch", "connectionId", "nextSeq", "capabilities",
      ]);
      if (!/^[A-Za-z0-9_-]{22}$/u.test(envelope.epoch)
        || typeof envelope.connectionId !== "string"
        || !/^[A-Za-z0-9._:-]{1,160}$/u.test(envelope.connectionId)
        || !isPositiveInteger(envelope.nextSeq)
        || !validCapabilities(envelope.capabilities)) {
        throw new AppTransportClosed("server_hello facts failed validation");
      }
      if (this.authorityEpoch.length > 0 && envelope.epoch !== this.authorityEpoch) {
        throw new AppTransportClosed("Java Host authority epoch changed without resync");
      }
      this.authorityEpoch = envelope.epoch;
      const expectedNext = (this.cursor ?? 0) + 1;
      if (envelope.nextSeq < expectedNext) {
        throw new AppTransportClosed("server_hello sequence moved backwards");
      }
      this.ready = true;
      this.replayTarget = envelope.nextSeq - 1;
      this.resolveReadyWaiters();
      this.onState({
        status: "ready",
        epoch: this.authorityEpoch,
        sequence: this.cursor ?? 0,
      });
      this.resendPendingIfCaughtUp();
      return;
    }
    if (envelope.type === "resync_snapshot") {
      assertExactKeys(envelope, [
        "type", "protocolVersion", "epoch", "seq", "reason", "resumeCursor", "snapshot",
      ]);
      if (!/^[A-Za-z0-9_-]{22}$/u.test(envelope.epoch)
        || !isNonNegativeInteger(envelope.seq)
        || envelope.resumeCursor !== envelope.seq
        || typeof envelope.reason !== "string"
        || !/^[a-z0-9._-]{1,128}$/u.test(envelope.reason)
        || !validResyncSnapshot(envelope.snapshot)) {
        throw new AppTransportClosed("resync_snapshot failed validation");
      }
      this.ready = false;
      // Already yielded payloads must not overwrite this authoritative cut,
      // including when a resync keeps the same authority epoch.
      this.cursorGeneration++;
      this.authorityEpoch = envelope.epoch;
      this.cursor = envelope.seq;
      this.persistedCursor = envelope.seq;
      this.pendingOutbound.clear();
      this.pendingOutboundBytes = 0;
      this.ownedRequestIds.clear();
      storeCursor(envelope.epoch, envelope.seq);
      this.onState({
        status: "resyncing",
        epoch: this.authorityEpoch,
        sequence: envelope.seq,
        reason: envelope.reason,
      });
      return;
    }
    if (!this.ready || envelope.epoch !== this.authorityEpoch) {
      throw new AppTransportClosed("Sequenced frame preceded server_hello or changed epoch");
    }
    if (envelope.type === "client_ack") {
      assertExactKeys(envelope, [
        "type", "protocolVersion", "epoch", "seq", "clientFrameId",
      ]);
      this.acceptSequence(envelope.seq);
      if (typeof envelope.clientFrameId !== "string"
        || !/^[A-Za-z0-9_-]{1,160}$/u.test(envelope.clientFrameId)) {
        throw new AppTransportClosed("client_ack identity failed validation");
      }
      const accepted = this.pendingOutbound.get(envelope.clientFrameId);
      if (accepted !== undefined) {
        this.pendingOutbound.delete(envelope.clientFrameId);
        this.pendingOutboundBytes -= accepted.bytes;
      }
      this.commitCursor(envelope.seq);
      return;
    }
    if (envelope.type === "host_fault") {
      assertExactKeys(envelope, ["type", "protocolVersion", "epoch", "seq", "reason"]);
      this.acceptSequence(envelope.seq);
      if (typeof envelope.reason !== "string"
        || !/^[a-z0-9._-]{1,128}$/u.test(envelope.reason)) {
        throw new AppTransportClosed("host_fault reason failed validation");
      }
      throw new AppTransportClosed("startup.javaHostUnavailable", {
        cause: new Error(envelope.reason),
      });
    }
    if (envelope.type === "app_frame") {
      const targeted = Object.hasOwn(envelope, "targetClientFrameId");
      assertExactKeys(envelope, targeted
        ? ["type", "protocolVersion", "epoch", "seq", "payload", "targetClientFrameId"]
        : ["type", "protocolVersion", "epoch", "seq", "payload"]);
      this.acceptSequence(envelope.seq);
      if (targeted) {
        if (typeof envelope.targetClientFrameId !== "string"
          || !/^[A-Za-z0-9_-]{1,160}$/u.test(envelope.targetClientFrameId)) {
          throw new AppTransportClosed("App response ownership failed validation");
        }
        if (!this.ownedRequestIds.delete(envelope.targetClientFrameId)) {
          // A fresh Renderer resumes the shared authoritative notification
          // cursor but does not inherit another Renderer's in-memory RPCs.
          // Consume that old response at the transport layer so it cannot be
          // mistaken for a response to the new App Client.
          this.commitCursor(envelope.seq);
          return;
        }
      }
      this.enqueuePayload(envelope.payload, envelope.seq);
      this.commitCursor(envelope.seq);
      return;
    }
    if (envelope.type === "app_frames") {
      assertExactKeys(envelope, ["type", "protocolVersion", "epoch", "seq", "payloads"]);
      this.acceptSequence(envelope.seq);
      if (!Array.isArray(envelope.payloads)
        || envelope.payloads.length < 1 || envelope.payloads.length > 32) {
        throw new AppTransportClosed("Volatile App Protocol batch has invalid bounds");
      }
      for (let index = 0; index < envelope.payloads.length; index++) {
        this.enqueuePayload(
          envelope.payloads[index],
          index === envelope.payloads.length - 1 ? envelope.seq : undefined,
        );
      }
      this.commitCursor(envelope.seq);
      return;
    }
    throw new AppTransportClosed("Java Host emitted an unknown transport envelope");
  }

  private acceptSequence(value: unknown): asserts value is number {
    const expected = (this.cursor ?? 0) + 1;
    if (!isPositiveInteger(value) || value !== expected) {
      throw new AppTransportClosed(`Expected transport sequence ${expected}`);
    }
  }

  private enqueuePayload(value: unknown, consumedSequence?: number): void {
    if (typeof value !== "string" || value.length === 0
      || value.includes("\n") || value.includes("\r")) {
      throw new AppTransportClosed("App Protocol payload is not one JSONL frame");
    }
    const bytes = UTF8.encode(`${value}\n`);
    if (bytes.length - 1 > MAX_APP_FRAME_BYTES) {
      throw new AppTransportClosed("App Protocol payload exceeds its byte bound");
    }
    this.inbound.push({
      bytes,
      epoch: this.authorityEpoch,
      cursorGeneration: this.cursorGeneration,
      ...(consumedSequence === undefined ? {} : { consumedSequence }),
    });
  }

  private commitCursor(sequence: number): void {
    this.cursor = sequence;
    // A successful sequenced exchange, rather than a bare upgrade/hello,
    // proves that the Java App Protocol is healthy. Resetting backoff at
    // server_hello would turn an immediately failing Host into a 100 ms loop.
    this.reconnectAttempts = 0;
    this.onState({ status: "ready", epoch: this.authorityEpoch, sequence });
    this.resendPendingIfCaughtUp();
  }

  private async *readInbound(): AsyncGenerator<Uint8Array> {
    for await (const item of this.inbound) {
      yield item.bytes;
      if (item.cursorGeneration === this.cursorGeneration
        && item.consumedSequence !== undefined) {
        this.persistConsumedCursor(item.epoch, item.consumedSequence);
      }
    }
  }

  private persistConsumedCursor(epoch: string, sequence: number): void {
    if (epoch !== this.authorityEpoch
      || (this.persistedCursor !== null && sequence <= this.persistedCursor)) return;
    this.persistedCursor = sequence;
    storeCursor(epoch, sequence);
  }

  private resendPendingIfCaughtUp(): void {
    if (!this.ready || (this.cursor ?? 0) < this.replayTarget
      || this.pendingOutbound.size === 0) return;
    const socket = this.socket;
    if (socket === undefined || socket.readyState !== WebSocket.OPEN) return;
    for (const [clientFrameId, pending] of this.pendingOutbound) {
      if (pending.sentGeneration === this.socketGeneration) continue;
      const envelope = JSON.stringify({
        type: "app_frame",
        clientFrameId,
        payload: pending.payload,
      });
      if (socket.bufferedAmount + UTF8.encode(envelope).length > MAX_SOCKET_BUFFER_BYTES) {
        this.fail(new AppTransportClosed("WebSocket resend buffer exceeded its hard bound"));
        return;
      }
      socket.send(envelope);
      pending.sentGeneration = this.socketGeneration;
    }
  }

  private scheduleReconnect(): void {
    if (this.closed) return;
    const delay = Math.min(2_000, 100 * 2 ** Math.min(this.reconnectAttempts++, 5));
    window.setTimeout(() => this.open(true), delay);
  }

  private waitUntilReady(timeoutMilliseconds: number): Promise<void> {
    if (this.ready) return Promise.resolve();
    if (this.closed) return Promise.reject(
      this.fatalFailure ?? new AppTransportClosed("WebSocket transport is closed"),
    );
    return new Promise<void>((resolve, reject) => {
      const waiter = { resolve, reject };
      this.readyWaiters.push(waiter);
      window.setTimeout(() => {
        const index = this.readyWaiters.indexOf(waiter);
        if (index >= 0) {
          this.readyWaiters.splice(index, 1);
          reject(new AppTransportClosed("Timed out waiting for server_hello"));
        }
      }, timeoutMilliseconds);
    });
  }

  private resolveReadyWaiters(failure?: Error): void {
    const waiters = this.readyWaiters;
    this.readyWaiters = [];
    for (const waiter of waiters) {
      if (failure === undefined) waiter.resolve();
      else waiter.reject(failure);
    }
  }

  private fail(cause: Error): void {
    if (this.closed) return;
    this.fatalFailure = cause;
    this.closed = true;
    this.ready = false;
    try {
      this.socket?.close(TRANSPORT_VALIDATION_CLOSE_CODE, "transport validation failed");
    } catch {
      // Closing the socket is best effort. It must never prevent the original
      // validation failure from settling readers and startup waiters.
    }
    this.resolveReadyWaiters(cause);
    this.inbound.fail(cause);
    this.onState({ status: "closed", detail: cause.message });
  }
}

function websocketUrl(): string {
  const url = new URL("/_app", window.location.href);
  url.protocol = url.protocol === "https:" ? "wss:" : "ws:";
  return url.toString();
}

function decodeSingleJsonLine(bytes: Uint8Array): string {
  if (bytes.length < 2 || bytes[bytes.length - 1] !== 0x0a
    || bytes.length - 1 > MAX_APP_FRAME_BYTES) {
    throw new AppTransportClosed("App client write must contain exactly one bounded JSONL frame");
  }
  const payloadBytes = bytes.subarray(0, bytes.length - 1);
  if (payloadBytes.includes(0x0a) || payloadBytes.includes(0x0d)) {
    throw new AppTransportClosed("App client write contains multiple JSONL frames");
  }
  return UTF8_FATAL.decode(payloadBytes);
}

function appRequestId(payload: string): string {
  let value: unknown;
  try {
    value = JSON.parse(payload);
  } catch (cause) {
    throw new AppTransportClosed("App client write is not valid JSON", { cause });
  }
  if (!isRecord(value) || value.jsonrpc !== "2.0"
    || typeof value.id !== "string"
    || !/^[A-Za-z0-9_-]{1,160}$/u.test(value.id)) {
    throw new AppTransportClosed("App client write lacks a bounded request identity");
  }
  return value.id;
}

async function waitForSocketBuffer(socket: WebSocket): Promise<void> {
  const deadline = performance.now() + 5_000;
  while (socket.bufferedAmount > SOCKET_BUFFER_LOW_WATER_BYTES) {
    if (socket.readyState !== WebSocket.OPEN || performance.now() >= deadline) {
      throw new AppTransportClosed("WebSocket output did not drain within its deadline");
    }
    await new Promise<void>((resolve) => window.setTimeout(resolve, 16));
  }
}

function validCapabilities(value: unknown): boolean {
  if (!isRecord(value)) return false;
  try {
    assertExactKeys(value, [
      "cursorReplay", "resyncSnapshots", "volatileBatching",
      "maxInboundFrameBytes", "maxReplayFrames",
    ]);
  } catch {
    return false;
  }
  return value.cursorReplay === true && value.resyncSnapshots === true
    && value.volatileBatching === true
    && value.maxInboundFrameBytes === MAX_APP_FRAME_BYTES
    && value.maxReplayFrames === 2_048;
}

function validResyncSnapshot(value: unknown): boolean {
  if (!isRecord(value)) return false;
  try {
    assertExactKeys(value, ["appProtocol", "activeOutcome", "sessionResume"]);
  } catch {
    return false;
  }
  return value.appProtocol === "reinitialize_required"
    && value.activeOutcome === "unknown"
    && value.sessionResume === "java_authoritative";
}

function readStoredCursor(): { readonly epoch: string; readonly cursor: number } | undefined {
  try {
    const value: unknown = JSON.parse(window.sessionStorage.getItem(CURSOR_KEY) ?? "null");
    return isRecord(value) && Object.keys(value).sort().join(",") === "cursor,epoch"
      && typeof value.epoch === "string" && /^[A-Za-z0-9_-]{22}$/u.test(value.epoch)
      && isNonNegativeInteger(value.cursor)
      ? { epoch: value.epoch, cursor: value.cursor }
      : undefined;
  } catch {
    return undefined;
  }
}

function storeCursor(epoch: string, cursor: number): void {
  try {
    window.sessionStorage.setItem(CURSOR_KEY, JSON.stringify({ epoch, cursor }));
  } catch {
    // Cursor still remains in memory for reconnect; storage can be unavailable.
  }
}

function assertExactKeys(value: Readonly<Record<string, unknown>>, expected: readonly string[]): void {
  const actual = Object.keys(value).sort();
  const wanted = [...expected].sort();
  if (actual.length !== wanted.length || actual.some((key, index) => key !== wanted[index])) {
    throw new AppTransportClosed("Transport envelope contains missing or unknown fields");
  }
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function isPositiveInteger(value: unknown): value is number {
  return typeof value === "number" && Number.isSafeInteger(value) && value > 0;
}

function isNonNegativeInteger(value: unknown): value is number {
  return typeof value === "number" && Number.isSafeInteger(value) && value >= 0;
}

interface InboundPayload {
  readonly bytes: Uint8Array;
  readonly epoch: string;
  readonly cursorGeneration: number;
  readonly consumedSequence?: number;
}

class AsyncByteQueue<T extends { readonly bytes: Uint8Array }> implements AsyncIterable<T> {
  private readonly values: T[] = [];
  private readonly waiters: Array<{
    resolve: (result: IteratorResult<T>) => void;
    reject: (cause: unknown) => void;
  }> = [];
  private finished = false;
  private failure: Error | undefined;
  private queuedBytes = 0;

  push(value: T): void {
    if (this.finished || this.failure !== undefined) return;
    const waiter = this.waiters.shift();
    if (waiter !== undefined) {
      waiter.resolve({ value, done: false });
      return;
    }
    if (this.values.length >= MAX_PENDING_INBOUND_FRAMES
      || this.queuedBytes + value.bytes.byteLength > MAX_PENDING_INBOUND_BYTES) {
      throw new AppTransportClosed("Pending App response queue exceeded its hard bound");
    }
    this.values.push(value);
    this.queuedBytes += value.bytes.byteLength;
  }

  finish(): void {
    if (this.finished || this.failure !== undefined) return;
    this.finished = true;
    for (const waiter of this.waiters.splice(0)) {
      waiter.resolve({ value: undefined, done: true });
    }
  }

  fail(cause: Error): void {
    if (this.finished || this.failure !== undefined) return;
    this.failure = cause;
    this.values.length = 0;
    this.queuedBytes = 0;
    for (const waiter of this.waiters.splice(0)) waiter.reject(cause);
  }

  [Symbol.asyncIterator](): AsyncIterator<T> {
    return {
      next: () => {
        const value = this.values.shift();
        if (value !== undefined) {
          this.queuedBytes -= value.bytes.byteLength;
          return Promise.resolve({ value, done: false });
        }
        if (this.failure !== undefined) return Promise.reject(this.failure);
        if (this.finished) return Promise.resolve({ value: undefined, done: true });
        return new Promise<IteratorResult<T>>((resolve, reject) => {
          this.waiters.push({ resolve, reject });
        });
      },
    };
  }
}
