import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { AppWebSocketTransport } from "@/transport/app-websocket-transport";

const epoch = "E".repeat(22);
const originalWebSocket = globalThis.WebSocket;

describe("browser App WebSocket transport", () => {
  beforeEach(() => {
    FakeWebSocket.instances.length = 0;
    FakeWebSocket.serverEpoch = epoch;
    FakeWebSocket.nextSequence = 1;
    FakeWebSocket.answerHello = true;
    window.sessionStorage.clear();
    Object.defineProperty(globalThis, "WebSocket", {
      configurable: true,
      value: FakeWebSocket,
    });
  });

  afterEach(() => {
    vi.useRealTimers();
    Object.defineProperty(globalThis, "WebSocket", {
      configurable: true,
      value: originalWebSocket,
    });
  });

  test("rejects malformed envelopes without copying protocol contents into diagnostics", async () => {
    const states: unknown[] = [];
    const transport = await AppWebSocketTransport.connect({
      bootstrap: { host: "browser" },
      onState: (state) => states.push(state),
    });
    const reader = transport.readable[Symbol.asyncIterator]();
    const rejected = reader.next().catch((cause: unknown) => cause);
    const socket = FakeWebSocket.instances[0]!;
    socket.dispatchEvent(new MessageEvent("message", { data: "synthetic-private-protocol-is-not-json" }));

    const failure = await rejected;
    expect(failure).toBeInstanceOf(Error);
    expect((failure as Error).message).toBe("WebSocket transport envelope is not valid JSON");
    expect((failure as Error).cause).toBeUndefined();
    expect(states.at(-1)).toEqual({ status: "closed", detail: "WebSocket transport envelope is not valid JSON" });
    expect(socket.closedWith?.reason).toBe("transport validation failed");
    await transport.close();
  });

  test("carries a legal quote-heavy inner frame through its encoded envelope", async () => {
    const transport = await AppWebSocketTransport.connect({ bootstrap: { host: "browser" } });
    const payload = JSON.stringify({ jsonrpc: "2.0", id: "req_quoted", method: "product/state/update",
      params: { text: "\\\"".repeat(250_000) } });
    expect(new TextEncoder().encode(payload).length).toBeLessThan(1_048_576);
    await transport.write(new TextEncoder().encode(payload + "\n"));
    const socket = FakeWebSocket.instances[0]!;
    const envelope = socket.sent[1]!;
    expect(new TextEncoder().encode(envelope).length).toBeGreaterThan(1_048_576 + 4_096);
    expect(JSON.parse(envelope).payload).toBe(payload);
    await transport.close();
  });

  test("negotiates hello, hides client_ack and restores exact JSONL bytes", async () => {
    const transport = await AppWebSocketTransport.connect({
      bootstrap: { host: "browser" },
    });
    const socket = FakeWebSocket.instances[0]!;
    const hello = JSON.parse(socket.sent[0]!) as Record<string, unknown>;
    expect(hello).toMatchObject({
      type: "client_hello",
      protocolVersion: 1,
      epoch: "",
      cursor: null,
      capability: "",
    });

    const request = "{\"jsonrpc\":\"2.0\",\"id\":\"req_1\",\"method\":\"initialize\",\"params\":{}}";
    await transport.write(new TextEncoder().encode(`${request}\n`));
    expect(JSON.parse(socket.sent[1]!)).toEqual({
      type: "app_frame",
      clientFrameId: "req_1",
      payload: request,
    });

    socket.message({
      type: "client_ack",
      protocolVersion: 1,
      epoch,
      seq: 1,
      clientFrameId: "req_1",
    });
    const response = "{\"jsonrpc\":\"2.0\",\"id\":\"req_1\",\"result\":{}}";
    socket.message({
      type: "app_frame",
      protocolVersion: 1,
      epoch,
      seq: 2,
      payload: response,
      targetClientFrameId: "req_1",
    });
    const reader = transport.readable[Symbol.asyncIterator]();
    const next = await reader.next();
    expect(new TextDecoder().decode(next.value)).toBe(`${response}\n`);
    expect(window.sessionStorage.getItem(
      "compileflow.app-transport.cursor.v1",
    )).toBeNull();
    const waiting = reader.next();
    await Promise.resolve();
    expect(JSON.parse(window.sessionStorage.getItem(
      "compileflow.app-transport.cursor.v1",
    )!)).toEqual({ epoch, cursor: 2 });
    await transport.close();
    await waiting;
  });

  test("rejects multi-frame writes before they reach the socket", async () => {
    const transport = await AppWebSocketTransport.connect({
      bootstrap: { host: "browser" },
    });
    await expect(transport.write(new TextEncoder().encode("{}\n{}\n")))
      .rejects.toThrow("multiple JSONL frames");
    expect(FakeWebSocket.instances[0]!.sent).toHaveLength(1);
    await transport.close();
  });

  test("drains a normal host close without reconnecting or losing its final response", async () => {
    vi.useFakeTimers();
    const states: string[] = [];
    const transport = await AppWebSocketTransport.connect({
      bootstrap: { host: "browser" },
      onState: (state) => states.push(state.status),
    });
    const socket = FakeWebSocket.instances[0]!;
    const request = JSON.stringify({ jsonrpc: "2.0", id: "shutdown", method: "runtime/shutdown", params: {} });
    await transport.write(new TextEncoder().encode(`${request}\n`));
    socket.message({ type: "client_ack", protocolVersion: 1, epoch, seq: 1, clientFrameId: "shutdown" });
    const response = JSON.stringify({ jsonrpc: "2.0", id: "shutdown", result: { accepted: true } });
    socket.message({ type: "app_frame", protocolVersion: 1, epoch, seq: 2,
      payload: response, targetClientFrameId: "shutdown" });
    socket.close(1_000, "App Protocol ended");
    await vi.advanceTimersByTimeAsync(10_000);
    expect(FakeWebSocket.instances).toHaveLength(1);
    expect(states.at(-1)).toBe("closed");
    const reader = transport.readable[Symbol.asyncIterator]();
    expect(new TextDecoder().decode((await reader.next()).value)).toBe(`${response}\n`);
    expect((await reader.next()).done).toBe(true);
    await expect(transport.write(new TextEncoder().encode(`${request}\n`))).rejects.toThrow("closed");
  });

  test("adopts an authoritative resync epoch before rebuilding the App client", async () => {
    const states: string[] = [];
    await AppWebSocketTransport.connect({
      bootstrap: { host: "browser" },
      onState: (state) => states.push(state.status),
    });
    const socket = FakeWebSocket.instances[0]!;
    const replacementEpoch = "N".repeat(22);
    socket.message({
      type: "resync_snapshot",
      protocolVersion: 1,
      epoch: replacementEpoch,
      seq: 37,
      reason: "epoch_changed",
      resumeCursor: 37,
      snapshot: {
        appProtocol: "reinitialize_required",
        activeOutcome: "unknown",
        sessionResume: "java_authoritative",
      },
    });
    socket.close(4_009, "reinitialize");
    expect(states).toContain("resyncing");
    expect(JSON.parse(window.sessionStorage.getItem(
      "compileflow.app-transport.cursor.v1",
    )!)).toEqual({ epoch: replacementEpoch, cursor: 37 });

    FakeWebSocket.serverEpoch = replacementEpoch;
    FakeWebSocket.nextSequence = 38;
    const recovered = await AppWebSocketTransport.connect({
      bootstrap: { host: "browser" },
    });
    const recoveredHello = JSON.parse(
      FakeWebSocket.instances[1]!.sent[0]!,
    ) as Record<string, unknown>;
    expect(recoveredHello).toMatchObject({
      type: "client_hello",
      epoch: replacementEpoch,
      cursor: 37,
    });
    await recovered.close();
  });

  test.each([
    { replacementEpoch: "N".repeat(22), cut: 0 },
    { replacementEpoch: "N".repeat(22), cut: 3 },
    { replacementEpoch: epoch, cut: 0 },
    { replacementEpoch: epoch, cut: 3 },
  ])("keeps the resync cursor when an earlier payload finishes consumption ($replacementEpoch, $cut)", async ({ replacementEpoch, cut }) => {
    vi.useFakeTimers();
    const transport = await AppWebSocketTransport.connect({ bootstrap: { host: "browser" } });
    const first = FakeWebSocket.instances[0]!;
    first.message({ type: "app_frame", protocolVersion: 1, epoch, seq: 1, payload: "{}" });
    const reader = transport.readable[Symbol.asyncIterator]();
    expect(new TextDecoder().decode((await reader.next()).value)).toBe("{}\n");

    FakeWebSocket.answerHello = false;
    first.close(1_006, "connection lost while the prior payload was being consumed");
    await vi.advanceTimersByTimeAsync(100);
    const resumed = FakeWebSocket.instances[1]!;
    resumed.message({
      type: "resync_snapshot", protocolVersion: 1, epoch: replacementEpoch, seq: cut,
      reason: replacementEpoch === epoch ? "cursor_expired" : "epoch_changed", resumeCursor: cut,
      snapshot: { appProtocol: "reinitialize_required", activeOutcome: "unknown",
        sessionResume: "java_authoritative" },
    });
    resumed.close(4_009, "reinitialize");

    await expect(reader.next()).rejects.toThrow("Java Host requires an authoritative resync");
    expect(JSON.parse(window.sessionStorage.getItem(
      "compileflow.app-transport.cursor.v1",
    )!)).toEqual({ epoch: replacementEpoch, cursor: cut });
    await transport.close();
  });

  test("resends an unacknowledged request exactly after same-epoch reconnect", async () => {
    const transport = await AppWebSocketTransport.connect({
      bootstrap: { host: "browser" },
    });
    const first = FakeWebSocket.instances[0]!;
    const request = "{\"jsonrpc\":\"2.0\",\"id\":\"req_retry\",\"method\":\"initialize\",\"params\":{}}";
    await transport.write(new TextEncoder().encode(`${request}\n`));

    first.close(1_006, "connection lost before acknowledgement");
    await eventually(() => FakeWebSocket.instances.length === 2);
    const resumed = FakeWebSocket.instances[1]!;
    await eventually(() => resumed.sent.length >= 2);

    expect(JSON.parse(resumed.sent[0]!)).toMatchObject({
      type: "client_hello",
      epoch,
      cursor: null,
    });
    expect(JSON.parse(resumed.sent[1]!)).toEqual({
      type: "app_frame",
      clientFrameId: "req_retry",
      payload: request,
    });
    expect(resumed.sent).toHaveLength(2);
    await transport.close();
  });

  test("reconnect replay checks encoded envelope bytes before queuing its last frame", async () => {
    vi.useFakeTimers();
    const transport = await AppWebSocketTransport.connect({ bootstrap: { host: "browser" } });
    try {
      const encoder = new TextEncoder();
      let pendingBytes = 0;
      for (let index = 0; index < 3; index++) {
        const request = JSON.stringify({
          jsonrpc: "2.0", id: "replay_bounded_" + index, method: "product/state/update",
          params: { text: "\\\"".repeat(250_000) },
        });
        const bytes = encoder.encode(request + "\n");
        expect(bytes.length - 1).toBeLessThanOrEqual(1_048_576);
        pendingBytes += bytes.length - 1;
        await transport.write(bytes);
      }
      expect(pendingBytes).toBeLessThanOrEqual(4_194_304);
      const first = FakeWebSocket.instances[0]!;
      const originalFrames = first.sent.slice(1);
      expect(originalFrames.reduce((sum, frame) => sum + encoder.encode(frame).length, 0))
        .toBeGreaterThan(4_194_304);

      // A reconnect replays synchronously. Count actual UTF-8 bytes queued by
      // send(), including JSON-envelope escaping; the hello has already drained.
      const send = FakeWebSocket.prototype.send;
      const replaySend = vi.spyOn(FakeWebSocket.prototype, "send").mockImplementation(
        function (this: FakeWebSocket, message: string): void {
          send.call(this, message);
          if (JSON.parse(message).type === "app_frame") {
            this.bufferedAmount += encoder.encode(message).length;
          }
        },
      );
      try {
        first.close(1_006, "connection lost before acknowledgement");
        await vi.advanceTimersByTimeAsync(100);
        const resumed = FakeWebSocket.instances[1]!;
        expect(resumed.bufferedAmount).toBeLessThanOrEqual(4_194_304);
        expect(resumed.sent.slice(1)).toEqual(originalFrames.slice(0, 2));
        expect(resumed.closedWith).toEqual({
          code: 4_007, reason: "transport validation failed",
        });
        await expect(transport.readable[Symbol.asyncIterator]().next())
          .rejects.toThrow("WebSocket resend buffer exceeded its hard bound");
      } finally {
        replaySend.mockRestore();
      }
    } finally {
      await transport.close();
    }
  });

  test("sends a write queued during reconnect only once in the resumed generation", async () => {
    vi.useFakeTimers();
    const transport = await AppWebSocketTransport.connect({ bootstrap: { host: "browser" } });
    const first = FakeWebSocket.instances[0]!;
    const request = JSON.stringify({ jsonrpc: "2.0", id: "req_during_reconnect",
      method: "session/list", params: {} });
    first.close(1_006, "temporary connection loss");
    const written = transport.write(new TextEncoder().encode(request + "\n"));
    void written.catch(() => undefined);
    await vi.advanceTimersByTimeAsync(100);
    await expect(written).resolves.toBeUndefined();
    const resumed = FakeWebSocket.instances[1]!;
    expect(resumed.sent.map((frame) => JSON.parse(frame)).filter((frame) => frame.type === "app_frame"))
      .toEqual([{ type: "app_frame", clientFrameId: "req_during_reconnect", payload: request }]);
    await transport.close();
  });

  test("an acknowledgement during drain settles the queued write without sending it again", async () => {
    vi.useFakeTimers();
    const transport = await AppWebSocketTransport.connect({ bootstrap: { host: "browser" } });
    FakeWebSocket.answerHello = false;
    FakeWebSocket.instances[0]!.close(1_006, "temporary connection loss");
    const request = JSON.stringify({ jsonrpc: "2.0", id: "req_acked_during_drain",
      method: "session/list", params: {} });
    const written = transport.write(new TextEncoder().encode(request + "\n"));
    void written.catch(() => undefined);
    await vi.advanceTimersByTimeAsync(100);
    const resumed = FakeWebSocket.instances[1]!;
    resumed.bufferedAmount = 1_048_577;
    resumed.message({
      type: "server_hello", protocolVersion: 1, epoch,
      connectionId: "resumed-fixture", nextSeq: 1,
      capabilities: { cursorReplay: true, resyncSnapshots: true, volatileBatching: true,
        maxInboundFrameBytes: 1_048_576, maxReplayFrames: 2_048 },
    });
    await Promise.resolve();
    await Promise.resolve();
    resumed.message({ type: "client_ack", protocolVersion: 1, epoch, seq: 1,
      clientFrameId: "req_acked_during_drain" });
    resumed.bufferedAmount = 0;
    await vi.advanceTimersByTimeAsync(16);
    await expect(written).resolves.toBeUndefined();
    expect(resumed.sent.map((frame) => JSON.parse(frame)).filter((frame) => frame.type === "app_frame"))
      .toEqual([{ type: "app_frame", clientFrameId: "req_acked_during_drain", payload: request }]);
    await transport.close();
  });

  test("a write waiting on a disconnected socket drains through the replacement generation", async () => {
    vi.useFakeTimers();
    const transport = await AppWebSocketTransport.connect({ bootstrap: { host: "browser" } });
    const first = FakeWebSocket.instances[0]!;
    first.bufferedAmount = 1_048_577;
    const request = JSON.stringify({ jsonrpc: "2.0", id: "req_drain_reconnect",
      method: "session/list", params: {} });
    const written = transport.write(new TextEncoder().encode(request + "\n"));
    void written.catch(() => undefined);
    first.close(1_006, "connection lost while waiting for buffer capacity");
    await vi.advanceTimersByTimeAsync(100);
    await expect(written).resolves.toBeUndefined();
    expect(first.sent).toHaveLength(1);
    const resumed = FakeWebSocket.instances[1]!;
    expect(resumed.sent.map((frame) => JSON.parse(frame)).filter((frame) => frame.type === "app_frame"))
      .toEqual([{ type: "app_frame", clientFrameId: "req_drain_reconnect", payload: request }]);
    await transport.close();
  });

  test("an authoritative resync during drain cannot send a stale queued frame", async () => {
    vi.useFakeTimers();
    const transport = await AppWebSocketTransport.connect({ bootstrap: { host: "browser" } });
    const socket = FakeWebSocket.instances[0]!;
    socket.bufferedAmount = 1_048_577;
    const request = JSON.stringify({ jsonrpc: "2.0", id: "req_drain_resync",
      method: "session/list", params: {} });
    const written = transport.write(new TextEncoder().encode(request + "\n"));
    void written.catch(() => undefined);
    socket.message({
      type: "resync_snapshot", protocolVersion: 1, epoch, seq: 0,
      reason: "cursor_expired", resumeCursor: 0,
      snapshot: { appProtocol: "reinitialize_required", activeOutcome: "unknown",
        sessionResume: "java_authoritative" },
    });
    socket.close(4_009, "reinitialize");
    socket.bufferedAmount = 0;
    await vi.advanceTimersByTimeAsync(16);
    await expect(written).rejects.toThrow("Java Host requires an authoritative resync");
    expect(socket.sent).toHaveLength(1);
  });

  test("replays a lost response without resending its acknowledged request", async () => {
    const transport = await AppWebSocketTransport.connect({
      bootstrap: { host: "browser" },
    });
    const first = FakeWebSocket.instances[0]!;
    const request = "{\"jsonrpc\":\"2.0\",\"id\":\"req_response_loss\",\"method\":\"initialize\",\"params\":{}}";
    await transport.write(new TextEncoder().encode(`${request}\n`));
    first.message({
      type: "client_ack",
      protocolVersion: 1,
      epoch,
      seq: 1,
      clientFrameId: "req_response_loss",
    });

    FakeWebSocket.nextSequence = 3;
    first.close(1_006, "response lost after acknowledgement");
    await eventually(() => FakeWebSocket.instances.length === 2);
    const resumed = FakeWebSocket.instances[1]!;
    await eventually(() => resumed.sent.length >= 1);
    await Promise.resolve();

    expect(JSON.parse(resumed.sent[0]!)).toMatchObject({
      type: "client_hello",
      epoch,
      cursor: 1,
    });
    expect(resumed.sent).toHaveLength(1);
    const response = "{\"jsonrpc\":\"2.0\",\"id\":\"req_response_loss\",\"result\":{}}";
    resumed.message({
      type: "app_frame",
      protocolVersion: 1,
      epoch,
      seq: 2,
      payload: response,
      targetClientFrameId: "req_response_loss",
    });
    const next = await transport.readable[Symbol.asyncIterator]().next();
    expect(new TextDecoder().decode(next.value)).toBe(`${response}\n`);
    await transport.close();
  });

  test("consumes an old Renderer's replayed response without poisoning the new App client", async () => {
    const transport = await AppWebSocketTransport.connect({
      bootstrap: { host: "browser" },
    });
    const socket = FakeWebSocket.instances[0]!;
    const stale = "{\"jsonrpc\":\"2.0\",\"id\":\"old_renderer_request\",\"result\":{}}";
    socket.message({
      type: "app_frame",
      protocolVersion: 1,
      epoch,
      seq: 1,
      payload: stale,
      targetClientFrameId: "old_renderer_request",
    });
    const notification = "{\"jsonrpc\":\"2.0\",\"method\":\"run/event\",\"params\":{}}";
    socket.message({
      type: "app_frame",
      protocolVersion: 1,
      epoch,
      seq: 2,
      payload: notification,
    });

    const next = await transport.readable[Symbol.asyncIterator]().next();
    expect(new TextDecoder().decode(next.value)).toBe(`${notification}\n`);
    await transport.close();
  });

  test("unwraps one bounded volatile batch in exact App Protocol order", async () => {
    const transport = await AppWebSocketTransport.connect({
      bootstrap: { host: "browser" },
    });
    const socket = FakeWebSocket.instances[0]!;
    const first = JSON.stringify({
      jsonrpc: "2.0",
      method: "assistant/delta",
      params: { text: "first" },
    });
    const second = JSON.stringify({
      jsonrpc: "2.0",
      method: "assistant/delta",
      params: { text: "second" },
    });

    socket.message({
      type: "app_frames",
      protocolVersion: 1,
      epoch,
      seq: 1,
      payloads: [first, second],
    });

    const reader = transport.readable[Symbol.asyncIterator]();
    expect(new TextDecoder().decode((await reader.next()).value)).toBe(`${first}\n`);
    expect(new TextDecoder().decode((await reader.next()).value)).toBe(`${second}\n`);
    expect(window.sessionStorage.getItem(
      "compileflow.app-transport.cursor.v1",
    )).toBeNull();
    const waiting = reader.next();
    await Promise.resolve();
    expect(JSON.parse(window.sessionStorage.getItem(
      "compileflow.app-transport.cursor.v1",
    )!)).toEqual({ epoch, cursor: 1 });
    await transport.close();
    await waiting;
  });

  test("fails closed before an unread inbound response queue can grow without bound", async () => {
    const transport = await AppWebSocketTransport.connect({
      bootstrap: { host: "browser" },
    });
    const socket = FakeWebSocket.instances[0]!;
    for (let sequence = 1; sequence <= 2_049; sequence++) {
      socket.message({
        type: "app_frame",
        protocolVersion: 1,
        epoch,
        seq: sequence,
        payload: "{}",
      });
    }
    await expect(transport.readable[Symbol.asyncIterator]().next())
      .rejects.toThrow("Pending App response queue exceeded its hard bound");
  });

  test("rejects the next unacknowledged request at the outbound frame boundary", async () => {
    const transport = await AppWebSocketTransport.connect({
      bootstrap: { host: "browser" },
    });
    for (let index = 0; index < 4_096; index++) {
      const request = JSON.stringify({
        jsonrpc: "2.0",
        id: `pending_${String(index)}`,
        method: "session/list",
        params: {},
      });
      await transport.write(new TextEncoder().encode(`${request}\n`));
    }
    const overflow = JSON.stringify({
      jsonrpc: "2.0",
      id: "pending_overflow",
      method: "session/list",
      params: {},
    });

    await expect(transport.write(new TextEncoder().encode(`${overflow}\n`)))
      .rejects.toThrow("Pending App request queue exceeded its hard bound");
    expect(FakeWebSocket.instances[0]!.sent).toHaveLength(4_097);
    await transport.close();
  });

  test("uses a browser-valid private close code and preserves the protocol failure", async () => {
    const transport = await AppWebSocketTransport.connect({
      bootstrap: { host: "browser" },
    });
    const socket = FakeWebSocket.instances[0]!;
    socket.message({
      type: "future_transport_frame",
      protocolVersion: 1,
      epoch,
    });

    await expect(transport.readable[Symbol.asyncIterator]().next())
      .rejects.toThrow("unknown transport envelope");
    expect(socket.closedWith).toEqual({
      code: 4_007,
      reason: "transport validation failed",
    });
  });

  test("fails closed when the Java Host speaks another transport version", async () => {
    const transport = await AppWebSocketTransport.connect({
      bootstrap: { host: "browser" },
    });
    const socket = FakeWebSocket.instances[0]!;
    socket.message({
      type: "app_frame",
      protocolVersion: 2,
      epoch,
      seq: 1,
      payload: "{}",
    });

    await expect(transport.readable[Symbol.asyncIterator]().next())
      .rejects.toThrow("envelope failed validation");
    expect(socket.closedWith).toEqual({
      code: 4_007,
      reason: "transport validation failed",
    });
  });

  test("projects a bounded Java Host fault into a user-facing startup reason", async () => {
    const transport = await AppWebSocketTransport.connect({
      bootstrap: { host: "browser" },
    });
    FakeWebSocket.instances[0]!.message({
      type: "host_fault",
      protocolVersion: 1,
      epoch,
      seq: 1,
      reason: "java_app_protocol_unavailable",
    });

    await expect(transport.readable[Symbol.asyncIterator]().next())
      .rejects.toMatchObject({
        message: "startup.javaHostUnavailable",
        cause: expect.objectContaining({ message: "java_app_protocol_unavailable" }),
      });
  });

  test("closes a transport whose initial hello times out without leaking reconnects", async () => {
    vi.useFakeTimers();
    FakeWebSocket.answerHello = false;

    const connection = AppWebSocketTransport.connect({
      bootstrap: { host: "browser" },
    });
    const rejected = expect(connection).rejects.toThrow(
      "Timed out waiting for server_hello",
    );
    await vi.advanceTimersByTimeAsync(5_000);

    await rejected;
    expect(FakeWebSocket.instances[0]!.closedWith).toEqual({
      code: 4_003,
      reason: "server_hello timeout",
    });
    await vi.advanceTimersByTimeAsync(10_000);
    expect(FakeWebSocket.instances).toHaveLength(1);
  });

  test("rejects an ended Host during hello without a reconnect loop", async () => {
    vi.useFakeTimers();
    FakeWebSocket.answerHello = false;
    const connection = AppWebSocketTransport.connect({ bootstrap: { host: "browser" } });
    const rejected = expect(connection).rejects.toThrow("closed");
    await Promise.resolve();
    FakeWebSocket.instances[0]!.close(1_000, "App Protocol ended");
    await rejected;
    await vi.advanceTimersByTimeAsync(10_000);
    expect(FakeWebSocket.instances).toHaveLength(1);
  });

});

