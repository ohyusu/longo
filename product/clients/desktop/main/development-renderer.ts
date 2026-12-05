export interface DevelopmentRenderer {
  readonly url: string;
  readonly origin: string;
}

/**
 * Explicit local-only Renderer seam for reviewing the shared Vite fixtures in
 * the real Electron shell. Packaged products can never enable it, even when
 * the parent environment is hostile.
 */
export function resolveDevelopmentRenderer(
  raw: string | undefined,
  packaged: boolean,
): DevelopmentRenderer | undefined {
  if (packaged || raw === undefined || raw.trim().length === 0) return undefined;
  let parsed: URL;
  try {
    parsed = new URL(raw);
  } catch {
    throw new Error("LONGO_DESKTOP_RENDERER_URL must be an exact loopback URL");
  }
  if (parsed.protocol !== "http:"
      || parsed.hostname !== "127.0.0.1"
      || parsed.port.length === 0
      || parsed.username.length > 0
      || parsed.password.length > 0
      || parsed.hash.length > 0
      || (parsed.pathname !== "/" && parsed.pathname !== "/index.html")) {
    throw new Error("LONGO_DESKTOP_RENDERER_URL must be an exact loopback Vite URL");
  }
  for (const key of parsed.searchParams.keys()) {
    if (key !== "fixture") {
      throw new Error("LONGO_DESKTOP_RENDERER_URL accepts only the fixture query");
    }
  }
  const fixture = parsed.searchParams.get("fixture");
  if (fixture !== null && !/^[a-z0-9-]{1,48}$/u.test(fixture)) {
    throw new Error("LONGO_DESKTOP_RENDERER_URL contains an invalid fixture name");
  }
  return Object.freeze({
    url: parsed.toString(),
    origin: parsed.origin,
  });
}
