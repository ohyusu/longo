import { isSessionNavigationId } from "@ohyusu/longo-app-client/platform";

export interface RendererBootstrap {
  readonly host: "browser";
  readonly initialSessionId?: string;
}

export interface RendererAuthenticationOptions {
  /** Test-only override; production callers use Vite's authoritative build mode. */
  readonly development?: boolean;
}

export async function authenticateRendererHost(
  options: RendererAuthenticationOptions = {},
): Promise<RendererBootstrap> {
  const querySessionId = new URLSearchParams(window.location.search).get("session");
  if (options.development ?? import.meta.env.DEV) {
    return {
      host: "browser",
      ...(isSessionNavigationId(querySessionId) ? { initialSessionId: querySessionId } : {}),
    };
  }

  const fragment = new URLSearchParams(window.location.hash.slice(1));
  const token = fragment.get("token");
  const fragmentSessionId = fragment.get("session");
  const sessionId = isSessionNavigationId(fragmentSessionId)
    ? fragmentSessionId
    : querySessionId;
  if (window.location.hash.length > 0) {
    const url = new URL(window.location.href);
    url.hash = "";
    if (isSessionNavigationId(sessionId)) url.searchParams.set("session", sessionId);
    window.history.replaceState(null, "", `${url.pathname}${url.search}`);
  }
  if (token !== null && token.length > 0) {
    const bootstrap = await fetch("/_bootstrap", {
      method: "POST",
      credentials: "same-origin",
      headers: { "Content-Type": "text/plain" },
      body: token,
    });
    if (!bootstrap.ok) throw new Error("startup.bootstrapRejected");
  }
  const session = await fetch("/_session", {
    method: "POST",
    credentials: "same-origin",
  });
  if (!session.ok) {
    throw new Error("startup.browserSessionMissing");
  }
  return {
    host: "browser",
    ...(isSessionNavigationId(sessionId) ? { initialSessionId: sessionId } : {}),
  };
}
