import {
  closeSync,
  constants,
  fstatSync,
  lstatSync,
  openSync,
  readSync,
  rmSync,
  type BigIntStats,
} from "node:fs";
import { writePrivateStateFileSync } from "./bounded-state-file.js";

const MAX_CREDENTIAL_CHARACTERS = 16_384;
const MAX_ENVELOPE_BYTES = 65_536;
const DEFAULT_CREDENTIAL_OPERATION_TIMEOUT_MS = 15_000;

export type DesktopCredentialProvider = "deepseek" | "openai" | "openai-compatible" | "zhipu";

export interface SafeStorageBackend {
  isAsyncEncryptionAvailable(): Promise<boolean>;
  encryptStringAsync(plainText: string): Promise<Buffer>;
  decryptStringAsync(encrypted: Buffer): Promise<{
    readonly result: string;
    readonly shouldReEncrypt: boolean;
  }>;
  getSelectedStorageBackend?(): string;
}

export class DesktopCredentialStoreAccessError extends Error {
  constructor(readonly reason: "decryption-failed" | "unavailable") {
    super(reason === "decryption-failed"
      ? "The saved provider credential could not be decrypted"
      : "A secure operating-system credential backend is unavailable");
    this.name = "DesktopCredentialStoreAccessError";
  }
}

export class DesktopCredentialStoreTimeoutError extends Error {
  constructor() {
    super("The secure operating-system credential backend did not respond in time");
    this.name = "DesktopCredentialStoreTimeoutError";
  }
}

/**
 * Electron-main-only encrypted credential persistence.
 *
 * <p>The Renderer can ask whether a credential exists and can replace or
 * remove it, but this type never exposes a read operation through the
 * DesktopBridge. Electron main reads the key for the configured Host and provider model directory.</p>
 */
export class SecureDesktopCredentialStore {
  constructor(
    private readonly file: string,
    private readonly backend: SafeStorageBackend,
    private readonly platform: NodeJS.Platform,
    private readonly operationTimeoutMs = DEFAULT_CREDENTIAL_OPERATION_TIMEOUT_MS,
  ) {
    if (!Number.isSafeInteger(operationTimeoutMs) || operationTimeoutMs < 1) {
      throw new Error("Credential operation timeout must be a positive safe integer");
    }
  }

  async available(): Promise<boolean> {
    if (this.platform === "linux") {
      const selected = this.backend.getSelectedStorageBackend?.();
      if (selected === undefined || selected === "unknown" || selected === "basic_text") {
        return false;
      }
    }
    return this.awaitBackend(this.backend.isAsyncEncryptionAvailable());
  }

  async has(provider: DesktopCredentialProvider): Promise<boolean> {
    const envelope = readEnvelope(this.file);
    if (envelope === undefined) return false;
    if (envelope.provider !== provider) {
      throw new Error("Encrypted credential identity does not match the requested provider");
    }
    // Configuration surfaces only need to know whether an encrypted envelope
    // exists. Decrypting here would unnecessarily unlock the OS credential
    // backend (and can show a macOS Keychain prompt) before the model is used.
    return true;
  }

  async read(provider: DesktopCredentialProvider): Promise<string | undefined> {
    // No envelope means there is nothing to unlock. Read and validate the current
    // file only after the backend settles so a removed key cannot be reused.
    if (lstatSync(this.file, { throwIfNoEntry: false }) === undefined) return undefined;
    await this.requireAvailable();
    const envelope = readEnvelope(this.file);
    if (envelope === undefined) return undefined;
    if (envelope.provider !== provider) {
      throw new Error("Encrypted credential identity does not match the requested provider");
    }
    let decrypted: Awaited<ReturnType<SafeStorageBackend["decryptStringAsync"]>>;
    let credential: string;
    try {
      decrypted = await this.awaitBackend(
        this.backend.decryptStringAsync(Buffer.from(envelope.ciphertext, "base64")),
      );
      credential = validateCredential(decrypted.result);
    } catch (cause) {
      if (cause instanceof DesktopCredentialStoreTimeoutError) throw cause;
      // Native errors may contain backend details; recovery needs only this classification.
      throw new DesktopCredentialStoreAccessError("decryption-failed");
    }
    if (decrypted.shouldReEncrypt) {
      const replacement = await this.encryptEnvelope(provider, credential);
      const current = readEnvelope(this.file);
      if (current !== undefined
        && current.schemaVersion === envelope.schemaVersion
        && current.provider === envelope.provider
        && current.ciphertext === envelope.ciphertext) {
        writeEnvelope(this.file, replacement);
      }
    }
    return credential;
  }