class FakeWebSocket extends EventTarget {
  static readonly CONNECTING = 0;
  static readonly OPEN = 1;
  static readonly CLOSING = 2;
  static readonly CLOSED = 3;
  static readonly instances: FakeWebSocket[] = [];
  static serverEpoch = epoch;
  static nextSequence = 1;
  static answerHello = true;

  readonly sent: string[] = [];
  readonly url: string;
  closedWith: { code: number; reason: string } | undefined;
  readyState = FakeWebSocket.CONNECTING;
  bufferedAmount = 0;

  constructor(url: string) {
    super();
    this.url = url;
    FakeWebSocket.instances.push(this);
    queueMicrotask(() => {
      this.readyState = FakeWebSocket.OPEN;
      this.dispatchEvent(new Event("open"));
    });
  }

  send(message: string): void {
    this.sent.push(message);
    const value = JSON.parse(message) as Record<string, unknown>;
    if (value.type === "client_hello" && FakeWebSocket.answerHello) {
      queueMicrotask(() => this.message({
        type: "server_hello",
        protocolVersion: 1,
        epoch: FakeWebSocket.serverEpoch,
        connectionId: "connection-fixture",
        nextSeq: FakeWebSocket.nextSequence,
        capabilities: {
          cursorReplay: true,
          resyncSnapshots: true,
          volatileBatching: true,
          maxInboundFrameBytes: 1_048_576,
          maxReplayFrames: 2_048,
        },
      }));
    }
  }

  close(code = 1_000, reason = ""): void {
    if (this.readyState === FakeWebSocket.CLOSED) return;
    this.closedWith = { code, reason };
    this.readyState = FakeWebSocket.CLOSED;
    this.dispatchEvent(new CloseEvent("close", { code, reason }));
  }

  message(value: unknown): void {
    this.dispatchEvent(new MessageEvent("message", {
      data: JSON.stringify(value),
    }));
  }
}

async function eventually(predicate: () => boolean): Promise<void> {
  const deadline = performance.now() + 2_000;
  while (!predicate()) {
    if (performance.now() >= deadline) {
      throw new Error("Timed out waiting for the WebSocket fixture");
    }
    await new Promise<void>((resolve) => window.setTimeout(resolve, 5));
  }
}
