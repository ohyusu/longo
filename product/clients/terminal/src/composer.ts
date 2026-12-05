import { stripAnsiSequences } from "@opentui/core";

/** Matches the App Protocol content ceiling for run and control text. */
export const MAX_COMPOSER_CHARACTERS = 262_144;

export interface ComposerSelection {
  readonly start: number;
  readonly end: number;
}

export interface PreparedComposerPaste {
  readonly text: string;
  readonly truncated: boolean;
}

export type PreparedComposerPasteBytes = PreparedComposerPaste & {
  readonly accepted: true;
} | {
  readonly accepted: false;
  readonly reason: string;
};

/**
 * Preserve user-authored lines and indentation while removing terminal control
 * sequences that must never become invisible prompt instructions.
 */
export function sanitizeComposerPaste(value: string): string {
  return stripAnsiSequences(decodeReencodedPasteControls(value))
    .replace(/\r\n?/gu, "\n")
    .normalize("NFC")
    .replace(/[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F-\u009F]/gu, "");
}

export function boundComposerText(
  value: string,
  maximum = MAX_COMPOSER_CHARACTERS,
): PreparedComposerPaste {
  if (!Number.isSafeInteger(maximum) || maximum < 0) {
    throw new Error("Composer maximum must be a non-negative safe integer");
  }
  if (value.length <= maximum) {
    return Object.freeze({ text: value, truncated: false });
  }
  let text = value.slice(0, maximum);
  if (text.length > 0) {
    const finalCodeUnit = text.charCodeAt(text.length - 1);
    if (finalCodeUnit >= 0xD800 && finalCodeUnit <= 0xDBFF) {
      text = text.slice(0, -1);
    }
  }
  return Object.freeze({ text, truncated: true });
}

export function prepareComposerPaste(
  current: string,
  selection: ComposerSelection | null,
  pasted: string,
  maximum = MAX_COMPOSER_CHARACTERS,
): PreparedComposerPaste {
  const selectedCharacters = validSelectionLength(current, selection);
  const retainedCharacters = Math.max(0, current.length - selectedCharacters);
  const availableCharacters = Math.max(0, maximum - retainedCharacters);
  return boundComposerText(sanitizeComposerPaste(pasted), availableCharacters);
}

export function prepareComposerPasteBytes(
  current: string,
  selection: ComposerSelection | null,
  bytes: Uint8Array,
  kind: "text" | "binary" | "unknown" | undefined,
  maximum = MAX_COMPOSER_CHARACTERS,
): PreparedComposerPasteBytes {
  if (kind === "binary") {
    return Object.freeze({
      accepted: false,
      reason: "Binary paste rejected; paste UTF-8 text or a file path instead",
    });
  }
  let decoded: string;
  try {
    decoded = new TextDecoder("utf-8", { fatal: true }).decode(bytes);
  } catch {
    return Object.freeze({
      accepted: false,
      reason: "Paste rejected because it is not valid UTF-8 text",
    });
  }
  return Object.freeze({
    accepted: true,
    ...prepareComposerPaste(current, selection, decoded, maximum),
  });
}

export function normalizeComposerSubmission(value: string): string | undefined {
  const normalized = value.replace(/\r\n?/gu, "\n");
  return normalized.trim().length === 0 ? undefined : normalized;
}

export function singleLineComposerCommand(value: string): string | undefined {
  if (value.includes("\n") || value.includes("\r")) return undefined;
  const command = value.trim();
  return command.startsWith("/") ? command : undefined;
}

function validSelectionLength(
  current: string,
  selection: ComposerSelection | null,
): number {
  if (selection === null
    || !Number.isSafeInteger(selection.start)
    || !Number.isSafeInteger(selection.end)) return 0;
  const start = Math.min(selection.start, selection.end);
  const end = Math.max(selection.start, selection.end);
  if (start < 0 || end > current.length) return 0;
  return end - start;
}

function decodeReencodedPasteControls(value: string): string {
  return value
    .replace(/\u001B\[(\d+);5u/gu, decodeCtrlLetter)
    .replace(/\u001B\[27;5;(\d+)~/gu, decodeCtrlLetter);
}

function decodeCtrlLetter(match: string, code: string): string {
  const codePoint = Number(code);
  if (codePoint >= 97 && codePoint <= 122) {
    return String.fromCharCode(codePoint - 96);
  }
  if (codePoint >= 65 && codePoint <= 90) {
    return String.fromCharCode(codePoint - 64);
  }
  return match;
}