  async write(provider: DesktopCredentialProvider, credential: string): Promise<void> {
    writeEnvelope(this.file, await this.encryptEnvelope(provider, credential));
  }

  async remove(provider: DesktopCredentialProvider): Promise<void> {
    const envelope = readEnvelope(this.file);
    if (envelope !== undefined && envelope.provider !== provider) {
      throw new Error("Encrypted credential identity does not match the requested provider");
    }
    rmSync(this.file, { force: true });
  }

  private async encryptEnvelope(
    provider: DesktopCredentialProvider,
    credential: string,
  ): Promise<CredentialEnvelope> {
    await this.requireAvailable();
    const validated = validateCredential(credential);
    const ciphertext = await this.awaitBackend(this.backend.encryptStringAsync(validated));
    if (ciphertext.length === 0 || ciphertext.length > MAX_ENVELOPE_BYTES / 2) {
      throw new Error("Encrypted credential is outside the bounded storage envelope");
    }
    return {
      schemaVersion: 1,
      provider,
      ciphertext: ciphertext.toString("base64"),
    };
  }

  private async requireAvailable(): Promise<void> {
    let available: boolean;
    try {
      available = await this.available();
    } catch (cause) {
      if (cause instanceof DesktopCredentialStoreTimeoutError) throw cause;
      throw new DesktopCredentialStoreAccessError("unavailable");
    }
    if (!available) throw new DesktopCredentialStoreAccessError("unavailable");
  }

  private awaitBackend<T>(operation: Promise<T>): Promise<T> {
    return new Promise<T>((resolvePromise, rejectPromise) => {
      const timeout = setTimeout(
        () => rejectPromise(new DesktopCredentialStoreTimeoutError()),
        this.operationTimeoutMs,
      );
      operation.then(
        (value) => {
          clearTimeout(timeout);
          resolvePromise(value);
        },
        (cause: unknown) => {
          clearTimeout(timeout);
          rejectPromise(cause);
        },
      );
    });
  }
}

/**
 * Owner-private credential persistence for explicitly marked local directory
 * builds whose changing ad-hoc signature cannot obtain stable Keychain access.
 * The Renderer still has no read path; formally signed releases use
 * SecureDesktopCredentialStore instead.
 */
export class OwnerPrivateDesktopCredentialStore {
  constructor(private readonly file: string) {}

  async available(): Promise<boolean> {
    return true;
  }

  async has(provider: DesktopCredentialProvider): Promise<boolean> {
    const envelope = readOwnerPrivateEnvelope(this.file);
    if (envelope === undefined) return false;
    requireProvider(envelope.provider, provider);
    return true;
  }

  async read(provider: DesktopCredentialProvider): Promise<string | undefined> {
    const envelope = readOwnerPrivateEnvelope(this.file);
    if (envelope === undefined) return undefined;
    requireProvider(envelope.provider, provider);
    return validateCredential(envelope.credential);
  }

  async write(provider: DesktopCredentialProvider, credential: string): Promise<void> {
    writeEnvelope(this.file, {
      schemaVersion: 1,
      provider,
      credential: validateCredential(credential),
    });
  }

  async remove(provider: DesktopCredentialProvider): Promise<void> {
    const envelope = readOwnerPrivateEnvelope(this.file);
    if (envelope !== undefined) requireProvider(envelope.provider, provider);
    rmSync(this.file, { force: true });
  }
}

interface CredentialEnvelope {
  readonly schemaVersion: 1;
  readonly provider: DesktopCredentialProvider;
  readonly ciphertext: string;
}

interface OwnerPrivateCredentialEnvelope {
  readonly schemaVersion: 1;
  readonly provider: DesktopCredentialProvider;
  readonly credential: string;
}

function readOwnerPrivateEnvelope(file: string): OwnerPrivateCredentialEnvelope | undefined {
  const decoded = readStrictEnvelope(file);
  if (decoded === undefined) return undefined;
  if (Object.keys(decoded).sort().join(",") !== "credential,provider,schemaVersion"
    || decoded.schemaVersion !== 1
    || !isCredentialProvider(decoded.provider)
    || typeof decoded.credential !== "string") {
    throw new Error("Owner-private credential envelope is invalid");
  }
  return Object.freeze({
    schemaVersion: 1,
    provider: decoded.provider,
    credential: validateCredential(decoded.credential),
  });
}

