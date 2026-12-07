import { randomUUID } from "node:crypto";
import {
  closeSync, constants, fchmodSync, fstatSync, fsyncSync, lstatSync,
  mkdirSync, openSync, readSync, renameSync, rmSync, writeFileSync,
  type BigIntStats,
} from "node:fs";
import { lstat, open } from "node:fs/promises";
import { basename, dirname, join } from "node:path";

const READ_FLAGS = constants.O_RDONLY | (process.platform === "win32" ? 0
  : (constants.O_NOFOLLOW ?? 0) | (constants.O_NONBLOCK ?? 0));

function validateRegularFile(facts: BigIntStats, maximumBytes: number): void {
  if (!facts.isFile() || facts.size > BigInt(maximumBytes)) {
    throw new Error("State must be a bounded regular file");
  }
}

function validateIdentity(before: BigIntStats, opened: BigIntStats,
  named: BigIntStats, maximumBytes: number): void {
  validateRegularFile(opened, maximumBytes);
  validateRegularFile(named, maximumBytes);
  if (opened.ino === 0n || opened.dev !== before.dev || opened.ino !== before.ino
    || opened.dev !== named.dev || opened.ino !== named.ino) {
    throw new Error("State file changed while opening");
  }
}

/** Publish a complete owner-private state file after flushing and closing its descriptor. */
export function writePrivateStateFileSync(file: string, payload: string | Buffer): void {
  const directory = dirname(file);
  mkdirSync(directory, { recursive: true, mode: 0o700 });
  const temporary = join(directory, `.${basename(file)}.${process.pid}.${randomUUID()}.tmp`);
  // Cleanup owns this name only after exclusive creation succeeds.
  const descriptor = openSync(temporary, "wx", 0o600);
  try {
    try {
      if (process.platform !== "win32") fchmodSync(descriptor, 0o600);
      writeFileSync(descriptor, payload);
      fsyncSync(descriptor);
    } finally {
      closeSync(descriptor);
    }
    renameSync(temporary, file);
  } catch (cause) {
    rmSync(temporary, { force: true });
    throw cause;
  }
}

/**
 * Read through the validated descriptor, not through a second pathname open.
 * The extra byte detects concurrent growth without unbounded allocation.
 * This does not establish trust in the file's ancestor directories.
 */
export function readBoundedStateFileSync(file: string, maximumBytes: number): Buffer {
  const before = lstatSync(file, { bigint: true });
  validateRegularFile(before, maximumBytes);
  const descriptor = openSync(file, READ_FLAGS);
  try {
    validateIdentity(before, fstatSync(descriptor, { bigint: true }),
      lstatSync(file, { bigint: true }), maximumBytes);
    const buffer = Buffer.alloc(maximumBytes + 1);
    let size = 0;
    while (true) {
      const count = readSync(descriptor, buffer, size, buffer.byteLength - size, null);
      if (count === 0) return buffer.subarray(0, size);
      size += count;
      if (size > maximumBytes) throw new Error("State file exceeds its byte budget");
    }
  } finally {
    closeSync(descriptor);
  }
}

/** Asynchronous equivalent for discovery paths that must not block the UI. */
export async function readBoundedStateFile(file: string, maximumBytes: number): Promise<Buffer> {
  const before = await lstat(file, { bigint: true });
  validateRegularFile(before, maximumBytes);
  const descriptor = await open(file, READ_FLAGS);
  try {
    validateIdentity(before, await descriptor.stat({ bigint: true }),
      await lstat(file, { bigint: true }), maximumBytes);
    const buffer = Buffer.alloc(maximumBytes + 1);
    let size = 0;
    while (true) {
      const { bytesRead } = await descriptor.read(buffer, size, buffer.byteLength - size, null);
      if (bytesRead === 0) return buffer.subarray(0, size);
      size += bytesRead;
      if (size > maximumBytes) throw new Error("State file exceeds its byte budget");
    }
  } finally {
    await descriptor.close();
  }
}
