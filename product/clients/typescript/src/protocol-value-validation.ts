import { AppProtocolViolation } from "./errors.js";

/** Bounded wire-value checks shared by first-party protocol domain validators. */

/** Validates text already normalized by the Java wire/domain value boundary. */
export function isCanonicalText(value: unknown, maximum: number): value is string {
  return isBoundedContent(value, maximum)
    && value.length > 0
    && !/^[\u0000-\u0020]|[\u0000-\u0020]$/u.test(value);
}

/** Canonical human audit text, using the Java String.trim boundary and multiline display rules. */
export function isApprovalReason(value: unknown): value is string {
  return isCanonicalText(value, 1_024) && !containsUnsafeDisplayCharacters(value);
}

export function isBoundedTaskBriefText(
  value: unknown,
  maximum: number,
  optional: boolean,
): value is string {
  if (typeof value !== "string") return false;
  const exact = value.trim();
  if ((!optional && exact.length === 0) || exact.length > maximum) return false;
  for (const character of exact) {
    const code = character.codePointAt(0) ?? 0;
    if (code !== 0x0a && code !== 0x09
      && (code < 0x20 || code === 0x7f || code === 0x2028 || code === 0x2029)) {
      return false;
    }
  }
  return true;
}

export function isCanonicalUuid(value: unknown): value is string {
  return typeof value === "string"
    && /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/u.test(value);
}

export function isSha256(value: unknown): value is string {
  return typeof value === "string" && /^[a-f0-9]{64}$/u.test(value);
}

export function isOptionalSha256(value: unknown): value is string {
  return value === "" || isSha256(value);
}

export function isWorkspaceRelativePath(value: unknown): value is string {
  if (!isBoundedDisplayText(value, 4_096, false)
    || value.startsWith("/")
    || value.startsWith("\\")
    || /^[A-Za-z]:[\\/]/u.test(value)) return false;
  const parts = value.replaceAll("\\", "/").split("/");
  return parts.every((part) => part.length > 0 && part !== "." && part !== "..");
}

export function containsUnsafeDisplayCharacters(value: string): boolean {
  const visibleControls = value.replaceAll("\n", "").replaceAll("\t", "");
  if (/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u.test(visibleControls)) return true;
  for (let index = 0; index < value.length; index++) {
    const unit = value.charCodeAt(index);
    if (unit >= 0xD800 && unit <= 0xDBFF) {
      const next = value.charCodeAt(index + 1);
      if (!(next >= 0xDC00 && next <= 0xDFFF)) return true;
      index++;
    } else if (unit >= 0xDC00 && unit <= 0xDFFF) {
      return true;
    }
  }
  return false;
}

export function hasExactKeys(
  value: Readonly<Record<string, unknown>>,
  expected: readonly string[],
): boolean {
  const actual = Object.keys(value).sort();
  const wanted = [...expected].sort();
  return actual.length === wanted.length
    && actual.every((key, index) => key === wanted[index]);
}

export function isBoundedText(value: unknown, maximum: number): value is string {
  return typeof value === "string"
    && value.length > 0
    && value.length <= maximum
    && value === value.trim();
}

export function isBoundedContent(value: unknown, maximum: number): value is string {
  return typeof value === "string" && value.length <= maximum;
}

export function isBoundedDisplayText(
  value: unknown,
  maximum: number,
  optional: boolean,
): value is string {
  return typeof value === "string"
    && value.length <= maximum
    && (optional || value.length > 0)
    && value === value.trim()
    && !containsUnsafeDisplayCharacters(value)
    && !/[\n\t]/u.test(value);
}

export function isIntegerInRange(
  value: unknown,
  minimum: number,
  maximum: number,
): value is number {
  return Number.isSafeInteger(value)
    && (value as number) >= minimum
    && (value as number) <= maximum;
}

export function isIsoInstant(value: unknown): value is string {
  if (typeof value !== "string"
    || !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/.test(value)) return false;
  const milliseconds = Date.parse(value);
  return Number.isFinite(milliseconds)
    && new Date(milliseconds).toISOString().slice(0, 19) === value.slice(0, 19);
}

/** Compares validated UTC instants without losing their nanosecond precision. */
export function compareIsoInstants(left: string, right: string): number {
  const leftSeconds = left.slice(0, 19);
  const rightSeconds = right.slice(0, 19);
  if (leftSeconds !== rightSeconds) return leftSeconds < rightSeconds ? -1 : 1;
  const leftFraction = left.slice(20, -1).padEnd(9, "0");
  const rightFraction = right.slice(20, -1).padEnd(9, "0");
  return leftFraction < rightFraction ? -1 : leftFraction > rightFraction ? 1 : 0;
}

export function isSecureExternalUrl(value: unknown): value is string {
  if (!isBoundedDisplayText(value, 2_048, false)) return false;
  try {
    const parsed = new URL(value);
    return parsed.protocol === "https:"
      && parsed.hostname.length > 0
      && parsed.username === ""
      && parsed.password === ""
      && parsed.hash === "";
  } catch {
    return false;
  }
}

export function isRecord(value: unknown): value is Readonly<Record<string, unknown>> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

export function isNonEmptyString(value: unknown): value is string {
  return typeof value === "string" && value.length > 0;
}

export function violation(reasonCode: string, message: string): AppProtocolViolation {
  return new AppProtocolViolation(reasonCode, message);
}
