import { Sha256Accumulator } from "./crypto.js";

const MAX_APPROVAL_ARGUMENT_CHARACTERS = 262_144;
const MAX_APPROVAL_ARGUMENT_BYTES = 524_288;

export interface ApprovalArgumentInspection {
  readonly displayText: string;
  readonly rawCharacters: number;
  readonly totalBytes: number;
  readonly sha256: string;
  readonly escapedCharacters: number;
}

/**
 * Verifies and projects the complete exact-call argument payload before a human
 * can approve it. JSON tools require one object; an explicitly selected
 * freeform tool may carry another grammar. Unsafe terminal scalars are rendered
 * as reversible escapes; the digest always covers original UTF-8 bytes, never
 * the display text.
 */
export function inspectApprovalArguments(
  argumentsJson: string,
  advertisedSha256: string,
  /** Only grammar-bound tools may opt out of the JSON-object check. */
  allowFreeform = false,
): ApprovalArgumentInspection {
  if (argumentsJson.length === 0
    || argumentsJson.length > MAX_APPROVAL_ARGUMENT_CHARACTERS) {
    throw new Error("Approval arguments exceed the client inspection bound");
  }
  if (!/^[a-f0-9]{64}$/u.test(advertisedSha256)) {
    throw new Error("Approval arguments have no valid SHA-256 evidence");
  }
  rejectLoneSurrogates(argumentsJson);
  const bytes = new TextEncoder().encode(argumentsJson);
  if (bytes.length > MAX_APPROVAL_ARGUMENT_BYTES) {
    throw new Error("Approval argument bytes exceed the client inspection bound");
  }
  const digest = new Sha256Accumulator();
  digest.updateBytes(bytes);
  const computed = digest.digestHex();
  if (computed !== advertisedSha256) {
    throw new Error("Approval arguments disagree with their SHA-256 evidence");
  }
  if (!allowFreeform) {
    let parsed: unknown;
    try {
      parsed = JSON.parse(argumentsJson);
    } catch {
      throw new Error("Approval arguments are not one complete JSON object");
    }
    if (typeof parsed !== "object" || parsed === null || Array.isArray(parsed)) {
      throw new Error("Approval arguments are not one complete JSON object");
    }
  }

  let displayText = "";
  let escapedCharacters = 0;
  for (const scalar of argumentsJson) {
    if (isUnsafeTerminalScalar(scalar)) {
      displayText += `\\u{${scalar.codePointAt(0)?.toString(16).toUpperCase()}}`;
      escapedCharacters++;
    } else {
      displayText += scalar;
    }
  }
  return Object.freeze({
    displayText,
    rawCharacters: argumentsJson.length,
    totalBytes: bytes.length,
    sha256: computed,
    escapedCharacters,
  });
}

function rejectLoneSurrogates(value: string): void {
  for (let index = 0; index < value.length; index++) {
    const unit = value.charCodeAt(index);
    if (unit >= 0xD800 && unit <= 0xDBFF) {
      const next = value.charCodeAt(index + 1);
      if (!(next >= 0xDC00 && next <= 0xDFFF)) {
        throw new Error("Approval arguments contain an unpaired Unicode surrogate");
      }
      index++;
    } else if (unit >= 0xDC00 && unit <= 0xDFFF) {
      throw new Error("Approval arguments contain an unpaired Unicode surrogate");
    }
  }
}

function isUnsafeTerminalScalar(value: string): boolean {
  if (value === "\n" || value === "\t") return false;
  return /[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u.test(value);
}
