import { expect, test } from "bun:test";
import { INITIAL_ARTIFACT_DECODE_STATE, projectArtifactPage } from "../src/artifact-viewer.js";
import type { TerminalArtifactEvidence } from "../src/delivery-evidence.js";

test("artifact text is independent of page boundaries, including an interior UTF-8 BOM", () => {
  const bytes = new TextEncoder().encode("\uFEFFfirst 中文 \uFEFF and 😀 end\n");
  const artifact: TerminalArtifactEvidence = {
    uri: `artifact://${"a".repeat(32)}`, digest: "b".repeat(64),
    stream: "stdout", toolCallId: "command-1", sizeBytes: bytes.length, truncated: false,
  };
  // Byte zero may be an encoding signature, but the same code point inside
  // the output must stay visible as an escaped format control on every split.
  for (let pageBytes = 1; pageBytes <= bytes.length; pageBytes++) {
    let state = INITIAL_ARTIFACT_DECODE_STATE;
    let text = "";
    for (let offset = 0; offset < bytes.length; offset += pageBytes) {
      const end = Math.min(offset + pageBytes, bytes.length);
      const projected = projectArtifactPage(artifact, {
        uri: artifact.uri, digest: artifact.digest, totalBytes: bytes.length,
        offset, encoding: "base64", data: Buffer.from(bytes.subarray(offset, end)).toString("base64"),
        endOfArtifact: end === bytes.length,
      }, offset, state);
      expect(projected.page.format).toBe("UTF8");
      text += projected.page.content;
      state = projected.state;
    }
    expect(text).toBe("first 中文 \\u{FEFF} and 😀 end\n");
    expect(state.carry).toEqual([]);
  }
});
