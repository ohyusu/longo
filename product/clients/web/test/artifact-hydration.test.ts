import type {
  ArtifactPageResult,
  ArtifactReadParams,
} from "@ohyusu/longo-app-client/client";
import { describe, expect, test } from "vitest";
import {
  type ArtifactReader,
  readVerifiedTextArtifact,
} from "@/app/bootstrap/artifact-hydration";

const PATCH = "--- a/Main.java\n+++ b/Main.java\n@@ -1 +1 @@\n-return 1;\n+return 2;\n";
const PATCH_DIGEST = "d93b0b6c1024e7aef228a8bba1506f6dc7566b4507082926001e7fa2bc429795";

describe("authoritative artifact hydration", () => {
  test("reassembles bounded pages only after exact identity and digest verification", async () => {
    const reader = pagesFor(new TextEncoder().encode(PATCH), PATCH_DIGEST, 7);

    await expect(readVerifiedTextArtifact(
      reader,
      "artifact://run_1/diff.patch",
      PATCH_DIGEST,
      new TextEncoder().encode(PATCH).length,
      7,
    )).resolves.toBe(PATCH);
  });

  test("rejects identity drift, digest mismatch, and invalid UTF-8", async () => {
    const bytes = new TextEncoder().encode(PATCH);
    const drifting = pagesFor(bytes, PATCH_DIGEST, bytes.length, {
      uri: "artifact://other/diff.patch",
    });
    await expect(readVerifiedTextArtifact(
      drifting,
      "artifact://run_1/diff.patch",
      PATCH_DIGEST,
      bytes.length,
      bytes.length,
    )).rejects.toThrow("identity changed");

    const corrupted = bytes.slice();
    corrupted[0] = 0x2b;
    await expect(readVerifiedTextArtifact(
      pagesFor(corrupted, PATCH_DIGEST, corrupted.length),
      "artifact://run_1/diff.patch",
      PATCH_DIGEST,
      corrupted.length,
      corrupted.length,
    )).rejects.toThrow("SHA-256");

    const invalidUtf8 = new Uint8Array([0xc3, 0x28]);
    const invalidDigest = await digestHex(invalidUtf8);
    await expect(readVerifiedTextArtifact(
      pagesFor(invalidUtf8, invalidDigest, invalidUtf8.length),
      "artifact://run_1/diff.patch",
      invalidDigest,
      invalidUtf8.length,
      invalidUtf8.length,
    )).rejects.toThrow();
  });
});

function pagesFor(
  bytes: Uint8Array,
  digest: string,
  pageBytes: number,
  override: Partial<ArtifactPageResult> = {},
): ArtifactReader {
  return {
    async readArtifact(params: ArtifactReadParams): Promise<ArtifactPageResult> {
      const end = Math.min(params.offset + pageBytes, bytes.length);
      const page = bytes.slice(params.offset, end);
      return {
        uri: params.uri,
        digest,
        totalBytes: bytes.length,
        offset: params.offset,
        encoding: "base64",
        data: bytesToBase64(page),
        endOfArtifact: end === bytes.length,
        ...override,
      };
    },
  };
}

function bytesToBase64(bytes: Uint8Array): string {
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary);
}

async function digestHex(bytes: Uint8Array): Promise<string> {
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", bytes.slice().buffer));
  return Array.from(digest, (byte) => byte.toString(16).padStart(2, "0")).join("");
}
