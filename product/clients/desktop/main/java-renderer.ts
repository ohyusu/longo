import { isSessionNavigationId } from "@ohyusu/longo-app-client/platform";
import type { JavaHostStartupFrame } from "./startup-frame.js";

/**
 * The Java Product Host owns both the shared Renderer and its authenticated
 * App Protocol transport. The bootstrap capability remains in the fragment,
 * so it is never sent in an HTTP request or exposed to Electron Main logs.
 */
export function javaRendererLocation(startup: JavaHostStartupFrame, initialSessionId?: string): {
  readonly origin: string;
  readonly url: string;
} {
  const origin = `http://127.0.0.1:${String(startup.port)}`;
  return Object.freeze({
    origin,
    url: `${origin}/#${new URLSearchParams({
      token: startup.capability,
      ...(initialSessionId === undefined ? {} : { session: initialSessionId }),
    }).toString()}`,
  });
}

/** Electron load errors include the bootstrap URL; retain only its numeric network code. */
export function javaRendererLoadFailure(cause: unknown): Error {
  const errno: unknown = typeof cause === "object" && cause !== null
    ? (cause as { readonly errno?: unknown }).errno
    : undefined;
  const detail = typeof errno === "number" && Number.isSafeInteger(errno)
    && errno < 0 && errno >= -2_147_483_648
    ? " (network error " + errno + ")"
    : "";
  return new Error("Java Host renderer could not be loaded" + detail);
}

/** Accepts navigation only inside the one exact, currently owned Host origin. */
export function isOwnedJavaRendererUrl(value: string, expectedOrigin: string): boolean {
  try {
    const actual = new URL(value);
    const expected = new URL(expectedOrigin);
    return expected.protocol === "http:"
      && expected.hostname === "127.0.0.1"
      && expected.port.length > 0
      && actual.origin === expected.origin
      && actual.username === ""
      && actual.password === "";
  } catch {
    return false;
  }
}

/**
 * Read an opaque Product task launch hint only from the currently owned Java
 * Renderer. The Desktop shell never resolves or trusts the task: a replacement
 * Java Host validates the hint against its authoritative Session directory.
 */
export function ownedJavaRendererSessionId(
  value: string,
  expectedOrigin: string,
): string | undefined {
  if (!isOwnedJavaRendererUrl(value, expectedOrigin)) return undefined;
  try {
    const candidate = new URL(value).searchParams.get("session");
    return isSessionNavigationId(candidate) ? candidate : undefined;
  } catch {
    return undefined;
  }
}
