import type { ArtifactPageResult } from "../../protocol/generated/app-protocol.js";
import type { TerminalArtifactEvidence } from "./delivery-evidence.js";

export type TerminalArtifactFormat = "UTF8" | "HEX";

export interface ArtifactDecodeState {
  readonly carry: readonly number[];
  readonly binary: boolean;
}

/** UI byte window, independent of the transport's negotiated response-page cap. */
export interface ArtifactPageReadOptions {
  readonly pageBytes: number;
  readonly seek: boolean;
}

export interface TerminalArtifactPageView {
  readonly fetchedOffset: number;
  readonly fetchedEndOffset: number;
  readonly displayStartOffset: number;
  readonly displayEndOffset: number;
  readonly pendingUtf8Bytes: number;
  readonly format: TerminalArtifactFormat;
  readonly content: string;
  readonly endOfArtifact: boolean;
}

export interface ProjectedArtifactPage {
  readonly page: TerminalArtifactPageView;
  readonly state: ArtifactDecodeState;
}

export interface TerminalArtifactViewer {
  readonly artifactIndex: number;
  readonly artifact: TerminalArtifactEvidence;
  readonly pages: readonly TerminalArtifactPageView[];
  readonly selectedPage: number;
}

export const INITIAL_ARTIFACT_DECODE_STATE: ArtifactDecodeState = Object.freeze({
  carry: Object.freeze([]),
  binary: false,
});

/**
 * Cross-checks one App Protocol page against the terminal event and renders
 * bytes without allowing command output to inject terminal controls. UTF-8
 * code points split across page boundaries are retained for the next page;
 * genuinely invalid UTF-8 switches the remaining viewer to an exact hex view.
 */
export function projectArtifactPage(
  artifact: TerminalArtifactEvidence,
  result: ArtifactPageResult,
  expectedOffset: number,
  state: ArtifactDecodeState,
): ProjectedArtifactPage {
  const bytes = validatedArtifactPageBytes(artifact, result, expectedOffset);
  const fetchedEndOffset = result.offset + bytes.length;
  return projectArtifactBytes(bytes, result, fetchedEndOffset, state);
}

export function validatedArtifactPageBytes(
  artifact: TerminalArtifactEvidence,
  result: ArtifactPageResult,
  expectedOffset: number,
): Uint8Array {
  if (result.uri !== artifact.uri
    || result.digest !== artifact.digest
    || result.totalBytes !== artifact.sizeBytes
    || result.offset !== expectedOffset
    || result.encoding !== "base64") {
    throw new Error("Artifact page disagrees with the terminal evidence");
  }
  const bytes = decodeBase64(result.data);
  const fetchedEndOffset = result.offset + bytes.length;
  if (fetchedEndOffset > result.totalBytes
    || (bytes.length === 0 && !result.endOfArtifact)
    || result.endOfArtifact !== (fetchedEndOffset === result.totalBytes)) {
    throw new Error("Artifact page range is inconsistent");
  }
  return bytes;
}

/** Reconstruct only an incomplete UTF-8 suffix; complete characters are not carried twice. */
export function artifactUtf8Boundary(previousBytes: Uint8Array): readonly number[] {
  for (let length = 1; length <= Math.min(3, previousBytes.length); length++) {
    const suffix = previousBytes.subarray(previousBytes.length - length);
    if (isIncompleteUtf8Prefix(suffix)) return Object.freeze([...suffix]);
  }
  return Object.freeze([]);
}

function projectArtifactBytes(
  bytes: Uint8Array,
  result: ArtifactPageResult,
  fetchedEndOffset: number,
  state: ArtifactDecodeState,
): ProjectedArtifactPage {

  const carry = Uint8Array.from(state.carry);
  const combined = concatenate(carry, bytes);
  const displayStartOffset = result.offset - carry.length;
  if (displayStartOffset < 0) {
    throw new Error("Artifact UTF-8 boundary state is inconsistent");
  }

  if (state.binary) {
    return projectedHex(
      combined,
      result,
      fetchedEndOffset,
      displayStartOffset,
    );
  }

  const decoded = decodeUtf8Prefix(combined, result.endOfArtifact, displayStartOffset === 0);
  if (decoded === undefined) {
    return projectedHex(
      combined,
      result,
      fetchedEndOffset,
      displayStartOffset,
    );
  }
  const displayEndOffset = displayStartOffset + decoded.bytes;
  const nextCarry = Object.freeze([
    ...combined.subarray(decoded.bytes),
  ]);
  return Object.freeze({
    page: Object.freeze({
      fetchedOffset: result.offset,
      fetchedEndOffset,
      displayStartOffset,
      displayEndOffset,
      pendingUtf8Bytes: nextCarry.length,
      format: "UTF8",
      content: escapeTerminalText(decoded.text),
      endOfArtifact: result.endOfArtifact,
    }),
    state: Object.freeze({
      carry: nextCarry,
      binary: false,
    }),
  });
}

