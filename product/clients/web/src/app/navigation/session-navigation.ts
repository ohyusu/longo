import { isSessionNavigationId } from "@ohyusu/longo-app-client/platform";

export type SessionNavigationMode = "push" | "replace";

/**
 * Task identity is safe product navigation state, not Agent authority. Keeping
 * it in the URL makes refresh/back navigation restore the exact Java-owned
 * session while the Product Host still validates that the session exists.
 */
export function sessionNavigationId(location: Pick<Location, "search"> = window.location): string | undefined {
  const candidate = new URLSearchParams(location.search).get("session");
  return isSessionNavigationId(candidate) ? candidate : undefined;
}

export function writeSessionNavigation(
  sessionId: string,
  mode: SessionNavigationMode,
  location: Pick<Location, "href"> = window.location,
  history: Pick<History, "pushState" | "replaceState"> = window.history,
): void {
  const url = new URL(location.href);
  if (isSessionNavigationId(sessionId)) url.searchParams.set("session", sessionId);
  else url.searchParams.delete("session");
  url.hash = "";
  const next = `${url.pathname}${url.search}`;
  if (mode === "push") history.pushState(null, "", next);
  else history.replaceState(null, "", next);
}
