import { randomUUID } from "node:crypto";
import {
  chmodSync,
  closeSync,
  existsSync,
  fsyncSync,
  lstatSync,
  mkdirSync,
  openSync,
  readFileSync,
  renameSync,
  unlinkSync,
  writeFileSync,
} from "node:fs";
import { basename, dirname, join } from "node:path";
import type {
  PlatformLocale,
  PlatformLocalePreference,
} from "@ohyusu/longo-app-client/platform";
import { resolveNativeLocale } from "./native-copy.js";

const STATE_VERSION = 1;
const MAX_STATE_BYTES = 1_024;

interface PersistedNativeLocaleState {
  readonly version: 1;
  readonly localePreference: PlatformLocalePreference;
}

/**
 * Resolve the language used before the Java Product Host and shared Renderer
 * are available. This file is only a Desktop presentation mirror; the
 * Renderer reissues the Java-persisted preference after hydration.
 */
export function readNativeLocalePreference(
  stateFile: string,
  systemLocale: string,
): PlatformLocale {
  const fallback = resolveNativeLocale(systemLocale);
  try {
    const stat = lstatSync(stateFile);
    if (!stat.isFile() || stat.isSymbolicLink() || stat.size > MAX_STATE_BYTES) return fallback;
    const decoded: unknown = JSON.parse(readFileSync(stateFile, "utf8"));
    if (!isPersistedNativeLocaleState(decoded)) return fallback;
    return decoded.localePreference === ""
      ? fallback
      : decoded.localePreference;
  } catch {
    return fallback;
  }
}

/** Atomically mirror one bounded presentation preference for cold-start UI. */
export function writeNativeLocalePreference(
  stateFile: string,
  localePreference: PlatformLocalePreference,
): void {
  if (!isPlatformLocalePreference(localePreference)) {
    throw new Error("Desktop locale preference is invalid");
  }
  const directory = dirname(stateFile);
  mkdirSync(directory, { recursive: true, mode: 0o700 });
  const temporary = join(
    directory,
    `.${basename(stateFile)}.${String(process.pid)}.${randomUUID()}.tmp`,
  );
  let descriptor: number | undefined;
  try {
    descriptor = openSync(temporary, "wx", 0o600);
    const state: PersistedNativeLocaleState = {
      version: STATE_VERSION,
      localePreference,
    };
    writeFileSync(descriptor, `${JSON.stringify(state)}\n`, "utf8");
    fsyncSync(descriptor);
    closeSync(descriptor);
    descriptor = undefined;
    renameSync(temporary, stateFile);
    if (process.platform !== "win32") chmodSync(stateFile, 0o600);
  } finally {
    if (descriptor !== undefined) closeSync(descriptor);
    if (existsSync(temporary)) unlinkSync(temporary);
  }
}

export function isPlatformLocalePreference(value: unknown): value is PlatformLocalePreference {
  return value === "" || value === "zh-CN" || value === "en-US";
}

function isPersistedNativeLocaleState(value: unknown): value is PersistedNativeLocaleState {
  if (typeof value !== "object" || value === null || Array.isArray(value)) return false;
  const record = value as Readonly<Record<string, unknown>>;
  return Object.keys(record).length === 2
    && record.version === STATE_VERSION
    && isPlatformLocalePreference(record.localePreference);
}
