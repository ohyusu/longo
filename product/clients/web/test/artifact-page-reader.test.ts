import { INITIAL_ARTIFACT_DECODE_STATE, type ProjectedArtifactPage } from "@ohyusu/longo-app-client/artifact-viewer";
import { encodeCanonicalBase64, type ArtifactReadParams } from "@ohyusu/longo-app-client/client";
import type { ArtifactRef } from "@ohyusu/longo-app-client/projection";
import { readArtifactWindow } from "@/app/bootstrap/artifact-page-reader";
import { expect, test, vi } from "vitest";

function source(bytes: Uint8Array, shortLimit = Infinity) {
  const artifact: ArtifactRef = { uri: `artifact://${"a".repeat(32)}`, digest: "b".repeat(64),
    bytes: bytes.length, stream: "stdout", toolCallId: "command-1", truncated: false,
    label: "Output", mediaType: "text/plain" };
  const client = { readArtifact: vi.fn(async ({ offset, maxBytes }: ArtifactReadParams) => {
    const end = Math.min(bytes.length, offset + maxBytes, offset + shortLimit);
    return { uri: artifact.uri, digest: artifact.digest!, totalBytes: bytes.length,
      offset, encoding: "base64" as const, data: encodeCanonicalBase64(bytes.subarray(offset, end)),
      endOfArtifact: end === bytes.length };
  }) };
  return { artifact, client };
}

test.each([false, true])("evicted pages seek identically to sequential decoding (binary=%s)", async (binary) => {
  const text = new TextEncoder().encode("\uFEFFa中文😀\uFEFFend中");
  const bytes = binary ? new Uint8Array([...text, 0xff, ...text]) : text;
  const { artifact, client } = source(bytes, 2);
  for (let width = 1; width <= bytes.length; width++) {
    const pages: ProjectedArtifactPage[] = [];
    let state = INITIAL_ARTIFACT_DECODE_STATE;
    for (let offset = 0; offset < bytes.length; offset += width) {
      const projected = await readArtifactWindow(client, 3, artifact, offset, state,
        { pageBytes: width, seek: false });
      pages.push(projected);
      state = projected.state;
    }
    for (let index = pages.length - 1; index >= 0; index--) {
      client.readArtifact.mockClear();
      const offset = index * width;
      const priorBinary = index > 0 && pages[index - 1]!.state.binary;
      const actual = await readArtifactWindow(client, 3, artifact, offset,
        { carry: [], binary: priorBinary }, { pageBytes: width, seek: true });
      expect(actual).toEqual(pages[index]);
      const requests = client.readArtifact.mock.calls.map(([request]) => request);
      expect(requests.every((request) => request.maxBytes <= 3)).toBe(true);
      expect(requests.every((request) => request.offset >= Math.max(0, offset - 3))).toBe(true);
      const prefixReads = requests.filter((request) => request.offset < offset);
      if (priorBinary) expect(prefixReads).toEqual([]);
    }
  }
});

test("fills a fixed window across short replies and a smaller negotiated cap", async () => {
  const { client, artifact } = source(new TextEncoder().encode("abcdefghij"), 2);
  const first = await readArtifactWindow(client, 3, artifact, 0, INITIAL_ARTIFACT_DECODE_STATE,
    { pageBytes: 8, seek: false });
  expect(first.page.content).toBe("abcdefgh");
  expect(first.page.fetchedEndOffset).toBe(8);
  expect(client.readArtifact.mock.calls.map(([request]) => request.offset)).toEqual([0, 2, 4, 6]);
  const last = await readArtifactWindow(client, 1, artifact, 8, first.state, { pageBytes: 8, seek: false });
  expect(last.page.content).toBe("ij");
  expect(last.page.endOfArtifact).toBe(true);
});

test("empty artifacts still validate one authoritative EOF response", async () => {
  const { client, artifact } = source(new Uint8Array());
  const result = await readArtifactWindow(client, 8, artifact, 0, INITIAL_ARTIFACT_DECODE_STATE);
  expect(result.page.content).toBe("");
  expect(result.page.endOfArtifact).toBe(true);
  expect(client.readArtifact).toHaveBeenCalledTimes(1);
});

test.each(["digest", "no-progress", "over-cap"])("rejects %s without looping or presenting bytes", async (fault) => {
  const { client, artifact } = source(new TextEncoder().encode("abcdefgh"));
  client.readArtifact.mockResolvedValue({ uri: artifact.uri,
    digest: fault === "digest" ? "c".repeat(64) : artifact.digest!, totalBytes: 8,
    offset: 0, encoding: "base64", endOfArtifact: false,
    data: fault === "no-progress" ? "" : encodeCanonicalBase64(new TextEncoder().encode(fault === "over-cap" ? "abcd" : "ab")) });
  await expect(readArtifactWindow(client, 2, artifact, 0, INITIAL_ARTIFACT_DECODE_STATE,
    { pageBytes: 8, seek: false })).rejects.toThrow();
  expect(client.readArtifact).toHaveBeenCalledTimes(1);
});
