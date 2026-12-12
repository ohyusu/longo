import { parseJsonFrame, sessionObject, sessionOpaque, sessionText, type SessionDeliveryCommitParams,
  type SessionTargetParams, type TurnTargetParams } from "@ohyusu/longo-app-client/client";

const deliveryFields = ["scope", "sessionId", "reviewRef", "operationId", "expectedHeadOid", "expectedTreeOid", "previewDigest", "message"] as const;
function closed(value: object, fields: readonly string[]): boolean {
  return Object.keys(value).sort().join(",") === [...fields].sort().join(",");
}
function bounded(text: string): void {
  if (new TextEncoder().encode(text).length > 4_194_304) throw new Error("Retained delivery size exceeded");
}

/** The same original delivery shape is used for local retention and explicit portable references. */
export function parseDeliveries(text: string): readonly SessionDeliveryCommitParams[] {
  bounded(text);
  const value = parseJsonFrame(new TextEncoder().encode(text));
  if (!Array.isArray(value) || value.length > 128) throw new Error("Invalid original delivery journal");
  const operations = new Set<string>(); const reviews = new Set<string>();
  return value.map(raw => {
    const p = sessionObject(raw);
    if (!closed(p, deliveryFields)
      || !/^sha256:[a-f0-9]{64}$/u.test(sessionText(p.reviewRef)) || !/^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/u.test(sessionText(p.operationId))
      || !/^(?:[a-f0-9]{40}|[a-f0-9]{64})$/u.test(sessionText(p.expectedHeadOid))
      || !/^(?:[a-f0-9]{40}|[a-f0-9]{64})$/u.test(sessionText(p.expectedTreeOid))
      || !/^[a-f0-9]{64}$/u.test(sessionText(p.previewDigest)) || sessionText(p.message).trim() !== p.message
      || sessionText(p.message).length === 0 || sessionText(p.message).length > 8192) throw new Error("Invalid original delivery journal");
    sessionOpaque(p.scope); sessionOpaque(p.sessionId);
    const review = JSON.stringify([p.scope, p.sessionId, p.reviewRef]);
    const operationId = sessionText(p.operationId);
    if (operations.has(operationId) || reviews.has(review)) throw new Error("Conflicting original delivery reference");
    operations.add(operationId); reviews.add(review);
    return Object.freeze(p) as unknown as SessionDeliveryCommitParams;
  });
}

export function taskReference(ref: SessionTargetParams | TurnTargetParams | undefined,
  deliveries: readonly SessionDeliveryCommitParams[]): string | undefined {
  return ref === undefined ? undefined : JSON.stringify({ version: 1, ref,
    deliveryIntents: deliveries.filter(p => p.scope === ref.scope && p.sessionId === ref.sessionId) });
}

export function parseTaskReference(text: string): {
  ref: SessionTargetParams | TurnTargetParams; deliveryIntents: readonly SessionDeliveryCommitParams[];
} {
  bounded(text);
  const value = sessionObject(parseJsonFrame(new TextEncoder().encode(text))); const r = sessionObject(value.ref);
  if (!closed(value, ["version", "ref", "deliveryIntents"]) || value.version !== 1
    || !closed(r, "turnId" in r ? ["scope", "sessionId", "turnId"] : ["scope", "sessionId"]))
    throw new Error("Invalid task reference");
  const ref = { scope: sessionOpaque(r.scope), sessionId: sessionOpaque(r.sessionId),
    ...("turnId" in r ? { turnId: sessionOpaque(r.turnId) } : {}) };
  const deliveryIntents = parseDeliveries(JSON.stringify(value.deliveryIntents));
  if (deliveryIntents.some(p => p.scope !== ref.scope || p.sessionId !== ref.sessionId))
    throw new Error("Delivery reference belongs to another Session");
  return { ref, deliveryIntents };
}

export function sameDelivery(left: SessionDeliveryCommitParams, right: SessionDeliveryCommitParams): boolean {
  return deliveryFields.every(key => left[key] === right[key]);
}

export function mergeDeliveries(retained: readonly SessionDeliveryCommitParams[], incoming: readonly SessionDeliveryCommitParams[]): readonly SessionDeliveryCommitParams[] {
  const merged = [...retained];
  for (const p of incoming) {
    const existing = merged.find(item => item.operationId === p.operationId
      || (item.scope === p.scope && item.sessionId === p.sessionId && item.reviewRef === p.reviewRef));
    if (existing === undefined) merged.push(p);
    else if (!sameDelivery(existing, p)) throw new Error("Conflicting original delivery reference");
  }
  parseDeliveries(JSON.stringify(merged));
  return Object.freeze(merged);
}