function readEnvelope(file: string): CredentialEnvelope | undefined {
  const decoded = readStrictEnvelope(file);
  if (decoded === undefined) return undefined;
  if (Object.keys(decoded).sort().join(",") !== "ciphertext,provider,schemaVersion"
    || decoded.schemaVersion !== 1
    || !isCredentialProvider(decoded.provider)
    || typeof decoded.ciphertext !== "string"
    || decoded.ciphertext.length === 0
    || decoded.ciphertext.length > MAX_ENVELOPE_BYTES
    || !/^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/u.test(decoded.ciphertext)) {
    throw new Error("Encrypted credential envelope is invalid");
  }
  return Object.freeze({
    schemaVersion: 1,
    provider: decoded.provider,
    ciphertext: decoded.ciphertext,
  });
}

function readStrictEnvelope(file: string): Record<string, unknown> | undefined {
  const link = lstatSync(file, { bigint: true, throwIfNoEntry: false });
  if (link === undefined) return undefined;
  if (!link.isFile() || link.size <= 0n || link.size > MAX_ENVELOPE_BYTES) {
    throw new Error("Encrypted credential envelope is not a bounded regular file");
  }
  if (process.platform !== "win32" && (link.mode & 0o077n) !== 0n) {
    throw new Error("Encrypted credential envelope permissions are not private");
  }
  const unixFlags = process.platform === "win32" ? 0
    : (typeof constants.O_NOFOLLOW === "number" ? constants.O_NOFOLLOW : 0)
      | (typeof constants.O_NONBLOCK === "number" ? constants.O_NONBLOCK : 0);
  const descriptor = openSync(file, constants.O_RDONLY | unixFlags);
  try {
    const opened = fstatSync(descriptor, { bigint: true });
    if (!opened.isFile() || opened.size <= 0n || opened.size > MAX_ENVELOPE_BYTES) {
      throw new Error("Encrypted credential envelope changed while opening");
    }
    if (process.platform !== "win32" && (opened.mode & 0o077n) !== 0n) {
      throw new Error("Encrypted credential envelope permissions are not private");
    }
    // Atomic rotation can occur on either side of open. Bind the descriptor to
    // a regular leaf observed at this slot before reading, including on Windows.
    const named = lstatSync(file, { bigint: true });
    if (!named.isFile() || !(sameFile(opened, link) || sameFile(opened, named))) {
      throw new Error("Encrypted credential envelope changed while opening");
    }
    const buffer = Buffer.alloc(MAX_ENVELOPE_BYTES + 1);
    let size = 0;
    while (true) {
      const count = readSync(descriptor, buffer, size, buffer.byteLength - size, null);
      if (count === 0) break;
      size += count;
      if (size > MAX_ENVELOPE_BYTES) throw new Error("Encrypted credential envelope exceeds its byte budget");
    }
    let decoded: unknown;
    try {
      decoded = JSON.parse(buffer.subarray(0, size).toString("utf8")) as unknown;
    } catch {
      throw new Error("Credential envelope is not valid JSON");
    }
    if (!isRecord(decoded)) throw new Error("Credential envelope is invalid");
    return decoded;
  } finally {
    closeSync(descriptor);
  }
}

function sameFile(opened: BigIntStats, named: BigIntStats): boolean {
  return opened.ino !== 0n && opened.dev === named.dev && opened.ino === named.ino;
}

function writeEnvelope(file: string, envelope: CredentialEnvelope | OwnerPrivateCredentialEnvelope): void {
  writePrivateStateFileSync(file, `${JSON.stringify(envelope)}\n`);
}

function requireProvider(actual: DesktopCredentialProvider, expected: DesktopCredentialProvider): void {
  if (actual !== expected) {
    throw new Error("Credential identity does not match the requested provider");
  }
}

function isCredentialProvider(value: unknown): value is DesktopCredentialProvider {
  return value === "deepseek" || value === "openai" || value === "openai-compatible" || value === "zhipu";
}

function validateCredential(value: string): string {
  const normalized = value.trim();
  if (normalized.length === 0 || normalized.length > MAX_CREDENTIAL_CHARACTERS || /[\r\n\0]/u.test(normalized)) {
    throw new Error("Provider credential must be a bounded single-line value");
  }
  return normalized;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}
