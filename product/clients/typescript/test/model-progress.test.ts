import { describe, expect, test } from "bun:test";
import type { LongoAppClient } from "../src/client.js";
import { LongoSessionClient, readSessionModelProgressPreview } from "../src/session-client.js";
import { validateSessionResult } from "../src/session-protocol-validation.js";
import type { SessionReadResult } from "../../protocol/generated/app-protocol.js";

const target = { scope: "scope-a", sessionId: "session-a", turnId: "turn-a" };
const turnRef = { sessionRef: { scope: target.scope, sessionId: target.sessionId }, turnId: target.turnId };
const preview = { observationId: "observation-a", throughSequence: "9007199254740993", text: "partial",
  truncated: false, observationClosed: false };
function result(value = preview): SessionReadResult { return { declaration: { apiVersion: "1", turnRef, preview: value } }; }
function validate(value: unknown) { return validateSessionResult("turn/modelProgress", target, value); }

describe("transient model progress", () => {
  test("retains decimal sequence precision and a closed observation never becomes a task result", () => {
    const observed = readSessionModelProgressPreview(target, result({ ...preview, observationClosed: true }));
    expect(observed).toEqual({ ...preview, observationClosed: true });
    expect(observed).not.toHaveProperty("status");
    expect(observed).not.toHaveProperty("readCut");
    expect(observed).not.toHaveProperty("result");
  });

  test("absence is omitted and clears the caller's prior preview; explicit null is invalid", () => {
    expect(readSessionModelProgressPreview(target, { declaration: { apiVersion: "1", turnRef } })).toBeUndefined();
    expect(() => validate({ declaration: { apiVersion: "1", turnRef, preview: null } })).toThrow();
    expect(() => validate({ declaration: { apiVersion: "1", turnRef, preview: undefined } })).toThrow();
  });

  test("associates the original scope, session and turn independently", () => {
    for (const wrongRef of [
      { ...turnRef, sessionRef: { ...turnRef.sessionRef, scope: "another-scope" } },
      { ...turnRef, sessionRef: { ...turnRef.sessionRef, sessionId: "another-session" } },
      { ...turnRef, turnId: "another-turn" },
    ]) expect(() => validate({ declaration: { apiVersion: "1", turnRef: wrongRef, preview } })).toThrow();
  });

  test("does not accept completion, durable cursors, tool arguments or provider payload as preview authority", () => {
    for (const extra of [{ status: "SUCCEEDED" }, { cursor: "8" }, { toolArguments: { secret: "value" } }, { providerEvent: {} }]) {
      expect(() => validate({ declaration: { apiVersion: "1", turnRef, preview: { ...preview, ...extra } } })).toThrow();
      expect(() => validate({ declaration: { apiVersion: "1", turnRef, preview, ...extra } })).toThrow();
    }
  });

  test("accepts exactly 65536 UTF-16 characters and rejects larger previews", () => {
    expect(readSessionModelProgressPreview(target, result({ ...preview, text: "😀".repeat(32_768), truncated: true }))?.text.length).toBe(65_536);
    expect(() => validate(result({ ...preview, text: "😀".repeat(32_768) + "x" }))).toThrow();
  });

  test("requires canonical bounded integer sequence strings without numeric coercion", () => {
    for (const throughSequence of [-1, 1, "-1", "01", "1.0", "1e3", "", "9223372036854775808"]) {
      expect(() => validate({ declaration: { apiVersion: "1", turnRef, preview: { ...preview, throughSequence } } })).toThrow();
    }
    expect(readSessionModelProgressPreview(target, result({ ...preview, throughSequence: "0" }))?.throughSequence).toBe("0");
  });

  test("requires both boolean flags and a bounded opaque observation identity", () => {
    for (const invalid of [{ truncated: "false" }, { observationClosed: 1 }, { observationId: "" }, { observationId: "../private" }]) {
      expect(() => validate({ declaration: { apiVersion: "1", turnRef, preview: { ...preview, ...invalid } } })).toThrow();
    }
    const { text: _text, ...missingText } = preview;
    expect(() => validate({ declaration: { apiVersion: "1", turnRef, preview: missingText } })).toThrow();
  });

  test("a new observation and cumulative prefix are returned intact for replacement, without concatenation", () => {
    const first = readSessionModelProgressPreview(target, result());
    const next = readSessionModelProgressPreview(target, result({ ...preview, text: "partial text", throughSequence: "9007199254740994" }));
    const replacement = readSessionModelProgressPreview(target, result({ ...preview, observationId: "observation-b", throughSequence: "0", text: "next call" }));
    expect(first?.text).toBe("partial");
    expect(next?.text).toBe("partial text");
    expect(replacement?.text).toBe("next call");
  });

  test("facade uses only the original read method and caller's original target", async () => {
    const calls: unknown[] = [];
    const connection = { request: async (method: string, params: unknown) => { calls.push({ method, params }); return result(); } };
    const client = new LongoSessionClient(connection as unknown as LongoAppClient);
    expect(readSessionModelProgressPreview(target, await client.modelProgress(target))).toEqual(preview);
    expect(calls).toEqual([{ method: "turn/modelProgress", params: target }]);
  });
});
