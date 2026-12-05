import {
  artifactUtf8Boundary, projectArtifactPage, validatedArtifactPageBytes,
  type ArtifactDecodeState, type ArtifactPageReadOptions,
} from "@ohyusu/longo-app-client/artifact-viewer";
import { encodeCanonicalBase64 } from "@ohyusu/longo-app-client/client";
import type { ArtifactPageResult, ArtifactReadParams } from "@ohyusu/longo-app-client/client";
import type { ArtifactRef } from "@ohyusu/longo-app-client/projection";

interface ArtifactReader {
  readArtifact(params: ArtifactReadParams): Promise<ArtifactPageResult>;
}

export async function readArtifactWindow(
  client: ArtifactReader, maximumResponseBytes: number, artifact: ArtifactRef,
  offset: number, state: ArtifactDecodeState, options?: ArtifactPageReadOptions,
) {
  if (artifact.digest === undefined || artifact.bytes === undefined
    || artifact.stream === undefined || artifact.truncated === undefined
    || ((artifact.stream === "stdout" || artifact.stream === "stderr")
      && !artifact.toolCallId)) {
    throw new Error("Artifact is missing terminal evidence binding");
  }
  const pageBytes = options?.pageBytes ?? Math.min(maximumResponseBytes, 64 * 1_024);
  if (!Number.isSafeInteger(pageBytes) || pageBytes < 1 || pageBytes > 64 * 1_024
    || !Number.isSafeInteger(maximumResponseBytes) || maximumResponseBytes < 1
    || !Number.isSafeInteger(offset) || offset < 0 || offset > artifact.bytes) {
    throw new Error("Artifact byte window is invalid");
  }
  const evidence = {
    uri: artifact.uri, digest: artifact.digest, sizeBytes: artifact.bytes,
    stream: artifact.stream, toolCallId: artifact.toolCallId ?? "", truncated: artifact.truncated,
  };
  // A legal short transport page must not change the viewer's stable byte-window grid.
  const read = async (start: number, count: number) => {
    const bytes = new Uint8Array(Math.min(count, evidence.sizeBytes - start));
    let readBytes = 0;
    do {
      const maxBytes = Math.min(maximumResponseBytes, Math.max(1, bytes.length - readBytes));
      const result = await client.readArtifact({ uri: artifact.uri, offset: start + readBytes, maxBytes });
      const chunk = validatedArtifactPageBytes(evidence, result, start + readBytes);
      if (chunk.length > maxBytes || chunk.length > bytes.length - readBytes) {
        throw new Error("Artifact exceeded its requested byte window");
      }
      bytes.set(chunk, readBytes);
      readBytes += chunk.length;
    } while (readBytes < bytes.length);
    return bytes;
  };
  let before = state;
  if (options?.seek && offset > 0 && !state.binary) {
    const start = Math.max(0, offset - 3);
    before = { binary: false, carry: artifactUtf8Boundary(await read(start, offset - start)) };
  }
  const bytes = await read(offset, pageBytes);
  return projectArtifactPage(evidence, {
    uri: evidence.uri, digest: evidence.digest, totalBytes: evidence.sizeBytes,
    offset, encoding: "base64", data: encodeCanonicalBase64(bytes),
    endOfArtifact: offset + bytes.length === evidence.sizeBytes,
  }, offset, before);
}