function projectedHex(
  bytes: Uint8Array,
  result: ArtifactPageResult,
  fetchedEndOffset: number,
  displayStartOffset: number,
): ProjectedArtifactPage {
  return Object.freeze({
    page: Object.freeze({
      fetchedOffset: result.offset,
      fetchedEndOffset,
      displayStartOffset,
      displayEndOffset: displayStartOffset + bytes.length,
      pendingUtf8Bytes: 0,
      format: "HEX",
      content: hexadecimal(bytes, displayStartOffset),
      endOfArtifact: result.endOfArtifact,
    }),
    state: Object.freeze({
      carry: Object.freeze([]),
      binary: true,
    }),
  });
}

function decodeUtf8Prefix(
  bytes: Uint8Array,
  endOfArtifact: boolean,
  startsArtifact: boolean,
): { readonly bytes: number; readonly text: string } | undefined {
  const maximumCarry = endOfArtifact ? 0 : Math.min(3, bytes.length);
  for (let carryLength = 0; carryLength <= maximumCarry; carryLength++) {
    const prefixLength = bytes.length - carryLength;
    const suffix = bytes.subarray(prefixLength);
    if (carryLength > 0 && !isIncompleteUtf8Prefix(suffix)) continue;
    try {
      // A decoder is created per page. Only artifact byte zero may contain
      // an encoding signature; an interior BOM is content, not a new header.
      const text = new TextDecoder("utf-8", { fatal: true, ignoreBOM: !startsArtifact }).decode(
        bytes.subarray(0, prefixLength),
      );
      return Object.freeze({ bytes: prefixLength, text });
    } catch {
      // Try retaining one more trailing byte. Invalid bytes in the body never
      // become a boundary carry because the prefix must still decode exactly.
    }
  }
  return undefined;
}

function isIncompleteUtf8Prefix(value: Uint8Array): boolean {
  if (value.length === 0) return false;
  const first = value[0]!;
  let expected: number;
  if (first >= 0xC2 && first <= 0xDF) expected = 2;
  else if (first >= 0xE0 && first <= 0xEF) expected = 3;
  else if (first >= 0xF0 && first <= 0xF4) expected = 4;
  else return false;
  if (value.length >= expected) return false;
  for (let index = 1; index < value.length; index++) {
    const byte = value[index]!;
    if (byte < 0x80 || byte > 0xBF) return false;
    if (index === 1
      && ((first === 0xE0 && byte < 0xA0)
        || (first === 0xED && byte > 0x9F)
        || (first === 0xF0 && byte < 0x90)
        || (first === 0xF4 && byte > 0x8F))) return false;
  }
  return true;
}

function escapeTerminalText(value: string): string {
  let result = "";
  for (const character of value) {
    if (character === "\n" || character === "\t") {
      result += character;
    } else if (/[\p{Cc}\p{Cf}]/u.test(character)) {
      result += `\\u{${character.codePointAt(0)!.toString(16).toUpperCase()}}`;
    } else {
      result += character;
    }
  }
  return result;
}

function hexadecimal(bytes: Uint8Array, offset: number): string {
  const lines: string[] = [];
  for (let index = 0; index < bytes.length; index += 16) {
    const row = bytes.subarray(index, index + 16);
    const hex = [...row]
      .map((byte) => byte.toString(16).padStart(2, "0"))
      .join(" ")
      .padEnd(47, " ");
    const ascii = [...row]
      .map((byte) => byte >= 0x20 && byte <= 0x7E
        ? String.fromCharCode(byte)
        : ".")
      .join("");
    lines.push(
      `${(offset + index).toString(16).padStart(8, "0")}  ${hex}  |${ascii}|`,
    );
  }
  return lines.join("\n");
}

function decodeBase64(value: string): Uint8Array {
  if (value.length % 4 !== 0
    || !/^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/u
      .test(value)) {
    throw new Error("Artifact page is not canonical base64");
  }
  let binary: string;
  try {
    binary = atob(value);
  } catch (cause) {
    throw new Error("Artifact page is not canonical base64", { cause });
  }
  const decoded = new Uint8Array(binary.length);
  for (let index = 0; index < binary.length; index++) {
    decoded[index] = binary.charCodeAt(index);
  }
  let canonical = "";
  for (const byte of decoded) canonical += String.fromCharCode(byte);
  if (btoa(canonical) !== value) {
    throw new Error("Artifact page is not canonical base64");
  }
  return decoded;
}

function concatenate(first: Uint8Array, second: Uint8Array): Uint8Array {
  const result = new Uint8Array(first.length + second.length);
  result.set(first, 0);
  result.set(second, first.length);
  return result;
}
