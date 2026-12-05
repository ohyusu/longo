import type {
  ArtifactPageResult,
  ArtifactReadParams,
} from "@ohyusu/longo-app-client/client";

export interface ArtifactReader {
  readArtifact(params: ArtifactReadParams): Promise<ArtifactPageResult>;
}

/**
 * Reads one immutable text artifact without trusting any individual page.
 * Identity, ranges, terminal state, digest, and UTF-8 are all verified before
 * the value can enter the product projection.
 */
export async function readVerifiedTextArtifact(
  client: ArtifactReader,
  uri: string,
  expectedDigest: string,
  expectedBytes: number,
  maximumPageBytes: number,
): Promise<string> {
  if (expectedBytes <= 0 || maximumPageBytes <= 0) {
    throw new Error("Artifact byte bounds must be positive");
  }
  const chunks: Uint8Array[] = [];
  let offset = 0;
  while (offset < expectedBytes) {
    const page = await client.readArtifact({
      uri,
      offset,
      maxBytes: Math.min(maximumPageBytes, expectedBytes - offset),
    });
    if (page.uri !== uri || page.encoding !== "base64"
      || page.digest !== expectedDigest || page.totalBytes !== expectedBytes) {
      throw new Error("Artifact identity changed during hydration");
    }
    const bytes = decodeBase64(page.data);
    if (bytes.length === 0 || page.offset !== offset
      || bytes.length > maximumPageBytes
      || offset + bytes.length > expectedBytes) {
      throw new Error("Artifact page range is inconsistent");
    }
    chunks.push(bytes);
    offset += bytes.length;
    if (page.endOfArtifact !== (offset === expectedBytes)) {
      throw new Error("Artifact terminal range is inconsistent");
    }
  }
  const combined = new Uint8Array(expectedBytes);
  let writeOffset = 0;
  for (const chunk of chunks) {
    combined.set(chunk, writeOffset);
    writeOffset += chunk.length;
  }
  const digest = await crypto.subtle.digest("SHA-256", combined);
  if (hex(new Uint8Array(digest)) !== expectedDigest) {
    throw new Error("Artifact failed SHA-256 verification");
  }
  return new TextDecoder("utf-8", { fatal: true }).decode(combined);
}

function decodeBase64(value: string): Uint8Array {
  let binary: string;
  try {
    binary = atob(value);
  } catch (cause) {
    throw new Error("Artifact page is not valid base64", { cause });
  }
  const result = new Uint8Array(binary.length);
  for (let index = 0; index < binary.length; index++) {
    result[index] = binary.charCodeAt(index);
  }
  return result;
}

function hex(value: Uint8Array): string {
  let result = "";
  for (const byte of value) result += byte.toString(16).padStart(2, "0");
  return result;
}
