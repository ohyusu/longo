import { constants, type BigIntStats } from "node:fs";
import { lstat, open, realpath, type FileHandle } from "node:fs/promises";

// Buffered build inputs are small metadata/source files, not arbitrary artifacts.
export const MAX_BUFFERED_BUILD_FILE_BYTES = 16 * 1024 * 1024;

const readFlags = constants.O_RDONLY | (process.platform === "win32" ? 0
  : (constants.O_NOFOLLOW ?? 0) | (constants.O_NONBLOCK ?? 0));

function sameVersion(a: BigIntStats, b: BigIntStats): boolean {
  return b.isFile() && a.dev === b.dev && a.ino === b.ino && a.size === b.size
    && a.mtimeNs === b.mtimeNs && a.ctimeNs === b.ctimeNs;
}

/**
 * Callers resolve any permitted package links before supplying the canonical name.
 * Read from the opened descriptor and reject changes during capture.
 */
export async function withBuildFile<T>(
  path: string, read: (file: FileHandle, opened: BigIntStats) => Promise<T>,
): Promise<T> {
  const file = await open(path, readFlags);
  try {
    const opened = await file.stat({ bigint: true });
    if (!opened.isFile() || await realpath(path) !== path
        || !sameVersion(opened, await lstat(path, { bigint: true }))) {
      throw new Error("Build input is not a contained regular file: " + path);
    }
    const value = await read(file, opened);
    if (!sameVersion(opened, await lstat(path, { bigint: true })) || await realpath(path) !== path) {
      throw new Error("Build input changed during capture: " + path);
    }
    return value;
  } finally {
    await file.close();
  }
}

/** Read a small build input. Larger artifacts must use the descriptor-owned streaming path. */
export async function readBuildFile(
  path: string, maximumBytes = MAX_BUFFERED_BUILD_FILE_BYTES,
): Promise<Buffer> {
  if (!Number.isSafeInteger(maximumBytes) || maximumBytes < 0 || maximumBytes > MAX_BUFFERED_BUILD_FILE_BYTES) {
    throw new Error("Invalid buffered build byte limit");
  }
  return withBuildFile(path, async (file, opened) => {
    if (opened.size > BigInt(maximumBytes)) {
      throw new Error("Build input exceeds its byte limit: " + path);
    }
    const bytes = Buffer.alloc(Number(opened.size));
    let offset = 0;
    while (offset < bytes.length) {
      const { bytesRead } = await file.read(bytes, offset, bytes.length - offset, null);
      if (bytesRead === 0) throw new Error("Build input shortened during capture: " + path);
      offset += bytesRead;
    }
    return bytes;
  });
}
