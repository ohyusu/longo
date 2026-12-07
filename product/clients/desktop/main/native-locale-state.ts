import { readBoundedStateFileSync, writePrivateStateFileSync } from "./bounded-state-file.js";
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
    const decoded: unknown = JSON.parse(readBoundedStateFileSync(stateFile, MAX_STATE_BYTES).toString("utf8"));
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
  const state: PersistedNativeLocaleState = { version: STATE_VERSION, localePreference };
  writePrivateStateFileSync(stateFile, `${JSON.stringify(state)}\n`);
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
