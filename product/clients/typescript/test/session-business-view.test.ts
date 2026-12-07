import { createHash } from "node:crypto";
import { expect, test } from "bun:test";
import { validateSessionResult } from "../src/session-protocol-validation.js";

const target = { scope: "scope", sessionId: "session", turnId: "turn", interactionId: "interaction" };
const view = {
  schema: "cfa.prepared-business-view/1", kind: "BUSINESS_QUERYABLE_WRITE",
  interactionRef: { turnRef: { sessionRef: { scope: target.scope, sessionId: target.sessionId }, turnId: target.turnId }, interactionId: target.interactionId },
  interactionRevision: "7", preparedCallRef: `sha256:${"a".repeat(64)}`,
  releaseRef: `sha256:${"b".repeat(64)}`, toolBindingId: "adjust-order",
  implementationArtifactRef: `sha256:${"c".repeat(64)}`, implementationEntrypoint: "example.OrderAdjustment", implementationAbi: "business-write-v1",
  target: { authorityId: "authority", tenantId: "tenant", applicationId: "orders", accountId: "account",
    namespace: "production", kind: "order", resourceId: "order-42" },
  businessScope: "order-adjustments", businessKey: " order 42 ",
  intentDigest: `sha256:${"d".repeat(64)}`, finalInput: ' { "amount" : "10.00", "note":"原输入 <img src=x onerror=alert(1)>" }\n',
  effectKind: "WRITE", recoveryKind: "QUERY_ORIGINAL_PERMANENT_RECEIPT",
  callExpiresAt: "2099-11-18T02:00:00.123456Z", approvalDeadline: "2099-11-18T01:00:00.123456Z",
};
function canonical(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(canonical).join(",")}]`;
  if (value !== null && typeof value === "object") return `{${Object.entries(value).sort(([a], [b]) => a < b ? -1 : a > b ? 1 : 0)
    .map(([key, item]) => `${JSON.stringify(key)}:${canonical(item)}`).join(",")}}`;
  return JSON.stringify(value);
}
function request(value: unknown = view) {
  return { ...target, expectedRevision: view.interactionRevision, preparedCallRef: view.preparedCallRef,
    preparedCallViewRef: `sha256:${createHash("sha256").update(canonical(value)).digest("hex")}` };
}

test("business public material binds its exact final input, key, complete target and original private prepared reference", () => {
  const response = { declaration: view };
  expect(validateSessionResult("interaction/preparedView", request(), response)).toBe(response);
  expect(response.declaration.finalInput).toBe(view.finalInput);
  expect(response.declaration.businessKey).toBe(" order 42 ");
  expect(request().preparedCallViewRef).not.toBe(request().preparedCallRef);
  for (const changed of [
    { ...view, finalInput: JSON.stringify(JSON.parse(view.finalInput)) }, { ...view, businessKey: view.businessKey.trim() },
    { ...view, target: { ...view.target, accountId: "another-account" } },
  ]) expect(() => validateSessionResult("interaction/preparedView", request(), { declaration: changed })).toThrow();
  for (const changed of [{ ...request(), sessionId: "another-session" }, { ...request(), turnId: "another-turn" },
    { ...request(), interactionId: "another-interaction" }, { ...request(), expectedRevision: "8" },
    { ...request(), preparedCallRef: request().preparedCallViewRef }]) {
    expect(() => validateSessionResult("interaction/preparedView", changed, response)).toThrow();
  }
});

test("even a matching view digest cannot excuse malformed business disclosure or unsafe recovery declarations", () => {
  for (const changed of [
    { ...view, effectKind: "READ" }, { ...view, recoveryKind: "RETRY_WITH_NEW_KEY" },
    { ...view, privateMaterial: "must-not-be-disclosed" }, { ...view, target: { ...view.target, tenantId: "" } },
    { ...view, businessKey: "😀".repeat(129) }, { ...view, businessScope: "\u0000invalid" },
    { ...view, finalInput: "中".repeat(10923) }, { ...view, finalInput: "\ud800" },
    { ...view, approvalDeadline: "2099-11-18T02:00:00.123457Z" },
    { ...view, callExpiresAt: "2099-11-18T02:00:00.123456789Z" },
  ]) expect(() => validateSessionResult("interaction/preparedView", request(changed), { declaration: changed })).toThrow();
});

test("business view preserves microsecond precision including trailing zero fractional digits", () => {
  for (const suffix of ["Z", ".1Z", ".123456Z", ".1234560Z", ".12345600Z", ".123456000Z"]) {
    const changed = { ...view, callExpiresAt: "2099-11-18T02:00:00" + suffix };
    const result = { declaration: changed };
    expect(validateSessionResult("interaction/preparedView", request(changed), result)).toBe(result);
  }
  for (const suffix of [".1234561Z", ".12345601Z", ".123456001Z", "." + "0".repeat(100_000) + "1Z"]) {
    const changed = { ...view, callExpiresAt: "2099-11-18T02:00:00" + suffix };
    expect(() => validateSessionResult("interaction/preparedView", request(changed), { declaration: changed })).toThrow();
  }
});
