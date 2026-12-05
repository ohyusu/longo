import { describe, expect, test } from "bun:test";
import {
  boundComposerText,
  normalizeComposerSubmission,
  prepareComposerPaste,
  prepareComposerPasteBytes,
  sanitizeComposerPaste,
  singleLineComposerCommand,
} from "../src/composer.js";

describe("bounded multiline composer", () => {
  test("preserves lines, indentation and tabs while removing terminal controls", () => {
    expect(sanitizeComposerPaste(
      "first\r\n\tsecond\u0000\u001b[31m red\u001b[0m\rthird\u0085",
    )).toBe("first\n\tsecond red\nthird");
    expect(sanitizeComposerPaste(
      "tmux-a\u001b[106;5utmux-b\u001b[27;5;106~tmux-c",
    )).toBe("tmux-a\ntmux-b\ntmux-c");
    expect(sanitizeComposerPaste("Cafe\u0301")).toBe("Café");
  });

  test("bounds paste against retained text and an active selection", () => {
    expect(prepareComposerPaste("0123456789", { start: 2, end: 8 }, "abcdef", 10))
      .toEqual({ text: "abcdef", truncated: false });
    expect(prepareComposerPaste("0123456789", null, "x", 10))
      .toEqual({ text: "", truncated: true });
    expect(prepareComposerPasteBytes(
      "",
      null,
      new TextEncoder().encode("first\r\nsecond"),
      "text",
      20,
    )).toEqual({ accepted: true, text: "first\nsecond", truncated: false });
    expect(prepareComposerPasteBytes("", null, new Uint8Array([0x00]), "binary"))
      .toEqual({
        accepted: false,
        reason: "Binary paste rejected; paste UTF-8 text or a file path instead",
      });
    expect(prepareComposerPasteBytes("", null, new Uint8Array([0xC3, 0x28]), undefined))
      .toEqual({
        accepted: false,
        reason: "Paste rejected because it is not valid UTF-8 text",
      });
  });

  test("never leaves a split UTF-16 surrogate at a truncation boundary", () => {
    expect(boundComposerText("abc😀tail", 4))
      .toEqual({ text: "abc", truncated: true });
    expect(boundComposerText("abc😀tail", 5))
      .toEqual({ text: "abc😀", truncated: true });
  });

  test("preserves submitted whitespace and never executes multiline slash text", () => {
    expect(normalizeComposerSubmission("  inspect this\r\n    exactly  "))
      .toBe("  inspect this\n    exactly  ");
    expect(normalizeComposerSubmission(" \n\t ")).toBeUndefined();
    expect(singleLineComposerCommand("  /fork --at 4  ")).toBe("/fork --at 4");
    expect(singleLineComposerCommand("/fork\nthen explain it")).toBeUndefined();
  });
});
