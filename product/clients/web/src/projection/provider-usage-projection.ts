import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";

/** Strictly projects Java-owned Provider evidence without inferring missing facts. */
export function contextWindowModeFact(
  data: Readonly<Record<string, unknown>>,
): ProjectionSnapshot["usage"]["contextWindowMode"] {
  const value = stringFact(data, "contextWindowMode");
  if (value !== "UNKNOWN" && value !== "SHARED" && value !== "INDEPENDENT") {
    throw new Error("Provider context-window mode is invalid");
  }
  return value;
}

export function providerTerminationKindFact(
  data: Readonly<Record<string, unknown>>,
): ProjectionSnapshot["usage"]["latestCallTerminationKind"] {
  const value = stringFact(data, "terminationKind");
  if (
    value !== "COMPLETED" &&
    value !== "MODEL_KNOWN_FAILURE" &&
    value !== "MODEL_OUTCOME_UNKNOWN" &&
    value !== "NULL_RESPONSE" &&
    value !== "CALLER_CANCELLED" &&
    value !== "STAGE_CANCELLED" &&
    value !== "UNCLASSIFIED_FAILURE"
  ) {
    throw new Error("Provider termination kind is invalid");
  }
  return value;
}

export function promptCacheModeFact(
  data: Readonly<Record<string, unknown>>,
): ProjectionSnapshot["usage"]["promptCacheMode"] {
  const value = stringFact(data, "promptCacheMode");
  if (
    value !== "UNKNOWN" &&
    value !== "NONE" &&
    value !== "AUTOMATIC_PREFIX" &&
    value !== "EXPLICIT_BREAKPOINTS" &&
    value !== "KEYED_PREFIX"
  ) {
    throw new Error("Provider prompt-cache mode is invalid");
  }
  return value;
}

export function unsignedDecimalFact(
  data: Readonly<Record<string, unknown>>,
  name: string,
): string {
  const value = stringFact(data, name);
  if (!/^(?:0|[1-9]\d*)$/u.test(value)) {
    throw new Error(`${name} is not a canonical unsigned decimal`);
  }
  return value;
}

export function positiveSafeIntegerFact(
  data: Readonly<Record<string, unknown>>,
  name: string,
): number {
  const value = unsignedDecimalFact(data, name);
  const parsed = Number(value);
  if (!Number.isSafeInteger(parsed) || parsed < 1) {
    throw new Error(`${name} is not a positive safe integer`);
  }
  return parsed;
}

export function nonNegativeDecimalFact(
  data: Readonly<Record<string, unknown>>,
  name: string,
): string {
  const value = stringFact(data, name);
  if (!/^(?:0|[1-9]\d*)(?:\.\d+)?$/u.test(value)) {
    throw new Error(`${name} is not a canonical non-negative decimal`);
  }
  return value;
}

export function pricingRateBandFact(
  data: Readonly<Record<string, unknown>>,
): ProjectionSnapshot["usage"]["pricingRateBand"] {
  const candidate = data.pricingRateBand;
  if (candidate === undefined) return "";
  if (!["", "peak", "off_peak", "mixed"].includes(candidate as string)) {
    throw new Error("Provider pricing rate band is invalid");
  }
  return candidate as ProjectionSnapshot["usage"]["pricingRateBand"];
}

export function pricingRatedAtFact(
  data: Readonly<Record<string, unknown>>,
): string {
  const candidate = data.pricingRatedAt;
  if (candidate === undefined) return "";
  if (
    typeof candidate !== "string" ||
    candidate.length > 64 ||
    (candidate.length > 0 &&
      (!candidate.endsWith("Z") || Number.isNaN(Date.parse(candidate))))
  ) {
    throw new Error("Provider pricing occurrence time is invalid");
  }
  return candidate;
}

export function requestShapeReasonFacts(
  data: Readonly<Record<string, unknown>>,
): readonly string[] {
  const encoded = stringFact(data, "requestShapeChangeReasons");
  if (encoded.length === 0) return Object.freeze([]);
  const allowed = new Set([
    "system",
    "tools",
    "options",
    "output_schema",
    "history_rewrite",
  ]);
  const reasons = encoded.split(",");
  if (
    reasons.length > 8 ||
    reasons.some((reason) => !allowed.has(reason)) ||
    new Set(reasons).size !== reasons.length
  ) {
    throw new Error("Provider request-shape reasons are invalid");
  }
  return Object.freeze(reasons);
}

export function addDecimalLong(left: string, right: string): string {
  if (!/^\d+$/u.test(right)) return left;
  return (BigInt(left) + BigInt(right)).toString();
}

export function addNonNegativeDecimal(left: string, right: string): string {
  const pattern = /^(?:0|[1-9]\d*)(?:\.\d+)?$/u;
  if (!pattern.test(left) || !pattern.test(right)) return left;
  const [leftWhole = "0", leftFraction = ""] = left.split(".");
  const [rightWhole = "0", rightFraction = ""] = right.split(".");
  const scale = Math.max(leftFraction.length, rightFraction.length);
  const leftUnits = BigInt(leftWhole + leftFraction.padEnd(scale, "0"));
  const rightUnits = BigInt(rightWhole + rightFraction.padEnd(scale, "0"));
  const units = (leftUnits + rightUnits).toString().padStart(scale + 1, "0");
  if (scale === 0) return units;
  const whole = units.slice(0, -scale);
  const fraction = units.slice(-scale).replace(/0+$/u, "");
  return fraction.length === 0 ? whole : `${whole}.${fraction}`;
}

export function recordP95(
  target: Map<string, number[]>,
  runId: string,
  observed: number,
): number {
  const values = target.get(runId) ?? [];
  values.push(observed);
  target.set(runId, values);
  const ordered = [...values].sort((left, right) => left - right);
  return ordered[Math.max(0, Math.ceil(ordered.length * 0.95) - 1)] ?? observed;
}

function stringFact(
  value: Readonly<Record<string, unknown>>,
  key: string,
): string {
  const fact = value[key];
  if (typeof fact !== "string") throw new Error(`${key} is missing`);
  return fact;
}
