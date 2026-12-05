import { describe, expect, test } from "bun:test";
import type { ArtifactPageResult } from "@ohyusu/longo-app-client";
import type { TerminalArtifactEvidence } from "@ohyusu/longo-app-client/delivery-evidence";
import {
  INITIAL_ARTIFACT_DECODE_STATE,
  projectArtifactPage,
} from "../src/artifact-viewer.js";

describe("Runtime artifact evidence viewer", () => {
  test("preserves a UTF-8 code point split across immutable pages", () => {
    const bytes = Buffer.from("start € end\n", "utf8");
    const firstBytes = bytes.subarray(0, 7);
    const first = projectArtifactPage(
      artifact(bytes.length),
      page(firstBytes, 0, bytes.length, false),
      0,
      INITIAL_ARTIFACT_DECODE_STATE,
    );

    expect(first.page.format).toBe("UTF8");
    expect(first.page.content).toBe("start ");
    expect(first.page.pendingUtf8Bytes).toBe(1);
    expect(first.page.displayEndOffset).toBe(6);

    const secondBytes = bytes.subarray(7);
    const second = projectArtifactPage(
      artifact(bytes.length),
      page(secondBytes, 7, bytes.length, true),
      7,
      first.state,
    );
    expect(second.page.format).toBe("UTF8");
    expect(second.page.content).toBe("€ end\n");
    expect(second.page.displayStartOffset).toBe(6);
    expect(second.page.displayEndOffset).toBe(bytes.length);
    expect(second.page.pendingUtf8Bytes).toBe(0);
  });

  test("escapes terminal controls and renders invalid UTF-8 as exact hex", () => {
    const controlled = Buffer.from("safe\u001b[31m\u202E", "utf8");
    const text = projectArtifactPage(
      artifact(controlled.length),
      page(controlled, 0, controlled.length, true),
      0,
      INITIAL_ARTIFACT_DECODE_STATE,
    );
    expect(text.page.content).toBe("safe\\u{1B}[31m\\u{202E}");

    const binary = Uint8Array.from([0x41, 0xFF, 0x00]);
    const hex = projectArtifactPage(
      artifact(binary.length),
      page(binary, 0, binary.length, true),
      0,
      INITIAL_ARTIFACT_DECODE_STATE,
    );
    expect(hex.page.format).toBe("HEX");
    expect(hex.page.content).toContain("00000000  41 ff 00");
    expect(hex.page.content).toContain("|A..|");
    expect(hex.state.binary).toBeTrue();
  });

  test("rejects pages that disagree with advertised digest, size or offset", () => {
    const bytes = Buffer.from("evidence", "utf8");
    expect(() => projectArtifactPage(
      artifact(bytes.length),
      { ...page(bytes, 0, bytes.length, true), digest: "e".repeat(64) },
      0,
      INITIAL_ARTIFACT_DECODE_STATE,
    )).toThrow("disagrees");
    expect(() => projectArtifactPage(
      artifact(bytes.length),
      page(bytes, 0, bytes.length, true),
      1,
      INITIAL_ARTIFACT_DECODE_STATE,
    )).toThrow("disagrees");
  });
});

function artifact(sizeBytes: number): TerminalArtifactEvidence {
  return {
    uri: "artifact://0123456789abcdef0123456789abcdef",
    stream: "stdout",
    toolCallId: "command-1",
    digest: "d".repeat(64),
    sizeBytes,
    truncated: false,
  };
}

function page(
  bytes: Uint8Array,
  offset: number,
  totalBytes: number,
  endOfArtifact: boolean,
): ArtifactPageResult {
  return {
    uri: "artifact://0123456789abcdef0123456789abcdef",
    digest: "d".repeat(64),
    totalBytes,
    offset,
    encoding: "base64",
    data: Buffer.from(bytes).toString("base64"),
    endOfArtifact,
  };
}
